package app.bottleuniverse.auth.external;

public class OAuthExchangeException extends RuntimeException {

    private final String stage;
    private final String reason;
    private final Integer httpStatus;

    public OAuthExchangeException(String message, String stage, String reason, Integer httpStatus) {
        super(message);
        this.stage = stage;
        this.reason = reason;
        this.httpStatus = httpStatus;
    }

    public String stage() {
        return stage;
    }

    public String reason() {
        return reason;
    }

    public Integer httpStatus() {
        return httpStatus;
    }
}
