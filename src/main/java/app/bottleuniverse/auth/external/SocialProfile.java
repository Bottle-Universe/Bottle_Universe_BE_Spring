package app.bottleuniverse.auth.external;

public record SocialProfile(
        String provider,
        String subject,
        String email,
        boolean emailVerified,
        String displayName,
        String providerRefreshToken
) {
    public SocialProfile(
            String provider,
            String subject,
            String email,
            boolean emailVerified,
            String displayName
    ) {
        this(provider, subject, email, emailVerified, displayName, null);
    }

    public SocialProfile withProviderRefreshToken(String refreshToken) {
        return new SocialProfile(provider, subject, email, emailVerified, displayName, refreshToken);
    }
}
