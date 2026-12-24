package top.egon.cola.platform.tianji.process.infrastructure.security.tianquan;

import org.springframework.http.HttpStatus;

/**
 * Exception thrown when Tianquan unified session verification fails for Tianji Process API requests.
 */
public class TianjiProcessTianquanSessionException extends RuntimeException {

    private final HttpStatus status;

    private TianjiProcessTianquanSessionException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public static TianjiProcessTianquanSessionException unauthorized(String message) {
        return new TianjiProcessTianquanSessionException(HttpStatus.UNAUTHORIZED, message);
    }

    public static TianjiProcessTianquanSessionException forbidden(String message) {
        return new TianjiProcessTianquanSessionException(HttpStatus.FORBIDDEN, message);
    }
}
