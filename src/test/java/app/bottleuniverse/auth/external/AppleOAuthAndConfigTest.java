package app.bottleuniverse.auth.external;

import app.bottleuniverse.auth.config.AuthProperties;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AppleOAuthAndConfigTest {

    private static RSAPrivateKey rsaPrivate;
    private static RSAPublicKey rsaPublic;
    private static ECPrivateKey ecPrivate;
    private static ECPublicKey ecPublic;
    private static String ecPrivatePemEscaped;
    private static String ecP384PemEscaped;
    private static String jwksJson;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeAll
    static void generateKeys() throws Exception {
        KeyPairGenerator rsaGen = KeyPairGenerator.getInstance("RSA");
        rsaGen.initialize(2048);
        KeyPair rsaPair = rsaGen.generateKeyPair();
        rsaPrivate = (RSAPrivateKey) rsaPair.getPrivate();
        rsaPublic = (RSAPublicKey) rsaPair.getPublic();

        KeyPairGenerator ecGen = KeyPairGenerator.getInstance("EC");
        ecGen.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair ecPair = ecGen.generateKeyPair();
        ecPrivate = (ECPrivateKey) ecPair.getPrivate();
        ecPublic = (ECPublicKey) ecPair.getPublic();
        ecPrivatePemEscaped = toEscapedPem(ecPrivate.getEncoded());

        KeyPairGenerator ec384Gen = KeyPairGenerator.getInstance("EC");
        ec384Gen.initialize(new ECGenParameterSpec("secp384r1"));
        ecP384PemEscaped = toEscapedPem(ec384Gen.generateKeyPair().getPrivate().getEncoded());

        String n = Base64.getUrlEncoder().withoutPadding().encodeToString(unsignedBytes(rsaPublic.getModulus().toByteArray()));
        String e = Base64.getUrlEncoder().withoutPadding().encodeToString(unsignedBytes(rsaPublic.getPublicExponent().toByteArray()));
        jwksJson = new ObjectMapper().writeValueAsString(Map.of(
                "keys", List.of(Map.of("kty", "RSA", "kid", "apple-kid-1", "alg", "RS256", "use", "sig", "n", n, "e", e))
        ));
    }

    private static String toEscapedPem(byte[] encoded) {
        String b64 = Base64.getEncoder().encodeToString(encoded);
        return "-----BEGIN PRIVATE KEY-----\\n" + b64 + "\\n-----END PRIVATE KEY-----\\n";
    }

    private static byte[] unsignedBytes(byte[] bytes) {
        if (bytes.length > 1 && bytes[0] == 0) {
            byte[] trimmed = new byte[bytes.length - 1];
            System.arraycopy(bytes, 1, trimmed, 0, trimmed.length);
            return trimmed;
        }
        return bytes;
    }

    private static AuthProperties configuredAppleProps() {
        AuthProperties props = new AuthProperties();
        props.setJwtSecret("a-production-test-secret-with-32-characters");
        props.setEmailBackend("smtp");
        props.setSmtpHost("smtp.example.com");
        props.setEmailVerificationUrl("https://auth.bottleuniverse.app/verify");
        props.setKakaoClientId("kakao-client-id");
        props.setKakaoRedirectUris(List.of("https://auth.bottleuniverse.app/oauth/kakao/callback"));
        props.setKakaoAdminKey("kakao-admin-test-key");
        props.setAppleClientId("com.bottleuniverse.app");
        props.setAppleTeamId("34JRG7SP43");
        props.setAppleKeyId("B247BF9QJ5");
        props.setApplePrivateKey(ecPrivatePemEscaped);
        return props;
    }

    private static String signAppleIdToken(
            String kid,
            String sub,
            String aud,
            String iss,
            String rawNonce,
            String email,
            Object emailVerified,
            long expOffsetSec
    ) throws Exception {
        Instant now = Instant.now();
        var builder = Jwts.builder()
                .header().keyId(kid).and()
                .issuer(iss)
                .subject(sub)
                .audience().add(aud).and()
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(expOffsetSec)));
        if (rawNonce != null) {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(rawNonce.getBytes(StandardCharsets.UTF_8));
            builder.claim("nonce", HexFormat.of().formatHex(digest));
        }
        if (email != null) {
            builder.claim("email", email);
        }
        if (emailVerified != null) {
            builder.claim("email_verified", emailVerified);
        }
        return builder.signWith(rsaPrivate, Jwts.SIG.RS256).compact();
    }

    private static String signAppleIdToken(String sub, String aud, String iss, String rawNonce, String email, Object emailVerified, long expOffsetSec) throws Exception {
        return signAppleIdToken("apple-kid-1", sub, aud, iss, rawNonce, email, emailVerified, expOffsetSec);
    }

    @Test
    void verifyAppleIdentityTokenHandlesPrivateRelayNoEmailAndRejectsInvalidClaims() throws Exception {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(HttpOAuthProviderClient.APPLE_JWKS_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(jwksJson, MediaType.APPLICATION_JSON));

        HttpOAuthProviderClient client = new HttpOAuthProviderClient(configuredAppleProps(), objectMapper, builder.build());

        String relayToken = signAppleIdToken("apple-sub-1", "com.bottleuniverse.app", HttpOAuthProviderClient.APPLE_ISSUER,
                "raw-nonce-value-00000001", "user@privaterelay.appleid.com", "true", 600);
        SocialProfile profile = client.verifyAppleIdentityToken(relayToken, "raw-nonce-value-00000001", "  Kim Bottle  ");
        assertThat(profile.provider()).isEqualTo("apple");
        assertThat(profile.subject()).isEqualTo("apple-sub-1");
        assertThat(profile.email()).isEqualTo("user@privaterelay.appleid.com");
        assertThat(profile.emailVerified()).isTrue();
        assertThat(profile.displayName()).isEqualTo("Kim Bottle");

        // Second verification uses cached JWKS (no extra HTTP call) and handles missing email
        String noEmailToken = signAppleIdToken("apple-sub-2", "com.bottleuniverse.app", HttpOAuthProviderClient.APPLE_ISSUER,
                "raw-nonce-value-00000002", null, null, 600);
        SocialProfile noEmailProfile = client.verifyAppleIdentityToken(noEmailToken, "raw-nonce-value-00000002", null);
        assertThat(noEmailProfile.email()).isNull();
        assertThat(noEmailProfile.emailVerified()).isFalse();

        // Wrong nonce
        assertThatThrownBy(() -> client.verifyAppleIdentityToken(relayToken, "wrong-nonce-value-000001", null))
                .isInstanceOf(OAuthExchangeException.class);

        // Wrong audience
        String badAud = signAppleIdToken("apple-sub-1", "com.other.app", HttpOAuthProviderClient.APPLE_ISSUER,
                "raw-nonce-value-00000001", null, null, 600);
        assertThatThrownBy(() -> client.verifyAppleIdentityToken(badAud, "raw-nonce-value-00000001", null))
                .isInstanceOf(OAuthExchangeException.class);

        // Expired token
        String expired = signAppleIdToken("apple-sub-1", "com.bottleuniverse.app", HttpOAuthProviderClient.APPLE_ISSUER,
                "raw-nonce-value-00000001", null, null, -60);
        assertThatThrownBy(() -> client.verifyAppleIdentityToken(expired, "raw-nonce-value-00000001", null))
                .isInstanceOf(OAuthExchangeException.class);

        server.verify();
    }

    @Test
    void jwksCacheMissEnforcesMinimum30SecondRefreshCooldown() throws Exception {
        AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.now());
        Clock mutableClock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return nowRef.get();
            }
        };

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        // Expect exactly TWO JWKS fetches: initial + 1 after 31s cooldown (NOT on repeated misses within 30s)
        server.expect(requestTo(HttpOAuthProviderClient.APPLE_JWKS_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(jwksJson, MediaType.APPLICATION_JSON));
        server.expect(requestTo(HttpOAuthProviderClient.APPLE_JWKS_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(jwksJson, MediaType.APPLICATION_JSON));

        HttpOAuthProviderClient client = new HttpOAuthProviderClient(
                configuredAppleProps(), objectMapper, builder.build(), mutableClock
        );

        String validToken = signAppleIdToken("apple-kid-1", "sub-1", "com.bottleuniverse.app",
                HttpOAuthProviderClient.APPLE_ISSUER, "raw-nonce-cooldown-0001", null, null, 600);
        client.verifyAppleIdentityToken(validToken, "raw-nonce-cooldown-0001", null);

        // Unknown kid at +5s and +20s must NOT hit Apple JWKS
        nowRef.set(nowRef.get().plusSeconds(5));
        String unknown1 = signAppleIdToken("unknown-kid-a", "sub-1", "com.bottleuniverse.app",
                HttpOAuthProviderClient.APPLE_ISSUER, "raw-nonce-cooldown-0001", null, null, 600);
        assertThatThrownBy(() -> client.verifyAppleIdentityToken(unknown1, "raw-nonce-cooldown-0001", null))
                .isInstanceOf(OAuthExchangeException.class);

        nowRef.set(nowRef.get().plusSeconds(15));
        String unknown2 = signAppleIdToken("unknown-kid-b", "sub-1", "com.bottleuniverse.app",
                HttpOAuthProviderClient.APPLE_ISSUER, "raw-nonce-cooldown-0001", null, null, 600);
        assertThatThrownBy(() -> client.verifyAppleIdentityToken(unknown2, "raw-nonce-cooldown-0001", null))
                .isInstanceOf(OAuthExchangeException.class);

        // After >= 30s from initial fetch (+31s total), a cache miss triggers one refresh
        nowRef.set(nowRef.get().plusSeconds(11));
        assertThatThrownBy(() -> client.verifyAppleIdentityToken(unknown2, "raw-nonce-cooldown-0001", null))
                .isInstanceOf(OAuthExchangeException.class);

        server.verify();
    }

    @Test
    void jwksFailureAndEmptyCacheAlsoEnforce30SecondCooldown() throws Exception {
        AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.now());
        Clock mutableClock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return nowRef.get();
            }
        };

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        // 1st attempt fails (500, cache stays empty), 2nd attempt at +31s returns empty keys, 3rd at +62s succeeds
        server.expect(requestTo(HttpOAuthProviderClient.APPLE_JWKS_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));
        server.expect(requestTo(HttpOAuthProviderClient.APPLE_JWKS_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"keys\":[]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(HttpOAuthProviderClient.APPLE_JWKS_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(jwksJson, MediaType.APPLICATION_JSON));

        HttpOAuthProviderClient client = new HttpOAuthProviderClient(
                configuredAppleProps(), objectMapper, builder.build(), mutableClock
        );

        String validToken = signAppleIdToken("apple-kid-1", "sub-fail-cooldown", "com.bottleuniverse.app",
                HttpOAuthProviderClient.APPLE_ISSUER, "raw-nonce-fail-000001", null, null, 600);

        // Initial attempt fails -> engages 30s cooldown even though cache is empty
        assertThatThrownBy(() -> client.verifyAppleIdentityToken(validToken, "raw-nonce-fail-000001", null))
                .isInstanceOf(OAuthExchangeException.class);

        // Retry at +5s and +25s MUST NOT hit Apple JWKS
        nowRef.set(nowRef.get().plusSeconds(5));
        assertThatThrownBy(() -> client.verifyAppleIdentityToken(validToken, "raw-nonce-fail-000001", null))
                .isInstanceOf(OAuthExchangeException.class);
        nowRef.set(nowRef.get().plusSeconds(20));
        assertThatThrownBy(() -> client.verifyAppleIdentityToken(validToken, "raw-nonce-fail-000001", null))
                .isInstanceOf(OAuthExchangeException.class);

        // At +31s, retry hits Apple JWKS -> empty keys -> still enforces 30s cooldown
        nowRef.set(nowRef.get().plusSeconds(6));
        assertThatThrownBy(() -> client.verifyAppleIdentityToken(validToken, "raw-nonce-fail-000001", null))
                .isInstanceOf(OAuthExchangeException.class);

        nowRef.set(nowRef.get().plusSeconds(10));
        assertThatThrownBy(() -> client.verifyAppleIdentityToken(validToken, "raw-nonce-fail-000001", null))
                .isInstanceOf(OAuthExchangeException.class);

        // At +31s after empty response, retry fetches valid JWKS and succeeds
        nowRef.set(nowRef.get().plusSeconds(21));
        SocialProfile verified = client.verifyAppleIdentityToken(validToken, "raw-nonce-fail-000001", null);
        assertThat(verified.subject()).isEqualTo("sub-fail-cooldown");

        server.verify();
    }

    @Test
    void revokeAndUnlinkReject3xxAndNon200AndClassifyHttp408AsTransient() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        // Apple revoke: 302 (fail, transient), 204 (fail, transient), 408 (fail, transient)
        server.expect(requestTo(HttpOAuthProviderClient.APPLE_REVOKE_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.FOUND));
        server.expect(requestTo(HttpOAuthProviderClient.APPLE_REVOKE_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.NO_CONTENT));
        server.expect(requestTo(HttpOAuthProviderClient.APPLE_REVOKE_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.REQUEST_TIMEOUT));

        // Kakao unlink: 302 (fail, transient), 204 (fail, transient), 408 (fail, transient)
        server.expect(requestTo(HttpOAuthProviderClient.KAKAO_UNLINK_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.FOUND));
        server.expect(requestTo(HttpOAuthProviderClient.KAKAO_UNLINK_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.NO_CONTENT));
        server.expect(requestTo(HttpOAuthProviderClient.KAKAO_UNLINK_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.REQUEST_TIMEOUT));

        HttpOAuthProviderClient client = new HttpOAuthProviderClient(configuredAppleProps(), objectMapper, builder.build());

        assertThatThrownBy(() -> client.revokeAppleToken("rt-302"))
                .isInstanceOf(ProviderRevokeException.class)
                .satisfies(ex -> {
                    ProviderRevokeException pre = (ProviderRevokeException) ex;
                    assertThat(pre.httpStatus()).isEqualTo(302);
                    assertThat(pre.reason()).isEqualTo("unexpected_status");
                    assertThat(pre.permanent()).isFalse();
                });
        assertThatThrownBy(() -> client.revokeAppleToken("rt-204"))
                .isInstanceOf(ProviderRevokeException.class)
                .satisfies(ex -> {
                    ProviderRevokeException pre = (ProviderRevokeException) ex;
                    assertThat(pre.httpStatus()).isEqualTo(204);
                    assertThat(pre.permanent()).isFalse();
                });
        assertThatThrownBy(() -> client.revokeAppleToken("rt-408"))
                .isInstanceOf(ProviderRevokeException.class)
                .satisfies(ex -> {
                    ProviderRevokeException pre = (ProviderRevokeException) ex;
                    assertThat(pre.httpStatus()).isEqualTo(408);
                    assertThat(pre.permanent()).isFalse();
                });

        assertThatThrownBy(() -> client.unlinkKakaoUser("kakao-302"))
                .isInstanceOf(ProviderRevokeException.class)
                .satisfies(ex -> {
                    ProviderRevokeException pre = (ProviderRevokeException) ex;
                    assertThat(pre.httpStatus()).isEqualTo(302);
                    assertThat(pre.reason()).isEqualTo("unexpected_status");
                    assertThat(pre.permanent()).isFalse();
                });
        assertThatThrownBy(() -> client.unlinkKakaoUser("kakao-204"))
                .isInstanceOf(ProviderRevokeException.class)
                .satisfies(ex -> {
                    ProviderRevokeException pre = (ProviderRevokeException) ex;
                    assertThat(pre.httpStatus()).isEqualTo(204);
                    assertThat(pre.permanent()).isFalse();
                });
        assertThatThrownBy(() -> client.unlinkKakaoUser("kakao-408"))
                .isInstanceOf(ProviderRevokeException.class)
                .satisfies(ex -> {
                    ProviderRevokeException pre = (ProviderRevokeException) ex;
                    assertThat(pre.httpStatus()).isEqualTo(408);
                    assertThat(pre.permanent()).isFalse();
                });

        server.verify();
    }

    @Test
    void appleRevokeAndKakaoUnlinkDistinguishPermanentTransientAndAlreadyUnlinkedAndNeverLogSecrets() throws Exception {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        String matchingIdToken = signAppleIdToken("apple-sub-99", "com.bottleuniverse.app", HttpOAuthProviderClient.APPLE_ISSUER,
                null, null, null, 600);
        String mismatchIdToken = signAppleIdToken("apple-sub-attacker", "com.bottleuniverse.app", HttpOAuthProviderClient.APPLE_ISSUER,
                null, null, null, 600);

        server.expect(requestTo(HttpOAuthProviderClient.APPLE_TOKEN_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(containsString("grant_type=authorization_code")))
                .andRespond(withSuccess(objectMapper.writeValueAsString(Map.of(
                        "access_token", "at",
                        "refresh_token", "apple-rt-secret-99",
                        "id_token", matchingIdToken
                )), MediaType.APPLICATION_JSON));
        server.expect(requestTo(HttpOAuthProviderClient.APPLE_JWKS_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(jwksJson, MediaType.APPLICATION_JSON));

        server.expect(requestTo(HttpOAuthProviderClient.APPLE_TOKEN_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(objectMapper.writeValueAsString(Map.of(
                        "access_token", "at",
                        "refresh_token", "apple-rt-attacker",
                        "id_token", mismatchIdToken
                )), MediaType.APPLICATION_JSON));

        // Apple revoke: 200 OK, 400 invalid_client (permanent), 503 (transient), 429 (transient)
        server.expect(requestTo(HttpOAuthProviderClient.APPLE_REVOKE_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(containsString("token_type_hint=refresh_token")))
                .andRespond(withSuccess("", MediaType.TEXT_PLAIN));
        server.expect(requestTo(HttpOAuthProviderClient.APPLE_REVOKE_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withBadRequest().contentType(MediaType.APPLICATION_JSON).body("{\"error\":\"invalid_client\"}"));
        server.expect(requestTo(HttpOAuthProviderClient.APPLE_REVOKE_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        server.expect(requestTo(HttpOAuthProviderClient.APPLE_REVOKE_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));

        // Kakao unlink: 200 OK, 400 -101 (idempotent success), 401 -401 (permanent), 503 (transient)
        server.expect(requestTo(HttpOAuthProviderClient.KAKAO_UNLINK_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "KakaoAK kakao-admin-test-key"))
                .andExpect(content().string(containsString("target_id=778899")))
                .andRespond(withSuccess("{\"id\":778899}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(HttpOAuthProviderClient.KAKAO_UNLINK_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withBadRequest().contentType(MediaType.APPLICATION_JSON)
                        .body("{\"code\":-101,\"msg\":\"NotRegisteredUserException\"}"));
        server.expect(requestTo(HttpOAuthProviderClient.KAKAO_UNLINK_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"code\":-401,\"msg\":\"wrong appKey\"}"));
        server.expect(requestTo(HttpOAuthProviderClient.KAKAO_UNLINK_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        Logger webLogger = (Logger) LoggerFactory.getLogger("org.springframework.web");
        Logger httpLogger = (Logger) LoggerFactory.getLogger("org.springframework.http");
        Level prevWeb = webLogger.getLevel();
        Level prevHttp = httpLogger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        webLogger.addAppender(appender);
        httpLogger.addAppender(appender);
        webLogger.setLevel(Level.DEBUG);
        httpLogger.setLevel(Level.DEBUG);

        try {
            HttpOAuthProviderClient client = new HttpOAuthProviderClient(configuredAppleProps(), objectMapper, builder.build());

            String clientSecret = client.generateAppleClientSecret();
            Claims secretClaims = Jwts.parser()
                    .verifyWith(ecPublic)
                    .requireIssuer("34JRG7SP43")
                    .requireSubject("com.bottleuniverse.app")
                    .requireAudience(HttpOAuthProviderClient.APPLE_ISSUER)
                    .build()
                    .parseSignedClaims(clientSecret)
                    .getPayload();
            assertThat(secretClaims.getExpiration()).isAfter(secretClaims.getIssuedAt());

            String rt = client.exchangeAppleCode("apple-code-secret-123", "apple-sub-99");
            assertThat(rt).isEqualTo("apple-rt-secret-99");

            assertThatThrownBy(() -> client.exchangeAppleCode("code-mismatch", "apple-sub-99"))
                    .isInstanceOf(OAuthExchangeException.class);

            client.revokeAppleToken("apple-rt-secret-99");
            assertThatThrownBy(() -> client.revokeAppleToken("apple-rt-secret-99"))
                    .isInstanceOf(ProviderRevokeException.class)
                    .satisfies(ex -> {
                        ProviderRevokeException pre = (ProviderRevokeException) ex;
                        assertThat(pre.permanent()).isTrue();
                        assertThat(pre.reason()).isEqualTo("invalid_client");
                    });
            assertThatThrownBy(() -> client.revokeAppleToken("apple-rt-secret-99"))
                    .isInstanceOf(ProviderRevokeException.class)
                    .satisfies(ex -> assertThat(((ProviderRevokeException) ex).permanent()).isFalse());
            assertThatThrownBy(() -> client.revokeAppleToken("apple-rt-secret-99"))
                    .isInstanceOf(ProviderRevokeException.class)
                    .satisfies(ex -> assertThat(((ProviderRevokeException) ex).permanent()).isFalse());

            client.unlinkKakaoUser("778899");
            // Already unlinked (-101) succeeds idempotently
            client.unlinkKakaoUser("778899");
            assertThatThrownBy(() -> client.unlinkKakaoUser("778899"))
                    .isInstanceOf(ProviderRevokeException.class)
                    .satisfies(ex -> assertThat(((ProviderRevokeException) ex).permanent()).isTrue());
            assertThatThrownBy(() -> client.unlinkKakaoUser("778899"))
                    .isInstanceOf(ProviderRevokeException.class)
                    .satisfies(ex -> assertThat(((ProviderRevokeException) ex).permanent()).isFalse());

            // Missing Kakao Admin Key must fail as permanent misconfiguration (never silently skipped)
            AuthProperties noKakaoAdmin = configuredAppleProps();
            noKakaoAdmin.setKakaoAdminKey("");
            HttpOAuthProviderClient noKakaoClient = new HttpOAuthProviderClient(noKakaoAdmin, objectMapper, builder.build());
            assertThatThrownBy(() -> noKakaoClient.unlinkKakaoUser("778899"))
                    .isInstanceOf(ProviderRevokeException.class)
                    .satisfies(ex -> assertThat(((ProviderRevokeException) ex).permanent()).isTrue());

            // A2: Even with Spring Web/HTTP DEBUG enabled, no form secrets may appear in any log line
            String allLogs = appender.list.stream().map(ILoggingEvent::getFormattedMessage).reduce("", (a, b) -> a + "\n" + b);
            assertThat(allLogs)
                    .doesNotContain("apple-code-secret-123")
                    .doesNotContain("apple-rt-secret-99")
                    .doesNotContain("client_secret=")
                    .doesNotContain("kakao-admin-test-key");
        } finally {
            webLogger.detachAppender(appender);
            httpLogger.detachAppender(appender);
            webLogger.setLevel(prevWeb);
            httpLogger.setLevel(prevHttp);
        }

        server.verify();
    }

    @Test
    void productionSettingsValidateAppleP256ClientIdAndKakaoAdminKey() {
        AuthProperties valid = configuredAppleProps();
        valid.assertSafe("production");

        AuthProperties missingKakaoAdmin = configuredAppleProps();
        missingKakaoAdmin.setKakaoAdminKey("");
        assertThatThrownBy(() -> missingKakaoAdmin.assertSafe("production"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("KAKAO_ADMIN_KEY");

        AuthProperties partialApple = configuredAppleProps();
        partialApple.setApplePrivateKey("");
        assertThatThrownBy(() -> partialApple.assertSafe("production"))
                .isInstanceOf(IllegalStateException.class);

        AuthProperties wrongAppleClientId = configuredAppleProps();
        wrongAppleClientId.setAppleClientId("com.other.app");
        assertThatThrownBy(() -> wrongAppleClientId.assertSafe("production"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("com.bottleuniverse.app");

        AuthProperties nonP256Key = configuredAppleProps();
        nonP256Key.setApplePrivateKey(ecP384PemEscaped);
        assertThatThrownBy(() -> nonP256Key.assertSafe("production"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("P-256");

        AuthProperties badPem = configuredAppleProps();
        badPem.setApplePrivateKey("-----BEGIN PRIVATE KEY-----\\nnot-valid-ec-key\\n-----END PRIVATE KEY-----");
        assertThatThrownBy(() -> badPem.assertSafe("production"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void googleAndKakaoEmailTrustRulesRestrictAuthoritativeOwnership() throws Exception {
        // Direct predicate checks
        assertThat(HttpOAuthProviderClient.isTrustedGoogleEmail("alice@gmail.com", true, null)).isTrue();
        assertThat(HttpOAuthProviderClient.isTrustedGoogleEmail("alice@acme.com", true, "acme.com")).isTrue();
        assertThat(HttpOAuthProviderClient.isTrustedGoogleEmail("alice@acme.com", true, null)).isFalse();
        assertThat(HttpOAuthProviderClient.isTrustedGoogleEmail("alice@acme.com", true, "other.com")).isFalse();
        assertThat(HttpOAuthProviderClient.isTrustedGoogleEmail("alice@gmail.com", false, null)).isFalse();

        assertThat(HttpOAuthProviderClient.isTrustedKakaoEmail("alice@kakao.com", true, true)).isTrue();
        assertThat(HttpOAuthProviderClient.isTrustedKakaoEmail("alice@naver.com", true, true)).isFalse();
        assertThat(HttpOAuthProviderClient.isTrustedKakaoEmail("alice@gmail.com", true, true)).isFalse();
        assertThat(HttpOAuthProviderClient.isTrustedKakaoEmail("alice@kakao.com", false, true)).isFalse();
        assertThat(HttpOAuthProviderClient.isTrustedKakaoEmail("alice@kakao.com", true, false)).isFalse();

        // End-to-end exchangeGoogle & exchangeKakao with MockRestServiceServer
        AuthProperties props = configuredAppleProps();
        props.setGoogleClientId("g-client");
        props.setGoogleClientSecret("g-secret");
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        // 1) Google personal non-Gmail without hd -> emailVerified MUST be false
        server.expect(requestTo("https://oauth2.googleapis.com/token"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"access_token\":\"g-at-1\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://openidconnect.googleapis.com/v1/userinfo"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"sub\":\"g-ext-1\",\"email\":\"alice@company.com\",\"email_verified\":true,\"name\":\"Alice\"}",
                        MediaType.APPLICATION_JSON));

        // 2) Google Workspace matching hd -> emailVerified MUST be true
        server.expect(requestTo("https://oauth2.googleapis.com/token"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"access_token\":\"g-at-2\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://openidconnect.googleapis.com/v1/userinfo"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"sub\":\"g-ws-1\",\"email\":\"alice@company.com\",\"email_verified\":true,\"hd\":\"company.com\"}",
                        MediaType.APPLICATION_JSON));

        // 3) Kakao external domain with is_email_valid+is_email_verified -> emailVerified MUST be false
        server.expect(requestTo("https://kauth.kakao.com/oauth/token"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"access_token\":\"k-at-1\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://kapi.kakao.com/v2/user/me"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"id\":1001,\"kakao_account\":{\"email\":\"alice@naver.com\",\"is_email_valid\":true,\"is_email_verified\":true}}",
                        MediaType.APPLICATION_JSON));

        // 4) Kakao @kakao.com with is_email_valid+is_email_verified -> emailVerified MUST be true
        server.expect(requestTo("https://kauth.kakao.com/oauth/token"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"access_token\":\"k-at-2\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://kapi.kakao.com/v2/user/me"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"id\":1002,\"kakao_account\":{\"email\":\"alice@kakao.com\",\"is_email_valid\":true,\"is_email_verified\":true}}",
                        MediaType.APPLICATION_JSON));

        HttpOAuthProviderClient client = new HttpOAuthProviderClient(props, objectMapper, builder.build());

        SocialProfile googleExt = client.exchangeGoogle("c1", "http://localhost:8081/oauth/google/callback", null);
        assertThat(googleExt.email()).isEqualTo("alice@company.com");
        assertThat(googleExt.emailVerified()).isFalse();

        SocialProfile googleWs = client.exchangeGoogle("c2", "http://localhost:8081/oauth/google/callback", null);
        assertThat(googleWs.email()).isEqualTo("alice@company.com");
        assertThat(googleWs.emailVerified()).isTrue();

        SocialProfile kakaoExt = client.exchangeKakao("c3", "http://localhost:8081/oauth/kakao/callback", null);
        assertThat(kakaoExt.email()).isEqualTo("alice@naver.com");
        assertThat(kakaoExt.emailVerified()).isFalse();

        SocialProfile kakaoOwned = client.exchangeKakao("c4", "http://localhost:8081/oauth/kakao/callback", null);
        assertThat(kakaoOwned.email()).isEqualTo("alice@kakao.com");
        assertThat(kakaoOwned.emailVerified()).isTrue();

        server.verify();
    }
}
