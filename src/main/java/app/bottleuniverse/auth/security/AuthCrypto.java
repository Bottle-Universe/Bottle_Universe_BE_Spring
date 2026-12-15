package app.bottleuniverse.auth.security;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.text.Normalizer;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Python {@code bottleuniverse/auth/security.py}와 암호학적·정규화 100% 호환되는 유틸리티.
 *
 * <ul>
 *   <li>Argon2id: {@code {argon2}} 접두사 없는 순수 PHC 문자열({@code $argon2id$v=19$...}) 생성 및 {@code pwdlib} 해시 검증</li>
 *   <li>Timing Attack 방어: 존재하지 않는 계정 로그인 시에도 Dummy Argon2id 검증 수행</li>
 *   <li>토큰 해시: SHA-256 소문자 64자 hex</li>
 * </ul>
 */
@Component
public class AuthCrypto {

    private static final Pattern NICKNAME_PATTERN = Pattern.compile("^[A-Za-z0-9_가-힣]{2,20}$");
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final HexFormat HEX = HexFormat.of();

    private final Argon2PasswordEncoder argon2Encoder;
    private final String dummyHash;

    public AuthCrypto() {
        // saltLength=16, hashLength=32, parallelism=1, memory=16384KB, iterations=2
        // verifies any valid PHC $argon2id$ string regardless of m/t/p (including pwdlib defaults).
        this.argon2Encoder = Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8();
        this.dummyHash = this.argon2Encoder.encode("not-a-real-password");
    }

    public record NormalizedNickname(String value, String key) {
    }

    public String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    public NormalizedNickname normalizeNickname(String nickname) {
        if (nickname == null) {
            throw new ApiException(ErrorCode.INVALID_NICKNAME);
        }
        String value = Normalizer.normalize(nickname, Normalizer.Form.NFKC).trim();
        if (!NICKNAME_PATTERN.matcher(value).matches()) {
            throw new ApiException(ErrorCode.INVALID_NICKNAME);
        }
        return new NormalizedNickname(value, value.toLowerCase(Locale.ROOT));
    }

    public String hashPassword(String rawPassword) {
        return argon2Encoder.encode(rawPassword);
    }

    public boolean verifyPassword(String rawPassword, String encodedHash) {
        if (encodedHash == null || encodedHash.isBlank()) {
            argon2Encoder.matches(rawPassword, dummyHash);
            return false;
        }
        try {
            return argon2Encoder.matches(rawPassword, encodedHash);
        } catch (IllegalArgumentException ex) {
            argon2Encoder.matches(rawPassword, dummyHash);
            return false;
        }
    }

    public String generateOpaqueToken() {
        byte[] bytes = new byte[48];
        SECURE_RANDOM.nextBytes(bytes);
        return URL_ENCODER.encodeToString(bytes);
    }

    public String tokenDigest(String rawToken) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(rawToken.getBytes(StandardCharsets.UTF_8));
            return HEX.formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
