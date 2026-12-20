package app.bottleuniverse.auth.config;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.interfaces.ECPrivateKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.List;
import java.util.Set;

/**
 * 인증·JWT·OAuth·이메일·Rate Limit 설정.
 * 모든 환경에서 JWT secret의 UTF-8 바이트 길이(>= 32)를 기동 시 검증하며,
 * production 환경에서는 개발 시크릿, 비-HTTPS redirect URI, console 이메일 백엔드를 차단한다.
 * 명시적으로 활성화하면 Expo Web의 제공자별 localhost 콜백을 허용한다.
 */
@ConfigurationProperties(prefix = "app.auth")
public class AuthProperties {

    public static final String DEVELOPMENT_JWT_SECRET = "development-secret-change-me-32-bytes";
    public static final String EXAMPLE_JWT_SECRET = "dev-only-change-me-to-32-plus-char-secret";
    private static final Set<String> DISALLOWED_PRODUCTION_JWT_SECRETS = Set.of(
            DEVELOPMENT_JWT_SECRET,
            EXAMPLE_JWT_SECRET
    );
    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "::1");
    private static final String GOOGLE_LOCAL_WEB_CALLBACK = "http://localhost:8081/oauth/google/callback";
    private static final String KAKAO_LOCAL_WEB_CALLBACK = "http://localhost:8081/oauth/kakao/callback";
    private static final List<String> DEV_GOOGLE_REDIRECTS = List.of(
            "http://localhost:8000/docs",
            GOOGLE_LOCAL_WEB_CALLBACK
    );
    private static final List<String> DEV_KAKAO_REDIRECTS = List.of(
            "http://localhost:8000/docs",
            KAKAO_LOCAL_WEB_CALLBACK
    );

    private static final String EXPECTED_APPLE_CLIENT_ID = "com.bottleuniverse.app";
    private static final ECParameterSpec P256_SPEC = resolveP256Spec();

    private static ECParameterSpec resolveP256Spec() {
        try {
            AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
            params.init(new ECGenParameterSpec("secp256r1"));
            return params.getParameterSpec(ECParameterSpec.class);
        } catch (Exception ex) {
            throw new IllegalStateException("secp256r1 EC parameter spec unavailable", ex);
        }
    }

    private String jwtSecret = DEVELOPMENT_JWT_SECRET;
    private int accessTokenMinutes = 15;
    private int refreshTokenDays = 30;
    private int refreshAbsoluteDays = 90;
    private int refreshReuseGraceSeconds = 5;
    private int emailVerificationHours = 24;
    private String emailVerificationUrl = "bottleuniverse://verify";
    private String emailBackend = "console";
    private String emailFrom = "no-reply@bottle-universe.local";
    private String smtpHost = "";
    private String googleClientId = "";
    private String googleClientSecret = "";
    private List<String> googleRedirectUris = List.of();
    private String kakaoClientId = "";
    private String kakaoClientSecret = "";
    private String kakaoAdminKey = "";
    private List<String> kakaoRedirectUris = List.of();
    private String appleClientId = "";
    private String appleTeamId = "";
    private String appleKeyId = "";
    private String applePrivateKey = "";
    private boolean allowLocalWebCallbacks;
    private RateLimit rateLimit = new RateLimit();
    private AccountDeletion accountDeletion = new AccountDeletion();
    private Cleanup cleanup = new Cleanup();

    @Value("${app.env:development}")
    private String appEnv = "development";

    @PostConstruct
    void validateStartup() {
        assertSafe(appEnv);
    }

    public void assertSafe(String env) {
        if (jwtSecret == null || jwtSecret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("JWT_SECRET must be at least 32 UTF-8 bytes in all environments");
        }
        boolean production = "production".equalsIgnoreCase(env);
        if (production && DISALLOWED_PRODUCTION_JWT_SECRETS.contains(jwtSecret)) {
            throw new IllegalStateException("JWT_SECRET must not use a development or example secret in production");
        }
        if (production && hasText(googleClientId) && redirectUrisFor("google", env).isEmpty()) {
            throw new IllegalStateException("GOOGLE_REDIRECT_URIS is required in production when GOOGLE_CLIENT_ID is set");
        }
        if (production && hasText(kakaoClientId) && redirectUrisFor("kakao", env).isEmpty()) {
            throw new IllegalStateException("KAKAO_REDIRECT_URIS is required in production when KAKAO_CLIENT_ID is set");
        }
        if (production && hasText(kakaoClientId) && !hasText(kakaoAdminKey)) {
            throw new IllegalStateException("KAKAO_ADMIN_KEY is required in production when KAKAO_CLIENT_ID is set");
        }
        for (String uri : redirectUrisFor("google", env)) {
            validateWebUrl(uri, production && !(allowLocalWebCallbacks && GOOGLE_LOCAL_WEB_CALLBACK.equals(uri)));
        }
        for (String uri : redirectUrisFor("kakao", env)) {
            validateWebUrl(uri, production && !(allowLocalWebCallbacks && KAKAO_LOCAL_WEB_CALLBACK.equals(uri)));
        }
        if (!"bottleuniverse://verify".equals(emailVerificationUrl) || !"development".equalsIgnoreCase(env)) {
            validateWebUrl(emailVerificationUrl, production);
        }
        if (emailVerificationUrl == null || emailVerificationUrl.contains("?")) {
            throw new IllegalArgumentException("EMAIL_VERIFICATION_URL must not include a query");
        }
        URI parsedVerify = URI.create(emailVerificationUrl);
        if (parsedVerify.getRawQuery() != null) {
            throw new IllegalArgumentException("EMAIL_VERIFICATION_URL must not include a query");
        }
        if (production && (!"smtp".equalsIgnoreCase(emailBackend) || !hasText(smtpHost))) {
            throw new IllegalStateException("Production email verification requires EMAIL_BACKEND=smtp and SMTP_HOST");
        }
        boolean anyApple = hasText(appleClientId) || hasText(appleTeamId) || hasText(appleKeyId) || hasText(applePrivateKeyPem());
        if (production && anyApple) {
            if (!isAppleConfigured()) {
                throw new IllegalStateException(
                        "APPLE_CLIENT_ID, APPLE_TEAM_ID, APPLE_KEY_ID, and APPLE_PRIVATE_KEY must all be configured together"
                );
            }
            if (!EXPECTED_APPLE_CLIENT_ID.equals(appleClientId.strip())) {
                throw new IllegalStateException(
                        "APPLE_CLIENT_ID must be " + EXPECTED_APPLE_CLIENT_ID + " in production"
                );
            }
            parseAppleEcPrivateKey();
        }
    }

    public String applePrivateKeyPem() {
        if (!hasText(applePrivateKey)) {
            return "";
        }
        return applePrivateKey.replace("\\n", "\n").strip();
    }

    public boolean isAppleConfigured() {
        return hasText(appleClientId) && hasText(appleTeamId) && hasText(appleKeyId) && hasText(applePrivateKeyPem());
    }

    public ECPrivateKey parseAppleEcPrivateKey() {
        String pem = applePrivateKeyPem();
        if (!hasText(pem)) {
            throw new IllegalStateException("APPLE_PRIVATE_KEY is missing");
        }
        String normalized = pem
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replaceAll("\\s+", "");
        try {
            byte[] der = Base64.getDecoder().decode(normalized);
            PrivateKey key = KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(der));
            if (!(key instanceof ECPrivateKey ecKey)) {
                throw new IllegalStateException("APPLE_PRIVATE_KEY must be an EC private key for ES256 signing");
            }
            ECParameterSpec keyParams = ecKey.getParams();
            if (!P256_SPEC.getCurve().equals(keyParams.getCurve())
                    || !P256_SPEC.getOrder().equals(keyParams.getOrder())
                    || !P256_SPEC.getGenerator().equals(keyParams.getGenerator())
                    || P256_SPEC.getCofactor() != keyParams.getCofactor()) {
                throw new IllegalStateException("APPLE_PRIVATE_KEY must use the P-256 (secp256r1) curve for ES256 signing");
            }
            return ecKey;
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("APPLE_PRIVATE_KEY must be a valid PEM-encoded PKCS#8 EC private key");
        }
    }

    public List<String> redirectUrisFor(String provider) {
        return redirectUrisFor(provider, appEnv);
    }

    public List<String> redirectUrisFor(String provider, String env) {
        List<String> configured = "google".equals(provider) ? googleRedirectUris : kakaoRedirectUris;
        List<String> cleaned = configured == null ? List.of() : configured.stream()
                .map(String::strip)
                .filter(s -> !s.isEmpty())
                .toList();
        if (!cleaned.isEmpty()) {
            return cleaned;
        }
        if ("development".equalsIgnoreCase(env)) {
            return "google".equals(provider) ? DEV_GOOGLE_REDIRECTS : DEV_KAKAO_REDIRECTS;
        }
        return List.of();
    }

    private static void validateWebUrl(String value, boolean production) {
        if (value == null || value.contains("*") || value.chars().anyMatch(c -> Character.isWhitespace(c) || c < 32 || c == 127)) {
            throw new IllegalArgumentException("URLs must not contain wildcards, whitespace, or control characters");
        }
        URI uri = URI.create(value);
        if (uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("URL must have a host and no credentials or fragment");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            if (production || !"http".equalsIgnoreCase(uri.getScheme()) || !LOOPBACK_HOSTS.contains(uri.getHost())) {
                throw new IllegalArgumentException("HTTPS is required except for development loopback URLs");
            }
        }
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    public boolean isAllowLocalWebCallbacks() {
        return allowLocalWebCallbacks;
    }

    public void setAllowLocalWebCallbacks(boolean allowLocalWebCallbacks) {
        this.allowLocalWebCallbacks = allowLocalWebCallbacks;
    }

    public String getJwtSecret() {
        return jwtSecret;
    }

    public void setJwtSecret(String jwtSecret) {
        this.jwtSecret = jwtSecret;
    }

    public int getAccessTokenMinutes() {
        return accessTokenMinutes;
    }

    public void setAccessTokenMinutes(int accessTokenMinutes) {
        this.accessTokenMinutes = accessTokenMinutes;
    }

    public int getRefreshTokenDays() {
        return refreshTokenDays;
    }

    public void setRefreshTokenDays(int refreshTokenDays) {
        this.refreshTokenDays = refreshTokenDays;
    }

    public int getRefreshAbsoluteDays() {
        return refreshAbsoluteDays;
    }

    public void setRefreshAbsoluteDays(int refreshAbsoluteDays) {
        this.refreshAbsoluteDays = refreshAbsoluteDays;
    }

    public int getRefreshReuseGraceSeconds() {
        return refreshReuseGraceSeconds;
    }

    public void setRefreshReuseGraceSeconds(int refreshReuseGraceSeconds) {
        this.refreshReuseGraceSeconds = refreshReuseGraceSeconds;
    }

    public int getEmailVerificationHours() {
        return emailVerificationHours;
    }

    public void setEmailVerificationHours(int emailVerificationHours) {
        this.emailVerificationHours = emailVerificationHours;
    }

    public String getEmailVerificationUrl() {
        return emailVerificationUrl;
    }

    public void setEmailVerificationUrl(String emailVerificationUrl) {
        this.emailVerificationUrl = emailVerificationUrl;
    }

    public String getEmailBackend() {
        return emailBackend;
    }

    public void setEmailBackend(String emailBackend) {
        this.emailBackend = emailBackend;
    }

    public String getEmailFrom() {
        return emailFrom;
    }

    public void setEmailFrom(String emailFrom) {
        this.emailFrom = emailFrom;
    }

    public String getSmtpHost() {
        return smtpHost;
    }

    public void setSmtpHost(String smtpHost) {
        this.smtpHost = smtpHost;
    }

    public String getGoogleClientId() {
        return googleClientId;
    }

    public void setGoogleClientId(String googleClientId) {
        this.googleClientId = googleClientId;
    }

    public String getGoogleClientSecret() {
        return googleClientSecret;
    }

    public void setGoogleClientSecret(String googleClientSecret) {
        this.googleClientSecret = googleClientSecret;
    }

    public List<String> getGoogleRedirectUris() {
        return googleRedirectUris;
    }

    public void setGoogleRedirectUris(List<String> googleRedirectUris) {
        this.googleRedirectUris = googleRedirectUris;
    }

    public String getKakaoClientId() {
        return kakaoClientId;
    }

    public void setKakaoClientId(String kakaoClientId) {
        this.kakaoClientId = kakaoClientId;
    }

    public String getKakaoClientSecret() {
        return kakaoClientSecret;
    }

    public void setKakaoClientSecret(String kakaoClientSecret) {
        this.kakaoClientSecret = kakaoClientSecret;
    }

    public String getKakaoAdminKey() {
        return kakaoAdminKey;
    }

    public void setKakaoAdminKey(String kakaoAdminKey) {
        this.kakaoAdminKey = kakaoAdminKey;
    }

    public List<String> getKakaoRedirectUris() {
        return kakaoRedirectUris;
    }

    public void setKakaoRedirectUris(List<String> kakaoRedirectUris) {
        this.kakaoRedirectUris = kakaoRedirectUris;
    }

    public String getAppleClientId() {
        return appleClientId;
    }

    public void setAppleClientId(String appleClientId) {
        this.appleClientId = appleClientId;
    }

    public String getAppleTeamId() {
        return appleTeamId;
    }

    public void setAppleTeamId(String appleTeamId) {
        this.appleTeamId = appleTeamId;
    }

    public String getAppleKeyId() {
        return appleKeyId;
    }

    public void setAppleKeyId(String appleKeyId) {
        this.appleKeyId = appleKeyId;
    }

    public String getApplePrivateKey() {
        return applePrivateKey;
    }

    public void setApplePrivateKey(String applePrivateKey) {
        this.applePrivateKey = applePrivateKey;
    }

    public RateLimit getRateLimit() {
        return rateLimit;
    }

    public void setRateLimit(RateLimit rateLimit) {
        this.rateLimit = rateLimit;
    }

    public AccountDeletion getAccountDeletion() {
        return accountDeletion;
    }

    public void setAccountDeletion(AccountDeletion accountDeletion) {
        this.accountDeletion = accountDeletion;
    }

    public Cleanup getCleanup() {
        return cleanup;
    }

    public void setCleanup(Cleanup cleanup) {
        this.cleanup = cleanup;
    }

    public static class AccountDeletion {
        private int maxConcurrent = 3;
        private long budgetMs = 20_000;
        private int lockTimeoutMs = 5_000;

        public int getMaxConcurrent() {
            return maxConcurrent;
        }

        public void setMaxConcurrent(int maxConcurrent) {
            this.maxConcurrent = maxConcurrent;
        }

        public long getBudgetMs() {
            return budgetMs;
        }

        public void setBudgetMs(long budgetMs) {
            this.budgetMs = budgetMs;
        }

        public int getLockTimeoutMs() {
            return lockTimeoutMs;
        }

        public void setLockTimeoutMs(int lockTimeoutMs) {
            this.lockTimeoutMs = lockTimeoutMs;
        }
    }

    public static class Cleanup {
        private boolean enabled = true;
        private long pollIntervalMs = 60_000;
        private int batchSize = 20;
        private int leaseSeconds = 120;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public long getPollIntervalMs() {
            return pollIntervalMs;
        }

        public void setPollIntervalMs(long pollIntervalMs) {
            this.pollIntervalMs = pollIntervalMs;
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }

        public int getLeaseSeconds() {
            return leaseSeconds;
        }

        public void setLeaseSeconds(int leaseSeconds) {
            this.leaseSeconds = leaseSeconds;
        }
    }

    public static class RateLimit {
        private boolean enabled = true;
        private int maxRequests = 20;
        private int windowSeconds = 60;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getMaxRequests() {
            return maxRequests;
        }

        public void setMaxRequests(int maxRequests) {
            this.maxRequests = maxRequests;
        }

        public int getWindowSeconds() {
            return windowSeconds;
        }

        public void setWindowSeconds(int windowSeconds) {
            this.windowSeconds = windowSeconds;
        }
    }
}
