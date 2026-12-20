package app.bottleuniverse.auth.external;

public interface OAuthProviderClient {

    SocialProfile exchangeGoogle(String code, String redirectUri, String codeVerifier);

    SocialProfile exchangeKakao(String code, String redirectUri, String codeVerifier);

    SocialProfile verifyAppleIdentityToken(String identityToken, String rawNonce, String fullName);

    String exchangeAppleCode(String authorizationCode, String expectedSubject);

    void revokeAppleToken(String refreshToken);

    void unlinkKakaoUser(String providerSubject);
}
