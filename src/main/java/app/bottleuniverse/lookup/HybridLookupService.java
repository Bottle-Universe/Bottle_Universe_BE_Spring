package app.bottleuniverse.lookup;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.infra.ai.PythonAiGateway;
import app.bottleuniverse.recommend.RecommendEngine;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * 16.8만 건 하이브리드 라벨 검색·매칭 서비스 (PostgreSQL GIN FTS + {@code search_tokens &&} +
 * 전역 {@code product_term_stats} DF/IDF + {@link LookupMatcher} + 활성 {@code flavor_models} 기준
 * 사전 계산 {@code product_flavors} 3D 좌표 조인).
 *
 * <p>웹 보완({@code ENRICHED}) 결과는 요청한 사용자에게만 일회성({@code user:web_*}, {@code persisted=false})으로
 * 반환하며 공용 카탈로그({@code products}, {@code product_sources}, {@code product_term_stats})에 절대 저장하지 않는다.</p>
 */
@Service
public class HybridLookupService {

    private static final Logger log = LoggerFactory.getLogger(HybridLookupService.class);
    public static final double THETA_HIGH = 0.62;
    public static final double THETA_LOW = 0.38;
    public static final double CONF_MIN = 0.5;
    private static final Set<String> ALLOWED_CATEGORIES = Set.of("위스키", "와인", "맥주", "사케");
    private static final Set<String> ALLOWED_WEB_ATTRIBUTE_KEYS = Set.of(
            "producer", "age", "vintage", "abv", "price_usd", "rarity", "web_confidence"
    );
    private static final String PLACEHOLDER_UNKNOWN_NAME = "(미상)";
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final JdbcClient jdbcClient;
    private final ObjectMapper objectMapper;
    private final ObjectMapper canonicalMapper;
    private final PythonAiGateway aiGateway;
    private final TransactionTemplate repeatableReadTx;

    public HybridLookupService(
            JdbcClient jdbcClient,
            ObjectMapper objectMapper,
            PythonAiGateway aiGateway,
            PlatformTransactionManager transactionManager
    ) {
        this.jdbcClient = jdbcClient;
        this.objectMapper = objectMapper;
        this.canonicalMapper = objectMapper.copy()
                .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
        this.aiGateway = aiGateway;

        this.repeatableReadTx = new TransactionTemplate(transactionManager);
        this.repeatableReadTx.setReadOnly(true);
        this.repeatableReadTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    public long activeCatalogSize() {
        Long cnt = jdbcClient.sql("SELECT COUNT(*) FROM products WHERE is_active = true")
                .query(Long.class)
                .single();
        return cnt != null ? cnt : 0L;
    }

    public void requireCatalogReady() {
        if (activeCatalogSize() <= 0L) {
            throw new ApiException(ErrorCode.CATALOG_UNAVAILABLE);
        }
    }

    public Map<String, Object> lookup(LookupModels.LabelExtraction ex) {
        requireCatalogReady();
        return lookupCatalogChecked(ex);
    }

    public Map<String, Object> lookupCatalogChecked(LookupModels.LabelExtraction ex) {
        List<LookupModels.RankedCandidate> ranked = rank(ex);
        LookupModels.RankedCandidate top = ranked.isEmpty() ? null : ranked.get(0);
        double topScore = top != null ? top.score() : 0.0;

        if (top != null && topScore >= THETA_HIGH) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "HIT");
            out.put("score", RecommendEngine.roundHalfEven(topScore, 3));
            out.put("why", top.why());
            out.put("product", top.product().toPublicRecord());
            return out;
        }
        if (top != null && topScore >= THETA_LOW) {
            List<Map<String, Object>> candidates = ranked.stream()
                    .limit(3)
                    .map(c -> {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("score", RecommendEngine.roundHalfEven(c.score(), 3));
                        item.put("product", c.product().toPublicRecord());
                        return item;
                    })
                    .toList();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "AMBIGUOUS");
            out.put("candidates", candidates);
            return out;
        }

        if (ex.confidence() != null && ex.confidence() < CONF_MIN) {
            List<Map<String, Object>> candidates = ranked.stream()
                    .limit(3)
                    .map(c -> {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("score", RecommendEngine.roundHalfEven(c.score(), 3));
                        item.put("product", c.product().toPublicRecord());
                        return item;
                    })
                    .toList();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "LOW_CONFIDENCE");
            out.put("reason", "extraction_confidence_low");
            out.put("confidence", ex.confidence());
            out.put("hint", "라벨이 잘 안 읽혔어요. 더 선명하게 다시 촬영해 주세요.");
            out.put("candidates", candidates);
            return out;
        }

        // Lock-free Resilience4j-guarded web enrichment fallback.
        // Request-scoped only: NEVER persisted to shared catalog tables (products, product_sources, product_term_stats).
        Optional<LookupModels.CatalogProductRecord> enriched = aiGateway.enrichProduct(ex);
        if (enriched.isPresent()) {
            LookupModels.CatalogProductRecord ephemeral = buildEphemeralWebProduct(enriched.get());
            if (ephemeral != null) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("status", "ENRICHED");
                out.put("trust", "web_low");
                out.put("persisted", false);
                out.put("product", ephemeral.toPublicRecord());
                return out;
            }
        }

        Map<String, Object> miss = new LinkedHashMap<>();
        miss.put("status", "MISS");
        miss.put("top_local_score", RecommendEngine.roundHalfEven(topScore, 3));
        miss.put("web_result", null);
        return miss;
    }

    public List<LookupModels.RankedCandidate> rank(LookupModels.LabelExtraction ex) {
        Set<String> termSet = new TreeSet<>();
        String qk = ex.queryKey();
        if (!qk.isEmpty()) {
            termSet.addAll(List.of(qk.split(" ")));
        }
        String qd = ex.queryDoc();
        if (!qd.isEmpty()) {
            termSet.addAll(List.of(qd.split(" ")));
        }
        if (termSet.isEmpty()) {
            return List.of();
        }

        return repeatableReadTx.execute(status -> {
            List<String> terms = new ArrayList<>(termSet);
            Map<String, Long> queryDf = fetchDocumentFrequencies(terms);
            List<String> filteredTerms = terms.stream()
                    .filter(t -> queryDf.getOrDefault(t, 0L) <= LookupMatcher.DEFAULT_MAX_DF)
                    .toList();
            if (filteredTerms.isEmpty()) {
                return List.of();
            }

            String tsQuery = filteredTerms.stream()
                    .map(t -> "'" + t.replace("'", "''") + "'")
                    .collect(Collectors.joining(" | "));
            String[] termArray = filteredTerms.toArray(String[]::new);

            List<String> ids = jdbcClient.sql("""
                    SELECT id
                    FROM products
                    WHERE is_active = true
                      AND (search_doc @@ to_tsquery('simple', :query) OR search_tokens && :terms::text[])
                      AND (:category::text IS NULL OR category = :category::text)
                    ORDER BY (
                        SELECT COUNT(*)
                        FROM unnest(:terms::text[]) AS q(token)
                        WHERE q.token = ANY(products.search_tokens)
                    ) DESC, id ASC
                    LIMIT :limit
                    """)
                    .param("query", tsQuery)
                    .param("terms", termArray)
                    .param("category", (ex.category() != null && !ex.category().isBlank()) ? ex.category() : null)
                    .param("limit", LookupMatcher.DEFAULT_CAND_LIMIT)
                    .query(String.class)
                    .list();

            if (ids.isEmpty()) {
                return List.of();
            }

            // Filter product_flavors strictly by currently active flavor_models version
            List<LookupModels.CatalogProductRecord> fetched = jdbcClient.sql("""
                    SELECT p.id, p.name, p.brand, p.category, p.variety, p.abv,
                           p.country, p.region, p.description, p.attributes::text AS attributes_json, p.source,
                           pf.x, pf.y, pf.z, pf.scores::text AS pf_scores, pf.coverage AS pf_coverage
                    FROM products p
                    LEFT JOIN product_flavors pf
                      ON pf.product_id = p.id
                     AND pf.model_version = (SELECT version FROM flavor_models WHERE is_active = true LIMIT 1)
                    WHERE p.id IN (:ids)
                    """)
                    .param("ids", ids)
                    .query((rs, rowNum) -> mapProductRow(rs))
                    .list();

            Map<String, LookupModels.CatalogProductRecord> byId = new HashMap<>(fetched.size() * 2);
            for (LookupModels.CatalogProductRecord p : fetched) {
                byId.put(p.id(), p);
            }
            List<LookupModels.CatalogProductRecord> orderedProducts = new ArrayList<>(ids.size());
            Set<String> neededTokens = new TreeSet<>();
            if (!qd.isEmpty()) {
                neededTokens.addAll(List.of(qd.split(" ")));
            }
            for (String id : ids) {
                LookupModels.CatalogProductRecord p = byId.get(id);
                if (p != null) {
                    orderedProducts.add(p);
                    String docText = p.docText();
                    if (!docText.isEmpty()) {
                        neededTokens.addAll(List.of(docText.split(" ")));
                    }
                }
            }

            Map<String, Long> frequencies = neededTokens.isEmpty()
                    ? Map.of()
                    : fetchDocumentFrequencies(new ArrayList<>(neededTokens));
            Long corpusSize = jdbcClient.sql("SELECT corpus_size FROM product_term_stats WHERE token = ''")
                    .query(Long.class)
                    .optional()
                    .orElse(null);

            LookupMatcher matcher = new LookupMatcher(orderedProducts, corpusSize, frequencies);
            return matcher.rank(ex);
        });
    }

    /**
     * 웹 보완 후보를 검증·정규화해 요청자 전용 일회성 레코드({@code user:web_*})로 구성한다.
     * 공용 카탈로그 테이블({@code products}, {@code product_sources}, {@code product_term_stats})에는
     * 어떤 행도 쓰지 않으며, 검증 실패 시 {@code null}을 반환해 호출부가 {@code MISS}로 처리하도록 한다.
     */
    public LookupModels.CatalogProductRecord buildEphemeralWebProduct(LookupModels.CatalogProductRecord candidate) {
        if (candidate == null || candidate.name() == null) {
            return null;
        }
        String name = candidate.name().strip();
        if (name.isEmpty() || PLACEHOLDER_UNKNOWN_NAME.equals(name)
                || !ALLOWED_CATEGORIES.contains(candidate.category())) {
            return null;
        }
        Map<String, Object> attrs = sanitizeWebAttributes(candidate.attributes());

        BigDecimal validAbv;
        try {
            validAbv = validateBoundedNumber(candidate.abv(), 2, new BigDecimal("100"));
            validateBoundedNumber(attrs.get("web_confidence"), 4, BigDecimal.ONE);
        } catch (IllegalArgumentException ex) {
            log.debug("Rejected invalid web-enriched numeric field: {}", ex.getMessage());
            return null;
        }

        String brand = nullToEmpty(candidate.brand()).strip();
        String category = candidate.category();
        String variety = nullToEmpty(candidate.variety()).strip();
        String country = nullToEmpty(candidate.country()).strip();
        String region = nullToEmpty(candidate.region()).strip();
        String description = nullToEmpty(candidate.description()).strip();

        try {
            String attrsJson = canonicalMapper.writeValueAsString(attrs);
            if (containsNul(name) || containsNul(brand) || containsNul(variety)
                    || containsNul(country) || containsNul(region) || containsNul(description)
                    || attrsJson.contains("\\u0000") || containsNul(attrsJson)) {
                return null;
            }
        } catch (Exception ex) {
            log.debug("Rejected unserializable web product candidate: {}", ex.getMessage());
            return null;
        }

        Double normalizedAbv = validAbv != null ? validAbv.doubleValue() : null;
        String ephemeralId = "user:" + computeWebProductId(name, brand, category, attrs, normalizedAbv, country, region);
        return new LookupModels.CatalogProductRecord(
                ephemeralId,
                name,
                brand,
                category,
                variety,
                normalizedAbv,
                country,
                region,
                description,
                attrs,
                "web",
                null
        );
    }

    /**
     * Python {@code 'web_' + digest(identity)} 64자리 SHA-256 ID와 바이트 단위로 동일한 ID 생성기.
     */
    public String computeWebProductId(
            String name,
            String brand,
            String category,
            Map<String, Object> attrs,
            Double abv,
            String country,
            String region
    ) {
        List<String> identity = List.of(
                TextNormalizer.normText(name),
                TextNormalizer.normText(brand),
                nullToEmpty(category),
                pythonTruthyStr(attrs != null ? attrs.get("age") : null),
                pythonTruthyStr(attrs != null ? attrs.get("vintage") : null),
                TextNormalizer.normText(attrs != null && attrs.get("cask") != null ? String.valueOf(attrs.get("cask")) : null),
                abv == null ? "None" : String.valueOf(abv),
                nullToEmpty(country),
                nullToEmpty(region)
        );
        try {
            String compactJson = canonicalMapper.writeValueAsString(identity);
            return "web_" + sha256Hex(compactJson);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to compute web product id", ex);
        }
    }

    private static String pythonTruthyStr(Object val) {
        if (val == null) {
            return "";
        }
        if (val instanceof Number n && n.doubleValue() == 0.0) {
            return "";
        }
        String s = String.valueOf(val);
        return s.isEmpty() ? "" : s;
    }

    private static BigDecimal validateBoundedNumber(Object raw, int maxScale, BigDecimal maxValue) {
        if (raw == null) {
            return null;
        }
        String text = String.valueOf(raw).strip();
        if (text.isEmpty()) {
            return null;
        }
        BigDecimal bd;
        try {
            bd = new BigDecimal(text);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("invalid_number");
        }
        if (bd.compareTo(BigDecimal.ZERO) < 0 || bd.compareTo(maxValue) > 0) {
            throw new IllegalArgumentException("out_of_range");
        }
        BigDecimal stripped = bd.stripTrailingZeros();
        if (stripped.scale() > maxScale) {
            throw new IllegalArgumentException("precision_exceeded");
        }
        return bd;
    }

    private static Map<String, Object> sanitizeWebAttributes(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> filtered = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            String key = entry.getKey();
            if (key != null && ALLOWED_WEB_ATTRIBUTE_KEYS.contains(key)) {
                Object val = entry.getValue();
                if (val instanceof String s) {
                    String trimmed = s.strip();
                    filtered.put(key, trimmed.isEmpty() ? null : trimmed);
                } else {
                    filtered.put(key, val);
                }
            }
        }
        return filtered;
    }

    private static boolean containsNul(String s) {
        return s != null && s.indexOf('\0') >= 0;
    }

    private Map<String, Long> fetchDocumentFrequencies(List<String> tokens) {
        if (tokens.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> out = new HashMap<>(tokens.size() * 2);
        jdbcClient.sql("""
                SELECT token, document_frequency
                FROM product_term_stats
                WHERE token = ANY(:terms::text[])
                """)
                .param("terms", tokens.toArray(String[]::new))
                .query((rs, rowNum) -> {
                    out.put(rs.getString("token"), rs.getLong("document_frequency"));
                    return null;
                })
                .list();
        return out;
    }

    private LookupModels.CatalogProductRecord mapProductRow(ResultSet rs) throws SQLException {
        BigDecimal abv = rs.getBigDecimal("abv");
        LookupModels.PrecomputedFlavor pf = null;
        Double x = rs.getObject("x", Double.class);
        if (x != null) {
            double y = rs.getDouble("y");
            double z = rs.getDouble("z");
            Map<String, Object> scores = parseObject(rs.getString("pf_scores"));
            BigDecimal cov = rs.getBigDecimal("pf_coverage");
            Map<String, Object> flavorPub = new LinkedHashMap<>();
            flavorPub.put("scores", scores);
            flavorPub.put("coverage", cov != null ? cov.doubleValue() : 0.0);
            flavorPub.put("source", "precomputed");
            pf = new LookupModels.PrecomputedFlavor(x, y, z, flavorPub);
        }
        return new LookupModels.CatalogProductRecord(
                rs.getString("id"),
                rs.getString("name"),
                nullToEmpty(rs.getString("brand")),
                rs.getString("category"),
                nullToEmpty(rs.getString("variety")),
                abv != null ? abv.doubleValue() : null,
                nullToEmpty(rs.getString("country")),
                nullToEmpty(rs.getString("region")),
                nullToEmpty(rs.getString("description")),
                parseObject(rs.getString("attributes_json")),
                nullToEmpty(rs.getString("source")),
                pf
        );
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

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String nullToEmpty(String s) {
        return s != null ? s : "";
    }
}
