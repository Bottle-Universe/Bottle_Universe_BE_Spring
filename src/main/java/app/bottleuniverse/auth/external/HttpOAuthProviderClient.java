package app.bottleuniverse.auth.external;

import app.bottleuniverse.auth.config.AuthProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.io.IOException;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.interfaces.ECPrivateKey;
import java.security.spec.RSAPublicKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Google / Kakao / Apple OAuth 인증 교환·검증 및 계정 탈퇴 시 외부 토큰 폐기/연결 끊기 클라이언트.
 *
 * <ul>
 *   <li>폼 본문을 UTF-8 {@code byte[]}로 직접 인코딩해 전송하므로 Spring Web/FormHttpMessageConverter
 *       DEBUG 로그가 활성화되어도 client_secret, authorization code, Apple refresh token 원문이 노출되지 않는다.</li>
 *   <li>provider 응답 원문은 절대 예외 메시지·로그에 포함하지 않으며 allowlist 오류 코드만 기록한다.</li>
 *   <li>Apple JWKS 캐시 미스 재조회에는 최소 30초 간격을 두어 임의 kid 폭주로 인한 외부 호출 과부하를 방지한다.</li>
 * </ul>
 */
@Component
public class HttpOAuthProviderClient implements OAuthProviderClient {

    public static final String APPLE_ISSUER = "https://appleid.apple.com";
    static final String APPLE_JWKS_URL = "https://appleid.apple.com/auth/keys";
    static final String APPLE_TOKEN_URL = "https://appleid.apple.com/auth/token";
    static final String APPLE_REVOKE_URL = "https://appleid.apple.com/auth/revoke";
    static final String KAKAO_UNLINK_URL = "https://kapi.kakao.com/v1/user/unlink";

    private static final String GOOGLE_TOKEN_URL = "https://oauth2.googleapis.com/token";
    private static final String GOOGLE_USERINFO_URL = "https://openidconnect.googleapis.com/v1/userinfo";
    private static final String KAKAO_TOKEN_URL = "https://kauth.kakao.com/oauth/token";
    private static final String KAKAO_USERINFO_URL = "https://kapi.kakao.com/v2/user/me";
    private static final Duration APPLE_JWKS_TTL = Duration.ofHours(1);
    static final Duration APPLE_JWKS_MIN_REFRESH_INTERVAL = Duration.ofSeconds(30);
    private static final int KAKAO_ALREADY_UNLINKED_CODE = -101;

    private static final Set<String> SAFE_PROVIDER_ERRORS = Set.of(
            "invalid_client", "invalid_grant", "invalid_request", "unauthorized_client",
            "unsupported_grant_type", "unsupported_token_type", "invalid_scope", "access_denied",
            "temporarily_unavailable", "server_error", "KOE010", "KOE320"
    );

    private final AuthProperties authProperties;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;
    private final Clock clock;

    private final Object jwksLock = new Object();
    private volatile Map<String, PublicKey> cachedAppleKeys = Map.of();
    private volatile Instant appleKeysExpiresAt = Instant.EPOCH;
    private volatile Instant lastAppleJwksAttemptAt = Instant.EPOCH;

    @Autowired
    public HttpOAuthProviderClient(AuthProperties authProperties, ObjectMapper objectMapper) {
        this(authProperties, objectMapper, defaultRestClient(), Clock.systemUTC());
    }

    HttpOAuthProviderClient(AuthProperties authProperties, ObjectMapper objectMapper, RestClient restClient) {
        this(authProperties, objectMapper, restClient, Clock.systemUTC());
    }

    HttpOAuthProviderClient(
            AuthProperties authProperties,
            ObjectMapper objectMapper,
            RestClient restClient,
            Clock clock
    ) {
        this.authProperties = authProperties;
        this.objectMapper = objectMapper;
        this.restClient = restClient;
        this.clock = clock;
    }

    private static RestClient defaultRestClient() {
        SimpleClientHttpRequestFactory factory = new NoRedirectClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(10));
        return RestClient.builder().requestFactory(factory).build();
    }

    private static final class NoRedirectClientHttpRequestFactory extends SimpleClientHttpRequestFactory {
        @Override
        protected void prepareConnection(HttpURLConnection connection, String httpMethod) throws IOException {
            super.prepareConnection(connection, httpMethod);
            connection.setInstanceFollowRedirects(false);
        }
    }

    @Override
    public SocialProfile exchangeGoogle(String code, String redirectUri, String codeVerifier) {
        if (!hasText(authProperties.getGoogleClientId()) || !hasText(authProperties.getGoogleClientSecret())) {
            throw new OAuthExchangeException("Google OAuth is not configured", "configuration", "missing_credentials", null);
        }
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("code", code);
        form.add("client_id", authProperties.getGoogleClientId());
        form.add("client_secret", authProperties.getGoogleClientSecret());
        form.add("redirect_uri", redirectUri);
        form.add("grant_type", "authorization_code");
        if (hasText(codeVerifier)) {
            form.add("code_verifier", codeVerifier);
        }

        JsonNode tokenNode = postForm(GOOGLE_TOKEN_URL, form);
        String accessToken = textOrNull(tokenNode, "access_token");
        if (!hasText(accessToken)) {
            throw new OAuthExchangeException("Google token missing access_token", "token_exchange", "invalid_response", null);
        }

        JsonNode profile = getJson(GOOGLE_USERINFO_URL, accessToken);
        String subject = textOrNull(profile, "sub");
        if (!hasText(subject)) {
            throw new OAuthExchangeException("Google profile missing subject", "userinfo", "missing_subject", null);
        }
        String email = textOrNull(profile, "email");
        boolean trustedEmail = isTrustedGoogleEmail(
                email,
                profile.path("email_verified").asBoolean(false),
                textOrNull(profile, "hd")
        );
        return new SocialProfile(
                "google",
                subject,
                email,
                trustedEmail,
                textOrNull(profile, "name")
        );
    }

    @Override
    public SocialProfile exchangeKakao(String code, String redirectUri, String codeVerifier) {
        if (!hasText(authProperties.getKakaoClientId())) {
            throw new OAuthExchangeException("Kakao OAuth is not configured", "configuration", "missing_credentials", null);
        }
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "authorization_code");
        form.add("client_id", authProperties.getKakaoClientId());
        form.add("redirect_uri", redirectUri);
        form.add("code", code);
        if (hasText(authProperties.getKakaoClientSecret())) {
            form.add("client_secret", authProperties.getKakaoClientSecret());
        }
        if (hasText(codeVerifier)) {
            form.add("code_verifier", codeVerifier);
        }

        JsonNode tokenNode = postForm(KAKAO_TOKEN_URL, form);
        String accessToken = textOrNull(tokenNode, "access_token");
        if (!hasText(accessToken)) {
            throw new OAuthExchangeException("Kakao token missing access_token", "token_exchange", "invalid_response", null);
        }

        JsonNode profile = getJson(KAKAO_USERINFO_URL, accessToken);
        JsonNode idNode = profile.get("id");
        if (idNode == null || idNode.isNull()) {
            throw new OAuthExchangeException("Kakao profile missing id", "userinfo", "missing_subject", null);
        }
        JsonNode account = profile.path("kakao_account");
        String email = textOrNull(account, "email");
        boolean trustedEmail = isTrustedKakaoEmail(
                email,
                account.path("is_email_valid").asBoolean(false),
                account.path("is_email_verified").asBoolean(false)
        );
        String nickname = textOrNull(account.path("profile"), "nickname");
        return new SocialProfile(
                "kakao",
                idNode.asText(),
                email,
                trustedEmail,
                nickname
        );
    }

    @Override
    public SocialProfile verifyAppleIdentityToken(String identityToken, String rawNonce, String fullName) {
        Claims claims = decodeAppleJwt(identityToken, "identity_token");

        Object nonceObj = claims.get("nonce");
        if (!(nonceObj instanceof String tokenNonce) || tokenNonce.isBlank()) {
            throw new OAuthExchangeException("Apple identity token missing nonce", "identity_token", "missing_nonce", null);
        }
        String expectedNonce = sha256Hex(rawNonce);
        if (!constantTimeEqualsIgnoreCase(tokenNonce, expectedNonce)) {
            throw new OAuthExchangeException("Apple identity token nonce mismatch", "identity_token", "nonce_mismatch", null);
        }

        String subject = claims.getSubject();
        if (!hasText(subject)) {
            throw new OAuthExchangeException("Apple identity token missing sub", "identity_token", "missing_subject", null);
        }

        String rawEmail = claims.get("email", String.class);
        String email = hasText(rawEmail) ? rawEmail.strip() : null;
        boolean emailVerified = email != null && parseBooleanClaim(claims.get("email_verified"));
        String displayName = hasText(fullName) ? fullName.strip() : null;

        return new SocialProfile("apple", subject.strip(), email, emailVerified, displayName);
    }

    @Override
    public String exchangeAppleCode(String authorizationCode, String expectedSubject) {
        String clientSecret = generateAppleClientSecret();
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("client_id", authProperties.getAppleClientId());
        form.add("client_secret", clientSecret);
        form.add("code", authorizationCode);
        form.add("grant_type", "authorization_code");

        JsonNode tokenNode = postForm(APPLE_TOKEN_URL, form);
        String exchangedIdToken = textOrNull(tokenNode, "id_token");
        if (!hasText(exchangedIdToken)) {
            throw new OAuthExchangeException("Apple token response missing id_token", "token_exchange", "missing_id_token", null);
        }
        Claims exchangedClaims = decodeAppleJwt(exchangedIdToken.strip(), "token_exchange");
        String exchangedSub = exchangedClaims.getSubject();
        if (!hasText(exchangedSub) || !constantTimeEquals(exchangedSub.strip(), expectedSubject)) {
            throw new OAuthExchangeException("Apple authorization code subject mismatch", "token_exchange", "subject_mismatch", null);
        }

        String refreshToken = textOrNull(tokenNode, "refresh_token");
        if (!hasText(refreshToken)) {
            throw new OAuthExchangeException("Apple token response missing refresh_token", "token_exchange", "missing_refresh_token", null);
        }
        return refreshToken.strip();
    }

    @Override
    public void revokeAppleToken(String refreshToken) {
        String clientSecret;
        try {
            clientSecret = generateAppleClientSecret();
        } catch (OAuthExchangeException ex) {
            throw new ProviderRevokeException("Apple OAuth is not configured for revocation", "apple", ex.reason(), null, true);
        }
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("client_id", authProperties.getAppleClientId());
        form.add("client_secret", clientSecret);
        form.add("token", refreshToken);
        form.add("token_type_hint", "refresh_token");

        try {
            ResponseEntity<Void> response = restClient.post()
                    .uri(APPLE_REVOKE_URL)
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(encodeFormUrlEncoded(form))
                    .retrieve()
                    .toBodilessEntity();
            int status = response.getStatusCode().value();
            if (status != 200) {
                throw new ProviderRevokeException(
                        "Apple token revocation returned unexpected status",
                        "apple",
                        "unexpected_status",
                        status,
                        false
                );
            }
        } catch (ProviderRevokeException ex) {
            throw ex;
        } catch (RestClientResponseException ex) {
            int status = ex.getStatusCode().value();
            String reason = extractSafeErrorReason(ex);
            boolean permanent = isPermanentRevokeFailure(status, reason);
            throw new ProviderRevokeException("Apple token revocation failed", "apple", reason, status, permanent);
        } catch (ResourceAccessException ex) {
            String reason = ex.getCause() instanceof SocketTimeoutException ? "timeout" : "network_error";
            throw new ProviderRevokeException("Apple token revocation failed", "apple", reason, null, false);
        } catch (Exception ex) {
            throw new ProviderRevokeException("Apple token revocation failed", "apple", "unexpected_error", null, false);
        }
    }

    @Override
    public void unlinkKakaoUser(String providerSubject) {
        if (!hasText(authProperties.getKakaoAdminKey())) {
            throw new ProviderRevokeException(
                    "Kakao admin key is not configured",
                    "kakao",
                    "missing_credentials",
                    null,
                    true
            );
        }
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("target_id_type", "user_id");
        form.add("target_id", providerSubject);

        try {
            ResponseEntity<Void> response = restClient.post()
                    .uri(KAKAO_UNLINK_URL)
                    .header(HttpHeaders.AUTHORIZATION, "KakaoAK " + authProperties.getKakaoAdminKey().strip())
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(encodeFormUrlEncoded(form))
                    .retrieve()
                    .toBodilessEntity();
            int status = response.getStatusCode().value();
            if (status != 200) {
                throw new ProviderRevokeException(
                        "Kakao unlink returned unexpected status",
                        "kakao",
                        "unexpected_status",
                        status,
                        false
                );
            }
        } catch (ProviderRevokeException ex) {
            throw ex;
        } catch (RestClientResponseException ex) {
            int status = ex.getStatusCode().value();
            Integer kakaoCode = extractKakaoErrorCode(ex);
            // Kakao returns HTTP 400 with code -101 when the user is already unlinked / not connected to the app.
            if (status == 400 && Integer.valueOf(KAKAO_ALREADY_UNLINKED_CODE).equals(kakaoCode)) {
                return;
            }
            String reason = kakaoCode != null ? "kakao_" + kakaoCode : extractSafeErrorReason(ex);
            boolean permanent = isPermanentRevokeFailure(status, reason);
            throw new ProviderRevokeException("Kakao unlink failed", "kakao", reason, status, permanent);
        } catch (ResourceAccessException ex) {
            String reason = ex.getCause() instanceof SocketTimeoutException ? "timeout" : "network_error";
            throw new ProviderRevokeException("Kakao unlink failed", "kakao", reason, null, false);
        } catch (Exception ex) {
            throw new ProviderRevokeException("Kakao unlink failed", "kakao", "unexpected_error", null, false);
        }
    }

    String generateAppleClientSecret() {
        if (!authProperties.isAppleConfigured()) {
            throw new OAuthExchangeException("Apple OAuth is not configured", "configuration", "missing_credentials", null);
        }
        try {
            ECPrivateKey privateKey = authProperties.parseAppleEcPrivateKey();
            Instant now = clock.instant();
            return Jwts.builder()
                    .header().keyId(authProperties.getAppleKeyId().strip()).and()
                    .issuer(authProperties.getAppleTeamId().strip())
                    .subject(authProperties.getAppleClientId().strip())
                    .audience().add(APPLE_ISSUER).and()
                    .issuedAt(Date.from(now))
                    .expiration(Date.from(now.plusSeconds(300)))
                    .signWith(privateKey, Jwts.SIG.ES256)
                    .compact();
        } catch (Exception ex) {
            throw new OAuthExchangeException("Apple client secret generation failed", "configuration", "invalid_private_key", null);
        }
    }

    private Claims decodeAppleJwt(String token, String stage) {
        if (!hasText(authProperties.getAppleClientId())) {
            throw new OAuthExchangeException("Apple OAuth is not configured", "configuration", "missing_credentials", null);
        }
        String kid = extractJwtKid(token, stage);
        PublicKey signingKey = resolveAppleSigningKey(kid, stage);
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(signingKey)
                    .requireIssuer(APPLE_ISSUER)
                    .requireAudience(authProperties.getAppleClientId().strip())
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            if (claims.getExpiration() == null || !hasText(claims.getSubject())) {
                throw new OAuthExchangeException("Apple JWT missing required claims", stage, "invalid_token", null);
            }
            return claims;
        } catch (OAuthExchangeException ex) {
            throw ex;
        } catch (JwtException | IllegalArgumentException ex) {
            throw new OAuthExchangeException("Apple identity token verification failed", stage, "invalid_token", null);
        }
    }

    private String extractJwtKid(String token, String stage) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length != 3) {
                throw new OAuthExchangeException("Malformed JWT", stage, "invalid_token", null);
            }
            byte[] headerBytes = Base64.getUrlDecoder().decode(parts[0]);
            JsonNode header = objectMapper.readTree(headerBytes);
            String alg = textOrNull(header, "alg");
            String kid = textOrNull(header, "kid");
            if (!"RS256".equals(alg) || !hasText(kid)) {
                throw new OAuthExchangeException("Unsupported Apple JWT header", stage, "invalid_token", null);
            }
            return kid;
        } catch (OAuthExchangeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new OAuthExchangeException("Malformed Apple JWT header", stage, "invalid_token", null);
        }
    }

    PublicKey resolveAppleSigningKey(String kid, String stage) {
        Instant now = clock.instant();
        if (now.isBefore(appleKeysExpiresAt)) {
            PublicKey cached = cachedAppleKeys.get(kid);
            if (cached != null) {
                return cached;
            }
        }
        // Enforce minimum cooldown between JWKS fetch attempts even when the previous fetch failed or cache is empty.
        if (now.isBefore(lastAppleJwksAttemptAt.plus(APPLE_JWKS_MIN_REFRESH_INTERVAL))) {
            String reason = cachedAppleKeys.isEmpty() ? "jwks_unavailable" : "unknown_kid";
            throw new OAuthExchangeException("Apple JWKS refresh cooldown active", stage, reason, null);
        }
        synchronized (jwksLock) {
            Instant lockedNow = clock.instant();
            if (lockedNow.isBefore(appleKeysExpiresAt)) {
                PublicKey cached = cachedAppleKeys.get(kid);
                if (cached != null) {
                    return cached;
                }
            }
            if (lockedNow.isBefore(lastAppleJwksAttemptAt.plus(APPLE_JWKS_MIN_REFRESH_INTERVAL))) {
                String reason = cachedAppleKeys.isEmpty() ? "jwks_unavailable" : "unknown_kid";
                throw new OAuthExchangeException("Apple JWKS refresh cooldown active", stage, reason, null);
            }
            lastAppleJwksAttemptAt = lockedNow;
            Map<String, PublicKey> refreshed;
            try {
                refreshed = fetchAppleJwks(stage);
            } finally {
                lastAppleJwksAttemptAt = clock.instant();
            }
            Instant fetchedAt = lastAppleJwksAttemptAt;
            cachedAppleKeys = refreshed;
            appleKeysExpiresAt = fetchedAt.plus(APPLE_JWKS_TTL);
            PublicKey key = refreshed.get(kid);
            if (key == null) {
                throw new OAuthExchangeException("Unknown Apple signing key id", stage, "unknown_kid", null);
            }
            return key;
        }
    }

    private Map<String, PublicKey> fetchAppleJwks(String stage) {
        try {
            String body = restClient.get()
                    .uri(APPLE_JWKS_URL)
                    .retrieve()
                    .body(String.class);
            if (body == null) {
                throw new OAuthExchangeException("Empty Apple JWKS response", stage, "jwks_unavailable", null);
            }
            JsonNode root = objectMapper.readTree(body);
            JsonNode keys = root.path("keys");
            if (!keys.isArray()) {
                throw new OAuthExchangeException("Invalid Apple JWKS payload", stage, "jwks_unavailable", null);
            }
            Map<String, PublicKey> parsed = new HashMap<>();
            KeyFactory rsaFactory = KeyFactory.getInstance("RSA");
            for (JsonNode keyNode : keys) {
                if (!"RSA".equals(textOrNull(keyNode, "kty"))) {
                    continue;
                }
                String keyId = textOrNull(keyNode, "kid");
                String n = textOrNull(keyNode, "n");
                String e = textOrNull(keyNode, "e");
                if (!hasText(keyId) || !hasText(n) || !hasText(e)) {
                    continue;
                }
                BigInteger modulus = new BigInteger(1, Base64.getUrlDecoder().decode(n));
                BigInteger exponent = new BigInteger(1, Base64.getUrlDecoder().decode(e));
                parsed.put(keyId, rsaFactory.generatePublic(new RSAPublicKeySpec(modulus, exponent)));
            }
            return Map.copyOf(parsed);
        } catch (OAuthExchangeException ex) {
            throw ex;
        } catch (RestClientResponseException ex) {
            throw new OAuthExchangeException("Apple JWKS request failed", stage, "jwks_unavailable", ex.getStatusCode().value());
        } catch (ResourceAccessException ex) {
            String reason = ex.getCause() instanceof SocketTimeoutException ? "timeout" : "network_error";
            throw new OAuthExchangeException("Apple JWKS request failed", stage, reason, null);
        } catch (Exception ex) {
            throw new OAuthExchangeException("Apple JWKS parsing failed", stage, "jwks_unavailable", null);
        }
    }

    private JsonNode postForm(String url, MultiValueMap<String, String> form) {
        try {
            String body = restClient.post()
                    .uri(url)
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(encodeFormUrlEncoded(form))
                    .retrieve()
                    .body(String.class);
            if (body == null) {
                throw new OAuthExchangeException("Empty token response", "token_exchange", "invalid_response", null);
            }
            return objectMapper.readTree(body);
        } catch (RestClientResponseException ex) {
            throw mapResponseFailure(ex, "token_exchange");
        } catch (ResourceAccessException ex) {
            String reason = ex.getCause() instanceof SocketTimeoutException ? "timeout" : "network_error";
            throw new OAuthExchangeException("OAuth token exchange failed", "token_exchange", reason, null);
        } catch (OAuthExchangeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new OAuthExchangeException("OAuth token exchange failed", "token_exchange", "invalid_response", null);
        }
    }

    private JsonNode getJson(String url, String accessToken) {
        try {
            String body = restClient.get()
                    .uri(url)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                    .retrieve()
                    .body(String.class);
            if (body == null) {
                throw new OAuthExchangeException("Empty profile response", "userinfo", "invalid_response", null);
            }
            return objectMapper.readTree(body);
        } catch (RestClientResponseException ex) {
            throw mapResponseFailure(ex, "userinfo");
        } catch (ResourceAccessException ex) {
            String reason = ex.getCause() instanceof SocketTimeoutException ? "timeout" : "network_error";
            throw new OAuthExchangeException("OAuth userinfo failed", "userinfo", reason, null);
        } catch (OAuthExchangeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new OAuthExchangeException("OAuth userinfo failed", "userinfo", "invalid_response", null);
        }
    }

    private OAuthExchangeException mapResponseFailure(RestClientResponseException ex, String stage) {
        return new OAuthExchangeException(
                "OAuth provider request failed",
                stage,
                extractSafeErrorReason(ex),
                ex.getStatusCode().value()
        );
    }

    private String extractSafeErrorReason(RestClientResponseException ex) {
        String reason = "http_error";
        try {
            JsonNode root = objectMapper.readTree(ex.getResponseBodyAsByteArray());
            String code = textOrNull(root, "error");
            if (code == null) {
                code = textOrNull(root, "error_code");
            }
            if (code != null && SAFE_PROVIDER_ERRORS.contains(code)) {
                reason = code;
            }
        } catch (Exception ignored) {
            // Never propagate or log raw provider response body.
        }
        return reason;
    }

    private Integer extractKakaoErrorCode(RestClientResponseException ex) {
        try {
            JsonNode root = objectMapper.readTree(ex.getResponseBodyAsByteArray());
            JsonNode codeNode = root.get("code");
            if (codeNode != null && codeNode.isIntegralNumber()) {
                return codeNode.asInt();
            }
        } catch (Exception ignored) {
            // Never propagate or log raw provider response body.
        }
        return null;
    }

    private static boolean isPermanentRevokeFailure(int status, String reason) {
        if ("temporarily_unavailable".equals(reason) || "server_error".equals(reason)) {
            return false;
        }
        return status >= 400 && status < 500 && status != 408 && status != 429;
    }

    private static byte[] encodeFormUrlEncoded(MultiValueMap<String, String> form) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (Map.Entry<String, List<String>> entry : form.entrySet()) {
            String encodedKey = URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8);
            for (String value : entry.getValue()) {
                if (!first) {
                    sb.append('&');
                }
                first = false;
                sb.append(encodedKey).append('=');
                if (value != null) {
                    sb.append(URLEncoder.encode(value, StandardCharsets.UTF_8));
                }
            }
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static boolean parseBooleanClaim(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String s) {
            return "true".equalsIgnoreCase(s.strip());
        }
        return false;
    }

    private static String sha256Hex(String raw) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static boolean constantTimeEqualsIgnoreCase(String a, String b) {
        return MessageDigest.isEqual(
                a.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8),
                b.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8)
        );
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8)
        );
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        String text = value.asText();
        return text.isEmpty() ? null : text;
    }

    /**
     * Google이 현재 시점의 메일함 소유권을 보장하는 주소만 신뢰한다:
     * {@code email_verified=true}이면서 {@code @gmail.com}이거나, Google Workspace {@code hd} 클레임이
     * 이메일 도메인과 일치하는 경우에만 {@code true}를 반환한다.
     */
    static boolean isTrustedGoogleEmail(String email, boolean rawEmailVerified, String hostedDomain) {
        if (!rawEmailVerified || !hasText(email)) {
            return false;
        }
        String domain = extractEmailDomain(email);
        if (domain == null) {
            return false;
        }
        if ("gmail.com".equals(domain)) {
            return true;
        }
        return hasText(hostedDomain) && domain.equals(hostedDomain.strip().toLowerCase(Locale.ROOT));
    }

    /**
     * Kakao 계정은 외부 도메인 이메일도 등록 가능하며 최초 인증 이후 외부 메일함의 현재 소유권을
     * Kakao가 통제하지 않으므로, {@code is_email_valid && is_email_verified}이면서 Kakao가 직접
     * 1:1 발급·운영하는 {@code @kakao.com} 주소만 신뢰한다.
     */
    static boolean isTrustedKakaoEmail(String email, boolean isEmailValid, boolean isEmailVerified) {
        if (!isEmailValid || !isEmailVerified || !hasText(email)) {
            return false;
        }
        return "kakao.com".equals(extractEmailDomain(email));
    }

    private static String extractEmailDomain(String email) {
        String normalized = email.strip().toLowerCase(Locale.ROOT);
        int at = normalized.lastIndexOf('@');
        if (at <= 0 || at == normalized.length() - 1) {
            return null;
        }
        return normalized.substring(at + 1);
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
