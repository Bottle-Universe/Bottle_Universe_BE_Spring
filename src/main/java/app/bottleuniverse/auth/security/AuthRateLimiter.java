package app.bottleuniverse.auth.security;

import app.bottleuniverse.auth.config.AuthProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Redis Lua 스크립트 기반 원자적 Fixed-Window Rate Limiter.
 * 멀티 인스턴스 환경에서도 Race Condition 없이 정확한 카운트와 TTL을 보장하며,
 * Redis 일시 장애 시 Fail-Open으로 인증 서비스 전면 중단을 방지한다.
 */
@Component
public class AuthRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(AuthRateLimiter.class);

    private static final DefaultRedisScript<List> INCREMENT_SCRIPT = new DefaultRedisScript<>("""
            local current = redis.call('INCR', KEYS[1])
            if current == 1 then
                redis.call('EXPIRE', KEYS[1], ARGV[1])
            end
            local ttl = redis.call('TTL', KEYS[1])
            if ttl < 0 then
                ttl = tonumber(ARGV[1])
                redis.call('EXPIRE', KEYS[1], ttl)
            end
            return {current, ttl}
            """, List.class);

    private final StringRedisTemplate redisTemplate;
    private final AuthProperties authProperties;

    public AuthRateLimiter(StringRedisTemplate redisTemplate, AuthProperties authProperties) {
        this.redisTemplate = redisTemplate;
        this.authProperties = authProperties;
    }

    public record RateLimitDecision(boolean allowed, long remaining, long retryAfterSeconds) {
    }

    public RateLimitDecision check(String bucket, String clientKey) {
        AuthProperties.RateLimit config = authProperties.getRateLimit();
        if (!config.isEnabled()) {
            return new RateLimitDecision(true, config.getMaxRequests(), 0);
        }
        String key = "rl:auth:" + bucket + ":" + clientKey;
        try {
            @SuppressWarnings("unchecked")
            List<Long> result = redisTemplate.execute(
                    INCREMENT_SCRIPT,
                    List.of(key),
                    String.valueOf(config.getWindowSeconds())
            );
            if (result == null || result.size() < 2) {
                return new RateLimitDecision(true, config.getMaxRequests(), 0);
            }
            long count = result.get(0);
            long ttl = Math.max(1L, result.get(1));
            if (count > config.getMaxRequests()) {
                return new RateLimitDecision(false, 0, ttl);
            }
            return new RateLimitDecision(true, config.getMaxRequests() - count, 0);
        } catch (Exception ex) {
            log.warn("Auth rate limiter Redis error (fail-open): {}", ex.getMessage());
            return new RateLimitDecision(true, config.getMaxRequests(), 0);
        }
    }
}
