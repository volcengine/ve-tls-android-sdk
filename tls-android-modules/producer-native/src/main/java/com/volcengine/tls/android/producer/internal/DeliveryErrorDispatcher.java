package com.volcengine.tls.android.producer.internal;

import android.os.SystemClock;

import com.volcengine.tls.android.producer.LogProducerConfig;
import com.volcengine.tls.android.producer.LogProducerError;
import com.volcengine.tls.android.producer.LogProducerError.Disposition;
import com.volcengine.tls.android.producer.LogProducerError.Stage;
import com.volcengine.tls.android.producer.LogProducerErrorCallback;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/** Java errors and native delivery errors enqueue here. Application code runs on the worker. */
public final class DeliveryErrorDispatcher {
    static final int MAX_THROTTLE_KEYS = 256;

    interface Clock {
        long elapsedRealtimeMs();
    }

    private static final Pattern SAFE_TOKEN = Pattern.compile("[A-Za-z0-9_.:/+=-]{1,128}");
    private static final boolean SYSTEM_CLOCK_AVAILABLE = probeSystemClock();
    private static final Clock DEFAULT_CLOCK = SYSTEM_CLOCK_AVAILABLE
            ? SystemClock::elapsedRealtime
            : () -> System.nanoTime() / 1_000_000L;

    private final LogProducerErrorCallback callback;
    private final Executor worker;
    private final long throttleIntervalMs;
    private final Clock clock;
    private final Object producerIdLock = new Object();
    private String producerId;
    private final Object throttleLock = new Object();
    private final LinkedHashMap<ThrottleKey, ThrottleEntry> throttleEntries =
            new LinkedHashMap<>(16, 0.75f, true);
    private final AtomicLong skippedReports = new AtomicLong();
    private final AtomicLong totalSuppressed = new AtomicLong();
    private final AtomicLong totalEmitted = new AtomicLong();
    private final ThreadLocal<Boolean> reportedAddFailure = new ThreadLocal<>();

    public DeliveryErrorDispatcher(LogProducerErrorCallback callback) {
        this(callback, LogProducerConfig.DEFAULT_ERROR_CALLBACK_THROTTLE_INTERVAL_MS);
    }

    public DeliveryErrorDispatcher(LogProducerErrorCallback callback, long throttleIntervalMs) {
        this(null, callback, throttleIntervalMs, DEFAULT_CLOCK, createDefaultWorker());
    }

    DeliveryErrorDispatcher(LogProducerErrorCallback callback, long throttleIntervalMs, Clock clock) {
        this(null, callback, throttleIntervalMs, clock, createDefaultWorker());
    }

    DeliveryErrorDispatcher(LogProducerErrorCallback callback, long throttleIntervalMs, Clock clock, Executor worker) {
        this(null, callback, throttleIntervalMs, clock, worker);
    }

    DeliveryErrorDispatcher(String producerId, LogProducerErrorCallback callback,
            long throttleIntervalMs, Clock clock, Executor worker) {
        if (throttleIntervalMs < 0) {
            throw new IllegalArgumentException("throttleIntervalMs must be >= 0");
        }
        this.producerId = producerId;
        this.callback = callback;
        this.throttleIntervalMs = throttleIntervalMs;
        this.clock = clock == null ? DEFAULT_CLOCK : clock;
        this.worker = worker == null ? createDefaultWorker() : worker;
    }

    private static Executor createDefaultWorker() {
        return new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64), runnable -> {
            Thread thread = new Thread(runnable, "tls-producer-error-callback");
            thread.setDaemon(true);
            return thread;
        });
    }

    private static boolean probeSystemClock() {
        try {
            SystemClock.elapsedRealtime();
            return true;
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    static String safeToken(String value) {
        if (value == null || !SAFE_TOKEN.matcher(value).matches()) {
            return "-";
        }
        return value;
    }

    String getProducerId() {
        synchronized (producerIdLock) {
            if (producerId == null) {
                producerId = UUID.randomUUID().toString();
            }
            return producerId;
        }
    }

    public long getSuppressedCount() {
        return totalSuppressed.get();
    }

    public long getEmittedCount() {
        return totalEmitted.get();
    }

    public void beginAdd() {
        reportedAddFailure.set(Boolean.FALSE);
    }

    public boolean hasReportedAddFailure() {
        return Boolean.TRUE.equals(reportedAddFailure.get());
    }

    public void endAdd() {
        reportedAddFailure.remove();
    }

    public void reportLocal(Stage stage, Disposition disposition, String reason, String errorCode,
            int nativeCode, boolean retryable, long affectedCount) {
        enqueue(stage, disposition, reason, safeToken(errorCode), "-", nativeCode, 0, 0, retryable,
                0, 0, -1, 0, 0, affectedCount);
    }

    public void reportTransportFailure(String phase, long attemptId, int statusCode, Throwable failure) {
        enqueue(Stage.SEND, Disposition.UNCONFIRMED, phase,
                safeToken(failure.getClass().getSimpleName()), "-",
                -1, Math.max(0, statusCode), -1, TransportRetryPolicy.isRetryable(failure),
                attemptId, 0, -1, 0, 0, 0);
    }

    // Called by JNI on the originating thread. No producer lock is taken here.
    void reportNative(String stageName, String dispositionName, String reason, String errorCode,
            String requestId, int nativeCode, int httpCode, int transportCode, boolean retryable,
            long attemptId, int attemptCount, long retryDelayMs, long startId, long endId, long affectedCount,
            boolean addFailure) {
        // Must mark before throttling or queueing so LogProducerClient.addLog does not emit a
        // synthetic ADD_RESULT_UNCONFIRMED when the real native admission failure was throttled.
        if (addFailure && Boolean.FALSE.equals(reportedAddFailure.get())) {
            reportedAddFailure.set(Boolean.TRUE);
        }
        enqueue(Stage.valueOf(stageName), Disposition.valueOf(dispositionName), reason, errorCode, requestId,
                nativeCode, httpCode, transportCode, retryable, attemptId, attemptCount, retryDelayMs,
                startId, endId, affectedCount);
    }

    private void enqueue(Stage stage, Disposition disposition, String reason, String errorCode, String requestId,
            int nativeCode, int httpCode, int transportCode, boolean retryable, long attemptId, int attemptCount,
            long retryDelayMs, long startId, long endId, long affectedCount) {
        long timestamp = System.currentTimeMillis();
        if (throttleIntervalMs == 0 || isWindowExempt(stage, disposition, reason)) {
            submitTask(timestamp, stage, disposition, reason, errorCode, requestId, nativeCode, httpCode,
                    transportCode, retryable, attemptId, attemptCount, retryDelayMs, startId, endId,
                    affectedCount, 0L, null);
            return;
        }

        ThrottleKey key = new ThrottleKey(stage, disposition, reason, errorCode, httpCode, nativeCode, transportCode);
        synchronized (throttleLock) {
            long nowMs = clock.elapsedRealtimeMs();
            ThrottleEntry entry = throttleEntries.get(key);
            if (entry != null) {
                if (entry.hasWindow && nowMs >= entry.windowStartMs && (nowMs - entry.windowStartMs) < throttleIntervalMs) {
                    entry.pendingSuppressed++;
                    totalSuppressed.incrementAndGet();
                    return;
                }
                long suppressedForReport = entry.pendingSuppressed;
                if (submitTask(timestamp, stage, disposition, reason, errorCode, requestId, nativeCode, httpCode,
                        transportCode, retryable, attemptId, attemptCount, retryDelayMs, startId, endId,
                        affectedCount, suppressedForReport, entry)) {
                    entry.hasWindow = true;
                    entry.windowStartMs = nowMs;
                    entry.pendingSuppressed = 0L;
                }
                return;
            }

            ThrottleEntry fresh = new ThrottleEntry();
            if (submitTask(timestamp, stage, disposition, reason, errorCode, requestId, nativeCode, httpCode,
                    transportCode, retryable, attemptId, attemptCount, retryDelayMs, startId, endId,
                    affectedCount, 0L, fresh)) {
                fresh.hasWindow = true;
                fresh.windowStartMs = nowMs;
                if (throttleEntries.size() >= MAX_THROTTLE_KEYS) {
                    Iterator<Map.Entry<ThrottleKey, ThrottleEntry>> iterator = throttleEntries.entrySet().iterator();
                    if (iterator.hasNext()) {
                        iterator.next();
                        iterator.remove();
                    }
                }
                throttleEntries.put(key, fresh);
            }
        }
    }

    private boolean submitTask(long timestamp, Stage stage, Disposition disposition, String reason,
            String errorCode, String requestId, int nativeCode, int httpCode, int transportCode,
            boolean retryable, long attemptId, int attemptCount, long retryDelayMs, long startId, long endId,
            long affectedCount, long suppressedForReport, ThrottleEntry entry) {
        try {
            worker.execute(() -> {
                long skipped = skippedReports.getAndSet(0);
                long redelivery = entry == null ? 0L : entry.pendingRedeliverySuppressed.getAndSet(0L);
                long totalForReport = suppressedForReport + redelivery;
                try {
                    callback.onError(new LogProducerError(getProducerId(), timestamp, stage,
                            disposition, reason, errorCode, requestId, nativeCode, httpCode, transportCode,
                            retryable, attemptId, attemptCount, retryDelayMs, startId, endId, affectedCount,
                            skipped, totalForReport));
                    totalEmitted.incrementAndGet();
                } catch (RuntimeException failure) {
                    skippedReports.addAndGet(skipped + 1);
                    if (entry != null && totalForReport > 0L) {
                        entry.pendingRedeliverySuppressed.addAndGet(totalForReport);
                    }
                }
            });
            return true;
        } catch (RejectedExecutionException rejected) {
            skippedReports.incrementAndGet();
            return false;
        }
    }

    private static boolean isWindowExempt(Stage stage, Disposition disposition, String reason) {
        return stage == Stage.INITIALIZATION
                && disposition == Disposition.INITIALIZATION_RECOVERED
                && "NATIVE_CREATE_RECOVERED".equals(reason);
    }

    private static final class ThrottleEntry {
        boolean hasWindow;
        long windowStartMs;
        long pendingSuppressed;
        final AtomicLong pendingRedeliverySuppressed = new AtomicLong();
    }

    private static final class ThrottleKey {
        private final Stage stage;
        private final Disposition disposition;
        private final String reason;
        private final String errorCode;
        private final int httpCode;
        private final int nativeCode;
        private final int transportCode;
        private final int hashCode;

        ThrottleKey(Stage stage, Disposition disposition, String reason, String errorCode,
                int httpCode, int nativeCode, int transportCode) {
            this.stage = stage;
            this.disposition = disposition;
            this.reason = reason == null ? "" : reason;
            this.errorCode = errorCode == null ? "" : errorCode;
            this.httpCode = httpCode;
            this.nativeCode = nativeCode;
            this.transportCode = transportCode;
            int h = stage == null ? 0 : stage.hashCode();
            h = 31 * h + (disposition == null ? 0 : disposition.hashCode());
            h = 31 * h + this.reason.hashCode();
            h = 31 * h + this.errorCode.hashCode();
            h = 31 * h + httpCode;
            h = 31 * h + nativeCode;
            h = 31 * h + transportCode;
            this.hashCode = h;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof ThrottleKey)) {
                return false;
            }
            ThrottleKey that = (ThrottleKey) other;
            return httpCode == that.httpCode
                    && nativeCode == that.nativeCode
                    && transportCode == that.transportCode
                    && stage == that.stage
                    && disposition == that.disposition
                    && reason.equals(that.reason)
                    && errorCode.equals(that.errorCode);
        }

        @Override
        public int hashCode() {
            return hashCode;
        }
    }
}
