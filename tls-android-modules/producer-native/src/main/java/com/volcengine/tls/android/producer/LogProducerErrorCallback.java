package com.volcengine.tls.android.producer;

/** Receives exceptional delivery events on a background error callback worker. The application owns reporting. */
@FunctionalInterface
public interface LogProducerErrorCallback {
    void onError(LogProducerError error);
}
