package app.bottleuniverse.common.error;

/** 정해진 횟수를 넘긴 요청. 다시 쓸 수 있을 때까지 남은 시간을 {@code Retry-After}로 알린다. */
public class RateLimitExceededException extends ApiException {

    private final long retryAfterSeconds;

    public RateLimitExceededException(long retryAfterSeconds) {
        super(ErrorCode.RATE_LIMIT_EXCEEDED);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
