package app.bottleuniverse.infra.ai;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.config.AiProperties;
import app.bottleuniverse.flavor.StubFlavorVectorizer;
import app.bottleuniverse.lookup.LookupModels;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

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
    private static final Duration DEFAULT_VISION_READ_TIMEOUT = Duration.ofSeconds(23);
    private static final ParameterizedTypeReference<Map<String, Object>> MAP_TYPE = new ParameterizedTypeReference<>() {};
    private static final TypeReference<Map<String, Object>> JACKSON_MAP_TYPE = new TypeReference<>() {};

    private final String appEnv;
    private final String internalToken;
    private final URI visionExtractUri;
    private final Duration visionReadTimeout;
    private final ObjectMapper objectMapper;
    private final HttpClient visionHttpClient;
    private final RestClient flavorClient;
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
            String appEnv
    ) {
        this(aiProperties, stubVectorizer, appEnv, DEFAULT_VISION_READ_TIMEOUT);
    }

    @Autowired
    public HttpPythonAiGateway(
            AiProperties aiProperties,
            StubFlavorVectorizer stubVectorizer,
            @Value("${app.env:development}") String appEnv,
            @Value("${app.ai.python-service.vision-read-timeout:23s}") Duration visionReadTimeout
    ) {
        if (visionReadTimeout == null || visionReadTimeout.isZero() || visionReadTimeout.isNegative()) {
            throw new IllegalArgumentException("app.ai.python-service.vision-read-timeout must be positive");
        }
        this.appEnv = appEnv;
        this.stubVectorizer = stubVectorizer;
        this.visionReadTimeout = visionReadTimeout;
        this.objectMapper = new ObjectMapper();
        String baseUrl = aiProperties.pythonService().baseUrl();
        this.internalToken = aiProperties.pythonService().internalToken();
        this.visionExtractUri = URI.create(baseUrl.replaceAll("/+$", "") + "/internal/v1/vision/extract");
        // Strictly greater than python-ai VISION_TIMEOUT_SECONDS (20s); enforced as wall-clock deadline with cancellation.
        this.visionHttpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(2))
                .build();
        this.flavorClient = buildClient(baseUrl, internalToken, Duration.ofSeconds(2), Duration.ofSeconds(8));
        // Strictly greater than python-ai ENRICH_TOTAL_DEADLINE_SECONDS (38s) so Python aborts cleanly before Spring disconnects
        this.enrichClient = buildClient(baseUrl, internalToken, Duration.ofSeconds(2), Duration.ofSeconds(45));
        this.reviewClient = buildClient(baseUrl, internalToken, Duration.ofSeconds(3), Duration.ofSeconds(50));
        this.healthClient = buildClient(baseUrl, internalToken, Duration.ofMillis(400), Duration.ofMillis(600));
    }

    @PreDestroy
    void shutdownVisionClient() {
        visionHttpClient.shutdownNow();
    }

    Duration visionReadTimeout() {
        return visionReadTimeout;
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
        int imageByteCount = imageBytes != null ? imageBytes.length : 0;
        if (imageByteCount == 0) {
            return hintExtraction(hint);
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("image_base64", Base64.getEncoder().encodeToString(imageBytes));
        if (mime != null) {
            payload.put("mime", mime);
        }
        if (hint != null && !hint.isEmpty()) {
            payload.put("hint", hint);
        }

        long startedNanos = System.nanoTime();
        CompletableFuture<HttpResponse<byte[]>> future = null;
        try {
            byte[] requestBytes = objectMapper.writeValueAsBytes(payload);
            HttpRequest request = HttpRequest.newBuilder(visionExtractUri)
                    .timeout(visionReadTimeout)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .header(INTERNAL_TOKEN_HEADER, internalToken != null ? internalToken : "")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(requestBytes))
                    .build();

            future = visionHttpClient.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
            long remainingMs = Math.max(1L, visionReadTimeout.toMillis() - elapsedMs(startedNanos));
            HttpResponse<byte[]> response = future.get(remainingMs, TimeUnit.MILLISECONDS);
            int status = response.statusCode();
            byte[] respBytes = response.body();

            if (status < 200 || status >= 300) {
                String upstreamCode = extractSafeUpstreamErrorCode(respBytes);
                String reason = classifyUpstreamFailure(status, upstreamCode);
                logVisionFailure(reason, String.valueOf(status), elapsedMs(startedNanos), imageByteCount, "HttpStatus" + status);
                if ("vision_overloaded".equals(reason)) {
                    throw new VisionOverloadedException();
                }
                if ("invalid_image".equals(reason)) {
                    throw new VisionInvalidImageException();
                }
                throw new ApiException(ErrorCode.VISION_UNAVAILABLE);
            }
            if (respBytes == null || respBytes.length == 0) {
                logVisionFailure("invalid_llm_output", "200", elapsedMs(startedNanos), imageByteCount, "EmptyResponse");
                throw new ApiException(ErrorCode.VISION_UNAVAILABLE);
            }
            Map<String, Object> resp = objectMapper.readValue(respBytes, JACKSON_MAP_TYPE);
            if (resp == null) {
                logVisionFailure("invalid_llm_output", "200", elapsedMs(startedNanos), imageByteCount, "EmptyResponse");
                throw new ApiException(ErrorCode.VISION_UNAVAILABLE);
            }
            return mapToExtraction(resp);
        } catch (ApiException ex) {
            throw ex;
        } catch (TimeoutException ex) {
            if (future != null) {
                future.cancel(true);
            }
            logVisionFailure("timeout", "none", elapsedMs(startedNanos), imageByteCount, "TimeoutException");
            throw new ApiException(ErrorCode.VISION_UNAVAILABLE);
        } catch (InterruptedException ex) {
            if (future != null) {
                future.cancel(true);
            }
            Thread.currentThread().interrupt();
            logVisionFailure("upstream_error", "none", elapsedMs(startedNanos), imageByteCount, "InterruptedException");
            throw new ApiException(ErrorCode.VISION_UNAVAILABLE);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            String reason = isTimeoutCause(cause)
                    ? "timeout"
                    : (isConnectionCause(cause) ? "llm_connection_error" : "upstream_error");
            logVisionFailure(reason, "none", elapsedMs(startedNanos), imageByteCount, cause.getClass().getSimpleName());
            throw new ApiException(ErrorCode.VISION_UNAVAILABLE);
        } catch (Exception ex) {
            String reason = isTimeoutCause(ex)
                    ? "timeout"
                    : (isConnectionCause(ex) ? "llm_connection_error" : "invalid_llm_output");
            logVisionFailure(reason, "none", elapsedMs(startedNanos), imageByteCount, ex.getClass().getSimpleName());
            throw new ApiException(ErrorCode.VISION_UNAVAILABLE);
        }
    }

    @SuppressWarnings("unused")
    private LookupModels.LabelExtraction extractLabelFallback(
            byte[] imageBytes, String mime, Map<String, Object> hint, Throwable cause
    ) {
        if (cause instanceof ApiException apiEx) {
            throw apiEx;
        }
        int imageByteCount = imageBytes != null ? imageBytes.length : 0;
        if (imageByteCount == 0) {
            return hintExtraction(hint);
        }
        String reason = classifyFallbackCause(cause);
        logVisionFailure(reason, "none", 0L, imageByteCount, cause.getClass().getSimpleName());
        throw new ApiException(ErrorCode.VISION_UNAVAILABLE);
    }

    private String extractSafeUpstreamErrorCode(byte[] respBytes) {
        if (respBytes == null || respBytes.length == 0 || respBytes.length > 4096) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(respBytes);
            JsonNode codeNode = root.path("error").path("code");
            if (!codeNode.isTextual()) {
                codeNode = root.path("detail").path("code");
            }
            return codeNode.isTextual() ? codeNode.asText() : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String classifyUpstreamFailure(int status, String upstreamCode) {
        if ("invalid_image".equals(upstreamCode)) {
            return "invalid_image";
        }
        if ("invalid_llm_output".equals(upstreamCode)) {
            return "invalid_llm_output";
        }
        if ("llm_connection_error".equals(upstreamCode)) {
            return "llm_connection_error";
        }
        if ("llm_timeout".equals(upstreamCode) || status == 504 || status == 408) {
            return "timeout";
        }
        if ("llm_rate_limited".equals(upstreamCode) || status == 429) {
            return "rate_limited";
        }
        if ("vision_overloaded".equals(upstreamCode)) {
            return "vision_overloaded";
        }
        return "upstream_error";
    }

    private static void logVisionFailure(
            String reason, String upstreamStatus, long elapsedMs, int imageBytes, String exceptionType
    ) {
        // Never log image content/base64, tokens, headers, or user PII.
        log.warn("aiVision label extraction failed reason={} upstream_status={} elapsed_ms={} image_bytes={} exception={}",
                reason, upstreamStatus, elapsedMs, imageBytes, exceptionType);
    }

    private static long elapsedMs(long startedNanos) {
        return Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
    }

    private static boolean isTimeoutCause(Throwable ex) {
        Throwable cursor = ex;
        int depth = 0;
        while (cursor != null && depth++ < 16) {
            if (cursor instanceof SocketTimeoutException
                    || cursor instanceof HttpTimeoutException
                    || cursor instanceof TimeoutException) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static boolean isConnectionCause(Throwable ex) {
        Throwable cursor = ex;
        int depth = 0;
        while (cursor != null && depth++ < 16) {
            if (cursor instanceof ConnectException
                    || cursor instanceof UnknownHostException
                    || cursor instanceof NoRouteToHostException
                    || cursor instanceof SocketException) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static String classifyFallbackCause(Throwable cause) {
        if (cause instanceof CallNotPermittedException) {
            return "circuit_open";
        }
        if (cause instanceof BulkheadFullException) {
            return "bulkhead_full";
        }
        if (isTimeoutCause(cause)) {
            return "timeout";
        }
        return isConnectionCause(cause) ? "llm_connection_error" : "upstream_error";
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
        log.warn("aiEnrich web search failed: {}", cause.getClass().getSimpleName());
        // 우리가 기다리기를 그만둬도 AI는 검색을 계속해 비용이 들 수 있다. Python은 검색하는 중에 끊긴 것도 504로 알린다.
        throw new WebSearchFailedException(
                isTimeoutCause(cause) || cause instanceof HttpServerErrorException.GatewayTimeout);
    }

    @Override
    @CircuitBreaker(name = "aiFlavor", fallbackMethod = "vectorizeFlavorFallback")
    @Bulkhead(name = "aiFlavor")
    public Map<String, Object> vectorizeFlavor(String text, String category) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("text", text);
        payload.put("category", category);
        Map<String, Object> resp = flavorClient.post()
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
            Map<String, Object> resp = flavorClient.post()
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
