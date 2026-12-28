package app.bottleuniverse.integration;

import app.bottleuniverse.auth.entity.User;
import app.bottleuniverse.auth.repository.UserRepository;
import app.bottleuniverse.auth.security.JwtTokenProvider;
import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.flavor.FlavorController;
import app.bottleuniverse.infra.ai.PythonAiGateway;
import app.bottleuniverse.lookup.CatalogTermStatsRefresher;
import app.bottleuniverse.lookup.HybridLookupService;
import app.bottleuniverse.lookup.LookupModels;
import app.bottleuniverse.personal.ScanHistoryService;
import app.bottleuniverse.recommend.TasteSpaceCacheService;
import app.bottleuniverse.review.LongReviewAnalysisWorker;
import app.bottleuniverse.support.PostgresRedisTestcontainersBase;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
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
import org.springframework.test.context.TestPropertySource;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase 4 통합 · 카오스 · 동시성 검증:
 * - Python AI 서비스가 완전히 중단된 상태(unreachable port 19999)에서 Resilience4j 폴백으로
 *   코어 API(/health, /lookup, /scan, /v1/dogam/countries) 100% 가용성 검증
 * - PostgreSQL GIN FTS + product_term_stats + 사전 계산된 V4 product_flavors 3D 좌표 부착 검증
 * - 비동기 CONCURRENTLY MV 갱신 검증
 * - 긴 리뷰 3단계 워커 상태 머신(Claim -> Grounding -> content_version Stale Write 차단 -> AFTER_COMMIT 캐시 무효화) 검증
 */
@TestPropertySource(properties = {
        "app.ai.python-service.base-url=http://127.0.0.1:19999",
        "app.ai.python-service.internal-token=test-token"
})
class Phase4LookupWorkerChaosIntegrationTest extends PostgresRedisTestcontainersBase {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private HybridLookupService hybridLookupService;

    @Autowired
    private CatalogTermStatsRefresher termStatsRefresher;

    @Autowired
    private LongReviewAnalysisWorker longReviewWorker;

    @Autowired
    private TasteSpaceCacheService tasteSpaceCacheService;

    @Autowired
    private ScanHistoryService scanHistoryService;

    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;

    @Autowired
    private FlavorController flavorController;

    private String userId;
    private String token;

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
        tasteSpaceCacheService.evictAll();
        circuitBreakerRegistry.getAllCircuitBreakers().forEach(CircuitBreaker::reset);

        User user = User.createSocialUser("phase4@example.com", "페이즈4유저", "페이즈4유저", null);
        userRepository.save(user);
        userId = user.getId();
        token = jwtTokenProvider.issueAccessToken(userId).token();

        seedSearchableProducts();
    }

    private void seedSearchableProducts() {
        jdbcClient.sql("""
                INSERT INTO products
                    (id, name, brand, category, country, region, abv, attributes, source, is_active,
                     search_text, doc_tokens, search_tokens)
                VALUES
                    ('w_lag16', 'Lagavulin 16', 'Lagavulin', '위스키', '스코틀랜드', 'Islay', 43.0,
                     '{"producer":"Lagavulin","age":16,"abv":43.0}'::jsonb, 'gold', true,
                     'lagavulin 16 islay', ARRAY['lagavulin','16','islay'], ARRAY['lagavulin','16','islay']),
                    ('w_laph10', 'Laphroaig 10', 'Laphroaig', '위스키', '스코틀랜드', 'Islay', 40.0,
                     '{"producer":"Laphroaig","age":10,"abv":40.0}'::jsonb, 'gold', true,
                     'laphroaig 10 islay', ARRAY['laphroaig','10','islay'], ARRAY['laphroaig','10','islay']),
                    ('s_otoko', '男山 純米大吟醸', '男山', '사케', '일본', 'Hokkaido', 16.0,
                     '{"producer":"男山","grade":"純米大吟醸","abv":16.0}'::jsonb, 'gold', true,
                     '男山 純米大吟醸 hokkaido', ARRAY['男山','純米大吟醸','hokkaido'], ARRAY['男山','純米大吟醸','hokkaido'])
                """).update();

        // Populate V4 precomputed 3D coordinates for w_lag16 (zero sync UMAP on hot path)
        jdbcClient.sql("""
                INSERT INTO flavor_models (version, dims, cube, scaling, sample_count, is_active)
                VALUES ('umap-v1-py310', 3, 4.00, 'isotropic', 2809, true)
                """).update();
        jdbcClient.sql("""
                INSERT INTO product_flavors (product_id, model_version, x, y, z, scores, coverage)
                VALUES ('w_lag16', 'umap-v1-py310', 1.25, -0.75, 2.50, '{"peat_smoky":9,"body":7}'::jsonb, 0.400)
                """).update();

        // Refresh materialized view for DF/IDF stats
        jdbcClient.sql("REFRESH MATERIALIZED VIEW product_term_stats").update();
    }

    @Test
    @SuppressWarnings("unchecked")
    void lookupScanFlavorAndHealthStay100PercentAvailableWhenPythonAiIsCompletelyDown() {
        // 1. /health reports status=ok even while Python AI port 19999 is unreachable
        ResponseEntity<Map> health = restTemplate.getForEntity("/health", Map.class);
        assertThat(health.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(health.getBody().get("status")).isEqualTo("ok");
        assertThat(((Number) health.getBody().get("dataset_size")).longValue()).isEqualTo(3L);

        // 2. POST /lookup: Korean alias + precomputed V4 3D coordinates attached without calling Python AI
        ResponseEntity<Map> hitResp = restTemplate.postForEntity(
                "/lookup",
                Map.of("producer", "라가불린", "expression", "16", "age", "16년", "abv", 43.0),
                Map.class
        );
        assertThat(hitResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(hitResp.getBody().get("status")).isEqualTo("HIT");
        Map<String, Object> product = (Map<String, Object>) hitResp.getBody().get("product");
        assertThat(product.get("id")).isEqualTo("w_lag16");
        Map<String, Object> coords = (Map<String, Object>) product.get("coordinates");
        assertThat(coords).isNotNull();
        assertThat(((Number) coords.get("x")).doubleValue()).isEqualTo(1.25);

        // 3. POST /lookup CJK Sake exact match via search_tokens && GIN fallback
        ResponseEntity<Map> sakeResp = restTemplate.postForEntity(
                "/lookup",
                Map.of("producer", "男山", "expression", "純米大吟醸", "category", "사케"),
                Map.class
        );
        assertThat(sakeResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sakeResp.getBody().get("status")).isEqualTo("HIT");
        assertThat(((Map<String, Object>) sakeResp.getBody().get("product")).get("id")).isEqualTo("s_otoko");

        // 4. POST /lookup web search fails gracefully (returns MISS, never 500)
        ResponseEntity<Map> missResp = restTemplate.postForEntity(
                "/lookup",
                Map.of("producer", "NonExistentDistilleryXYZ", "expression", "999", "web_search", true),
                Map.class
        );
        assertThat(missResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(missResp.getBody()).containsEntry("status", "MISS").containsEntry("web_skipped", "unavailable");

        // 5. POST /scan multipart with hint + authenticated user -> Resilience4j fallback preserves hints & saves scan_histories!
        HttpHeaders mpHeaders = new HttpHeaders();
        mpHeaders.setContentType(MediaType.MULTIPART_FORM_DATA);
        mpHeaders.setBearerAuth(token);
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("producer", "라프로익");
        form.add("expression", "10");
        form.add("age", "10");

        ResponseEntity<Map> scanResp = restTemplate.exchange(
                "/scan", HttpMethod.POST, new HttpEntity<>(form, mpHeaders), Map.class);
        assertThat(scanResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(scanResp.getBody().get("scan_id")).isNotNull();
        Map<String, Object> scanExtraction = (Map<String, Object>) scanResp.getBody().get("extraction");
        assertThat(((Number) scanExtraction.get("confidence")).doubleValue()).isEqualTo(0.9);
        Map<String, Object> scanResult = (Map<String, Object>) scanResp.getBody().get("result");
        assertThat(scanResult.get("status")).isEqualTo("HIT");
        assertThat(((Map<String, Object>) scanResult.get("product")).get("id")).isEqualTo("w_laph10");

        // Invalid Bearer on /scan -> Optional Auth rejects with 401 invalid_access_token
        HttpHeaders badHeaders = new HttpHeaders();
        badHeaders.setContentType(MediaType.MULTIPART_FORM_DATA);
        badHeaders.setBearerAuth("bad.jwt.token");
        ResponseEntity<Map> badScan = restTemplate.exchange(
                "/scan", HttpMethod.POST, new HttpEntity<>(form, badHeaders), Map.class);
        assertThat(badScan.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // 6. POST /scan_base64 with valid JPEG image when Python AI is down -> 503 vision_unavailable (NOT 200 MISS) and zero scan_histories added
        long scansBeforeFailed = jdbcClient.sql("SELECT count(*) FROM scan_histories").query(Long.class).single();
        byte[] validJpeg = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0x00, 0x10, 'J', 'F', 'I', 'F'};
        String b64 = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(validJpeg);
        HttpHeaders authJson = new HttpHeaders();
        authJson.setContentType(MediaType.APPLICATION_JSON);
        authJson.setBearerAuth(token);
        ResponseEntity<Map> b64Resp = restTemplate.exchange(
                "/scan_base64", HttpMethod.POST,
                new HttpEntity<>(Map.of("image_base64", b64, "mime", "image/jpeg"), authJson),
                Map.class);
        assertThat(b64Resp.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(errorCode(b64Resp)).isEqualTo("vision_unavailable");
        assertThat(b64Resp.getHeaders().getCacheControl()).contains("no-store");
        assertThat(b64Resp.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("5");
        assertThat(jdbcClient.sql("SELECT count(*) FROM scan_histories").query(Long.class).single())
                .isEqualTo(scansBeforeFailed);

        // 6b. POST /scan multipart WITH valid JPEG image when Python AI is down -> 503 vision_unavailable and zero scan_histories added
        MultiValueMap<String, Object> imageForm = new LinkedMultiValueMap<>();
        imageForm.add("image", new org.springframework.core.io.ByteArrayResource(validJpeg) {
            @Override
            public String getFilename() {
                return "label.jpg";
            }
        });
        imageForm.add("producer", "라프로익");
        ResponseEntity<Map> mpImageResp = restTemplate.exchange(
                "/scan", HttpMethod.POST, new HttpEntity<>(imageForm, mpHeaders), Map.class);
        assertThat(mpImageResp.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(errorCode(mpImageResp)).isEqualTo("vision_unavailable");
        assertThat(jdbcClient.sql("SELECT count(*) FROM scan_histories").query(Long.class).single())
                .isEqualTo(scansBeforeFailed);

        // 7. flavor vectorize (closed to the public, so called directly) -> fallback uses deterministic StubFlavorVectorizer
        Map<String, Object> vectorized = flavorController.vectorize(
                new FlavorController.FlavorVectorizeRequest("강한 피트 스모키와 달콤한 바닐라 여운", "위스키"));
        assertThat(vectorized.get("source")).isEqualTo("stub");
        Map<String, Object> vecScores = (Map<String, Object>) vectorized.get("scores");
        assertThat(vecScores.get("peat_smoky")).isNotNull();
        assertThat(vecScores.get("carbonation")).isNull();

        // 8. flavor position -> text_or_scores_required when neither is given, flavor_space_not_built when AI/model unavailable
        assertPositionFails(null, ErrorCode.TEXT_OR_SCORES_REQUIRED);
        assertPositionFails("스모키", ErrorCode.FLAVOR_SPACE_NOT_BUILT);

        // 9. buildEphemeralWebProduct: request-scoped user:web_* ID, zero DB writes to shared catalog, strict validation
        long productsBefore = jdbcClient.sql("SELECT count(*) FROM products").query(Long.class).single();
        long sourcesBefore = jdbcClient.sql("SELECT count(*) FROM product_sources").query(Long.class).single();

        LookupModels.CatalogProductRecord candidate = new LookupModels.CatalogProductRecord(
                "", "Kilchoman Machir Bay", "Kilchoman", "위스키", "", 46.0, "스코틀랜드", "Islay",
                "Peated Islay single malt", Map.of("producer", "Kilchoman", "abv", 46.0, "web_confidence", 0.85), "web", null
        );
        LookupModels.CatalogProductRecord ephemeral = hybridLookupService.buildEphemeralWebProduct(candidate);
        assertThat(ephemeral).isNotNull();
        assertThat(ephemeral.id()).isEqualTo("user:web_e03613c918d65da1ae3ff72f5dec7f2f62ec2245e1c61d87b8d7562fc60beeaf");

        // Invalid ABV=150, NUL char, blank/placeholder name MUST safely return null (-> MISS, never 500 or UGC publish)
        assertThat(hybridLookupService.buildEphemeralWebProduct(new LookupModels.CatalogProductRecord(
                "", "Bad Abv", "B", "위스키", "", 150.0, "", "", "", Map.of(), "web", null))).isNull();
        assertThat(hybridLookupService.buildEphemeralWebProduct(new LookupModels.CatalogProductRecord(
                "", "Bad\u0000Nul", "B", "위스키", "", 40.0, "", "", "", Map.of(), "web", null))).isNull();
        assertThat(hybridLookupService.buildEphemeralWebProduct(new LookupModels.CatalogProductRecord(
                "", "   ", "UserTypedBrand", "위스키", "", 40.0, "", "", "", Map.of(), "web", null))).isNull();
        assertThat(hybridLookupService.buildEphemeralWebProduct(new LookupModels.CatalogProductRecord(
                "", "(미상)", "UserTypedBrand", "위스키", "", 40.0, "", "", "", Map.of(), "web", null))).isNull();

        // Unallowlisted attributes like user-supplied cask MUST be stripped
        LookupModels.CatalogProductRecord withCask = new LookupModels.CatalogProductRecord(
                "", "Springbank 10", "Springbank", "위스키", "", 46.0, "스코틀랜드", "Campbeltown",
                "Campbeltown single malt",
                Map.of("producer", "Springbank", "cask", "UserEnteredCaskSpam", "web_confidence", 0.9),
                "web", null
        );
        LookupModels.CatalogProductRecord ephemeralSpringbank = hybridLookupService.buildEphemeralWebProduct(withCask);
        assertThat(ephemeralSpringbank).isNotNull();
        assertThat(ephemeralSpringbank.attributes()).doesNotContainKey("cask");

        // Shared catalog tables MUST have zero writes and web-enriched items MUST NOT become searchable via /lookup
        termStatsRefresher.refreshNowConcurrently();
        assertThat(jdbcClient.sql("SELECT count(*) FROM products").query(Long.class).single()).isEqualTo(productsBefore);
        assertThat(jdbcClient.sql("SELECT count(*) FROM product_sources").query(Long.class).single()).isEqualTo(sourcesBefore);
        ResponseEntity<Map> webNotPersisted = restTemplate.postForEntity(
                "/lookup", Map.of("producer", "Kilchoman", "expression", "Machir Bay", "abv", 46.0), Map.class);
        assertThat(webNotPersisted.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(webNotPersisted.getBody().get("status")).isEqualTo("MISS");

        // 10. P1-7: recordScanSafely rolls back FK failure cleanly in REQUIRES_NEW and returns null (never 500)
        assertThat(scanHistoryService.recordScanSafely(
                "non-existent-user-id",
                Map.of("producer", "Lagavulin"),
                Map.of("status", "MISS", "top_local_score", 0.1)
        )).isNull();

        // 11. P3: /scan_base64 missing image_base64 returns 422 validation_error
        ResponseEntity<Map> missingB64 = restTemplate.postForEntity("/scan_base64", Map.of(), Map.class);
        assertThat(missingB64.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        // 12. P1-1 & P1-2: flavor position 409s do NOT open aiVision CB; repeated aiVision failures DO open aiVision CB!
        circuitBreakerRegistry.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
        for (int i = 0; i < 15; i++) {
            assertPositionFails("스모키", ErrorCode.FLAVOR_SPACE_NOT_BUILT);
        }
        // aiVision is completely isolated from aiFlavor
        assertThat(circuitBreakerRegistry.circuitBreaker("aiVision").getState())
                .isEqualTo(CircuitBreaker.State.CLOSED);

        // Now trigger 10 aiVision failures with valid JPEG -> 503 vision_unavailable AND CB MUST transition to OPEN
        String validJpegB64 = Base64.getEncoder().encodeToString(validJpeg);
        for (int i = 0; i < 10; i++) {
            ResponseEntity<Map> r = restTemplate.postForEntity(
                    "/scan_base64", Map.of("image_base64", validJpegB64), Map.class);
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(errorCode(r)).isEqualTo("vision_unavailable");
        }
        assertThat(circuitBreakerRegistry.circuitBreaker("aiVision").getState())
                .isEqualTo(CircuitBreaker.State.OPEN);

        // When CB is OPEN, image scan still returns 503 vision_unavailable immediately and records no scan_histories
        ResponseEntity<Map> openCbResp = restTemplate.exchange(
                "/scan_base64", HttpMethod.POST,
                new HttpEntity<>(Map.of("image_base64", validJpegB64), authJson),
                Map.class);
        assertThat(openCbResp.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(errorCode(openCbResp)).isEqualTo("vision_unavailable");
        assertThat(jdbcClient.sql("SELECT count(*) FROM scan_histories").query(Long.class).single())
                .isEqualTo(scansBeforeFailed);

        // 13. Core Dogam API remains 100% healthy throughout AI outage
        ResponseEntity<Map> dogamResp = restTemplate.getForEntity("/v1/dogam/countries", Map.class);
        assertThat(dogamResp.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @SuppressWarnings("unchecked")
    void longReviewWorkerEnforcesSkipLockedClaimStaleWriteProtectionAndAfterCommitCacheInvalidation() {
        // Create a long review (status=pending, content_version=1)
        HttpHeaders auth = new HttpHeaders();
        auth.setBearerAuth(token);
        auth.setContentType(MediaType.APPLICATION_JSON);

        ResponseEntity<Map> created = restTemplate.exchange(
                "/v1/products/w_lag16/reviews",
                HttpMethod.POST,
                new HttpEntity<>("{\"type\":\"long\",\"body\":\"강렬한 피트와 달콤한 바닐라 오크 여운이 최고입니다.\"}", auth),
                Map.class
        );
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID reviewId = UUID.fromString((String) created.getBody().get("id"));

        // Step 1: Claim job via FOR UPDATE SKIP LOCKED
        List<LongReviewAnalysisWorker.AnalysisJob> claimed = longReviewWorker.claimAnalysisJobs(5);
        assertThat(claimed).hasSize(1);
        LongReviewAnalysisWorker.AnalysisJob jobV1 = claimed.get(0);
        assertThat(jobV1.reviewId()).isEqualTo(reviewId);
        assertThat(jobV1.contentVersion()).isEqualTo(1);

        // Concurrent second claim immediately sees 0 jobs (already processing with 300s lease)
        assertThat(longReviewWorker.claimAnalysisJobs(5)).isEmpty();

        // Simulate STALE WRITE RACE: user edits body while worker is mid-AI-call -> content_version becomes 2!
        ResponseEntity<Map> edited = restTemplate.exchange(
                "/v1/products/w_lag16/reviews/me",
                HttpMethod.PUT,
                new HttpEntity<>("{\"type\":\"long\",\"body\":\"다시 마셔보니 훈연 스모키와 후추 스파이시가 더 두드러집니다.\"}", auth),
                Map.class
        );
        assertThat(edited.getStatusCode()).isEqualTo(HttpStatus.OK);

        // Worker returns late with v1 result -> MUST be discarded (returns false, zero stale write!)
        var lateGrounded = new app.bottleuniverse.review.ReviewEvidenceGrounder().ground(
                jobV1.body(),
                new PythonAiGateway.ReviewAnalysisRawResponse(
                        List.of(new PythonAiGateway.RawFlavorClaim("peat_smoky", 9, "강렬한 피트")),
                        "anthropic/claude-opus-5.5", "review-flavor-v2"
                )
        );
        assertThat(longReviewWorker.recordSuccess(jobV1, lateGrounded)).isFalse();
        Long obsAfterStale = jdbcClient.sql("SELECT COUNT(*) FROM flavor_observations WHERE review_id = :id")
                .param("id", reviewId).query(Long.class).single();
        assertThat(obsAfterStale).isZero();

        // Now claim v2 and apply grounded result -> succeeds + increments TasteSpaceCacheService generation AFTER_COMMIT!
        List<LongReviewAnalysisWorker.AnalysisJob> claimedV2 = longReviewWorker.claimAnalysisJobs(5);
        assertThat(claimedV2).hasSize(1);
        LongReviewAnalysisWorker.AnalysisJob jobV2 = claimedV2.get(0);
        assertThat(jobV2.contentVersion()).isEqualTo(2);

        long genBefore = tasteSpaceCacheService.currentGeneration();
        var v2Grounded = new app.bottleuniverse.review.ReviewEvidenceGrounder().ground(
                jobV2.body(),
                new PythonAiGateway.ReviewAnalysisRawResponse(
                        List.of(
                                new PythonAiGateway.RawFlavorClaim("peat_smoky", 8, "훈연 스모키"),
                                new PythonAiGateway.RawFlavorClaim("spicy", 7, "후추 스파이시"),
                                new PythonAiGateway.RawFlavorClaim("fruity", 9, "없는 과일향 인용") // dropped
                        ),
                        "anthropic/claude-opus-5.5", "review-flavor-v2"
                )
        );
        assertThat(longReviewWorker.recordSuccess(jobV2, v2Grounded)).isTrue();
        assertThat(tasteSpaceCacheService.currentGeneration()).isGreaterThan(genBefore);

        // Verify persisted state via GET /v1/products/w_lag16/reviews/me
        ResponseEntity<Map> meResp = restTemplate.exchange(
                "/v1/products/w_lag16/reviews/me", HttpMethod.GET, new HttpEntity<>(auth), Map.class);
        assertThat(meResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> analysis = (Map<String, Object>) meResp.getBody().get("analysis");
        assertThat(analysis.get("status")).isEqualTo("succeeded");
        Map<String, Object> scores = (Map<String, Object>) meResp.getBody().get("scores");
        assertThat(scores.get("peat_smoky")).isEqualTo(8);
        assertThat(scores.get("spicy")).isEqualTo(7);
        assertThat(scores.get("fruity")).isNull();

        // P1-3: When aiReviewAnalysis CB is OPEN, processBatch MUST release job WITHOUT burning analysis_attempts!
        ResponseEntity<Map> created2 = restTemplate.exchange(
                "/v1/products/w_laph10/reviews",
                HttpMethod.POST,
                new HttpEntity<>("{\"type\":\"long\",\"body\":\"아일라 해풍과 요오드, 강렬한 피트가 인상적인 위스키입니다.\"}", auth),
                Map.class
        );
        assertThat(created2.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID review2Id = UUID.fromString((String) created2.getBody().get("id"));

        circuitBreakerRegistry.circuitBreaker("aiReviewAnalysis").transitionToOpenState();
        for (int i = 0; i < 3; i++) {
            // Reset available_at to NOW so each loop iteration tests claim -> CB OPEN -> release
            jdbcClient.sql("UPDATE product_reviews SET analysis_available_at = NOW() - INTERVAL '1 second' WHERE id = :id")
                    .param("id", review2Id).update();
            longReviewWorker.processBatch(3);
        }
        Map<String, Object> rev2Row = jdbcClient.sql(
                "SELECT analysis_status, analysis_attempts FROM product_reviews WHERE id = :id")
                .param("id", review2Id).query().singleRow();
        assertThat(rev2Row.get("analysis_status")).isEqualTo("pending");
        assertThat(((Number) rev2Row.get("analysis_attempts")).intValue()).isZero();
    }

    private void assertPositionFails(String text, ErrorCode expected) {
        assertThatThrownBy(() -> flavorController.position(new FlavorController.FlavorPositionRequest(text, null, null)))
                .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.errorCode()).isEqualTo(expected));
    }

    @SuppressWarnings("unchecked")
    private String errorCode(ResponseEntity<Map> response) {
        assertThat(response.getBody()).isNotNull();
        Map<String, Object> err = (Map<String, Object>) response.getBody().get("error");
        assertThat(err).isNotNull();
        return (String) err.get("code");
    }
}
