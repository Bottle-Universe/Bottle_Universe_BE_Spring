package app.bottleuniverse.auth.external;

public class ProviderRevokeException extends RuntimeException {

    private final String provider;
    private final String reason;
    private final Integer httpStatus;

    public ProviderRevokeException(String message, String provider, String reason, Integer httpStatus) {
        super(message);
        this.provider = provider;
        this.reason = reason;
        this.httpStatus = httpStatus;
    }

    public String provider() {
        return provider;
    }

    public String reason() {
        return reason;
    }

    public Integer httpStatus() {
        return httpStatus;
    }
}
