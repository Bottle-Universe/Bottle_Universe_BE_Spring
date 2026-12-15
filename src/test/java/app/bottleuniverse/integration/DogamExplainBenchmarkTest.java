package app.bottleuniverse.integration;

import app.bottleuniverse.support.PostgresRedisTestcontainersBase;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.ArrayList;
import java.util.List;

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
    private ObjectMapper objectMapper;

    @AfterEach
    void cleanupSeededCatalog() {
        jdbcClient.sql("DELETE FROM products WHERE id LIKE 'bench_%'").update();
        jdbcClient.sql("ANALYZE products").update();
    }

    @Test
    void toBeDogamQueriesEliminateSeqScanAndSortWithPartialCompositeIndexes() throws Exception {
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
        jdbcClient.sql("ANALYZE products").update();

        // Warm cache & measure As-Is vs To-Be
        PlanStats asIsFirstPage = explainJson("""
                SELECT id, name, brand, category, region, abv, image_url
                FROM products
                WHERE is_active IS TRUE
                  AND country IN ('영국','스코틀랜드','잉글랜드','웨일스','북아일랜드','GB')
                ORDER BY name ASC, id ASC
                LIMIT 21
                """);

        PlanStats toBeFirstPage = explainJson("""
                SELECT id, name, brand, category, region, abv, image_url
                FROM products
                WHERE is_active = true
                  AND country_iso = '826'
                ORDER BY name ASC, id ASC
                LIMIT 21
                """);

        PlanStats toBeDeepPage = explainJson("""
                SELECT id, name, brand, category, region, abv, image_url
                FROM products
                WHERE is_active = true
                  AND country_iso = '826'
                  AND (name, id) > ('Islay Peat Cask 015000', 'bench_015000')
                ORDER BY name ASC, id ASC
                LIMIT 21
                """);

        PlanStats toBeCategoryFiltered = explainJson("""
                SELECT id, name, brand, category, region, abv, image_url
                FROM products
                WHERE is_active = true
                  AND country_iso = '826'
                  AND category = '위스키'
                ORDER BY name ASC, id ASC
                LIMIT 21
                """);

        PlanStats toBeTrgmSearch = explainJson("""
                SELECT id, name, brand, category, region, abv, image_url
                FROM products
                WHERE is_active = true
                  AND country_iso = '826'
                  AND (name ILIKE '%Peat Cask 015%' ESCAPE '\\' OR region ILIKE '%Peat Cask 015%' ESCAPE '\\')
                ORDER BY name ASC, id ASC
                LIMIT 21
                """);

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

    private PlanStats explainJson(String sql) throws Exception {
        String json = jdbcClient.sql("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + sql)
                .query(String.class)
                .single();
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
