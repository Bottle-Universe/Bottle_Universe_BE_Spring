package app.bottleuniverse.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 전역 스케줄링 활성화 설정.
 * 리뷰 분석 워커({@code app.review.worker.enabled})와 분리하여, 리뷰 워커를 비활성화해도
 * 인증 대기 가입 정리 및 Apple 토큰 폐기 outbox 스케줄러가 계속 동작하도록 보장한다.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(prefix = "app.scheduling", name = "enabled", havingValue = "true", matchIfMissing = true)
public class SchedulingConfig {
}
