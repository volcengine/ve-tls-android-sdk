package android.system;

/** Host-side stand-in for the Android resolver exception hidden from android.jar. */
public final class GaiException extends RuntimeException {
    public GaiException(Throwable cause) {
        super(cause);
    }
}
