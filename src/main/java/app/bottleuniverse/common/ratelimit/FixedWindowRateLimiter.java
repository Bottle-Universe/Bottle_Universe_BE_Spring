package app.bottleuniverse.common.ratelimit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Redis Lua 스크립트 기반 원자적 Fixed-Window Rate Limiter.
 * 멀티 인스턴스 환경에서도 Race Condition 없이 정확한 카운트와 TTL을 보장하며,
 * Redis 일시 장애 시 Fail-Open으로 서비스 전면 중단을 방지한다.
 */
@Component
public class FixedWindowRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(FixedWindowRateLimiter.class);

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

    /** 세던 구간이 그사이 끝났으면 만료 없는 키가 새로 생기지 않게 그대로 둔다. */
    private static final DefaultRedisScript<Long> DECREMENT_SCRIPT = new DefaultRedisScript<>("""
            if redis.call('EXISTS', KEYS[1]) == 1 then
                return redis.call('DECR', KEYS[1])
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redisTemplate;

    public FixedWindowRateLimiter(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public record Decision(boolean allowed, long retryAfterSeconds) {

        public static final Decision ALLOWED = new Decision(true, 0);
    }

    /** 한 번 쓴 것으로 세고, {@code maxRequests}를 넘었으면 다시 쓸 수 있을 때까지 남은 시간을 돌려준다. */
    public Decision hit(String key, long maxRequests, long windowSeconds) {
        try {
            @SuppressWarnings("unchecked")
            List<Long> result = redisTemplate.execute(INCREMENT_SCRIPT, List.of(key), String.valueOf(windowSeconds));
            if (result == null || result.size() < 2 || result.get(0) <= maxRequests) {
                return Decision.ALLOWED;
            }
            return new Decision(false, Math.max(1L, result.get(1)));
        } catch (Exception ex) {
            log.warn("Rate limiter Redis error (fail-open): {}", ex.getMessage());
            return Decision.ALLOWED;
        }
    }

    /** 이번 구간에 지금까지 센 횟수. */
    public long count(String key) {
        try {
            String count = redisTemplate.opsForValue().get(key);
            return count == null ? 0 : Long.parseLong(count);
        } catch (Exception ex) {
            log.warn("Rate limiter Redis error (count unknown): {}", ex.getMessage());
            return 0;
        }
    }

    /** {@link #hit}로 센 것을 하나 되돌린다. */
    public void undo(String key) {
        try {
            redisTemplate.execute(DECREMENT_SCRIPT, List.of(key));
        } catch (Exception ex) {
            log.warn("Rate limiter Redis error (hit not undone): {}", ex.getMessage());
        }
    }
}
