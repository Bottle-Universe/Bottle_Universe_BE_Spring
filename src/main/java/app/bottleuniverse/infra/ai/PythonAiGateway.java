package app.bottleuniverse.infra.ai;

import app.bottleuniverse.lookup.LookupModels;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Stateless Python 3.10 AI Microservice 호출 계약.
 * Resilience4j CircuitBreaker·Bulkhead·Timeout을 통해 코어 API 가용성을 외부 AI 장애로부터 완전 격리한다.
 */
public interface PythonAiGateway {

    record RawFlavorClaim(String axis, Integer score, String evidence) {
    }

    record ReviewAnalysisRawResponse(
            List<RawFlavorClaim> flavors,
            String modelName,
            String promptVersion
    ) {
    }

    record AiHealth(
            boolean reachable,
            String extractor,
            String enricher,
            String vectorizer,
            boolean flavorSpaceFitted,
            Integer flavorDims
    ) {
        public static AiHealth degraded() {
            return new AiHealth(false, "stub", "disabled", "stub", false, 3);
        }
    }

    class ReviewAnalysisException extends RuntimeException {
        private final String code;
        private final boolean retryable;

        public ReviewAnalysisException(String code, boolean retryable) {
            super(code);
            this.code = code;
            this.retryable = retryable;
        }

        public String code() {
            return code;
        }

        public boolean retryable() {
            return retryable;
        }
    }

    /** non-retryable 내용 오류(invalid_llm_output, llm_client_error) — CB 실패율에서 제외한다. */
    class NonRetryableReviewAnalysisException extends ReviewAnalysisException {
        public NonRetryableReviewAnalysisException(String code) {
            super(code, false);
        }
    }

    class AiConfigUnavailableException extends RuntimeException {
        public AiConfigUnavailableException(String message) {
            super(message);
        }
    }

    LookupModels.LabelExtraction extractLabel(byte[] imageBytes, String mime, Map<String, Object> hint);

    Optional<LookupModels.CatalogProductRecord> enrichProduct(LookupModels.LabelExtraction extraction);

    Map<String, Object> vectorizeFlavor(String text, String category);

    Map<String, Object> positionFlavor(String text, Map<String, Integer> scores, String category);

    ReviewAnalysisRawResponse analyzeLongReview(String body, String category);

    AiHealth checkHealth();
}
