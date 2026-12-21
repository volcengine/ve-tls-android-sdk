package com.volcengine.tls.android.producer;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;

import com.volcengine.tls.android.producer.internal.ConfigSnapshot;
import com.volcengine.tls.android.producer.internal.DeliveryErrorDispatcher;
import com.volcengine.tls.android.producer.internal.JniNativeProducerBridge;
import com.volcengine.tls.android.producer.internal.NativeProducerBridge;
import com.volcengine.tls.android.producer.internal.ProcessUtil;

import java.lang.ref.WeakReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

public final class LogProducerClient {
    private static final CountDownLatch DESTROY_NOT_STARTED = new CountDownLatch(0);
    private static final long CREATE_RETRY_INITIAL_MS = 250;
    private static final long CREATE_RETRY_MAX_MS = 5000;
    private static final ScheduledExecutorService PRODUCER_CONTROL_EXECUTOR =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "tls-producer-control");
                thread.setDaemon(true);
                return thread;
            });
    private final Object lifecycleLock = new Object();
    private final ConfigSnapshot config;
    private final LogProducerCallback callback;
    private final NativeProducerBridge bridge;
    private final DeliveryErrorDispatcher errors;
    private final ScheduledExecutorService controlExecutor;
    private volatile long producerHandle = 0;
    private volatile boolean destroyed;
    private volatile CountDownLatch destroyCompletion = DESTROY_NOT_STARTED;
    private RuntimeException createFailure;
    private ScheduledFuture<?> createRetry;
    private long createRetryDelayMs = CREATE_RETRY_INITIAL_MS;
    private ProducerAppLifecycle appLifecycle;

    public interface OpenCallback {
        /** A ready client or an initialization error, delivered once on the main thread. */
        void onCompletion(LogProducerClient client, RuntimeException error);
    }

    /**
     * Opens a Producer on a worker thread. A successful result can accept logs immediately,
     * and recovery of an existing WAL can start without a call to {@link #addLog(Log)}.
     * Pass the Application for producer ID directory resolution and automatic visibility handling.
     * A failed attempt returns its error to the caller, who can decide when to open again.
     */
    public static void open(Application application, LogProducerConfig config,
            LogProducerCallback sendCallback, OpenCallback completion) {
        if (completion == null) {
            throw new IllegalArgumentException("completion == null");
        }
        Handler mainHandler = new Handler(Looper.getMainLooper());
        if (config != null) {
            config.freeze();
        }
        PRODUCER_CONTROL_EXECUTOR.execute(() -> {
            String resolvedWalDirectory = null;
            try {
                if (config != null && config.isPersistent() && config.getProducerId() != null) {
                    if (application == null) {
                        throw new IllegalArgumentException("producerId requires an Application");
                    }
                    if (config.getPersistentFilePath() != null) {
                        throw new IllegalArgumentException(
                                "use setProducerId(id, legacyWalDirectory) to bind an existing WAL directory");
                    }
                    resolvedWalDirectory = ProducerWalDirectory.resolve(
                            application.getFilesDir(), config.getProducerId(), config.getLegacyWalDirectory());
                }
            } catch (RuntimeException error) {
                if (config != null && config.getErrorCallback() != null) {
                    DeliveryErrorDispatcher reports = new DeliveryErrorDispatcher(
                            config.getErrorCallback(),
                            config.getErrorCallbackThrottleIntervalMs());
                    reportInitializationFailure(reports, error,
                            error instanceof IllegalArgumentException ? "INVALID_CONFIG" : "OPEN_SETUP_FAILED", 0);
                }
                mainHandler.post(() -> completion.onCompletion(null, error));
                return;
            }
            LogProducerClient client;
            try {
                String processName = resolvedWalDirectory == null ? ProcessUtil.getCurrentProcessName() : null;
                client = new LogProducerClient(config, sendCallback, processName,
                        null, PRODUCER_CONTROL_EXECUTOR, resolvedWalDirectory);
            } catch (RuntimeException error) {
                mainHandler.post(() -> completion.onCompletion(null, error));
                return;
            }
            client.openOnWorker(application, mainHandler::post, completion);
        });
    }

    public LogProducerClient(LogProducerConfig config) {
        this(config, null);
    }

    public LogProducerClient(LogProducerConfig config, LogProducerCallback callback) {
        this(config, callback, ProcessUtil.getCurrentProcessName(), null);
    }

    LogProducerClient(LogProducerConfig config, LogProducerCallback callback, NativeProducerBridge bridge) {
        this(config, callback, ProcessUtil.getCurrentProcessName(), bridge);
    }

    LogProducerClient(LogProducerConfig config, LogProducerCallback callback, String processName, NativeProducerBridge bridge) {
        this(config, callback, processName, bridge, PRODUCER_CONTROL_EXECUTOR);
    }

    LogProducerClient(LogProducerConfig config, LogProducerCallback callback, String processName,
            NativeProducerBridge bridge, ScheduledExecutorService controlExecutor) {
        this(config, callback, processName, bridge, controlExecutor, null);
    }

    private LogProducerClient(LogProducerConfig config, LogProducerCallback callback, String processName,
            NativeProducerBridge bridge, ScheduledExecutorService controlExecutor, String resolvedWalDirectory) {
        LogProducerErrorCallback errorCallback = config == null ? null : config.getErrorCallback();
        long errorThrottleIntervalMs = config == null
                ? LogProducerConfig.DEFAULT_ERROR_CALLBACK_THROTTLE_INTERVAL_MS
                : config.getErrorCallbackThrottleIntervalMs();
        this.errors = errorCallback == null
                ? null
                : new DeliveryErrorDispatcher(errorCallback, errorThrottleIntervalMs);
        if (config != null && resolvedWalDirectory == null) {
            try {
                validatePersistentSetup(config, processName);
            } catch (RuntimeException failure) {
                reportInitializationFailure(errors, failure, "INVALID_CONFIG", 0);
                throw failure;
            }
        }
        this.config = config == null ? null : new ConfigSnapshot(config, processName, resolvedWalDirectory);
        if (config != null) {
            config.freeze();
        }
        this.callback = callback;
        this.bridge = bridge == null ? new JniNativeProducerBridge(errors) : bridge;
        this.controlExecutor = controlExecutor;
    }

    void openOnWorker(Application application, Executor callbackExecutor, OpenCallback completion) {
        try {
            synchronized (lifecycleLock) {
                ensureProducerLocked(false, 0);
            }
        } catch (RuntimeException error) {
            callbackExecutor.execute(() -> completion.onCompletion(null, error));
            return;
        }
        callbackExecutor.execute(() -> {
            if (application != null) {
                synchronized (lifecycleLock) {
                    appLifecycle = new ProducerAppLifecycle(application,
                            () -> dispatchAppVisibility(false), () -> dispatchAppVisibility(true));
                    appLifecycle.register();
                }
            }
            completion.onCompletion(this, null);
        });
    }

    void dispatchAppVisibility(boolean foreground) {
        controlExecutor.execute(() -> {
            synchronized (lifecycleLock) {
                if (!destroyed && producerHandle != 0) {
                    bridge.onAppVisibility(producerHandle, foreground);
                }
            }
        });
    }

    static LogProducerClient forTest(LogProducerConfig config, NativeProducerBridge bridge) {
        return forTest(config, bridge, ProcessUtil.getCurrentProcessName());
    }

    static LogProducerClient forTest(LogProducerConfig config, NativeProducerBridge bridge, String processName) {
        return new LogProducerClient(config, null, processName, bridge);
    }

    public void addLog(Log log) {
        addLog(log, 0);
    }

    /**
     * If native initialization fails, this log has not been accepted. For a retryable
     * {@link LogProducerInitializationException}, this client retries initialization
     * in the background. The caller may retain and resubmit the rejected log.
     */
    public void addLog(Log log, int flush) {
        String stage = "native_init";
        boolean admitting = false;
        synchronized (lifecycleLock) {
            try {
                if (destroyed) {
                    stage = "closed";
                }
                long handle = ensureProducerLocked(true, 1);
                stage = "java_bridge";
                if (bridge == null) {
                    throw new UnsupportedOperationException("native bridge is not configured");
                }
                if (errors != null) {
                    errors.beginAdd();
                    admitting = true;
                }
                bridge.addLog(handle, log, flush);
            } catch (RuntimeException failure) {
                if (errors != null) {
                    if ("closed".equals(stage)) {
                        errors.reportLocal(LogProducerError.Stage.ADMISSION, LogProducerError.Disposition.REJECTED,
                                "PRODUCER_CLOSED", "", -1, false, 1);
                    } else if (admitting && !errors.hasReportedAddFailure()) {
                        int code = JniNativeProducerBridge.nativeFailureCode(failure);
                        boolean invalid = failure instanceof IllegalArgumentException
                                || JniNativeProducerBridge.isInvalidLog(failure);
                        errors.reportLocal(LogProducerError.Stage.ADMISSION,
                                invalid ? LogProducerError.Disposition.REJECTED : LogProducerError.Disposition.UNCONFIRMED,
                                invalid ? "INVALID_LOG_INPUT" : "ADD_RESULT_UNCONFIRMED",
                                failure.getClass().getSimpleName(), code, false, 1);
                    }
                }
                throw failure;
            } finally {
                if (admitting) {
                    errors.endAdd();
                }
            }
        }
    }

    /**
     * Returns the cumulative number of error callbacks suppressed by per-reason throttling
     * on this client, or {@code 0} when no error callback is registered.
     */
    public long getSuppressedErrorCallbackCount() {
        return errors == null ? 0L : errors.getSuppressedCount();
    }

    /**
     * Updates the send target for new requests. Any request that has already entered the
     * native send path may still use the previously captured endpoint, but subsequent
     * requests should converge quickly to the refreshed endpoint/region/topic.
     * Existing persistent backlog follows the new target. When changing target identity,
     * open a separate producer ID or persistent path to keep the streams isolated.
     */
    public void updateEndpoint(String endpoint, String region, String topicId) {
        synchronized (lifecycleLock) {
            long handle = ensureProducerLocked(true, 0);
            if (bridge == null) {
                throw new UnsupportedOperationException("native bridge is not configured");
            }
            bridge.updateEndpoint(handle, endpoint, region, topicId);
        }
    }

    /**
     * Transactionally updates static credentials for subsequent sends. In persistent mode,
     * a successful update also resumes records retained after an authentication failure.
     * Refresh STS credentials before expiry: retained authentication failures do not emit
     * a terminal completion callback, so that callback cannot trigger credential refresh.
     */
    public void resetSecurityToken(String accessKeyId, String accessKeySecret, String securityToken) {
        synchronized (lifecycleLock) {
            long handle = ensureProducerLocked(true, 0);
            if (bridge == null) {
                throw new UnsupportedOperationException("native bridge is not configured");
            }
            bridge.resetSecurityToken(handle, accessKeyId, accessKeySecret, securityToken);
        }
    }

    public void destroyLogProducer() {
        synchronized (lifecycleLock) {
            if (destroyed) {
                return;
            }
            destroyed = true;
            if (appLifecycle != null) {
                appLifecycle.unregister();
                appLifecycle = null;
            }
            if (createRetry != null) {
                createRetry.cancel(false);
                createRetry = null;
            }
            if (bridge == null) {
                return;
            }
            long handle = producerHandle;
            producerHandle = 0;
            if (handle == 0) {
                destroyCompletion = DESTROY_NOT_STARTED;
                return;
            }
            int destroyWaitMs = config == null || config.isDestroyWaitSplitConfigured() ? 0 : config.getDestroyWaitMs();
            int destroyFlusherWaitMs = config == null ? 0 : config.getDestroyFlusherWaitMs();
            int destroySenderWaitMs = config == null ? 0 : config.getDestroySenderWaitMs();
            boolean destroyWaitSplitEnabled = config != null && config.isDestroyWaitSplitConfigured();
            CountDownLatch completion = new CountDownLatch(1);
            destroyCompletion = completion;
            Thread destroyWorker = new Thread(() -> {
                try {
                    bridge.destroy(handle, destroyWaitMs, destroyFlusherWaitMs, destroySenderWaitMs, destroyWaitSplitEnabled);
                } catch (RuntimeException failure) {
                    if (errors != null) {
                        errors.reportLocal(LogProducerError.Stage.CLOSE, LogProducerError.Disposition.UNCONFIRMED,
                                "NATIVE_DESTROY_FAILED", failure.getClass().getSimpleName(),
                                JniNativeProducerBridge.nativeFailureCode(failure), false, 0);
                    }
                    throw failure;
                } finally {
                    completion.countDown();
                }
            }, "tls-producer-destroy");
            destroyWorker.setDaemon(false);
            destroyWorker.start();
        }
    }

    /**
     * Waits up to {@code timeoutMs} for the already-scheduled destroy work to complete.
     * A {@code false} result only means the Java-side wait timed out or was interrupted;
     * it does not imply forcible native teardown.
     */
    public boolean awaitDestroy(long timeoutMs) {
        try {
            boolean completed = destroyCompletion.await(timeoutMs, TimeUnit.MILLISECONDS);
            if (!completed) {
                System.err.println("LogProducerClient destroy wait timed out after " + timeoutMs + "ms");
            }
            return completed;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("LogProducerClient destroy wait interrupted");
            return false;
        }
    }

    private long ensureProducerLocked(boolean retryInBackground, long affectedCount) {
        if (destroyed) {
            throw new IllegalStateException("producer destroyed");
        }
        if (createFailure != null) {
            reportInitializationFailure(errors, createFailure, "NATIVE_CREATE_FAILED", affectedCount);
            throw createFailure;
        }
        if (producerHandle != 0) {
            return producerHandle;
        }
        if (bridge == null) {
            return 0;
        }
        if (config == null) {
            throw rememberCreateFailure(new IllegalArgumentException("config == null"), retryInBackground);
        }
        try {
            config.validateForCreate();
        } catch (RuntimeException failure) {
            reportInitializationFailure(errors, failure, "INVALID_CONFIG", affectedCount);
            throw failure;
        }
        RuntimeException failure = tryCreateProducerLocked(retryInBackground);
        if (failure != null) {
            reportInitializationFailure(errors, failure, "NATIVE_CREATE_FAILED", affectedCount);
            throw failure;
        }
        return producerHandle;
    }

    private RuntimeException tryCreateProducerLocked(boolean retryInBackground) {
        try {
            producerHandle = bridge.create(config, callback);
        } catch (RuntimeException e) {
            return rememberCreateFailure(e, retryInBackground);
        }
        if (producerHandle == 0) {
            return rememberCreateFailure(new IllegalStateException("native producer create failed"), retryInBackground);
        }
        boolean recovered = createFailure != null;
        createFailure = null;
        if (errors != null && recovered) {
            errors.reportLocal(LogProducerError.Stage.INITIALIZATION,
                    LogProducerError.Disposition.INITIALIZATION_RECOVERED, "NATIVE_CREATE_RECOVERED", "-",
                    -1, false, 0);
        }
        return null;
    }

    private RuntimeException rememberCreateFailure(RuntimeException failure, boolean retryInBackground) {
        createFailure = failure;
        if (retryInBackground && failure instanceof LogProducerInitializationException
                && ((LogProducerInitializationException) failure).isRetryable()) {
            WeakReference<LogProducerClient> clientReference = new WeakReference<>(this);
            createRetry = controlExecutor.schedule(() -> {
                LogProducerClient client = clientReference.get();
                if (client != null) {
                    client.retryCreate();
                }
            }, createRetryDelayMs, TimeUnit.MILLISECONDS);
            createRetryDelayMs = Math.min(CREATE_RETRY_MAX_MS, createRetryDelayMs * 2);
        }
        return failure;
    }

    private void retryCreate() {
        synchronized (lifecycleLock) {
            createRetry = null;
            if (!destroyed) {
                // The attempt records its outcome and schedules any subsequent retry.
                RuntimeException failure = tryCreateProducerLocked(true);
                if (failure != null) {
                    reportInitializationFailure(errors, failure, "NATIVE_CREATE_FAILED", 0);
                }
            }
        }
    }

    private static void reportInitializationFailure(DeliveryErrorDispatcher errors, RuntimeException failure,
            String reason, long affectedCount) {
        if (errors == null) {
            return;
        }
        boolean retryable = false;
        if (failure instanceof LogProducerInitializationException) {
            LogProducerInitializationException initialization = (LogProducerInitializationException) failure;
            reason = initialization.getReason().name();
            retryable = initialization.isRetryable();
        }
        errors.reportLocal(LogProducerError.Stage.INITIALIZATION, LogProducerError.Disposition.REJECTED,
                reason, failure.getClass().getSimpleName(), JniNativeProducerBridge.nativeFailureCode(failure),
                retryable, affectedCount);
    }

    private static void validatePersistentSetup(LogProducerConfig config, String processName) {
        if (!config.isPersistent()) {
            return;
        }
        if (config.getProducerId() != null) {
            throw new IllegalArgumentException("producerId requires LogProducerClient.open with an Application");
        }
        if (processName == null || processName.trim().isEmpty()) {
            throw new IllegalStateException("persistent mode requires resolvable process identity");
        }
    }
}
