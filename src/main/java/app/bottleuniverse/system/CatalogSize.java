package app.bottleuniverse.system;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.Statement;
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
    private static final Duration COUNT_TIMEOUT = Duration.ofSeconds(30);

    /** 센 지 이만큼 지나면 다시 센다. */
    private static final Duration FRESH_FOR = Duration.ofMinutes(1);
    /** 다시 세는 동안에도 이만큼까지만 지난 값을 돌려준다. */
    private static final Duration USABLE_FOR = Duration.ofMinutes(5);
    /** 돌려줄 값이 없을 때만 이만큼 기다린다. AI 서비스 확인(1초)까지 더해 5초를 넘지 않는다. */
    private static final Duration LONGEST_WAIT = Duration.ofSeconds(3);

    private final LongSupplier counter;
    private final Duration freshFor;
    private final Duration usableFor;
    private final Duration longestWait;

    private volatile Size last;
    private CompletableFuture<Size> counting;

    @Autowired
    CatalogSize(DataSource dataSource) {
        this(counterOf(dataSource, COUNT_TIMEOUT), FRESH_FOR, USABLE_FOR, LONGEST_WAIT);
    }

    CatalogSize(LongSupplier counter, Duration freshFor, Duration usableFor, Duration longestWait) {
        this.counter = counter;
        this.freshFor = freshFor;
        this.usableFor = usableFor;
        this.longestWait = longestWait;
    }

    /**
     * @param count 활성 상품 수. 모르면 0
     * @param error {@code count}를 믿을 수 없는 까닭. 정상이면 {@code null}
     */
    record Size(long count, String error, long countedAtNanos) {

        private static Size failed(String error) {
            return new Size(0L, error, System.nanoTime());
        }

        private boolean isUsableFor(Duration age) {
            return error == null && System.nanoTime() - countedAtNanos < age.toNanos();
        }
    }

    Size current() {
        Size known = last;
        if (known != null && known.isUsableFor(freshFor)) {
            return known;
        }
        CompletableFuture<Size> next = recount();
        if (known != null && known.isUsableFor(usableFor)) {
            return known;
        }
        try {
            return next.get(longestWait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            // DB에 연결되지 않은 것(catalog_unavailable)과 구분한다. 배포 스크립트는 이 값이면 조금 더 기다린다.
            return known != null && known.error() != null ? known : Size.failed("catalog_counting");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Size.failed("catalog_counting");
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
            counted = Size.failed("catalog_unavailable");
        }
        last = counted;
        return counted;
    }

    /** {@code timeout} 안에 세지 못하면 실패하는 조회. */
    static LongSupplier counterOf(DataSource dataSource, Duration timeout) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        ConnectionCallback<Long> count = connection -> {
            // 조회 제한 시간은 DB가 답해야 끝난다. 연결이 응답 없이 멈추면 읽기를 끊어야 다음에 다시 셀 수 있다.
            // 연결을 풀에 돌려주면 HikariCP가 원래 값으로 되돌린다.
            connection.setNetworkTimeout(Runnable::run, Math.toIntExact(timeout.plusSeconds(1).toMillis()));
            try (Statement statement = connection.createStatement()) {
                statement.setQueryTimeout(Math.toIntExact(timeout.toSeconds()));
                try (ResultSet rows = statement.executeQuery(COUNT)) {
                    rows.next();
                    return rows.getLong(1);
                }
            }
        };
        return () -> jdbc.execute(count);
    }
}
