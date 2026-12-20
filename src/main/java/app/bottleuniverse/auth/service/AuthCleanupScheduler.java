package app.bottleuniverse.auth.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 만료된 소셜 가입 대기 행 정리 및 {@code provider_revoke_outbox} 재시도를 수행하는 독립 스케줄러.
 *
 * <p>{@code app.review.worker.enabled}와 분리되어 있으므로 리뷰 분석 워커를 비활성화해도 정상 동작한다.</p>
 */
@Component
@ConditionalOnProperty(prefix = "app.auth.cleanup", name = "enabled", havingValue = "true", matchIfMissing = true)
public class AuthCleanupScheduler {

    private static final Logger log = LoggerFactory.getLogger(AuthCleanupScheduler.class);

    private final AuthService authService;

    public AuthCleanupScheduler(AuthService authService) {
        this.authService = authService;
    }

    @Scheduled(fixedDelayString = "${app.auth.cleanup.poll-interval-ms:60000}")
    public void runCleanupAndRevokeOutbox() {
        try {
            authService.processPendingSignupAndRevokeOutbox();
        } catch (Exception ex) {
            log.error("Auth cleanup / revoke outbox tick failed: {}", ex.getMessage());
        }
    }
}
