package app.bottleuniverse.common.ratelimit;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FixedWindowRateLimiterTest {

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(redis);

    @Test
    void letsRequestsThroughWhileRedisIsDown() {
        when(redis.execute(any(RedisScript.class), anyList(), any()))
                .thenThrow(new RedisConnectionFailureException("down"));

        assertThat(limiter.hit("rl:test", 1, 60).allowed()).isTrue();
    }

    @Test
    void refusesOnlyPastTheLimitAndTellsHowLongToWait() {
        when(redis.execute(any(RedisScript.class), anyList(), any()))
                .thenReturn(List.of(3L, 42L), List.of(4L, 41L), List.of(5L, 0L));

        assertThat(limiter.hit("rl:test", 3, 60)).isEqualTo(new FixedWindowRateLimiter.Decision(true, 0));
        assertThat(limiter.hit("rl:test", 3, 60)).isEqualTo(new FixedWindowRateLimiter.Decision(false, 41));
        assertThat(limiter.hit("rl:test", 3, 60)).isEqualTo(new FixedWindowRateLimiter.Decision(false, 1));
    }
}
