package app.bottleuniverse.integration;

import app.bottleuniverse.auth.entity.User;
import app.bottleuniverse.auth.repository.UserRepository;
import app.bottleuniverse.infra.ai.PythonAiGateway;
import app.bottleuniverse.review.LongReviewAnalysisScheduler;
import app.bottleuniverse.support.PostgresRedisTestcontainersBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * P0-1 검증: {@code app.review.worker.enabled=true}일 때 {@link LongReviewAnalysisScheduler} 빈이
 * 자동 등록되어 {@code pending} 긴 리뷰를 실제로 분석·완료 처리함을 증명한다.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestPropertySource(properties = {
        "app.review.worker.enabled=true",
        "app.review.worker.poll-interval-ms=200"
})
class LongReviewSchedulerWiringTest extends PostgresRedisTestcontainersBase {

    @Autowired
    private LongReviewAnalysisScheduler scheduler;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private UserRepository userRepository;

    @MockitoBean
    private PythonAiGateway aiGateway;

    @Test
    void scheduledWorkerBeanProcessesPendingLongReviewAutomatically() throws Exception {
        assertThat(scheduler).isNotNull();

        jdbcClient.sql("DELETE FROM flavor_observations").update();
        jdbcClient.sql("DELETE FROM product_reviews").update();
        jdbcClient.sql("DELETE FROM scan_histories").update();
        jdbcClient.sql("DELETE FROM user_products").update();
        jdbcClient.sql("DELETE FROM products").update();
        jdbcClient.sql("DELETE FROM users").update();

        User u = User.createSocialUser("sched@example.com", "스케줄유저", "스케줄유저", null);
        userRepository.save(u);
        jdbcClient.sql("""
                INSERT INTO products (id, name, brand, category, country, source, is_active)
                VALUES ('sched_p1', 'Ardbeg Uigeadail', 'Ardbeg', '위스키', '스코틀랜드', 'gold', true)
                """).update();

        when(aiGateway.analyzeLongReview(anyString(), anyString())).thenReturn(
                new PythonAiGateway.ReviewAnalysisRawResponse(
                        List.of(new PythonAiGateway.RawFlavorClaim("peat_smoky", 9, "진한 피트")),
                        "anthropic/claude-opus-5.5",
                        "review-flavor-v2"
                )
        );

        UUID reviewId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbcClient.sql("""
                INSERT INTO product_reviews
                    (id, user_id, product_id, review_type, body, content_version,
                     analysis_status, analysis_attempts, analysis_available_at, created_at, updated_at)
                VALUES
                    (:id, :uid, 'sched_p1', 'long', '진한 피트와 셰리 달콤함이 조화롭습니다.', 1,
                     'pending', 0, :now, :now, :now)
                """)
                .param("id", reviewId)
                .param("uid", u.getId())
                .param("now", now)
                .update();

        // Wait up to 3 seconds for @Scheduled poller to pick up and complete the pending review
        String finalStatus = null;
        for (int i = 0; i < 30; i++) {
            finalStatus = jdbcClient.sql("SELECT analysis_status FROM product_reviews WHERE id = :id")
                    .param("id", reviewId).query(String.class).single();
            if ("succeeded".equals(finalStatus)) {
                break;
            }
            Thread.sleep(100);
        }
        assertThat(finalStatus).isEqualTo("succeeded");
    }
}
