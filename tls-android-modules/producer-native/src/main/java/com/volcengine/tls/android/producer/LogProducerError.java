package com.volcengine.tls.android.producer;

/** An exceptional delivery event or its follow-up. A send event may cover a batch of logs. */
public final class LogProducerError {
    public enum Stage {
        INITIALIZATION, ADMISSION, BATCH, WAL_WRITE, WAL_RECOVERY, WAL_ACK, SEND, CLOSE
    }

    public enum Disposition {
        /** The triggering add operation did not admit the log. */
        REJECTED,
        /** A later attempt created the native Producer. Earlier rejected logs remain rejected. */
        INITIALIZATION_RECOVERED,
        RETRY_SCHEDULED,
        RETAINED_IN_MEMORY,
        RETAINED_IN_WAL,
        /** The SDK discarded the local record or batch. */
        DISCARDED,
        /** This delivery cycle ended in failure. The endpoint might have received the request. */
        TERMINAL_FAILURE,
        /** The observed error does not resolve delivery or local retention. */
        UNCONFIRMED,
        /** Send succeeded, but the SDK could not confirm the local durable ACK. */
        SERVER_ACCEPTED_ACK_UNCONFIRMED,
        /** This batch succeeded after a retry. This reports the server response. */
        SERVER_ACCEPTED_AFTER_RETRY
    }

    private final String producerId;
    private final long timestampMs;
    private final Stage stage;
    private final Disposition disposition;
    private final String reason;
    private final String errorCode;
    private final String requestId;
    private final int nativeCode;
    private final int httpCode;
    private final int transportCode;
    private final boolean retryable;
    private final long attemptId;
    private final int attemptCount;
    private final long retryDelayMs;
    private final long startId;
    private final long endId;
    private final long affectedCount;
    private final long skippedReports;
    private final long suppressedReports;

    public LogProducerError(String producerId, long timestampMs, Stage stage, Disposition disposition,
            String reason, String errorCode, String requestId, int nativeCode, int httpCode,
            int transportCode, boolean retryable, long attemptId, int attemptCount, long retryDelayMs,
            long startId, long endId, long affectedCount, long skippedReports) {
        this(producerId, timestampMs, stage, disposition, reason, errorCode, requestId, nativeCode,
                httpCode, transportCode, retryable, attemptId, attemptCount, retryDelayMs,
                startId, endId, affectedCount, skippedReports, 0L);
    }

    public LogProducerError(String producerId, long timestampMs, Stage stage, Disposition disposition,
            String reason, String errorCode, String requestId, int nativeCode, int httpCode,
            int transportCode, boolean retryable, long attemptId, int attemptCount, long retryDelayMs,
            long startId, long endId, long affectedCount, long skippedReports, long suppressedReports) {
        this.producerId = producerId;
        this.timestampMs = timestampMs;
        this.stage = stage;
        this.disposition = disposition;
        this.reason = reason;
        this.errorCode = errorCode;
        this.requestId = requestId;
        this.nativeCode = nativeCode;
        this.httpCode = httpCode;
        this.transportCode = transportCode;
        this.retryable = retryable;
        this.attemptId = attemptId;
        this.attemptCount = attemptCount;
        this.retryDelayMs = retryDelayMs;
        this.startId = startId;
        this.endId = endId;
        this.affectedCount = affectedCount;
        this.skippedReports = skippedReports;
        this.suppressedReports = suppressedReports;
    }

    public String getProducerId() { return producerId; }
    public long getTimestampMs() { return timestampMs; }
    public Stage getStage() { return stage; }
    public Disposition getDisposition() { return disposition; }
    public String getReason() { return reason; }
    public String getErrorCode() { return errorCode; }
    public String getRequestId() { return requestId; }
    public int getNativeCode() { return nativeCode; }
    public int getHttpCode() { return httpCode; }
    public int getTransportCode() { return transportCode; }
    public boolean isRetryable() { return retryable; }
    public long getAttemptId() { return attemptId; }
    public int getAttemptCount() { return attemptCount; }
    public long getRetryDelayMs() { return retryDelayMs; }
    public long getStartId() { return startId; }
    public long getEndId() { return endId; }
    public long getAffectedCount() { return affectedCount; }

    /** Events skipped by the dispatcher, or whose callback threw, since the last successful report. */
    public long getSkippedReports() { return skippedReports; }

    /** Events suppressed by per-reason throttling since the previous emitted report for the same reason. */
    public long getSuppressedReports() { return suppressedReports; }
}
