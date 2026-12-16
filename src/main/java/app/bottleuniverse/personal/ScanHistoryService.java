package app.bottleuniverse.personal;

import app.bottleuniverse.catalog.ProductImageProxyService;
import app.bottleuniverse.common.cursor.CursorCodec;
import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class ScanHistoryService {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<Map<String, Object>>> LIST_TYPE = new TypeReference<>() {};

    private final JdbcClient jdbcClient;
    private final CursorCodec cursorCodec;
    private final ObjectMapper objectMapper;
    private final ProductImageProxyService imageProxyService;

    public ScanHistoryService(
            JdbcClient jdbcClient,
            CursorCodec cursorCodec,
            ObjectMapper objectMapper,
            ProductImageProxyService imageProxyService
    ) {
        this.jdbcClient = jdbcClient;
        this.cursorCodec = cursorCodec;
        this.objectMapper = objectMapper;
        this.imageProxyService = imageProxyService;
    }

    public PersonalDtos.ScanPageOut listScans(String userId, int limit, String cursor) {
        StringBuilder sql = new StringBuilder("""
                SELECT s.id, s.result_status, s.matched_product_id,
                       s.extraction::text AS extraction_json, s.candidates::text AS candidates_json,
                       s.match_score, s.extraction_confidence, s.created_at,
                       p.name, p.brand, p.category, p.country, p.region, p.abv, p.image_url, p.is_active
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
