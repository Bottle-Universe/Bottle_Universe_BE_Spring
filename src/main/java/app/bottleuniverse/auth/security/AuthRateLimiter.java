package app.bottleuniverse.auth.security;

import app.bottleuniverse.auth.config.AuthProperties;
import app.bottleuniverse.common.ratelimit.FixedWindowRateLimiter;
import org.springframework.stereotype.Component;

/** 가입·로그인처럼 민감한 인증 요청의 횟수를 IP나 계정별로 제한한다. */
@Component
public class AuthRateLimiter {

    private final FixedWindowRateLimiter rateLimiter;
    private final AuthProperties authProperties;

    public AuthRateLimiter(FixedWindowRateLimiter rateLimiter, AuthProperties authProperties) {
        this.rateLimiter = rateLimiter;
        this.authProperties = authProperties;
    }

    public FixedWindowRateLimiter.Decision check(String bucket, String clientKey) {
        AuthProperties.RateLimit config = authProperties.getRateLimit();
        if (!config.isEnabled()) {
            return FixedWindowRateLimiter.Decision.ALLOWED;
        }
        return rateLimiter.hit(
                "rl:auth:" + bucket + ":" + clientKey, config.getMaxRequests(), config.getWindowSeconds());
    }
}
