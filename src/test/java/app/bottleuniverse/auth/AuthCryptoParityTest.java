package app.bottleuniverse.auth;

import app.bottleuniverse.auth.config.AuthProperties;
import app.bottleuniverse.auth.security.AuthCrypto;
import app.bottleuniverse.auth.security.AuthRateLimitFilter;
import app.bottleuniverse.auth.security.AuthRateLimiter;
import app.bottleuniverse.auth.security.JwtTokenProvider;
import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.common.ratelimit.FixedWindowRateLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Python {@code pwdlib} Argon2id 해시 및 {@code PyJWT} HS256 토큰과의 암호학적 상호 호환성 +
 * 운영 보안 설정 검증 테스트.
 */
public class AuthCryptoParityTest {

    // Generated directly by Bottle_Universe_BE/.venv Python pwdlib.PasswordHash.recommended()
    public static final String PYTHON_PWDLIB_ARGON2_HASH =
            "$argon2id$v=19$m=65536,t=3,p=4$2QWHRZf/cQftav1n9xo4eA$a8CkEzrZee1UkBEoPvwqU3HG/421isY8nGjgb4HpKKg";

    // Generated directly by Bottle_Universe_BE/.venv PyJWT HS256 with raw UTF-8 dev secret
    public static final String PYTHON_PYJWT_ACCESS_TOKEN =
            "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9."
                    + "eyJzdWIiOiJsZWdhY3ktdXNlci0wMDEiLCJ0eXBlIjoiYWNjZXNzIiwiaWF0IjoxNzk3MzUxMjQ3LCJleHAiOjIxMTI3MTEyNDd9."
                    + "yWWZT66y8yMR37pkAgmkd3siDAIABbwj9Wo6P899Z0c";

    private final AuthCrypto crypto = new AuthCrypto();

    @Test
    void verifiesRealPythonPwdlibArgon2idHashAndMatchesExactCostParameters() {
        assertThat(crypto.verifyPassword("WhiskyLover2026!", PYTHON_PWDLIB_ARGON2_HASH)).isTrue();
        assertThat(crypto.verifyPassword("WrongPassword123!", PYTHON_PWDLIB_ARGON2_HASH)).isFalse();
        assertThat(crypto.verifyPassword("Anything", null)).isFalse();
        assertThat(crypto.verifyPassword("Anything", "corrupted-not-phc")).isFalse();

        // Both Java-generated hashes and dummy hash must match Python pwdlib parameters (m=65536,t=3,p=4)
        String javaHash = crypto.hashPassword("JavaGenerated2026!");
        assertThat(javaHash).startsWith("$argon2id$v=19$m=65536,t=3,p=4$");
        assertThat(javaHash).doesNotStartWith("{argon2}");
        assertThat(crypto.dummyHashForTesting()).startsWith("$argon2id$v=19$m=65536,t=3,p=4$");
        assertThat(crypto.verifyPassword("JavaGenerated2026!", javaHash)).isTrue();
    }

    @Test
    void decodesRealPyJwtRawUtf8Hs256AccessTokenAndIssuesCompatibleToken() {
        AuthProperties props = new AuthProperties();
        JwtTokenProvider provider = new JwtTokenProvider(props);

        String decodedSubject = provider.decodeAccessUserId(PYTHON_PYJWT_ACCESS_TOKEN);
        assertThat(decodedSubject).isEqualTo("legacy-user-001");

        JwtTokenProvider.IssuedAccessToken issued = provider.issueAccessToken("spring-user-002");
        assertThat(issued.expiresInSeconds()).isEqualTo(900);
        assertThat(provider.decodeAccessUserId(issued.token())).isEqualTo("spring-user-002");

        assertThatThrownBy(() -> provider.decodeAccessUserId("not.a.valid.jwt"))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).errorCode())
                .isEqualTo(ErrorCode.INVALID_ACCESS_TOKEN);
    }

    @Test
    void normalizesNicknameWithNfkcUnicodeStripAndRejectsInvalidCharacters() {
        // Full-width ASCII + Unicode whitespace (U+2028) normalize via NFKC + strip()
        AuthCrypto.NormalizedNickname fullWidth = crypto.normalizeNickname("\u2028　Ｂｏｔｔｌｅ_123 ");
        assertThat(fullWidth.value()).isEqualTo("Bottle_123");
        assertThat(fullWidth.key()).isEqualTo("bottle_123");

        AuthCrypto.NormalizedNickname korean = crypto.normalizeNickname("위스키탐험가_01");
        assertThat(korean.value()).isEqualTo("위스키탐험가_01");
        assertThat(korean.key()).isEqualTo("위스키탐험가_01");

        assertThatThrownBy(() -> crypto.normalizeNickname("bad-nick!"))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).errorCode())
                .isEqualTo(ErrorCode.INVALID_NICKNAME);
    }

    @Test
    void securityGuardsEnforceSecretBytesEverywhereAndSmtpInProduction() {
        // Even in development, < 32 UTF-8 bytes secret must fail fast
        AuthProperties shortSecretProps = new AuthProperties();
        shortSecretProps.setJwtSecret("too-short-secret");
        assertThatThrownBy(() -> shortSecretProps.assertSafe("development"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("32 UTF-8 bytes");

        // Production rejects dev secret and .env.example secret
        AuthProperties props = new AuthProperties();
        assertThatThrownBy(() -> props.assertSafe("production"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_SECRET");

        AuthProperties exampleSecretProps = new AuthProperties();
        exampleSecretProps.setJwtSecret(AuthProperties.EXAMPLE_JWT_SECRET);
        assertThatThrownBy(() -> exampleSecretProps.assertSafe("production"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_SECRET");

        // Reject trailing '?' empty query in EMAIL_VERIFICATION_URL
        AuthProperties trailingQueryProps = new AuthProperties();
        trailingQueryProps.setEmailVerificationUrl("https://auth.bottleuniverse.app/verify?");
        assertThatThrownBy(() -> trailingQueryProps.assertSafe("development"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("query");

        // Production rejects HTTP redirect URI
        props.setJwtSecret("prod-strong-random-secret-key-at-least-32-chars-0123456789");
        props.setEmailVerificationUrl("https://auth.bottleuniverse.app/verify");
        props.setGoogleClientId("google-client-id");
        props.setGoogleRedirectUris(List.of("http://localhost:8081/oauth/google/callback"));
        assertThatThrownBy(() -> props.assertSafe("production"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("HTTPS");

        // Production rejects console email backend / missing SMTP_HOST
        props.setGoogleRedirectUris(List.of("https://auth.bottleuniverse.app/oauth/google/callback"));
        assertThatThrownBy(() -> props.assertSafe("production"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SMTP_HOST");

        props.setEmailBackend("smtp");
        props.setSmtpHost("smtp.example.com");
        props.assertSafe("production");
    }

    @Test
    void productionLocalWebOptInAllowsOnlyTheMatchingProvidersCallback() {
        AuthProperties props = new AuthProperties();
        props.setJwtSecret("prod-strong-random-secret-key-at-least-32-chars-0123456789");
        props.setEmailVerificationUrl("https://auth.bottleuniverse.app/verify");
        props.setEmailBackend("smtp");
        props.setSmtpHost("smtp.example.com");
        props.setAllowLocalWebCallbacks(true);
        props.setGoogleRedirectUris(List.of("http://localhost:8081/oauth/google/callback"));
        props.setKakaoRedirectUris(List.of("http://localhost:8081/oauth/kakao/callback"));
        props.assertSafe("production");

        props.setGoogleRedirectUris(List.of("http://localhost:8081/oauth/kakao/callback"));
        assertThatThrownBy(() -> props.assertSafe("production"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("HTTPS");

        props.setGoogleRedirectUris(List.of("http://localhost:8081/oauth/google/callback"));
        props.setEmailVerificationUrl("http://localhost:8081/auth/verify-email");
        assertThatThrownBy(() -> props.assertSafe("production"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("HTTPS");
    }

    @Test
    void rateLimitFilterNeverTrustsRawXForwardedForHeaderDirectly() throws Exception {
        AuthRateLimiter limiter = Mockito.mock(AuthRateLimiter.class);
        when(limiter.check(eq("_v1_auth_email_login"), eq("203.0.113.10")))
                .thenReturn(new FixedWindowRateLimiter.Decision(false, 42));

        AuthRateLimitFilter filter = new AuthRateLimitFilter(limiter, new ObjectMapper());
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/v1/auth/email/login");
        req.setRemoteAddr("203.0.113.10");
        req.addHeader("X-Forwarded-For", "198.51.100.1, 198.51.100.2");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        FilterChain chain = Mockito.mock(FilterChain.class);

        filter.doFilter(req, resp, chain);

        verify(limiter).check("_v1_auth_email_login", "203.0.113.10");
        assertThat(resp.getStatus()).isEqualTo(429);
        assertThat(resp.getHeader("Retry-After")).isEqualTo("42");

        // Percent-encoded path (e.g., /v1/auth/email/%73ignup) must NOT bypass IP rate limit
        when(limiter.check(eq("_v1_auth_email_signup"), eq("203.0.113.10")))
                .thenReturn(new FixedWindowRateLimiter.Decision(false, 30));
        MockHttpServletRequest encodedReq = new MockHttpServletRequest("POST", "/v1/auth/email/%73ignup");
        encodedReq.setRemoteAddr("203.0.113.10");
        MockHttpServletResponse encodedResp = new MockHttpServletResponse();
        filter.doFilter(encodedReq, encodedResp, chain);
        verify(limiter).check("_v1_auth_email_signup", "203.0.113.10");
        assertThat(encodedResp.getStatus()).isEqualTo(429);
    }
}
