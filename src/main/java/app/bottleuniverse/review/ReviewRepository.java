package app.bottleuniverse.review;

import app.bottleuniverse.catalog.WineKind;
import app.bottleuniverse.common.cursor.CursorCodec;
import app.bottleuniverse.flavor.FlavorAxes;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Repository
public class ReviewRepository {

    public static final String SOURCE_SHORT_REVIEW = "short_review";
    public static final String SOURCE_LONG_REVIEW = "long_review_llm";
    public static final String SOURCE_EXTERNAL_REVIEW = "external_review";
    public static final String SOURCE_PRODUCT_AI = "product_ai";

    private static final String OBS_SCORE_COLUMNS = """
            fo.sweet, fo.acidity, fo.umami, fo.tannin, fo.body,
            fo.carbonation, fo.alcohol, fo.finish, fo.fruity, fo.floral_herbal,
            fo.nutty_roasted, fo.oak_vanilla, fo.spicy, fo.yeast_earthy, fo.peat_smoky
            """;

    private final JdbcClient jdbcClient;
    private final CursorCodec cursorCodec;

    public ReviewRepository(JdbcClient jdbcClient, CursorCodec cursorCodec) {
        this.jdbcClient = jdbcClient;
        this.cursorCodec = cursorCodec;
    }

    public record ReviewPage(List<ReviewDtos.ReviewOut> items, String nextCursor) {
    }

    public record FlavorAggregate(
            Map<String, Long> sums,
            Map<String, Long> counts,
            long userReviewCount,
            long aiEvaluationCount,
            long appScoredReviewCount,
            long externalScoredReviewCount,
            long reviewCount
    ) {
        public Double average(String axis) {
            long c = counts.getOrDefault(axis, 0L);
            return c > 0 ? (double) sums.getOrDefault(axis, 0L) / c : null;
        }
    }

    /**
     * 추천에 쓰는 상품 하나(묶음이면 묶음 하나)의 향미 평균.
     *
     * @param showable 사진이나 한국어 이름이 있어 화면에서 알아보기 쉬운 상품
     * @param wineKind 와인의 종류. 와인이 아니거나 모르면 {@code null}
     */
    public record FlavorProfile(
            String productId,
            String brand,
            String category,
            boolean showable,
            WineKind wineKind,
            Map<String, Double> averages,
            long userReviewCount,
            long aiEvaluationCount
    ) {
    }

    public ReviewPage listProductReviews(String productId, int limit, String cursor) {
        return fetchPage(false, "r.product_id = :key", productId, limit, cursor);
    }

    public ReviewPage listUserReviews(String userId, int limit, String cursor) {
        return fetchPage(true, "r.user_id = :key", userId, limit, cursor);
    }

    public ReviewDtos.ReviewOut findReviewOutById(UUID reviewId, boolean includeProduct) {
        String sql = """
                SELECT r.id, r.product_id, r.review_type, r.body AS review_body,
                       r.analysis_status, r.analysis_attempts, r.analysis_error_code, r.analyzed_at,
                       r.created_at, r.updated_at,
                       u.nickname,
                       fo.id AS obs_id,
                       """ + OBS_SCORE_COLUMNS + (includeProduct ? ", p.name AS p_name, p.name_ko AS p_name_ko, p.name_en AS p_name_en, p.category AS p_category, p.is_active AS p_is_active " : " ") + """
                FROM product_reviews r
                JOIN users u ON u.id = r.user_id
                LEFT JOIN flavor_observations fo ON fo.review_id = r.id
                """ + (includeProduct ? "JOIN products p ON p.id = r.product_id " : "") + """
                WHERE r.id = :reviewId
                """;
        return jdbcClient.sql(sql)
                .param("reviewId", reviewId)
                .query((rs, rowNum) -> mapReviewRow(rs, includeProduct))
                .optional()
                .orElse(null);
    }

    /** 상품과 같은 묶음({@code product_groups})에 속한 활성 상품 ID. 묶이지 않았으면 자기 자신만 돌려준다. */
    private List<String> findGroupMemberIds(String productId) {
        return jdbcClient.sql("""
                SELECT p.id
                FROM (
                    SELECT :productId::text AS id
                    UNION
                    SELECT member.product_id
                    FROM product_groups own
                    JOIN product_groups member ON member.group_id = own.group_id
                    WHERE own.product_id = :productId
                ) ids
                JOIN products p ON p.id = ids.id
                WHERE p.is_active = true
                """)
                .param("productId", productId)
                .query(String.class)
                .list();
    }

    /** 묶인 상품 ID → 묶음 ID. */
    public Map<String, String> findProductGroups() {
        Map<String, String> groups = new HashMap<>();
        jdbcClient.sql("SELECT product_id, group_id FROM product_groups")
                .query(rs -> {
                    groups.put(rs.getString("product_id"), rs.getString("group_id"));
                });
        return groups;
    }

    /** 같은 묶음의 평가를 합쳐 집계한다. */
    public FlavorAggregate aggregateProductFlavor(String productId) {
        List<String> memberIds = findGroupMemberIds(productId);
        StringBuilder selectCols = new StringBuilder();
        for (String axis : FlavorAxes.AXES) {
            selectCols.append("COALESCE(SUM(fo.").append(axis).append("), 0) AS sum_").append(axis)
                    .append(", COUNT(fo.").append(axis).append(") AS cnt_").append(axis).append(", ");
        }
        String sql = "SELECT " + selectCols + """
                COUNT(*) FILTER (WHERE fo.source_type IN ('short_review', 'long_review_llm', 'external_review')) AS user_review_count,
                COUNT(*) FILTER (WHERE fo.source_type = 'product_ai') AS ai_evaluation_count,
                COUNT(*) FILTER (WHERE fo.source_type IN ('short_review', 'long_review_llm')) AS app_scored_review_count,
                COUNT(*) FILTER (WHERE fo.source_type = 'external_review') AS external_scored_review_count
                FROM flavor_observations fo
                WHERE fo.product_id IN (:memberIds)
                """;

        Long reviewCount = jdbcClient.sql("SELECT COUNT(*) FROM product_reviews WHERE product_id IN (:memberIds)")
                .param("memberIds", memberIds)
                .query(Long.class)
                .single();

        return jdbcClient.sql(sql)
                .param("memberIds", memberIds)
                .query((rs, rowNum) -> {
                    Map<String, Long> sums = new LinkedHashMap<>();
                    Map<String, Long> counts = new LinkedHashMap<>();
                    for (String axis : FlavorAxes.AXES) {
                        sums.put(axis, rs.getLong("sum_" + axis));
                        counts.put(axis, rs.getLong("cnt_" + axis));
                    }
                    return new FlavorAggregate(
                            Collections.unmodifiableMap(sums),
                            Collections.unmodifiableMap(counts),
                            rs.getLong("user_review_count"),
                            rs.getLong("ai_evaluation_count"),
                            rs.getLong("app_scored_review_count"),
                            rs.getLong("external_scored_review_count"),
                            reviewCount != null ? reviewCount : 0L
                    );
                })
                .single();
    }

    public record ProductLabel(String name, String nameKo, String nameEn, String imageUrl) {
    }

    /** 추천 결과에 보여 줄 이름과 사진. 그사이 내린 상품은 빠진다. */
    public Map<String, ProductLabel> findProductLabels(List<String> productIds) {
        Map<String, ProductLabel> labels = new HashMap<>();
        if (productIds.isEmpty()) {
            return labels;
        }
        jdbcClient.sql("""
                SELECT id, name, name_ko, name_en, image_url
                FROM products
                WHERE id IN (:ids) AND is_active = true
                """)
                .param("ids", productIds)
                .query(rs -> {
                    labels.put(rs.getString("id"), new ProductLabel(
                            rs.getString("name"),
                            rs.getString("name_ko"),
                            rs.getString("name_en"),
                            rs.getString("image_url")
                    ));
                });
        return labels;
    }

    /**
     * 묶음마다 프로필 하나만 만들어 같은 술이 추천에 겹쳐 나오거나 분포에 두 번 세이지 않게 한다.
     * 상품 표는 넓어서 다 읽으면 느리다. {@code ix_products_active_recommend}(V14)와 {@code ix_products_active_showable}(V13)에
     * 있는 열만 써서 표를 읽지 않게 한다.
     */
    public List<FlavorProfile> findActiveFlavorProfiles() {
        StringBuilder selectCols = new StringBuilder();
        for (String axis : FlavorAxes.AXES) {
            selectCols.append("SUM(fo.").append(axis).append(") AS sum_").append(axis)
                    .append(", COUNT(fo.").append(axis).append(") AS cnt_").append(axis).append(", ");
        }
        String sql = """
                SELECT (array_agg(p.id ORDER BY p.id = g.group_id DESC NULLS LAST, p.id))[1] AS product_id,
                       (array_agg(p.brand ORDER BY p.id = g.group_id DESC NULLS LAST, p.id))[1] AS brand,
                       (array_agg(p.variety ORDER BY p.id = g.group_id DESC NULLS LAST, p.id))[1] AS variety,
                       (array_agg(shown.id IS NOT NULL ORDER BY p.id = g.group_id DESC NULLS LAST, p.id))[1] AS showable,
                       p.category,
                """ + selectCols + """
                COUNT(*) FILTER (WHERE fo.source_type IN ('short_review', 'long_review_llm', 'external_review')) AS user_review_count,
                COUNT(*) FILTER (WHERE fo.source_type = 'product_ai') AS ai_evaluation_count
                FROM flavor_observations fo
                JOIN products p ON p.id = fo.product_id
                LEFT JOIN products shown ON shown.id = p.id AND shown.is_active = true
                      AND (shown.image_url IS NOT NULL OR shown.name_ko IS NOT NULL)
                LEFT JOIN product_groups g ON g.product_id = p.id
                WHERE p.is_active = true
                GROUP BY COALESCE(g.group_id, p.id), p.category
                """;

        return List.copyOf(jdbcClient.sql(sql)
                .query((rs, rowNum) -> {
                    Map<String, Double> averages = new LinkedHashMap<>();
                    for (String axis : FlavorAxes.AXES) {
                        long cnt = rs.getLong("cnt_" + axis);
                        if (cnt > 0) {
                            averages.put(axis, (double) rs.getLong("sum_" + axis) / cnt);
                        }
                    }
                    String brand = rs.getString("brand");
                    return new FlavorProfile(
                            rs.getString("product_id"),
                            brand != null ? brand : "",
                            rs.getString("category"),
                            rs.getBoolean("showable"),
                            WineKind.of(rs.getString("category"), rs.getString("variety")),
                            Collections.unmodifiableMap(averages),
                            rs.getLong("user_review_count"),
                            rs.getLong("ai_evaluation_count")
                    );
                })
                .list());
    }

    private ReviewPage fetchPage(boolean includeProduct, String whereClause, String keyVal, int limit, String cursor) {
        StringBuilder sql = new StringBuilder("""
                SELECT r.id, r.product_id, r.review_type, r.body AS review_body,
                       r.analysis_status, r.analysis_attempts, r.analysis_error_code, r.analyzed_at,
                       r.created_at, r.updated_at,
                       u.nickname,
                       fo.id AS obs_id,
                       """);
        sql.append(OBS_SCORE_COLUMNS);
        if (includeProduct) {
            sql.append(", p.name AS p_name, p.name_ko AS p_name_ko, p.name_en AS p_name_en, p.category AS p_category, p.is_active AS p_is_active");
        }
        sql.append("""
                 FROM product_reviews r
                JOIN users u ON u.id = r.user_id
                LEFT JOIN flavor_observations fo ON fo.review_id = r.id
                """);
        if (includeProduct) {
            sql.append(" JOIN products p ON p.id = r.product_id");
        }
        sql.append(" WHERE ").append(whereClause);

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("key", keyVal);

        if (cursor != null && !cursor.isBlank()) {
            CursorCodec.TimestampUuidCursor decoded = cursorCodec.decodeTimestampUuid(cursor);
            sql.append(" AND (r.created_at, r.id) < (:cursorAt, :cursorId)");
            params.put("cursorAt", decoded.timestamp());
            params.put("cursorId", decoded.id());
        }

        sql.append(" ORDER BY r.created_at DESC, r.id DESC LIMIT :limitPlusOne");
        params.put("limitPlusOne", limit + 1);

        var spec = jdbcClient.sql(sql.toString());
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            spec = spec.param(entry.getKey(), entry.getValue());
        }

        List<ReviewDtos.ReviewOut> rows = spec.query((rs, rowNum) -> mapReviewRow(rs, includeProduct)).list();
        String nextCursor = null;
        if (rows.size() > limit) {
            rows = rows.subList(0, limit);
            ReviewDtos.ReviewOut last = rows.get(rows.size() - 1);
            nextCursor = cursorCodec.encodeTimestampUuid(last.createdAt(), last.id());
        }
        return new ReviewPage(rows, nextCursor);
    }

    private ReviewDtos.ReviewOut mapReviewRow(ResultSet rs, boolean includeProduct) throws SQLException {
        boolean hasObs = rs.getObject("obs_id") != null;
        Map<String, Integer> scores = new LinkedHashMap<>();
        for (String axis : FlavorAxes.AXES) {
            if (!hasObs) {
                scores.put(axis, null);
            } else {
                Object raw = rs.getObject(axis);
                scores.put(axis, raw instanceof Number n ? n.intValue() : null);
            }
        }
        ReviewDtos.ReviewProductOut product = includeProduct
                ? new ReviewDtos.ReviewProductOut(
                        rs.getString("product_id"),
                        rs.getString("p_name"),
                        rs.getString("p_name_ko"),
                        rs.getString("p_name_en"),
                        rs.getString("p_category"),
                        rs.getBoolean("p_is_active")
                )
                : null;

        return new ReviewDtos.ReviewOut(
                rs.getObject("id", UUID.class),
                rs.getString("product_id"),
                rs.getString("review_type"),
                rs.getString("review_body"),
                scores,
                new ReviewDtos.ReviewAnalysisOut(
                        rs.getString("analysis_status"),
                        rs.getInt("analysis_attempts"),
                        rs.getString("analysis_error_code"),
                        rs.getObject("analyzed_at", OffsetDateTime.class)
                ),
                new ReviewDtos.ReviewAuthorOut(rs.getString("nickname")),
                product,
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class)
        );
    }
}
