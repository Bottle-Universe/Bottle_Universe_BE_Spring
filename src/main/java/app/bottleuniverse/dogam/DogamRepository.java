package app.bottleuniverse.dogam;

import app.bottleuniverse.catalog.ProductNameSearch;
import app.bottleuniverse.common.cursor.CursorCodec;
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
 * 9컬럼 경량 프로젝션으로 16.8만 건 Full Seq Scan을 제거하고 부분 인덱스를 직접 활용한다.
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

    /** 이름을 보여 줄 언어와 그 언어의 정렬 순서. */
    public enum NameLanguage {
        /** 한글 이름이 있는 상품을 가나다순으로 먼저, 나머지는 원어 이름순으로 뒤에 둔다. */
        KO("name_ko", "name_ko NULLS LAST, CASE WHEN name_ko IS NULL THEN name END, id", 1),
        /** 영문 이름이 없으면 원어 이름을 대신 써서 모두 섞는다. */
        EN("name_en", "COALESCE(name_en, name), id", 0);

        private final String column;
        private final String orderBy;
        private final int unnamedGroup;

        NameLanguage(String column, String orderBy, int unnamedGroup) {
            this.column = column;
            this.orderBy = orderBy;
            this.unnamedGroup = unnamedGroup;
        }

        /** 이름이 없는 상품의 커서 {@code group}. 이 언어의 목록에서 가장 큰 값이다. */
        public int unnamedGroup() {
            return unnamedGroup;
        }

        /** 이 순서에서 {@code row} 다음부터 이어 볼 위치. */
        public CursorCodec.DogamNameCursor cursorAfter(DogamProductRow row) {
            String translated = this == KO ? row.nameKo() : row.nameEn();
            return translated != null
                    ? new CursorCodec.DogamNameCursor(0, translated, row.id())
                    : new CursorCodec.DogamNameCursor(unnamedGroup, row.name(), row.id());
        }
    }

    public record DogamProductRow(
            String id,
            String name,
            String nameKo,
            String nameEn,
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

    /** 원어 이름순 목록. 언어를 보내지 않는 이전 버전 앱이 쓴다. */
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
        Map<String, Object> params = new LinkedHashMap<>();
        StringBuilder sql = new StringBuilder(
                selectProducts(iso, category, escapedPattern, userId, tastedOnly, params));
        if (cursorName != null && cursorId != null) {
            sql.append(" AND (p.name, p.id) > (:cursorName, :cursorId)");
            params.put("cursorName", cursorName);
            params.put("cursorId", cursorId);
        }

        sql.append(" ORDER BY p.name ASC, p.id ASC LIMIT :limitPlusOne");
        params.put("limitPlusOne", limitPlusOne);
        return new BuiltQuery(sql.toString(), params);
    }

    /**
     * 앱 언어의 이름순 목록({@link NameLanguage}).
     *
     * <p>이름이 있는 상품과 없는 상품을 각자의 인덱스 순서로 한 쪽 분량씩만 읽어 합친다.
     * 한 번에 정렬하면 인덱스를 못 써서 상품이 많은 나라를 매번 전부 정렬하게 된다.</p>
     */
    public BuiltQuery buildCountryProductsByNameQuery(
            String iso,
            String category,
            String escapedPattern,
            String userId,
            boolean tastedOnly,
            NameLanguage language,
            CursorCodec.DogamNameCursor cursor,
            int limitPlusOne
    ) {
        Map<String, Object> params = new LinkedHashMap<>();
        String products = selectProducts(iso, category, escapedPattern, userId, tastedOnly, params);
        String translated = "p." + language.column;
        String afterCursor = " AND (%s, p.id) > (:cursorName, :cursorId)";

        String named = products + " AND " + translated + " IS NOT NULL"
                + (cursor != null ? afterCursor.formatted(translated) : "")
                + " ORDER BY " + translated + ", p.id LIMIT :limitPlusOne";
        String unnamed = products + " AND " + translated + " IS NULL"
                + (cursor != null && cursor.group() == language.unnamedGroup ? afterCursor.formatted("p.name") : "")
                + " ORDER BY p.name, p.id LIMIT :limitPlusOne";
        boolean namedFinished = cursor != null && cursor.group() > 0;

        if (cursor != null) {
            params.put("cursorName", cursor.name());
            params.put("cursorId", cursor.productId());
        }
        params.put("limitPlusOne", limitPlusOne);
        return new BuiltQuery(namedFinished
                ? unnamed
                : "SELECT * FROM ((" + named + ") UNION ALL (" + unnamed + ")) page ORDER BY "
                        + language.orderBy + " LIMIT :limitPlusOne",
                params);
    }

    /** 정렬과 커서를 뺀 목록 조회문을 만들고, 쓴 값을 {@code params}에 채운다. */
    private static String selectProducts(
            String iso,
            String category,
            String escapedPattern,
            String userId,
            boolean tastedOnly,
            Map<String, Object> params
    ) {
        String userColumns = "NULL::boolean AS is_favorite, NULL::timestamptz AS tasted_at";
        String userJoin = "";
        if (userId != null) {
            userColumns = tastedOnly
                    ? "up.is_favorite, up.tasted_at"
                    : "COALESCE(up.is_favorite, false) AS is_favorite, up.tasted_at";
            userJoin = (tastedOnly ? "JOIN" : "LEFT JOIN")
                    + " user_products up ON up.product_id = p.id AND up.user_id = :userId";
            params.put("userId", userId);
        }

        StringBuilder sql = new StringBuilder("""
                SELECT p.id, p.name, p.name_ko, p.name_en, p.brand, p.category, p.region, p.abv, p.image_url,
                       %s
                FROM products p
                %s
                WHERE p.is_active = true AND p.country_iso = :iso
                """.formatted(userColumns, userJoin));
        params.put("iso", iso);

        if (userId != null && tastedOnly) {
            sql.append(" AND up.tasted_at IS NOT NULL");
        }
        if (category != null) {
            sql.append(" AND p.category = :category");
            params.put("category", category);
        }
        if (escapedPattern != null) {
            // 한글·영문 이름은 product_name_key()로 다듬어 비교하므로 패턴의 % _ \는 그때 지워진다.
            sql.append(" AND (p.name ILIKE :pattern ESCAPE '\\' OR p.region ILIKE :pattern ESCAPE '\\' OR ")
                    .append(ProductNameSearch.containsEvery(ProductNameSearch.words(escapedPattern), params))
                    .append(")");
            params.put("pattern", escapedPattern);
        }
        return sql.toString();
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
        return fetchProducts(buildCountryProductsQuery(
                iso, category, escapedPattern, userId, tastedOnly, cursorName, cursorId, limitPlusOne));
    }

    public List<DogamProductRow> findCountryProductsByName(
            String iso,
            String category,
            String escapedPattern,
            String userId,
            boolean tastedOnly,
            NameLanguage language,
            CursorCodec.DogamNameCursor cursor,
            int limitPlusOne
    ) {
        return fetchProducts(buildCountryProductsByNameQuery(
                iso, category, escapedPattern, userId, tastedOnly, language, cursor, limitPlusOne));
    }

    private List<DogamProductRow> fetchProducts(BuiltQuery built) {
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
                    rs.getString("name_ko"),
                    rs.getString("name_en"),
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
