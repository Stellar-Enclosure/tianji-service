package top.egon.cola.platform.tianji.agent.infrastructure.security.tianquan;

import org.springframework.http.HttpStatus;

/**
 * Exception thrown when Tianquan unified session verification fails for Tianji Agent API requests.
 */
public class TianjiAgentTianquanSessionException extends RuntimeException {

    private final HttpStatus status;

    private TianjiAgentTianquanSessionException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public static TianjiAgentTianquanSessionException unauthorized(String message) {
        return new TianjiAgentTianquanSessionException(HttpStatus.UNAUTHORIZED, message);
    }

    public static TianjiAgentTianquanSessionException forbidden(String message) {
        return new TianjiAgentTianquanSessionException(HttpStatus.FORBIDDEN, message);
    }
}
