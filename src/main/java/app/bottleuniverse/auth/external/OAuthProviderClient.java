package app.bottleuniverse.auth.external;

public interface OAuthProviderClient {

    SocialProfile exchangeGoogle(String code, String redirectUri, String codeVerifier);

    SocialProfile exchangeKakao(String code, String redirectUri, String codeVerifier);
}
