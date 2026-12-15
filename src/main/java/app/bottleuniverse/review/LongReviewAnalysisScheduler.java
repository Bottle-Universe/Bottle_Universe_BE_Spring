package app.bottleuniverse.review;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 긴 리뷰 비동기 분석 주기 폴링 러너 (P0-1).
 *
 * <p>다중 인스턴스 환경에서도 {@link LongReviewAnalysisWorker#claimAnalysisJobs(int)}가
 * PostgreSQL {@code FOR UPDATE OF r SKIP LOCKED}를 사용하므로 중복 처리 없이 수평 확장이 가능하다.
 * 배치 크기 기본값(3건)은 단일 호출 최대 타임아웃(50초) × 3 &lt; 리스 시간(300초)을 보장한다.
 * 설정 오류(API 키 누락·모델 오류) 감지 시 {@code configBackoffSeconds} 동안 폴링을 일시 정지한다.</p>
 */
@Component
@ConditionalOnProperty(prefix = "app.review.worker", name = "enabled", havingValue = "true", matchIfMissing = true)
public class LongReviewAnalysisScheduler {

    private static final Logger log = LoggerFactory.getLogger(LongReviewAnalysisScheduler.class);

    private final LongReviewAnalysisWorker worker;
    private final int batchSize;
    private final long configBackoffSeconds;
    private final AtomicReference<Instant> pausedUntil = new AtomicReference<>(Instant.EPOCH);

    public LongReviewAnalysisScheduler(
            LongReviewAnalysisWorker worker,
            @Value("${app.review.worker.batch-size:3}") int batchSize,
            @Value("${app.review.worker.config-backoff-seconds:60}") long configBackoffSeconds
    ) {
        this.worker = worker;
        this.batchSize = Math.max(1, batchSize);
        this.configBackoffSeconds = Math.max(5L, configBackoffSeconds);
    }

    @Scheduled(fixedDelayString = "${app.review.worker.poll-interval-ms:5000}")
    public void pollPendingReviews() {
        Instant now = Instant.now();
        if (now.isBefore(pausedUntil.get())) {
            return;
        }
        try {
            LongReviewAnalysisWorker.BatchOutcome outcome = worker.processBatch(batchSize);
            if (outcome.configUnavailable()) {
                Instant until = Instant.now().plusSeconds(configBackoffSeconds);
                pausedUntil.set(until);
                log.warn("Long-review worker paused until {} due to AI gateway config error", until);
            }
        } catch (Exception ex) {
            log.warn("Long-review scheduler poll iteration failed: {}", ex.getMessage());
        }
    }
}
