package app.bottleuniverse.auth.security;

import app.bottleuniverse.auth.entity.User;

public record AuthenticatedUser(
        String id,
        String email,
        String displayName,
        String nickname,
        boolean emailVerified,
        boolean active
) {

    public static AuthenticatedUser from(User user) {
        return new AuthenticatedUser(
                user.getId(),
                user.getEmail(),
                user.getDisplayName(),
                user.getNickname(),
                user.isEmailVerified(),
                user.isActive()
        );
    }
}
