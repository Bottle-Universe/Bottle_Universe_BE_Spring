package app.bottleuniverse.catalog;

import app.bottleuniverse.auth.security.AuthenticatedUser;
import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.dogam.CountryRegistry;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Map;

@Service
public class ProductDetailService {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final JdbcClient jdbcClient;
    private final ObjectMapper objectMapper;
    private final ProductImageProxyService imageProxyService;

    public ProductDetailService(
            JdbcClient jdbcClient,
            ObjectMapper objectMapper,
            ProductImageProxyService imageProxyService
    ) {
        this.jdbcClient = jdbcClient;
        this.objectMapper = objectMapper;
        this.imageProxyService = imageProxyService;
    }

    public record OriginOut(
            String country,
            String iso,
            String nameKo,
            String nameEn,
            String region
    ) {
    }

    public record MyProductStateOut(
            @JsonProperty("is_favorite") boolean isFavorite,
            OffsetDateTime tastedAt,
            boolean hasReview
    ) {
    }

    public record ProductDetailOut(
            String id,
            String name,
            String nameOrig,
            String nameKo,
            String nameEn,
            String brand,
            String category,
            String variety,
            String style,
            Integer vintage,
            Double abv,
            boolean abvEstimated,
            OriginOut origin,
            String description,
            Map<String, Object> attributes,
            String imageUrl,
            String imageProxyUrl,
            String source,
            @JsonProperty("is_active") boolean isActive,
            MyProductStateOut me
    ) {
    }

    public ProductDetailOut getProduct(String productId, AuthenticatedUser user) {
        // 이 출처의 와인 도수는 품종마다 값 하나로 채운 추정치다. 11만 건을 고쳐 쓰는 대신 읽을 때 표시한다.
        ProductRow product = jdbcClient.sql("""
                SELECT id, name, name_orig, name_ko, name_en, brand, category, variety, style_orig, vintage,
                       abv,
                       abv_estimated OR (category = '와인' AND abv IS NOT NULL
                           AND source = 'winemag-data-130k (Wine Enthusiast)') AS abv_estimated,
                       country, country_iso, region, description,
                       attributes::text AS attributes_json, image_url, source, is_active
                FROM products
                WHERE id = :id
                """)
                .param("id", productId)
                .query((rs, rowNum) -> {
                    BigDecimal abv = rs.getBigDecimal("abv");
                    Integer vintage = rs.getObject("vintage", Integer.class);
                    return new ProductRow(
                            rs.getString("id"),
                            rs.getString("name"),
                            rs.getString("name_orig"),
                            rs.getString("name_ko"),
                            rs.getString("name_en"),
                            nullToEmpty(rs.getString("brand")),
                            rs.getString("category"),
                            nullToEmpty(rs.getString("variety")),
                            nullToEmpty(rs.getString("style_orig")),
                            vintage,
                            abv != null ? abv.doubleValue() : null,
                            rs.getBoolean("abv_estimated"),
                            nullToEmpty(rs.getString("country")),
                            rs.getString("country_iso"),
                            nullToEmpty(rs.getString("region")),
                            nullToEmpty(rs.getString("description")),
                            rs.getString("attributes_json"),
                            rs.getString("image_url"),
                            rs.getString("source"),
                            rs.getBoolean("is_active")
                    );
                })
                .optional()
                .orElseThrow(() -> new ApiException(ErrorCode.PRODUCT_NOT_FOUND));

        MyProductStateOut me = user != null ? loadMyState(user.id(), productId) : null;
        boolean visible = product.isActive()
                || (me != null && (me.isFavorite() || me.tastedAt() != null || me.hasReview()));
        if (!visible) {
            throw new ApiException(ErrorCode.PRODUCT_NOT_FOUND);
        }

        String iso = product.countryIso() != null ? product.countryIso() : CountryRegistry.isoFor(product.country());
        CountryRegistry.Country country = CountryRegistry.findByIso(iso).orElse(null);

        return new ProductDetailOut(
                product.id(),
                product.name(),
                product.nameOrig(),
                product.nameKo(),
                product.nameEn(),
                product.brand(),
                product.category(),
                product.variety(),
                product.styleOrig(),
                product.vintage(),
                product.abv(),
                product.abvEstimated(),
                new OriginOut(
                        product.country(),
                        iso,
                        country != null ? country.nameKo() : null,
                        country != null ? country.nameEn() : null,
                        product.region()
                ),
                product.description(),
                parseAttributes(product.attributesJson()),
                product.imageUrl(),
                product.isActive() ? imageProxyService.proxyPath(product.id(), product.imageUrl()) : null,
                product.source(),
                product.isActive(),
                me
        );
    }

    private MyProductStateOut loadMyState(String userId, String productId) {
        var upRow = jdbcClient.sql("""
                SELECT is_favorite, tasted_at
                FROM user_products
                WHERE user_id = :userId AND product_id = :productId
                """)
                .param("userId", userId)
                .param("productId", productId)
                .query((rs, rowNum) -> new UserProductPair(
                        rs.getBoolean("is_favorite"),
                        rs.getObject("tasted_at", OffsetDateTime.class)
                ))
                .optional()
                .orElse(null);

        Boolean hasReview = jdbcClient.sql("""
                SELECT EXISTS(
                    SELECT 1 FROM product_reviews WHERE user_id = :userId AND product_id = :productId
                )
                """)
                .param("userId", userId)
                .param("productId", productId)
                .query(Boolean.class)
                .single();

        return new MyProductStateOut(
                upRow != null && upRow.isFavorite(),
                upRow != null ? upRow.tastedAt() : null,
                Boolean.TRUE.equals(hasReview)
        );
    }

    private Map<String, Object> parseAttributes(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, MAP_TYPE);
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private static String nullToEmpty(String s) {
        return s != null ? s : "";
    }

    private record UserProductPair(boolean isFavorite, OffsetDateTime tastedAt) {
    }

    private record ProductRow(
            String id,
            String name,
            String nameOrig,
            String nameKo,
            String nameEn,
            String brand,
            String category,
            String variety,
            String styleOrig,
            Integer vintage,
            Double abv,
            boolean abvEstimated,
            String country,
            String countryIso,
            String region,
            String description,
            String attributesJson,
            String imageUrl,
            String source,
            boolean isActive
    ) {
    }
}
