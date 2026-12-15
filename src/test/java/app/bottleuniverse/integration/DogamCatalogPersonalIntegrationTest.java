package app.bottleuniverse.integration;

import app.bottleuniverse.auth.entity.User;
import app.bottleuniverse.auth.repository.UserRepository;
import app.bottleuniverse.auth.security.JwtTokenProvider;
import app.bottleuniverse.support.PostgresRedisTestcontainersBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class DogamCatalogPersonalIntegrationTest extends PostgresRedisTestcontainersBase {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private CacheManager cacheManager;

    private String userAId;
    private String tokenA;
    private String userBId;
    private String tokenB;

    @BeforeEach
    void setUp() {
        jdbcClient.sql("DELETE FROM scan_histories").update();
        jdbcClient.sql("DELETE FROM user_products").update();
        jdbcClient.sql("DELETE FROM product_reviews").update();
        jdbcClient.sql("DELETE FROM products").update();
        jdbcClient.sql("DELETE FROM users").update();

        Cache dogamCache = cacheManager.getCache("dogamSummary");
        if (dogamCache != null) {
            dogamCache.clear();
        }

        User userA = User.createSocialUser("dogam_a@example.com", "도감유저A", "도감유저a", null);
        userRepository.save(userA);
        userAId = userA.getId();
        tokenA = jwtTokenProvider.issueAccessToken(userAId).token();

        User userB = User.createSocialUser("dogam_b@example.com", "도감유저B", "도감유저b", null);
        userRepository.save(userB);
        userBId = userB.getId();
        tokenB = jwtTokenProvider.issueAccessToken(userBId).token();

        seedCatalog();
    }

    private void seedCatalog() {
        insertProduct("uk_1", "Ardbeg 10", "Ardbeg", "위스키", "스코틀랜드", "Islay", 46.0,
                "https://www.connosr.com/image/ardbeg10.jpg", true);
        insertProduct("uk_2", "Lagavulin 16", "Lagavulin", "위스키", "영국", "Islay", 43.0,
                "https://www.connosr.com/image/lagavulin16.png", true);
        insertProduct("uk_3", "Fuller's London Pride", "Fuller's", "맥주", "잉글랜드", "London", 4.7,
                null, true);
        insertProduct("uk_4", "100% Wild_Peat \\ Malt", "Wild", "위스키", "GB", "Campbeltown", 50.0,
                null, true);
        insertProduct("uk_inactive", "Hidden Cask", "Secret", "위스키", "스코틀랜드", "Speyside", 55.0,
                null, false);
        insertProduct("jp_1", "Yamazaki 12", "Suntory", "위스키", "일본", "Kyoto", 43.0,
                "https://example.com/other.jpg", true);
        insertProduct("fr_1", "Chateau Margaux", "Margaux", "와인", "프랑스", "Bordeaux", 13.5,
                null, true);
        insertProduct("unknown_country", "Mystery Spirit", "Unknown", "위스키", "화성", "Olympus", 40.0,
                null, true);
    }

    private void insertProduct(
            String id, String name, String brand, String category,
            String country, String region, Double abv, String imageUrl, boolean active
    ) {
        jdbcClient.sql("""
                INSERT INTO products (id, name, brand, category, country, region, abv, image_url, source, is_active)
                VALUES (:id, :name, :brand, :category, :country, :region, :abv, :imageUrl, 'gold', :active)
                """)
                .param("id", id)
                .param("name", name)
                .param("brand", brand)
                .param("category", category)
                .param("country", country)
                .param("region", region)
                .param("abv", abv)
                .param("imageUrl", imageUrl)
                .param("active", active)
                .update();
    }

    @Test
    @SuppressWarnings("unchecked")
    void dogamCountriesAggregatesAliasesExcludesInactiveAndRespectsOptionalAuth() {
        // Anonymous request: tasted fields must be null
        ResponseEntity<Map> anonResp = restTemplate.getForEntity("/v1/dogam/countries", Map.class);
        assertThat(anonResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> anonBody = anonResp.getBody();
        assertThat(anonBody).isNotNull();
        assertThat(((Number) anonBody.get("country_count")).intValue()).isEqualTo(3); // UK(826), JP(392), FR(250)
        assertThat(((Number) anonBody.get("product_total")).longValue()).isEqualTo(6L); // 4 UK + 1 JP + 1 FR
        assertThat(anonBody.get("tasted_country_count")).isNull();

        List<Map<String, Object>> countries = (List<Map<String, Object>>) anonBody.get("countries");
        assertThat(countries).hasSize(3);
        Map<String, Object> uk = countries.get(0);
        assertThat(uk.get("iso")).isEqualTo("826");
        assertThat(uk.get("code")).isEqualTo("GB");
        assertThat(((Number) uk.get("total")).longValue()).isEqualTo(4L);
        assertThat(uk.get("tasted")).isNull();
        assertThat(uk.get("tasted_categories")).isNull();

        // Mark uk_1 tasted by userA
        ResponseEntity<Map> tastedResp = restTemplate.exchange(
                "/v1/users/me/products/uk_1/tasted",
                HttpMethod.PUT,
                authEntity(tokenA, null),
                Map.class
        );
        assertThat(tastedResp.getStatusCode()).isEqualTo(HttpStatus.OK);

        // Authenticated request: tasted fields populated
        ResponseEntity<Map> authResp = restTemplate.exchange(
                "/v1/dogam/countries",
                HttpMethod.GET,
                authEntity(tokenA, null),
                Map.class
        );
        assertThat(authResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) authResp.getBody().get("tasted_country_count")).longValue()).isEqualTo(1L);
        List<Map<String, Object>> authCountries = (List<Map<String, Object>>) authResp.getBody().get("countries");
        assertThat(((Number) authCountries.get(0).get("tasted")).longValue()).isEqualTo(1L);

        // Optional Auth rule: invalid Bearer token MUST return 401 invalid_access_token
        ResponseEntity<Map> badTokenResp = restTemplate.exchange(
                "/v1/dogam/countries",
                HttpMethod.GET,
                authEntity("not.a.valid.jwt", null),
                Map.class
        );
        assertThat(badTokenResp.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(errorCode(badTokenResp)).isEqualTo("invalid_access_token");
    }

    @Test
    @SuppressWarnings("unchecked")
    void dogamCountryProductsSupportsCategorySearchEscapingPaginationAndTastedOnly() {
        // Paginate all 4 UK products with limit=2
        List<String> collectedIds = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            String url = "/v1/dogam/countries/826/products?limit=2" + (cursor != null ? "&cursor=" + cursor : "");
            ResponseEntity<Map> pageResp = restTemplate.getForEntity(url, Map.class);
            assertThat(pageResp.getStatusCode()).isEqualTo(HttpStatus.OK);
            List<Map<String, Object>> items = (List<Map<String, Object>>) pageResp.getBody().get("items");
            for (Map<String, Object> item : items) {
                Map<String, Object> product = (Map<String, Object>) item.get("product");
                collectedIds.add((String) product.get("id"));
                assertThat(item.get("is_favorite")).isNull();
                assertThat(item.get("tasted_at")).isNull();
            }
            cursor = (String) pageResp.getBody().get("next_cursor");
            pages++;
        } while (cursor != null);

        assertThat(pages).isEqualTo(2);
        assertThat(collectedIds).containsExactly("uk_4", "uk_1", "uk_3", "uk_2");

        // Category filter
        ResponseEntity<Map> beerResp = restTemplate.getForEntity("/v1/dogam/countries/826/products?category=맥주", Map.class);
        assertThat(beerResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> beerItems = (List<Map<String, Object>>) beerResp.getBody().get("items");
        assertThat(beerItems).hasSize(1);
        assertThat(((Map<String, Object>) beerItems.get(0).get("product")).get("id")).isEqualTo("uk_3");

        // Substring search on region (case-insensitive)
        ResponseEntity<Map> islayResp = restTemplate.getForEntity("/v1/dogam/countries/826/products?q=islay", Map.class);
        assertThat(islayResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<?>) islayResp.getBody().get("items")).hasSize(2);

        // Wildcard escaping: `%`, `_`, `\` must match literally, not as SQL wildcards
        ResponseEntity<Map> escapedResp = restTemplate.getForEntity(
                "/v1/dogam/countries/826/products?q={q}",
                Map.class,
                Map.of("q", "100% Wild_Peat \\")
        );
        assertThat(escapedResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> escapedItems = (List<Map<String, Object>>) escapedResp.getBody().get("items");
        assertThat(escapedItems).hasSize(1);
        assertThat(((Map<String, Object>) escapedItems.get(0).get("product")).get("id")).isEqualTo("uk_4");

        // Invalid category -> 422 validation_error
        ResponseEntity<Map> badCat = restTemplate.getForEntity("/v1/dogam/countries/826/products?category=소주", Map.class);
        assertThat(badCat.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCode(badCat)).isEqualTo("validation_error");

        // Unknown ISO -> 404 country_not_found
        ResponseEntity<Map> badIso = restTemplate.getForEntity("/v1/dogam/countries/999/products", Map.class);
        assertThat(badIso.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(errorCode(badIso)).isEqualTo("country_not_found");

        // tasted_only=true without auth -> 401 missing_access_token
        ResponseEntity<Map> unauthTastedOnly = restTemplate.getForEntity("/v1/dogam/countries/826/products?tasted_only=true", Map.class);
        assertThat(unauthTastedOnly.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(errorCode(unauthTastedOnly)).isEqualTo("missing_access_token");

        // Invalid cursor -> 400 invalid_cursor
        ResponseEntity<Map> badCursor = restTemplate.getForEntity("/v1/dogam/countries/826/products?cursor=not-valid-base64!!!", Map.class);
        assertThat(badCursor.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(errorCode(badCursor)).isEqualTo("invalid_cursor");
    }

    @Test
    @SuppressWarnings("unchecked")
    void productDetailRespectsInactiveVisibilityAndImageProxyDefaultOff() {
        // Active product anonymous
        ResponseEntity<Map> detailAnon = restTemplate.getForEntity("/v1/products/uk_1", Map.class);
        assertThat(detailAnon.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(detailAnon.getBody().get("id")).isEqualTo("uk_1");
        assertThat(detailAnon.getBody().get("is_active")).isEqualTo(true);
        assertThat(detailAnon.getBody().get("me")).isNull();
        assertThat(detailAnon.getBody().get("image_proxy_url")).isNull();
        Map<String, Object> origin = (Map<String, Object>) detailAnon.getBody().get("origin");
        assertThat(origin.get("iso")).isEqualTo("826");
        assertThat(origin.get("name_ko")).isEqualTo("영국");
        assertThat(origin.get("name_en")).isEqualTo("United Kingdom");

        // Image proxy disabled by default -> 404 image_not_available
        ResponseEntity<Map> imageResp = restTemplate.getForEntity("/v1/products/uk_1/image", Map.class);
        assertThat(imageResp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(errorCode(imageResp)).isEqualTo("image_not_available");

        // Inactive product hidden from anonymous & unrelated user
        ResponseEntity<Map> inactiveAnon = restTemplate.getForEntity("/v1/products/uk_inactive", Map.class);
        assertThat(inactiveAnon.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(errorCode(inactiveAnon)).isEqualTo("product_not_found");

        // Owner with existing collection row CAN still view inactive product
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbcClient.sql("""
                INSERT INTO user_products (user_id, product_id, is_favorite, tasted_at, created_at, updated_at)
                VALUES (:uid, 'uk_inactive', true, NULL, :now, :now)
                """)
                .param("uid", userAId)
                .param("now", now)
                .update();

        ResponseEntity<Map> inactiveOwner = restTemplate.exchange(
                "/v1/products/uk_inactive",
                HttpMethod.GET,
                authEntity(tokenA, null),
                Map.class
        );
        assertThat(inactiveOwner.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(inactiveOwner.getBody().get("is_active")).isEqualTo(false);
        Map<String, Object> me = (Map<String, Object>) inactiveOwner.getBody().get("me");
        assertThat(me.get("is_favorite")).isEqualTo(true);
        assertThat(me.get("has_review")).isEqualTo(false);

        // User B still cannot see uk_inactive
        ResponseEntity<Map> inactiveOther = restTemplate.exchange(
                "/v1/products/uk_inactive",
                HttpMethod.GET,
                authEntity(tokenB, null),
                Map.class
        );
        assertThat(inactiveOther.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @SuppressWarnings("unchecked")
    void personalCollectionCrudTastedBatchAtomicityAndMixedKeysetPagination() {
        // Untouched active product state
        ResponseEntity<Map> initialState = restTemplate.exchange(
                "/v1/users/me/products/uk_1", HttpMethod.GET, authEntity(tokenA, null), Map.class);
        assertThat(initialState.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(initialState.getBody().get("is_favorite")).isEqualTo(false);
        assertThat(initialState.getBody().get("tasted")).isEqualTo(false);
        assertThat(initialState.getBody().get("updated_at")).isNull();

        // Missing product -> 404
        ResponseEntity<Map> missingState = restTemplate.exchange(
                "/v1/users/me/products/no_such_id", HttpMethod.GET, authEntity(tokenA, null), Map.class);
        assertThat(missingState.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // Favorite uk_1
        ResponseEntity<Map> favResp = restTemplate.exchange(
                "/v1/users/me/products/uk_1/favorite", HttpMethod.PUT, authEntity(tokenA, null), Map.class);
        assertThat(favResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(favResp.getBody().get("is_favorite")).isEqualTo(true);
        assertThat(favResp.getBody().get("tasted")).isEqualTo(false);

        // Naive tasted_at -> 422 tasted_at_timezone_required
        ResponseEntity<Map> naiveResp = restTemplate.exchange(
                "/v1/users/me/products/uk_1/tasted",
                HttpMethod.PUT,
                authEntity(tokenA, Map.of("tasted_at", "2026-01-10T12:00:00")),
                Map.class
        );
        assertThat(naiveResp.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCode(naiveResp)).isEqualTo("tasted_at_timezone_required");

        // Future > 5m -> 422 tasted_at_in_future
        String futureIso = OffsetDateTime.now(ZoneOffset.UTC).plusHours(1).toString();
        ResponseEntity<Map> futureResp = restTemplate.exchange(
                "/v1/users/me/products/uk_1/tasted",
                HttpMethod.PUT,
                authEntity(tokenA, Map.of("tasted_at", futureIso)),
                Map.class
        );
        assertThat(futureResp.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCode(futureResp)).isEqualTo("tasted_at_in_future");

        // Batch with one inactive product -> 404 & ZERO rows mutated (atomic all-or-nothing)
        ResponseEntity<Map> failedBatch = restTemplate.exchange(
                "/v1/users/me/products/tasted:batch",
                HttpMethod.POST,
                authEntity(tokenA, Map.of("items", List.of(
                        Map.of("product_id", "jp_1"),
                        Map.of("product_id", "uk_inactive")
                ))),
                Map.class
        );
        assertThat(failedBatch.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        Long jpCount = jdbcClient.sql("SELECT COUNT(*) FROM user_products WHERE user_id = :u AND product_id = 'jp_1'")
                .param("u", userAId).query(Long.class).single();
        assertThat(jpCount).isZero();

        // Batch duplicate product_id -> 422 validation_error
        ResponseEntity<Map> dupBatch = restTemplate.exchange(
                "/v1/users/me/products/tasted:batch",
                HttpMethod.POST,
                authEntity(tokenA, Map.of("items", List.of(
                        Map.of("product_id", "jp_1"),
                        Map.of("product_id", "jp_1")
                ))),
                Map.class
        );
        assertThat(dupBatch.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCode(dupBatch)).isEqualTo("validation_error");

        // Successful batch: preserves uk_1.is_favorite=true and writes identical timestamp for tie-breaker test
        String sameTs = "2026-01-15T10:00:00+09:00";
        ResponseEntity<Map> okBatch = restTemplate.exchange(
                "/v1/users/me/products/tasted:batch",
                HttpMethod.POST,
                authEntity(tokenA, Map.of("items", List.of(
                        Map.of("product_id", "uk_1", "tasted_at", sameTs),
                        Map.of("product_id", "jp_1", "tasted_at", sameTs),
                        Map.of("product_id", "fr_1", "tasted_at", "2026-01-14T10:00:00Z")
                ))),
                Map.class
        );
        assertThat(okBatch.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> batchItems = (List<Map<String, Object>>) okBatch.getBody().get("items");
        assertThat(batchItems).hasSize(3);
        assertThat(batchItems.get(0).get("product_id")).isEqualTo("uk_1");
        assertThat(batchItems.get(0).get("is_favorite")).isEqualTo(true); // preserved!
        assertThat(batchItems.get(0).get("tasted")).isEqualTo(true);

        // Mixed keyset pagination on filter=tasted: (tasted_at DESC, product_id ASC)
        // Expected order: jp_1 (2026-01-15T01:00Z), uk_1 (2026-01-15T01:00Z), fr_1 (2026-01-14T10:00Z)
        List<String> tastedOrder = new ArrayList<>();
        String cursor = null;
        do {
            String url = "/v1/users/me/products?filter=tasted&limit=2" + (cursor != null ? "&cursor=" + cursor : "");
            ResponseEntity<Map> page = restTemplate.exchange(url, HttpMethod.GET, authEntity(tokenA, null), Map.class);
            assertThat(page.getStatusCode()).isEqualTo(HttpStatus.OK);
            for (Map<String, Object> item : (List<Map<String, Object>>) page.getBody().get("items")) {
                tastedOrder.add((String) ((Map<String, Object>) item.get("product")).get("id"));
            }
            cursor = (String) page.getBody().get("next_cursor");
        } while (cursor != null);
        assertThat(tastedOrder).containsExactly("jp_1", "uk_1", "fr_1");

        // Summary: tasted=3, favorite=1, avg_abv = (46.0 + 43.0 + 13.5) / 3 = 34.166 -> 34.2
        ResponseEntity<Map> summaryResp = restTemplate.exchange(
                "/v1/users/me/products/summary", HttpMethod.GET, authEntity(tokenA, null), Map.class);
        assertThat(summaryResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Number) summaryResp.getBody().get("tasted_count")).longValue()).isEqualTo(3L);
        assertThat(((Number) summaryResp.getBody().get("favorite_count")).longValue()).isEqualTo(1L);
        assertThat(((Number) summaryResp.getBody().get("average_abv")).doubleValue()).isEqualTo(34.2);

        // Clear favorite and tasted on jp_1 -> row physically deleted
        ResponseEntity<Map> clearTasted = restTemplate.exchange(
                "/v1/users/me/products/jp_1/tasted", HttpMethod.DELETE, authEntity(tokenA, null), Map.class);
        assertThat(clearTasted.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(clearTasted.getBody().get("updated_at")).isNull();
        Long remainingJp = jdbcClient.sql("SELECT COUNT(*) FROM user_products WHERE user_id = :u AND product_id = 'jp_1'")
                .param("u", userAId).query(Long.class).single();
        assertThat(remainingJp).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void scanHistoryPaginationAndOwnerOnlyDeletion() {
        UUID scan1 = UUID.randomUUID();
        UUID scan2 = UUID.randomUUID();
        UUID scan3 = UUID.randomUUID();
        OffsetDateTime t1 = OffsetDateTime.parse("2026-01-10T10:00:00Z");
        OffsetDateTime t2 = OffsetDateTime.parse("2026-01-11T10:00:00Z");
        OffsetDateTime t3 = OffsetDateTime.parse("2026-01-12T10:00:00Z");

        insertScan(scan1, userAId, "HIT", "uk_1", 0.94, 0.88, t1);
        insertScan(scan2, userAId, "MISS", null, null, 0.45, t2);
        insertScan(scan3, userAId, "HIT", "jp_1", 0.91, 0.90, t3);

        List<String> scanIds = new ArrayList<>();
        String cursor = null;
        do {
            String url = "/v1/users/me/scans?limit=2" + (cursor != null ? "&cursor=" + cursor : "");
            ResponseEntity<Map> resp = restTemplate.exchange(url, HttpMethod.GET, authEntity(tokenA, null), Map.class);
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
            List<Map<String, Object>> items = (List<Map<String, Object>>) resp.getBody().get("items");
            for (Map<String, Object> item : items) {
                scanIds.add((String) item.get("id"));
                if (scan2.toString().equals(item.get("id"))) {
                    assertThat(item.get("matched_product")).isNull();
                } else {
                    assertThat(item.get("matched_product")).isNotNull();
                }
            }
            cursor = (String) resp.getBody().get("next_cursor");
        } while (cursor != null);

        assertThat(scanIds).containsExactly(scan3.toString(), scan2.toString(), scan1.toString());

        // User B cannot delete User A's scan -> 404 scan_not_found
        ResponseEntity<Map> otherDelete = restTemplate.exchange(
                "/v1/users/me/scans/" + scan1, HttpMethod.DELETE, authEntity(tokenB, null), Map.class);
        assertThat(otherDelete.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(errorCode(otherDelete)).isEqualTo("scan_not_found");

        // Owner delete -> 204 No Content
        ResponseEntity<Void> okDelete = restTemplate.exchange(
                "/v1/users/me/scans/" + scan1, HttpMethod.DELETE, authEntity(tokenA, null), Void.class);
        assertThat(okDelete.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        // Deleting again -> 404 scan_not_found
        ResponseEntity<Map> dupDelete = restTemplate.exchange(
                "/v1/users/me/scans/" + scan1, HttpMethod.DELETE, authEntity(tokenA, null), Map.class);
        assertThat(dupDelete.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    private void insertScan(
            UUID id, String userId, String status, String productId,
            Double matchScore, Double confidence, OffsetDateTime createdAt
    ) {
        jdbcClient.sql("""
                INSERT INTO scan_histories
                    (id, user_id, result_status, matched_product_id, extraction, candidates, match_score, extraction_confidence, created_at)
                VALUES
                    (:id, :userId, :status, :productId, '{"brand":"Ardbeg"}'::jsonb,
                     '[{"product_id":"uk_1","score":0.94}]'::jsonb, :matchScore, :confidence, :createdAt)
                """)
                .param("id", id)
                .param("userId", userId)
                .param("status", status)
                .param("productId", productId)
                .param("matchScore", matchScore)
                .param("confidence", confidence)
                .param("createdAt", createdAt)
                .update();
    }

    private HttpEntity<?> authEntity(String token, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>(body, headers);
    }

    @SuppressWarnings("unchecked")
    private String errorCode(ResponseEntity<Map> response) {
        assertThat(response.getBody()).isNotNull();
        Map<String, Object> err = (Map<String, Object>) response.getBody().get("error");
        assertThat(err).isNotNull();
        return (String) err.get("code");
    }
}
