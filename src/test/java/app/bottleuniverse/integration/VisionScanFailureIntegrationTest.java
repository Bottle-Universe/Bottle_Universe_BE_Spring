package app.bottleuniverse.integration;

import app.bottleuniverse.auth.entity.User;
import app.bottleuniverse.auth.repository.UserRepository;
import app.bottleuniverse.auth.security.JwtTokenProvider;
import app.bottleuniverse.infra.ai.HttpPythonAiGateway;
import app.bottleuniverse.support.PostgresRedisTestcontainersBase;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 실제 HTTP 프록시(HttpPythonAiGateway + Resilience4j + LookupController + GlobalExceptionHandler + ScanHistoryService)
 * 통합 검증:
 * - 비전 실패(504 시간 초과 / 502 invalid_llm_output / 502 llm_connection_error) 시 503 vision_unavailable, scan_histories 미기록, 민감정보 없는 실패 로그 확인
 * - AI 정상 200 미인식(null / low confidence) -> 200 MISS / LOW_CONFIDENCE + 이력 기록, 정상 인식 -> 200 HIT
 * - 잘못된 이미지(빈 값·공백·빈 data URL·디코딩 불가·비이미지 바이트) -> 422 validation_error, 비전 미호출, 이력 미기록, 서킷 미집계
 * - 빌드 5 JPEG(mime 미전달) 및 mime 불일치 시 실제 매직바이트 기반 형식 자동 판별 전달
 * - 웹 검색이 실패하면 AI가 검색했을 수 있는 시간 초과만 횟수에 넣고, 나머지는 되돌려준다
 * - aiVision Bulkhead 포화 10회 시 서킷 OPEN 미전이, HALF_OPEN 상태에서 힌트 전용 /scan 10회 시 CLOSED 미전이 및 confidence=0.9 유지
 */
class VisionScanFailureIntegrationTest extends PostgresRedisTestcontainersBase {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpServer MOCK_AI_SERVER;
    private static final AtomicInteger VISION_STATUS = new AtomicInteger(200);
    private static final AtomicReference<String> VISION_BODY = new AtomicReference<>("{}");
    private static final AtomicInteger VISION_CALL_COUNT = new AtomicInteger(0);
    private static final AtomicInteger ENRICH_STATUS = new AtomicInteger(200);
    private static final AtomicReference<String> LAST_RECEIVED_MIME = new AtomicReference<>(null);
    private static final String INTERNAL_TOKEN = "vision-test-secret-token-777";

    // Valid magic-byte payloads (including EXIF JPEG like iOS Build 5 expo-image-manipulator output)
    private static final byte[] VALID_JPEG_EXIF = new byte[]{
            (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE1, 0x00, 0x16, 'E', 'x', 'i', 'f', 0, 0,
            'S', 'E', 'C', 'R', 'E', 'T', '_', 'J', 'P', 'E', 'G', '_', '1', '2', '3', '4', '5'
    };
    private static final byte[] VALID_PNG = new byte[]{
            (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13
    };
    private static final byte[] VALID_GIF = "GIF89a\u0001\u0000\u0001\u0000".getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] VALID_WEBP = "RIFF\u0010\u0000\u0000\u0000WEBPVP8 ".getBytes(StandardCharsets.ISO_8859_1);

    static {
        try {
            MOCK_AI_SERVER = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            MOCK_AI_SERVER.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            MOCK_AI_SERVER.createContext("/internal/v1/vision/extract", ex -> {
                VISION_CALL_COUNT.incrementAndGet();
                byte[] reqBytes = ex.getRequestBody().readAllBytes();
                try {
                    JsonNode reqJson = MAPPER.readTree(reqBytes);
                    LAST_RECEIVED_MIME.set(reqJson.path("mime").isTextual() ? reqJson.path("mime").asText() : null);
                } catch (Exception ignored) {
                    LAST_RECEIVED_MIME.set(null);
                }
                byte[] bytes = VISION_BODY.get().getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(VISION_STATUS.get(), bytes.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(bytes);
                }
            });
            MOCK_AI_SERVER.createContext("/internal/v1/enrich", ex -> {
                byte[] bytes = "{\"product\":null}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(ENRICH_STATUS.get(), bytes.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(bytes);
                }
            });
            MOCK_AI_SERVER.start();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to start mock python-ai server", e);
        }
    }

    @DynamicPropertySource
    static void registerMockAiProps(DynamicPropertyRegistry registry) {
        registry.add("app.ai.python-service.base-url",
                () -> "http://127.0.0.1:" + MOCK_AI_SERVER.getAddress().getPort());
        registry.add("app.ai.python-service.internal-token", () -> INTERNAL_TOKEN);
    }

    @AfterAll
    static void stopMockAiServer() {
        MOCK_AI_SERVER.stop(0);
    }

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;

    @Autowired
    private BulkheadRegistry bulkheadRegistry;

    private String accessToken;

    @BeforeEach
    void setUp() {
        jdbcClient.sql("DELETE FROM product_flavors").update();
        jdbcClient.sql("DELETE FROM flavor_models").update();
        jdbcClient.sql("DELETE FROM product_sources").update();
        jdbcClient.sql("DELETE FROM flavor_observations").update();
        jdbcClient.sql("DELETE FROM external_reviews").update();
        jdbcClient.sql("DELETE FROM product_reviews").update();
        jdbcClient.sql("DELETE FROM scan_histories").update();
        jdbcClient.sql("DELETE FROM user_products").update();
        jdbcClient.sql("DELETE FROM products").update();
        jdbcClient.sql("DELETE FROM users").update();
        circuitBreakerRegistry.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
        VISION_CALL_COUNT.set(0);
        LAST_RECEIVED_MIME.set(null);
        ENRICH_STATUS.set(200);

        User user = User.createSocialUser("vision-scan@gmail.com", "비전유저", "visionuser", null);
        userRepository.save(user);
        accessToken = jwtTokenProvider.issueAccessToken(user.getId()).token();

        jdbcClient.sql("""
                INSERT INTO products
                    (id, name, brand, category, country, region, abv, attributes, source, is_active,
                     search_text, doc_tokens, search_tokens)
                VALUES
                    ('w_lag16', 'Lagavulin 16', 'Lagavulin', '위스키', '스코틀랜드', 'Islay', 43.0,
                     '{"producer":"Lagavulin","age":16,"abv":43.0}'::jsonb, 'gold', true,
                     'lagavulin 16 islay', ARRAY['lagavulin','16','islay'], ARRAY['lagavulin','16','islay'])
                """).update();
        jdbcClient.sql("REFRESH MATERIALIZED VIEW product_term_stats").update();
    }

    @Test
    void webSearchThatNeverRanIsNotCounted() {
        long left = searchWeb(200, null);

        assertThat(searchWeb(502, "unavailable")).as("AI에 연결하지 못함").isEqualTo(left);
        assertThat(searchWeb(504, "unavailable")).as("시간 초과: AI는 검색했을 수 있다").isEqualTo(left - 1);
        assertThat(searchWeb(200, null)).as("찾아봤지만 없음").isEqualTo(left - 2);

        circuitBreakerRegistry.circuitBreaker("aiEnrich").transitionToOpenState();
        assertThat(searchWeb(200, "unavailable")).as("서킷이 열려 부르지 않음").isEqualTo(left - 2);
    }

    /** @return 검색하고 남은 횟수 */
    private long searchWeb(int aiStatus, String expectedSkipped) {
        ENRICH_STATUS.set(aiStatus);
        HttpHeaders auth = new HttpHeaders();
        auth.setBearerAuth(accessToken);
        ResponseEntity<Map> resp = restTemplate.exchange("/lookup", HttpMethod.POST,
                new HttpEntity<>(Map.of("producer", "Kilchoman Machir Bay", "web_search", true), auth), Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody().get("status")).isEqualTo("MISS");
        assertThat(resp.getBody().get("web_skipped")).isEqualTo(expectedSkipped);
        return ((Number) resp.getBody().get("web_searches_left")).longValue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void distinguishesVisionFailure503FromNormalUnreadableLabel200MissAndProtectsScanHistoryAndLogs() {
        String jpegB64 = Base64.getEncoder().encodeToString(VALID_JPEG_EXIF);

        HttpHeaders jsonAuth = new HttpHeaders();
        jsonAuth.setContentType(MediaType.APPLICATION_JSON);
        jsonAuth.setBearerAuth(accessToken);

        Logger gatewayLogger = (Logger) LoggerFactory.getLogger(HttpPythonAiGateway.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        gatewayLogger.addAppender(appender);
        try {
            // 1. Python AI 504 timeout on /scan_base64 (Build 5 style: NO mime field!) -> 503 vision_unavailable, NO scan history, safe log
            VISION_STATUS.set(504);
            VISION_BODY.set("{\"error\":{\"code\":\"llm_timeout\"}}");
            ResponseEntity<Map> timeoutResp = restTemplate.exchange(
                    "/scan_base64", HttpMethod.POST,
                    new HttpEntity<>(Map.of("image_base64", jpegB64), jsonAuth),
                    Map.class);
            assertThat(timeoutResp.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(((Map<?, ?>) timeoutResp.getBody().get("error")).get("code")).isEqualTo("vision_unavailable");
            assertThat(timeoutResp.getHeaders().getCacheControl()).contains("no-store");
            assertThat(timeoutResp.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("5");
            assertThat(LAST_RECEIVED_MIME.get()).isEqualTo("image/jpeg");
            assertThat(jdbcClient.sql("SELECT count(*) FROM scan_histories").query(Long.class).single()).isZero();

            assertThat(appender.list).hasSize(1);
            String logLine = appender.list.get(0).getFormattedMessage();
            assertThat(logLine)
                    .contains("reason=timeout")
                    .contains("upstream_status=504")
                    .contains("elapsed_ms=")
                    .contains("image_bytes=" + VALID_JPEG_EXIF.length)
                    .doesNotContain("SECRET_JPEG_12345")
                    .doesNotContain(jpegB64)
                    .doesNotContain(accessToken)
                    .doesNotContain(INTERNAL_TOKEN)
                    .doesNotContain("vision-scan@gmail.com");

            // 2. Python AI 502 invalid_llm_output and llm_connection_error are distinguished in Spring logs
            appender.list.clear();
            VISION_STATUS.set(502);
            VISION_BODY.set("{\"error\":{\"code\":\"invalid_llm_output\"}}");
            HttpHeaders mpAuth = new HttpHeaders();
            mpAuth.setContentType(MediaType.MULTIPART_FORM_DATA);
            mpAuth.setBearerAuth(accessToken);
            MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
            form.add("image", new ByteArrayResource(VALID_JPEG_EXIF) {
                @Override
                public String getFilename() {
                    return "bottle.jpg";
                }
            });
            ResponseEntity<Map> badOutputResp = restTemplate.exchange(
                    "/scan", HttpMethod.POST, new HttpEntity<>(form, mpAuth), Map.class);
            assertThat(badOutputResp.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(((Map<?, ?>) badOutputResp.getBody().get("error")).get("code")).isEqualTo("vision_unavailable");
            assertThat(jdbcClient.sql("SELECT count(*) FROM scan_histories").query(Long.class).single()).isZero();
            assertThat(appender.list).hasSize(1);
            assertThat(appender.list.get(0).getFormattedMessage())
                    .contains("reason=invalid_llm_output")
                    .contains("upstream_status=502")
                    .contains("image_bytes=" + VALID_JPEG_EXIF.length);

            appender.list.clear();
            VISION_STATUS.set(502);
            VISION_BODY.set("{\"error\":{\"code\":\"llm_connection_error\"}}");
            ResponseEntity<Map> connErrResp = restTemplate.exchange(
                    "/scan_base64", HttpMethod.POST,
                    new HttpEntity<>(Map.of("image_base64", jpegB64, "mime", "image/png"), jsonAuth),
                    Map.class);
            assertThat(connErrResp.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            // Mismatched mime ("image/png") overridden with detected "image/jpeg"
            assertThat(LAST_RECEIVED_MIME.get()).isEqualTo("image/jpeg");
            assertThat(appender.list.get(0).getFormattedMessage())
                    .contains("reason=llm_connection_error")
                    .contains("upstream_status=502");

            // 3. AI responds 200 normally, but label is unreadable (all fields null, confidence null) -> 200 MISS + scan_histories recorded
            appender.list.clear();
            VISION_STATUS.set(200);
            VISION_BODY.set("""
                    {"producer":null,"brand":null,"expression":null,"age":null,"abv":null,
                     "cask":null,"vintage":null,"category":null,"country":null,"confidence":null}
                    """);
            ResponseEntity<Map> unreadableResp = restTemplate.exchange(
                    "/scan_base64", HttpMethod.POST,
                    new HttpEntity<>(Map.of("image_base64", jpegB64), jsonAuth),
                    Map.class);
            assertThat(unreadableResp.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(unreadableResp.getBody().get("scan_id")).isNotNull();
            assertThat(((Map<?, ?>) unreadableResp.getBody().get("result")).get("status")).isEqualTo("MISS");
            assertThat(jdbcClient.sql("SELECT count(*) FROM scan_histories WHERE result_status = 'MISS'")
                    .query(Long.class).single()).isEqualTo(1L);
            assertThat(appender.list).isEmpty();

            // 3b. AI responds 200 with low confidence (0.0) -> 200 LOW_CONFIDENCE + scan_histories recorded
            VISION_STATUS.set(200);
            VISION_BODY.set("""
                    {"producer":null,"brand":null,"expression":null,"age":null,"abv":null,
                     "cask":null,"vintage":null,"category":null,"country":null,"confidence":0.0}
                    """);
            ResponseEntity<Map> lowConfResp = restTemplate.exchange(
                    "/scan_base64", HttpMethod.POST,
                    new HttpEntity<>(Map.of("image_base64", jpegB64), jsonAuth),
                    Map.class);
            assertThat(lowConfResp.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(lowConfResp.getBody().get("scan_id")).isNotNull();
            assertThat(((Map<?, ?>) lowConfResp.getBody().get("result")).get("status")).isEqualTo("LOW_CONFIDENCE");
            assertThat(jdbcClient.sql("SELECT count(*) FROM scan_histories WHERE result_status = 'LOW_CONFIDENCE'")
                    .query(Long.class).single()).isEqualTo(1L);

            // 4. All supported formats (JPEG/PNG/GIF/WebP) accepted and detected MIME overrides mismatched client mime
            VISION_STATUS.set(200);
            VISION_BODY.set("""
                    {"producer":"Lagavulin","brand":"Lagavulin","expression":"16","age":"16","abv":43.0,
                     "cask":null,"vintage":null,"category":"위스키","country":"스코틀랜드","confidence":0.95}
                    """);
            for (Map.Entry<String, byte[]> sample : List.of(
                    Map.entry("image/jpeg", VALID_JPEG_EXIF),
                    Map.entry("image/png", VALID_PNG),
                    Map.entry("image/gif", VALID_GIF),
                    Map.entry("image/webp", VALID_WEBP)
            )) {
                ResponseEntity<Map> okResp = restTemplate.exchange(
                        "/scan_base64", HttpMethod.POST,
                        new HttpEntity<>(Map.of(
                                "image_base64", Base64.getEncoder().encodeToString(sample.getValue()),
                                "mime", "application/octet-stream"
                        ), jsonAuth),
                        Map.class);
                assertThat(okResp.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(LAST_RECEIVED_MIME.get()).isEqualTo(sample.getKey());
                Map<String, Object> hitResult = (Map<String, Object>) okResp.getBody().get("result");
                assertThat(hitResult.get("status")).isEqualTo("HIT");
                assertThat(((Map<?, ?>) hitResult.get("product")).get("id")).isEqualTo("w_lag16");
            }
        } finally {
            gatewayLogger.detachAppender(appender);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectsInvalidImagesWith422BeforeVisionAndCircuitBreakerAndHistory() {
        HttpHeaders jsonAuth = new HttpHeaders();
        jsonAuth.setContentType(MediaType.APPLICATION_JSON);
        jsonAuth.setBearerAuth(accessToken);

        CircuitBreaker visionCb = circuitBreakerRegistry.circuitBreaker("aiVision");
        List<String> invalidInputs = List.of(
                "",
                "   ",
                "data:image/jpeg;base64,",
                "data:image/jpeg;base64",
                "not-valid-base64!!!",
                Base64.getEncoder().encodeToString("plain-text-not-an-image".getBytes(StandardCharsets.UTF_8)),
                Base64.getEncoder().encodeToString("%PDF-1.7 fake pdf".getBytes(StandardCharsets.UTF_8))
        );

        for (String bad : invalidInputs) {
            ResponseEntity<Map> r = restTemplate.exchange(
                    "/scan_base64", HttpMethod.POST,
                    new HttpEntity<>(Map.of("image_base64", bad, "mime", "image/jpeg"), jsonAuth),
                    Map.class);
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
            Map<String, Object> err = (Map<String, Object>) r.getBody().get("error");
            assertThat(err.get("code")).isEqualTo("validation_error");
            assertThat((List<?>) err.get("fields")).isNotEmpty();
        }

        // Multipart /scan with non-image file and with empty file -> 422 validation_error
        HttpHeaders mpAuth = new HttpHeaders();
        mpAuth.setContentType(MediaType.MULTIPART_FORM_DATA);
        mpAuth.setBearerAuth(accessToken);
        for (byte[] badBytes : List.of("not-an-image".getBytes(StandardCharsets.UTF_8), new byte[0])) {
            MultiValueMap<String, Object> badForm = new LinkedMultiValueMap<>();
            badForm.add("image", new ByteArrayResource(badBytes) {
                @Override
                public String getFilename() {
                    return "bad.jpg";
                }
            });
            ResponseEntity<Map> r = restTemplate.exchange(
                    "/scan", HttpMethod.POST, new HttpEntity<>(badForm, mpAuth), Map.class);
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
            assertThat(((Map<?, ?>) r.getBody().get("error")).get("code")).isEqualTo("validation_error");
        }

        // ZERO Vision calls, ZERO scan_histories, ZERO CircuitBreaker metrics recorded
        assertThat(VISION_CALL_COUNT.get()).isZero();
        assertThat(jdbcClient.sql("SELECT count(*) FROM scan_histories").query(Long.class).single()).isZero();
        assertThat(visionCb.getMetrics().getNumberOfBufferedCalls()).isZero();
        assertThat(visionCb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    @SuppressWarnings("unchecked")
    void bulkheadSaturation10TimesDoesNotOpenCircuitBreakerAndHintOnlyScan10TimesDoesNotCloseHalfOpen() {
        CircuitBreaker visionCb = circuitBreakerRegistry.circuitBreaker("aiVision");
        Bulkhead visionBh = bulkheadRegistry.bulkhead("aiVision");
        String jpegB64 = Base64.getEncoder().encodeToString(VALID_JPEG_EXIF);

        HttpHeaders jsonAuth = new HttpHeaders();
        jsonAuth.setContentType(MediaType.APPLICATION_JSON);
        jsonAuth.setBearerAuth(accessToken);

        // 1. Saturate all 10 permits of aiVision Bulkhead -> 10 rejected calls MUST return 503 and NEVER open aiVision CB
        int maxPermits = visionBh.getBulkheadConfig().getMaxConcurrentCalls();
        int acquired = 0;
        try {
            while (acquired < maxPermits && visionBh.tryAcquirePermission()) {
                acquired++;
            }
            assertThat(acquired).isEqualTo(maxPermits);

            for (int i = 0; i < 10; i++) {
                ResponseEntity<Map> r = restTemplate.exchange(
                        "/scan_base64", HttpMethod.POST,
                        new HttpEntity<>(Map.of("image_base64", jpegB64), jsonAuth),
                        Map.class);
                assertThat(r.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                assertThat(((Map<?, ?>) r.getBody().get("error")).get("code")).isEqualTo("vision_unavailable");
            }
            assertThat(visionCb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
            assertThat(visionCb.getMetrics().getNumberOfFailedCalls()).isZero();
            assertThat(VISION_CALL_COUNT.get()).isZero();
            assertThat(jdbcClient.sql("SELECT count(*) FROM scan_histories").query(Long.class).single()).isZero();
        } finally {
            for (int i = 0; i < acquired; i++) {
                visionBh.releasePermission();
            }
        }

        // 2. Transition aiVision CB to HALF_OPEN -> 10 hint-only /scan requests MUST succeed (confidence=0.9)
        //    and MUST NOT touch aiVision CB or transition it to CLOSED
        visionCb.transitionToOpenState();
        visionCb.transitionToHalfOpenState();
        assertThat(visionCb.getState()).isEqualTo(CircuitBreaker.State.HALF_OPEN);

        HttpHeaders mpAuth = new HttpHeaders();
        mpAuth.setContentType(MediaType.MULTIPART_FORM_DATA);
        mpAuth.setBearerAuth(accessToken);
        MultiValueMap<String, Object> hintForm = new LinkedMultiValueMap<>();
        hintForm.add("producer", "Lagavulin");
        hintForm.add("expression", "16");

        for (int i = 0; i < 10; i++) {
            ResponseEntity<Map> r = restTemplate.exchange(
                    "/scan", HttpMethod.POST, new HttpEntity<>(hintForm, mpAuth), Map.class);
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
            Map<String, Object> ex = (Map<String, Object>) r.getBody().get("extraction");
            assertThat(((Number) ex.get("confidence")).doubleValue()).isEqualTo(0.9);
            assertThat(((Map<?, ?>) r.getBody().get("result")).get("status")).isEqualTo("HIT");
        }
        assertThat(visionCb.getState()).isEqualTo(CircuitBreaker.State.HALF_OPEN);
        assertThat(visionCb.getMetrics().getNumberOfSuccessfulCalls()).isZero();
        assertThat(VISION_CALL_COUNT.get()).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void pythonOverloadAndUpstreamBrokenImageDoNotTripCircuitWhileGeneric400Does() {
        CircuitBreaker visionCb = circuitBreakerRegistry.circuitBreaker("aiVision");
        String jpegB64 = Base64.getEncoder().encodeToString(VALID_JPEG_EXIF);

        HttpHeaders jsonAuth = new HttpHeaders();
        jsonAuth.setContentType(MediaType.APPLICATION_JSON);
        jsonAuth.setBearerAuth(accessToken);

        // 1. Python 503 vision_overloaded 10 times -> 503 vision_unavailable, NO scan history, CB stays CLOSED
        VISION_STATUS.set(503);
        VISION_BODY.set("{\"error\":{\"code\":\"vision_overloaded\"}}");
        for (int i = 0; i < 10; i++) {
            ResponseEntity<Map> r = restTemplate.exchange(
                    "/scan_base64", HttpMethod.POST,
                    new HttpEntity<>(Map.of("image_base64", jpegB64), jsonAuth),
                    Map.class);
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(((Map<?, ?>) r.getBody().get("error")).get("code")).isEqualTo("vision_unavailable");
        }
        assertThat(visionCb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(visionCb.getMetrics().getNumberOfFailedCalls()).isZero();
        assertThat(jdbcClient.sql("SELECT count(*) FROM scan_histories").query(Long.class).single()).isZero();

        // 2. Upstream broken-image rejection (Python 422 invalid_image) 10 times -> 422 validation_error, NO scan history, CB stays CLOSED
        VISION_STATUS.set(422);
        VISION_BODY.set("{\"error\":{\"code\":\"invalid_image\"}}");
        for (int i = 0; i < 10; i++) {
            ResponseEntity<Map> r = restTemplate.exchange(
                    "/scan_base64", HttpMethod.POST,
                    new HttpEntity<>(Map.of("image_base64", jpegB64), jsonAuth),
                    Map.class);
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
            Map<String, Object> err = (Map<String, Object>) r.getBody().get("error");
            assertThat(err.get("code")).isEqualTo("validation_error");
            List<Map<String, Object>> fields = (List<Map<String, Object>>) err.get("fields");
            assertThat(fields).hasSize(1);
            assertThat(fields.get(0).get("location")).isEqualTo(List.of("body", "image_base64"));
            assertThat(fields.get(0).get("type")).isEqualTo("invalid_image");
        }
        assertThat(visionCb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(visionCb.getMetrics().getNumberOfFailedCalls()).isZero();
        assertThat(jdbcClient.sql("SELECT count(*) FROM scan_histories").query(Long.class).single()).isZero();

        // Also check multipart /scan with upstream broken-image rejection -> 422 validation_error with body.image
        HttpHeaders mpAuth = new HttpHeaders();
        mpAuth.setContentType(MediaType.MULTIPART_FORM_DATA);
        mpAuth.setBearerAuth(accessToken);
        MultiValueMap<String, Object> mpForm = new LinkedMultiValueMap<>();
        mpForm.add("image", new ByteArrayResource(VALID_JPEG_EXIF) {
            @Override
            public String getFilename() {
                return "broken.jpg";
            }
        });
        ResponseEntity<Map> mpBroken = restTemplate.exchange(
                "/scan", HttpMethod.POST, new HttpEntity<>(mpForm, mpAuth), Map.class);
        assertThat(mpBroken.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(((Map<?, ?>) mpBroken.getBody().get("error")).get("code")).isEqualTo("validation_error");
        assertThat(visionCb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(visionCb.getMetrics().getNumberOfFailedCalls()).isZero();

        // 3. Non-image 400 (model/config error: Python 400 llm_upstream_error) 10 times -> 503 vision_unavailable AND CB transitions to OPEN
        VISION_STATUS.set(400);
        VISION_BODY.set("{\"error\":{\"code\":\"llm_upstream_error\"}}");
        for (int i = 0; i < 10; i++) {
            ResponseEntity<Map> r = restTemplate.exchange(
                    "/scan_base64", HttpMethod.POST,
                    new HttpEntity<>(Map.of("image_base64", jpegB64), jsonAuth),
                    Map.class);
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(((Map<?, ?>) r.getBody().get("error")).get("code")).isEqualTo("vision_unavailable");
        }
        assertThat(visionCb.getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(jdbcClient.sql("SELECT count(*) FROM scan_histories").query(Long.class).single()).isZero();
    }
}
