package app.bottleuniverse.personal;

import app.bottleuniverse.catalog.ProductImageProxyService;
import app.bottleuniverse.common.cursor.CursorCodec;
import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class ScanHistoryService {

    private static final Logger log = LoggerFactory.getLogger(ScanHistoryService.class);
    private static final int MAX_SCAN_CANDIDATES = 10;
    private static final Set<String> SCAN_STATUSES = Set.of("HIT", "AMBIGUOUS", "LOW_CONFIDENCE", "ENRICHED", "MISS");
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<Map<String, Object>>> LIST_TYPE = new TypeReference<>() {};

    private final JdbcClient jdbcClient;
    private final CursorCodec cursorCodec;
    private final ObjectMapper objectMapper;
    private final ProductImageProxyService imageProxyService;
    private final TransactionTemplate requiresNewTx;

    public ScanHistoryService(
            JdbcClient jdbcClient,
            CursorCodec cursorCodec,
            ObjectMapper objectMapper,
            ProductImageProxyService imageProxyService,
            PlatformTransactionManager transactionManager
    ) {
        this.jdbcClient = jdbcClient;
        this.cursorCodec = cursorCodec;
        this.objectMapper = objectMapper;
        this.imageProxyService = imageProxyService;
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public PersonalDtos.ScanPageOut listScans(String userId, int limit, String cursor) {
        StringBuilder sql = new StringBuilder("""
                SELECT s.id, s.result_status, s.matched_product_id,
                       s.extraction::text AS extraction_json, s.candidates::text AS candidates_json,
                       s.match_score, s.extraction_confidence, s.created_at,
                       p.name, p.name_ko, p.name_en, p.brand, p.category, p.country, p.region, p.abv, p.image_url, p.is_active
                FROM scan_histories s
                LEFT JOIN products p ON p.id = s.matched_product_id
                WHERE s.user_id = :userId
                """);

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("userId", userId);

        if (cursor != null && !cursor.isBlank()) {
            CursorCodec.TimestampUuidCursor decoded = cursorCodec.decodeTimestampUuid(cursor);
            sql.append(" AND (s.created_at, s.id) < (:cursorAt, :cursorId)");
            params.put("cursorAt", decoded.timestamp());
            params.put("cursorId", decoded.id());
        }

        sql.append(" ORDER BY s.created_at DESC, s.id DESC LIMIT :limitPlusOne");
        params.put("limitPlusOne", limit + 1);

        var spec = jdbcClient.sql(sql.toString());
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            spec = spec.param(entry.getKey(), entry.getValue());
        }

        List<PersonalDtos.ScanOut> rows = spec.query((rs, rowNum) -> {
            String matchedId = rs.getString("matched_product_id");
            PersonalDtos.PersonalProductOut product = null;
            if (matchedId != null && rs.getString("name") != null) {
                BigDecimal abv = rs.getBigDecimal("abv");
                String imageUrl = rs.getString("image_url");
                product = new PersonalDtos.PersonalProductOut(
                        matchedId,
                        rs.getString("name"),
                        rs.getString("name_ko"),
                        rs.getString("name_en"),
                        nullToEmpty(rs.getString("brand")),
                        rs.getString("category"),
                        nullToEmpty(rs.getString("country")),
                        nullToEmpty(rs.getString("region")),
                        abv != null ? abv.doubleValue() : null,
                        imageUrl,
                        imageProxyService.proxyPath(matchedId, imageUrl),
                        rs.getBoolean("is_active")
                );
            }
            BigDecimal matchScore = rs.getBigDecimal("match_score");
            BigDecimal confidence = rs.getBigDecimal("extraction_confidence");
            return new PersonalDtos.ScanOut(
                    rs.getObject("id", UUID.class),
                    rs.getString("result_status"),
                    product,
                    parseObject(rs.getString("extraction_json")),
                    parseCandidates(rs.getString("candidates_json")),
                    matchScore != null ? matchScore.doubleValue() : null,
                    confidence != null ? confidence.doubleValue() : null,
                    rs.getObject("created_at", OffsetDateTime.class)
            );
        }).list();

        String nextCursor = null;
        if (rows.size() > limit) {
            rows = rows.subList(0, limit);
            PersonalDtos.ScanOut last = rows.get(rows.size() - 1);
            nextCursor = cursorCodec.encodeTimestampUuid(last.createdAt(), last.id());
        }
        return new PersonalDtos.ScanPageOut(rows, nextCursor);
    }

    @Transactional
    public void deleteScan(String userId, UUID scanId) {
        int deleted = jdbcClient.sql("DELETE FROM scan_histories WHERE id = :id AND user_id = :userId")
                .param("id", scanId)
                .param("userId", userId)
                .update();
        if (deleted == 0) {
            throw new ApiException(ErrorCode.SCAN_NOT_FOUND);
        }
    }

    /**
     * 로그인 회원의 {@code /scan}, {@code /scan_base64} 결과를 독립 트랜잭션({@code REQUIRES_NEW})으로 저장한다.
     * 익명이면 null을 반환하며, FK/CHECK 등 DB 예외가 발생해도 내부 트랜잭션만 안전하게 롤백되어
     * 바깥 요청(/scan 응답)을 절대 500으로 깨뜨리지 않는다.
     */
    @SuppressWarnings("unchecked")
    public UUID recordScanSafely(String userId, Map<String, Object> extraction, Map<String, Object> result) {
        if (userId == null || result == null) {
            return null;
        }
        try {
            return requiresNewTx.execute(txStatus -> {
                String status = result.get("status") instanceof String s ? s : null;
                if (status == null || !SCAN_STATUSES.contains(status)) {
                    return null;
                }
                String matchedProductId = null;
                List<Map<String, Object>> candidates = new ArrayList<>();
                Object rawScore = null;

                if ("HIT".equals(status)) {
                    Map<String, Object> cand = extractCandidate(Map.of(
                            "product", result.get("product") != null ? result.get("product") : Map.of(),
                            "score", result.get("score") != null ? result.get("score") : ""
                    ));
                    if (cand != null) {
                        candidates.add(cand);
                        matchedProductId = (String) cand.get("product_id");
                    }
                    rawScore = result.get("score");
                } else if ("ENRICHED".equals(status)) {
                    // Web-enriched results are request-scoped only (not persisted in shared products table).
                    rawScore = result.get("score");
                } else if ("MISS".equals(status)) {
                    rawScore = result.get("top_local_score");
                } else {
                    if (result.get("candidates") instanceof List<?> rawList) {
                        for (Object item : rawList) {
                            if (candidates.size() >= MAX_SCAN_CANDIDATES) {
                                break;
                            }
                            if (item instanceof Map<?, ?> m) {
                                Map<String, Object> cand = extractCandidate((Map<String, Object>) m);
                                if (cand != null) {
                                    candidates.add(cand);
                                }
                            }
                        }
                    }
                    if (!candidates.isEmpty()) {
                        rawScore = candidates.get(0).get("score");
                    }
                }

                if (matchedProductId != null) {
                    Boolean exists = jdbcClient.sql("SELECT EXISTS(SELECT 1 FROM products WHERE id = :id)")
                            .param("id", matchedProductId)
                            .query(Boolean.class)
                            .single();
                    if (!Boolean.TRUE.equals(exists)) {
                        matchedProductId = null;
                    }
                }

                Map<String, Object> cleanedExtraction = new LinkedHashMap<>();
                Object rawConfidence = null;
                if (extraction != null) {
                    rawConfidence = extraction.get("confidence");
                    for (Map.Entry<String, Object> e : extraction.entrySet()) {
                        if ("confidence".equals(e.getKey()) || e.getValue() == null || "".equals(e.getValue())) {
                            continue;
                        }
                        cleanedExtraction.put(e.getKey(), e.getValue());
                    }
                }

                UUID scanId = UUID.randomUUID();
                OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
                String extJson;
                String candJson;
                try {
                    extJson = objectMapper.writeValueAsString(cleanedExtraction);
                    candJson = objectMapper.writeValueAsString(candidates);
                } catch (Exception jsonEx) {
                    throw new IllegalStateException(jsonEx);
                }

                jdbcClient.sql("""
                        INSERT INTO scan_histories
                            (id, user_id, matched_product_id, result_status, extraction, candidates,
                             match_score, extraction_confidence, created_at)
                        VALUES
                            (:id, :userId, :matchedProductId, :status, :extraction::jsonb, :candidates::jsonb,
                             :matchScore, :confidence, :now)
                        """)
                        .param("id", scanId)
                        .param("userId", userId)
                        .param("matchedProductId", matchedProductId)
                        .param("status", status)
                        .param("extraction", extJson)
                        .param("candidates", candJson)
                        .param("matchScore", toBoundedDecimal(rawScore, 0.0, 999999.0))
                        .param("confidence", toBoundedDecimal(rawConfidence, 0.0, 1.0))
                        .param("now", now)
                        .update();
                return scanId;
            });
        } catch (Exception ex) {
            log.warn("Scan history could not be saved (rolled back safely): {}", ex.getMessage());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractCandidate(Map<String, Object> item) {
        if (!(item.get("product") instanceof Map<?, ?> prod)) {
            return null;
        }
        Object id = prod.get("id");
        if (id == null || String.valueOf(id).isBlank()) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("product_id", String.valueOf(id));
        Object score = item.get("score");
        out.put("score", score instanceof Number n ? n.doubleValue() : null);
        return out;
    }

    private static BigDecimal toBoundedDecimal(Object raw, double min, double max) {
        if (!(raw instanceof Number n)) {
            return null;
        }
        double d = n.doubleValue();
        if (!Double.isFinite(d) || d < min || d > max) {
            return null;
        }
        return BigDecimal.valueOf(d).setScale(4, RoundingMode.HALF_UP);
    }

    private Map<String, Object> parseObject(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, MAP_TYPE);
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private List<PersonalDtos.ScanCandidateOut> parseCandidates(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<Map<String, Object>> rawList = objectMapper.readValue(json, LIST_TYPE);
            return rawList.stream()
                    .map(entry -> {
                        String pid = entry.get("product_id") != null ? String.valueOf(entry.get("product_id")) : "";
                        Double score = entry.get("score") instanceof Number n ? n.doubleValue() : null;
                        return new PersonalDtos.ScanCandidateOut(pid, score);
                    })
                    .toList();
        } catch (Exception ex) {
            return List.of();
        }
    }

    private static String nullToEmpty(String s) {
        return s != null ? s : "";
    }
}
