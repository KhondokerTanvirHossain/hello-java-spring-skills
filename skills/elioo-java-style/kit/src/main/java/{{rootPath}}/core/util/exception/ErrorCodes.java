package {{root}}.core.util.exception;

/**
 * What a pass-through log line may say about a failure (GUIDE §7): the ErrorCode name for an
 * AppException, the exception's class name otherwise. Never the message: a message can carry
 * personal data (P2).
 */
public final class ErrorCodes {

    private ErrorCodes() {
    }

    public static String of(Throwable e) {
        if (e instanceof AppException appException) {
            return appException.getErrorCode().name();
        }
        return e == null ? "null" : e.getClass().getSimpleName();
    }
}
