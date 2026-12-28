package app.bottleuniverse.infra.ai;

import app.bottleuniverse.common.ratelimit.FixedWindowRateLimiter;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.ZonedDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AiUsageLimiterTest {

    @ParameterizedTest
    @CsvSource({
            "2026-12-28T00:00:00+09:00, 86401",
            "2026-12-28T12:00:00+09:00, 43201",
            "2026-12-28T23:59:59.500+09:00, 1",
            // 운영 서버의 시계는 UTC다. UTC로는 아직 28일이어도 한국은 29일 0시다.
            "2026-12-28T14:59:59Z, 2",
            "2026-12-28T15:00:00Z, 86401"
    })
    void labelScansAreCountedUntilMidnightInKorea(ZonedDateTime now, long expectedSeconds) {
        assertThat(AiUsageLimiter.secondsUntilReset(AiUsageLimiter.Feature.LABEL_SCAN, now)).isEqualTo(expectedSeconds);
    }

    @ParameterizedTest
    @CsvSource({
            "2027-02-01T00:00:00+09:00, 2419201",
            "2026-12-31T23:59:59.500+09:00, 1",
            "2027-01-31T12:00:00+09:00, 43201",
            "2026-12-31T14:59:59Z, 2",
            "2026-12-31T15:00:00Z, 2678401"
    })
    void webSearchesAreCountedUntilTheFirstOfNextMonthInKorea(ZonedDateTime now, long expectedSeconds) {
        assertThat(AiUsageLimiter.secondsUntilReset(AiUsageLimiter.Feature.WEB_SEARCH, now)).isEqualTo(expectedSeconds);
    }

    @ParameterizedTest
    @EnumSource(AiUsageLimiter.Feature.class)
    void keepsPaidCallsOffAtZeroEvenWhenRedisIsDown(AiUsageLimiter.Feature feature) {
        FixedWindowRateLimiter redisDown = mock(FixedWindowRateLimiter.class);
        when(redisDown.hit(anyString(), anyLong(), anyLong())).thenReturn(FixedWindowRateLimiter.Decision.ALLOWED);
        AiUsageProperties off = new AiUsageProperties();
        off.setMemberDaily(0);
        off.setGuestDaily(0);
        off.setWebSearchMonthly(0);
        AiUsageLimiter limiter = new AiUsageLimiter(redisDown, off);

        AiUsageLimiter.Decision member = limiter.use(feature, new AiUsageLimiter.Caller(true, "user-1"));
        AiUsageLimiter.Decision guest = limiter.use(feature, new AiUsageLimiter.Caller(false, "203.0.113.7"));

        assertThat(member.outcome()).isEqualTo(AiUsageLimiter.Outcome.LIMIT_REACHED);
        assertThat(member.retryAfterSeconds()).isPositive();
        assertThat(guest.outcome()).isEqualTo(AiUsageLimiter.Outcome.LOGIN_REQUIRED);
    }
}
