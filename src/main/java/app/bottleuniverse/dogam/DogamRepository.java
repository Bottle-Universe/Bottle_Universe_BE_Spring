package app.bottleuniverse.dogam;

import org.springframework.cache.annotation.Cacheable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ADR-0003 구현: {@code is_active = true} + {@code country_iso = :iso} + Tuple Keyset +
 * 7컬럼 경량 프로젝션으로 16.8만 건 Full Seq Scan을 제거하고 부분 인덱스를 직접 활용한다.
 */
@Repository
public class DogamRepository {

    private final JdbcClient jdbcClient;

    public DogamRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public record CountryCategoryCount(String iso, String category, long count) {
    }

    public record BuiltQuery(String sql, Map<String, Object> params) {
    }

    public record DogamProductRow(
            String id,
            String name,
            String brand,
            String category,
            String region,
            Double abv,
            String imageUrl,
            Boolean isFavorite,
            OffsetDateTime tastedAt
    ) {
    }

    @Cacheable(cacheNames = "dogamSummary", key = "'all'")
    public List<CountryCategoryCount> findCatalogCountryCounts() {
        return List.copyOf(jdbcClient.sql("""
                SELECT country_iso, category, COUNT(*) AS cnt
                FROM products
                WHERE is_active = true AND country_iso IS NOT NULL
                GROUP BY country_iso, category
                """)
                .query((rs, rowNum) -> new CountryCategoryCount(
                        rs.getString("country_iso"),
                        rs.getString("category"),
                        rs.getLong("cnt")
                ))
                .list());
    }

    /** 캐시에 아직 반영되지 않은 신규 국가 ISO에 한해 활성 상품 집계를 단건 재조회한다. */
    public List<CountryCategoryCount> findCatalogCountryCountsForIso(String iso) {
        return List.copyOf(jdbcClient.sql("""
                SELECT country_iso, category, COUNT(*) AS cnt
                FROM products
                WHERE is_active = true AND country_iso = :iso
                GROUP BY country_iso, category
                """)
                .param("iso", iso)
                .query((rs, rowNum) -> new CountryCategoryCount(
                        rs.getString("country_iso"),
                        rs.getString("category"),
                        rs.getLong("cnt")
                ))
                .list());
    }

    public List<CountryCategoryCount> findUserTastedCounts(String userId) {
        return jdbcClient.sql("""
                SELECT p.country_iso, p.category, COUNT(*) AS cnt
                FROM user_products up
                JOIN products p ON p.id = up.product_id
                WHERE up.user_id = :userId
                  AND up.tasted_at IS NOT NULL
                  AND p.is_active = true
                  AND p.country_iso IS NOT NULL
                GROUP BY p.country_iso, p.category
                """)
                .param("userId", userId)
                .query((rs, rowNum) -> new CountryCategoryCount(
                        rs.getString("country_iso"),
                        rs.getString("category"),
                        rs.getLong("cnt")
                ))
                .list();
    }

    public BuiltQuery buildCountryProductsQuery(
            String iso,
            String category,
            String escapedPattern,
            String userId,
            boolean tastedOnly,
            String cursorName,
            String cursorId,
            int limitPlusOne
    ) {
        StringBuilder sql = new StringBuilder();
        Map<String, Object> params = new LinkedHashMap<>();

        if (userId == null) {
            sql.append("""
                    SELECT p.id, p.name, p.brand, p.category, p.region, p.abv, p.image_url,
                           NULL::boolean AS is_favorite, NULL::timestamptz AS tasted_at
                    FROM products p
                    WHERE p.is_active = true AND p.country_iso = :iso
                    """);
        } else if (tastedOnly) {
            sql.append("""
                    SELECT p.id, p.name, p.brand, p.category, p.region, p.abv, p.image_url,
                           up.is_favorite, up.tasted_at
                    FROM products p
                    JOIN user_products up ON up.product_id = p.id AND up.user_id = :userId
                    WHERE p.is_active = true AND p.country_iso = :iso AND up.tasted_at IS NOT NULL
                    """);
            params.put("userId", userId);
        } else {
            sql.append("""
                    SELECT p.id, p.name, p.brand, p.category, p.region, p.abv, p.image_url,
                           COALESCE(up.is_favorite, false) AS is_favorite, up.tasted_at
                    FROM products p
                    LEFT JOIN user_products up ON up.product_id = p.id AND up.user_id = :userId
                    WHERE p.is_active = true AND p.country_iso = :iso
                    """);
            params.put("userId", userId);
        }
        params.put("iso", iso);

        if (category != null) {
            sql.append(" AND p.category = :category");
            params.put("category", category);
        }
        if (escapedPattern != null) {
            sql.append(" AND (p.name ILIKE :pattern ESCAPE '\\' OR p.region ILIKE :pattern ESCAPE '\\')");
            params.put("pattern", escapedPattern);
        }
        if (cursorName != null && cursorId != null) {
            sql.append(" AND (p.name, p.id) > (:cursorName, :cursorId)");
            params.put("cursorName", cursorName);
            params.put("cursorId", cursorId);
        }

        sql.append(" ORDER BY p.name ASC, p.id ASC LIMIT :limitPlusOne");
        params.put("limitPlusOne", limitPlusOne);
        return new BuiltQuery(sql.toString(), params);
    }

    public List<DogamProductRow> findCountryProducts(
            String iso,
            String category,
            String escapedPattern,
            String userId,
            boolean tastedOnly,
            String cursorName,
            String cursorId,
            int limitPlusOne
    ) {
        BuiltQuery built = buildCountryProductsQuery(
                iso, category, escapedPattern, userId, tastedOnly, cursorName, cursorId, limitPlusOne
        );
        var spec = jdbcClient.sql(built.sql());
        for (Map.Entry<String, Object> entry : built.params().entrySet()) {
            spec = spec.param(entry.getKey(), entry.getValue());
        }

        return spec.query((rs, rowNum) -> {
            BigDecimal abv = rs.getBigDecimal("abv");
            Boolean fav = rs.getObject("is_favorite", Boolean.class);
            OffsetDateTime tastedAt = rs.getObject("tasted_at", OffsetDateTime.class);
            return new DogamProductRow(
                    rs.getString("id"),
                    rs.getString("name"),
                    nullToEmpty(rs.getString("brand")),
                    rs.getString("category"),
                    nullToEmpty(rs.getString("region")),
                    abv != null ? abv.doubleValue() : null,
                    rs.getString("image_url"),
                    fav,
                    tastedAt
            );
        }).list();
    }

    private static String nullToEmpty(String s) {
        return s != null ? s : "";
    }
}
