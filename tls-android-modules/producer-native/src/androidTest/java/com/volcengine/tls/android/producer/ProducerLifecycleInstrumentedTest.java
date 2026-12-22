package com.volcengine.tls.android.producer;

import android.app.Application;
import android.os.Looper;
import android.os.SystemClock;

import androidx.test.platform.app.InstrumentationRegistry;

import com.volcengine.tls.android.producer.internal.NativeProducerBridge;

import junit.framework.TestCase;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

public final class ProducerLifecycleInstrumentedTest extends TestCase {

    public void testExplicitOpenReturnsReadyClientOnMainWithoutSubmittingALog() throws Exception {
        Application application = (Application) InstrumentationRegistry.getInstrumentation()
                .getTargetContext().getApplicationContext();
        CountDownLatch completion = new CountDownLatch(1);
        LogProducerClient[] opened = new LogProducerClient[1];
        RuntimeException[] openError = new RuntimeException[1];
        Thread[] callbackThread = new Thread[1];
        LogProducerConfig config = new LogProducerConfig()
                .setEndpoint("https://example.invalid")
                .setRegion("cn-beijing")
                .setProjectId("test-project")
                .setTopicId("test-topic")
                .setAccessKeyId("test-ak")
                .setAccessKeySecret("test-sk");

        LogProducerClient.open(application, config, null, (client, error) -> {
            opened[0] = client;
            openError[0] = error;
            callbackThread[0] = Thread.currentThread();
            completion.countDown();
        });

        assertTrue(completion.await(5, TimeUnit.SECONDS));
        assertNull(openError[0]);
        assertNotNull(opened[0]);
        assertSame(Looper.getMainLooper().getThread(), callbackThread[0]);
        opened[0].destroyLogProducer();
        assertTrue(opened[0].awaitDestroy(1000));
    }

    public void testExplicitOpenConfigurationFailureReportsErrorCallback() throws Exception {
        BlockingQueue<LogProducerError> reports = new LinkedBlockingQueue<>();
        BlockingQueue<RuntimeException> completion = new LinkedBlockingQueue<>();
        LogProducerConfig config = new LogProducerConfig().setPersistent(true)
                .setProducerId("open-requires-application")
                .setErrorCallback(reports::add);

        LogProducerClient.open(null, config, null, (client, error) -> completion.add(error));

        assertTrue(completion.poll(5, TimeUnit.SECONDS) instanceof IllegalArgumentException);
        LogProducerError report = reports.poll(5, TimeUnit.SECONDS);
        assertNotNull(report);
        assertEquals(LogProducerError.Stage.INITIALIZATION, report.getStage());
        assertEquals("INVALID_CONFIG", report.getReason());
        assertEquals(0L, report.getAffectedCount());
    }

    public void testDestroyWaitIsBoundedOnDevice() throws Exception {
        BlockingDestroyBridge bridge = new BlockingDestroyBridge();
        LogProducerClient client = new LogProducerClient(
                new LogProducerConfig()
                        .setEndpoint("https://tls-cn-beijing.volces.com")
                        .setRegion("cn-beijing")
                        .setTopicId("topic-id")
                        .setDestroyFlusherWaitMs(2)
                        .setDestroySenderWaitMs(3),
                null,
                "androidTest",
                bridge);
        client.addLog(new Log());

        client.destroyLogProducer();
        assertTrue(bridge.destroyEntered.await(1, TimeUnit.SECONDS));
        assertFalse(bridge.destroyThreadDaemon);

        long waitStartMs = SystemClock.elapsedRealtime();
        assertFalse(client.awaitDestroy(50));
        long waitedMs = SystemClock.elapsedRealtime() - waitStartMs;
        assertTrue("destroy wait should remain bounded", waitedMs < 500);

        bridge.releaseDestroy.countDown();

        assertTrue(client.awaitDestroy(1000));
        assertEquals(1L, bridge.destroyCalls);
        assertTrue(bridge.destroyWaitSplitEnabled);
        assertEquals(0, bridge.destroyWaitMs);
        assertEquals(2, bridge.destroyFlusherWaitMs);
        assertEquals(3, bridge.destroySenderWaitMs);
    }

    public void testCallbackDispatcherPostsToMainLooper() throws Exception {
        CountDownLatch callbackCompleted = new CountDownLatch(1);
        Thread[] callbackThread = new Thread[1];
        LogProducerResult[] callbackResult = new LogProducerResult[1];
        LogProducerCallback callback = result -> {
            callbackThread[0] = Thread.currentThread();
            callbackResult[0] = result;
            callbackCompleted.countDown();
        };

        Object dispatcher = newCallbackDispatcher(callback, false);
        Thread senderThread = new Thread(() -> dispatchCompletion(dispatcher), "callback-dispatch-test");
        senderThread.start();
        senderThread.join(1000);

        assertTrue(callbackCompleted.await(5, TimeUnit.SECONDS));
        assertNotNull(callbackThread[0]);
        assertSame(Looper.getMainLooper().getThread(), callbackThread[0]);
        assertNotNull(callbackResult[0]);
        assertTrue(callbackResult[0].isRetryable());
        assertEquals(11L, callbackResult[0].getStartId());
        assertEquals(12L, callbackResult[0].getEndId());
    }

    private static Object newCallbackDispatcher(LogProducerCallback callback, boolean callbackFromSenderThread) throws Exception {
        Class<?> dispatcherClass = Class.forName("com.volcengine.tls.android.producer.internal.CallbackDispatcher");
        Constructor<?> constructor = dispatcherClass.getDeclaredConstructor(LogProducerCallback.class, boolean.class);
        constructor.setAccessible(true);
        return constructor.newInstance(callback, callbackFromSenderThread);
    }

    private static void dispatchCompletion(Object dispatcher) {
        try {
            Method dispatch = dispatcher.getClass().getDeclaredMethod(
                    "dispatch",
                    int.class,
                    int.class,
                    String.class,
                    String.class,
                    String.class,
                    int.class,
                    int.class,
                    boolean.class,
                    long.class,
                    long.class,
                    long.class,
                    long.class);
            dispatch.setAccessible(true);
            dispatch.invoke(
                    dispatcher,
                    2,
                    500,
                    "request-id",
                    "ServerBusy",
                    "retry later",
                    0,
                    0,
                    true,
                    1L,
                    1L,
                    11L,
                    12L);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static final class BlockingDestroyBridge implements NativeProducerBridge {
        private final CountDownLatch destroyEntered = new CountDownLatch(1);
        private final CountDownLatch releaseDestroy = new CountDownLatch(1);
        private volatile boolean destroyThreadDaemon = true;
        private volatile long destroyCalls;
        private volatile int destroyWaitMs;
        private volatile int destroyFlusherWaitMs;
        private volatile int destroySenderWaitMs;
        private volatile boolean destroyWaitSplitEnabled;

        @Override
        public long create(com.volcengine.tls.android.producer.internal.ConfigSnapshot config, LogProducerCallback callback) {
            return 1L;
        }

        @Override
        public void updateEndpoint(long producerHandle, String endpoint, String region, String topicId) {
        }

        @Override
        public void resetSecurityToken(long producerHandle, String accessKeyId, String accessKeySecret, String securityToken) {
        }

        @Override
        public void addLog(long producerHandle, Log log) {
        }

        @Override
        public void addLog(long producerHandle, Log log, int flush) {
        }

        @Override
        public void onAppVisibility(long producerHandle, boolean foreground) {
        }

        @Override
        public void destroy(long producerHandle, int destroyWaitMs, int destroyFlusherWaitMs, int destroySenderWaitMs, boolean destroyWaitSplitEnabled) {
            destroyThreadDaemon = Thread.currentThread().isDaemon();
            destroyEntered.countDown();
            try {
                assertTrue(releaseDestroy.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            destroyCalls++;
            this.destroyWaitMs = destroyWaitMs;
            this.destroyFlusherWaitMs = destroyFlusherWaitMs;
            this.destroySenderWaitMs = destroySenderWaitMs;
            this.destroyWaitSplitEnabled = destroyWaitSplitEnabled;
        }
    }
}
