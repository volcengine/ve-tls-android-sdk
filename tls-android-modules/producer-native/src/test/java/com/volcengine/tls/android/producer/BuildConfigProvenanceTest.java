package com.volcengine.tls.android.producer;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class BuildConfigProvenanceTest {
    @Test
    public void cSdkCommitIsPinned() {
        assertEquals("65ae8d7911d9a8618f69b0ae464eea9db149b484", BuildConfig.VE_TLS_C_SDK_COMMIT);
    }
}
