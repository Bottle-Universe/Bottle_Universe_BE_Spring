package app.bottleuniverse.system;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

/**
 * 활성 상품 수. 세는 동안 기다리게 하지 않고 마지막으로 센 값을 바로 돌려준다.
 *
 * <p>Caddy와 Docker는 15초마다 {@code /health}를 부르고 5초 안에 답이 없으면 서버가 멈춘 것으로 본다.
 * 부를 때마다 상품을 세면 DB가 잠깐 느려진 것만으로 API 전체가 503이 된다.</p>
 */
@Component
class CatalogSize {

    private static final Logger log = LoggerFactory.getLogger(CatalogSize.class);
    private static final String COUNT = "SELECT COUNT(*) FROM products WHERE is_active = true";
    private static final int COUNT_TIMEOUT_SECONDS = 30;

    /** 센 지 이만큼 지나면 다시 센다. DB가 끊긴 것도 이만큼 늦게 알 수 있다. */
    private static final Duration FRESH_FOR = Duration.ofMinutes(1);
    /** 돌려줄 값이 없거나 지난번에 실패했을 때만 이만큼 기다린다. AI 서비스 확인(1초)까지 더해 5초를 넘지 않는다. */
    private static final Duration LONGEST_WAIT = Duration.ofSeconds(3);

    private final LongSupplier counter;
    private final Duration freshFor;
    private final Duration longestWait;

    private volatile Size last;
    private CompletableFuture<Size> counting;

    @Autowired
    CatalogSize(DataSource dataSource) {
        this(counterOf(dataSource), FRESH_FOR, LONGEST_WAIT);
    }

    CatalogSize(LongSupplier counter, Duration freshFor, Duration longestWait) {
        this.counter = counter;
        this.freshFor = freshFor;
        this.longestWait = longestWait;
    }

    /**
     * @param count 활성 상품 수. 모르면 0
     * @param error {@code count}를 믿을 수 없는 까닭. 정상이면 {@code null}
     */
    record Size(long count, String error, long countedAtNanos) {

        boolean isUsable() {
            return error == null;
        }
    }

    Size current() {
        Size known = last;
        boolean usable = known != null && known.isUsable();
        if (usable && System.nanoTime() - known.countedAtNanos() < freshFor.toNanos()) {
            return known;
        }
        CompletableFuture<Size> next = recount();
        if (usable) {
            return known;
        }
        try {
            return next.get(longestWait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            // DB에 연결되지 않은 것과 구분한다. 배포 스크립트는 catalog_unavailable이면 이전 버전으로 되돌린다.
            return known != null ? known : new Size(0L, "catalog_counting", System.nanoTime());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new Size(0L, "catalog_counting", System.nanoTime());
        } catch (ExecutionException ex) {
            throw new IllegalStateException(ex.getCause());
        }
    }

    /** 느린 DB에 같은 조회가 쌓이지 않게 한 번에 하나만 센다. */
    private synchronized CompletableFuture<Size> recount() {
        if (counting == null || counting.isDone()) {
            counting = CompletableFuture.supplyAsync(this::count, Thread::startVirtualThread);
        }
        return counting;
    }

    private Size count() {
        Size counted;
        try {
            long count = counter.getAsLong();
            counted = new Size(count, count == 0L ? "catalog_empty" : null, System.nanoTime());
        } catch (RuntimeException ex) {
            log.warn("Catalog health check failed: {}", NestedExceptionUtils.getMostSpecificCause(ex).getMessage());
            counted = new Size(0L, "catalog_unavailable", System.nanoTime());
        }
        last = counted;
        return counted;
    }

    private static LongSupplier counterOf(DataSource dataSource) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.setQueryTimeout(COUNT_TIMEOUT_SECONDS);
        return () -> {
            Long count = jdbc.queryForObject(COUNT, Long.class);
            return count != null ? count : 0L;
        };
    }
}
