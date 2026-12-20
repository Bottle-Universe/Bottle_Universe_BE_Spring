package app.bottleuniverse.auth.external;

import app.bottleuniverse.auth.config.AuthProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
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
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AppleOAuthAndConfigTest {

    private static RSAPrivateKey rsaPrivate;
    private static RSAPublicKey rsaPublic;
    private static ECPrivateKey ecPrivate;
    private static ECPublicKey ecPublic;
    private static String ecPrivatePemEscaped;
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

        String b64 = Base64.getEncoder().encodeToString(ecPrivate.getEncoded());
        ecPrivatePemEscaped = "-----BEGIN PRIVATE KEY-----\\n" + b64 + "\\n-----END PRIVATE KEY-----\\n";

        String n = Base64.getUrlEncoder().withoutPadding().encodeToString(unsignedBytes(rsaPublic.getModulus().toByteArray()));
        String e = Base64.getUrlEncoder().withoutPadding().encodeToString(unsignedBytes(rsaPublic.getPublicExponent().toByteArray()));
        jwksJson = new ObjectMapper().writeValueAsString(Map.of(
                "keys", List.of(Map.of("kty", "RSA", "kid", "apple-kid-1", "alg", "RS256", "use", "sig", "n", n, "e", e))
        ));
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
        props.setAppleClientId("com.bottleuniverse.app");
        props.setAppleTeamId("34JRG7SP43");
        props.setAppleKeyId("B247BF9QJ5");
        props.setApplePrivateKey(ecPrivatePemEscaped);
        props.setKakaoAdminKey("kakao-admin-test-key");
        return props;
    }

    private static String signAppleIdToken(String sub, String aud, String iss, String rawNonce, String email, Object emailVerified, long expOffsetSec) throws Exception {
        Instant now = Instant.now();
        var builder = Jwts.builder()
                .header().keyId("apple-kid-1").and()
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
    void appleClientSecretAndCodeExchangeVerifySubjectAndRevokeAndKakaoUnlink() throws Exception {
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
                        "refresh_token", "apple-rt-99",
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

        server.expect(requestTo(HttpOAuthProviderClient.APPLE_REVOKE_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(containsString("token_type_hint=refresh_token")))
                .andRespond(withSuccess("", MediaType.TEXT_PLAIN));

        server.expect(requestTo(HttpOAuthProviderClient.APPLE_REVOKE_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withBadRequest());

        server.expect(requestTo(HttpOAuthProviderClient.KAKAO_UNLINK_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "KakaoAK kakao-admin-test-key"))
                .andExpect(content().string(containsString("target_id=778899")))
                .andRespond(withSuccess("{\"id\":778899}", MediaType.APPLICATION_JSON));

        HttpOAuthProviderClient client = new HttpOAuthProviderClient(configuredAppleProps(), objectMapper, builder.build());

        // ES256 client secret verifies with matching EC public key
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

        // Matching code exchange succeeds
        String rt = client.exchangeAppleCode("code-ok", "apple-sub-99");
        assertThat(rt).isEqualTo("apple-rt-99");

        // Mismatched sub in exchanged id_token is rejected
        assertThatThrownBy(() -> client.exchangeAppleCode("code-mismatch", "apple-sub-99"))
                .isInstanceOf(OAuthExchangeException.class);

        // Revoke succeeds then fails with ProviderRevokeException
        client.revokeAppleToken("apple-rt-99");
        assertThatThrownBy(() -> client.revokeAppleToken("apple-rt-99"))
                .isInstanceOf(ProviderRevokeException.class);

        // Kakao unlink succeeds
        client.unlinkKakaoUser("778899");

        server.verify();
    }

    @Test
    void productionSettingsValidateAppleConfigCompletenessAndKeyFormat() {
        AuthProperties valid = configuredAppleProps();
        valid.assertSafe("production");

        AuthProperties partial = configuredAppleProps();
        partial.setApplePrivateKey("");
        assertThatThrownBy(() -> partial.assertSafe("production"))
                .isInstanceOf(IllegalStateException.class);

        AuthProperties badPem = configuredAppleProps();
        badPem.setApplePrivateKey("-----BEGIN PRIVATE KEY-----\\nnot-valid-ec-key\\n-----END PRIVATE KEY-----");
        assertThatThrownBy(() -> badPem.assertSafe("production"))
                .isInstanceOf(IllegalStateException.class);
    }
}
