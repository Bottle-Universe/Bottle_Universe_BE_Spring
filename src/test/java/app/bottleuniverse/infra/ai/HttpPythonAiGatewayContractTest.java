package app.bottleuniverse.infra.ai;

import app.bottleuniverse.config.AiProperties;
import app.bottleuniverse.flavor.StubFlavorVectorizer;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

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
}
