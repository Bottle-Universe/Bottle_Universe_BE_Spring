package app.bottleuniverse.integration;

import app.bottleuniverse.auth.entity.User;
import app.bottleuniverse.auth.repository.UserRepository;
import app.bottleuniverse.auth.security.JwtTokenProvider;
import app.bottleuniverse.infra.ai.HttpPythonAiGateway;
import app.bottleuniverse.support.PostgresRedisTestcontainersBase;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpServer;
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
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 실제 HTTP 프록시(HttpPythonAiGateway + Resilience4j + LookupController + GlobalExceptionHandler + ScanHistoryService)
 * 통합 검증:
 * - 비전 실패(504 시간 초과 / 502 상위 오류) 시 503 vision_unavailable 응답, scan_histories 미기록, 민감정보 없는 실패 로그 확인
 * - AI가 정상 응답했으나 라벨을 못 읽은 경우(모든 필드 null)는 기존과 동일하게 200 MISS + scan_histories 기록 유지
 * - 정상 인식 시 200 HIT + scan_histories 기록 확인
 */
class VisionScanFailureIntegrationTest extends PostgresRedisTestcontainersBase {

    private static final HttpServer MOCK_AI_SERVER;
    private static final AtomicInteger VISION_STATUS = new AtomicInteger(200);
    private static final AtomicReference<String> VISION_BODY = new AtomicReference<>("{}");
    private static final String INTERNAL_TOKEN = "vision-test-secret-token-777";

    static {
        try {
            MOCK_AI_SERVER = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            MOCK_AI_SERVER.createContext("/internal/v1/vision/extract", ex -> {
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
                ex.sendResponseHeaders(200, bytes.length);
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
    @SuppressWarnings("unchecked")
    void distinguishesVisionFailure503FromNormalUnreadableLabel200MissAndProtectsScanHistoryAndLogs() {
        byte[] imageBytes = "SECRET_JPEG_PAYLOAD_DO_NOT_LOG_12345".getBytes(StandardCharsets.UTF_8);
        String imageB64 = Base64.getEncoder().encodeToString(imageBytes);

        HttpHeaders jsonAuth = new HttpHeaders();
        jsonAuth.setContentType(MediaType.APPLICATION_JSON);
        jsonAuth.setBearerAuth(accessToken);

        Logger gatewayLogger = (Logger) LoggerFactory.getLogger(HttpPythonAiGateway.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        gatewayLogger.addAppender(appender);
        try {
            // 1. Python AI 504 timeout on /scan_base64 -> 503 vision_unavailable, NO scan history, safe log
            VISION_STATUS.set(504);
            VISION_BODY.set("{\"error\":{\"code\":\"llm_timeout\"}}");
            ResponseEntity<Map> timeoutResp = restTemplate.exchange(
                    "/scan_base64", HttpMethod.POST,
                    new HttpEntity<>(Map.of("image_base64", imageB64, "mime", "image/jpeg"), jsonAuth),
                    Map.class);
            assertThat(timeoutResp.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(((Map<?, ?>) timeoutResp.getBody().get("error")).get("code")).isEqualTo("vision_unavailable");
            assertThat(timeoutResp.getHeaders().getCacheControl()).contains("no-store");
            assertThat(timeoutResp.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("5");
            assertThat(jdbcClient.sql("SELECT count(*) FROM scan_histories").query(Long.class).single()).isZero();

            assertThat(appender.list).hasSize(1);
            String logLine = appender.list.get(0).getFormattedMessage();
            assertThat(logLine)
                    .contains("reason=timeout")
                    .contains("upstream_status=504")
                    .contains("elapsed_ms=")
                    .contains("image_bytes=" + imageBytes.length)
                    .doesNotContain("SECRET_JPEG_PAYLOAD")
                    .doesNotContain(imageB64)
                    .doesNotContain(accessToken)
                    .doesNotContain(INTERNAL_TOKEN)
                    .doesNotContain("vision-scan@gmail.com");

            // 2. Python AI 502 upstream error on multipart /scan with image -> 503 vision_unavailable, NO scan history
            appender.list.clear();
            VISION_STATUS.set(502);
            VISION_BODY.set("{\"error\":{\"code\":\"llm_upstream_error\"}}");
            HttpHeaders mpAuth = new HttpHeaders();
            mpAuth.setContentType(MediaType.MULTIPART_FORM_DATA);
            mpAuth.setBearerAuth(accessToken);
            MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
            form.add("image", new ByteArrayResource(imageBytes) {
                @Override
                public String getFilename() {
                    return "bottle.jpg";
                }
            });
            ResponseEntity<Map> upstreamResp = restTemplate.exchange(
                    "/scan", HttpMethod.POST, new HttpEntity<>(form, mpAuth), Map.class);
            assertThat(upstreamResp.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(((Map<?, ?>) upstreamResp.getBody().get("error")).get("code")).isEqualTo("vision_unavailable");
            assertThat(jdbcClient.sql("SELECT count(*) FROM scan_histories").query(Long.class).single()).isZero();
            assertThat(appender.list).hasSize(1);
            assertThat(appender.list.get(0).getFormattedMessage())
                    .contains("reason=upstream_error")
                    .contains("upstream_status=502")
                    .contains("image_bytes=" + imageBytes.length);

            // 3. AI responds 200 normally, but label is unreadable (all fields null, confidence null) -> 200 MISS + scan_histories recorded
            appender.list.clear();
            VISION_STATUS.set(200);
            VISION_BODY.set("""
                    {"producer":null,"brand":null,"expression":null,"age":null,"abv":null,
                     "cask":null,"vintage":null,"category":null,"country":null,"confidence":null}
                    """);
            ResponseEntity<Map> unreadableResp = restTemplate.exchange(
                    "/scan_base64", HttpMethod.POST,
                    new HttpEntity<>(Map.of("image_base64", imageB64, "mime", "image/jpeg"), jsonAuth),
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
                    new HttpEntity<>(Map.of("image_base64", imageB64, "mime", "image/jpeg"), jsonAuth),
                    Map.class);
            assertThat(lowConfResp.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(lowConfResp.getBody().get("scan_id")).isNotNull();
            assertThat(((Map<?, ?>) lowConfResp.getBody().get("result")).get("status")).isEqualTo("LOW_CONFIDENCE");
            assertThat(jdbcClient.sql("SELECT count(*) FROM scan_histories WHERE result_status = 'LOW_CONFIDENCE'")
                    .query(Long.class).single()).isEqualTo(1L);
            assertThat(appender.list).isEmpty();

            // 4. AI responds 200 with readable label -> 200 HIT + scan_histories recorded
            VISION_STATUS.set(200);
            VISION_BODY.set("""
                    {"producer":"Lagavulin","brand":"Lagavulin","expression":"16","age":"16","abv":43.0,
                     "cask":null,"vintage":null,"category":"위스키","country":"스코틀랜드","confidence":0.95}
                    """);
            ResponseEntity<Map> hitResp = restTemplate.exchange(
                    "/scan_base64", HttpMethod.POST,
                    new HttpEntity<>(Map.of("image_base64", imageB64, "mime", "image/jpeg"), jsonAuth),
                    Map.class);
            assertThat(hitResp.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(hitResp.getBody().get("scan_id")).isNotNull();
            Map<String, Object> hitResult = (Map<String, Object>) hitResp.getBody().get("result");
            assertThat(hitResult.get("status")).isEqualTo("HIT");
            assertThat(((Map<?, ?>) hitResult.get("product")).get("id")).isEqualTo("w_lag16");
            assertThat(jdbcClient.sql("SELECT count(*) FROM scan_histories WHERE result_status = 'HIT'")
                    .query(Long.class).single()).isEqualTo(1L);
        } finally {
            gatewayLogger.detachAppender(appender);
        }
    }
}
