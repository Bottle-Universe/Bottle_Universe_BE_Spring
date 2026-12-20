package app.bottleuniverse.auth.external;

public class ProviderRevokeException extends RuntimeException {

    private final String provider;
    private final String reason;
    private final Integer httpStatus;
    private final boolean permanent;

    public ProviderRevokeException(String message, String provider, String reason, Integer httpStatus) {
        this(message, provider, reason, httpStatus, false);
    }

    public ProviderRevokeException(
            String message,
            String provider,
            String reason,
            Integer httpStatus,
            boolean permanent
    ) {
        super(message);
        this.provider = provider;
        this.reason = reason;
        this.httpStatus = httpStatus;
        this.permanent = permanent;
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

    public boolean permanent() {
        return permanent;
    }
}
