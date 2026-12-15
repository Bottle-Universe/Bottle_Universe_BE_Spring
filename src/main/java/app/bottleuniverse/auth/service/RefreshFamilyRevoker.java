package app.bottleuniverse.auth.service;

import app.bottleuniverse.auth.repository.RefreshSessionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;

/**
 * 이미 회전·폐기된 Refresh Token의 재사용(탈취 의심)이 감지되었을 때
 * 해당 {@code family_id}의 모든 활성 세션을 독립 트랜잭션({@code REQUIRES_NEW})으로 즉시 폐기한다.
 *
 * <p>호출측 트랜잭션이 {@code 401 invalid_refresh_token} 예외로 롤백되더라도
 * 패밀리 폐기 결과는 DB에 반드시 영속되어야 하므로 별도 빈으로 분리한다.
 */
@Component
public class RefreshFamilyRevoker {

    private static final Logger log = LoggerFactory.getLogger(RefreshFamilyRevoker.class);

    private final RefreshSessionRepository refreshSessionRepository;

    public RefreshFamilyRevoker(RefreshSessionRepository refreshSessionRepository) {
        this.refreshSessionRepository = refreshSessionRepository;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int revokeEntireFamily(String familyId, String userId, OffsetDateTime now) {
        int revoked = refreshSessionRepository.revokeActiveByFamilyId(familyId, now);
        log.warn("security.refresh_token_reuse_detected family_id={} user_id={} revoked_active_sessions={}",
                familyId, userId, revoked);
        return revoked;
    }
}
