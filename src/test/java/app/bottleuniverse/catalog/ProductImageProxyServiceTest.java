package app.bottleuniverse.catalog;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class ProductImageProxyServiceTest {

    @Test
    void approvesOnlyConnosrHttpsImageUrlsWithoutQueryFragmentOrUserinfo() {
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

        // SSRF & malformed cases must all be rejected
        assertThat(service.isApprovedImageUrl("http://www.connosr.com/image/12345.jpg")).isFalse();
        assertThat(service.isApprovedImageUrl("https://connosr.com/image/12345.jpg")).isFalse();
        assertThat(service.isApprovedImageUrl("https://evil.example/image/12345.jpg")).isFalse();
        assertThat(service.isApprovedImageUrl("https://169.254.169.254/image/meta.jpg")).isFalse();
        assertThat(service.isApprovedImageUrl("https://www.connosr.com:8443/image/12345.jpg")).isFalse();
        assertThat(service.isApprovedImageUrl("https://user:pass@www.connosr.com/image/12345.jpg")).isFalse();
        assertThat(service.isApprovedImageUrl("https://www.connosr.com/image/12345.jpg?token=1")).isFalse();
        assertThat(service.isApprovedImageUrl("https://www.connosr.com/image/12345.jpg#frag")).isFalse();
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
}
