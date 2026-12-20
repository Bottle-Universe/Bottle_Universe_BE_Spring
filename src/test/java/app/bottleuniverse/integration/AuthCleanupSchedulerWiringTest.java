package app.bottleuniverse.integration;

import app.bottleuniverse.auth.external.OAuthProviderClient;
import app.bottleuniverse.auth.service.AuthCleanupScheduler;
import app.bottleuniverse.support.PostgresRedisTestcontainersBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;

/**
 * {@code app.review.worker.enabled=false} 상태에서도 {@link AuthCleanupScheduler}가 독립적으로
 * 활성화되어 만료된 {@code pending_social_signups}와 {@code provider_revoke_outbox}를 소진함을 검증한다.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestPropertySource(properties = {
        "app.review.worker.enabled=false",
        "app.auth.cleanup.enabled=true",
        "app.auth.cleanup.poll-interval-ms=200"
})
class AuthCleanupSchedulerWiringTest extends PostgresRedisTestcontainersBase {

    @Autowired
    private AuthCleanupScheduler authCleanupScheduler;

    @Autowired
    private JdbcClient jdbcClient;

    @MockitoBean
    private OAuthProviderClient oauthProviderClient;

    @Test
    void authCleanupSchedulerRunsEvenWhenReviewWorkerIsDisabled() throws Exception {
        assertThat(authCleanupScheduler).isNotNull();

        jdbcClient.sql("DELETE FROM provider_revoke_outbox").update();
        jdbcClient.sql("DELETE FROM pending_social_signups").update();

        jdbcClient.sql("""
                INSERT INTO pending_social_signups
                    (token_hash, provider, provider_subject, email, email_verified, display_name,
                     provider_refresh_token, expires_at)
                VALUES
                    ('expired-sched-hash-1', 'apple', 'apple-sched-sub', null, false, null,
                     'apple-sched-expired-rt', CURRENT_TIMESTAMP - interval '5 minutes')
                """).update();

        long remainingPending = 1L;
        long remainingOutbox = 1L;
        for (int i = 0; i < 30; i++) {
            remainingPending = jdbcClient.sql("SELECT count(*) FROM pending_social_signups WHERE token_hash = 'expired-sched-hash-1'")
                    .query(Long.class).single();
            remainingOutbox = jdbcClient.sql("SELECT count(*) FROM provider_revoke_outbox")
                    .query(Long.class).single();
            if (remainingPending == 0L && remainingOutbox == 0L) {
                break;
            }
            Thread.sleep(100);
        }

        assertThat(remainingPending).isZero();
        assertThat(remainingOutbox).isZero();
        verify(oauthProviderClient).revokeAppleToken("apple-sched-expired-rt");
    }
}
