package app.bottleuniverse.lookup;

import app.bottleuniverse.catalog.ProductNameSearch;
import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.infra.ai.AiUsageLimiter;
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
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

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
    /** 사용자가 후보 중에서 고르게 하려고 {@link #THETA_HIGH}보다 낮게 둔다. */
    private static final double DISPLAY_NAME_CANDIDATE_SCORE = 0.6;
    private static final int MAX_TYPED_WORDS = 15;
    /** 한글 라벨과 이 비율 이상 같은 이름만 후보로 보여 준다. */
    private static final double SIMILAR_NAME = 0.5;
    /** 회사 이름만 같은 상품을 거르려고 나머지 부분도 견준다. 짧은 이름은 한 글자만 틀려도 비율이 크게 떨어져 더 낮게 둔다. */
    private static final double SIMILAR_PRODUCT = 0.4;
    private static final Pattern DIGITS = Pattern.compile("[0-9]+");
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
    private final AiUsageLimiter usageLimiter;
    private final TransactionTemplate repeatableReadTx;

    public HybridLookupService(
            JdbcClient jdbcClient,
            ObjectMapper objectMapper,
            PythonAiGateway aiGateway,
            AiUsageLimiter usageLimiter,
            PlatformTransactionManager transactionManager
    ) {
        this.jdbcClient = jdbcClient;
        this.objectMapper = objectMapper;
        this.canonicalMapper = objectMapper.copy()
                .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
        this.aiGateway = aiGateway;
        this.usageLimiter = usageLimiter;

        this.repeatableReadTx = new TransactionTemplate(transactionManager);
        this.repeatableReadTx.setReadOnly(true);
        this.repeatableReadTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    public void requireCatalogReady() {
        boolean hasProducts = jdbcClient.sql("SELECT EXISTS (SELECT 1 FROM products WHERE is_active = true)")
                .query(Boolean.class)
                .single();
        if (!hasProducts) {
            throw new ApiException(ErrorCode.CATALOG_UNAVAILABLE);
        }
    }

    /**
     * 웹 검색은 비싸므로 사용자가 '웹에서 찾기'를 눌렀을 때({@code webSearch = true})만 한다.
     * 도감에서 비슷한 술을 보고도 누른 것이므로 도감은 다시 찾지 않는다.
     */
    public Map<String, Object> lookup(
            LookupModels.LabelExtraction ex, Boolean webSearch, AiUsageLimiter.Caller caller
    ) {
        requireCatalogReady();
        if (Boolean.TRUE.equals(webSearch)) {
            return searchWeb(ex, caller);
        }
        Map<String, Object> result = ex.isTypedSearch()
                ? toLookupResult(ex, withDisplayNameMatches(ex, rank(ex)))
                : lookupCatalogChecked(ex);
        // 1.2.0 빌드 13까지의 앱은 web_search를 보내지 않는다. 버튼을 누르면 라벨에서 읽은 값이 오고,
        // 이름 하나만 온 것은 입력하는 동안 저절로 나간 검색이다.
        boolean pressedInOldApp = webSearch == null && !ex.isTypedSearch();
        return pressedInOldApp && "MISS".equals(result.get("status")) ? searchWeb(ex, caller) : result;
    }

    /** 라벨을 읽은 결과로 도감에서 찾는다. 라벨에 한글이 있을 때만 상품의 한글 이름과도 비교한다. */
    public Map<String, Object> lookupCatalogChecked(LookupModels.LabelExtraction ex) {
        return toLookupResult(ex, withKoreanLabelMatches(ex, rank(ex)));
    }

    private static Map<String, Object> toLookupResult(
            LookupModels.LabelExtraction ex, List<LookupModels.RankedCandidate> ranked
    ) {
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

        Map<String, Object> miss = new LinkedHashMap<>();
        miss.put("status", "MISS");
        miss.put("top_local_score", RecommendEngine.roundHalfEven(topScore, 3));
        miss.put("web_result", null);
        return miss;
    }

    /** 찾은 술은 요청한 사용자에게만 돌려주고 공용 카탈로그에는 저장하지 않는다. */
    private Map<String, Object> searchWeb(LookupModels.LabelExtraction ex, AiUsageLimiter.Caller caller) {
        AiUsageLimiter.Decision decision = usageLimiter.use(AiUsageLimiter.Feature.WEB_SEARCH, caller);
        if (!decision.allowed()) {
            return webMiss(decision.outcome() == AiUsageLimiter.Outcome.LOGIN_REQUIRED
                    ? "login_required" : "monthly_limit");
        }
        Optional<LookupModels.CatalogProductRecord> found;
        try {
            found = aiGateway.enrichProduct(ex);
        } catch (PythonAiGateway.WebSearchFailedException failed) {
            if (!failed.mayHaveCost()) {
                usageLimiter.giveBack(decision);
            }
            return webMiss("unavailable");
        }
        LookupModels.CatalogProductRecord ephemeral = found.map(this::buildEphemeralWebProduct).orElse(null);
        if (ephemeral == null) {
            return webMiss(null);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ENRICHED");
        out.put("trust", "web_low");
        out.put("persisted", false);
        out.put("product", ephemeral.toPublicRecord());
        return out;
    }

    /** @param skipped 웹에서 찾아보지 못한 이유. 찾아봤지만 없으면 {@code null}이며, 앱은 둘을 다르게 안내한다. */
    private static Map<String, Object> webMiss(String skipped) {
        Map<String, Object> miss = new LinkedHashMap<>();
        miss.put("status", "MISS");
        miss.put("web_result", null);
        if (skipped != null) {
            miss.put("web_skipped", skipped);
        }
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
            CandidateTerms candidateTerms = CandidateTerms.of(terms, queryDf);
            if (candidateTerms.isEmpty()) {
                return List.of();
            }

            // 흔한 단어로 된 이름은 설명에 그 단어가 든 상품에 밀려, 그대로 적어도 후보에 들지 못할 때가 있다. (예: Big Juicy)
            List<String> ids = jdbcClient.sql("""
                    SELECT id
                    FROM (
                        SELECT id, (
                                   SELECT COUNT(*)
                                   FROM unnest(:terms::text[]) AS q(token)
                                   WHERE q.token = ANY(products.search_tokens)
                               ) AS matched
                        FROM products
                        WHERE is_active = true
                          AND (search_doc @@ to_tsquery('simple', :query) OR search_tokens && :anyOf::text[])
                          AND (:category::text IS NULL OR category = :category::text)
                        ORDER BY lower(name) = lower(:typed::text) DESC, matched DESC, id ASC
                        LIMIT :limit
                    ) AS candidates
                    ORDER BY matched DESC, id ASC
                    """)
                    .param("query", candidateTerms.tsQuery())
                    .param("anyOf", candidateTerms.anyOf().toArray(String[]::new))
                    .param("terms", candidateTerms.all().toArray(String[]::new))
                    .param("category", (ex.category() != null && !ex.category().isBlank()) ? ex.category() : null)
                    .param("typed", ex.isTypedSearch() ? ex.producer().strip() : null)
                    .param("limit", LookupMatcher.DEFAULT_CAND_LIMIT)
                    .query(String.class)
                    .list();

            if (ids.isEmpty()) {
                return List.of();
            }

            Map<String, LookupModels.CatalogProductRecord> byId = fetchProducts(ids);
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
            return mergeLinkedDuplicates(matcher.rank(ex));
        });
    }

    /** 출처만 다른 같은 상품({@code product_groups})은 하나만 남긴다. */
    private List<LookupModels.RankedCandidate> mergeLinkedDuplicates(List<LookupModels.RankedCandidate> ranked) {
        Map<String, LookupModels.CatalogProductRecord> byId = new HashMap<>();
        ranked.forEach(candidate -> byId.put(candidate.product().id(), candidate.product()));
        Map<String, String> keptIds = findKeptIds(ranked.stream().map(candidate -> candidate.product().id()).toList());
        List<String> notRanked = keptIds.values().stream().filter(id -> !byId.containsKey(id)).toList();
        if (!notRanked.isEmpty()) {
            byId.putAll(fetchProducts(notRanked));
        }
        return distinctBy(ranked.stream().map(candidate -> {
            String id = candidate.product().id();
            return new LookupModels.RankedCandidate(
                    byId.get(keptIds.getOrDefault(id, id)), candidate.score(), candidate.why());
        }), candidate -> candidate.product().id());
    }

    /**
     * 같은 상품 묶음에서 대신 내보낼 상품. 묶음에서 먼저 등록한 상품을, 함께 등록했으면 {@code ids}에서 앞에 있는 상품을 고른다.
     *
     * <p>나중에 넣은 같은 상품이 이미 쓰던 ID를 밀어내면, 같은 병을 다시 찾았을 때 사용자의 기록이 둘로 나뉜다.
     * 추천에 쓰는 묶음의 대표({@code group_id})는 향미 평가가 많은 상품이라 이것과 다를 수 있다.</p>
     */
    private Map<String, String> findKeptIds(List<String> ids) {
        Map<String, String> keptIds = new HashMap<>();
        jdbcClient.sql("""
                SELECT DISTINCT ON (g.product_id) g.product_id, p.id AS kept_id
                FROM product_groups g
                JOIN product_groups linked ON linked.group_id = g.group_id
                JOIN products p ON p.id = linked.product_id
                WHERE g.product_id = ANY (:ids::text[]) AND p.is_active = true
                ORDER BY g.product_id, p.created_at, array_position(:ids::text[], p.id), p.id = g.group_id DESC, p.id
                """)
                .param("ids", ids.toArray(String[]::new))
                .query(rs -> {
                    keptIds.put(rs.getString("product_id"), rs.getString("kept_id"));
                });
        return keptIds;
    }

    /**
     * 사용자가 직접 입력한 검색어를 한글·영문 이름과도 비교한다. (예: 닷사이, 맥캘란 더블 캐스크)
     *
     * <p>원어 이름으로 찾은 상품은 달리 맞는 이름이 없을 때 확정한다. 일부만 적으면 여러 상품에 똑같이 맞을 수 있다.
     * (예: johnnie walker blue) 이름 전체를 적었으면 이름이 같지만 다른 상품({@link #hasDifferentProducts})이 있을 때만,
     * 와인·맥주처럼 이름을 아직 붙이지 않은 상품은 이름 전체가 맞는 상품이 따로 있을 때만 확정하지 않는다.
     * 한글·영문 이름으로 찾은 상품은 이름 전체가 같고 달리 맞는 상품이 없을 때만 확정한다.
     * 나머지는 입력을 더 많이 설명하는 쪽을 앞에 놓아 사용자가 고르게 한다.</p>
     */
    private List<LookupModels.RankedCandidate> withDisplayNameMatches(
            LookupModels.LabelExtraction ex,
            List<LookupModels.RankedCandidate> byScore
    ) {
        // 점수는 설명까지 비교해 매기므로, 이름을 그대로 적어도 빈티지나 등급이 다른 상품이 더 높을 수 있다.
        List<LookupModels.RankedCandidate> ranked = byScore.stream()
                .sorted(Comparator.comparing(candidate -> !isWholeName(candidate.product(), ex.producer())))
                .toList();
        LookupModels.CatalogProductRecord found = !ranked.isEmpty() && ranked.get(0).score() >= THETA_HIGH
                ? ranked.get(0).product()
                : null;
        List<String> words = ProductNameSearch.words(ex.producer());
        if (words.isEmpty() || words.size() > MAX_TYPED_WORDS) {
            return ranked;
        }
        List<DisplayNameMatch> containing = toMatches(
                findNamesContaining(words, List.of(String.join(" ", words)), null, false), found, ex.producer());
        if (found != null && isWholeName(found, ex.producer())) {
            List<LookupModels.RankedCandidate> sameNamed = distinctStrengths(mergeLinkedDuplicates(Stream.concat(
                            ranked.stream()
                                    .map(LookupModels.RankedCandidate::product)
                                    .filter(product -> isWholeName(product, ex.producer())),
                            containing.stream().filter(DisplayNameMatch::isWhole).map(DisplayNameMatch::product))
                    .map(HybridLookupService::displayNameCandidate)
                    .toList()));
            return hasDifferentProducts(sameNamed) ? sameNamed : ranked;
        }
        if (found != null && containing.stream()
                .filter(match -> !match.product().id().equals(found.id()))
                .noneMatch(match -> match.isWhole() || found.hasDisplayName())) {
            return ranked;
        }
        List<DisplayNameMatch> matches = containing.isEmpty()
                ? toMatches(findNamesStartingInput(words), found, ex.producer())
                : containing;
        if (matches.isEmpty()) {
            return ranked;
        }

        // 단어가 모두 맞는 이름을 찾았으면, 이름을 아직 붙이지 않은 상품 중 똑같이 모두 맞는 것만 함께 보여 준다.
        List<LookupModels.RankedCandidate> others = ranked.stream()
                .filter(candidate -> candidate.score() >= THETA_LOW)
                .filter(candidate -> containing.isEmpty() || (!candidate.product().hasDisplayName()
                        && typedShareIn(candidate.product(), ex.producer()) == 1))
                .toList();
        List<LookupModels.RankedCandidate> named = matches.stream()
                .map(match -> displayNameCandidate(match.product()))
                .toList();
        boolean namedFirst = others.isEmpty()
                || matches.get(0).typedShare() >= typedShareIn(others.get(0).product(), ex.producer());
        List<LookupModels.RankedCandidate> candidates = mergeLinkedDuplicates(Stream.concat(
                (namedFirst ? named : others).stream(),
                (namedFirst ? others : named).stream()).toList());
        if (candidates.size() == 1 && matches.get(0).isWhole()) {
            LookupModels.RankedCandidate only = candidates.get(0);
            return List.of(new LookupModels.RankedCandidate(only.product(), 1.0, only.why()));
        }
        return candidates;
    }

    /**
     * 한글이 적힌 라벨을 상품의 한글 이름과도 비교한다. (예: 오비맥주 / 카스 / 프레시)
     *
     * <p>이름 전체가 같은 상품이 하나면 확정한다. 나머지는 점수로 확정한 상품이 없을 때 후보로 보여 준다.</p>
     */
    private List<LookupModels.RankedCandidate> withKoreanLabelMatches(
            LookupModels.LabelExtraction ex,
            List<LookupModels.RankedCandidate> ranked
    ) {
        List<DisplayNameMatch> matches = KoreanLabelName.of(ex)
                .map(label -> toMatches(findKoreanLabelNames(label, ex.category()), null, label.name()))
                .orElse(List.of());
        List<LookupModels.RankedCandidate> whole = distinctStrengths(mergeLinkedDuplicates(matches.stream()
                .filter(DisplayNameMatch::isWhole)
                .map(match -> displayNameCandidate(match.product()))
                .toList()));
        // 이름은 같고 도수만 다른 상품은 라벨에 적힌 도수로 가린다.
        List<LookupModels.RankedCandidate> sameAbv = whole.stream()
                .filter(candidate -> ex.abv() != null && ex.abv().equals(candidate.product().abv()))
                .toList();
        if (sameAbv.size() == 1) {
            whole = sameAbv;
        }
        if (!whole.isEmpty() && !hasDifferentProducts(whole)) {
            LookupModels.RankedCandidate found = whole.get(0);
            return List.of(new LookupModels.RankedCandidate(found.product(), 1.0, found.why()));
        }
        boolean isFoundByScore = !ranked.isEmpty() && ranked.get(0).score() >= THETA_HIGH;
        if (matches.isEmpty() || (whole.isEmpty() && isFoundByScore)) {
            return ranked;
        }
        return mergeLinkedDuplicates(Stream.concat(
                whole.isEmpty() ? matches.stream().map(match -> displayNameCandidate(match.product())) : whole.stream(),
                ranked.stream().filter(candidate -> candidate.score() >= THETA_LOW)).toList());
    }

    private List<FoundName> findKoreanLabelNames(KoreanLabelName label, String category) {
        List<String> words = ProductNameSearch.words(label.name());
        List<String> productWords = ProductNameSearch.words(label.product());
        // 주종만 적혀 있으면 견줄 이름이 없다. (위스키 / 12년)
        if (productWords.isEmpty() || words.size() > MAX_TYPED_WORDS) {
            return List.of();
        }
        String knownCategory = category != null && ALLOWED_CATEGORIES.contains(category) ? category : null;
        List<FoundName> containing = findNamesContaining(words, label.spellings(), knownCategory, true);
        if (containing.stream().anyMatch(FoundName::isWhole)) {
            return containing;
        }
        // 생산자가 이름에 없는 제조사나 수입사여도, 나머지가 이름 전체와 같으면 그 상품이다.
        List<FoundName> withoutMaker = findNamesContaining(
                productWords, label.spellings(), knownCategory, true)
                .stream().filter(FoundName::isWhole).toList();
        if (containing.isEmpty() && !withoutMaker.isEmpty() && label.isProductEnough()) {
            return withoutMaker;
        }
        // 상표가 빠졌거나 생산자까지 들어간 이름이 따로 있으면 사용자가 고르게 한다.
        return Stream.concat(
                withoutMaker.stream().map(found -> new FoundName(found.id(), false, found.typedShare())),
                (containing.isEmpty() ? findSimilarNames(label, knownCategory) : containing).stream()).toList();
    }

    /** 글자를 조금 틀리게 읽었거나 이름에 없는 말이 섞인 라벨과 비슷한 이름. 비슷한 것부터 돌려준다. */
    private List<FoundName> findSimilarNames(KoreanLabelName label, String category) {
        return Objects.requireNonNull(repeatableReadTx.execute(status -> {
            jdbcClient.sql("SELECT set_config('pg_trgm.word_similarity_threshold', :threshold, true)")
                    .param("threshold", String.valueOf(SIMILAR_NAME))
                    .query(String.class)
                    .single();
            // 주종을 그대로 견주면 trigram 인덱스 대신 주종 인덱스로 그 주종을 모두 읽는다.
            return jdbcClient.sql("""
                    WITH label AS MATERIALIZED (
                        SELECT product_name_key(:name) AS name, product_name_key(:product) AS product
                    )
                    SELECT id, false AS is_whole, similarity AS typed_share
                    FROM (
                        SELECT DISTINCT ON (COALESCE(g.group_id, p.id))
                               p.id,
                               COALESCE(p.name_ko, p.name_en) COLLATE "C" AS display_name,
                               word_similarity(label.name, p.name_search) AS similarity
                        FROM label
                        JOIN products p ON p.name_search %> label.name
                        LEFT JOIN product_groups g ON g.product_id = p.id
                        WHERE p.is_active = true
                          AND p.category = COALESCE(:category::text, p.category)
                          AND word_similarity(label.product, p.name_search) >= :similarProduct
                        ORDER BY COALESCE(g.group_id, p.id), p.id = g.group_id DESC, p.id
                    ) AS matched
                    ORDER BY similarity DESC, length(display_name), display_name, id
                    LIMIT 10
                    """)
                    .param("name", label.name())
                    .param("product", label.product())
                    .param("similarProduct", SIMILAR_PRODUCT)
                    .param("category", category)
                    .query(HybridLookupService::mapFoundName)
                    .list();
        }));
    }

    private static LookupModels.RankedCandidate displayNameCandidate(LookupModels.CatalogProductRecord product) {
        return new LookupModels.RankedCandidate(
                product, DISPLAY_NAME_CANDIDATE_SCORE, Map.of("display_name", "match"));
    }

    /**
     * 이름이 같은 상품 중에 주종이나 도수가 다른 것이 있는지.
     * 도수를 모르면 출처만 다른 같은 상품일 때가 많으므로 다르다고 보지 않는다.
     */
    private static boolean hasDifferentProducts(List<LookupModels.RankedCandidate> sameNamed) {
        List<LookupModels.CatalogProductRecord> products =
                sameNamed.stream().map(LookupModels.RankedCandidate::product).toList();
        return products.stream().map(LookupModels.CatalogProductRecord::category).distinct().count() > 1
                || products.stream().map(LookupModels.CatalogProductRecord::abv)
                        .filter(Objects::nonNull).distinct().count() > 1;
    }

    /** 이름이 같은 상품을 주종과 도수마다 앞의 것 하나만 남긴다. 화면에 나오는 셋 안에 다른 도수가 들어가게 한다. */
    private static List<LookupModels.RankedCandidate> distinctStrengths(List<LookupModels.RankedCandidate> sameNamed) {
        return distinctBy(sameNamed.stream(),
                candidate -> Arrays.asList(candidate.product().category(), candidate.product().abv()));
    }

    /** {@code key}가 같으면 앞의 것만 남긴다. */
    private static List<LookupModels.RankedCandidate> distinctBy(
            Stream<LookupModels.RankedCandidate> candidates,
            Function<LookupModels.RankedCandidate, Object> key
    ) {
        return List.copyOf(candidates
                .collect(Collectors.toMap(key, candidate -> candidate, (first, second) -> first, LinkedHashMap::new))
                .values());
    }

    /**
     * 이름으로 찾은 상품을 읽는다. 같은 상품 묶음이면 라벨로 찾을 때처럼 하나로 정한다.
     *
     * @param found 원어 이름으로 찾은 상품. 같은 묶음이면 이것을 남긴다. 없으면 {@code null}
     */
    private List<DisplayNameMatch> toMatches(
            List<FoundName> names,
            LookupModels.CatalogProductRecord found,
            String typed
    ) {
        if (names.isEmpty()) {
            return List.of();
        }
        Map<String, String> keptIds = findKeptIds(Stream.concat(
                Stream.ofNullable(found).map(LookupModels.CatalogProductRecord::id),
                names.stream().map(FoundName::id)).toList());
        Map<String, LookupModels.CatalogProductRecord> byId = fetchProducts(names.stream()
                .map(name -> keptIds.getOrDefault(name.id(), name.id()))
                .toList());
        return names.stream()
                .map(name -> {
                    LookupModels.CatalogProductRecord product = byId.get(keptIds.getOrDefault(name.id(), name.id()));
                    return new DisplayNameMatch(
                            product, name.isWhole() || isWholeName(product, typed), name.typedShare());
                })
                .toList();
    }

    /**
     * 입력한 단어가 모두 들어 있는 이름. 이름 전체가 같은 것, 입력이 그대로 이어진 것, 짧은 것 순서다.
     * 화면에는 셋까지 나오지만, 이름이 같고 도수가 다른 상품을 놓치지 않게 더 읽는다.
     *
     * <p>숫자는 통째로 맞아야 한다. ("맥캘란 18"은 "맥캘란 1841 레플리카"가, "글렌피딕 5년"은 "글렌피딕 15년"이 아니다)
     * 출처만 다른 같은 상품({@code product_groups})은 하나만 돌려준다.</p>
     *
     * @param spellings 이름 전체와 견줄 표기. 첫 번째 것은 입력이 그대로 이어졌는지도 견준다
     * @param category  주종. 모르면 {@code null}
     * @param fromStart 첫 단어로 시작하는 이름만 찾을지. 라벨의 상표가 다른 이름 속의 글자와 우연히 맞는 것을 거른다.
     *                  (테라 → 젠느 이 프론테라)
     */
    private List<FoundName> findNamesContaining(
            List<String> words, List<String> spellings, String category, boolean fromStart
    ) {
        Map<String, Object> params = new HashMap<>();
        String containsEvery = ProductNameSearch.containsEvery(words, params);
        params.put("spellings", spellings.toArray(String[]::new));
        params.put("category", category);
        params.put("start", fromStart ? words.get(0) : "");
        params.put("numbers", words.stream()
                .flatMap(word -> DIGITS.matcher(word).results())
                .map(number -> "(?<![0-9])" + number.group() + "(?![0-9])")
                .toArray(String[]::new));
        return jdbcClient.sql("""
                SELECT id, is_whole, 1.0 AS typed_share
                FROM (
                    SELECT DISTINCT ON (COALESCE(g.group_id, p.id))
                           p.id,
                           COALESCE(p.name_ko, p.name_en) COLLATE "C" AS display_name,
                           typed.keys && string_to_array(p.name_search, ' ') AS is_whole,
                           p.name_search LIKE '%%' || typed.keys[1] || '%%' AS is_phrase
                    FROM products p
                    CROSS JOIN (
                        SELECT ARRAY(SELECT product_name_key(spelling)
                                     FROM unnest(:spellings::text[]) WITH ORDINALITY AS s(spelling, position)
                                     ORDER BY position) AS keys
                    ) AS typed
                    LEFT JOIN product_groups g ON g.product_id = p.id
                    WHERE p.is_active = true
                      AND normalize(concat_ws(' ', p.name_ko, p.name_en, array_to_string(p.name_aliases, ' ')), NFKC)
                          ~ ALL (:numbers::text[])
                      AND p.category = COALESCE(:category::text, p.category)
                      AND ' ' || p.name_search LIKE (SELECT '%% ' || product_name_key(:start) || '%%')
                      AND %s
                    ORDER BY COALESCE(g.group_id, p.id), is_whole DESC, p.id = g.group_id DESC, p.id
                ) AS matched
                ORDER BY is_whole DESC, is_phrase DESC, length(display_name), display_name, id
                LIMIT 10
                """.formatted(containsEvery))
                .params(params)
                .query(HybridLookupService::mapFoundName)
                .list();
    }

    /**
     * 입력의 앞부분과 이름이 같은 상품 중 가장 길게 맞는 것. 길이가 같으면 모두 돌려준다.
     *
     * <p>이름 뒤에 등급이나 숫자를 붙여 적는 일이 많다. (예: 닷사이 23)</p>
     */
    private List<FoundName> findNamesStartingInput(List<String> words) {
        String[] prefixes = IntStream.range(1, words.size())
                .mapToObj(count -> String.join(" ", words.subList(0, count)))
                .toArray(String[]::new);
        // 같은 이름은 = ANY로 가리고, LIKE는 상품을 모두 읽지 않고 trigram 인덱스에서 찾게 한다. 짧은 한글(모엣)은 자모 인덱스를 쓴다.
        String contains = Arrays.stream(prefixes).anyMatch(ProductNameSearch::isFoundByJamo)
                ? "normalize(p.name_search, NFD) LIKE '%' || normalize(typed.key, NFD) || '%'"
                : "p.name_search LIKE '%' || typed.key || '%'";
        List<FoundName> names = jdbcClient.sql("""
                WITH typed AS MATERIALIZED (
                    SELECT product_name_key(prefix) AS key FROM unnest(:prefixes::text[]) AS prefix
                )
                SELECT DISTINCT ON (typed_share, COALESCE(g.group_id, p.id))
                       p.id, false AS is_whole,
                       length(typed.key) / length(product_name_key(:typed))::float8 AS typed_share
                FROM typed
                JOIN products p ON %s
                               AND typed.key = ANY (string_to_array(p.name_search, ' '))
                LEFT JOIN product_groups g ON g.product_id = p.id
                WHERE p.is_active = true
                  AND length(typed.key) >= 2
                ORDER BY typed_share DESC, COALESCE(g.group_id, p.id), p.id = g.group_id DESC, p.id
                """.formatted(contains))
                .param("prefixes", prefixes)
                .param("typed", String.join(" ", words))
                .query(HybridLookupService::mapFoundName)
                .list();
        return names.stream()
                .filter(name -> name.typedShare() == names.get(0).typedShare())
                .toList();
    }

    private static FoundName mapFoundName(ResultSet rs, int rowNum) throws SQLException {
        return new FoundName(rs.getString("id"), rs.getBoolean("is_whole"), rs.getDouble("typed_share"));
    }

    /** 이름 전체를 적었는지. 숙성 연수의 단위는 흔히 빼고 적으므로 비교하지 않는다. (macallan 12 = Macallan 12 Year Old) */
    private static boolean isWholeName(LookupModels.CatalogProductRecord product, String typed) {
        return Stream.of(product.name(), product.nameKo(), product.nameEn())
                .filter(Objects::nonNull)
                .map(HybridLookupService::withoutAgeUnit)
                .anyMatch(withoutAgeUnit(typed)::equals);
    }

    private static String withoutAgeUnit(String name) {
        return TextNormalizer.normText(name).replaceAll("(?<=[0-9]) ?(년|years? old)", "");
    }

    /** 입력한 글자 중 상품의 원어 이름에 들어 있는 비율. */
    private static double typedShareIn(LookupModels.CatalogProductRecord product, String typed) {
        Set<String> nameTokens = Set.copyOf(TextNormalizer.tokens(product.matchKey()));
        List<String> typedTokens = TextNormalizer.tokens(typed);
        int found = typedTokens.stream().filter(nameTokens::contains).mapToInt(String::length).sum();
        return found / (double) Math.max(1, typedTokens.stream().mapToInt(String::length).sum());
    }

    /** @param typedShare 입력한 글자 중 이름과 맞은 비율 */
    private record FoundName(String id, boolean isWhole, double typedShare) {
    }

    private record DisplayNameMatch(LookupModels.CatalogProductRecord product, boolean isWhole, double typedShare) {
    }

    private Map<String, LookupModels.CatalogProductRecord> fetchProducts(List<String> ids) {
        Map<String, LookupModels.CatalogProductRecord> byId = new HashMap<>(ids.size() * 2);
        // Filter product_flavors strictly by currently active flavor_models version
        jdbcClient.sql("""
                SELECT p.id, p.name, p.name_ko, p.name_en, p.brand, p.category, p.variety, p.abv,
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
                .list()
                .forEach(product -> byId.put(product.id(), product));
        return byId;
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
                pf,
                rs.getString("name_ko"),
                rs.getString("name_en")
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
