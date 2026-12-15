package app.bottleuniverse.auth.external;

import app.bottleuniverse.auth.config.AuthProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.Set;

/**
 * Google / Kakao OAuth authorization code 교환 및 프로필 조회 클라이언트.
 * provider 응답 원문이나 authorization code는 절대 예외 메시지·로그에 포함하지 않으며,
 * allowlist에 등록된 오류 코드만 stage/reason/status로 기록한다.
 */
@Component
public class HttpOAuthProviderClient implements OAuthProviderClient {

    private static final String GOOGLE_TOKEN_URL = "https://oauth2.googleapis.com/token";
    private static final String GOOGLE_USERINFO_URL = "https://openidconnect.googleapis.com/v1/userinfo";
    private static final String KAKAO_TOKEN_URL = "https://kauth.kakao.com/oauth/token";
    private static final String KAKAO_USERINFO_URL = "https://kapi.kakao.com/v2/user/me";

    private static final Set<String> SAFE_PROVIDER_ERRORS = Set.of(
            "invalid_client", "invalid_grant", "invalid_request", "unauthorized_client",
            "unsupported_grant_type", "invalid_scope", "access_denied", "temporarily_unavailable",
            "server_error", "KOE010", "KOE320"
    );

    private final AuthProperties authProperties;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    public HttpOAuthProviderClient(AuthProperties authProperties, ObjectMapper objectMapper) {
        this.authProperties = authProperties;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(10));
        this.restClient = RestClient.builder().requestFactory(factory).build();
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
        return new SocialProfile(
                "google",
                subject,
                textOrNull(profile, "email"),
                profile.path("email_verified").asBoolean(false),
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
        boolean emailVerified = account.path("is_email_valid").asBoolean(false)
                && account.path("is_email_verified").asBoolean(false);
        String nickname = textOrNull(account.path("profile"), "nickname");
        return new SocialProfile(
                "kakao",
                idNode.asText(),
                textOrNull(account, "email"),
                emailVerified,
                nickname
        );
    }

    private JsonNode postForm(String url, MultiValueMap<String, String> form) {
        try {
            String body = restClient.post()
                    .uri(url)
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form)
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
        return new OAuthExchangeException("OAuth provider request failed", stage, reason, ex.getStatusCode().value());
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

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
