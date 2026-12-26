package app.bottleuniverse.catalog;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class ProductImageProxyServiceTest {

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void approvesOnlyConnosrHttpsImageUrlsWithoutTraversalQueryFragmentOrUserinfo() {
        ProductImageProxyService service = new ProductImageProxyService(
                new ProductImageProxyService.CatalogImageProxyProperties(true),
                mock(JdbcClient.class),
                url -> new ProductImageProxyService.ProxiedImage(new byte[]{1, 2, 3}, MediaType.IMAGE_JPEG)
        );

        assertThat(service.isApprovedImageUrl("https://www.connosr.com/image/12345.jpg")).isTrue();
        assertThat(service.isApprovedImageUrl("https://www.connosr.com/image/a/b/c.webp")).isTrue();
        assertThat(service.isApprovedImageUrl("https://www.connosr.com:443/image/test.PNG")).isTrue();
        assertThat(service.proxyPath("whisky 1/2", "https://www.connosr.com/image/12345.jpg"))
                .isEqualTo("/v1/products/whisky%201%2F2/image");

        // SSRF, traversal & malformed cases must all be rejected
        assertThat(service.isApprovedImageUrl("http://www.connosr.com/image/12345.jpg")).isFalse();
        assertThat(service.isApprovedImageUrl("https://connosr.com/image/12345.jpg")).isFalse();
        assertThat(service.isApprovedImageUrl("https://evil.example/image/12345.jpg")).isFalse();
        assertThat(service.isApprovedImageUrl("https://169.254.169.254/image/meta.jpg")).isFalse();
        assertThat(service.isApprovedImageUrl("https://www.connosr.com:8443/image/12345.jpg")).isFalse();
        assertThat(service.isApprovedImageUrl("https://user:pass@www.connosr.com/image/12345.jpg")).isFalse();
        assertThat(service.isApprovedImageUrl("https://www.connosr.com/image/12345.jpg?token=1")).isFalse();
        assertThat(service.isApprovedImageUrl("https://www.connosr.com/image/12345.jpg#frag")).isFalse();
        assertThat(service.isApprovedImageUrl("https://www.connosr.com/image/../secret.jpg")).isFalse();
        assertThat(service.isApprovedImageUrl("https://www.connosr.com/image/%2e%2e/secret.jpg")).isFalse();
        assertThat(service.isApprovedImageUrl("https://www.connosr.com/other/12345.jpg")).isFalse();
        assertThat(service.isApprovedImageUrl("https://www.connosr.com/image/12345.svg")).isFalse();
        assertThat(service.isApprovedImageUrl("https://www.connosr.com/image/12345.gif")).isFalse();
        assertThat(service.isApprovedImageUrl(null)).isFalse();
    }

    @Test
    void disabledProxyReturnsNullPathAndThrowsImageNotAvailable() {
        ProductImageProxyService service = new ProductImageProxyService(
                new ProductImageProxyService.CatalogImageProxyProperties(false),
                mock(JdbcClient.class),
                url -> new ProductImageProxyService.ProxiedImage(new byte[]{1}, MediaType.IMAGE_JPEG)
        );

        assertThat(service.proxyPath("p1", "https://www.connosr.com/image/1.jpg")).isNull();
        assertThatThrownBy(() -> service.fetchProductImage("p1"))
                .isInstanceOf(ApiException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.IMAGE_NOT_AVAILABLE);
    }

    @Test
    void upstreamFetcherEnforcesRedirectMimeSizeEmptyBodyAndTotalWallClockDeadline() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String base = "http://127.0.0.1:" + port;

        server.createContext("/ok", ex -> {
            byte[] data = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x00};
            ex.getResponseHeaders().set("Content-Type", "image/jpeg; charset=binary");
            ex.sendResponseHeaders(200, data.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(data);
            }
        });
        server.createContext("/redirect", ex -> {
            ex.getResponseHeaders().set("Location", base + "/ok");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        server.createContext("/html", ex -> {
            byte[] data = "<html>nope</html>".getBytes();
            ex.getResponseHeaders().set("Content-Type", "text/html");
            ex.sendResponseHeaders(200, data.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(data);
            }
        });
        server.createContext("/empty", ex -> {
            ex.getResponseHeaders().set("Content-Type", "image/png");
            ex.sendResponseHeaders(200, 0);
            ex.close();
        });
        server.createContext("/too-big-header", ex -> {
            byte[] big = new byte[ProductImageProxyService.MAX_IMAGE_BYTES + 1024];
            ex.getResponseHeaders().set("Content-Type", "image/jpeg");
            ex.sendResponseHeaders(200, big.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(big);
            } catch (Exception ignored) {
                // Client disconnects early once Content-Length exceeds 2MB
            }
        });
        server.createContext("/too-big-chunked", ex -> {
            ex.getResponseHeaders().set("Content-Type", "image/webp");
            ex.sendResponseHeaders(200, 0); // chunked, no Content-Length
            byte[] chunk = new byte[65_536];
            try (OutputStream os = ex.getResponseBody()) {
                for (int i = 0; i < 40; i++) {
                    os.write(chunk);
                    os.flush();
                }
            } catch (Exception ignored) {
                // Expected disconnect once stream exceeds 2MB
            }
        });
        server.createContext("/trickle", ex -> {
            ex.getResponseHeaders().set("Content-Type", "image/jpeg");
            ex.sendResponseHeaders(200, 0);
            try (OutputStream os = ex.getResponseBody()) {
                for (int i = 0; i < 20; i++) {
                    os.write(new byte[]{1, 2, 3, 4});
                    os.flush();
                    Thread.sleep(60);
                }
            } catch (Exception ignored) {
            }
        });
        server.start();

        // The first request on a cold JVM can take longer than 300ms, so only the trickle case uses the short deadline
        var fetcher = new ProductImageProxyService.HttpUpstreamImageFetcher();
        var impatientFetcher = new ProductImageProxyService.HttpUpstreamImageFetcher(
                1_000, 1_000, Duration.ofMillis(300).toNanos()
        );

        // 1. Valid 200 image succeeds
        ProductImageProxyService.ProxiedImage ok = fetcher.fetch(base + "/ok");
        assertThat(ok.contentType()).isEqualTo(MediaType.IMAGE_JPEG);
        assertThat(ok.bytes()).hasSize(4);

        // 2. 302 redirect is NOT followed
        assertImageUnavailable(() -> fetcher.fetch(base + "/redirect"));
        // 3. Disallowed MIME rejected
        assertImageUnavailable(() -> fetcher.fetch(base + "/html"));
        // 4. Empty body rejected
        assertImageUnavailable(() -> fetcher.fetch(base + "/empty"));
        // 5. Content-Length > 2MB rejected
        assertImageUnavailable(() -> fetcher.fetch(base + "/too-big-header"));
        // 6. Chunked > 2MB without Content-Length rejected
        assertImageUnavailable(() -> fetcher.fetch(base + "/too-big-chunked"));
        // 7. Trickle response exceeding total wall-clock deadline rejected
        assertImageUnavailable(() -> impatientFetcher.fetch(base + "/trickle"));
    }

    private void assertImageUnavailable(Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOf(ApiException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.IMAGE_NOT_AVAILABLE);
    }
}
