package app.bottleuniverse.catalog;

import app.bottleuniverse.auth.security.AuthenticatedUser;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;

@RestController
@RequestMapping("/v1/products")
public class ProductController {

    private final ProductDetailService productDetailService;
    private final ProductImageProxyService productImageProxyService;

    public ProductController(
            ProductDetailService productDetailService,
            ProductImageProxyService productImageProxyService
    ) {
        this.productDetailService = productDetailService;
        this.productImageProxyService = productImageProxyService;
    }

    @GetMapping("/{productId}")
    public ProductDetailService.ProductDetailOut getProduct(
            @PathVariable String productId,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return productDetailService.getProduct(productId, user);
    }

    @GetMapping("/{productId}/image")
    public ResponseEntity<byte[]> getProductImage(@PathVariable String productId) {
        ProductImageProxyService.ProxiedImage image = productImageProxyService.fetchProductImage(productId);
        return ResponseEntity.ok()
                .contentType(image.contentType())
                .cacheControl(CacheControl.maxAge(Duration.ofHours(1)).cachePublic())
                .header("X-Content-Type-Options", "nosniff")
                .body(image.bytes());
    }
}
