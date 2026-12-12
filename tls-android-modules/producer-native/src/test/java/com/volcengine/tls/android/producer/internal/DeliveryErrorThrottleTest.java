package com.volcengine.tls.android.producer.internal;

import com.volcengine.tls.android.producer.LogProducerConfig;
import com.volcengine.tls.android.producer.LogProducerError;
import com.volcengine.tls.android.producer.LogProducerError.Disposition;
import com.volcengine.tls.android.producer.LogProducerError.Stage;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class DeliveryErrorThrottleTest {

    private static final class FakeClock implements DeliveryErrorDispatcher.Clock {
        private final AtomicLong nowMs;

        FakeClock(long initialMs) {
            this.nowMs = new AtomicLong(initialMs);
        }

        @Override
        public long elapsedRealtimeMs() {
            return nowMs.get();
        }

        void advance(long deltaMs) {
            nowMs.addAndGet(deltaMs);
        }
    }

    private static final class ControlledExecutor implements Executor {
        private final Queue<Runnable> queue = new ArrayDeque<>();
        boolean rejectNext;

        @Override
        public void execute(Runnable command) {
            if (rejectNext) {
                throw new RejectedExecutionException("queue full");
            }
            queue.add(command);
        }

        int pendingCount() {
            return queue.size();
        }

        void drainAll() {
            while (!queue.isEmpty()) {
                queue.poll().run();
            }
        }
    }

    @Test
    public void configDefaultsValidationAndSnapshotFreeze() {
        LogProducerConfig config = new LogProducerConfig(
                "https://tls-cn-beijing.volces.com", "cn-beijing", "proj", "topic");
        assertFalse(config.isRewriteLogTimeToSendTime());
        assertEquals(3_600_000L, LogProducerConfig.DEFAULT_ERROR_CALLBACK_THROTTLE_INTERVAL_MS);
        assertEquals(3_600_000L, config.getErrorCallbackThrottleIntervalMs());

        config.setRewriteLogTimeToSendTime(true);
        assertTrue(config.isRewriteLogTimeToSendTime());
        config.setErrorCallbackThrottleIntervalMs(0L);
        assertEquals(0L, config.getErrorCallbackThrottleIntervalMs());
        config.setErrorCallbackThrottleIntervalMs(15_000L);
        assertEquals(15_000L, config.getErrorCallbackThrottleIntervalMs());

        assertThrows(IllegalArgumentException.class, () -> config.setErrorCallbackThrottleIntervalMs(-1L));

        ConfigSnapshot snapshot = new ConfigSnapshot(config, "demo");
        assertTrue(snapshot.isRewriteLogTimeToSendTime());
        assertEquals(15_000L, snapshot.getErrorCallbackThrottleIntervalMs());
        snapshot.validateForCreate();

        config.freeze();
        assertThrows(IllegalStateException.class, () -> config.setRewriteLogTimeToSendTime(false));
        assertThrows(IllegalStateException.class, () -> config.setErrorCallbackThrottleIntervalMs(1000L));
    }

    @Test
    public void legacy18ArgErrorConstructorDefaultsSuppressedToZero() {
        LogProducerError error = new LogProducerError("p1", 100L, Stage.SEND, Disposition.UNCONFIRMED,
                "SEND_ATTEMPT_FAILED", "SocketTimeoutException", "-", -1, 0, -1, true,
                1L, 1, -1L, 1L, 2L, 2L, 3L);
        assertEquals(3L, error.getSkippedReports());
        assertEquals(0L, error.getSuppressedReports());
    }

    @Test
    public void sameReasonSuppressedWithinWindowAndCarriesCountAfterExpiry() {
        FakeClock clock = new FakeClock(1_000L);
        ControlledExecutor exec = new ControlledExecutor();
        List<LogProducerError> received = new ArrayList<>();
        DeliveryErrorDispatcher dispatcher = new DeliveryErrorDispatcher(received::add, 60_000L, clock, exec);

        // First event emits immediately.
        dispatcher.reportNative("SEND", "UNCONFIRMED", "SEND_ATTEMPT_FAILED", "UnknownHostException",
                "req-1", -1, 0, -1, true, 1L, 1, -1L, 1L, 10L, 10L, false);
        // Same 7-tuple with different non-key fields (requestId, attemptId, startId, endId) -> suppressed.
        clock.advance(59_999L);
        dispatcher.reportNative("SEND", "UNCONFIRMED", "SEND_ATTEMPT_FAILED", "UnknownHostException",
                "req-2", -1, 0, -1, false, 2L, 2, 500L, 11L, 20L, 10L, false);
        dispatcher.reportNative("SEND", "UNCONFIRMED", "SEND_ATTEMPT_FAILED", "UnknownHostException",
                "req-3", -1, 0, -1, true, 3L, 3, 1000L, 21L, 30L, 10L, false);

        exec.drainAll();
        assertEquals(1, received.size());
        assertNotNull(received.get(0).getProducerId());
        assertEquals(0L, received.get(0).getSuppressedReports());
        assertEquals(2L, dispatcher.getSuppressedCount());
        assertEquals(1L, dispatcher.getEmittedCount());

        // Exact window boundary (60_000ms elapsed): emits with suppressedReports == 2.
        clock.advance(1L);
        dispatcher.reportNative("SEND", "UNCONFIRMED", "SEND_ATTEMPT_FAILED", "UnknownHostException",
                "req-4", -1, 0, -1, true, 4L, 4, -1L, 31L, 40L, 10L, false);
        // Immediately suppressed again in the new window.
        dispatcher.reportNative("SEND", "UNCONFIRMED", "SEND_ATTEMPT_FAILED", "UnknownHostException",
                "req-5", -1, 0, -1, true, 5L, 5, -1L, 41L, 50L, 10L, false);

        exec.drainAll();
        assertEquals(2, received.size());
        assertEquals(received.get(0).getProducerId(), received.get(1).getProducerId());
        assertEquals(2L, received.get(1).getSuppressedReports());
        assertEquals("req-4", received.get(1).getRequestId());
        assertEquals(3L, dispatcher.getSuppressedCount());
        assertEquals(2L, dispatcher.getEmittedCount());
    }

    @Test
    public void eachOfSevenKeyFieldsIsolatesThrottlingIndependently() {
        FakeClock clock = new FakeClock(5_000L);
        ControlledExecutor exec = new ControlledExecutor();
        List<LogProducerError> received = new ArrayList<>();
        DeliveryErrorDispatcher dispatcher = new DeliveryErrorDispatcher(received::add, 3_600_000L, clock, exec);

        // Baseline
        dispatcher.reportNative("SEND", "UNCONFIRMED", "R1", "E1", "-", -1, 500, -1, true, 1, 1, -1, 1, 1, 1, false);
        // 1. Different stage
        dispatcher.reportNative("BATCH", "UNCONFIRMED", "R1", "E1", "-", -1, 500, -1, true, 1, 1, -1, 1, 1, 1, false);
        // 2. Different disposition
        dispatcher.reportNative("SEND", "DISCARDED", "R1", "E1", "-", -1, 500, -1, true, 1, 1, -1, 1, 1, 1, false);
        // 3. Different reason
        dispatcher.reportNative("SEND", "UNCONFIRMED", "R2", "E1", "-", -1, 500, -1, true, 1, 1, -1, 1, 1, 1, false);
        // 4. Different errorCode
        dispatcher.reportNative("SEND", "UNCONFIRMED", "R1", "E2", "-", -1, 500, -1, true, 1, 1, -1, 1, 1, 1, false);
        // 5. Different httpCode
        dispatcher.reportNative("SEND", "UNCONFIRMED", "R1", "E1", "-", -1, 503, -1, true, 1, 1, -1, 1, 1, 1, false);
        // 6. Different nativeCode
        dispatcher.reportNative("SEND", "UNCONFIRMED", "R1", "E1", "-", 2, 500, -1, true, 1, 1, -1, 1, 1, 1, false);
        // 7. Different transportCode
        dispatcher.reportNative("SEND", "UNCONFIRMED", "R1", "E1", "-", -1, 500, -2, true, 1, 1, -1, 1, 1, 1, false);

        exec.drainAll();
        assertEquals(8, received.size());
        assertEquals(0L, dispatcher.getSuppressedCount());
    }

    @Test
    public void zeroIntervalDisablesThrottling() {
        FakeClock clock = new FakeClock(1_000L);
        ControlledExecutor exec = new ControlledExecutor();
        List<LogProducerError> received = new ArrayList<>();
        DeliveryErrorDispatcher dispatcher = new DeliveryErrorDispatcher(received::add, 0L, clock, exec);

        for (int i = 0; i < 5; i++) {
            dispatcher.reportLocal(Stage.ADMISSION, Disposition.REJECTED, "PRODUCER_CLOSED", "-", -1, false, 1);
        }
        exec.drainAll();
        assertEquals(5, received.size());
        assertEquals(0L, dispatcher.getSuppressedCount());
        assertEquals(5L, dispatcher.getEmittedCount());
    }

    @Test
    public void onlyInitRecoveredIsExemptAndWalEventsAreThrottled() {
        FakeClock clock = new FakeClock(1_000L);
        ControlledExecutor exec = new ControlledExecutor();
        List<LogProducerError> received = new ArrayList<>();
        DeliveryErrorDispatcher dispatcher = new DeliveryErrorDispatcher(received::add, 3_600_000L, clock, exec);

        // INITIALIZATION_RECOVERED / NATIVE_CREATE_RECOVERED is exempt from time window.
        dispatcher.reportLocal(Stage.INITIALIZATION, Disposition.INITIALIZATION_RECOVERED,
                "NATIVE_CREATE_RECOVERED", "-", -1, false, 0);
        dispatcher.reportLocal(Stage.INITIALIZATION, Disposition.INITIALIZATION_RECOVERED,
                "NATIVE_CREATE_RECOVERED", "-", -1, false, 0);

        // WAL_ACK / SERVER_ACCEPTED_ACK_UNCONFIRMED follows standard per-reason window throttling.
        dispatcher.reportNative("WAL_ACK", "SERVER_ACCEPTED_ACK_UNCONFIRMED", "persistent_checkpoint_save_failed",
                "-", "-", -1, 0, 0, false, 0, 0, -1, 1, 64, 0, false);
        dispatcher.reportNative("WAL_ACK", "SERVER_ACCEPTED_ACK_UNCONFIRMED", "persistent_checkpoint_save_failed",
                "-", "-", -1, 0, 0, false, 0, 0, -1, 65, 128, 0, false);

        // WAL_RECOVERY / DISCARDED follows standard per-reason window throttling.
        dispatcher.reportNative("WAL_RECOVERY", "DISCARDED", "persistent_wal_crc_failure",
                "-", "-", -1, 0, 0, false, 0, 0, -1, 10, 10, 1, false);
        dispatcher.reportNative("WAL_RECOVERY", "DISCARDED", "persistent_wal_crc_failure",
                "-", "-", -1, 0, 0, false, 0, 0, -1, 11, 11, 1, false);

        exec.drainAll();
        assertEquals(4, received.size());
        assertEquals(2L, dispatcher.getSuppressedCount());
    }

    @Test
    public void queueRejectionDoesNotOpenWindowOrLosePendingSuppressed() {
        FakeClock clock = new FakeClock(10_000L);
        ControlledExecutor exec = new ControlledExecutor();
        List<LogProducerError> received = new ArrayList<>();
        DeliveryErrorDispatcher dispatcher = new DeliveryErrorDispatcher(received::add, 60_000L, clock, exec);

        // Case 1: Brand-new key rejected by full queue -> window must NOT open.
        exec.rejectNext = true;
        dispatcher.reportLocal(Stage.SEND, Disposition.UNCONFIRMED, "DNS_FAIL", "UnknownHostException", -1, true, 1);
        assertEquals(0, exec.pendingCount());
        assertEquals(0L, dispatcher.getSuppressedCount());

        // Queue recovers immediately (same timestamp) -> must emit immediately with skippedReports == 1.
        exec.rejectNext = false;
        dispatcher.reportLocal(Stage.SEND, Disposition.UNCONFIRMED, "DNS_FAIL", "UnknownHostException", -1, true, 1);
        exec.drainAll();
        assertEquals(1, received.size());
        assertEquals(1L, received.get(0).getSkippedReports());
        assertEquals(0L, received.get(0).getSuppressedReports());

        // Case 2: Suppress 3 events inside window, then advance past window, then reject next enqueue.
        for (int i = 0; i < 3; i++) {
            dispatcher.reportLocal(Stage.SEND, Disposition.UNCONFIRMED, "DNS_FAIL", "UnknownHostException", -1, true, 1);
        }
        assertEquals(3L, dispatcher.getSuppressedCount());
        clock.advance(60_000L);
        exec.rejectNext = true;
        dispatcher.reportLocal(Stage.SEND, Disposition.UNCONFIRMED, "DNS_FAIL", "UnknownHostException", -1, true, 1);
        assertEquals(0, exec.pendingCount());

        // Queue recovers at same timestamp -> window still expired & pendingSuppressed (3) preserved!
        exec.rejectNext = false;
        dispatcher.reportLocal(Stage.SEND, Disposition.UNCONFIRMED, "DNS_FAIL", "UnknownHostException", -1, true, 1);
        exec.drainAll();
        assertEquals(2, received.size());
        assertEquals(1L, received.get(1).getSkippedReports());
        assertEquals(3L, received.get(1).getSuppressedReports());
    }

    @Test
    public void callbackExceptionPreservesSuppressedCountAndSkippedSemanticsWithoutReopeningWindow() {
        FakeClock clock = new FakeClock(1_000L);
        ControlledExecutor exec = new ControlledExecutor();
        List<LogProducerError> delivered = new ArrayList<>();
        AtomicBoolean shouldThrow = new AtomicBoolean(false);
        DeliveryErrorDispatcher dispatcher = new DeliveryErrorDispatcher(error -> {
            if (shouldThrow.get()) {
                throw new RuntimeException("user callback boom");
            }
            delivered.add(error);
        }, 60_000L, clock, exec);

        // First report succeeds.
        dispatcher.reportLocal(Stage.SEND, Disposition.UNCONFIRMED, "HTTP_503", "ServerError", -1, true, 1);
        exec.drainAll();
        assertEquals(1, delivered.size());

        // Suppress 4 reports in window.
        for (int i = 0; i < 4; i++) {
            dispatcher.reportLocal(Stage.SEND, Disposition.UNCONFIRMED, "HTTP_503", "ServerError", -1, true, 1);
        }
        assertEquals(4L, dispatcher.getSuppressedCount());

        // Next window opens; callback throws on this report carrying suppressedReports=4.
        clock.advance(60_000L);
        shouldThrow.set(true);
        dispatcher.reportLocal(Stage.SEND, Disposition.UNCONFIRMED, "HTTP_503", "ServerError", -1, true, 1);
        exec.drainAll();
        assertEquals(1, delivered.size());
        assertEquals(1L, dispatcher.getEmittedCount());
        assertEquals(4L, dispatcher.getSuppressedCount()); // NOT double-counted

        // Window stays active (no immediate storm): 2 more events are suppressed.
        shouldThrow.set(false);
        dispatcher.reportLocal(Stage.SEND, Disposition.UNCONFIRMED, "HTTP_503", "ServerError", -1, true, 1);
        dispatcher.reportLocal(Stage.SEND, Disposition.UNCONFIRMED, "HTTP_503", "ServerError", -1, true, 1);
        assertEquals(0, exec.pendingCount());
        assertEquals(6L, dispatcher.getSuppressedCount());

        // Next window opens -> emits with skippedReports=1 and suppressedReports=4+2=6.
        clock.advance(60_000L);
        dispatcher.reportLocal(Stage.SEND, Disposition.UNCONFIRMED, "HTTP_503", "ServerError", -1, true, 1);
        exec.drainAll();
        assertEquals(2, delivered.size());
        assertEquals(1L, delivered.get(1).getSkippedReports());
        assertEquals(6L, delivered.get(1).getSuppressedReports());
        assertEquals(2L, dispatcher.getEmittedCount());
    }

    @Test
    public void lruCapsAt256KeysAndDoesNotEvictOnRejectedEnqueue() {
        FakeClock clock = new FakeClock(1_000L);
        ControlledExecutor exec = new ControlledExecutor();
        List<LogProducerError> received = new ArrayList<>();
        DeliveryErrorDispatcher dispatcher = new DeliveryErrorDispatcher(received::add, 3_600_000L, clock, exec);

        for (int i = 0; i < DeliveryErrorDispatcher.MAX_THROTTLE_KEYS; i++) {
            dispatcher.reportLocal(Stage.SEND, Disposition.UNCONFIRMED, "KEY_" + i, "-", -1, true, 1);
        }
        exec.drainAll();
        assertEquals(256, received.size());

        // Touch KEY_0 (suppressed, refreshes LRU recency so KEY_1 is now eldest).
        dispatcher.reportLocal(Stage.SEND, Disposition.UNCONFIRMED, "KEY_0", "-", -1, true, 1);
        assertEquals(1L, dispatcher.getSuppressedCount());

        // Rejected 257th key must NOT evict KEY_1.
        exec.rejectNext = true;
        dispatcher.reportLocal(Stage.SEND, Disposition.UNCONFIRMED, "KEY_REJECTED", "-", -1, true, 1);
        exec.rejectNext = false;
        dispatcher.reportLocal(Stage.SEND, Disposition.UNCONFIRMED, "KEY_1", "-", -1, true, 1);
        assertEquals(0, exec.pendingCount()); // KEY_1 still tracked & throttled -> suppressed=2!
        assertEquals(2L, dispatcher.getSuppressedCount());
        // Now KEY_2 is eldest (since KEY_0 and KEY_1 were touched).

        // Insert accepted 257th key -> evicts KEY_2.
        dispatcher.reportLocal(Stage.SEND, Disposition.UNCONFIRMED, "KEY_256", "-", -1, true, 1);
        exec.drainAll();
        assertEquals(257, received.size());

        // KEY_2 was evicted -> emits again immediately; KEY_0 is still tracked -> suppressed.
        dispatcher.reportLocal(Stage.SEND, Disposition.UNCONFIRMED, "KEY_0", "-", -1, true, 1);
        dispatcher.reportLocal(Stage.SEND, Disposition.UNCONFIRMED, "KEY_2", "-", -1, true, 1);
        exec.drainAll();
        assertEquals(258, received.size());
        assertEquals("KEY_2", received.get(257).getReason());
        assertEquals(3L, dispatcher.getSuppressedCount());
    }

    @Test
    public void nativeAddFailureMarksReportedEvenWhenThrottled() {
        FakeClock clock = new FakeClock(1_000L);
        ControlledExecutor exec = new ControlledExecutor();
        List<LogProducerError> received = new ArrayList<>();
        DeliveryErrorDispatcher dispatcher = new DeliveryErrorDispatcher(received::add, 3_600_000L, clock, exec);

        // First admission failure -> emitted.
        dispatcher.beginAdd();
        dispatcher.reportNative("ADMISSION", "REJECTED", "log_dropped_persistent_overflow", "-", "-",
                2, 0, 0, false, 0, 0, -1, 0, 0, 1, true);
        assertTrue(dispatcher.hasReportedAddFailure());
        dispatcher.endAdd();

        // Second identical admission failure -> throttled, yet hasReportedAddFailure() MUST be true!
        dispatcher.beginAdd();
        dispatcher.reportNative("ADMISSION", "REJECTED", "log_dropped_persistent_overflow", "-", "-",
                2, 0, 0, false, 0, 0, -1, 0, 0, 1, true);
        assertTrue("throttled native add failure must suppress synthetic ADD_RESULT_UNCONFIRMED",
                dispatcher.hasReportedAddFailure());
        dispatcher.endAdd();

        exec.drainAll();
        assertEquals(1, received.size());
        assertEquals(1L, dispatcher.getSuppressedCount());
    }

    @Test
    public void multiThreadedConcurrentBurstPreservesAccounting() throws Exception {
        FakeClock clock = new FakeClock(1_000L);
        AtomicInteger callbackCount = new AtomicInteger();
        DeliveryErrorDispatcher dispatcher = new DeliveryErrorDispatcher(error -> {
            callbackCount.incrementAndGet();
        }, 60_000L, clock);

        int threads = 8;
        int perThread = 250;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            pool.execute(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        // 4 distinct reasons shared across all 8 threads
                        dispatcher.reportLocal(Stage.SEND, Disposition.UNCONFIRMED,
                                "BURST_" + ((tid + i) % 4), "E", -1, true, 1);
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(10, TimeUnit.SECONDS));
        pool.shutdownNow();

        // Wait briefly for the single worker thread to deliver the 4 emitted callbacks.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (callbackCount.get() < 4 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(4, callbackCount.get());
        assertEquals(4L, dispatcher.getEmittedCount());
        assertEquals((long) threads * perThread - 4L, dispatcher.getSuppressedCount());
    }
}
