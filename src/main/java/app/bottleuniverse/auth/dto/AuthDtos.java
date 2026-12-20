package app.bottleuniverse.auth.dto;

import app.bottleuniverse.auth.entity.User;
import app.bottleuniverse.auth.security.AuthenticatedUser;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public final class AuthDtos {

    // Requires a domain with TLD (aligned with pydantic EmailStr; rejects "a@b").
    public static final String STRICT_EMAIL_REGEX = "^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$";

    private AuthDtos() {
    }

    public record EmailSignupRequest(
            @NotBlank @Email(regexp = STRICT_EMAIL_REGEX) String email,
            @NotNull @Size(min = 10, max = 128) String password,
            @NotBlank @Size(max = 100) String nickname,
            @Size(min = 1, max = 100) String displayName
    ) {
    }

    public record EmailLoginRequest(
            @NotBlank @Email(regexp = STRICT_EMAIL_REGEX) String email,
            @NotNull @Size(min = 1, max = 128) String password
    ) {
    }

    public record ResendVerificationRequest(
            @NotBlank @Email(regexp = STRICT_EMAIL_REGEX) String email
    ) {
    }

    public record VerifyEmailRequest(
            @NotBlank @Size(min = 20, max = 256) String token
    ) {
    }

    public record RefreshRequest(
            @NotBlank @Size(min = 20, max = 256) String refreshToken
    ) {
    }

    public record OAuthCodeRequest(
            @NotBlank @Size(min = 2, max = 4096) String code,
            @NotBlank @Size(min = 3, max = 2048) String redirectUri,
            @Size(max = 256) String codeVerifier,
            @Size(max = 100) String nickname
    ) {
    }

    public record OAuthCompleteRequest(
            @NotBlank @Size(max = 256) String signupToken,
            @NotBlank @Size(max = 100) String nickname
    ) {
    }

    public record AppleOAuthRequest(
            @NotBlank @Size(min = 20, max = 8192) String identityToken,
            @NotBlank @Size(min = 2, max = 4096) String authorizationCode,
            @NotBlank @Size(min = 16, max = 512) String nonce,
            @Size(max = 100) String fullName,
            @Size(max = 100) String nickname
    ) {
    }

    public record UserResponse(
            String id,
            String email,
            String displayName,
            String nickname,
            @JsonProperty("is_email_verified") boolean isEmailVerified
    ) {
        public static UserResponse from(User user) {
            return new UserResponse(
                    user.getId(),
                    user.getEmail(),
                    user.getDisplayName(),
                    user.getNickname(),
                    user.isEmailVerified()
            );
        }

        public static UserResponse from(AuthenticatedUser user) {
            return new UserResponse(
                    user.id(),
                    user.email(),
                    user.displayName(),
                    user.nickname(),
                    user.emailVerified()
            );
        }
    }

    public record TokenResponse(
            String accessToken,
            String refreshToken,
            String tokenType,
            int expiresIn,
            UserResponse user
    ) {
        public static TokenResponse bearer(String accessToken, String refreshToken, int expiresIn, User user) {
            return new TokenResponse(accessToken, refreshToken, "bearer", expiresIn, UserResponse.from(user));
        }
    }

    public record MessageResponse(String message) {
    }
}
