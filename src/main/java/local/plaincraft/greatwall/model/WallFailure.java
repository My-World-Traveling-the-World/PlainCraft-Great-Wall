/* 携带FailureCode的长城业务异常。 */
package local.plaincraft.greatwall.model;

/** 保留非空错误码和消息，并可携带原始异常。 */
public final class WallFailure extends RuntimeException {

    private final WallTypes.FailureCode code;

    public WallFailure(WallTypes.FailureCode code, String message) {
        super(message);
        if (code == null) throw new IllegalArgumentException("code required");
        if (message == null) throw new IllegalArgumentException("message required");
        this.code = code;
    }

    public WallFailure(WallTypes.FailureCode code, String message, Throwable cause) {
        super(message, cause);
        if (code == null) throw new IllegalArgumentException("code required");
        if (message == null) throw new IllegalArgumentException("message required");
        this.code = code;
    }

    public WallTypes.FailureCode code() {
        return code;
    }
}
