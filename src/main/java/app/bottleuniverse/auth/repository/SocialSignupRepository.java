package app.bottleuniverse.auth.repository;

import app.bottleuniverse.auth.external.SocialProfile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public class SocialSignupRepository {

    private final JdbcClient jdbcClient;

    public SocialSignupRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public void save(String tokenHash, SocialProfile profile) {
        jdbcClient.sql("""
                INSERT INTO pending_social_signups
                    (token_hash, provider, provider_subject, email, email_verified, display_name,
                     provider_refresh_token, expires_at)
                VALUES (:hash, :provider, :subject, :email, :verified, :name, :refresh,
                        clock_timestamp() + interval '10 minutes')
                """)
                .param("hash", tokenHash)
                .param("provider", profile.provider())
                .param("subject", profile.subject())
                .param("email", profile.email())
                .param("verified", profile.emailVerified())
                .param("name", profile.displayName())
                .param("refresh", profile.providerRefreshToken())
                .update();
    }

    // 가입과 같은 트랜잭션에서 소비하므로 실패 시 복원되고, 병렬 요청 중 하나만 완료된다.
    public Optional<SocialProfile> deleteUnexpired(String tokenHash) {
        return jdbcClient.sql("""
                DELETE FROM pending_social_signups
                WHERE token_hash = :hash AND expires_at > clock_timestamp()
                RETURNING provider, provider_subject, email, email_verified, display_name, provider_refresh_token
                """)
                .param("hash", tokenHash)
                .query((rs, rowNum) -> new SocialProfile(
                        rs.getString("provider"),
                        rs.getString("provider_subject"),
                        rs.getString("email"),
                        rs.getBoolean("email_verified"),
                        rs.getString("display_name"),
                        rs.getString("provider_refresh_token")))
                .optional();
    }

    public List<String> deleteExpiredReturningAppleRefreshTokens() {
        return jdbcClient.sql("""
                DELETE FROM pending_social_signups
                WHERE expires_at <= CURRENT_TIMESTAMP
                RETURNING provider, provider_refresh_token
                """)
                .query((rs, rowNum) -> "apple".equals(rs.getString("provider"))
                        ? rs.getString("provider_refresh_token")
                        : null)
                .list()
                .stream()
                .filter(token -> token != null && !token.isBlank())
                .toList();
    }
}
