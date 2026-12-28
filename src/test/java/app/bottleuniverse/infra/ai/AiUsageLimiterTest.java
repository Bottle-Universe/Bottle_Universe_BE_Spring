package app.bottleuniverse.infra.ai;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.ZonedDateTime;

import static org.assertj.core.api.Assertions.assertThat;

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
    void countsUntilMidnightInKorea(ZonedDateTime now, long expectedSeconds) {
        assertThat(AiUsageLimiter.secondsUntilReset(now)).isEqualTo(expectedSeconds);
    }
}
