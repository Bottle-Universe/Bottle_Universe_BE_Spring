package app.bottleuniverse.auth.repository;

import app.bottleuniverse.auth.external.SocialProfile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public class SocialSignupRepository {

    /**
     * 신뢰 가능 이메일 정책 버전.
     * 버전 2: Google(@gmail.com 또는 일치하는 hd) / Kakao(@kakao.com) 기준 적용.
     * 롤링 배포 중 구버전이 생성한 행(email_trust_version IS NULL 또는 < 2)은
     * Google·Kakao에 한해 email_verified=false로 강등한다(Apple 기준은 동일하므로 유지).
     */
    public static final int CURRENT_EMAIL_TRUST_VERSION = 2;

    public record PendingIdentity(String provider, String providerSubject, String email, boolean emailVerified) {}

    public record ExpiredMoveResult(long deletedCount, long enqueuedCount) {}

    private final JdbcClient jdbcClient;

    public SocialSignupRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    /**
     * {@code (provider, provider_subject)} 단위의 트랜잭션 범위 advisory lock을 획득해
     * 계정 삭제, 소셜 로그인/대기 토큰 저장, 소셜 가입 완료({@code /v1/auth/oauth/complete})를 직렬화한다.
     *
     * <p>전역 잠금 순서상 반드시 {@code users(id) FOR UPDATE} 이전(Level 1)에 정렬된 순서로 호출해야 교착을 방지할 수 있다.</p>
     */
    public void lockSocialIdentity(String provider, String providerSubject) {
        jdbcClient.sql("SELECT 1 FROM pg_advisory_xact_lock(hashtextextended('social_identity:' || :provider || ':' || :subject, 0))")
                .param("provider", provider)
                .param("subject", providerSubject)
                .query(Integer.class)
                .single();
    }

    public void save(String tokenHash, SocialProfile profile) {
        jdbcClient.sql("""
                INSERT INTO pending_social_signups
                    (token_hash, provider, provider_subject, email, email_verified, email_trust_version,
                     display_name, provider_refresh_token, expires_at)
                VALUES (:hash, :provider, :subject, :email, :verified, :trustVersion,
                        :name, :refresh, clock_timestamp() + interval '10 minutes')
                """)
                .param("hash", tokenHash)
                .param("provider", profile.provider())
                .param("subject", profile.subject())
                .param("email", profile.email())
                .param("verified", profile.emailVerified())
                .param("trustVersion", CURRENT_EMAIL_TRUST_VERSION)
                .param("name", profile.displayName())
                .param("refresh", profile.providerRefreshToken())
                .update();
    }

    public Optional<PendingIdentity> findPendingIdentityByTokenHash(String tokenHash) {
        return jdbcClient.sql("""
                SELECT provider, provider_subject, email, email_verified, email_trust_version
                FROM pending_social_signups
                WHERE token_hash = :hash AND expires_at > clock_timestamp()
                """)
                .param("hash", tokenHash)
                .query((rs, rowNum) -> {
                    String provider = rs.getString("provider");
                    Integer trustVersion = (Integer) rs.getObject("email_trust_version", Integer.class);
                    boolean effectiveVerified = resolveEffectiveEmailVerified(
                            provider,
                            rs.getBoolean("email_verified"),
                            trustVersion
                    );
                    return new PendingIdentity(
                            provider,
                            rs.getString("provider_subject"),
                            rs.getString("email"),
                            effectiveVerified);
                })
                .optional();
    }

    // 가입과 같은 트랜잭션에서 소비하므로 실패 시 복원되고, 병렬 요청 중 하나만 완료된다.
    public Optional<SocialProfile> deleteUnexpired(String tokenHash) {
        return jdbcClient.sql("""
                DELETE FROM pending_social_signups
                WHERE token_hash = :hash AND expires_at > clock_timestamp()
                RETURNING provider, provider_subject, email, email_verified, email_trust_version,
                          display_name, provider_refresh_token
                """)
                .param("hash", tokenHash)
                .query((rs, rowNum) -> {
                    String provider = rs.getString("provider");
                    Integer trustVersion = (Integer) rs.getObject("email_trust_version", Integer.class);
                    boolean effectiveVerified = resolveEffectiveEmailVerified(
                            provider,
                            rs.getBoolean("email_verified"),
                            trustVersion
                    );
                    return new SocialProfile(
                            provider,
                            rs.getString("provider_subject"),
                            rs.getString("email"),
                            effectiveVerified,
                            rs.getString("display_name"),
                            rs.getString("provider_refresh_token"));
                })
                .optional();
    }

    static boolean resolveEffectiveEmailVerified(String provider, boolean storedVerified, Integer trustVersion) {
        if (!storedVerified) {
            return false;
        }
        if ("apple".equals(provider)) {
            return true;
        }
        return trustVersion != null && trustVersion >= CURRENT_EMAIL_TRUST_VERSION;
    }

    public List<String> deleteByProviderAndSubjectReturningAppleTokens(String provider, String providerSubject) {
        return jdbcClient.sql("""
                DELETE FROM pending_social_signups
                WHERE provider = :provider AND provider_subject = :subject
                RETURNING provider, provider_refresh_token
                """)
                .param("provider", provider)
                .param("subject", providerSubject)
                .query((rs, rowNum) -> "apple".equals(rs.getString("provider"))
                        ? rs.getString("provider_refresh_token")
                        : null)
                .list()
                .stream()
                .filter(token -> token != null && !token.isBlank())
                .toList();
    }

    /**
     * 만료된 {@code pending_social_signups} 행을 배치 상한만큼 잠가 삭제하면서,
     * Apple refresh token은 같은 원자적 문장에서 {@code provider_revoke_outbox}로 이관한다.
     * 따라서 프로세스가 중단되거나 Apple revoke가 실패해도 토큰이 유실되지 않는다.
     */
    public ExpiredMoveResult moveExpiredToOutbox(int batchSize) {
        int safeLimit = Math.max(1, batchSize);
        return jdbcClient.sql("""
                WITH expired AS (
                    SELECT token_hash
                    FROM pending_social_signups
                    WHERE expires_at <= clock_timestamp()
                    ORDER BY expires_at ASC
                    LIMIT :limit
                    FOR UPDATE SKIP LOCKED
                ),
                deleted AS (
                    DELETE FROM pending_social_signups p
                    USING expired e
                    WHERE p.token_hash = e.token_hash
                    RETURNING p.provider, p.provider_refresh_token
                ),
                enqueued AS (
                    INSERT INTO provider_revoke_outbox (provider, token_value)
                    SELECT 'apple', btrim(provider_refresh_token)
                    FROM deleted
                    WHERE provider = 'apple'
                      AND provider_refresh_token IS NOT NULL
                      AND btrim(provider_refresh_token) <> ''
                    RETURNING id
                )
                SELECT (SELECT count(*) FROM deleted) AS deleted_count,
                       (SELECT count(*) FROM enqueued) AS enqueued_count
                """)
                .param("limit", safeLimit)
                .query((rs, rowNum) -> new ExpiredMoveResult(
                        rs.getLong("deleted_count"),
                        rs.getLong("enqueued_count")))
                .single();
    }
}
