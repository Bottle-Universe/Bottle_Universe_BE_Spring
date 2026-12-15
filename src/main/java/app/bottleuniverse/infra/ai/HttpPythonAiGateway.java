package app.bottleuniverse.infra.ai;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.config.AiProperties;
import app.bottleuniverse.flavor.StubFlavorVectorizer;
import app.bottleuniverse.lookup.LookupModels;
import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Python 3.10 AI Microservice HTTP 클라이언트.
 * {@code aiVision}, {@code aiEnrich}, {@code aiReviewAnalysis} 서킷 브레이커와 벌크헤드로 격리되어
 * AI 컨테이너 다운·지연 시에도 코어 도메인 API가 영향을 받지 않고 우아하게 저하(Graceful Degradation)한다.
 */
@Component
public class HttpPythonAiGateway implements PythonAiGateway {

    private static final Logger log = LoggerFactory.getLogger(HttpPythonAiGateway.class);
    private static final String INTERNAL_TOKEN_HEADER = "X-Internal-Token";
    private static final ParameterizedTypeReference<Map<String, Object>> MAP_TYPE = new ParameterizedTypeReference<>() {};

    private final RestClient visionClient;
    private final RestClient enrichClient;
    private final RestClient reviewClient;
    private final RestClient healthClient;
    private final StubFlavorVectorizer stubVectorizer;

    public HttpPythonAiGateway(AiProperties aiProperties, StubFlavorVectorizer stubVectorizer) {
        this.stubVectorizer = stubVectorizer;
        String baseUrl = aiProperties.pythonService().baseUrl();
        String token = aiProperties.pythonService().internalToken();
        this.visionClient = buildClient(baseUrl, token, Duration.ofSeconds(2), Duration.ofSeconds(8));
        this.enrichClient = buildClient(baseUrl, token, Duration.ofSeconds(2), Duration.ofSeconds(12));
        this.reviewClient = buildClient(baseUrl, token, Duration.ofSeconds(3), Duration.ofSeconds(60));
        this.healthClient = buildClient(baseUrl, token, Duration.ofMillis(400), Duration.ofMillis(600));
    }

    private static RestClient buildClient(String baseUrl, String token, Duration connectTimeout, Duration readTimeout) {
        SimpleClientHttpRequestFactory rf = new SimpleClientHttpRequestFactory();
        rf.setConnectTimeout(connectTimeout);
        rf.setReadTimeout(readTimeout);
        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(rf)
                .defaultHeader(INTERNAL_TOKEN_HEADER, token != null ? token : "")
                .build();
    }

    @Override
    @CircuitBreaker(name = "aiVision", fallbackMethod = "extractLabelFallback")
    @Bulkhead(name = "aiVision", fallbackMethod = "extractLabelFallback")
    public LookupModels.LabelExtraction extractLabel(byte[] imageBytes, String mime, Map<String, Object> hint) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (imageBytes != null && imageBytes.length > 0) {
            payload.put("image_base64", Base64.getEncoder().encodeToString(imageBytes));
        }
        if (mime != null) {
            payload.put("mime", mime);
        }
        if (hint != null && !hint.isEmpty()) {
            payload.put("hint", hint);
        }
        Map<String, Object> resp = visionClient.post()
                .uri("/internal/v1/vision/extract")
                .contentType(MediaType.APPLICATION_JSON)
                .body(payload)
                .retrieve()
                .body(MAP_TYPE);
        if (resp == null) {
            return hintExtraction(hint);
        }
        return mapToExtraction(resp);
    }

    @SuppressWarnings("unused")
    private LookupModels.LabelExtraction extractLabelFallback(
            byte[] imageBytes, String mime, Map<String, Object> hint, Throwable cause
    ) {
        log.warn("aiVision fallback triggered for label extraction: {}", cause.getClass().getSimpleName());
        return hintExtraction(hint);
    }

    @Override
    @CircuitBreaker(name = "aiEnrich", fallbackMethod = "enrichProductFallback")
    @Bulkhead(name = "aiEnrich", fallbackMethod = "enrichProductFallback")
    @SuppressWarnings("unchecked")
    public Optional<LookupModels.CatalogProductRecord> enrichProduct(LookupModels.LabelExtraction extraction) {
        Map<String, Object> resp = enrichClient.post()
                .uri("/internal/v1/enrich")
                .contentType(MediaType.APPLICATION_JSON)
                .body(extraction.toMap())
                .retrieve()
                .body(MAP_TYPE);
        if (resp == null || !(resp.get("product") instanceof Map<?, ?> rawProd)) {
            return Optional.empty();
        }
        Map<String, Object> p = (Map<String, Object>) rawProd;
        String name = str(p.get("name"));
        String category = str(p.get("category"));
        if (name.isBlank() || category.isBlank()) {
            return Optional.empty();
        }
        Map<String, Object> attrs = p.get("attributes") instanceof Map<?, ?> m
                ? (Map<String, Object>) m
                : Map.of();
        return Optional.of(new LookupModels.CatalogProductRecord(
                str(p.get("id")),
                name,
                str(p.get("brand")),
                category,
                str(p.get("variety")),
                toDouble(p.get("abv")),
                str(p.get("country")),
                str(p.get("region")),
                str(p.get("description")),
                attrs,
                "web",
                null
        ));
    }

    @SuppressWarnings("unused")
    private Optional<LookupModels.CatalogProductRecord> enrichProductFallback(
            LookupModels.LabelExtraction extraction, Throwable cause
    ) {
        log.warn("aiEnrich fallback triggered; returning MISS gracefully: {}", cause.getClass().getSimpleName());
        return Optional.empty();
    }

    @Override
    @CircuitBreaker(name = "aiVision", fallbackMethod = "vectorizeFlavorFallback")
    @Bulkhead(name = "aiVision", fallbackMethod = "vectorizeFlavorFallback")
    public Map<String, Object> vectorizeFlavor(String text, String category) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("text", text);
        payload.put("category", category);
        Map<String, Object> resp = visionClient.post()
                .uri("/internal/v1/flavor/vectorize")
                .contentType(MediaType.APPLICATION_JSON)
                .body(payload)
                .retrieve()
                .body(MAP_TYPE);
        return resp != null ? resp : stubVectorizer.vectorizePublic(text, category);
    }

    @SuppressWarnings("unused")
    private Map<String, Object> vectorizeFlavorFallback(String text, String category, Throwable cause) {
        log.warn("aiVision fallback triggered for /flavor/vectorize; using deterministic stub: {}", cause.getClass().getSimpleName());
        return stubVectorizer.vectorizePublic(text, category);
    }

    @Override
    @CircuitBreaker(name = "aiVision", fallbackMethod = "positionFlavorFallback")
    @Bulkhead(name = "aiVision", fallbackMethod = "positionFlavorFallback")
    public Map<String, Object> positionFlavor(String text, Map<String, Integer> scores, String category) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("text", text);
        payload.put("scores", scores);
        payload.put("category", category);
        try {
            Map<String, Object> resp = visionClient.post()
                    .uri("/internal/v1/flavor/position")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(MAP_TYPE);
            if (resp == null) {
                throw new ApiException(ErrorCode.FLAVOR_SPACE_NOT_BUILT);
            }
            return resp;
        } catch (HttpClientErrorException ex) {
            if (ex.getStatusCode() == HttpStatus.CONFLICT) {
                throw new ApiException(ErrorCode.FLAVOR_SPACE_NOT_BUILT);
            }
            if (ex.getStatusCode() == HttpStatus.BAD_REQUEST) {
                throw new ApiException(ErrorCode.TEXT_OR_SCORES_REQUIRED);
            }
            throw ex;
        }
    }

    @SuppressWarnings("unused")
    private Map<String, Object> positionFlavorFallback(
            String text, Map<String, Integer> scores, String category, Throwable cause
    ) {
        if (cause instanceof ApiException apiEx) {
            throw apiEx;
        }
        log.warn("aiVision fallback triggered for /flavor/position: {}", cause.getClass().getSimpleName());
        throw new ApiException(ErrorCode.FLAVOR_SPACE_NOT_BUILT);
    }

    @Override
    @CircuitBreaker(name = "aiReviewAnalysis")
    @Bulkhead(name = "aiReviewAnalysis")
    @SuppressWarnings("unchecked")
    public ReviewAnalysisRawResponse analyzeLongReview(String body, String category) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("body", body);
        payload.put("category", category);
        try {
            Map<String, Object> resp = reviewClient.post()
                    .uri("/internal/v1/reviews/analyze")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(MAP_TYPE);
            if (resp == null || !(resp.get("flavors") instanceof List<?> rawList)) {
                throw new ReviewAnalysisException("invalid_llm_output", false);
            }
            List<RawFlavorClaim> claims = rawList.stream()
                    .filter(Map.class::isInstance)
                    .map(m -> (Map<String, Object>) m)
                    .map(m -> new RawFlavorClaim(
                            m.get("axis") instanceof String s ? s : null,
                            m.get("score") instanceof Number n && !(m.get("score") instanceof Double || m.get("score") instanceof Float)
                                    ? n.intValue() : null,
                            m.get("evidence") instanceof String s ? s : null
                    ))
                    .toList();
            String modelName = str(resp.get("model_name"));
            String promptVersion = str(resp.get("prompt_version"));
            if (modelName.isBlank() || promptVersion.isBlank()) {
                throw new ReviewAnalysisException("invalid_llm_output", false);
            }
            return new ReviewAnalysisRawResponse(claims, modelName, promptVersion);
        } catch (HttpClientErrorException ex) {
            int status = ex.getStatusCode().value();
            if (status == 401 || status == 403 || status == 404) {
                throw new AiConfigUnavailableException("AI gateway auth/model config error: " + status);
            }
            if (status == 429) {
                throw new ReviewAnalysisException("llm_rate_limited", true);
            }
            throw new ReviewAnalysisException("llm_client_error", false);
        } catch (HttpServerErrorException ex) {
            throw new ReviewAnalysisException("llm_upstream_error", true);
        } catch (ResourceAccessException ex) {
            throw new ReviewAnalysisException("llm_network_error", true);
        }
    }

    @Override
    public AiHealth checkHealth() {
        try {
            Map<String, Object> resp = healthClient.get()
                    .uri("/internal/health")
                    .retrieve()
                    .body(MAP_TYPE);
            if (resp == null) {
                return AiHealth.degraded();
            }
            return new AiHealth(
                    true,
                    strOrDefault(resp.get("extractor"), "stub"),
                    strOrDefault(resp.get("enricher"), "disabled"),
                    strOrDefault(resp.get("vectorizer"), "stub"),
                    Boolean.TRUE.equals(resp.get("flavor_space_fitted")),
                    resp.get("flavor_dims") instanceof Number n ? n.intValue() : 3
            );
        } catch (Exception ex) {
            return AiHealth.degraded();
        }
    }

    private static LookupModels.LabelExtraction hintExtraction(Map<String, Object> hint) {
        if (hint == null || hint.isEmpty()) {
            return new LookupModels.LabelExtraction(null, null, null, null, null, null, null, null, null, null);
        }
        return mapToExtraction(hint);
    }

    private static LookupModels.LabelExtraction mapToExtraction(Map<String, Object> map) {
        return new LookupModels.LabelExtraction(
                nullableStr(map.get("producer")),
                nullableStr(map.get("brand")),
                nullableStr(map.get("expression")),
                nullableStr(map.get("age")),
                toDouble(map.get("abv")),
                nullableStr(map.get("cask")),
                nullableStr(map.get("vintage")),
                nullableStr(map.get("category")),
                nullableStr(map.get("country")),
                toDouble(map.get("confidence"))
        );
    }

    private static String nullableStr(Object o) {
        if (o == null) {
            return null;
        }
        String s = String.valueOf(o).strip();
        return s.isEmpty() ? null : s;
    }

    private static String str(Object o) {
        return o != null ? String.valueOf(o) : "";
    }

    private static String strOrDefault(Object o, String def) {
        String s = str(o);
        return s.isBlank() ? def : s;
    }

    private static Double toDouble(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof Number n) {
            return n.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(o));
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
