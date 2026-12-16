package app.bottleuniverse.catalog;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * PR #24 계약: 옵트인·허용 출처({@code www.connosr.com}) 한정 상품 이미지 프록시.
 * SSRF 방어(HTTPS·고정 호스트·경로 정규화·확장자·리다이렉트 금지·2MB 상한),
 * 전체 벽시계 마감 시간(5초), 동시성 제한(Semaphore 8), 바이트 캐시(32MB / 1시간)를 적용한다.
 */
@Service
public class ProductImageProxyService {

    private static final Set<String> ALLOWED_HOSTS = Set.of("www.connosr.com");
    private static final Set<String> VALID_CONTENT_TYPES = Set.of("image/jpeg", "image/png", "image/webp");
    private static final List<String> ALLOWED_EXTENSIONS = List.of(".jpg", ".jpeg", ".png", ".webp");
    public static final int MAX_IMAGE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_CACHE_BYTES = 32 * 1024 * 1024;
    private static final int MAX_CONCURRENT_FETCHES = 8;

    private final CatalogImageProxyProperties properties;
    private final JdbcClient jdbcClient;
    private final UpstreamImageFetcher imageFetcher;
    private final Semaphore fetchBulkhead = new Semaphore(MAX_CONCURRENT_FETCHES);
    private final Cache<String, ProxiedImage> imageCache = Caffeine.newBuilder()
            .maximumWeight(MAX_CACHE_BYTES)
            .<String, ProxiedImage>weigher((k, v) -> v.bytes().length)
            .expireAfterWrite(Duration.ofHours(1))
            .build();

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
            String rawPath = uri.getRawPath();
            if (rawPath == null) {
                return false;
            }
            boolean hasBadChar = rawPath.chars().anyMatch(ch -> Character.isWhitespace(ch) || ch < 32);
            String lowerRawPath = rawPath.toLowerCase(Locale.ROOT);
            // Reject dot-segments & encoded traversal (%2e / ..)
            if (lowerRawPath.contains("..") || lowerRawPath.contains("%2e") || lowerRawPath.contains("%2f")) {
                return false;
            }
            String normalizedPath = uri.normalize().getRawPath();
            if (!rawPath.equals(normalizedPath)) {
                return false;
            }
            boolean validExt = ALLOWED_EXTENSIONS.stream().anyMatch(lowerRawPath::endsWith);
            return "https".equals(uri.getScheme())
                    && uri.getHost() != null
                    && ALLOWED_HOSTS.contains(uri.getHost())
                    && (uri.getPort() == -1 || uri.getPort() == 443)
                    && uri.getUserInfo() == null
                    && uri.getRawQuery() == null
                    && uri.getRawFragment() == null
                    && rawPath.startsWith("/image/")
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

        String cacheKey = productId + "|" + imageUrl;
        ProxiedImage cached = imageCache.getIfPresent(cacheKey);
        if (cached != null) {
            return cached;
        }

        boolean acquired;
        try {
            acquired = fetchBulkhead.tryAcquire(2, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ApiException(ErrorCode.IMAGE_NOT_AVAILABLE);
        }
        if (!acquired) {
            throw new ApiException(ErrorCode.IMAGE_NOT_AVAILABLE);
        }
        try {
            ProxiedImage doubleChecked = imageCache.getIfPresent(cacheKey);
            if (doubleChecked != null) {
                return doubleChecked;
            }
            ProxiedImage fetched = imageFetcher.fetch(imageUrl);
            imageCache.put(cacheKey, fetched);
            return fetched;
        } finally {
            fetchBulkhead.release();
        }
    }

    @Component
    static class HttpUpstreamImageFetcher implements UpstreamImageFetcher {

        private final int connectTimeoutMs;
        private final int readTimeoutMs;
        private final long totalDeadlineNanos;

        HttpUpstreamImageFetcher() {
            this(2_000, 5_000, Duration.ofSeconds(5).toNanos());
        }

        HttpUpstreamImageFetcher(int connectTimeoutMs, int readTimeoutMs, long totalDeadlineNanos) {
            this.connectTimeoutMs = connectTimeoutMs;
            this.readTimeoutMs = readTimeoutMs;
            this.totalDeadlineNanos = totalDeadlineNanos;
        }

        @Override
        public ProxiedImage fetch(String url) {
            long deadline = System.nanoTime() + totalDeadlineNanos;
            HttpURLConnection conn = null;
            try {
                // Direct connection without proxy env or redirects (SSRF defense)
                conn = (HttpURLConnection) URI.create(url).toURL().openConnection(Proxy.NO_PROXY);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(connectTimeoutMs);
                conn.setReadTimeout(readTimeoutMs);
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
                        if (System.nanoTime() > deadline) {
                            throw new ApiException(ErrorCode.IMAGE_NOT_AVAILABLE);
                        }
                        total += read;
                        if (total > MAX_IMAGE_BYTES) {
                            throw new ApiException(ErrorCode.IMAGE_NOT_AVAILABLE);
                        }
                        out.write(buf, 0, read);
                    }
                    if (System.nanoTime() > deadline || total == 0) {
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
