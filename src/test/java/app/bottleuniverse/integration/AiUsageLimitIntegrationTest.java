package app.bottleuniverse.integration;

import app.bottleuniverse.auth.entity.User;
import app.bottleuniverse.auth.repository.UserRepository;
import app.bottleuniverse.auth.security.JwtTokenProvider;
import app.bottleuniverse.infra.ai.AiUsageLimiter;
import app.bottleuniverse.infra.ai.AiUsageProperties;
import app.bottleuniverse.infra.ai.PythonAiGateway;
import app.bottleuniverse.lookup.LookupModels;
import app.bottleuniverse.support.PostgresRedisTestcontainersBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.data.redis.core.StringRedisTemplate;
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

import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 유료 AI 호출의 하루 횟수 제한 검증:
 * - 라벨 스캔은 횟수를 넘으면 AI를 부르지 않고 429로 거절한다. 회원은 계정별, 비회원은 IP별로 센다.
 * - 웹 검색은 횟수를 넘으면 건너뛰고, 도감에서 이름을 찾는 것은 계속 된다.
 * - 비회원 횟수를 0으로 두면 로그인해야 쓸 수 있다.
 */
class AiUsageLimitIntegrationTest extends PostgresRedisTestcontainersBase {

    private static final int MEMBER_DAILY = 3;
    private static final int GUEST_DAILY = 2;
    private static final String GUEST_IP = "203.0.113.10";
    private static final String OTHER_GUEST_IP = "203.0.113.20";
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0x00, 0x10, 'J', 'F', 'I', 'F'};

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private AiUsageLimiter usageLimiter;

    @Autowired
    private AiUsageProperties properties;

    @MockitoBean
    private PythonAiGateway aiGateway;

    private int originalMemberDaily;
    private int originalGuestDaily;
    private String memberToken;
    private String otherMemberToken;

    @BeforeEach
    void setUp() {
        for (String table : List.of("product_flavors", "flavor_models", "product_sources", "flavor_observations",
                "external_reviews", "product_reviews", "scan_histories", "user_products", "products", "users")) {
            jdbcClient.sql("DELETE FROM " + table).update();
        }
        redis.delete(redis.keys("rl:ai:*"));
        originalMemberDaily = properties.getMemberDaily();
        originalGuestDaily = properties.getGuestDaily();
        properties.setMemberDaily(MEMBER_DAILY);
        properties.setGuestDaily(GUEST_DAILY);

        User member = User.createSocialUser("usage-a@gmail.com", "UsageA", "usagea", null);
        User otherMember = User.createSocialUser("usage-b@gmail.com", "UsageB", "usageb", null);
        userRepository.saveAll(List.of(member, otherMember));
        memberToken = jwtTokenProvider.issueAccessToken(member.getId()).token();
        otherMemberToken = jwtTokenProvider.issueAccessToken(otherMember.getId()).token();

        jdbcClient.sql("""
                INSERT INTO products
                    (id, name, brand, category, country, region, abv, attributes, source, is_active,
                     search_text, doc_tokens, search_tokens)
                VALUES
                    ('w_lag16', 'Lagavulin 16', 'Lagavulin', '위스키', '스코틀랜드', 'Islay', 43.0,
                     '{"producer":"Lagavulin","age":16,"abv":43.0}'::jsonb, 'gold', true,
                     'lagavulin 16 islay', ARRAY['lagavulin','16','islay'], ARRAY['lagavulin','16','islay'])
                """).update();
        jdbcClient.sql("REFRESH MATERIALIZED VIEW product_term_stats").update();

        reset(aiGateway);
        when(aiGateway.extractLabel(any(), any(), any())).thenReturn(new LookupModels.LabelExtraction(
                "Lagavulin", null, "16", "16", 43.0, null, null, "위스키", null, 0.95));
        when(aiGateway.enrichProduct(any())).thenReturn(Optional.of(new LookupModels.CatalogProductRecord(
                "", "Kilchoman Machir Bay", "Kilchoman", "위스키", "", 46.0, "스코틀랜드", "Islay",
                "", Map.of("producer", "Kilchoman", "web_confidence", 0.9), "web", null)));
    }

    @AfterEach
    void restoreLimits() {
        properties.setMemberDaily(originalMemberDaily);
        properties.setGuestDaily(originalGuestDaily);
        redis.delete(redis.keys("rl:ai:*"));
    }

    @Test
    void guestScansAreCountedPerIpAndRefusedBeforeTheModelIsCalled() {
        for (int i = 0; i < GUEST_DAILY; i++) {
            assertThat(scan(guest(GUEST_IP)).getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        ResponseEntity<Map> refused = scan(guest(GUEST_IP));
        assertDailyLimit(refused);
        assertThat(refused.getHeaders().getCacheControl()).contains("no-store");
        // 앞에 가짜 주소를 붙여 보내도 프록시가 적은 마지막 주소로 센다.
        assertDailyLimit(scan(guest("198.51.100.7, " + GUEST_IP)));
        assertDailyLimit(scanMultipart(guest(GUEST_IP)));
        verify(aiGateway, times(GUEST_DAILY)).extractLabel(any(), any(), any());

        assertThat(scan(guest(OTHER_GUEST_IP)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(lookup(guest(GUEST_IP), "Lagavulin 16").get("status")).isEqualTo("HIT");
    }

    @Test
    void memberScansAreCountedPerAccountRegardlessOfIp() {
        for (int i = 0; i < GUEST_DAILY; i++) {
            scan(guest(GUEST_IP));
        }
        assertDailyLimit(scan(guest(GUEST_IP)));

        assertThat(scan(member(memberToken, GUEST_IP)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(scanMultipart(member(memberToken, GUEST_IP)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(scan(member(memberToken, OTHER_GUEST_IP)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertDailyLimit(scan(member(memberToken, OTHER_GUEST_IP)));

        assertThat(scan(member(otherMemberToken, GUEST_IP)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(jdbcClient.sql("SELECT count(*) FROM scan_histories").query(Long.class).single())
                .isEqualTo(MEMBER_DAILY + 1L);
    }

    @Test
    void requestsThatNeverReachTheModelAreNotCounted() {
        for (int i = 0; i < GUEST_DAILY + 1; i++) {
            ResponseEntity<Map> notAnImage = restTemplate.exchange("/scan_base64", HttpMethod.POST,
                    new HttpEntity<>(Map.of("image_base64", "aGVsbG8="), guest(GUEST_IP)), Map.class);
            assertThat(notAnImage.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
            assertThat(lookup(guest(GUEST_IP), "Lagavulin 16").get("status")).isEqualTo("HIT");
        }
        assertThat(redis.keys("rl:ai:*")).isEmpty();
    }

    @Test
    void webSearchIsSkippedPastTheLimitWhileCatalogSearchKeepsWorking() {
        for (int i = 0; i < GUEST_DAILY; i++) {
            Map<String, Object> found = lookup(guest(GUEST_IP), "Kilchoman Machir Bay");
            assertThat(found.get("status")).isEqualTo("ENRICHED");
        }

        Map<String, Object> skipped = lookup(guest(GUEST_IP), "Kilchoman Machir Bay");
        assertThat(skipped.get("status")).isEqualTo("MISS");
        assertThat(skipped.get("web_skipped")).isEqualTo("daily_limit");
        assertThat(lookup(guest(GUEST_IP), "Lagavulin 16").get("status")).isEqualTo("HIT");
        verify(aiGateway, times(GUEST_DAILY)).enrichProduct(any());

        // 웹 검색을 다 써도 스캔 횟수는 남아 있다.
        assertThat(scan(guest(GUEST_IP)).getStatusCode()).isEqualTo(HttpStatus.OK);

        // 회원은 같은 IP에서도 자기 계정의 횟수를 쓴다.
        for (int i = 0; i < MEMBER_DAILY; i++) {
            assertThat(lookup(member(memberToken, GUEST_IP), "Kilchoman Machir Bay").get("status")).isEqualTo("ENRICHED");
        }
        assertThat(lookup(member(memberToken, GUEST_IP), "Kilchoman Machir Bay").get("web_skipped"))
                .isEqualTo("daily_limit");
    }

    @Test
    void missFoundNowhereOnTheWebIsNotReportedAsSkipped() {
        when(aiGateway.enrichProduct(any())).thenReturn(Optional.empty());

        Map<String, Object> miss = lookup(guest(GUEST_IP), "Kilchoman Machir Bay");

        assertThat(miss.get("status")).isEqualTo("MISS");
        assertThat(miss).doesNotContainKey("web_skipped");
    }

    @Test
    void lookupRejectsAnInvalidTokenInsteadOfTreatingTheCallerAsAGuest() {
        ResponseEntity<Map> response = restTemplate.exchange("/lookup", HttpMethod.POST,
                new HttpEntity<>(Map.of("producer", "Lagavulin 16"), member("bad.jwt.token", GUEST_IP)), Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(errorCode(response)).isEqualTo("invalid_access_token");
    }

    @Test
    void guestsMustSignInWhenTheGuestLimitIsZero() {
        properties.setGuestDaily(0);

        ResponseEntity<Map> refused = scan(guest(GUEST_IP));
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(errorCode(refused)).isEqualTo("missing_access_token");
        assertThat(scanMultipart(guest(GUEST_IP)).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        Map<String, Object> skipped = lookup(guest(GUEST_IP), "Kilchoman Machir Bay");
        assertThat(skipped.get("status")).isEqualTo("MISS");
        assertThat(skipped.get("web_skipped")).isEqualTo("login_required");
        assertThat(lookup(guest(GUEST_IP), "Lagavulin 16").get("status")).isEqualTo("HIT");
        verify(aiGateway, never()).extractLabel(any(), any(), any());
        verify(aiGateway, never()).enrichProduct(any());

        assertThat(scan(member(memberToken, GUEST_IP)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(lookup(member(memberToken, GUEST_IP), "Kilchoman Machir Bay").get("status")).isEqualTo("ENRICHED");
    }

    @Test
    void simultaneousRequestsCannotExceedTheLimitAndTheCountEndsAtMidnightInKorea() {
        AiUsageLimiter.Caller caller = new AiUsageLimiter.Caller(true, "parallel-user");

        long allowed = IntStream.range(0, 40).parallel()
                .filter(i -> usageLimiter.use(AiUsageLimiter.Feature.LABEL_SCAN, caller).allowed())
                .count();

        assertThat(allowed).isEqualTo(MEMBER_DAILY);
        ZonedDateTime now = ZonedDateTime.now(ZoneId.of("Asia/Seoul"));
        long untilMidnight = Duration.between(now, now.toLocalDate().plusDays(1).atStartOfDay(now.getZone())).toSeconds();
        assertThat(redis.getExpire("rl:ai:scan:user:parallel-user")).isBetween(untilMidnight - 5, untilMidnight + 5);
    }

    @Test
    void unusedFlavorEndpointsAreClosedToEveryone() {
        for (String path : List.of("/flavor/vectorize", "/flavor/position")) {
            ResponseEntity<Map> asGuest = restTemplate.exchange(path, HttpMethod.POST,
                    new HttpEntity<>(Map.of("text", "스모키"), guest(GUEST_IP)), Map.class);
            assertThat(asGuest.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
            ResponseEntity<Map> asMember = restTemplate.exchange(path, HttpMethod.POST,
                    new HttpEntity<>(Map.of("text", "스모키"), member(memberToken, GUEST_IP)), Map.class);
            assertThat(asMember.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        }
        verifyNoInteractions(aiGateway);
    }

    /** 운영에서는 Caddy가 접속한 IP를 {@code X-Forwarded-For}에 적어 보낸다. */
    private static HttpHeaders guest(String ip) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Forwarded-For", ip);
        return headers;
    }

    private static HttpHeaders member(String token, String ip) {
        HttpHeaders headers = guest(ip);
        headers.setBearerAuth(token);
        return headers;
    }

    private ResponseEntity<Map> scan(HttpHeaders headers) {
        return restTemplate.exchange("/scan_base64", HttpMethod.POST,
                new HttpEntity<>(Map.of("image_base64", Base64.getEncoder().encodeToString(JPEG)), headers), Map.class);
    }

    private ResponseEntity<Map> scanMultipart(HttpHeaders headers) {
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("image", new ByteArrayResource(JPEG) {
            @Override
            public String getFilename() {
                return "label.jpg";
            }
        });
        return restTemplate.exchange("/scan", HttpMethod.POST, new HttpEntity<>(form, headers), Map.class);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> lookup(HttpHeaders headers, String typed) {
        ResponseEntity<Map> response = restTemplate.exchange("/lookup", HttpMethod.POST,
                new HttpEntity<>(Map.of("producer", typed), headers), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    private static void assertDailyLimit(ResponseEntity<Map> response) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(errorCode(response)).isEqualTo("rate_limit_exceeded");
        assertThat(Long.parseLong(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER))).isBetween(1L, 86_401L);
    }

    private static Object errorCode(ResponseEntity<Map> response) {
        return ((Map<?, ?>) response.getBody().get("error")).get("code");
    }
}
