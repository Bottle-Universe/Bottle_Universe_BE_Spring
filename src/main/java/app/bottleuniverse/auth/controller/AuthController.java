package app.bottleuniverse.auth.controller;

import app.bottleuniverse.auth.dto.AuthDtos;
import app.bottleuniverse.auth.security.AuthenticatedUser;
import app.bottleuniverse.auth.service.AuthService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Bottle Universe 인증 API v0.2 (9개 엔드포인트, 프론트엔드 100% 호환).
 */
@RestController
@RequestMapping("/v1/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/email/signup")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public AuthDtos.MessageResponse signupEmail(@Valid @RequestBody AuthDtos.EmailSignupRequest request) {
        authService.signupEmail(request);
        return new AuthDtos.MessageResponse("verification_email_sent");
    }

    @PostMapping("/email/resend")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public AuthDtos.MessageResponse resendVerification(@Valid @RequestBody AuthDtos.ResendVerificationRequest request) {
        authService.resendVerification(request);
        return new AuthDtos.MessageResponse("verification_email_sent_if_eligible");
    }

    @PostMapping("/email/verify")
    public AuthDtos.TokenResponse verifyEmail(@Valid @RequestBody AuthDtos.VerifyEmailRequest request) {
        return authService.verifyEmail(request);
    }

    @PostMapping("/email/login")
    public AuthDtos.TokenResponse loginEmail(@Valid @RequestBody AuthDtos.EmailLoginRequest request) {
        return authService.loginEmail(request);
    }

    @PostMapping("/oauth/google")
    public AuthDtos.TokenResponse loginGoogle(@Valid @RequestBody AuthDtos.OAuthCodeRequest request) {
        return authService.loginSocial("google", request);
    }

    @PostMapping("/oauth/kakao")
    public AuthDtos.TokenResponse loginKakao(@Valid @RequestBody AuthDtos.OAuthCodeRequest request) {
        return authService.loginSocial("kakao", request);
    }

    @PostMapping("/oauth/apple")
    public AuthDtos.TokenResponse loginApple(@Valid @RequestBody AuthDtos.AppleOAuthRequest request) {
        return authService.loginApple(request);
    }

    @PostMapping("/refresh")
    public AuthDtos.TokenResponse refresh(@Valid @RequestBody AuthDtos.RefreshRequest request) {
        return authService.refresh(request);
    }

    @PostMapping("/logout")
    public AuthDtos.MessageResponse logout(@Valid @RequestBody AuthDtos.RefreshRequest request) {
        authService.logout(request);
        return new AuthDtos.MessageResponse("logged_out");
    }

    @GetMapping("/me")
    public AuthDtos.UserResponse me(@AuthenticationPrincipal AuthenticatedUser user) {
        return AuthDtos.UserResponse.from(user);
    }

    @DeleteMapping("/me")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteMe(@AuthenticationPrincipal AuthenticatedUser user) {
        authService.deleteAccount(user.id());
    }
}
