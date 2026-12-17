package app.bottleuniverse.integration;

import app.bottleuniverse.recommend.RecommendService;
import app.bottleuniverse.recommend.TasteSpaceCacheService;
import app.bottleuniverse.support.PostgresRedisTestcontainersBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 3 벤치마크: 1,000개 상품 / 3,000개 향미 관측치에서
 * 캐시 미스(매 요청 DB GROUP BY + TasteSpace 재구축) 대비
 * Caffeine L1 캐시 히트(TasteSpace 스냅샷 재사용)의 p50/p95 지연 단축을 정량 검증한다.
 */
class RecommendCacheBenchmarkTest extends PostgresRedisTestcontainersBase {

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private RecommendService recommendService;

    @Autowired
    private TasteSpaceCacheService tasteSpaceCacheService;

    @AfterEach
    void cleanup() {
        jdbcClient.sql("DELETE FROM flavor_observations WHERE product_id LIKE 'recbench_%'").update();
        jdbcClient.sql("DELETE FROM products WHERE id LIKE 'recbench_%'").update();
        tasteSpaceCacheService.evictAll();
    }

    @Test
    void tasteSpaceCachingAcceleratesRecommendationsByOrdersOfMagnitude() {
        jdbcClient.sql("DELETE FROM flavor_observations WHERE product_id LIKE 'recbench_%'").update();
        jdbcClient.sql("DELETE FROM products WHERE id LIKE 'recbench_%'").update();
        tasteSpaceCacheService.evictAll();

        jdbcClient.sql("""
                INSERT INTO products (id, name, brand, category, country, source, is_active)
                SELECT
                    'recbench_' || lpad(g::text, 4, '0'),
                    'Benchmark Malt ' || g,
                    'Brand ' || (g % 150),
                    (ARRAY['위스키','와인','맥주','사케'])[1 + (g % 4)],
                    '스코틀랜드',
                    'gold',
                    true
                FROM generate_series(1, 1000) AS g
                """).update();

        jdbcClient.sql("""
                INSERT INTO flavor_observations
                    (id, product_id, source_type, source_key,
                     sweet, acidity, body, finish, fruity, oak_vanilla, spicy, peat_smoky,
                     model_name, prompt_version, created_at, updated_at)
                SELECT
                    gen_random_uuid(),
                    'recbench_' || lpad((1 + ((g - 1) % 1000))::text, 4, '0'),
                    'product_ai',
                    'rb_' || g,
                    (g % 11), ((g * 3) % 11), ((g * 5) % 11), ((g * 7) % 11),
                    ((g * 2) % 11), ((g * 4) % 11), ((g * 6) % 11), ((g * 9) % 11),
                    'claude-opus-5-5', 'v2', NOW(), NOW()
                FROM generate_series(1, 3000) AS g
                """).update();

        // Warm JIT
        recommendService.getRecommendations("recbench_0001", 10);

        int coldRuns = 30;
        double[] coldMs = new double[coldRuns];
        for (int i = 0; i < coldRuns; i++) {
            tasteSpaceCacheService.evictAll();
            long t0 = System.nanoTime();
            var out = recommendService.getRecommendations("recbench_0001", 10);
            coldMs[i] = (System.nanoTime() - t0) / 1_000_000.0;
            assertThat(out.status()).isEqualTo("ok");
        }

        // Warm cache once, then measure 100 cached runs
        tasteSpaceCacheService.evictAll();
        recommendService.getRecommendations("recbench_0001", 10);
        int warmRuns = 100;
        double[] warmMs = new double[warmRuns];
        for (int i = 0; i < warmRuns; i++) {
            long t0 = System.nanoTime();
            var out = recommendService.getRecommendations("recbench_0001", 10);
            warmMs[i] = (System.nanoTime() - t0) / 1_000_000.0;
            assertThat(out.status()).isEqualTo("ok");
        }

        Arrays.sort(coldMs);
        Arrays.sort(warmMs);
        double coldP50 = percentile(coldMs, 50);
        double coldP95 = percentile(coldMs, 95);
        double warmP50 = percentile(warmMs, 50);
        double warmP95 = percentile(warmMs, 95);

        System.out.printf("=== PHASE 3 RECOMMEND CACHE BENCHMARK (1,000 products / 3,000 obs) ===%n");
        System.out.printf("Uncached (DB GROUP BY + TasteSpace build) : p50=%.3fms  p95=%.3fms%n", coldP50, coldP95);
        System.out.printf("Cached   (Caffeine L1 TasteSpace hit)     : p50=%.3fms  p95=%.3fms%n", warmP50, warmP95);
        System.out.printf("Speedup  (p50=%.1fx, p95=%.1fx)%n", coldP50 / warmP50, coldP95 / warmP95);

        assertThat(warmP95).isLessThan(coldP50);
    }

    private static double percentile(double[] sorted, int pct) {
        int idx = Math.min(sorted.length - 1, (int) Math.ceil(pct / 100.0 * sorted.length) - 1);
        return sorted[Math.max(0, idx)];
    }
}
