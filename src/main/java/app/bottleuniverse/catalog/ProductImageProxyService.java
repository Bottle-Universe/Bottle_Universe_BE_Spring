package app.bottleuniverse.catalog;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * PR #24 계약: 옵트인·허용 출처({@code www.connosr.com}) 한정 상품 이미지 프록시.
 * SSRF 방어를 위해 DB에 저장된 URL만 해석하고, HTTPS·고정 호스트·경로/확장자·리다이렉트 금지·2MB 상한을 강제한다.
 */
@Service
public class ProductImageProxyService {

    private static final Set<String> ALLOWED_HOSTS = Set.of("www.connosr.com");
    private static final Set<String> VALID_CONTENT_TYPES = Set.of("image/jpeg", "image/png", "image/webp");
    private static final List<String> ALLOWED_EXTENSIONS = List.of(".jpg", ".jpeg", ".png", ".webp");
    public static final int MAX_IMAGE_BYTES = 2 * 1024 * 1024;

    private final CatalogImageProxyProperties properties;
    private final JdbcClient jdbcClient;
    private final UpstreamImageFetcher imageFetcher;

    public ProductImageProxyService(
            CatalogImageProxyProperties properties,
            JdbcClient jdbcClient,
            UpstreamImageFetcher imageFetcher
    ) {
        this.properties = properties;
        this.jdbcClient = jdbcClient;
        this.imageFetcher = imageFetcher;
    }

    @ConfigurationProperties(prefix = "app.catalog.image-proxy")
    public record CatalogImageProxyProperties(boolean enabled) {
    }

    public record ProxiedImage(byte[] bytes, MediaType contentType) {
    }

    public interface UpstreamImageFetcher {
        ProxiedImage fetch(String url);
    }

    public boolean isEnabled() {
        return properties.enabled();
    }

    public boolean isApprovedImageUrl(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(url);
            String path = uri.getRawPath();
            if (path == null) {
                return false;
            }
            boolean hasBadChar = path.chars().anyMatch(ch -> Character.isWhitespace(ch) || ch < 32);
            String lowerPath = path.toLowerCase(Locale.ROOT);
            boolean validExt = ALLOWED_EXTENSIONS.stream().anyMatch(lowerPath::endsWith);
            return "https".equals(uri.getScheme())
                    && uri.getHost() != null
                    && ALLOWED_HOSTS.contains(uri.getHost())
                    && (uri.getPort() == -1 || uri.getPort() == 443)
                    && uri.getUserInfo() == null
                    && uri.getRawQuery() == null
                    && uri.getRawFragment() == null
                    && path.startsWith("/image/")
                    && validExt
                    && !hasBadChar;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    public String proxyPath(String productId, String imageUrl) {
        if (!isEnabled() || !isApprovedImageUrl(imageUrl)) {
            return null;
        }
        return "/v1/products/" + URLEncoder.encode(productId, StandardCharsets.UTF_8).replace("+", "%20") + "/image";
    }

    public ProxiedImage fetchProductImage(String productId) {
        if (!isEnabled()) {
            throw new ApiException(ErrorCode.IMAGE_NOT_AVAILABLE);
        }
        String imageUrl = jdbcClient.sql("""
                SELECT image_url
                FROM products
                WHERE id = :id AND is_active = true
                """)
                .param("id", productId)
                .query(String.class)
                .optional()
                .orElse(null);

        if (!isApprovedImageUrl(imageUrl)) {
            throw new ApiException(ErrorCode.IMAGE_NOT_AVAILABLE);
        }
        return imageFetcher.fetch(imageUrl);
    }

    @Component
    static class HttpUpstreamImageFetcher implements UpstreamImageFetcher {

        @Override
        public ProxiedImage fetch(String url) {
            HttpURLConnection conn = null;
            try {
                // Direct connection without proxy env or redirects (SSRF defense)
                conn = (HttpURLConnection) URI.create(url).toURL().openConnection(java.net.Proxy.NO_PROXY);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(2_000);
                conn.setReadTimeout(5_000);
                conn.setRequestProperty("Accept", "image/jpeg,image/png,image/webp");

                if (conn.getResponseCode() != 200) {
                    throw new ApiException(ErrorCode.IMAGE_NOT_AVAILABLE);
                }
                String rawContentType = conn.getContentType();
                if (rawContentType == null) {
                    throw new ApiException(ErrorCode.IMAGE_NOT_AVAILABLE);
                }
                String mime = rawContentType.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                if (!VALID_CONTENT_TYPES.contains(mime)) {
                    throw new ApiException(ErrorCode.IMAGE_NOT_AVAILABLE);
                }
                long contentLength = conn.getContentLengthLong();
                if (contentLength > MAX_IMAGE_BYTES) {
                    throw new ApiException(ErrorCode.IMAGE_NOT_AVAILABLE);
                }
                try (InputStream in = conn.getInputStream();
                     ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                    byte[] buf = new byte[65_536];
                    int total = 0;
                    int read;
                    while ((read = in.read(buf)) != -1) {
                        total += read;
                        if (total > MAX_IMAGE_BYTES) {
                            throw new ApiException(ErrorCode.IMAGE_NOT_AVAILABLE);
                        }
                        out.write(buf, 0, read);
                    }
                    if (total == 0) {
                        throw new ApiException(ErrorCode.IMAGE_NOT_AVAILABLE);
                    }
                    return new ProxiedImage(out.toByteArray(), MediaType.parseMediaType(mime));
                }
            } catch (ApiException ex) {
                throw ex;
            } catch (IOException ex) {
                throw new ApiException(ErrorCode.IMAGE_NOT_AVAILABLE);
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
    }
}
