package app.bottleuniverse.infra.ai;

import app.bottleuniverse.auth.security.AuthenticatedUser;
import app.bottleuniverse.common.ratelimit.ClientIp;
import app.bottleuniverse.common.ratelimit.FixedWindowRateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * 부를 때마다 비용이 드는 AI 기능의 하루 사용 횟수를 제한한다. 한국 시간 자정부터 다시 센다.
 *
 * <p>회원은 계정별로, 비회원은 IP별로 센다. 라벨 스캔과 웹 검색은 따로 센다. 앱은 이름을 입력하는 동안에도 검색하고,
 * 도감에 없는 이름이면 웹 검색까지 하므로, 함께 세면 이름만 몇 번 찾아도 스캔할 수 없게 된다.</p>
 */
@Component
public class AiUsageLimiter {

    private static final ZoneId RESET_ZONE = ZoneId.of("Asia/Seoul");

    private final FixedWindowRateLimiter rateLimiter;
    private final AiUsageProperties properties;

    public AiUsageLimiter(FixedWindowRateLimiter rateLimiter, AiUsageProperties properties) {
        this.rateLimiter = rateLimiter;
        this.properties = properties;
    }

    public enum Feature {
        LABEL_SCAN("scan"),
        WEB_SEARCH("web");

        private final String key;

        Feature(String key) {
            this.key = key;
        }
    }

    public record Caller(boolean member, String id) {

        public static Caller of(AuthenticatedUser user, HttpServletRequest request) {
            return user != null ? new Caller(true, user.id()) : new Caller(false, ClientIp.of(request));
        }
    }

    public enum Outcome {
        ALLOWED,
        LOGIN_REQUIRED,
        DAILY_LIMIT_REACHED
    }

    public record Decision(Outcome outcome, long retryAfterSeconds) {

        public boolean allowed() {
            return outcome == Outcome.ALLOWED;
        }
    }

    /** 쓸 수 있는지 확인하고, 쓸 수 있으면 한 번 쓴 것으로 센다. */
    public Decision use(Feature feature, Caller caller) {
        int limit = caller.member() ? properties.getMemberDaily() : properties.getGuestDaily();
        long untilReset = secondsUntilReset(ZonedDateTime.now(RESET_ZONE));
        if (limit == 0) {
            // Redis가 멈추면 제한기는 통과시킨다. 0으로 꺼 둔 유료 호출은 그때도 나가면 안 되므로 먼저 막는다.
            return caller.member()
                    ? new Decision(Outcome.DAILY_LIMIT_REACHED, untilReset)
                    : new Decision(Outcome.LOGIN_REQUIRED, 0);
        }
        String key = "rl:ai:" + feature.key + (caller.member() ? ":user:" : ":ip:") + caller.id();
        FixedWindowRateLimiter.Decision decision = rateLimiter.hit(key, limit, untilReset);
        return decision.allowed()
                ? new Decision(Outcome.ALLOWED, 0)
                : new Decision(Outcome.DAILY_LIMIT_REACHED, decision.retryAfterSeconds());
    }

    static long secondsUntilReset(ZonedDateTime now) {
        ZonedDateTime local = now.withZoneSameInstant(RESET_ZONE);
        ZonedDateTime midnight = local.toLocalDate().plusDays(1).atStartOfDay(RESET_ZONE);
        // 1초 미만은 버려지므로 1을 더해, 자정 전에 풀리거나 0초가 되지 않게 한다.
        return Duration.between(local, midnight).toSeconds() + 1;
    }
}
