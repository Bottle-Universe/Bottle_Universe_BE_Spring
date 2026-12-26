package app.bottleuniverse.system;

import app.bottleuniverse.infra.ai.PythonAiGateway;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * FastAPI {@code GET /health} 계약과 100% 호환되는 시스템 상태 엔드포인트.
 *
 * <p>카탈로그가 비어 있거나 DB 연결에 실패해도 HTTP 200으로
 * {@code status: "degraded"} 및 {@code dataset_error}를 반환한다.
 * DB가 느리거나 Python AI 서비스가 다운되어도 코어 헬스 응답은 차단되지 않는다.
 */
@RestController
public class HealthController {

    private final CatalogSize catalogSize;
    private final ObjectProvider<PythonAiGateway> aiGatewayProvider;

    public HealthController(CatalogSize catalogSize, ObjectProvider<PythonAiGateway> aiGatewayProvider) {
        this.catalogSize = catalogSize;
        this.aiGatewayProvider = aiGatewayProvider;
    }

    @GetMapping("/health")
    public HealthResponse health() {
        CatalogSize.Size size = catalogSize.current();

        PythonAiGateway gateway = aiGatewayProvider.getIfAvailable();
        PythonAiGateway.AiHealth aiHealth = gateway != null ? gateway.checkHealth() : PythonAiGateway.AiHealth.degraded();

        String status = size.count() > 0L ? "ok" : "degraded";
        return new HealthResponse(
                status,
                size.count(),
                "ready",
                size.error(),
                aiHealth.extractor(),
                aiHealth.enricher(),
                new FlavorHealth(aiHealth.vectorizer(), aiHealth.flavorSpaceFitted(), aiHealth.reachable() ? "python-ai" : "stub")
        );
    }

    public record HealthResponse(
            String status,
            long datasetSize,
            String auth,
            String datasetError,
            String extractor,
            String enricher,
            FlavorHealth flavor
    ) {
    }

    public record FlavorHealth(
            String vectorizer,
            boolean fitted,
            String backend
    ) {
    }
}
