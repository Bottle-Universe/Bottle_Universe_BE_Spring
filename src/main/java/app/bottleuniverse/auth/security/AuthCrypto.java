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
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;

/**
 * Python {@code bottleuniverse/auth/security.py}와 암호학적·정규화 100% 호환되는 유틸리티.
 *
 * <ul>
 *   <li>Argon2id 파라미터를 Python {@code pwdlib}(argon2-cffi 기본값: {@code m=65536, t=3, p=4})과
 *       동일하게 맞춰 신규 해시 강도를 유지하고, 미존재 계정의 Dummy Hash 검증 타이밍 오라클을 제거한다.</li>
 *   <li>가상 스레드 환경에서 동시 Argon2(64MiB/call) 폭주로 인한 OOM을 막기 위해
 *       {@link Semaphore}로 동시 해싱/검증 수를 CPU 코어 기준으로 제한한다.</li>
 *   <li>유니코드 공백 제거는 Java 11+ {@link String#strip()}을 사용해 Python {@code str.strip()}과 일치시킨다.</li>
 * </ul>
 */
@Component
public class AuthCrypto {

    private static final Pattern NICKNAME_PATTERN = Pattern.compile("^[A-Za-z0-9_가-힣]{2,20}$");
    private static final Pattern ARGON2_PHC_PATTERN = Pattern.compile("^\\$argon2(?:id|i|d)\\$v=\\d+\\$m=\\d+,t=\\d+,p=\\d+\\$[^$]+\\$[^$]+$");
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final HexFormat HEX = HexFormat.of();

    private final Argon2PasswordEncoder argon2Encoder;
    private final String dummyHash;
    private final Semaphore argon2Permits;

    public AuthCrypto() {
        // Matches Python pwdlib/argon2-cffi recommended parameters: salt=16, hash=32, p=4, m=65536KiB, t=3
        this.argon2Encoder = new Argon2PasswordEncoder(16, 32, 4, 65536, 3);
        this.dummyHash = this.argon2Encoder.encode("not-a-real-password");
        int permits = Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors()));
        this.argon2Permits = new Semaphore(permits, true);
    }

    public record NormalizedNickname(String value, String key) {
    }

    public String normalizeEmail(String email) {
        return email.strip().toLowerCase(Locale.ROOT);
    }

    public NormalizedNickname normalizeNickname(String nickname) {
        if (nickname == null) {
            throw new ApiException(ErrorCode.INVALID_NICKNAME);
        }
        String value = Normalizer.normalize(nickname, Normalizer.Form.NFKC).strip();
        if (!NICKNAME_PATTERN.matcher(value).matches()) {
            throw new ApiException(ErrorCode.INVALID_NICKNAME);
        }
        return new NormalizedNickname(value, value.toLowerCase(Locale.ROOT));
    }

    public String hashPassword(String rawPassword) {
        return withArgon2Permit(() -> argon2Encoder.encode(rawPassword));
    }

    public boolean verifyPassword(String rawPassword, String encodedHash) {
        if (encodedHash == null || !ARGON2_PHC_PATTERN.matcher(encodedHash).matches()) {
            // Execute dummy verification with identical m=65536,t=3,p=4 cost to prevent timing oracle.
            withArgon2Permit(() -> argon2Encoder.matches(rawPassword, dummyHash));
            return false;
        }
        return withArgon2Permit(() -> argon2Encoder.matches(rawPassword, encodedHash));
    }

    public String dummyHashForTesting() {
        return dummyHash;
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

    private <T> T withArgon2Permit(java.util.function.Supplier<T> action) {
        try {
            argon2Permits.acquire();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for Argon2 permit", ex);
        }
        try {
            return action.get();
        } finally {
            argon2Permits.release();
        }
    }
}
