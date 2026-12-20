package app.bottleuniverse.auth.repository;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

/**
 * 외부 OAuth 토큰 폐기 재시도용 내구성 Outbox 저장소.
 *
 * <p>만료된 가입 대기 행, 로그인 실패 고아 토큰, 탈퇴 시 무효화된 가입 대기 행의 Apple refresh token을
 * 영속화하고, 실제 외부 revoke가 성공한 경우에만 행을 삭제한다.</p>
 */
@Repository
public class ProviderRevokeOutboxRepository {

    public record OutboxEntry(UUID id, String provider, String tokenValue, int attempts) {}

    private final JdbcClient jdbcClient;

    public ProviderRevokeOutboxRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public void enqueueAppleRevoke(String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) {
            return;
        }
        jdbcClient.sql("""
                INSERT INTO provider_revoke_outbox (provider, token_value)
                VALUES ('apple', :token)
                """)
                .param("token", refreshToken.strip())
                .update();
    }

    public List<OutboxEntry> claimDueBatch(int batchSize, int leaseSeconds) {
        int safeLimit = Math.max(1, batchSize);
        int safeLease = Math.max(10, leaseSeconds);
        return jdbcClient.sql("""
                WITH due AS (
                    SELECT id
                    FROM provider_revoke_outbox
                    WHERE next_attempt_at <= CURRENT_TIMESTAMP
                    ORDER BY next_attempt_at ASC, created_at ASC
                    LIMIT :limit
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE provider_revoke_outbox o
                SET next_attempt_at = CURRENT_TIMESTAMP + (:leaseSeconds * interval '1 second')
                FROM due
                WHERE o.id = due.id
                RETURNING o.id, o.provider, o.token_value, o.attempts
                """)
                .param("limit", safeLimit)
                .param("leaseSeconds", safeLease)
                .query((rs, rowNum) -> new OutboxEntry(
                        rs.getObject("id", UUID.class),
                        rs.getString("provider"),
                        rs.getString("token_value"),
                        rs.getInt("attempts")))
                .list();
    }

    public void deleteById(UUID id) {
        jdbcClient.sql("DELETE FROM provider_revoke_outbox WHERE id = :id")
                .param("id", id)
                .update();
    }

    public void recordFailure(UUID id, String reason, long backoffSeconds) {
        long safeBackoff = Math.max(5L, backoffSeconds);
        jdbcClient.sql("""
                UPDATE provider_revoke_outbox
                SET attempts = attempts + 1,
                    last_error_reason = :reason,
                    next_attempt_at = CURRENT_TIMESTAMP + (:backoffSeconds * interval '1 second')
                WHERE id = :id
                """)
                .param("id", id)
                .param("reason", reason)
                .param("backoffSeconds", safeBackoff)
                .update();
    }
}
