package app.bottleuniverse.infra.ai;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.config.AiProperties;
import app.bottleuniverse.flavor.StubFlavorVectorizer;
import app.bottleuniverse.lookup.LookupModels;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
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
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Python 3.10 AI Microservice HTTP 클라이언트.
 *
 * <ul>
 *   <li>도메인별 격리: {@code aiVision}(스캔), {@code aiEnrich}(웹 보강), {@code aiFlavor}(향미 벡터/좌표),
 *       {@code aiReviewAnalysis}(긴 리뷰) 서킷 브레이커와 벌크헤드를 분리해 상호 장애 전파를 차단한다.</li>
 *   <li>Resilience4j AOP 순서(외부 {@code @CircuitBreaker} → 내부 {@code @Bulkhead}): fallback은
 *       오직 바깥 {@code @CircuitBreaker}에만 선언해 내부 예외와 {@code BulkheadFullException}이
 *       서킷 상태에 정확히 집계되도록 한다.</li>
 *   <li>{@code checkHealth()}는 5초 Caffeine 캐시로 LB 헬스 체크 폭주를 방어한다.</li>
 * </ul>
 */
@Component
public class HttpPythonAiGateway implements PythonAiGateway {

    private static final Logger log = LoggerFactory.getLogger(HttpPythonAiGateway.class);
    private static final String INTERNAL_TOKEN_HEADER = "X-Internal-Token";
    private static final String DEV_DEFAULT_TOKEN = "dev-internal-token";
    private static final ParameterizedTypeReference<Map<String, Object>> MAP_TYPE = new ParameterizedTypeReference<>() {};

    private final String appEnv;
    private final String internalToken;
    private final RestClient visionClient;
    private final RestClient enrichClient;
    private final RestClient reviewClient;
    private final RestClient healthClient;
    private final StubFlavorVectorizer stubVectorizer;
    private final Cache<String, AiHealth> healthCache = Caffeine.newBuilder()
            .maximumSize(1)
            .expireAfterWrite(Duration.ofSeconds(5))
            .build();

    public HttpPythonAiGateway(
            AiProperties aiProperties,
            StubFlavorVectorizer stubVectorizer,
            @Value("${app.env:development}") String appEnv
    ) {
        this.appEnv = appEnv;
        this.stubVectorizer = stubVectorizer;
        String baseUrl = aiProperties.pythonService().baseUrl();
        this.internalToken = aiProperties.pythonService().internalToken();
        this.visionClient = buildClient(baseUrl, internalToken, Duration.ofSeconds(2), Duration.ofSeconds(8));
        // Strictly greater than python-ai ENRICH_TOTAL_DEADLINE_SECONDS (38s) so Python aborts cleanly before Spring disconnects
        this.enrichClient = buildClient(baseUrl, internalToken, Duration.ofSeconds(2), Duration.ofSeconds(45));
        this.reviewClient = buildClient(baseUrl, internalToken, Duration.ofSeconds(3), Duration.ofSeconds(50));
        this.healthClient = buildClient(baseUrl, internalToken, Duration.ofMillis(400), Duration.ofMillis(600));
    }

    @PostConstruct
    void verifyProductionTokenSafety() {
        if ("production".equalsIgnoreCase(appEnv)
                && (internalToken == null || internalToken.isBlank() || DEV_DEFAULT_TOKEN.equals(internalToken))) {
            throw new IllegalStateException("PYTHON_AI_INTERNAL_TOKEN must be set to a strong non-default value in production");
        }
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
    @Bulkhead(name = "aiVision")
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
    @Bulkhead(name = "aiEnrich")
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
        String name = str(p.get("name")).strip();
        String category = str(p.get("category")).strip();
        if (name.isBlank() || "(미상)".equals(name) || category.isBlank()) {
            return Optional.empty();
        }
        Map<String, Object> attrs = p.get("attributes") instanceof Map<?, ?> m
                ? sanitizeWebAttributes(m)
                : Map.of();
        return Optional.of(new LookupModels.CatalogProductRecord(
                str(p.get("id")),
                name,
                str(p.get("brand")).strip(),
                category,
                str(p.get("variety")).strip(),
                toDouble(p.get("abv")),
                str(p.get("country")).strip(),
                str(p.get("region")).strip(),
                str(p.get("description")).strip(),
                attrs,
                "web",
                null
        ));
    }

    private static final java.util.Set<String> ALLOWED_WEB_ATTR_KEYS = java.util.Set.of(
            "producer", "age", "vintage", "abv", "price_usd", "rarity", "web_confidence"
    );

    private static Map<String, Object> sanitizeWebAttributes(Map<?, ?> raw) {
        Map<String, Object> filtered = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (entry.getKey() instanceof String key && ALLOWED_WEB_ATTR_KEYS.contains(key)) {
                filtered.put(key, entry.getValue());
            }
        }
        return filtered;
    }

    @SuppressWarnings("unused")
    private Optional<LookupModels.CatalogProductRecord> enrichProductFallback(
            LookupModels.LabelExtraction extraction, Throwable cause
    ) {
        log.warn("aiEnrich fallback triggered; returning MISS gracefully: {}", cause.getClass().getSimpleName());
        return Optional.empty();
    }

    @Override
    @CircuitBreaker(name = "aiFlavor", fallbackMethod = "vectorizeFlavorFallback")
    @Bulkhead(name = "aiFlavor")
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
        log.warn("aiFlavor fallback triggered for /flavor/vectorize; using deterministic stub: {}", cause.getClass().getSimpleName());
        return stubVectorizer.vectorizePublic(text, category);
    }

    @Override
    @CircuitBreaker(name = "aiFlavor", fallbackMethod = "positionFlavorFallback")
    @Bulkhead(name = "aiFlavor")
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
            // Normal domain errors (409/400) are thrown as ApiException (ignored by aiFlavor CB!)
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
        log.warn("aiFlavor fallback triggered for /flavor/position: {}", cause.getClass().getSimpleName());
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
                throw new NonRetryableReviewAnalysisException("invalid_llm_output");
            }
            List<RawFlavorClaim> claims = new ArrayList<>(rawList.size());
            for (Object elem : rawList) {
                if (!(elem instanceof Map<?, ?> rawMap)) {
                    throw new NonRetryableReviewAnalysisException("invalid_llm_output");
                }
                Map<String, Object> m = (Map<String, Object>) rawMap;
                Object rawScore = m.get("score");
                Integer strictIntScore = (rawScore instanceof Integer || rawScore instanceof Short)
                        ? ((Number) rawScore).intValue()
                        : null;
                claims.add(new RawFlavorClaim(
                        m.get("axis") instanceof String s ? s : null,
                        strictIntScore,
                        m.get("evidence") instanceof String s ? s : null
                ));
            }
            String modelName = str(resp.get("model_name"));
            String promptVersion = str(resp.get("prompt_version"));
            if (modelName.isBlank() || promptVersion.isBlank()) {
                throw new NonRetryableReviewAnalysisException("invalid_llm_output");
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
            throw new NonRetryableReviewAnalysisException("llm_client_error");
        } catch (HttpServerErrorException ex) {
            throw new ReviewAnalysisException("llm_upstream_error", true);
        } catch (ResourceAccessException ex) {
            throw new ReviewAnalysisException("llm_network_error", true);
        }
    }

    @Override
    public AiHealth checkHealth() {
        return healthCache.get("health", k -> probeHealthUncached());
    }

    private AiHealth probeHealthUncached() {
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
