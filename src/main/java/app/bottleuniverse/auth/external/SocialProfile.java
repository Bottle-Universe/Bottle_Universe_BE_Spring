package app.bottleuniverse.auth.external;

public record SocialProfile(
        String provider,
        String subject,
        String email,
        boolean emailVerified,
        String displayName
) {
}
