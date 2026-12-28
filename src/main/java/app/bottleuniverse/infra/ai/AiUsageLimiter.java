package app.bottleuniverse.infra.ai;

import app.bottleuniverse.auth.security.AuthenticatedUser;
import app.bottleuniverse.common.ratelimit.ClientIp;
import app.bottleuniverse.common.ratelimit.FixedWindowRateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * 부를 때마다 비용이 드는 AI 기능의 사용 횟수를 제한한다. 라벨 스캔은 하루, 웹 검색은 한 달 단위로 따로 센다.
 *
 * <p>회원은 계정별로, 비회원은 IP별로 센다. 하루는 한국 시간 자정에, 한 달은 매달 1일 자정에 새로 시작한다.</p>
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
        LIMIT_REACHED
    }

    /** @param countedKey 쓴 것으로 센 Redis 키. 쓰지 못했으면 {@code null}이다. */
    public record Decision(Outcome outcome, long retryAfterSeconds, String countedKey) {

        public boolean allowed() {
            return outcome == Outcome.ALLOWED;
        }
    }

    /** 쓸 수 있는지 확인하고, 쓸 수 있으면 한 번 쓴 것으로 센다. */
    public Decision use(Feature feature, Caller caller) {
        if (mustSignIn(caller)) {
            return new Decision(Outcome.LOGIN_REQUIRED, 0, null);
        }
        ZonedDateTime now = ZonedDateTime.now(RESET_ZONE);
        int limit = limit(feature, caller);
        long untilReset = secondsUntilReset(feature, now);
        if (limit == 0) {
            // Redis가 멈추면 제한기는 통과시킨다. 0으로 꺼 둔 유료 호출은 그때도 나가면 안 되므로 먼저 막는다.
            return new Decision(Outcome.LIMIT_REACHED, untilReset, null);
        }
        String key = key(feature, caller, now.toLocalDate());
        FixedWindowRateLimiter.Decision decision = rateLimiter.hit(key, limit, untilReset);
        if (!decision.allowed()) {
            // 거절한 것까지 세어 두면, 앞서 쓴 것을 되돌려도 남은 횟수가 늘지 않는다.
            rateLimiter.undo(key);
            return new Decision(Outcome.LIMIT_REACHED, decision.retryAfterSeconds(), null);
        }
        return new Decision(Outcome.ALLOWED, 0, key);
    }

    /** {@link #use}로 센 것을 되돌린다. AI를 부르지 못해 비용이 들지 않았을 때 쓴다. */
    public void giveBack(Decision used) {
        rateLimiter.undo(used.countedKey());
    }

    /** 이번 기간에 더 쓸 수 있는 횟수. */
    public long left(Feature feature, Caller caller) {
        if (mustSignIn(caller)) {
            return 0;
        }
        String key = key(feature, caller, LocalDate.now(RESET_ZONE));
        return Math.max(0, limit(feature, caller) - rateLimiter.count(key));
    }

    private boolean mustSignIn(Caller caller) {
        return !caller.member() && properties.getGuestDaily() == 0;
    }

    private int limit(Feature feature, Caller caller) {
        return switch (feature) {
            case LABEL_SCAN -> caller.member() ? properties.getMemberDaily() : properties.getGuestDaily();
            case WEB_SEARCH -> properties.getWebSearchMonthly();
        };
    }

    /** 기간을 넣어, 자정을 넘겨 되돌려도 새 기간의 횟수가 줄지 않게 한다. */
    private static String key(Feature feature, Caller caller, LocalDate today) {
        Object period = switch (feature) {
            case LABEL_SCAN -> today;
            case WEB_SEARCH -> YearMonth.from(today);
        };
        return "rl:ai:" + feature.key + ":" + period + (caller.member() ? ":user:" : ":ip:") + caller.id();
    }

    static long secondsUntilReset(Feature feature, ZonedDateTime now) {
        ZonedDateTime local = now.withZoneSameInstant(RESET_ZONE);
        LocalDate today = local.toLocalDate();
        LocalDate resetDay = switch (feature) {
            case LABEL_SCAN -> today.plusDays(1);
            case WEB_SEARCH -> today.plusMonths(1).withDayOfMonth(1);
        };
        // 1초 미만은 버려지므로 1을 더해, 자정 전에 풀리거나 0초가 되지 않게 한다.
        return Duration.between(local, resetDay.atStartOfDay(RESET_ZONE)).toSeconds() + 1;
    }
}
