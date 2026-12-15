package app.bottleuniverse.auth;

import app.bottleuniverse.auth.config.AuthProperties;
import app.bottleuniverse.auth.security.AuthCrypto;
import app.bottleuniverse.auth.security.JwtTokenProvider;
import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
    void verifiesRealPythonPwdlibArgon2idHashWithoutPrefix() {
        assertThat(crypto.verifyPassword("WhiskyLover2026!", PYTHON_PWDLIB_ARGON2_HASH)).isTrue();
        assertThat(crypto.verifyPassword("WrongPassword123!", PYTHON_PWDLIB_ARGON2_HASH)).isFalse();
        assertThat(crypto.verifyPassword("Anything", null)).isFalse();

        String javaHash = crypto.hashPassword("JavaGenerated2026!");
        assertThat(javaHash).startsWith("$argon2id$");
        assertThat(javaHash).doesNotStartWith("{argon2}");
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
    void normalizesNicknameWithNfkcAndRejectsInvalidCharacters() {
        // Full-width ASCII characters normalize via NFKC to half-width and lowercase key
        AuthCrypto.NormalizedNickname fullWidth = crypto.normalizeNickname("　Ｂｏｔｔｌｅ_123 ");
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
    void productionGuardRejectsDevSecretAndInsecureRedirectUri() {
        AuthProperties props = new AuthProperties();
        assertThatThrownBy(() -> props.assertSafe("production"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_SECRET");

        props.setJwtSecret("prod-strong-random-secret-key-at-least-32-chars-0123456789");
        props.setEmailVerificationUrl("https://auth.bottleuniverse.app/verify");
        props.setGoogleClientId("google-client-id");
        props.setGoogleRedirectUris(List.of("http://localhost:8081/oauth/google/callback"));
        assertThatThrownBy(() -> props.assertSafe("production"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("HTTPS");

        props.setGoogleRedirectUris(List.of("https://auth.bottleuniverse.app/oauth/google/callback"));
        props.assertSafe("production");
    }
}
