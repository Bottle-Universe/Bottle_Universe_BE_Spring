package app.bottleuniverse.integration;

import app.bottleuniverse.auth.entity.User;
import app.bottleuniverse.auth.repository.UserRepository;
import app.bottleuniverse.auth.security.JwtTokenProvider;
import app.bottleuniverse.infra.ai.PythonAiGateway;
import app.bottleuniverse.lookup.CatalogTermStatsRefresher;
import app.bottleuniverse.lookup.LookupModels;
import app.bottleuniverse.support.PostgresRedisTestcontainersBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * App Store 가이드라인 1.2 대응 검증:
 * 웹 보완(WEB_ENRICH) 모델이 사용자 입력 원문을 그대로 되돌려주더라도 공용 카탈로그
 * ({@code products}, {@code product_sources}, {@code product_term_stats})에는 어떤 행도 저장되지 않으며,
 * 요청한 사용자 응답({@code Cache-Control: no-store}, {@code persisted=false}, {@code user:web_*})으로만 반환되고
 * 다른 사용자의 조회·도감·상세·스캔 이력에 절대 나타나지 않음을 증명한다.
 */
class WebEnrichIsolationIntegrationTest extends PostgresRedisTestcontainersBase {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private CatalogTermStatsRefresher termStatsRefresher;

    @MockitoBean
    private PythonAiGateway aiGateway;

    private String userAToken;
    private String userBToken;

    @BeforeEach
    void setUp() {
        jdbcClient.sql("DELETE FROM product_flavors").update();
        jdbcClient.sql("DELETE FROM flavor_models").update();
        jdbcClient.sql("DELETE FROM product_sources").update();
        jdbcClient.sql("DELETE FROM flavor_observations").update();
        jdbcClient.sql("DELETE FROM external_reviews").update();
        jdbcClient.sql("DELETE FROM product_reviews").update();
        jdbcClient.sql("DELETE FROM scan_histories").update();
        jdbcClient.sql("DELETE FROM user_products").update();
        jdbcClient.sql("DELETE FROM products").update();
        jdbcClient.sql("DELETE FROM users").update();
        reset(aiGateway);

        User userA = User.createSocialUser("usera-enrich@gmail.com", "EnrichUserA", "enrichusera", null);
        User userB = User.createSocialUser("userb-enrich@gmail.com", "EnrichUserB", "enrichuserb", null);
        userRepository.saveAll(List.of(userA, userB));
        userAToken = jwtTokenProvider.issueAccessToken(userA.getId()).token();
        userBToken = jwtTokenProvider.issueAccessToken(userB.getId()).token();

        jdbcClient.sql("""
                INSERT INTO products
                    (id, name, brand, category, country, region, abv, attributes, source, is_active,
                     search_text, doc_tokens, search_tokens)
                VALUES
                    ('w_seed1', 'Lagavulin 16', 'Lagavulin', '위스키', '스코틀랜드', 'Islay', 43.0,
                     '{"producer":"Lagavulin","age":16}'::jsonb, 'gold', true,
                     'lagavulin 16 islay', ARRAY['lagavulin','16','islay'], ARRAY['lagavulin','16','islay'])
                """).update();
        jdbcClient.sql("REFRESH MATERIALIZED VIEW product_term_stats").update();
    }

    @Test
    @SuppressWarnings("unchecked")
    void webEnrichedResultNeverWritesSharedCatalogOrLeaksToOtherUsersEvenWhenModelEchoesUserInput() {
        // Model echoes user-typed text verbatim into name/brand/description
        String echoedInput = "UserSecretEchoText999";
        LookupModels.CatalogProductRecord echoedCandidate = new LookupModels.CatalogProductRecord(
                "",
                echoedInput + " Single Malt",
                echoedInput,
                "위스키",
                "",
                46.0,
                "스코틀랜드",
                "Islay",
                "Description echoing " + echoedInput,
                Map.of("producer", echoedInput, "cask", "UserSecretCask999", "web_confidence", 0.9),
                "web",
                null
        );
        when(aiGateway.enrichProduct(any())).thenReturn(Optional.of(echoedCandidate));

        // 1. User A calls /lookup -> receives ephemeral ENRICHED response (Cache-Control: no-store, persisted=false)
        ResponseEntity<Map> respA = restTemplate.postForEntity(
                "/lookup",
                Map.of("producer", echoedInput, "expression", "Single Malt", "web_search", true),
                Map.class
        );
        assertThat(respA.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(respA.getHeaders().getCacheControl()).contains("no-store");
        assertThat(respA.getBody().get("status")).isEqualTo("ENRICHED");
        assertThat(respA.getBody().get("persisted")).isEqualTo(false);
        Map<String, Object> prodA = (Map<String, Object>) respA.getBody().get("product");
        String ephemeralId = (String) prodA.get("id");
        assertThat(ephemeralId).startsWith("user:web_");
        assertThat((Map<String, Object>) prodA.get("attributes")).doesNotContainKey("cask");

        // 2. Repeated lookup succeeds identically without any re-registration / DB conflict
        ResponseEntity<Map> respA2 = restTemplate.postForEntity(
                "/lookup",
                Map.of("producer", echoedInput, "expression", "Single Malt", "web_search", true),
                Map.class
        );
        assertThat(respA2.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Map<String, Object>) respA2.getBody().get("product")).get("id")).isEqualTo(ephemeralId);

        // 3. ZERO writes occurred to products, product_sources, or product_term_stats
        termStatsRefresher.refreshNowConcurrently();
        assertThat(jdbcClient.sql("SELECT count(*) FROM products").query(Long.class).single()).isEqualTo(1L);
        assertThat(jdbcClient.sql("SELECT count(*) FROM product_sources").query(Long.class).single()).isZero();
        assertThat(jdbcClient.sql("SELECT count(*) FROM product_term_stats WHERE token = :t")
                .param("t", echoedInput.toLowerCase()).query(Long.class).single()).isZero();

        // 4. Another user searching via /lookup, dogam search, and recommendations NEVER sees User A's text
        when(aiGateway.enrichProduct(any())).thenReturn(Optional.empty());
        ResponseEntity<Map> respB = restTemplate.postForEntity(
                "/lookup",
                Map.of("producer", echoedInput, "expression", "Single Malt", "web_search", true),
                Map.class
        );
        assertThat(respB.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(respB.getBody().get("status")).isEqualTo("MISS");

        ResponseEntity<Map> dogamSearch = restTemplate.getForEntity(
                "/v1/dogam/countries/826/products?q=" + echoedInput, Map.class);
        assertThat(dogamSearch.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<?>) dogamSearch.getBody().get("items")).isEmpty();

        ResponseEntity<Map> dogamAll = restTemplate.getForEntity(
                "/v1/dogam/countries/826/products", Map.class);
        assertThat(dogamAll.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<?>) dogamAll.getBody().get("items")).hasSize(1);

        ResponseEntity<Map> recForSeed = restTemplate.getForEntity(
                "/v1/products/w_seed1/recommendations", Map.class);
        assertThat(recForSeed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(String.valueOf(recForSeed.getBody())).doesNotContain(echoedInput).doesNotContain(ephemeralId);

        assertThat(restTemplate.getForEntity("/v1/products/" + ephemeralId + "/recommendations", Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);

        // 5. Public detail, server collection, favorite, and review endpoints all cleanly return 404 product_not_found for ephemeral ID
        assertThat(restTemplate.getForEntity("/v1/products/" + ephemeralId, Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);

        HttpHeaders authA = new HttpHeaders();
        authA.setBearerAuth(userAToken);
        authA.setContentType(MediaType.APPLICATION_JSON);

        ResponseEntity<Map> tastedResp = restTemplate.exchange(
                "/v1/users/me/products/" + ephemeralId + "/tasted",
                HttpMethod.PUT, new HttpEntity<>("{}", authA), Map.class);
        assertThat(tastedResp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(((Map<?, ?>) tastedResp.getBody().get("error")).get("code")).isEqualTo("product_not_found");

        ResponseEntity<Map> favResp = restTemplate.exchange(
                "/v1/users/me/products/" + ephemeralId + "/favorite",
                HttpMethod.PUT, new HttpEntity<>(authA), Map.class);
        assertThat(favResp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        ResponseEntity<Map> reviewResp = restTemplate.exchange(
                "/v1/products/" + ephemeralId + "/reviews",
                HttpMethod.POST,
                new HttpEntity<>("{\"type\":\"short\",\"scores\":{\"peat_smoky\":8}}", authA),
                Map.class);
        assertThat(reviewResp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // 6. Authenticated /scan of the same bottle does not search the web and saves scan history ONLY for User A
        when(aiGateway.extractLabel(any(), any(), any())).thenReturn(
                new LookupModels.LabelExtraction(echoedInput, null, "Single Malt", null, 46.0, null, null, "위스키", null, 0.9)
        );
        when(aiGateway.enrichProduct(any())).thenReturn(Optional.of(echoedCandidate));
        clearInvocations(aiGateway);

        HttpHeaders mpA = new HttpHeaders();
        mpA.setBearerAuth(userAToken);
        mpA.setContentType(MediaType.MULTIPART_FORM_DATA);
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("producer", echoedInput);

        ResponseEntity<Map> scanA = restTemplate.exchange(
                "/scan", HttpMethod.POST, new HttpEntity<>(form, mpA), Map.class);
        assertThat(scanA.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(scanA.getHeaders().getCacheControl()).contains("no-store");
        assertThat(scanA.getBody().get("scan_id")).isNotNull();
        assertThat(((Map<?, ?>) scanA.getBody().get("result")).get("status")).isEqualTo("MISS");
        verify(aiGateway, never()).enrichProduct(any());

        // Shared products still untouched; scan_histories has 1 private row with matched_product_id IS NULL
        assertThat(jdbcClient.sql("SELECT count(*) FROM products").query(Long.class).single()).isEqualTo(1L);
        assertThat(jdbcClient.sql("SELECT count(*) FROM scan_histories WHERE result_status = 'MISS' AND matched_product_id IS NULL")
                .query(Long.class).single()).isEqualTo(1L);

        // User B's scan history does NOT include User A's scan
        HttpHeaders authB = new HttpHeaders();
        authB.setBearerAuth(userBToken);
        ResponseEntity<Map> scansB = restTemplate.exchange(
                "/v1/users/me/scans", HttpMethod.GET, new HttpEntity<>(authB), Map.class);
        assertThat(scansB.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<?>) scansB.getBody().get("items")).isEmpty();
    }
}
