package app.bottleuniverse.auth.service;

import app.bottleuniverse.auth.repository.RefreshSessionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;

/**
 * Grace Window를 초과해 재사용된 회전 완료 Refresh Token(탈취 징후)에 대해
 * 해당 {@code family_id}의 모든 활성 세션을 단일 트랜잭션으로 폐기한다.
 *
 * <p>호출측({@link AuthService#refresh})이 바깥 트랜잭션과 행 잠금을 먼저 해제한 뒤 호출하므로
 * HikariCP 커넥션을 동시에 2개 점유하지 않으며(풀 고갈/교착 방지), 폐기 커밋 후 예외를 반환한다.
 */
@Component
public class RefreshFamilyRevoker {

    private static final Logger log = LoggerFactory.getLogger(RefreshFamilyRevoker.class);

    private final RefreshSessionRepository refreshSessionRepository;

    public RefreshFamilyRevoker(RefreshSessionRepository refreshSessionRepository) {
        this.refreshSessionRepository = refreshSessionRepository;
    }

    @Transactional
    public int revokeEntireFamily(String familyId, String userId, OffsetDateTime now) {
        int revoked = refreshSessionRepository.revokeActiveByFamilyId(familyId, now);
        log.warn("security.refresh_token_reuse_detected family_id={} user_id={} revoked_active_sessions={}",
                familyId, userId, revoked);
        return revoked;
    }
}
