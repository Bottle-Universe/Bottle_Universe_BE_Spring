package app.bottleuniverse.lookup;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 웹 보강 저장({@code saveWeb}) 직후 전체 검색을 블로킹하던 동기
 * {@code REFRESH MATERIALIZED VIEW product_term_stats}를 대체하는
 * 비동기 쓰로틀(최소 간격 30초 기본) {@code CONCURRENTLY} 갱신기 (ADR-0002 / Story 3).
 *
 * <p>{@code V1}의 고유 인덱스 {@code ix_product_term_stats_token}을 활용해
 * 읽기 무락(Lock-Free Read) 상태를 유지하며, 갱신 실패 시 1회 백오프 재예약을 수행한다.</p>
 */
@Component
public class CatalogTermStatsRefresher {

    private static final Logger log = LoggerFactory.getLogger(CatalogTermStatsRefresher.class);

    private final JdbcClient jdbcClient;
    private final long minIntervalMs;
    private final AtomicBoolean scheduled = new AtomicBoolean(false);
    private volatile long lastRefreshEpochMs = 0L;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "mv-term-stats-refresher");
        t.setDaemon(true);
        return t;
    });

    public CatalogTermStatsRefresher(
            JdbcClient jdbcClient,
            @Value("${app.lookup.term-stats-min-interval-ms:30000}") long minIntervalMs
    ) {
        this.jdbcClient = jdbcClient;
        this.minIntervalMs = Math.max(500L, minIntervalMs);
    }

    /** 여러 건의 saveWeb이 몰려도 최소 간격(기본 30초)당 최대 1회만 CONCURRENTLY 갱신한다. */
    public void scheduleRefresh() {
        if (scheduled.compareAndSet(false, true)) {
            long elapsed = System.currentTimeMillis() - lastRefreshEpochMs;
            long delay = elapsed >= minIntervalMs ? 500L : Math.max(500L, minIntervalMs - elapsed);
            executor.schedule(this::runRefreshSafe, delay, TimeUnit.MILLISECONDS);
        }
    }

    public void refreshNowConcurrently() {
        jdbcClient.sql("REFRESH MATERIALIZED VIEW CONCURRENTLY product_term_stats").update();
        lastRefreshEpochMs = System.currentTimeMillis();
    }

    private void runRefreshSafe() {
        scheduled.set(false);
        try {
            refreshNowConcurrently();
        } catch (Exception ex) {
            log.warn("Async CONCURRENTLY refresh of product_term_stats failed; rescheduling: {}", ex.getMessage());
            if (scheduled.compareAndSet(false, true)) {
                executor.schedule(this::runRefreshSafe, minIntervalMs, TimeUnit.MILLISECONDS);
            }
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
