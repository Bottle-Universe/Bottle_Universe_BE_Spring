package app.bottleuniverse.integration;

import app.bottleuniverse.auth.entity.User;
import app.bottleuniverse.auth.repository.UserRepository;
import app.bottleuniverse.auth.security.JwtTokenProvider;
import app.bottleuniverse.recommend.TasteSpaceCacheService;
import app.bottleuniverse.support.PostgresRedisTestcontainersBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReviewsRecommendTasteReportIntegrationTest extends PostgresRedisTestcontainersBase {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private TasteSpaceCacheService tasteSpaceCacheService;

    private String userAId;
    private String tokenA;
    private String userBId;
    private String tokenB;

    @BeforeEach
    void setUp() {
        jdbcClient.sql("DELETE FROM flavor_observations").update();
        jdbcClient.sql("DELETE FROM external_reviews").update();
        jdbcClient.sql("DELETE FROM product_reviews").update();
        jdbcClient.sql("DELETE FROM scan_histories").update();
        jdbcClient.sql("DELETE FROM user_products").update();
        jdbcClient.sql("DELETE FROM products").update();
        jdbcClient.sql("DELETE FROM users").update();

        tasteSpaceCacheService.evictAll();

        User userA = User.createSocialUser("rev_a@example.com", "리뷰유저A", "리뷰유저a", null);
        userRepository.save(userA);
        userAId = userA.getId();
        tokenA = jwtTokenProvider.issueAccessToken(userAId).token();

        User userB = User.createSocialUser("rev_b@example.com", "리뷰유저B", "리뷰유저b", null);
        userRepository.save(userB);
        userBId = userB.getId();
        tokenB = jwtTokenProvider.issueAccessToken(userBId).token();

        insertProduct("p1", "Ardbeg 10", "Ardbeg", "위스키", "스코틀랜드", 46.0, true);
        insertProduct("p2", "Laphroaig 10", "Laphroaig", "위스키", "스코틀랜드", 43.0, true);
        insertProduct("p3", "Yamazaki 12", "Suntory", "위스키", "일본", 43.0, true);
        insertProduct("p4", "Chateau Margaux", "Margaux", "와인", "프랑스", 13.5, true);
        insertProduct("p5", "Barolo Riserva", "Fontanafredda", "와인", "이탈리아", 14.0, true);
        insertProduct("p6", "Guinness Draught", "Guinness", "맥주", "아일랜드", 4.2, true);
        insertProduct("p_inactive", "Discontinued Malt", "Old", "위스키", "영국", 40.0, false);
    }

    private void insertProduct(String id, String name, String brand, String cat, String country, double abv, boolean active) {
        jdbcClient.sql("""
                INSERT INTO products (id, name, brand, category, country, abv, source, is_active)
                VALUES (:id, :name, :brand, :cat, :country, :abv, 'gold', :active)
                """)
                .param("id", id)
                .param("name", name)
                .param("brand", brand)
                .param("cat", cat)
                .param("country", country)
                .param("abv", abv)
                .param("active", active)
                .update();
    }

    @Test
    @SuppressWarnings("unchecked")
    void reviewLifecycleStrictIntContentVersionRetryPaginationAndFlavorAggregation() {
        // StrictInt rejection via HTTP -> 422 validation_error
        ResponseEntity<Map> floatScore = restTemplate.exchange(
                "/v1/products/p1/reviews",
                HttpMethod.POST,
                rawJsonAuthEntity(tokenA, "{\"type\":\"short\",\"scores\":{\"peat_smoky\":8.0}}"),
                Map.class
        );
        assertThat(floatScore.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCode(floatScore)).isEqualTo("validation_error");

        // Create short review by userA -> 201 Created
        ResponseEntity<Map> created = restTemplate.exchange(
                "/v1/products/p1/reviews",
                HttpMethod.POST,
                rawJsonAuthEntity(tokenA, "{\"type\":\"short\",\"scores\":{\"peat_smoky\":9,\"body\":7,\"finish\":8,\"sweet\":2}}"),
                Map.class
        );
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(created.getBody().get("type")).isEqualTo("short");
        assertThat(((Map<String, Object>) created.getBody().get("analysis")).get("status")).isEqualTo("not_required");
        assertThat(((Map<String, Object>) created.getBody().get("scores")).get("peat_smoky")).isEqualTo(9);
        assertThat(((Map<String, Object>) created.getBody().get("scores")).get("acidity")).isNull();

        // Duplicate create -> 409 review_already_exists
        ResponseEntity<Map> dup = restTemplate.exchange(
                "/v1/products/p1/reviews",
                HttpMethod.POST,
                rawJsonAuthEntity(tokenA, "{\"type\":\"short\",\"scores\":{\"sweet\":5}}"),
                Map.class
        );
        assertThat(dup.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(errorCode(dup)).isEqualTo("review_already_exists");

        // Create long review by userB -> 201 Created, pending analysis, no flavor observation yet
        ResponseEntity<Map> createdLong = restTemplate.exchange(
                "/v1/products/p1/reviews",
                HttpMethod.POST,
                rawJsonAuthEntity(tokenB, "{\"type\":\"long\",\"body\":\"강렬한 아일라 피트와 해풍, 바닐라 여운이 인상적입니다.\"}"),
                Map.class
        );
        assertThat(createdLong.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(((Map<String, Object>) createdLong.getBody().get("analysis")).get("status")).isEqualTo("pending");

        // Seed 1 external_review + 1 product_ai observation on p1 to verify PR #21 source breakdown
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbcClient.sql("""
                INSERT INTO external_reviews (id, product_id, source, text_type, body)
                VALUES ('ext_p1_1', 'p1', 'connosr', 'user_review', 'Strong Islay peat and rich body.')
                """).update();
        jdbcClient.sql("""
                INSERT INTO flavor_observations
                    (id, product_id, source_type, external_review_id, source_key,
                     peat_smoky, body, finish, model_name, prompt_version, created_at, updated_at)
                VALUES
                    (:id1, 'p1', 'external_review', 'ext_p1_1', NULL, 7, 5, NULL, 'claude-opus-5-5', 'v2', :now, :now),
                    (:id2, 'p1', 'product_ai', NULL, 'ai:1', 8, 6, 8, 'claude-opus-5-5', 'v2', :now, :now)
                """)
                .param("id1", UUID.randomUUID())
                .param("id2", UUID.randomUUID())
                .param("now", now)
                .update();

        // Public GET /flavor ignores expired Bearer header (FastAPI parity)
        ResponseEntity<Map> flavorResp = restTemplate.exchange(
                "/v1/products/p1/flavor",
                HttpMethod.GET,
                rawJsonAuthEntity("expired.invalid.jwt", null),
                Map.class
        );
        assertThat(flavorResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        // review_count=2 (short + pending long), app_scored=1, external_scored=1, user_review_count=2, ai=1
        assertThat(((Number) flavorResp.getBody().get("review_count")).longValue()).isEqualTo(2L);
        assertThat(((Number) flavorResp.getBody().get("app_scored_review_count")).longValue()).isEqualTo(1L);
        assertThat(((Number) flavorResp.getBody().get("external_scored_review_count")).longValue()).isEqualTo(1L);
        assertThat(((Number) flavorResp.getBody().get("user_review_count")).longValue()).isEqualTo(2L);
        assertThat(((Number) flavorResp.getBody().get("ai_evaluation_count")).longValue()).isEqualTo(1L);
        assertThat(flavorResp.getBody().get("insufficient_reviews")).isEqualTo(true); // 2 < 3
        assertThat(flavorResp.getBody().get("includes_ai")).isEqualTo(true);

        List<Map<String, Object>> axes = (List<Map<String, Object>>) flavorResp.getBody().get("axes");
        assertThat(axes).hasSize(15);
        Map<String, Object> peat = axes.stream().filter(a -> "peat_smoky".equals(a.get("axis"))).findFirst().orElseThrow();
        // (9 + 7 + 8) / 3 = 8.0
        assertThat(((Number) peat.get("average")).doubleValue()).isEqualTo(8.0);
        assertThat(((Number) peat.get("count")).longValue()).isEqualTo(3L);

        // Retry on pending long review -> 409 analysis_not_retryable
        ResponseEntity<Map> retryPending = restTemplate.exchange(
                "/v1/products/p1/reviews/me/analysis/retry",
                HttpMethod.POST,
                rawJsonAuthEntity(tokenB, null),
                Map.class
        );
        assertThat(retryPending.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(errorCode(retryPending)).isEqualTo("analysis_not_retryable");

        // Mark userB's long review failed -> retry returns 202 Accepted and resets pending + attempts=0
        jdbcClient.sql("UPDATE product_reviews SET analysis_status = 'failed', analysis_attempts = 3, analysis_error_code = 'llm_timeout' WHERE user_id = :u AND product_id = 'p1'")
                .param("u", userBId).update();
        ResponseEntity<Map> retryOk = restTemplate.exchange(
                "/v1/products/p1/reviews/me/analysis/retry",
                HttpMethod.POST,
                rawJsonAuthEntity(tokenB, null),
                Map.class
        );
        assertThat(retryOk.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        Map<String, Object> retryAnalysis = (Map<String, Object>) retryOk.getBody().get("analysis");
        assertThat(retryAnalysis.get("status")).isEqualTo("pending");
        assertThat(((Number) retryAnalysis.get("attempts")).intValue()).isZero();
        assertThat(retryAnalysis.get("error_code")).isNull();

        // Replace userA's short review -> long review increments content_version & drops short observation immediately
        ResponseEntity<Map> replaced = restTemplate.exchange(
                "/v1/products/p1/reviews/me",
                HttpMethod.PUT,
                rawJsonAuthEntity(tokenA, "{\"type\":\"long\",\"body\":\"짧은 리뷰에서 긴 리뷰로 전환해 다시 작성합니다.\"}"),
                Map.class
        );
        assertThat(replaced.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replaced.getBody().get("type")).isEqualTo("long");
        Integer contentVer = jdbcClient.sql("SELECT content_version FROM product_reviews WHERE user_id = :u AND product_id = 'p1'")
                .param("u", userAId).query(Integer.class).single();
        assertThat(contentVer).isEqualTo(2);
        Long remainingShortObs = jdbcClient.sql("""
                SELECT COUNT(*) FROM flavor_observations fo
                JOIN product_reviews r ON r.id = fo.review_id
                WHERE r.user_id = :u AND r.product_id = 'p1'
                """).param("u", userAId).query(Long.class).single();
        assertThat(remainingShortObs).isZero();

        // Paginate product reviews (limit=1 -> 2 pages)
        List<String> reviewIds = new ArrayList<>();
        String cursor = null;
        do {
            String url = "/v1/products/p1/reviews?limit=1" + (cursor != null ? "&cursor=" + cursor : "");
            ResponseEntity<Map> page = restTemplate.getForEntity(url, Map.class);
            assertThat(page.getStatusCode()).isEqualTo(HttpStatus.OK);
            for (Map<String, Object> item : (List<Map<String, Object>>) page.getBody().get("items")) {
                reviewIds.add((String) item.get("id"));
                assertThat(item.get("product")).isNull();
            }
            cursor = (String) page.getBody().get("next_cursor");
        } while (cursor != null);
        assertThat(reviewIds).hasSize(2);

        // GET /v1/users/me/reviews includes product info
        ResponseEntity<Map> myReviews = restTemplate.exchange(
                "/v1/users/me/reviews", HttpMethod.GET, rawJsonAuthEntity(tokenA, null), Map.class);
        assertThat(myReviews.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> myItems = (List<Map<String, Object>>) myReviews.getBody().get("items");
        assertThat(myItems).hasSize(1);
        assertThat(((Map<String, Object>) myItems.get(0).get("product")).get("id")).isEqualTo("p1");

        // Deactivate p1 -> owner can still GET /reviews/me and DELETE /reviews/me (204)
        jdbcClient.sql("UPDATE products SET is_active = false WHERE id = 'p1'").update();
        ResponseEntity<Map> myRevInactive = restTemplate.exchange(
                "/v1/products/p1/reviews/me", HttpMethod.GET, rawJsonAuthEntity(tokenA, null), Map.class);
        assertThat(myRevInactive.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<Void> delInactive = restTemplate.exchange(
                "/v1/products/p1/reviews/me", HttpMethod.DELETE, rawJsonAuthEntity(tokenA, null), Void.class);
        assertThat(delInactive.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    @SuppressWarnings("unchecked")
    void recommendationsCacheEvictionOnCommitAndTasteReportTrendComparison() {
        // Seed observations on p1 and p2 (similar peated whiskies)
        seedExternalObs("p1", 2, 7, 8, 9, 5);
        seedExternalObs("p2", 2, 7, 8, 8, 5);

        jdbcClient.sql("UPDATE products SET image_url = 'https://img.example/p2.webp' WHERE id = 'p2'").update();

        // 1. Recommendation request warms TasteSpace L1 cache
        ResponseEntity<Map> rec1 = restTemplate.getForEntity("/v1/products/p1/recommendations?limit=5", Map.class);
        assertThat(rec1.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rec1.getBody().get("status")).isEqualTo("ok");
        List<Map<String, Object>> items1 = (List<Map<String, Object>>) rec1.getBody().get("items");
        assertThat(items1).hasSize(1);
        assertThat(((Map<String, Object>) items1.get(0).get("product")).get("id")).isEqualTo("p2");
        assertThat(((Map<String, Object>) items1.get(0).get("product")).get("image_url"))
                .isEqualTo("https://img.example/p2.webp");
        assertThat(items1.get(0).get("rank_score")).isNotNull();

        // 2. Creating a matching short review on p3 MUST evict tasteSpace cache AFTER_COMMIT so p3 immediately appears!
        ResponseEntity<Map> p3Rev = restTemplate.exchange(
                "/v1/products/p3/reviews",
                HttpMethod.POST,
                rawJsonAuthEntity(tokenA, "{\"type\":\"short\",\"scores\":{\"sweet\":2,\"body\":7,\"finish\":8,\"peat_smoky\":9,\"spicy\":5}}"),
                Map.class
        );
        assertThat(p3Rev.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        ResponseEntity<Map> rec2 = restTemplate.getForEntity("/v1/products/p1/recommendations?limit=5", Map.class);
        assertThat(rec2.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> items2 = (List<Map<String, Object>>) rec2.getBody().get("items");
        assertThat(items2).extracting(i -> ((Map<String, Object>) i.get("product")).get("id"))
                .containsExactlyInAnyOrder("p2", "p3");
        assertThat(items2).extracting(i -> ((Map<String, Object>) i.get("product")).get("image_url"))
                .containsExactlyInAnyOrder("https://img.example/p2.webp", null);
        assertThat(items2).allSatisfy(i ->
                assertThat((Map<String, Object>) i.get("product")).containsKey("image_url"));

        // 3. Taste Report: < 3 flavored products -> enough_data=false
        seedTasted(userAId, "p1", "2026-01-01T10:00:00Z");
        seedTasted(userAId, "p2", "2026-01-02T10:00:00Z");
        ResponseEntity<Map> reportSmall = restTemplate.exchange(
                "/v1/users/me/taste-report", HttpMethod.GET, rawJsonAuthEntity(tokenA, null), Map.class);
        assertThat(reportSmall.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(reportSmall.getBody().get("enough_data")).isEqualTo(false);
        assertThat((List<?>) reportSmall.getBody().get("axes")).isEmpty();
        assertThat(reportSmall.getBody().get("summary_text")).isNull();

        // 4. Add 4 more flavored products (total 6) with shift from smoky/peat -> sweet/fruity for trend_text
        // Using POST /reviews verifies AFTER_COMMIT cache eviction automatically updates taste-report too!
        assertThat(restTemplate.exchange("/v1/products/p4/reviews", HttpMethod.POST,
                rawJsonAuthEntity(tokenA, "{\"type\":\"short\",\"scores\":{\"sweet\":9,\"body\":5,\"finish\":6,\"peat_smoky\":0,\"spicy\":2}}"),
                Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(restTemplate.exchange("/v1/products/p5/reviews", HttpMethod.POST,
                rawJsonAuthEntity(tokenA, "{\"type\":\"short\",\"scores\":{\"sweet\":9,\"body\":5,\"finish\":6,\"peat_smoky\":0,\"spicy\":2}}"),
                Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(restTemplate.exchange("/v1/products/p6/reviews", HttpMethod.POST,
                rawJsonAuthEntity(tokenA, "{\"type\":\"short\",\"scores\":{\"sweet\":9,\"body\":5,\"finish\":6,\"peat_smoky\":0,\"spicy\":2}}"),
                Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        seedTasted(userAId, "p3", "2026-01-03T10:00:00Z");
        seedTasted(userAId, "p4", "2026-01-04T10:00:00Z");
        seedTasted(userAId, "p5", "2026-01-05T10:00:00Z");
        seedTasted(userAId, "p6", "2026-01-06T10:00:00Z");

        ResponseEntity<Map> reportFull = restTemplate.exchange(
                "/v1/users/me/taste-report", HttpMethod.GET, rawJsonAuthEntity(tokenA, null), Map.class);
        assertThat(reportFull.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(reportFull.getBody().get("enough_data")).isEqualTo(true);
        assertThat(((Number) reportFull.getBody().get("flavor_product_count")).longValue()).isEqualTo(6L);
        assertThat((String) reportFull.getBody().get("summary_text")).contains("수준이 상대적으로 높아요");
        assertThat((String) reportFull.getBody().get("trend_text")).isNotBlank();
        assertThat((List<?>) reportFull.getBody().get("earlier_top_axes")).isNotEmpty();
        assertThat((List<?>) reportFull.getBody().get("recent_top_axes")).isNotEmpty();
        assertThat((List<?>) reportFull.getBody().get("recent")).hasSize(5); // capped at RECENT_LIMIT=5

        // 5. Rolled-back failed create (duplicate 409) must NOT advance cache generation
        long genBeforeRollback = tasteSpaceCacheService.currentGeneration();
        ResponseEntity<Map> dupErr = restTemplate.exchange(
                "/v1/products/p4/reviews", HttpMethod.POST,
                rawJsonAuthEntity(tokenA, "{\"type\":\"short\",\"scores\":{\"sweet\":5}}"), Map.class);
        assertThat(dupErr.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(tasteSpaceCacheService.currentGeneration()).isEqualTo(genBeforeRollback);

        // 6. Binary-exact Python round() parity on /flavor: sum=107, count=40 -> 2.675 -> 2.67
        // 39 * 2 + 1 * 29 impossible (max 10), so use 17 * 3 + 23 * 2 = 51+46=97; 27*3 + 13*2 = 81+26 = 107!
        jdbcClient.sql("""
                INSERT INTO flavor_observations
                    (id, product_id, source_type, source_key, sweet, model_name, prompt_version, created_at, updated_at)
                SELECT
                    gen_random_uuid(), 'p6', 'product_ai', 'round_test_' || g,
                    CASE WHEN g <= 27 THEN 3 ELSE 2 END,
                    'claude-opus-5-5', 'v2', NOW(), NOW()
                FROM generate_series(1, 40) AS g
                """).update();
        // Remove p6's short review (sweet=9) first so only the 40 rows (sum=107, count=40) remain
        restTemplate.exchange("/v1/products/p6/reviews/me", HttpMethod.DELETE, rawJsonAuthEntity(tokenA, null), Void.class);
        ResponseEntity<Map> roundFlavor = restTemplate.getForEntity("/v1/products/p6/flavor", Map.class);
        assertThat(roundFlavor.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> roundAxes = (List<Map<String, Object>>) roundFlavor.getBody().get("axes");
        Map<String, Object> sweetAxis = roundAxes.stream().filter(a -> "sweet".equals(a.get("axis"))).findFirst().orElseThrow();
        assertThat(((Number) sweetAxis.get("count")).longValue()).isEqualTo(40L);
        assertThat(((Number) sweetAxis.get("average")).doubleValue()).isEqualTo(2.67);
    }

    @Test
    @SuppressWarnings("unchecked")
    void linkedProductsShareFlavorDataAndNeverRecommendEachOther() {
        insertProduct("p1_dup", "Ardbeg 10 Year Old", "", "위스키", "스코틀랜드", 46.0, true);
        insertProduct("p2_dup", "Laphroaig 10 Year Old", "", "위스키", "스코틀랜드", 43.0, true);
        seedExternalObs("p1", 2, 8, 8, 9, 5);
        seedExternalObs("p2", 2, 8, 8, 9, 5);
        seedExternalObs("p2_dup", 4, 8, 8, 9, 5);

        // 연결 전: 평가가 없는 쪽은 추천이 비고, 같은 술(p2, p2_dup)이 추천에 겹쳐 나온다
        assertThat(recommendationStatus("p1_dup")).isEqualTo("insufficient_flavor_data");
        assertThat(recommendedIds("p1")).containsExactlyInAnyOrder("p2", "p2_dup");

        jdbcClient.sql("""
                INSERT INTO product_groups (product_id, group_id)
                VALUES ('p1', 'p1'), ('p1_dup', 'p1'), ('p2', 'p2'), ('p2_dup', 'p2')
                """).update();
        tasteSpaceCacheService.evictAll();

        assertThat(recommendationStatus("p1_dup")).isEqualTo("ok");
        assertThat(recommendedIds("p1_dup")).containsExactly("p2");
        assertThat(recommendedIds("p1")).containsExactly("p2");
        assertThat(recommendedIds("p2_dup")).containsExactly("p1");

        Map<String, Object> flavor = restTemplate.getForEntity("/v1/products/p2/flavor", Map.class).getBody();
        assertThat(flavor.get("product_id")).isEqualTo("p2");
        assertThat(((Number) flavor.get("external_scored_review_count")).longValue()).isEqualTo(2L);
        Map<String, Object> sweet = ((List<Map<String, Object>>) flavor.get("axes")).stream()
                .filter(axis -> "sweet".equals(axis.get("axis"))).findFirst().orElseThrow();
        assertThat(((Number) sweet.get("average")).doubleValue()).isEqualTo(3.0);

        // 대표 상품이 비활성화돼도 남은 상품으로 동작하고, 비활성 상품의 평가는 빠진다
        jdbcClient.sql("UPDATE products SET is_active = false WHERE id = 'p2'").update();
        tasteSpaceCacheService.evictAll();
        assertThat(recommendedIds("p1_dup")).containsExactly("p2_dup");
        Map<String, Object> remaining = restTemplate.getForEntity("/v1/products/p2_dup/flavor", Map.class).getBody();
        assertThat(((Number) remaining.get("external_scored_review_count")).longValue()).isEqualTo(1L);
    }

    /** V13: 원문이 없는 외부 리뷰 점수는 출처의 리뷰 식별자로 넣고, 사용자 리뷰로 센다. */
    @Test
    void externalScoresWithoutTextCountAsUserReviews() {
        for (int i = 1; i <= 3; i++) {
            insertScore("p1", "external_review", null, "site:" + i);
        }
        insertScore("p2", "external_review", null, "site:4");

        Map<String, Object> flavor = restTemplate.getForEntity("/v1/products/p1/flavor", Map.class).getBody();
        assertThat(flavor).containsEntry("external_scored_review_count", 3).containsEntry("user_review_count", 3)
                .containsEntry("ai_evaluation_count", 0).containsEntry("insufficient_reviews", false);
        assertThat(recommendedIds("p1")).containsExactly("p2");

        assertThatThrownBy(() -> insertScore("p3", "external_review", null, "site:1"))
                .as("같은 리뷰를 두 번 넣을 수 없다").isInstanceOf(DuplicateKeyException.class);
        seedExternalObs("p3", 2, 7, 8, 8, 5);
        jdbcClient.sql("DELETE FROM flavor_observations WHERE product_id = 'p3'").update();
        assertThatThrownBy(() -> insertScore("p3", "external_review", "ext_p3", "site:5"))
                .as("원문과 식별자를 함께 넣을 수 없다").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertScore("p3", "external_review", null, null))
                .as("출처가 없는 점수는 넣을 수 없다").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertScore("p3", "product_ai", null, null))
                .as("AI 평가의 식별자는 여전히 필요하다").isInstanceOf(DataIntegrityViolationException.class);
    }

    private void insertScore(String productId, String sourceType, String externalReviewId, String sourceKey) {
        jdbcClient.sql("""
                INSERT INTO flavor_observations (product_id, source_type, external_review_id, source_key,
                                                 sweet, body, finish, peat_smoky, model_name, prompt_version)
                VALUES (:productId, :sourceType, :externalReviewId, :sourceKey, 2, 7, 8, 9, 'claude-opus-5-5', 'v4')
                """)
                .param("productId", productId)
                .param("sourceType", sourceType)
                .param("externalReviewId", externalReviewId, Types.VARCHAR)
                .param("sourceKey", sourceKey, Types.VARCHAR)
                .update();
    }

    @Test
    void productsWithPhotoOrKoreanNameComeSlightlyFirst() {
        for (String productId : List.of("p1", "p2", "p3")) {
            seedExternalObs(productId, 2, 7, 8, 8, 5);
        }
        assertThat(recommendedIds("p1")).containsExactly("p2", "p3");

        jdbcClient.sql("UPDATE products SET name_ko = '야마자키 12년' WHERE id = 'p3'").update();
        tasteSpaceCacheService.evictAll();
        assertThat(recommendedIds("p1")).containsExactly("p3", "p2");

        jdbcClient.sql("UPDATE products SET image_url = 'https://img.example/p2.webp' WHERE id = 'p2'").update();
        tasteSpaceCacheService.evictAll();
        assertThat(recommendedIds("p1")).containsExactly("p2", "p3");

        // 스냅샷을 새로 읽기 전에 내린 상품은 바로 빠진다.
        jdbcClient.sql("UPDATE products SET is_active = false WHERE id = 'p2'").update();
        assertThat(recommendedIds("p1")).containsExactly("p3");
    }

    /** 품종으로 정한 종류가 추천까지 이어진다. 묶음이면 대표 상품의 품종을 본다. */
    @Test
    void wineOfTheSameKindComesSlightlyFirst() {
        for (String productId : List.of("p1", "p2", "p3", "p4")) {
            seedExternalObs(productId, 2, 7, 8, 8, 5);
        }
        jdbcClient.sql("UPDATE products SET category = '와인', variety = '샤르도네' WHERE id IN ('p2', 'p4')").update();
        jdbcClient.sql("UPDATE products SET category = '와인', variety = '피노 누아' WHERE id = 'p1'").update();
        jdbcClient.sql("UPDATE products SET category = '와인', variety = 'Merlot' WHERE id = 'p3'").update();
        tasteSpaceCacheService.evictAll();
        assertThat(recommendedIds("p1")).containsExactly("p3", "p2", "p4");
        assertThat(recommendedIds("p4")).containsExactly("p2", "p1", "p3");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> recommendations(String productId) {
        ResponseEntity<Map> response = restTemplate.getForEntity(
                "/v1/products/" + productId + "/recommendations", Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    private String recommendationStatus(String productId) {
        return (String) recommendations(productId).get("status");
    }

    @SuppressWarnings("unchecked")
    private List<String> recommendedIds(String productId) {
        return ((List<Map<String, Object>>) recommendations(productId).get("items")).stream()
                .map(item -> (String) ((Map<String, Object>) item.get("product")).get("id"))
                .toList();
    }

    private void seedExternalObs(String productId, int sweet, int body, int finish, int peat, int spicy) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        String extId = "ext_" + productId;
        jdbcClient.sql("""
                INSERT INTO external_reviews (id, product_id, source, text_type, body)
                VALUES (:extId, :pid, 'connosr', 'user_review', 'Seeded tasting note for parity test.')
                """)
                .param("extId", extId)
                .param("pid", productId)
                .update();
        jdbcClient.sql("""
                INSERT INTO flavor_observations
                    (id, product_id, source_type, external_review_id,
                     sweet, body, finish, peat_smoky, spicy, model_name, prompt_version, created_at, updated_at)
                VALUES
                    (:id, :pid, 'external_review', :extId,
                     :sweet, :body, :finish, :peat, :spicy, 'claude-opus-5-5', 'v2', :now, :now)
                """)
                .param("id", UUID.randomUUID())
                .param("pid", productId)
                .param("extId", extId)
                .param("sweet", sweet)
                .param("body", body)
                .param("finish", finish)
                .param("peat", peat)
                .param("spicy", spicy)
                .param("now", now)
                .update();
    }

    private void seedTasted(String userId, String productId, String isoTs) {
        OffsetDateTime ts = OffsetDateTime.parse(isoTs);
        jdbcClient.sql("""
                INSERT INTO user_products (user_id, product_id, is_favorite, tasted_at, created_at, updated_at)
                VALUES (:uid, :pid, false, :ts, :ts, :ts)
                """)
                .param("uid", userId)
                .param("pid", productId)
                .param("ts", ts)
                .update();
    }

    private HttpEntity<String> rawJsonAuthEntity(String token, String jsonBody) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>(jsonBody, headers);
    }

    @SuppressWarnings("unchecked")
    private String errorCode(ResponseEntity<Map> response) {
        assertThat(response.getBody()).isNotNull();
        Map<String, Object> err = (Map<String, Object>) response.getBody().get("error");
        assertThat(err).isNotNull();
        return (String) err.get("code");
    }
}
