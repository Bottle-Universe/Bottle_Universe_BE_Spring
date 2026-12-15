package app.bottleuniverse.lookup;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.infra.ai.PythonAiGateway;
import app.bottleuniverse.recommend.RecommendEngine;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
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
 * 전역 {@code product_term_stats} DF/IDF + {@link LookupMatcher} + 사전 계산된 {@code product_flavors} 3D 좌표).
 *
 * <p>외부 AI 웹 보강({@code enrichProduct})은 DB 트랜잭션 밖에서 Resilience4j 보호 하에 실행하며,
 * 저장 시 {@code REFRESH MATERIALIZED VIEW CONCURRENTLY}를 비동기 디바운스로 예약해 읽기 블로킹을 제거한다.</p>
 */
@Service
public class HybridLookupService {

    public static final double THETA_HIGH = 0.62;
    public static final double THETA_LOW = 0.38;
    public static final double CONF_MIN = 0.5;
    private static final Set<String> ALLOWED_CATEGORIES = Set.of("위스키", "와인", "맥주", "사케");
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final JdbcClient jdbcClient;
    private final ObjectMapper objectMapper;
    private final PythonAiGateway aiGateway;
    private final CatalogTermStatsRefresher termStatsRefresher;
    private final TransactionTemplate repeatableReadTx;
    private final TransactionTemplate writeTx;

    public HybridLookupService(
            JdbcClient jdbcClient,
            ObjectMapper objectMapper,
            PythonAiGateway aiGateway,
            CatalogTermStatsRefresher termStatsRefresher,
            PlatformTransactionManager transactionManager
    ) {
        this.jdbcClient = jdbcClient;
        this.objectMapper = objectMapper;
        this.aiGateway = aiGateway;
        this.termStatsRefresher = termStatsRefresher;

        this.repeatableReadTx = new TransactionTemplate(transactionManager);
        this.repeatableReadTx.setReadOnly(true);
        this.repeatableReadTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);

        this.writeTx = new TransactionTemplate(transactionManager);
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

        // Lock-free Resilience4j-guarded web enrichment fallback
        Optional<LookupModels.CatalogProductRecord> enriched = aiGateway.enrichProduct(ex);
        if (enriched.isPresent()) {
            LookupModels.CatalogProductRecord saved = saveWeb(enriched.get());
            if (saved != null) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("status", "ENRICHED");
                out.put("trust", "web_low");
                out.put("product", saved.toPublicRecord());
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

            List<LookupModels.CatalogProductRecord> fetched = jdbcClient.sql("""
                    SELECT p.id, p.name, p.brand, p.category, p.variety, p.abv,
                           p.country, p.region, p.description, p.attributes::text AS attributes_json, p.source,
                           pf.x, pf.y, pf.z, pf.scores::text AS pf_scores, pf.coverage AS pf_coverage
                    FROM products p
                    LEFT JOIN product_flavors pf ON pf.product_id = p.id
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

    public LookupModels.CatalogProductRecord saveWeb(LookupModels.CatalogProductRecord candidate) {
        if (candidate == null || candidate.name() == null || candidate.name().isBlank()
                || !ALLOWED_CATEGORIES.contains(candidate.category())) {
            return null;
        }
        Map<String, Object> attrs = candidate.attributes() != null ? candidate.attributes() : Map.of();
        String identity = String.join("|",
                TextNormalizer.normText(candidate.name()),
                TextNormalizer.normText(candidate.brand()),
                candidate.category(),
                String.valueOf(attrs.getOrDefault("age", "")),
                String.valueOf(attrs.getOrDefault("vintage", "")),
                TextNormalizer.normText(attrs.get("cask") != null ? String.valueOf(attrs.get("cask")) : ""),
                String.valueOf(candidate.abv()),
                candidate.country() != null ? candidate.country() : "",
                candidate.region() != null ? candidate.region() : ""
        );
        String webId = "web_" + sha256Hex(identity).substring(0, 16);

        LookupModels.CatalogProductRecord toSave = new LookupModels.CatalogProductRecord(
                webId, candidate.name(), candidate.brand(), candidate.category(), candidate.variety(),
                candidate.abv(), candidate.country(), candidate.region(), candidate.description(),
                attrs, "web", null
        );
        String docText = toSave.docText();
        String matchKey = toSave.matchKey();
        String[] docTokens = docText.isEmpty() ? new String[0] : docText.split(" ");
        Set<String> searchSet = new TreeSet<>();
        if (!docText.isEmpty()) {
            searchSet.addAll(List.of(docTokens));
        }
        if (!matchKey.isEmpty()) {
            searchSet.addAll(List.of(matchKey.split(" ")));
        }
        String[] searchTokens = searchSet.toArray(String[]::new);
        String searchText = String.join(" ", searchTokens);
        String attrsJson = toJson(attrs);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

        writeTx.executeWithoutResult(status -> jdbcClient.sql("""
                INSERT INTO products
                    (id, name, brand, category, variety, abv, country, region, description,
                     attributes, source, is_active, search_text, doc_tokens, search_tokens, created_at, updated_at)
                VALUES
                    (:id, :name, :brand, :category, :variety, :abv, :country, :region, :description,
                     :attrs::jsonb, 'web', true, :searchText, :docTokens::text[], :searchTokens::text[], :now, :now)
                ON CONFLICT (id) DO NOTHING
                """)
                .param("id", webId)
                .param("name", toSave.name())
                .param("brand", toSave.brand() != null ? toSave.brand() : "")
                .param("category", toSave.category())
                .param("variety", toSave.variety() != null ? toSave.variety() : "")
                .param("abv", toSave.abv())
                .param("country", toSave.country() != null ? toSave.country() : "")
                .param("region", toSave.region() != null ? toSave.region() : "")
                .param("description", toSave.description() != null ? toSave.description() : "")
                .param("attrs", attrsJson)
                .param("searchText", searchText)
                .param("docTokens", docTokens)
                .param("searchTokens", searchTokens)
                .param("now", now)
                .update());

        // Non-blocking async debounced CONCURRENTLY refresh (never blocks reads)
        termStatsRefresher.scheduleRefresh();
        return toSave;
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

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception ex) {
            return "{}";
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
