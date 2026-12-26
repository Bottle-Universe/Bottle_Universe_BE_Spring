package app.bottleuniverse.personal;

import app.bottleuniverse.catalog.ProductImageProxyService;
import app.bottleuniverse.common.cursor.CursorCodec;
import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.common.error.ErrorResponse;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoField;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class CollectionService {

    private static final Duration FUTURE_SKEW = Duration.ofMinutes(5);
    private static final Set<String> VALID_FILTERS = Set.of("all", "favorite", "tasted");

    /** Pydantic AwareDatetime 호환: 'T' 또는 공백 구분자, '+HH:MM'/'Z'/'±HHMM' 오프셋 허용 (STRICT로 존재하지 않는 날짜 거절) */
    private static final DateTimeFormatter AWARE_DATETIME_FORMATTER = new DateTimeFormatterBuilder()
            .append(DateTimeFormatter.ISO_LOCAL_DATE)
            .optionalStart().appendLiteral('T').optionalEnd()
            .optionalStart().appendLiteral(' ').optionalEnd()
            .append(DateTimeFormatter.ISO_LOCAL_TIME)
            .optionalStart().appendOffset("+HH:MM", "Z").optionalEnd()
            .optionalStart().appendOffset("+HHMM", "Z").optionalEnd()
            .toFormatter()
            .withResolverStyle(ResolverStyle.STRICT);

    private static final DateTimeFormatter NAIVE_DATETIME_FORMATTER = new DateTimeFormatterBuilder()
            .append(DateTimeFormatter.ISO_LOCAL_DATE)
            .optionalStart().appendLiteral('T').optionalEnd()
            .optionalStart().appendLiteral(' ').optionalEnd()
            .append(DateTimeFormatter.ISO_LOCAL_TIME)
            .toFormatter()
            .withResolverStyle(ResolverStyle.STRICT);

    private final JdbcClient jdbcClient;
    private final CursorCodec cursorCodec;
    private final ProductImageProxyService imageProxyService;

    public CollectionService(
            JdbcClient jdbcClient,
            CursorCodec cursorCodec,
            ProductImageProxyService imageProxyService
    ) {
        this.jdbcClient = jdbcClient;
        this.cursorCodec = cursorCodec;
        this.imageProxyService = imageProxyService;
    }

    public PersonalDtos.CollectionPageOut listCollection(String userId, String filter, int limit, String cursor) {
        if (!VALID_FILTERS.contains(filter)) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, List.of(
                    new ErrorResponse.ErrorField(List.of("query", "filter"), "literal_error")
            ));
        }

        boolean tastedSort = "tasted".equals(filter);
        String sortColumn = tastedSort ? "up.tasted_at" : "up.updated_at";

        StringBuilder sql = new StringBuilder("""
                SELECT up.product_id, up.is_favorite, up.tasted_at, up.created_at, up.updated_at,
                       p.name, p.name_ko, p.name_en, p.brand, p.category, p.country, p.region, p.abv, p.image_url, p.is_active
                FROM user_products up
                JOIN products p ON p.id = up.product_id
                WHERE up.user_id = :userId
                """);

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("userId", userId);

        if ("favorite".equals(filter)) {
            sql.append(" AND up.is_favorite = true");
        } else if (tastedSort) {
            sql.append(" AND up.tasted_at IS NOT NULL");
        }

        if (cursor != null && !cursor.isBlank()) {
            CursorCodec.TimestampKeyCursor decoded = cursorCodec.decodeTimestampKey(cursor);
            // Mixed ordering: (sort_col DESC, product_id ASC)
            sql.append(" AND (").append(sortColumn).append(" < :cursorAt OR (")
                    .append(sortColumn).append(" = :cursorAt AND up.product_id > :cursorKey))");
            params.put("cursorAt", decoded.timestamp());
            params.put("cursorKey", decoded.key());
        }

        sql.append(" ORDER BY ").append(sortColumn).append(" DESC, up.product_id ASC LIMIT :limitPlusOne");
        params.put("limitPlusOne", limit + 1);

        var spec = jdbcClient.sql(sql.toString());
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            spec = spec.param(entry.getKey(), entry.getValue());
        }

        List<PersonalDtos.CollectionItemOut> rows = spec.query((rs, rowNum) -> {
            String productId = rs.getString("product_id");
            String imageUrl = rs.getString("image_url");
            BigDecimal abv = rs.getBigDecimal("abv");
            PersonalDtos.PersonalProductOut product = new PersonalDtos.PersonalProductOut(
                    productId,
                    rs.getString("name"),
                    rs.getString("name_ko"),
                    rs.getString("name_en"),
                    nullToEmpty(rs.getString("brand")),
                    rs.getString("category"),
                    nullToEmpty(rs.getString("country")),
                    nullToEmpty(rs.getString("region")),
                    abv != null ? abv.doubleValue() : null,
                    imageUrl,
                    imageProxyService.proxyPath(productId, imageUrl),
                    rs.getBoolean("is_active")
            );
            return new PersonalDtos.CollectionItemOut(
                    product,
                    rs.getBoolean("is_favorite"),
                    rs.getObject("tasted_at", OffsetDateTime.class),
                    rs.getObject("created_at", OffsetDateTime.class),
                    rs.getObject("updated_at", OffsetDateTime.class)
            );
        }).list();

        String nextCursor = null;
        if (rows.size() > limit) {
            rows = rows.subList(0, limit);
            PersonalDtos.CollectionItemOut last = rows.get(rows.size() - 1);
            OffsetDateTime sortAt = tastedSort ? last.tastedAt() : last.updatedAt();
            nextCursor = cursorCodec.encodeTimestampKey(sortAt, last.product().id());
        }

        return new PersonalDtos.CollectionPageOut(rows, nextCursor);
    }

    public PersonalDtos.CollectionSummaryOut getSummary(String userId) {
        var totals = jdbcClient.sql("""
                SELECT
                    COUNT(*) FILTER (WHERE up.tasted_at IS NOT NULL) AS tasted_count,
                    COUNT(*) FILTER (WHERE up.is_favorite = true) AS favorite_count,
                    AVG(p.abv) FILTER (WHERE up.tasted_at IS NOT NULL AND p.abv IS NOT NULL) AS avg_abv
                FROM user_products up
                JOIN products p ON p.id = up.product_id
                WHERE up.user_id = :userId
                """)
                .param("userId", userId)
                .query((rs, rowNum) -> {
                    BigDecimal avg = rs.getBigDecimal("avg_abv");
                    Double roundedAvg = avg != null
                            ? avg.setScale(1, RoundingMode.HALF_UP).doubleValue()
                            : null;
                    return new SummaryTotals(
                            rs.getLong("tasted_count"),
                            rs.getLong("favorite_count"),
                            roundedAvg
                    );
                })
                .single();

        List<PersonalDtos.CountOut> categories = jdbcClient.sql("""
                SELECT p.category AS val, COUNT(*) AS cnt
                FROM user_products up
                JOIN products p ON p.id = up.product_id
                WHERE up.user_id = :userId AND up.tasted_at IS NOT NULL AND p.category <> ''
                GROUP BY p.category
                ORDER BY cnt DESC, p.category ASC
                """)
                .param("userId", userId)
                .query((rs, rowNum) -> new PersonalDtos.CountOut(rs.getString("val"), rs.getLong("cnt")))
                .list();

        List<PersonalDtos.CountOut> countries = jdbcClient.sql("""
                SELECT p.country AS val, COUNT(*) AS cnt
                FROM user_products up
                JOIN products p ON p.id = up.product_id
                WHERE up.user_id = :userId AND up.tasted_at IS NOT NULL AND p.country <> ''
                GROUP BY p.country
                ORDER BY cnt DESC, p.country ASC
                """)
                .param("userId", userId)
                .query((rs, rowNum) -> new PersonalDtos.CountOut(rs.getString("val"), rs.getLong("cnt")))
                .list();

        return new PersonalDtos.CollectionSummaryOut(
                totals.tastedCount(),
                totals.favoriteCount(),
                categories,
                countries,
                totals.averageAbv()
        );
    }

    public PersonalDtos.CollectionStateOut getState(String userId, String productId) {
        Boolean exists = jdbcClient.sql("SELECT EXISTS(SELECT 1 FROM products WHERE id = :id)")
                .param("id", productId)
                .query(Boolean.class)
                .single();
        if (!Boolean.TRUE.equals(exists)) {
            throw new ApiException(ErrorCode.PRODUCT_NOT_FOUND);
        }
        return findStateOrEmpty(userId, productId);
    }

    @Transactional
    public PersonalDtos.CollectionStateOut setFavorite(String userId, String productId) {
        requireActiveProduct(productId);
        OffsetDateTime now = nowUtc();
        jdbcClient.sql("""
                INSERT INTO user_products (user_id, product_id, is_favorite, tasted_at, created_at, updated_at)
                VALUES (:userId, :productId, true, NULL, :now, :now)
                ON CONFLICT (user_id, product_id) DO UPDATE
                SET is_favorite = true, updated_at = :now
                """)
                .param("userId", userId)
                .param("productId", productId)
                .param("now", now)
                .update();
        return findStateOrEmpty(userId, productId);
    }

    @Transactional
    public PersonalDtos.CollectionStateOut clearFavorite(String userId, String productId) {
        OffsetDateTime now = nowUtc();
        var current = findStateRowForUpdate(userId, productId);
        if (current == null) {
            return emptyState(productId);
        }
        if (current.tastedAt() == null) {
            jdbcClient.sql("DELETE FROM user_products WHERE user_id = :userId AND product_id = :productId")
                    .param("userId", userId)
                    .param("productId", productId)
                    .update();
            return emptyState(productId);
        }
        jdbcClient.sql("""
                UPDATE user_products
                SET is_favorite = false, updated_at = :now
                WHERE user_id = :userId AND product_id = :productId
                """)
                .param("userId", userId)
                .param("productId", productId)
                .param("now", now)
                .update();
        return findStateOrEmpty(userId, productId);
    }

    @Transactional
    public PersonalDtos.CollectionStateOut setTasted(String userId, String productId, String rawTastedAt) {
        requireActiveProduct(productId);
        OffsetDateTime now = nowUtc();
        OffsetDateTime tastedAt = parseAndValidateTastedAt(rawTastedAt, now);

        jdbcClient.sql("""
                INSERT INTO user_products (user_id, product_id, is_favorite, tasted_at, created_at, updated_at)
                VALUES (:userId, :productId, false, :tastedAt, :now, :now)
                ON CONFLICT (user_id, product_id) DO UPDATE
                SET tasted_at = EXCLUDED.tasted_at, updated_at = :now
                """)
                .param("userId", userId)
                .param("productId", productId)
                .param("tastedAt", tastedAt)
                .param("now", now)
                .update();
        return findStateOrEmpty(userId, productId);
    }

    @Transactional
    public PersonalDtos.CollectionStateOut clearTasted(String userId, String productId) {
        OffsetDateTime now = nowUtc();
        var current = findStateRowForUpdate(userId, productId);
        if (current == null) {
            return emptyState(productId);
        }
        if (!current.isFavorite()) {
            jdbcClient.sql("DELETE FROM user_products WHERE user_id = :userId AND product_id = :productId")
                    .param("userId", userId)
                    .param("productId", productId)
                    .update();
            return emptyState(productId);
        }
        jdbcClient.sql("""
                UPDATE user_products
                SET tasted_at = NULL, updated_at = :now
                WHERE user_id = :userId AND product_id = :productId
                """)
                .param("userId", userId)
                .param("productId", productId)
                .param("now", now)
                .update();
        return findStateOrEmpty(userId, productId);
    }

    @Transactional
    public PersonalDtos.TastedBatchOut setTastedBatch(String userId, PersonalDtos.TastedBatchRequest request) {
        List<PersonalDtos.TastedBatchItemRequest> items = request.items();
        Set<String> seen = new HashSet<>();
        List<String> orderedIds = new ArrayList<>(items.size());
        OffsetDateTime now = nowUtc();
        List<OffsetDateTime> parsedTimes = new ArrayList<>(items.size());

        // 1. Validate duplicates & tasted_at format/timezone/future BEFORE DB lookup (matches FastAPI 422-before-404)
        for (int i = 0; i < items.size(); i++) {
            PersonalDtos.TastedBatchItemRequest item = items.get(i);
            String id = item.productId();
            if (!seen.add(id)) {
                throw new ApiException(ErrorCode.VALIDATION_ERROR, List.of(
                        new ErrorResponse.ErrorField(List.of("body", "items", i, "product_id"), "duplicate_product_id")
                ));
            }
            orderedIds.add(id);
            parsedTimes.add(parseAndValidateTastedAt(item.tastedAt(), now));
        }

        // 2. Verify ALL products exist and are active before mutating anything (atomic all-or-nothing)
        List<String> activeIds = jdbcClient.sql("""
                SELECT id FROM products WHERE id IN (:ids) AND is_active = true
                """)
                .param("ids", orderedIds)
                .query(String.class)
                .list();
        if (activeIds.size() != orderedIds.size()) {
            throw new ApiException(ErrorCode.PRODUCT_NOT_FOUND);
        }

        // 3. Single bulk UPSERT via PostgreSQL unnest (1 round-trip, preserves is_favorite)
        String[] idArray = orderedIds.toArray(String[]::new);
        Timestamp[] tsArray = parsedTimes.stream()
                .map(odt -> Timestamp.from(odt.toInstant()))
                .toArray(Timestamp[]::new);
        jdbcClient.sql("""
                INSERT INTO user_products (user_id, product_id, is_favorite, tasted_at, created_at, updated_at)
                SELECT :userId, u.product_id, false, u.tasted_at, :now, :now
                FROM unnest(:productIds::text[], :tastedAts::timestamptz[]) AS u(product_id, tasted_at)
                ON CONFLICT (user_id, product_id) DO UPDATE
                SET tasted_at = EXCLUDED.tasted_at, updated_at = :now
                """)
                .param("userId", userId)
                .param("productIds", idArray)
                .param("tastedAts", tsArray)
                .param("now", now)
                .update();

        List<PersonalDtos.CollectionStateOut> fetched = jdbcClient.sql("""
                SELECT product_id, is_favorite, tasted_at, updated_at
                FROM user_products
                WHERE user_id = :userId AND product_id IN (:ids)
                """)
                .param("userId", userId)
                .param("ids", orderedIds)
                .query((rs, rowNum) -> {
                    OffsetDateTime tastedAt = rs.getObject("tasted_at", OffsetDateTime.class);
                    return new PersonalDtos.CollectionStateOut(
                            rs.getString("product_id"),
                            rs.getBoolean("is_favorite"),
                            tastedAt != null,
                            tastedAt,
                            rs.getObject("updated_at", OffsetDateTime.class)
                    );
                })
                .list();

        Map<String, PersonalDtos.CollectionStateOut> byId = new HashMap<>();
        for (PersonalDtos.CollectionStateOut state : fetched) {
            byId.put(state.productId(), state);
        }
        List<PersonalDtos.CollectionStateOut> orderedResult = orderedIds.stream()
                .map(byId::get)
                .toList();
        return new PersonalDtos.TastedBatchOut(orderedResult);
    }

    private void requireActiveProduct(String productId) {
        Boolean active = jdbcClient.sql("SELECT is_active FROM products WHERE id = :id")
                .param("id", productId)
                .query(Boolean.class)
                .optional()
                .orElse(null);
        if (!Boolean.TRUE.equals(active)) {
            throw new ApiException(ErrorCode.PRODUCT_NOT_FOUND);
        }
    }

    private OffsetDateTime parseAndValidateTastedAt(String raw, OffsetDateTime now) {
        if (raw == null) {
            return now;
        }
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, List.of(
                    new ErrorResponse.ErrorField(List.of("body", "tasted_at"), "datetime_parsing")
            ));
        }
        OffsetDateTime parsed;
        try {
            var temporal = AWARE_DATETIME_FORMATTER.parse(trimmed);
            if (!temporal.isSupported(ChronoField.OFFSET_SECONDS)) {
                throw new ApiException(ErrorCode.TASTED_AT_TIMEZONE_REQUIRED);
            }
            parsed = OffsetDateTime.from(temporal);
        } catch (ApiException ex) {
            throw ex;
        } catch (DateTimeParseException ex) {
            try {
                LocalDateTime.parse(trimmed, NAIVE_DATETIME_FORMATTER);
                throw new ApiException(ErrorCode.TASTED_AT_TIMEZONE_REQUIRED);
            } catch (DateTimeParseException ignored) {
                throw new ApiException(ErrorCode.VALIDATION_ERROR, List.of(
                        new ErrorResponse.ErrorField(List.of("body", "tasted_at"), "datetime_parsing")
                ));
            }
        }
        if (parsed.isAfter(now.plus(FUTURE_SKEW))) {
            throw new ApiException(ErrorCode.TASTED_AT_IN_FUTURE);
        }
        return parsed.withOffsetSameInstant(ZoneOffset.UTC);
    }

    private PersonalDtos.CollectionStateOut findStateOrEmpty(String userId, String productId) {
        PersonalDtos.CollectionStateOut row = findStateRow(userId, productId);
        return row != null ? row : emptyState(productId);
    }

    private PersonalDtos.CollectionStateOut findStateRow(String userId, String productId) {
        return findStateRow(userId, productId, false);
    }

    private PersonalDtos.CollectionStateOut findStateRowForUpdate(String userId, String productId) {
        return findStateRow(userId, productId, true);
    }

    private PersonalDtos.CollectionStateOut findStateRow(String userId, String productId, boolean forUpdate) {
        String sql = """
                SELECT product_id, is_favorite, tasted_at, updated_at
                FROM user_products
                WHERE user_id = :userId AND product_id = :productId
                """ + (forUpdate ? " FOR UPDATE" : "");
        return jdbcClient.sql(sql)
                .param("userId", userId)
                .param("productId", productId)
                .query((rs, rowNum) -> {
                    OffsetDateTime tastedAt = rs.getObject("tasted_at", OffsetDateTime.class);
                    return new PersonalDtos.CollectionStateOut(
                            rs.getString("product_id"),
                            rs.getBoolean("is_favorite"),
                            tastedAt != null,
                            tastedAt,
                            rs.getObject("updated_at", OffsetDateTime.class)
                    );
                })
                .optional()
                .orElse(null);
    }

    private static PersonalDtos.CollectionStateOut emptyState(String productId) {
        return new PersonalDtos.CollectionStateOut(productId, false, false, null, null);
    }

    private static OffsetDateTime nowUtc() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }

    private static String nullToEmpty(String s) {
        return s != null ? s : "";
    }

    private record SummaryTotals(long tastedCount, long favoriteCount, Double averageAbv) {
    }
}
