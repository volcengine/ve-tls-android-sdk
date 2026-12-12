package com.volcengine.tls.android.producer;

import android.content.ComponentCallbacks2;

import com.volcengine.tls.android.producer.internal.NativeProducerBridge;
import com.volcengine.tls.android.producer.internal.ConfigSnapshot;
import com.volcengine.tls.android.producer.internal.JniNativeProducerBridge;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Delayed;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class LogProducerClientBridgeTest {

    @Test
    public void create_clonesConfigAndRewritesPersistentPathForSecondaryProcess() {
        LogProducerConfig config = new LogProducerConfig()
                .setEndpoint("https://tls-cn-beijing.volces.com")
                .setRegion("cn-beijing")
                .setProjectId("project-id")
                .setTopicId("topic-id")
                .setPersistent(true)
                .setPersistentFilePath("/data/user/0/demo/files/tls/producer")
                .setPersistentMaxFileCount(4)
                .setPersistentMaxFileSize(1024)
                .setPersistentMaxLogCount(1024)
                .setSendThreadCount(4);

        FakeBridge bridge = new FakeBridge();

        LogProducerClient client = LogProducerClient.forTest(config, bridge, "demo:push");
        client.addLog(new Log());
        assertEquals(1, bridge.createCalls);
        assertNotSame(config, bridge.createInputSnapshot);
        assertTrue(bridge.lastCreatePath.contains("demo_push"));
        assertEquals(1, bridge.lastSendThreadCount);
        assertEquals("/data/user/0/demo/files/tls/producer", config.getPersistentFilePath());
        assertEquals(4, config.getSendThreadCount());
    }

    @Test
    public void constructor_freezesOriginalConfigImmediately() {
        LogProducerConfig config = new LogProducerConfig()
                .setEndpoint("https://tls-cn-beijing.volces.com")
                .setRegion("cn-beijing")
                .setProjectId("project-id")
                .setTopicId("topic-id")
                .setPersistent(true)
                .setPersistentFilePath("/data/user/0/demo/files/tls/producer")
                .setPersistentMaxFileCount(4)
                .setPersistentMaxFileSize(1024)
                .setPersistentMaxLogCount(1024);

        FakeBridge bridge = new FakeBridge();
        LogProducerClient client = LogProducerClient.forTest(config, bridge, "demo");

        assertThrows(IllegalStateException.class, () -> config.setPersistent(false));

        client.addLog(new Log());
        assertTrue(bridge.createInputSnapshot.isPersistent());
    }

    @Test
    public void transientHttpRetriesAreOptInAndFrozenAtCreation() {
        LogProducerConfig config = new LogProducerConfig()
                .setEndpoint("https://tls-cn-beijing.volces.com")
                .setRegion("cn-beijing")
                .setTopicId("topic-id");
        assertFalse(config.isRetryTransientHttpResponses());
        assertFalse(new ConfigSnapshot(config, "demo").isRetryTransientHttpResponses());
        assertSame(config, config.setRetryTransientHttpResponses(true));

        FakeBridge bridge = new FakeBridge();
        LogProducerClient client = LogProducerClient.forTest(config, bridge, "demo");
        client.addLog(new Log());
        assertTrue(bridge.createInputSnapshot.isRetryTransientHttpResponses());
        assertThrows(IllegalStateException.class, () -> config.setRetryTransientHttpResponses(false));
    }

    @Test
    public void rewriteLogTimeToSendTimeIsOptInAndFrozenAtCreation() {
        LogProducerConfig config = new LogProducerConfig()
                .setEndpoint("https://tls-cn-beijing.volces.com")
                .setRegion("cn-beijing")
                .setTopicId("topic-id");
        assertFalse(config.isRewriteLogTimeToSendTime());
        assertFalse(new ConfigSnapshot(config, "demo").isRewriteLogTimeToSendTime());
        assertSame(config, config.setRewriteLogTimeToSendTime(true));

        FakeBridge bridge = new FakeBridge();
        LogProducerClient client = LogProducerClient.forTest(config, bridge, "demo");
        client.addLog(new Log());
        assertTrue(bridge.createInputSnapshot.isRewriteLogTimeToSendTime());
        assertThrows(IllegalStateException.class, () -> config.setRewriteLogTimeToSendTime(false));
    }

    @Test
    public void errorCallbackDistinguishesRejectedLogsFromBackgroundInitialization() throws Exception {
        BlockingQueue<LogProducerError> errors = new LinkedBlockingQueue<>();
        RetryingBridge bridge = new RetryingBridge(LogProducerInitializationException.Reason.WAL_LEASE_PENDING);
        ManualCreateRetryExecutor retry = new ManualCreateRetryExecutor();
        LogProducerClient client = new LogProducerClient(
                baseValidConfig().setErrorCallback(errors::add).setErrorCallbackThrottleIntervalMs(0),
                null, "demo", bridge, retry);
        try {
            assertSame(bridge.failure, assertThrows(LogProducerInitializationException.class,
                    () -> client.addLog(new Log())));
            LogProducerError first = errors.poll(2, TimeUnit.SECONDS);
            assertTrue(first != null);
            assertEquals(LogProducerError.Stage.INITIALIZATION, first.getStage());
            assertEquals(LogProducerError.Disposition.REJECTED, first.getDisposition());
            assertEquals("WAL_LEASE_PENDING", first.getReason());
            assertTrue(first.isRetryable());
            assertEquals(1, first.getAffectedCount());

            assertSame(bridge.failure, assertThrows(LogProducerInitializationException.class,
                    () -> client.addLog(new Log())));
            LogProducerError cached = errors.poll(2, TimeUnit.SECONDS);
            assertTrue(cached != null);
            assertEquals(first.getReason(), cached.getReason());
            assertEquals(1, cached.getAffectedCount());

            bridge.failure = new LogProducerInitializationException(
                    LogProducerInitializationException.Reason.WAL_OPEN_IO_ERROR);
            retry.runRetry();
            LogProducerError second = errors.poll(2, TimeUnit.SECONDS);
            assertTrue(second != null);
            assertEquals(first.getProducerId(), second.getProducerId());
            assertEquals("WAL_OPEN_IO_ERROR", second.getReason());
            assertEquals(0, second.getAffectedCount());

            bridge.failure = null;
            retry.runRetry();
            LogProducerError recovered = errors.poll(2, TimeUnit.SECONDS);
            assertTrue(recovered != null);
            assertEquals(first.getProducerId(), recovered.getProducerId());
            assertEquals(LogProducerError.Disposition.INITIALIZATION_RECOVERED, recovered.getDisposition());
            assertEquals("NATIVE_CREATE_RECOVERED", recovered.getReason());
            assertEquals(0, recovered.getAffectedCount());

            client.addLog(new Log());
            assertEquals(1, bridge.addCalls);
            assertEquals(null, errors.poll(100, TimeUnit.MILLISECONDS));
        } finally {
            client.destroyLogProducer();
            assertTrue(client.awaitDestroy(1000));
        }
    }

    @Test
    public void errorCallbackQueueReportsOverflowWithoutBlockingRejection() throws Exception {
        CountDownLatch unblock = new CountDownLatch(1);
        BlockingQueue<LogProducerError> errors = new LinkedBlockingQueue<>();
        LogProducerClient client = LogProducerClient.forTest(baseValidConfig()
                .setErrorCallbackThrottleIntervalMs(0)
                .setErrorCallback(error -> {
                    errors.add(error);
                    try {
                        unblock.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }), new FakeBridge(), "demo");
        client.destroyLogProducer();
        try {
            assertThrows(IllegalStateException.class, () -> client.addLog(new Log()));
            LogProducerError first = errors.poll(2, TimeUnit.SECONDS);
            assertTrue(first != null);
            assertEquals("PRODUCER_CLOSED", first.getReason());
            for (int i = 0; i < 65; i++) {
                assertThrows(IllegalStateException.class, () -> client.addLog(new Log()));
            }
        } finally {
            unblock.countDown();
        }
        LogProducerError next = errors.poll(2, TimeUnit.SECONDS);
        assertTrue(next != null);
        assertEquals(1, next.getSkippedReports());
    }

    @Test
    public void errorCallbackThrottleIsIsolatedPerClientAndZeroWithoutCallback() throws Exception {
        BlockingQueue<LogProducerError> errorsA = new LinkedBlockingQueue<>();
        BlockingQueue<LogProducerError> errorsB = new LinkedBlockingQueue<>();
        LogProducerClient clientNoCb = LogProducerClient.forTest(baseValidConfig(), new FakeBridge(), "demo");
        assertEquals(0L, clientNoCb.getSuppressedErrorCallbackCount());

        LogProducerClient clientA = LogProducerClient.forTest(baseValidConfig()
                .setRewriteLogTimeToSendTime(true)
                .setErrorCallback(errorsA::add), new FakeBridge(), "demo");
        LogProducerClient clientB = LogProducerClient.forTest(baseValidConfig()
                .setErrorCallback(errorsB::add), new FakeBridge(), "demo");

        clientA.destroyLogProducer();
        clientB.destroyLogProducer();
        clientNoCb.destroyLogProducer();

        // Trigger 3 identical PRODUCER_CLOSED errors on clientA -> 1 emitted, 2 suppressed (default 1h).
        for (int i = 0; i < 3; i++) {
            assertThrows(IllegalStateException.class, () -> clientA.addLog(new Log()));
        }
        LogProducerError firstA = errorsA.poll(2, TimeUnit.SECONDS);
        assertTrue(firstA != null);
        assertEquals("PRODUCER_CLOSED", firstA.getReason());
        assertEquals(0L, firstA.getSuppressedReports());
        assertEquals(null, errorsA.poll(100, TimeUnit.MILLISECONDS));
        assertEquals(2L, clientA.getSuppressedErrorCallbackCount());

        // Client B is completely independent and still emits its first PRODUCER_CLOSED immediately.
        assertThrows(IllegalStateException.class, () -> clientB.addLog(new Log()));
        LogProducerError firstB = errorsB.poll(2, TimeUnit.SECONDS);
        assertTrue(firstB != null);
        assertEquals("PRODUCER_CLOSED", firstB.getReason());
        assertEquals(0L, clientB.getSuppressedErrorCallbackCount());
    }

    @Test
    public void create_doesNotRewritePersistentPathForMainProcess() {
        LogProducerConfig config = new LogProducerConfig()
                .setEndpoint("https://tls-cn-beijing.volces.com")
                .setRegion("cn-beijing")
                .setTopicId("topic-id")
                .setPersistent(true)
                .setPersistentFilePath("/data/user/0/demo/files/tls/producer")
                .setPersistentMaxFileCount(4)
                .setPersistentMaxFileSize(1024)
                .setPersistentMaxLogCount(1024)
                .setSendThreadCount(8);

        FakeBridge bridge = new FakeBridge();

        LogProducerClient client = LogProducerClient.forTest(config, bridge, "demo");
        client.addLog(new Log());
        assertEquals("/data/user/0/demo/files/tls/producer", bridge.lastCreatePath);
        assertEquals(1, bridge.lastSendThreadCount);
    }

    @Test
    public void create_passesTagOrderAndDuplicatesToSnapshot() {
        LogProducerConfig config = new LogProducerConfig()
                .setEndpoint("https://tls-cn-beijing.volces.com")
                .setRegion("cn-beijing")
                .setProjectId("project-id")
                .setTopicId("topic-id")
                .addTag("region", "cn-beijing")
                .addTag("region", "cn-shanghai")
                .addTag("role", "producer");

        FakeBridge bridge = new FakeBridge();
        LogProducerClient client = LogProducerClient.forTest(config, bridge, "demo");
        client.addLog(new Log());

        assertEquals(3, bridge.lastTagCount);
        assertArrayEquals(new String[]{"region", "region", "role"}, bridge.lastTagKeys);
        assertArrayEquals(new String[]{"cn-beijing", "cn-shanghai", "producer"}, bridge.lastTagValues);
        assertEquals("region", bridge.createInputSnapshot.getTagKey(1));
        assertEquals("cn-shanghai", bridge.createInputSnapshot.getTagValue(1));
    }

    @Test
    public void updateEndpointAndResetSecurityTokenAreForwardedToBridge() {
        FakeBridge bridge = new FakeBridge();
        LogProducerClient client = LogProducerClient.forTest(
                new LogProducerConfig()
                        .setEndpoint("old-endpoint")
                        .setRegion("old-region")
                        .setTopicId("old-topic")
                        .setProjectId("project-id"),
                bridge,
                "demo");

        client.updateEndpoint("new-endpoint", "new-region", "new-topic");
        assertEquals("new-endpoint", bridge.lastEndpoint);
        assertEquals("new-region", bridge.lastRegion);
        assertEquals("new-topic", bridge.lastTopicId);

        client.resetSecurityToken("new-ak", "new-secret", "new-token");
        assertEquals("new-ak", bridge.lastAccessKeyId);
        assertEquals("new-secret", bridge.lastAccessKeySecret);
        assertEquals("new-token", bridge.lastSecurityToken);
    }

    @Test
    public void destroyLogProducer_rejectsAddLog() {
        FakeBridge bridge = new FakeBridge();
        LogProducerClient client = LogProducerClient.forTest(baseValidConfig(), bridge, "demo");

        client.destroyLogProducer();
        assertEquals(0, bridge.destroyCalls);

        assertThrows(IllegalStateException.class, () -> client.addLog(new Log()));
    }

    @Test
    public void destroyLogProducer_rejectsUpdateEndpointAndResetSecurityToken() {
        FakeBridge bridge = new FakeBridge();
        LogProducerClient client = LogProducerClient.forTest(baseValidConfig(), bridge, "demo");

        client.destroyLogProducer();

        assertThrows(IllegalStateException.class, () -> client.updateEndpoint("e", "r", "t"));
        assertThrows(IllegalStateException.class, () -> client.resetSecurityToken("ak", "sk", "token"));
    }

    @Test
    public void destroyLogProducer_prefersSplitWaitsWhenConfigured() {
        FakeBridge bridge = new FakeBridge();
        LogProducerClient client = LogProducerClient.forTest(
                baseValidConfig()
                        .setDestroyFlusherWaitMs(2)
                        .setDestroySenderWaitMs(3),
                bridge,
                "demo");

        client.addLog(new Log());
        client.destroyLogProducer();
        assertTrue(awaitDestroy(client, 1000));

        assertEquals(1, bridge.destroyCalls);
        assertTrue(bridge.destroyWaitSplitEnabled);
        assertEquals(0, bridge.destroyWaitMs);
        assertEquals(2, bridge.destroyFlusherWaitMs);
        assertEquals(3, bridge.destroySenderWaitMs);
    }

    @Test
    public void concurrentFirstAccess_createsProducerOnlyOnce() throws Exception {
        BlockingCreateBridge bridge = new BlockingCreateBridge();
        LogProducerClient client = LogProducerClient.forTest(baseValidConfig(), bridge, "demo");
        CountDownLatch start = new CountDownLatch(1);

        Thread first = new Thread(() -> awaitAndRun(start, () -> client.updateEndpoint("e1", "r1", "t1")));
        Thread second = new Thread(() -> awaitAndRun(start, () -> client.updateEndpoint("e2", "r2", "t2")));

        first.start();
        second.start();
        start.countDown();

        assertTrue(bridge.firstCreateEntered.await(1, TimeUnit.SECONDS));
        assertFalse("second thread should wait for the first create to finish",
                bridge.secondCreateEntered.await(200, TimeUnit.MILLISECONDS));

        bridge.releaseCreate.countDown();
        first.join(1000);
        second.join(1000);

        assertEquals(1, bridge.createCalls);
        assertEquals(2, bridge.updateEndpointCalls.get());
    }

    @Test
    public void destroyLogProducer_waitsForInflightBridgeCall() throws Exception {
        BlockingUpdateBridge bridge = new BlockingUpdateBridge();
        LogProducerClient client = LogProducerClient.forTest(
                baseValidConfig().setDestroyWaitMs(1),
                bridge,
                "demo");
        client.addLog(new Log());

        Thread updateThread = new Thread(() -> client.updateEndpoint("e1", "r1", "t1"));
        updateThread.start();

        assertTrue(bridge.updateEntered.await(1, TimeUnit.SECONDS));

        Thread destroyThread = new Thread(client::destroyLogProducer);
        destroyThread.start();

        assertFalse("destroy must not run while updateEndpoint is still in flight",
                bridge.destroyEntered.await(200, TimeUnit.MILLISECONDS));

        bridge.releaseUpdate.countDown();
        updateThread.join(1000);
        destroyThread.join(1000);
        assertTrue(awaitDestroy(client, 1000));

        assertEquals(1, bridge.destroyCalls);
        assertFalse(bridge.destroyWaitSplitEnabled);
        assertEquals(1, bridge.destroyWaitMs);
        assertEquals(0, bridge.destroyFlusherWaitMs);
        assertEquals(0, bridge.destroySenderWaitMs);
    }

    @Test
    public void explicitOpenCreatesBeforeReportingReadyWithoutAddingALog() {
        RetryingBridge bridge = new RetryingBridge(null);
        ManualCreateRetryExecutor worker = new ManualCreateRetryExecutor();
        LogProducerClient client = new LogProducerClient(baseValidConfig(), null, "demo", bridge, worker);
        List<Runnable> callbacks = new ArrayList<>();
        List<LogProducerClient> opened = new ArrayList<>();

        worker.execute(() -> client.openOnWorker(null, callbacks::add, (producer, error) -> {
            assertEquals(null, error);
            opened.add(producer);
        }));
        assertEquals(0, bridge.createCalls);
        assertTrue(callbacks.isEmpty());

        worker.runNext();
        assertEquals(1, bridge.createCalls);
        assertEquals(0, bridge.addCalls);
        assertTrue(opened.isEmpty());
        assertEquals(1, callbacks.size());
        callbacks.remove(0).run();
        assertEquals(Arrays.asList(client), opened);

        client.addLog(new Log());
        assertEquals(1, bridge.createCalls);
        assertEquals(1, bridge.addCalls);
        client.destroyLogProducer();
        assertTrue(client.awaitDestroy(1000));
    }

    @Test
    public void explicitOpenReportsRetryableFailureOnceWithoutLeavingARetryBehind() throws Exception {
        RetryingBridge bridge = new RetryingBridge(LogProducerInitializationException.Reason.WAL_LOCK_BUSY);
        ManualCreateRetryExecutor worker = new ManualCreateRetryExecutor();
        BlockingQueue<LogProducerError> reports = new LinkedBlockingQueue<>();
        LogProducerClient client = new LogProducerClient(
                baseValidConfig().setErrorCallback(reports::add), null, "demo", bridge, worker);
        List<RuntimeException> failures = new ArrayList<>();

        worker.execute(() -> client.openOnWorker(null, Runnable::run, (producer, error) -> {
            assertEquals(null, producer);
            failures.add(error);
        }));
        worker.runNext();

        assertEquals(Arrays.asList(bridge.failure), failures);
        assertEquals(1, bridge.createCalls);
        assertTrue(worker.delaysMs.isEmpty());
        LogProducerError report = reports.poll(2, TimeUnit.SECONDS);
        assertTrue(report != null);
        assertEquals(LogProducerError.Stage.INITIALIZATION, report.getStage());
        assertEquals("WAL_LOCK_BUSY", report.getReason());
        assertEquals(0, report.getAffectedCount());
    }

    @Test
    public void appVisibilityDispatchesOncePerTransitionAndSkipsClosedProducer() {
        FakeBridge bridge = new FakeBridge();
        ManualCreateRetryExecutor worker = new ManualCreateRetryExecutor();
        LogProducerClient client = new LogProducerClient(baseValidConfig(), null, "demo", bridge, worker);
        ProducerAppLifecycle lifecycle = new ProducerAppLifecycle(null,
                () -> client.dispatchAppVisibility(false), () -> client.dispatchAppVisibility(true));

        worker.execute(() -> client.openOnWorker(null, Runnable::run, (producer, error) -> assertSame(client, producer)));
        worker.runNext();
        lifecycle.onActivityStarted(null);
        lifecycle.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW);
        lifecycle.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN);
        lifecycle.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN);
        lifecycle.onActivityStarted(null);
        lifecycle.onActivityStarted(null);

        assertEquals(2, worker.tasks.size());
        assertTrue(bridge.lifecycleEvents.isEmpty());
        worker.runNext();
        worker.runNext();
        assertEquals(Arrays.asList(false, true), bridge.lifecycleEvents);
        assertEquals(bridge.lastCreateHandle, bridge.lifecycleHandle);
        assertEquals(1, bridge.createCalls);

        lifecycle.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN);
        client.destroyLogProducer();
        worker.runNext();
        assertTrue(client.awaitDestroy(1000));
        assertEquals(Arrays.asList(false, true), bridge.lifecycleEvents);
    }

    @Test
    public void createFailure_locksClientAndPreservesOriginalReason() {
        CreateFailingBridge bridge = new CreateFailingBridge();
        LogProducerClient client = LogProducerClient.forTest(baseValidConfig(), bridge, "demo");

        IllegalStateException first = assertThrows(IllegalStateException.class, () -> client.addLog(new Log()));
        IllegalStateException second = assertThrows(IllegalStateException.class, () -> client.updateEndpoint("e", "r", "t"));
        IllegalStateException third = assertThrows(IllegalStateException.class, () -> client.resetSecurityToken("ak", "sk", "token"));

        assertEquals("main-thread callback mode unavailable", first.getMessage());
        assertEquals("main-thread callback mode unavailable", second.getMessage());
        assertEquals("main-thread callback mode unavailable", third.getMessage());
        assertEquals(1, bridge.createCalls);
    }

    @Test
    public void transientCreateFailure_retriesWithoutAnAddAndCapsBackoff() {
        RetryingBridge bridge = new RetryingBridge(LogProducerInitializationException.Reason.WAL_LOCK_BUSY);
        ManualCreateRetryExecutor executor = new ManualCreateRetryExecutor();
        LogProducerClient client = new LogProducerClient(baseValidConfig(), null, "demo", bridge, executor);
        assertEquals(0, bridge.createCalls);

        LogProducerInitializationException busy = assertThrows(
                LogProducerInitializationException.class, () -> client.addLog(new Log()));
        assertTrue(busy.isRetryable());
        assertSame(busy, assertThrows(LogProducerInitializationException.class, () -> client.addLog(new Log())));
        assertEquals(1, bridge.createCalls);
        assertEquals(0, bridge.addCalls);

        bridge.failure = new LogProducerInitializationException(LogProducerInitializationException.Reason.WAL_LEASE_PENDING);
        for (int i = 0; i < 6; i++) {
            executor.runRetry();
        }
        assertSame(bridge.failure, assertThrows(LogProducerInitializationException.class, () -> client.addLog(new Log())));
        assertEquals(Arrays.asList(250L, 500L, 1000L, 2000L, 4000L, 5000L, 5000L), executor.delaysMs);
        assertEquals(7, bridge.createCalls);

        bridge.failure = null;
        executor.runRetry();
        assertEquals(8, bridge.createCalls);
        assertEquals(0, bridge.addCalls);
        client.addLog(new Log());
        assertEquals(8, bridge.createCalls);
        assertEquals(1, bridge.addCalls);
        client.destroyLogProducer();
        assertTrue(client.awaitDestroy(1000));
        assertEquals(1, bridge.destroyCalls);
    }

    @Test
    public void walOpenIoFailure_mapsStatusAndRecoversWithoutAnotherClientCall() throws Exception {
        Method toReason = JniNativeProducerBridge.class.getDeclaredMethod("toCreateFailureReason", int.class);
        toReason.setAccessible(true);
        LogProducerInitializationException.Reason reason =
                (LogProducerInitializationException.Reason) toReason.invoke(null, 7);
        assertSame(LogProducerInitializationException.Reason.WAL_OPEN_IO_ERROR, reason);
        assertSame(LogProducerInitializationException.Reason.WAL_OPEN_FAILED, toReason.invoke(null, 5));
        assertSame(LogProducerInitializationException.Reason.WAL_RECOVERY_FAILED, toReason.invoke(null, 6));

        RetryingBridge bridge = new RetryingBridge(reason);
        ManualCreateRetryExecutor executor = new ManualCreateRetryExecutor();
        LogProducerClient client = new LogProducerClient(baseValidConfig(), null, "demo", bridge, executor);
        Log rejected = new Log();
        LogProducerInitializationException failure = assertThrows(
                LogProducerInitializationException.class, () -> client.addLog(rejected));
        assertEquals(reason, failure.getReason());
        assertTrue(failure.isRetryable());
        assertEquals(1, bridge.createCalls);
        assertEquals(0, bridge.addCalls);
        assertEquals(Arrays.asList(250L), executor.delaysMs);

        executor.runRetry();
        assertEquals(2, bridge.createCalls);
        assertEquals(0, bridge.addCalls);
        assertEquals(Arrays.asList(250L, 500L), executor.delaysMs);

        bridge.failure = null;
        executor.runRetry();
        assertEquals(3, bridge.createCalls);
        assertEquals(0, bridge.addCalls);

        client.addLog(rejected);
        assertEquals(3, bridge.createCalls);
        assertEquals(1, bridge.addCalls);
        assertSame(rejected, bridge.lastAddedLog);
        client.destroyLogProducer();
        assertTrue(client.awaitDestroy(1000));
    }

    @Test
    public void permanentCreateFailure_stopsPendingRetries() {
        for (LogProducerInitializationException.Reason reason : Arrays.asList(
                LogProducerInitializationException.Reason.NATIVE_SETUP_FAILED,
                LogProducerInitializationException.Reason.INVALID_CONFIG,
                LogProducerInitializationException.Reason.WAL_OPEN_FAILED,
                LogProducerInitializationException.Reason.WAL_RECOVERY_FAILED)) {
            RetryingBridge bridge = new RetryingBridge(LogProducerInitializationException.Reason.WAL_LEASE_PENDING);
            ManualCreateRetryExecutor executor = new ManualCreateRetryExecutor();
            LogProducerClient client = new LogProducerClient(baseValidConfig(), null, "demo", bridge, executor);
            assertThrows(LogProducerInitializationException.class, () -> client.addLog(new Log()));

            bridge.failure = new LogProducerInitializationException(reason);
            executor.runRetry();
            LogProducerInitializationException failure = assertThrows(
                    LogProducerInitializationException.class, () -> client.addLog(new Log()));
            assertSame(bridge.failure, failure);
            assertFalse(failure.isRetryable());
            assertEquals(Arrays.asList(250L), executor.delaysMs);
            assertEquals(2, bridge.createCalls);
            assertEquals(0, bridge.addCalls);
        }
    }

    @Test
    public void destroyBeforeCreateRetry_cancelsPendingAttempt() {
        RetryingBridge bridge = new RetryingBridge(LogProducerInitializationException.Reason.WAL_LOCK_BUSY);
        ManualCreateRetryExecutor executor = new ManualCreateRetryExecutor();
        LogProducerClient client = new LogProducerClient(baseValidConfig(), null, "demo", bridge, executor);
        assertThrows(LogProducerInitializationException.class, () -> client.addLog(new Log()));

        client.destroyLogProducer();
        assertTrue(client.awaitDestroy(1000));
        assertTrue(executor.pending.isCancelled());
        executor.runRetry();
        assertEquals(1, bridge.createCalls);
        assertEquals(0, bridge.destroyCalls);
    }

    @Test
    public void destroyLogProducer_awaitDestroyReturnsWithinTimeoutAndUsesNonDaemonWorker() throws Exception {
        BlockingDestroyBridge bridge = new BlockingDestroyBridge();
        LogProducerClient client = LogProducerClient.forTest(
                baseValidConfig().setDestroyFlusherWaitMs(2).setDestroySenderWaitMs(3),
                bridge,
                "demo");
        client.addLog(new Log());

        client.destroyLogProducer();
        assertTrue(bridge.destroyEntered.await(1, TimeUnit.SECONDS));
        assertFalse(bridge.destroyThreadDaemon);
        String stderr = captureStderr(() -> assertFalse(awaitDestroy(client, 50)));
        assertTrue(stderr.contains("destroy wait timed out after 50ms"));

        bridge.releaseDestroy.countDown();

        assertTrue(awaitDestroy(client, 1000));
        assertEquals(1, bridge.destroyCalls);
        assertTrue(bridge.destroyWaitSplitEnabled);
        assertEquals(0, bridge.destroyWaitMs);
        assertEquals(2, bridge.destroyFlusherWaitMs);
        assertEquals(3, bridge.destroySenderWaitMs);
    }

    private static void awaitAndRun(CountDownLatch start, Runnable action) {
        try {
            assertTrue(start.await(1, TimeUnit.SECONDS));
            action.run();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static boolean awaitDestroy(LogProducerClient client, long timeoutMs) {
        try {
            Method method = LogProducerClient.class.getDeclaredMethod("awaitDestroy", long.class);
            method.setAccessible(true);
            return (Boolean) method.invoke(client, timeoutMs);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static String captureStderr(Runnable action) {
        PrintStream original = System.err;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        PrintStream capture = new PrintStream(buffer, true);
        try {
            System.setErr(capture);
            action.run();
            capture.flush();
            return buffer.toString();
        } finally {
            System.setErr(original);
            capture.close();
        }
    }

    private static LogProducerConfig baseValidConfig() {
        return new LogProducerConfig()
                .setEndpoint("https://tls-cn-beijing.volces.com")
                .setRegion("cn-beijing")
                .setTopicId("topic-id");
    }

    private static class FakeBridge implements NativeProducerBridge {
        protected int createCalls;
        private long lastCreateHandle;
        private String lastCreatePath;
        private int lastSendThreadCount;
        private ConfigSnapshot createInputSnapshot;
        private int lastTagCount;
        private String[] lastTagKeys;
        private String[] lastTagValues;
        protected long destroyCalls;
        protected int destroyWaitMs;
        protected int destroyFlusherWaitMs;
        protected int destroySenderWaitMs;
        protected boolean destroyWaitSplitEnabled;
        private String lastEndpoint;
        private String lastRegion;
        private String lastTopicId;
        private String lastAccessKeyId;
        private String lastAccessKeySecret;
        private String lastSecurityToken;
        private final List<Boolean> lifecycleEvents = new ArrayList<>();
        private long lifecycleHandle;

        @Override
        public void onAppVisibility(long producerHandle, boolean foreground) {
            lifecycleHandle = producerHandle;
            lifecycleEvents.add(foreground);
        }

        @Override
        public long create(ConfigSnapshot config, LogProducerCallback callback) {
            createCalls++;
            createInputSnapshot = config;
            lastCreatePath = config.getPersistentFilePath();
            lastSendThreadCount = config.getSendThreadCount();
            lastTagCount = config.getTagCount();
            lastTagKeys = new String[lastTagCount];
            lastTagValues = new String[lastTagCount];
            for (int i = 0; i < lastTagCount; i++) {
                lastTagKeys[i] = config.getTagKey(i);
                lastTagValues[i] = config.getTagValue(i);
            }
            lastCreateHandle = 1000L + createCalls;
            return lastCreateHandle;
        }

        @Override
        public void updateEndpoint(long producerHandle, String endpoint, String region, String topicId) {
            lastEndpoint = endpoint;
            lastRegion = region;
            lastTopicId = topicId;
        }

        @Override
        public void resetSecurityToken(long producerHandle, String accessKeyId, String accessKeySecret, String securityToken) {
            lastAccessKeyId = accessKeyId;
            lastAccessKeySecret = accessKeySecret;
            lastSecurityToken = securityToken;
        }

        @Override
        public void addLog(long producerHandle, Log log) {
            // no-op
        }

        @Override
        public void addLog(long producerHandle, Log log, int flush) {
            // no-op
        }

        @Override
        public void destroy(long producerHandle, int destroyWaitMs, int destroyFlusherWaitMs, int destroySenderWaitMs, boolean destroyWaitSplitEnabled) {
            destroyCalls++;
            this.destroyWaitMs = destroyWaitMs;
            this.destroyFlusherWaitMs = destroyFlusherWaitMs;
            this.destroySenderWaitMs = destroySenderWaitMs;
            this.destroyWaitSplitEnabled = destroyWaitSplitEnabled;
        }

    }

    private static final class BlockingCreateBridge extends FakeBridge {
        private final CountDownLatch firstCreateEntered = new CountDownLatch(1);
        private final CountDownLatch secondCreateEntered = new CountDownLatch(1);
        private final CountDownLatch releaseCreate = new CountDownLatch(1);
        private final AtomicInteger updateEndpointCalls = new AtomicInteger();

        @Override
        public long create(ConfigSnapshot config, LogProducerCallback callback) {
            long handle = super.create(config, callback);
            if (createCalls == 1) {
                firstCreateEntered.countDown();
            } else if (createCalls == 2) {
                secondCreateEntered.countDown();
            }
            try {
                assertTrue(releaseCreate.await(1, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            return handle;
        }

        @Override
        public void updateEndpoint(long producerHandle, String endpoint, String region, String topicId) {
            updateEndpointCalls.incrementAndGet();
            super.updateEndpoint(producerHandle, endpoint, region, topicId);
        }
    }

    private static final class BlockingUpdateBridge extends FakeBridge {
        private final CountDownLatch updateEntered = new CountDownLatch(1);
        private final CountDownLatch releaseUpdate = new CountDownLatch(1);
        private final CountDownLatch destroyEntered = new CountDownLatch(1);
        private final AtomicInteger updateEndpointCalls = new AtomicInteger();

        BlockingUpdateBridge() {
        }

        @Override
        public void updateEndpoint(long producerHandle, String endpoint, String region, String topicId) {
            updateEndpointCalls.incrementAndGet();
            updateEntered.countDown();
            try {
                assertTrue(releaseUpdate.await(1, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            super.updateEndpoint(producerHandle, endpoint, region, topicId);
        }

        @Override
        public void destroy(long producerHandle, int destroyWaitMs, int destroyFlusherWaitMs, int destroySenderWaitMs, boolean destroyWaitSplitEnabled) {
            destroyEntered.countDown();
            super.destroy(producerHandle, destroyWaitMs, destroyFlusherWaitMs, destroySenderWaitMs, destroyWaitSplitEnabled);
        }
    }

    private static final class BlockingDestroyBridge extends FakeBridge {
        private final CountDownLatch destroyEntered = new CountDownLatch(1);
        private final CountDownLatch releaseDestroy = new CountDownLatch(1);
        private volatile boolean destroyThreadDaemon = true;

        @Override
        public void destroy(long producerHandle, int destroyWaitMs, int destroyFlusherWaitMs, int destroySenderWaitMs, boolean destroyWaitSplitEnabled) {
            destroyThreadDaemon = Thread.currentThread().isDaemon();
            destroyEntered.countDown();
            try {
                assertTrue(releaseDestroy.await(1, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            super.destroy(producerHandle, destroyWaitMs, destroyFlusherWaitMs, destroySenderWaitMs, destroyWaitSplitEnabled);
        }
    }

    private static final class CreateFailingBridge extends FakeBridge {
        @Override
        public long create(ConfigSnapshot config, LogProducerCallback callback) {
            createCalls++;
            throw new IllegalStateException("main-thread callback mode unavailable");
        }
    }

    private static final class RetryingBridge extends FakeBridge {
        private LogProducerInitializationException failure;
        private int addCalls;
        private Log lastAddedLog;

        RetryingBridge(LogProducerInitializationException.Reason reason) {
            failure = reason == null ? null : new LogProducerInitializationException(reason);
        }

        @Override
        public long create(ConfigSnapshot config, LogProducerCallback callback) {
            if (failure != null) {
                createCalls++;
                throw failure;
            }
            return super.create(config, callback);
        }

        @Override
        public void addLog(long producerHandle, Log log, int flush) {
            addCalls++;
            lastAddedLog = log;
        }
    }

    private static final class ManualCreateRetryExecutor extends ScheduledThreadPoolExecutor {
        private final List<Long> delaysMs = new ArrayList<>();
        private final List<Runnable> tasks = new ArrayList<>();
        private ManualRetryTask pending;

        ManualCreateRetryExecutor() {
            super(1);
        }

        @Override
        public void execute(Runnable command) {
            tasks.add(command);
        }

        void runNext() {
            tasks.remove(0).run();
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            assertTrue("only one retry may be pending", pending == null);
            long delayMs = unit.toMillis(delay);
            delaysMs.add(delayMs);
            pending = new ManualRetryTask(command, delayMs);
            return pending;
        }

        void runRetry() {
            assertTrue("retry was not scheduled", pending != null);
            ManualRetryTask task = pending;
            pending = null;
            task.run();
        }
    }

    private static final class ManualRetryTask extends FutureTask<Void> implements ScheduledFuture<Void> {
        private final long delayMs;

        ManualRetryTask(Runnable command, long delayMs) {
            super(command, null);
            this.delayMs = delayMs;
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return unit.convert(delayMs, TimeUnit.MILLISECONDS);
        }

        @Override
        public int compareTo(Delayed other) {
            return Long.compare(getDelay(TimeUnit.MILLISECONDS), other.getDelay(TimeUnit.MILLISECONDS));
        }
    }
}
