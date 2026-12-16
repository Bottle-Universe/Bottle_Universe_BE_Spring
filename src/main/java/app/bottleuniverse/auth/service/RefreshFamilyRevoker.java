package app.bottleuniverse.auth.service;

import app.bottleuniverse.auth.repository.RefreshSessionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;

/**
 * Grace Window를 초과해 재사용된 회전 완료 Refresh Token(탈취 징후)에 대해
 * 패밀리 advisory lock 직렬화 하에 해당 계보({@code family_id} + {@code replaced_by_id} 연결 전체)의
 * 모든 활성 세션을 원자적으로 폐기한다.
 */
@Component
public class RefreshFamilyRevoker {

    private static final Logger log = LoggerFactory.getLogger(RefreshFamilyRevoker.class);

    private final RefreshSessionRepository refreshSessionRepository;

    public RefreshFamilyRevoker(RefreshSessionRepository refreshSessionRepository) {
        this.refreshSessionRepository = refreshSessionRepository;
    }

    /**
     * 호출측이 이미 동일 패밀리의 {@code pg_advisory_xact_lock}을 쥔 트랜잭션 내에서 호출하거나,
     * 독립 트랜잭션으로 호출할 때 계보 전체 활성 세션을 폐기한다.
     */
    @Transactional
    public int revokeEntireFamily(String sessionId, String familyId, String userId, OffsetDateTime now) {
        String rootFamilyId = refreshSessionRepository.resolveRootFamilyId(sessionId).orElse(familyId);
        refreshSessionRepository.lockFamily(rootFamilyId);
        int revoked = refreshSessionRepository.revokeActiveLineage(sessionId, rootFamilyId, now);
        log.warn("security.refresh_token_reuse_detected family_id={} user_id={} revoked_active_sessions={}",
                rootFamilyId, userId, revoked);
        return revoked;
    }
}
