package app.bottleuniverse.review;

import app.bottleuniverse.flavor.FlavorAxes;
import app.bottleuniverse.infra.ai.PythonAiGateway;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * 긴 리뷰 비동기 LLM 분석 3단계 상태 머신 워커 (Story 4).
 *
 * <ol>
 *   <li><b>Step 1 (Claim & Commit)</b>: {@code FOR UPDATE SKIP LOCKED}로 작업 임대 획득(300초 lease) 후 즉시 커밋.</li>
 *   <li><b>Step 2 (Lock-Free AI Call)</b>: DB 락 없이 Python AI(BizRouter) 호출 및 원문 인용 근거 검증({@link ReviewEvidenceGrounder}).</li>
 *   <li><b>Step 3 (Pessimistic Verify & Write)</b>: {@code FOR UPDATE} 재잠금 후 {@code content_version}과
 *       임대 시 획득한 {@code analysis_attempts}가 모두 일치할 때만 반영(Stale Write 및 리스 만료 덮어쓰기 원천 차단)하고
 *       {@link FlavorObservationChangedEvent}를 발행해 {@code TasteSpace} 캐시를 {@code AFTER_COMMIT} 무효화한다.</li>
 * </ol>
 */
@Service
public class LongReviewAnalysisWorker {

    private static final Logger log = LoggerFactory.getLogger(LongReviewAnalysisWorker.class);
    private static final long CIRCUIT_OPEN_RETRY_DELAY_SECONDS = 30L;

    private final JdbcClient jdbcClient;
    private final PythonAiGateway aiGateway;
    private final ReviewEvidenceGrounder grounder;
    private final ReviewProperties reviewProperties;
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher eventPublisher;
    private final TransactionTemplate tx;

    public LongReviewAnalysisWorker(
            JdbcClient jdbcClient,
            PythonAiGateway aiGateway,
            ReviewEvidenceGrounder grounder,
            ReviewProperties reviewProperties,
            ObjectMapper objectMapper,
            ApplicationEventPublisher eventPublisher,
            PlatformTransactionManager transactionManager
    ) {
        this.jdbcClient = jdbcClient;
        this.aiGateway = aiGateway;
        this.grounder = grounder;
        this.reviewProperties = reviewProperties;
        this.objectMapper = objectMapper;
        this.eventPublisher = eventPublisher;
        this.tx = new TransactionTemplate(transactionManager);
    }

    public record AnalysisJob(
            UUID reviewId,
            String productId,
            int contentVersion,
            int claimedAttempts,
            String body,
            String category
    ) {
    }

    public record BatchOutcome(int claimedCount, int processedCount, boolean configUnavailable) {
    }

    /**
     * 1회 폴링 배치 처리.
     * {@link PythonAiGateway.AiConfigUnavailableException} 발생 시 남은 잡 전체를 즉시 반납하고 배치를 중단한다.
     */
    public BatchOutcome processBatch(int limit) {
        List<AnalysisJob> jobs = claimAnalysisJobs(limit);
        int processed = 0;
        for (int i = 0; i < jobs.size(); i++) {
            AnalysisJob job = jobs.get(i);
            JobResult result = processSingleJob(job);
            if (result == JobResult.CONFIG_UNAVAILABLE) {
                for (int j = i + 1; j < jobs.size(); j++) {
                    releaseJob(jobs.get(j), 0L);
                }
                return new BatchOutcome(jobs.size(), processed, true);
            }
            processed++;
        }
        return new BatchOutcome(jobs.size(), processed, false);
    }

    public List<AnalysisJob> claimAnalysisJobs(int limit) {
        return tx.execute(status -> {
            OffsetDateTime now = nowUtc();
            List<ClaimRow> rows = jdbcClient.sql("""
                    SELECT r.id, r.product_id, r.content_version, r.body,
                           r.analysis_attempts, r.analysis_error_code, p.category
                    FROM product_reviews r
                    JOIN products p ON p.id = r.product_id
                    WHERE r.review_type = 'long'
                      AND r.analysis_status IN ('pending', 'processing', 'failed')
                      AND r.analysis_available_at IS NOT NULL
                      AND r.analysis_available_at <= :now
                    ORDER BY r.analysis_available_at ASC, r.id ASC
                    LIMIT :limit
                    FOR UPDATE OF r SKIP LOCKED
                    """)
                    .param("now", now)
                    .param("limit", limit)
                    .query((rs, rowNum) -> new ClaimRow(
                            rs.getObject("id", UUID.class),
                            rs.getString("product_id"),
                            rs.getInt("content_version"),
                            rs.getString("body"),
                            rs.getInt("analysis_attempts"),
                            rs.getString("analysis_error_code"),
                            rs.getString("category")
                    ))
                    .list();

            List<AnalysisJob> claimed = new ArrayList<>();
            int maxAttempts = reviewProperties.getAnalysisMaxAttempts();
            int leaseSeconds = reviewProperties.getAnalysisLeaseSeconds();

            for (ClaimRow row : rows) {
                if (row.attempts() >= maxAttempts) {
                    jdbcClient.sql("""
                            UPDATE product_reviews
                            SET analysis_status = 'failed',
                                analysis_error_code = :errCode,
                                analysis_available_at = NULL
                            WHERE id = :id
                            """)
                            .param("errCode", row.errorCode() != null ? row.errorCode() : "analysis_timeout")
                            .param("id", row.id())
                            .update();
                    continue;
                }
                int nextAttempts = row.attempts() + 1;
                jdbcClient.sql("""
                        UPDATE product_reviews
                        SET analysis_status = 'processing',
                            analysis_attempts = :nextAttempts,
                            analysis_error_code = NULL,
                            analysis_available_at = :leaseUntil
                        WHERE id = :id
                        """)
                        .param("nextAttempts", nextAttempts)
                        .param("leaseUntil", now.plusSeconds(leaseSeconds))
                        .param("id", row.id())
                        .update();
                claimed.add(new AnalysisJob(row.id(), row.productId(), row.contentVersion(), nextAttempts,
                        row.body() != null ? row.body() : "", row.category()));
            }
            return claimed;
        });
    }

    private enum JobResult {
        DONE,
        CONFIG_UNAVAILABLE
    }

    private JobResult processSingleJob(AnalysisJob job) {
        try {
            // Step 2: Lock-free external AI call & evidence grounding
            PythonAiGateway.ReviewAnalysisRawResponse raw = aiGateway.analyzeLongReview(job.body(), job.category());
            ReviewEvidenceGrounder.GroundedAnalysis grounded = grounder.ground(job.body(), raw);
            // Step 3: Pessimistic re-lock + content_version & lease attempt check + commit
            recordSuccess(job, grounded);
            return JobResult.DONE;
        } catch (PythonAiGateway.AiConfigUnavailableException ex) {
            log.error("AI gateway config unavailable; releasing job {} and aborting batch: {}", job.reviewId(), ex.getMessage());
            releaseJob(job, 0L);
            return JobResult.CONFIG_UNAVAILABLE;
        } catch (CallNotPermittedException | BulkheadFullException ex) {
            // AI outage/backpressure must NOT burn review analysis_attempts
            log.warn("AI circuit/bulkhead unavailable for {}; releasing job with {}s delay", job.reviewId(), CIRCUIT_OPEN_RETRY_DELAY_SECONDS);
            releaseJob(job, CIRCUIT_OPEN_RETRY_DELAY_SECONDS);
            return JobResult.DONE;
        } catch (PythonAiGateway.ReviewAnalysisException ex) {
            log.warn("Long review analysis failed for {}: code={} retryable={}", job.reviewId(), ex.code(), ex.retryable());
            recordFailure(job, ex.code(), ex.retryable());
            return JobResult.DONE;
        } catch (Exception ex) {
            log.warn("Unexpected error during long review analysis for {}: {}", job.reviewId(), ex.getMessage());
            recordFailure(job, "analysis_error", true);
            return JobResult.DONE;
        }
    }

    public boolean recordSuccess(AnalysisJob job, ReviewEvidenceGrounder.GroundedAnalysis grounded) {
        Boolean applied = tx.execute(status -> {
            LockedState state = lockIfMatchingLease(job);
            if (state == null) {
                return false;
            }
            OffsetDateTime now = nowUtc();
            if (grounded.hasAnyScore()) {
                upsertLongObservation(job, state.body(), grounded, now);
                jdbcClient.sql("""
                        UPDATE product_reviews
                        SET analysis_status = 'succeeded',
                            analysis_error_code = NULL,
                            analysis_available_at = NULL,
                            analyzed_at = :now
                        WHERE id = :id
                        """)
                        .param("now", now)
                        .param("id", job.reviewId())
                        .update();
                eventPublisher.publishEvent(new FlavorObservationChangedEvent(job.productId()));
            } else {
                int dropped = jdbcClient.sql("DELETE FROM flavor_observations WHERE review_id = :reviewId")
                        .param("reviewId", job.reviewId())
                        .update();
                jdbcClient.sql("""
                        UPDATE product_reviews
                        SET analysis_status = 'no_flavor',
                            analysis_error_code = NULL,
                            analysis_available_at = NULL,
                            analyzed_at = :now
                        WHERE id = :id
                        """)
                        .param("now", now)
                        .param("id", job.reviewId())
                        .update();
                if (dropped > 0) {
                    eventPublisher.publishEvent(new FlavorObservationChangedEvent(job.productId()));
                }
            }
            return true;
        });
        return Boolean.TRUE.equals(applied);
    }

    public boolean recordFailure(AnalysisJob job, String errorCode, boolean retryable) {
        Boolean applied = tx.execute(status -> {
            LockedState state = lockIfMatchingLease(job);
            if (state == null) {
                return false;
            }
            OffsetDateTime nextAt = null;
            if (retryable && state.attempts() < reviewProperties.getAnalysisMaxAttempts()) {
                long delaySec = reviewProperties.getAnalysisBackoffSeconds()
                        * (1L << Math.max(state.attempts() - 1, 0));
                nextAt = nowUtc().plusSeconds(delaySec);
            }
            jdbcClient.sql("""
                    UPDATE product_reviews
                    SET analysis_status = 'failed',
                        analysis_error_code = :errCode,
                        analysis_available_at = :nextAt
                    WHERE id = :id
                    """)
                    .param("errCode", errorCode)
                    .param("nextAt", nextAt)
                    .param("id", job.reviewId())
                    .update();
            return true;
        });
        return Boolean.TRUE.equals(applied);
    }

    public void releaseJob(AnalysisJob job, long delaySeconds) {
        tx.executeWithoutResult(status -> {
            LockedState state = lockIfMatchingLease(job);
            if (state == null) {
                return;
            }
            jdbcClient.sql("""
                    UPDATE product_reviews
                    SET analysis_status = 'pending',
                        analysis_attempts = GREATEST(analysis_attempts - 1, 0),
                        analysis_available_at = :nextAt
                    WHERE id = :id
                    """)
                    .param("nextAt", nowUtc().plusSeconds(Math.max(0L, delaySeconds)))
                    .param("id", job.reviewId())
                    .update();
        });
    }

    private LockedState lockIfMatchingLease(AnalysisJob job) {
        LockedState state = jdbcClient.sql("""
                SELECT review_type, body, content_version, analysis_status, analysis_attempts
                FROM product_reviews
                WHERE id = :id
                FOR UPDATE
                """)
                .param("id", job.reviewId())
                .query((rs, rowNum) -> new LockedState(
                        rs.getString("review_type"),
                        rs.getString("body"),
                        rs.getInt("content_version"),
                        rs.getString("analysis_status"),
                        rs.getInt("analysis_attempts")
                ))
                .optional()
                .orElse(null);
        if (state == null
                || !"long".equals(state.reviewType())
                || !"processing".equals(state.analysisStatus())
                || state.contentVersion() != job.contentVersion()
                || state.attempts() != job.claimedAttempts()) {
            return null;
        }
        return state;
    }

    private void upsertLongObservation(
            AnalysisJob job,
            String body,
            ReviewEvidenceGrounder.GroundedAnalysis grounded,
            OffsetDateTime now
    ) {
        String inputHash = sha256Hex(body != null ? body : "");
        String evidenceJson = toJson(grounded.evidence());

        UUID existingId = jdbcClient.sql("SELECT id FROM flavor_observations WHERE review_id = :reviewId FOR UPDATE")
                .param("reviewId", job.reviewId())
                .query(UUID.class)
                .optional()
                .orElse(null);

        if (existingId == null) {
            var spec = jdbcClient.sql("""
                    INSERT INTO flavor_observations (
                        id, product_id, review_id, source_type, source_key, review_content_version,
                        sweet, acidity, umami, tannin, body,
                        carbonation, alcohol, finish, fruity, floral_herbal,
                        nutty_roasted, oak_vanilla, spicy, yeast_earthy, peat_smoky,
                        model_name, prompt_version, input_hash, evidence, created_at, updated_at
                    ) VALUES (
                        :id, :productId, :reviewId, 'long_review_llm', NULL, :ver,
                        :sweet, :acidity, :umami, :tannin, :body,
                        :carbonation, :alcohol, :finish, :fruity, :floral_herbal,
                        :nutty_roasted, :oak_vanilla, :spicy, :yeast_earthy, :peat_smoky,
                        :modelName, :promptVersion, :inputHash, :evidence::jsonb, :now, :now
                    )
                    """)
                    .param("id", UUID.randomUUID())
                    .param("productId", job.productId())
                    .param("reviewId", job.reviewId())
                    .param("ver", job.contentVersion())
                    .param("modelName", grounded.modelName())
                    .param("promptVersion", grounded.promptVersion())
                    .param("inputHash", inputHash)
                    .param("evidence", evidenceJson)
                    .param("now", now);
            for (String axis : FlavorAxes.AXES) {
                spec = spec.param(axis, grounded.scores().get(axis));
            }
            spec.update();
        } else {
            var spec = jdbcClient.sql("""
                    UPDATE flavor_observations
                    SET source_type = 'long_review_llm',
                        review_content_version = :ver,
                        sweet = :sweet, acidity = :acidity, umami = :umami, tannin = :tannin, body = :body,
                        carbonation = :carbonation, alcohol = :alcohol, finish = :finish, fruity = :fruity,
                        floral_herbal = :floral_herbal, nutty_roasted = :nutty_roasted, oak_vanilla = :oak_vanilla,
                        spicy = :spicy, yeast_earthy = :yeast_earthy, peat_smoky = :peat_smoky,
                        model_name = :modelName, prompt_version = :promptVersion, input_hash = :inputHash,
                        evidence = :evidence::jsonb, updated_at = :now
                    WHERE id = :id
                    """)
                    .param("id", existingId)
                    .param("ver", job.contentVersion())
                    .param("modelName", grounded.modelName())
                    .param("promptVersion", grounded.promptVersion())
                    .param("inputHash", inputHash)
                    .param("evidence", evidenceJson)
                    .param("now", now);
            for (String axis : FlavorAxes.AXES) {
                spec = spec.param(axis, grounded.scores().get(axis));
            }
            spec.update();
        }
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static OffsetDateTime nowUtc() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }

    private record ClaimRow(
            UUID id, String productId, int contentVersion, String body,
            int attempts, String errorCode, String category
    ) {
    }

    private record LockedState(
            String reviewType, String body, int contentVersion, String analysisStatus, int attempts
    ) {
    }
}
