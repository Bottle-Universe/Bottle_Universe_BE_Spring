package app.bottleuniverse.integration;

import app.bottleuniverse.dogam.DogamRepository;
import app.bottleuniverse.support.PostgresRedisTestcontainersBase;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-0003 정량 검증 벤치마크:
 * 30,000건 다국가 카탈로그 시드 데이터에서 FastAPI 레거시 쿼리(As-Is: {@code is_active IS TRUE} +
 * {@code country IN (...)})와 Spring Boot 최적화 쿼리(To-Be: {@code is_active = true} +
 * {@code country_iso = '826'} + Tuple Keyset + {@code pg_trgm})의
 * PostgreSQL {@code EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)} 실행 계획을 직접 비교한다.
 */
class DogamExplainBenchmarkTest extends PostgresRedisTestcontainersBase {

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private DogamRepository dogamRepository;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private DataSource dataSource;

    @AfterEach
    void cleanupSeededCatalog() {
        jdbcClient.sql("DELETE FROM products WHERE id LIKE 'bench_%'").update();
        jdbcClient.sql("ANALYZE products").update();
    }

    @Test
    void toBeDogamQueriesEliminateSeqScanAndSortWithPartialCompositeIndexes() throws Exception {
        seedCatalog();

        // Warm cache & measure As-Is vs To-Be
        PlanStats asIsFirstPage = explainJson("""
                SELECT id, name, brand, category, region, abv, image_url
                FROM products
                WHERE is_active IS TRUE
                  AND country IN ('영국','스코틀랜드','잉글랜드','웨일스','북아일랜드','GB')
                ORDER BY name ASC, id ASC
                LIMIT 21
                """);

        // Verify production DogamRepository query builder directly (no separate test-only SQL drift)
        PlanStats toBeFirstPage = explainBuilt(
                dogamRepository.buildCountryProductsQuery("826", null, null, null, false, null, null, 21)
        );

        PlanStats toBeDeepPage = explainBuilt(
                dogamRepository.buildCountryProductsQuery("826", null, null, null, false,
                        "Islay Peat Cask 015000", "bench_015000", 21)
        );

        PlanStats toBeCategoryFiltered = explainBuilt(
                dogamRepository.buildCountryProductsQuery("826", "위스키", null, null, false, null, null, 21)
        );

        PlanStats toBeTrgmSearch = explainBuilt(
                dogamRepository.buildCountryProductsQuery("826", null, "%Peat Cask 01512%", null, false, null, null, 21)
        );

        System.out.println("=== ADR-0003 EXPLAIN BENCHMARK (30,000 rows) ===");
        System.out.println("As-Is  first page : " + asIsFirstPage);
        System.out.println("To-Be  first page : " + toBeFirstPage);
        System.out.println("To-Be  deep page  : " + toBeDeepPage);
        System.out.println("To-Be  category   : " + toBeCategoryFiltered);
        System.out.println("To-Be  trgm search: " + toBeTrgmSearch);

        // Verify As-Is suffers Sort + Seq Scan (or non-partial-index scan)
        assertThat(asIsFirstPage.nodeTypes()).contains("Sort");
        assertThat(asIsFirstPage.nodeTypes()).contains("Seq Scan");

        // Verify To-Be first/deep/category pages eliminate Seq Scan AND Sort completely
        assertThat(toBeFirstPage.nodeTypes()).doesNotContain("Seq Scan", "Sort");
        assertThat(toBeFirstPage.indexNames()).contains("ix_products_dogam_iso_name");

        assertThat(toBeDeepPage.nodeTypes()).doesNotContain("Seq Scan", "Sort");
        assertThat(toBeDeepPage.indexNames()).contains("ix_products_dogam_iso_name");

        assertThat(toBeCategoryFiltered.nodeTypes()).doesNotContain("Seq Scan", "Sort");
        assertThat(toBeCategoryFiltered.indexNames()).contains("ix_products_dogam_iso_cat_name");

        // Verify trigram search avoids full table Seq Scan
        assertThat(toBeTrgmSearch.nodeTypes()).doesNotContain("Seq Scan");

        // Verify buffer reads drop dramatically (at least 10x fewer shared blocks touched)
        assertThat(toBeFirstPage.sharedBlocks()).isLessThan(asIsFirstPage.sharedBlocks() / 10);
    }

    @Test
    void shortKoreanSearchDoesNotReadTheWholeCountry() throws Exception {
        seedCatalog();
        // 영국 상품 3,000개에 이름을 붙이고, 그중 셋만 찾는 이름이다.
        jdbcClient.sql("""
                UPDATE products
                SET name_ko = CASE WHEN id IN ('bench_000011', 'bench_005011', 'bench_015011')
                                   THEN '모엣 샹동 ' || right(id, 3) ELSE '하이랜드 리저브 ' || right(id, 6) END,
                    name_en = name
                WHERE id LIKE 'bench_%1'
                """).update();
        jdbcClient.sql("UPDATE products SET region = '스페이사이드' WHERE id IN ('bench_000012', 'bench_000021')").update();
        jdbcClient.sql("VACUUM (ANALYZE) products").update();
        long tablePages = jdbcClient.sql("SELECT relpages FROM pg_class WHERE oid = 'products'::regclass")
                .query(Long.class).single();

        System.out.println("=== 짧은 한글 검색 (상품 표 " + tablePages + "쪽) ===");
        for (String query : List.of("모엣", "모엣 샹동", "모엣 a 5", "스페", "하", "ㅁ", "모ㅇ")) {
            for (DogamRepository.NameLanguage language : DogamRepository.NameLanguage.values()) {
                PlanStats plan = explainBuilt(dogamRepository.buildCountryProductsByNameQuery(
                        "826", null, "%" + query + "%", null, false, language, null, 21));
                assertReadsLittle(query + " " + language, plan, tablePages);
            }
            if (!query.equals("하")) { // 라벨순 목록에서 한 글자는 이름 있는 상품이 한 쪽 찰 때까지 읽는다.
                assertReadsLittle(query + " 이전 앱", explainBuilt(dogamRepository.buildCountryProductsQuery(
                        "826", null, "%" + query + "%", null, false, null, null, 21)), tablePages);
            }
        }
    }

    /** 세 글자가 넘거나 한글이 아닌 검색은 V11 인덱스로 충분하다. 자모로 푸는 조건은 상품마다 계산이 더 들어 붙이지 않는다. */
    @Test
    void otherSearchesDoNotPayForTheKoreanIndex() {
        for (String query : List.of("a", "kb", "12", "opus one", "a ".repeat(50).strip(), "카베르네", "하이랜드 리저브 12", "獺祭", "ガ", "몬테ㅅ")) {
            for (DogamRepository.NameLanguage language : DogamRepository.NameLanguage.values()) {
                assertThat(dogamRepository.buildCountryProductsByNameQuery(
                        "826", null, "%" + query + "%", null, false, language, null, 21).sql())
                        .as(query).contains("p.name_search LIKE").doesNotContain("NFD", "UNION (");
            }
        }
        assertThat(dogamRepository.buildCountryProductsQuery(
                "826", null, "%" + "a ".repeat(50).strip() + "%", null, false, null, null, 21).sql()
                .split("p.name_search LIKE")).as("같은 단어를 되풀이해도 조건은 늘지 않는다").hasSizeLessThan(5);
    }

    /** PostgreSQL은 같은 모양의 조회를 되풀이하면 검색어를 보지 않고 세운 공용 계획으로 바꾸려 한다. 그 계획은 그 나라의 상품을 모두 읽는다. */
    @Test
    void repeatedSearchesKeepPlansMadeForTheSearchedWord() {
        new JdbcTemplate(dataSource).execute((ConnectionCallback<Void>) connection -> {
            JdbcClient oneConnection = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            DogamRepository repository = new DogamRepository(oneConnection);
            for (int i = 0; i < 20; i++) {
                repository.findCountryProductsByName(
                        "826", null, "%opus " + i + "%", null, false, DogamRepository.NameLanguage.KO, null, 21);
            }
            assertThat(oneConnection.sql("""
                    SELECT sum(custom_plans) AS custom, sum(generic_plans) AS generic
                    FROM pg_prepared_statements WHERE statement LIKE '%name_search LIKE%'
                    """).query().singleRow()).satisfies(plans -> {
                        assertThat(((Number) plans.get("custom")).longValue()).isGreaterThan(10);
                        assertThat(((Number) plans.get("generic")).longValue()).isZero();
                    });
            return null;
        });
    }

    private static void assertReadsLittle(String search, PlanStats plan, long tablePages) {
        System.out.println(search + " : " + plan);
        assertThat(plan.nodeTypes()).as(search).doesNotContain("Seq Scan");
        assertThat(plan.sharedBlocks()).as(search).isLessThan(tablePages / 5);
    }

    private void seedCatalog() {
        // Seed 30,000 realistic multi-country products (with UK alias fragmentation + 10% inactive)
        jdbcClient.sql("DELETE FROM products WHERE id LIKE 'bench_%'").update();
        jdbcClient.sql("""
                INSERT INTO products (id, name, brand, category, country, region, abv, source, is_active)
                SELECT
                    'bench_' || lpad(g::text, 6, '0'),
                    CASE (g % 6)
                        WHEN 0 THEN 'Highland Reserve ' || lpad(g::text, 6, '0')
                        WHEN 1 THEN 'Islay Peat Cask ' || lpad(g::text, 6, '0')
                        WHEN 2 THEN 'Bordeaux Grand Cru ' || lpad(g::text, 6, '0')
                        WHEN 3 THEN 'Kentucky Straight ' || lpad(g::text, 6, '0')
                        WHEN 4 THEN 'Kyoto Single Malt ' || lpad(g::text, 6, '0')
                        ELSE 'Craft IPA Batch ' || lpad(g::text, 6, '0')
                    END,
                    'Brand ' || (g % 250),
                    (ARRAY['위스키','와인','맥주','사케'])[1 + (g % 4)],
                    (ARRAY['스코틀랜드','영국','잉글랜드','GB','미국','프랑스','일본','이탈리아','아일랜드','독일'])[1 + (g % 10)],
                    (ARRAY['Islay','Speyside','Highland','Bordeaux','Kentucky','Kyoto','Campbeltown','Tuscany'])[1 + (g % 8)],
                    40.0 + (g % 20),
                    'gold',
                    (g % 10 <> 0)
                FROM generate_series(1, 30000) AS g
                """).update();
        // ANALYZE만 하면 trgm 인덱스에 아직 정리되지 않은 항목이 남아, 앞선 테스트에 따라 Seq Scan이 더 싸 보일 때가 있다.
        jdbcClient.sql("VACUUM (ANALYZE) products").update();
    }

    private PlanStats explainBuilt(DogamRepository.BuiltQuery built) throws Exception {
        return explainJson(built.sql(), built.params());
    }

    private PlanStats explainJson(String sql) throws Exception {
        return explainJson(sql, Map.of());
    }

    private PlanStats explainJson(String sql, Map<String, Object> params) throws Exception {
        var spec = jdbcClient.sql("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + sql);
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            spec = spec.param(entry.getKey(), entry.getValue());
        }
        String json = spec.query(String.class).single();
        JsonNode root = objectMapper.readTree(json).get(0);
        double execMs = root.get("Execution Time").asDouble();
        double planMs = root.get("Planning Time").asDouble();
        JsonNode plan = root.get("Plan");
        List<String> nodes = new ArrayList<>();
        List<String> indexes = new ArrayList<>();
        collectNodes(plan, nodes, indexes);
        long sharedHit = plan.path("Shared Hit Blocks").asLong(0);
        long sharedRead = plan.path("Shared Read Blocks").asLong(0);
        return new PlanStats(planMs, execMs, sharedHit + sharedRead, nodes, indexes);
    }

    private void collectNodes(JsonNode node, List<String> nodes, List<String> indexes) {
        if (node == null || !node.isObject()) {
            return;
        }
        if (node.has("Node Type")) {
            nodes.add(node.get("Node Type").asText());
        }
        if (node.has("Index Name")) {
            indexes.add(node.get("Index Name").asText());
        }
        JsonNode children = node.get("Plans");
        if (children != null && children.isArray()) {
            for (JsonNode child : children) {
                collectNodes(child, nodes, indexes);
            }
        }
    }

    private record PlanStats(
            double planningMs,
            double executionMs,
            long sharedBlocks,
            List<String> nodeTypes,
            List<String> indexNames
    ) {
        @Override
        public String toString() {
            return String.format("plan=%.3fms exec=%.3fms shared_blocks=%d nodes=%s indexes=%s",
                    planningMs, executionMs, sharedBlocks, nodeTypes, indexNames);
        }
    }
}
