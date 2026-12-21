package app.bottleuniverse.infra.ai;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.config.AiProperties;
import app.bottleuniverse.flavor.StubFlavorVectorizer;
import app.bottleuniverse.lookup.LookupModels;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P1-C 계약 테스트: Python AI 서비스가 반환하는 HTTP 상태 코드(401/403/404/429/502/504 및 비정상 페이로드)가
 * Spring의 {@link PythonAiGateway.AiConfigUnavailableException}·retryable/non-retryable 예외로 정확히 매핑됨을 검증한다.
 */
class HttpPythonAiGatewayContractTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void mapsPythonAiHttpStatusesToConfigUnavailableRetryableAndNonRetryableExceptions() throws Exception {
        AtomicInteger statusCode = new AtomicInteger(401);
        AtomicReference<String> bodyRef = new AtomicReference<>("{\"error\":{\"code\":\"llm_auth_error\"}}");

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/reviews/analyze", ex -> {
            byte[] bytes = bodyRef.get().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(statusCode.get(), bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();

        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        AiProperties props = new AiProperties(
                new AiProperties.PythonService(baseUrl, "test-token"),
                new AiProperties.Gateway("bizrouter", "https://api.bizrouter.ai", "", "anthropic/claude-opus-5.5", "high")
        );
        HttpPythonAiGateway gateway = new HttpPythonAiGateway(props, new StubFlavorVectorizer(), "test");

        // 401, 403, 404 -> AiConfigUnavailableException (never burns attempts or trips CB)
        for (int code : new int[]{401, 403, 404}) {
            statusCode.set(code);
            assertThatThrownBy(() -> gateway.analyzeLongReview("진한 피트와 스모키", "위스키"))
                    .isInstanceOf(PythonAiGateway.AiConfigUnavailableException.class);
        }

        // 429 -> retryable llm_rate_limited
        statusCode.set(429);
        assertThatThrownBy(() -> gateway.analyzeLongReview("진한 피트와 스모키", "위스키"))
                .isInstanceOf(PythonAiGateway.ReviewAnalysisException.class)
                .extracting("code", "retryable")
                .containsExactly("llm_rate_limited", true);

        // 502, 504 -> retryable llm_upstream_error
        for (int code : new int[]{502, 504}) {
            statusCode.set(code);
            assertThatThrownBy(() -> gateway.analyzeLongReview("진한 피트와 스모키", "위스키"))
                    .isInstanceOf(PythonAiGateway.ReviewAnalysisException.class)
                    .extracting("code", "retryable")
                    .containsExactly("llm_upstream_error", true);
        }

        // 200 with malformed non-object element in flavors -> NonRetryableReviewAnalysisException (ignored by CB)
        statusCode.set(200);
        bodyRef.set("{\"flavors\":[\"bad\"],\"model_name\":\"claude\",\"prompt_version\":\"v2\"}");
        assertThatThrownBy(() -> gateway.analyzeLongReview("진한 피트와 스모키", "위스키"))
                .isInstanceOf(PythonAiGateway.NonRetryableReviewAnalysisException.class)
                .extracting("code", "retryable")
                .containsExactly("invalid_llm_output", false);
    }

    @Test
    void enrichProductRejectsBlankOrPlaceholderNameAndStripsUnverifiedAttributes() throws Exception {
        AtomicReference<String> bodyRef = new AtomicReference<>("{\"product\":null}");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/enrich", ex -> {
            byte[] bytes = bodyRef.get().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();

        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        AiProperties props = new AiProperties(
                new AiProperties.PythonService(baseUrl, "test-token"),
                new AiProperties.Gateway("bizrouter", "https://api.bizrouter.ai", "", "anthropic/claude-opus-5.5", "high")
        );
        HttpPythonAiGateway gateway = new HttpPythonAiGateway(props, new StubFlavorVectorizer(), "test");
        LookupModels.LabelExtraction req = new LookupModels.LabelExtraction(
                "UserText", null, "UserExpr", null, null, "UserCask", null, null, null, null
        );

        // Blank or placeholder "(미상)" name MUST map to Optional.empty()
        bodyRef.set("{\"product\":{\"name\":\"   \",\"category\":\"위스키\"}}");
        assertThat(gateway.enrichProduct(req)).isEmpty();

        bodyRef.set("{\"product\":{\"name\":\"(미상)\",\"category\":\"위스키\"}}");
        assertThat(gateway.enrichProduct(req)).isEmpty();

        // Verified product strips unallowlisted attributes (such as user-entered cask)
        bodyRef.set("""
                {"product":{
                  "name":"Ardbeg 10",
                  "brand":"Ardbeg",
                  "category":"위스키",
                  "abv":46.0,
                  "country":"스코틀랜드",
                  "region":"Islay",
                  "description":"Peated Islay whisky",
                  "attributes":{"producer":"Ardbeg","cask":"UserCaskSpam","extra_user_note":"leak","web_confidence":0.9}
                }}
                """);
        Optional<LookupModels.CatalogProductRecord> result = gateway.enrichProduct(req);
        assertThat(result).isPresent();
        assertThat(result.get().name()).isEqualTo("Ardbeg 10");
        assertThat(result.get().attributes())
                .containsKeys("producer", "web_confidence")
                .doesNotContainKeys("cask", "extra_user_note");
    }

    @Test
    void extractLabelEnforcesWallClockDeadlineOnChunkedResponseAndClassifiesUpstreamReasonsSafely() throws Exception {
        AtomicInteger statusCode = new AtomicInteger(200);
        AtomicReference<String> bodyRef = new AtomicReference<>("{}");
        AtomicLong chunkIntervalMs = new AtomicLong(0L);
        AtomicInteger hitCount = new AtomicInteger(0);
        java.util.concurrent.CountDownLatch serverObservedDisconnect = new java.util.concurrent.CountDownLatch(1);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/internal/v1/vision/extract", ex -> {
            hitCount.incrementAndGet();
            long interval = chunkIntervalMs.get();
            if (interval > 0) {
                // Chunked trickle response: 8 chunks x 100ms = 800ms total, each gap < 300ms timeout
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, 0);
                try (OutputStream os = ex.getResponseBody()) {
                    for (int i = 0; i < 8; i++) {
                        os.write("{\"partial\":\"chunk\"}".getBytes(StandardCharsets.UTF_8));
                        os.flush();
                        Thread.sleep(interval);
                    }
                } catch (Exception disconnect) {
                    serverObservedDisconnect.countDown();
                }
                return;
            }
            byte[] bytes = bodyRef.get().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(statusCode.get(), bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();

        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        String secretToken = "super-secret-internal-token-xyz";
        AiProperties props = new AiProperties(
                new AiProperties.PythonService(baseUrl, secretToken),
                new AiProperties.Gateway("bizrouter", "https://api.bizrouter.ai", "", "anthropic/claude-opus-5.5", "high")
        );

        // Default Spring vision read timeout MUST be 23s (strictly greater than Python's 20s)
        HttpPythonAiGateway defaultGateway = new HttpPythonAiGateway(props, new StubFlavorVectorizer(), "test");
        assertThat(defaultGateway.visionReadTimeout()).isEqualTo(Duration.ofSeconds(23));

        // Short wall-clock deadline gateway for deterministic chunked timeout test
        HttpPythonAiGateway gateway = new HttpPythonAiGateway(
                props, new StubFlavorVectorizer(), "test", Duration.ofMillis(300));

        Logger logger = (Logger) LoggerFactory.getLogger(HttpPythonAiGateway.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            byte[] secretImage = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0,
                    'R', 'A', 'W', '_', 'S', 'E', 'C', 'R', 'E', 'T', '_', 'P', 'A', 'Y', 'L', 'O', 'A', 'D'};
            String secretImageB64 = Base64.getEncoder().encodeToString(secretImage);

            // 1. No-image hint-only call returns hint directly without invoking HTTP server
            LookupModels.LabelExtraction hintOnly = gateway.extractLabel(
                    null, null, Map.of("producer", "Lagavulin", "expression", "16"));
            assertThat(hintOnly.producer()).isEqualTo("Lagavulin");
            assertThat(hitCount.get()).isZero();

            // 2. Chunked trickle response exceeding 300ms wall-clock deadline -> cancelled & 503 VISION_UNAVAILABLE
            chunkIntervalMs.set(100L);
            long t0 = System.nanoTime();
            assertThatThrownBy(() -> gateway.extractLabel(secretImage, "image/jpeg", Map.of()))
                    .isInstanceOf(ApiException.class)
                    .extracting(e -> ((ApiException) e).errorCode())
                    .isEqualTo(ErrorCode.VISION_UNAVAILABLE);
            long wallMs = (System.nanoTime() - t0) / 1_000_000L;
            assertThat(wallMs).isLessThan(650L);
            assertThat(serverObservedDisconnect.await(1, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(appender.list).hasSize(1);
            String timeoutLog = appender.list.get(0).getFormattedMessage();
            assertThat(timeoutLog)
                    .contains("reason=timeout")
                    .contains("upstream_status=none")
                    .contains("elapsed_ms=")
                    .contains("image_bytes=" + secretImage.length)
                    .doesNotContain("RAW_SECRET_PAYLOAD")
                    .doesNotContain(secretImageB64)
                    .doesNotContain(secretToken);

            // 3. Python 504 llm_timeout -> reason=timeout upstream_status=504
            appender.list.clear();
            chunkIntervalMs.set(0L);
            statusCode.set(504);
            bodyRef.set("{\"error\":{\"code\":\"llm_timeout\"}}");
            assertThatThrownBy(() -> gateway.extractLabel(secretImage, "image/jpeg", Map.of()))
                    .isInstanceOf(ApiException.class)
                    .extracting(e -> ((ApiException) e).errorCode())
                    .isEqualTo(ErrorCode.VISION_UNAVAILABLE);
            assertThat(appender.list).hasSize(1);
            assertThat(appender.list.get(0).getFormattedMessage())
                    .contains("reason=timeout")
                    .contains("upstream_status=504")
                    .contains("image_bytes=" + secretImage.length)
                    .doesNotContain(secretToken);

            // 4. Python 502 invalid_llm_output -> reason=invalid_llm_output upstream_status=502
            appender.list.clear();
            statusCode.set(502);
            bodyRef.set("{\"error\":{\"code\":\"invalid_llm_output\"}}");
            assertThatThrownBy(() -> gateway.extractLabel(secretImage, "image/jpeg", Map.of()))
                    .isInstanceOf(ApiException.class)
                    .extracting(e -> ((ApiException) e).errorCode())
                    .isEqualTo(ErrorCode.VISION_UNAVAILABLE);
            assertThat(appender.list.get(0).getFormattedMessage())
                    .contains("reason=invalid_llm_output")
                    .contains("upstream_status=502");

            // 5. Python 502 llm_connection_error -> reason=llm_connection_error upstream_status=502
            appender.list.clear();
            statusCode.set(502);
            bodyRef.set("{\"error\":{\"code\":\"llm_connection_error\"}}");
            assertThatThrownBy(() -> gateway.extractLabel(secretImage, "image/jpeg", Map.of()))
                    .isInstanceOf(ApiException.class)
                    .extracting(e -> ((ApiException) e).errorCode())
                    .isEqualTo(ErrorCode.VISION_UNAVAILABLE);
            assertThat(appender.list.get(0).getFormattedMessage())
                    .contains("reason=llm_connection_error")
                    .contains("upstream_status=502");

            // 6. Python 502 llm_upstream_error -> reason=upstream_error upstream_status=502
            appender.list.clear();
            statusCode.set(502);
            bodyRef.set("{\"error\":{\"code\":\"llm_upstream_error\"}}");
            assertThatThrownBy(() -> gateway.extractLabel(secretImage, "image/jpeg", Map.of()))
                    .isInstanceOf(ApiException.class)
                    .extracting(e -> ((ApiException) e).errorCode())
                    .isEqualTo(ErrorCode.VISION_UNAVAILABLE);
            assertThat(appender.list.get(0).getFormattedMessage())
                    .contains("reason=upstream_error")
                    .contains("upstream_status=502")
                    .contains("image_bytes=" + secretImage.length);

            // 7. Python 429 llm_rate_limited -> reason=rate_limited upstream_status=429
            appender.list.clear();
            statusCode.set(429);
            bodyRef.set("{\"error\":{\"code\":\"llm_rate_limited\"}}");
            assertThatThrownBy(() -> gateway.extractLabel(secretImage, "image/jpeg", Map.of()))
                    .isInstanceOf(ApiException.class)
                    .extracting(e -> ((ApiException) e).errorCode())
                    .isEqualTo(ErrorCode.VISION_UNAVAILABLE);
            assertThat(appender.list.get(0).getFormattedMessage())
                    .contains("reason=rate_limited")
                    .contains("upstream_status=429");

            // 8. Python 503 vision_overloaded -> VisionOverloadedException (ignored by aiVision CB) + reason=vision_overloaded
            appender.list.clear();
            statusCode.set(503);
            bodyRef.set("{\"error\":{\"code\":\"vision_overloaded\"}}");
            assertThatThrownBy(() -> gateway.extractLabel(secretImage, "image/jpeg", Map.of()))
                    .isInstanceOf(PythonAiGateway.VisionOverloadedException.class)
                    .extracting(e -> ((ApiException) e).errorCode())
                    .isEqualTo(ErrorCode.VISION_UNAVAILABLE);
            assertThat(appender.list.get(0).getFormattedMessage())
                    .contains("reason=vision_overloaded")
                    .contains("upstream_status=503");

            // 8b. Python 422 invalid_image -> VisionInvalidImageException (ignored by aiVision CB) + reason=invalid_image
            appender.list.clear();
            statusCode.set(422);
            bodyRef.set("{\"error\":{\"code\":\"invalid_image\"}}");
            assertThatThrownBy(() -> gateway.extractLabel(secretImage, "image/jpeg", Map.of()))
                    .isInstanceOf(PythonAiGateway.VisionInvalidImageException.class)
                    .extracting(e -> ((ApiException) e).errorCode())
                    .isEqualTo(ErrorCode.VALIDATION_ERROR);
            assertThat(appender.list.get(0).getFormattedMessage())
                    .contains("reason=invalid_image")
                    .contains("upstream_status=422");

            // 8c. Python non-image 400 llm_upstream_error -> plain ApiException(VISION_UNAVAILABLE), NOT VisionInvalidImageException
            appender.list.clear();
            statusCode.set(400);
            bodyRef.set("{\"error\":{\"code\":\"llm_upstream_error\"}}");
            assertThatThrownBy(() -> gateway.extractLabel(secretImage, "image/jpeg", Map.of()))
                    .isExactlyInstanceOf(ApiException.class)
                    .extracting(e -> ((ApiException) e).errorCode())
                    .isEqualTo(ErrorCode.VISION_UNAVAILABLE);
            assertThat(appender.list.get(0).getFormattedMessage())
                    .contains("reason=upstream_error")
                    .contains("upstream_status=400");

            // 9. Normal 200 with unreadable (all-null) label -> returns empty LabelExtraction without error
            appender.list.clear();
            statusCode.set(200);
            bodyRef.set("{\"producer\":null,\"brand\":null,\"expression\":null,\"confidence\":0.0}");
            LookupModels.LabelExtraction unreadable = gateway.extractLabel(secretImage, "image/jpeg", Map.of());
            assertThat(unreadable.producer()).isNull();
            assertThat(unreadable.confidence()).isEqualTo(0.0);
            assertThat(appender.list).isEmpty();
        } finally {
            logger.detachAppender(appender);
            gateway.shutdownVisionClient();
            defaultGateway.shutdownVisionClient();
        }
    }
}
