package app.bottleuniverse.infra.ai;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.common.error.ErrorResponse;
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

    /** Python 비전 동시 작업 상한 초과(일시 포화) — 503 vision_unavailable로 응답하되 aiVision 서킷 실패에서 제외한다. */
    class VisionOverloadedException extends ApiException {
        public VisionOverloadedException() {
            super(ErrorCode.VISION_UNAVAILABLE);
        }
    }

    /** 비전 업스트림이 깨진·과대 이미지로 거절한 경우 — 422 validation_error로 응답하되 aiVision 서킷 실패에서 제외한다. */
    class VisionInvalidImageException extends ApiException {
        public VisionInvalidImageException() {
            super(
                    ErrorCode.VALIDATION_ERROR,
                    List.of(new ErrorResponse.ErrorField(List.of("body", "image"), "invalid_image"))
            );
        }
    }

    /** 웹에서 찾아보지 못했다. 찾아봤지만 없는 것({@link Optional#empty()})과 구분한다. */
    class WebSearchFailedException extends RuntimeException {
        private final boolean mayHaveCost;

        public WebSearchFailedException(boolean mayHaveCost) {
            super("web_search_failed");
            this.mayHaveCost = mayHaveCost;
        }

        /** 답을 받지는 못했지만 AI가 검색해 비용이 들었을 수 있는지. */
        public boolean mayHaveCost() {
            return mayHaveCost;
        }
    }

    LookupModels.LabelExtraction extractLabel(byte[] imageBytes, String mime, Map<String, Object> hint);

    /** @throws WebSearchFailedException 웹에서 찾아보지 못했을 때 */
    Optional<LookupModels.CatalogProductRecord> enrichProduct(LookupModels.LabelExtraction extraction);

    Map<String, Object> vectorizeFlavor(String text, String category);

    Map<String, Object> positionFlavor(String text, Map<String, Integer> scores, String category);

    ReviewAnalysisRawResponse analyzeLongReview(String body, String category);

    AiHealth checkHealth();
}
