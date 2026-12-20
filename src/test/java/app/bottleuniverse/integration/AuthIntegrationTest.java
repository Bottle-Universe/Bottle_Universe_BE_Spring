package app.bottleuniverse.integration;

import app.bottleuniverse.auth.AuthCryptoParityTest;
import app.bottleuniverse.auth.config.AuthProperties;
import app.bottleuniverse.auth.entity.SocialAccount;
import app.bottleuniverse.auth.entity.User;
import app.bottleuniverse.auth.external.OAuthExchangeException;
import app.bottleuniverse.auth.external.OAuthProviderClient;
import app.bottleuniverse.auth.external.ProviderRevokeException;
import app.bottleuniverse.auth.external.SocialProfile;
import app.bottleuniverse.auth.external.VerificationMailer;
import app.bottleuniverse.auth.repository.EmailVerificationRepository;
import app.bottleuniverse.auth.repository.RefreshSessionRepository;
import app.bottleuniverse.auth.repository.SocialAccountRepository;
import app.bottleuniverse.auth.repository.UserRepository;
import app.bottleuniverse.auth.security.AuthCrypto;
import app.bottleuniverse.auth.service.AuthService;
import app.bottleuniverse.support.PostgresRedisTestcontainersBase;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@TestPropertySource(properties = {
        "app.auth.rate-limit.enabled=true",
        "app.auth.rate-limit.max-requests=50",
        "app.auth.rate-limit.window-seconds=60",
        "app.auth.refresh-reuse-grace-seconds=5"
})
class AuthIntegrationTest extends PostgresRedisTestcontainersBase {

    @Autowired
    private AuthService authService;

    @Autowired
    private AuthProperties authProperties;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private SocialAccountRepository socialAccountRepository;

    @Autowired
    private EmailVerificationRepository emailVerificationRepository;

    @Autowired
    private RefreshSessionRepository refreshSessionRepository;

    @Autowired
    private AuthCrypto authCrypto;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @MockitoBean
    private OAuthProviderClient oauthProviderClient;

    @MockitoBean
    private VerificationMailer verificationMailer;

    private final AtomicReference<String> lastVerificationToken = new AtomicReference<>();

    @BeforeEach
    void setUp() {
        jdbcClient.sql("DELETE FROM provider_revoke_outbox").update();
        jdbcClient.sql("DELETE FROM pending_social_signups").update();
        refreshSessionRepository.deleteAll();
        emailVerificationRepository.deleteAll();
        socialAccountRepository.deleteAll();
        userRepository.deleteAll();

        Set<String> keys = redisTemplate.keys("rl:auth:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }

        reset(oauthProviderClient, verificationMailer);
        lastVerificationToken.set(null);
        doAnswer(invocation -> {
            lastVerificationToken.set(invocation.getArgument(1));
            return null;
        }).when(verificationMailer).sendVerificationEmail(anyString(), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void emailSignupResendVerifyLoginValidationAndMeEndToEndFlow() {
        // Email without TLD rejected with 422 (pydantic EmailStr parity)
        ResponseEntity<Map> noTld = postJson("/v1/auth/email/signup", Map.of(
                "email", "a@b",
                "password", "StrongPassword2026!",
                "nickname", "ValidNick"
        ));
        assertThat(noTld.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCode(noTld)).isEqualTo("validation_error");

        // 1. Signup -> 202
        ResponseEntity<Map> signup = postJson("/v1/auth/email/signup", Map.of(
                "email", "Whisky@Example.com",
                "password", "StrongPassword2026!",
                "nickname", "PeatLover",
                "display_name", "Peat Explorer"
        ));
        assertThat(signup.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(signup.getBody()).containsEntry("message", "verification_email_sent");
        String firstToken = lastVerificationToken.get();
        assertThat(firstToken).isNotBlank();

        // Duplicate email -> 409
        ResponseEntity<Map> dupEmail = postJson("/v1/auth/email/signup", Map.of(
                "email", "whisky@example.com",
                "password", "StrongPassword2026!",
                "nickname", "OtherNick"
        ));
        assertThat(dupEmail.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(errorCode(dupEmail)).isEqualTo("email_already_registered");

        // Duplicate nickname (case-insensitive NFKC) -> 409
        ResponseEntity<Map> dupNick = postJson("/v1/auth/email/signup", Map.of(
                "email", "another@example.com",
                "password", "StrongPassword2026!",
                "nickname", "peAtlover"
        ));
        assertThat(dupNick.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(errorCode(dupNick)).isEqualTo("nickname_already_taken");

        // 2. Unverified login -> 403 email_not_verified
        ResponseEntity<Map> unverifiedLogin = postJson("/v1/auth/email/login", Map.of(
                "email", "whisky@example.com",
                "password", "StrongPassword2026!"
        ));
        assertThat(unverifiedLogin.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(errorCode(unverifiedLogin)).isEqualTo("email_not_verified");

        // 3. Resend invalidates previous token and issues a new token
        ResponseEntity<Map> resend = postJson("/v1/auth/email/resend", Map.of("email", "whisky@example.com"));
        assertThat(resend.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(resend.getBody()).containsEntry("message", "verification_email_sent_if_eligible");
        String secondToken = lastVerificationToken.get();
        assertThat(secondToken).isNotBlank().isNotEqualTo(firstToken);

        // Old token rejected -> 400
        ResponseEntity<Map> oldVerify = postJson("/v1/auth/email/verify", Map.of("token", firstToken));
        assertThat(oldVerify.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(errorCode(oldVerify)).isEqualTo("invalid_or_expired_verification_token");

        // 4. Verify with latest token -> 200 TokenOut
        ResponseEntity<Map> verified = postJson("/v1/auth/email/verify", Map.of("token", secondToken));
        assertThat(verified.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(verified.getBody().get("token_type")).isEqualTo("bearer");
        assertThat(((Number) verified.getBody().get("expires_in")).intValue()).isEqualTo(900);
        Map<String, Object> userMap = (Map<String, Object>) verified.getBody().get("user");
        assertThat(userMap.get("is_email_verified")).isEqualTo(true);
        assertThat(userMap.get("nickname")).isEqualTo("PeatLover");

        // 5. Verified login + /v1/auth/me
        ResponseEntity<Map> login = postJson("/v1/auth/email/login", Map.of(
                "email", "whisky@example.com",
                "password", "StrongPassword2026!"
        ));
        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);
        String accessToken = (String) login.getBody().get("access_token");

        ResponseEntity<Map> me = getWithBearer("/v1/auth/me", accessToken);
        assertThat(me.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(me.getBody()).containsEntry("nickname", "PeatLover");
        assertThat(me.getBody()).containsEntry("is_email_verified", true);

        // Missing token -> 401 missing_access_token; invalid token -> 401 invalid_access_token
        assertThat(errorCode(restTemplate.getForEntity("/v1/auth/me", Map.class))).isEqualTo("missing_access_token");
        assertThat(errorCode(getWithBearer("/v1/auth/me", "tampered.jwt.token"))).isEqualTo("invalid_access_token");
    }

    @Test
    @SuppressWarnings("unchecked")
    void legacyPythonPwdlibUserAndPyJwtTokenWorkWithoutReLoginOrRehash() {
        jdbcClient.sql("""
                INSERT INTO users (id, email, password_hash, display_name, nickname, nickname_key,
                                   is_email_verified, is_active, created_at, updated_at)
                VALUES ('legacy-user-001', 'legacy@bottleuniverse.app', :hash, 'Legacy User',
                        'LegacyNick', 'legacynick', true, true, NOW(), NOW())
                """)
                .param("hash", AuthCryptoParityTest.PYTHON_PWDLIB_ARGON2_HASH)
                .update();

        ResponseEntity<Map> login = postJson("/v1/auth/email/login", Map.of(
                "email", "legacy@bottleuniverse.app",
                "password", "WhiskyLover2026!"
        ));
        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<Map> me = getWithBearer("/v1/auth/me", AuthCryptoParityTest.PYTHON_PYJWT_ACCESS_TOKEN);
        assertThat(me.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(me.getBody()).containsEntry("id", "legacy-user-001");
        assertThat(me.getBody()).containsEntry("nickname", "LegacyNick");
    }

    @Test
    @SuppressWarnings("unchecked")
    void oauthGoogleKakaoAndPreAccountTakeoverMitigation() {
        // 1. Disallowed redirect URI rejected BEFORE calling provider
        ResponseEntity<Map> badRedirect = postJson("/v1/auth/oauth/google", Map.of(
                "code", "auth-code-123",
                "redirect_uri", "https://evil.example.com/callback"
        ));
        assertThat(badRedirect.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(errorCode(badRedirect)).isEqualTo("invalid_redirect_uri");
        verifyNoInteractions(oauthProviderClient);

        // 2. New Google user without nickname -> 422 nickname_required
        when(oauthProviderClient.exchangeGoogle(eq("g-code-1"), eq("http://localhost:8081/oauth/google/callback"), eq("pkce-v1")))
                .thenReturn(new SocialProfile("google", "g-sub-1", "social@example.com", true, "Google User"));

        ResponseEntity<Map> missingNick = postJson("/v1/auth/oauth/google", Map.of(
                "code", "g-code-1",
                "redirect_uri", "http://localhost:8081/oauth/google/callback",
                "code_verifier", "pkce-v1"
        ));
        assertThat(missingNick.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCode(missingNick)).isEqualTo("nickname_required");

        String googleSignupToken = signupToken(missingNick);
        assertThat(missingNick.getHeaders().getCacheControl()).contains("no-store");
        assertThat(errorCode(postJson("/v1/auth/oauth/complete", Map.of(
                "signup_token", googleSignupToken
        )))).isEqualTo("validation_error");
        assertThat(errorCode(completeSignup(googleSignupToken, "x"))).isEqualTo("invalid_nickname");

        postJson("/v1/auth/email/signup", Map.of(
                "email", "taken@example.com",
                "password", "OnlyForThisTest123!",
                "nickname", "AlreadyTaken"
        ));
        ResponseEntity<Map> taken = completeSignup(googleSignupToken, "AlreadyTaken");
        assertThat(taken.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(errorCode(taken)).isEqualTo("nickname_already_taken");

        ResponseEntity<Map> googleSignup = completeSignup(googleSignupToken, "BottleStar");
        assertThat(googleSignup.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(googleSignup.getBody()).containsKeys("access_token", "refresh_token", "token_type", "expires_in", "user");
        assertInvalidSignupToken(completeSignup(googleSignupToken, "AnotherNick"));
        verify(oauthProviderClient).exchangeGoogle("g-code-1", "http://localhost:8081/oauth/google/callback", "pkce-v1");
        String googleUserId = (String) ((Map<String, Object>) googleSignup.getBody().get("user")).get("id");

        // 4. Existing Google user sending different nickname preserves original nickname
        ResponseEntity<Map> googleRelogin = postJson("/v1/auth/oauth/google", Map.of(
                "code", "g-code-1",
                "redirect_uri", "http://localhost:8081/oauth/google/callback",
                "code_verifier", "pkce-v1",
                "nickname", "IgnoredNick"
        ));
        assertThat(googleRelogin.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Map<String, Object>) googleRelogin.getBody().get("user")).get("nickname")).isEqualTo("BottleStar");

        // 5. Kakao with same verified email MUST NOT auto-link to existing Google account -> 409 with existing_providers only
        when(oauthProviderClient.exchangeKakao(eq("k-code-link"), eq("http://localhost:8081/oauth/kakao/callback"), isNull()))
                .thenReturn(new SocialProfile("kakao", "k-sub-1", "social@example.com", true, "Kakao Name"));

        ResponseEntity<Map> kakaoConflict = postJson("/v1/auth/oauth/kakao", Map.of(
                "code", "k-code-link",
                "redirect_uri", "http://localhost:8081/oauth/kakao/callback"
        ));
        assertThat(kakaoConflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(errorCode(kakaoConflict)).isEqualTo("account_exists_with_different_method");
        assertThat(kakaoConflict.getHeaders().getCacheControl()).contains("no-store");
        assertThat(existingProviders(kakaoConflict)).containsExactly("google");
        assertThat(kakaoConflict.getBody().toString())
                .doesNotContain("social@example.com")
                .doesNotContain("BottleStar")
                .doesNotContain(googleUserId);
        assertThat(socialAccountRepository.findByProviderAndProviderSubject("kakao", "k-sub-1")).isEmpty();

        // 6. Kakao without email is allowed to sign up with nickname (multiple no-email users do not collide)
        when(oauthProviderClient.exchangeKakao(eq("k-code-noemail"), eq("http://localhost:8081/oauth/kakao/callback"), isNull()))
                .thenReturn(new SocialProfile("kakao", "k-sub-noemail", null, false, "NoEmailUser"));
        when(oauthProviderClient.exchangeKakao(eq("k-code-noemail-2"), eq("http://localhost:8081/oauth/kakao/callback"), isNull()))
                .thenReturn(new SocialProfile("kakao", "k-sub-noemail-2", null, false, "NoEmailUser2"));

        ResponseEntity<Map> kakaoNoEmail = postJson("/v1/auth/oauth/kakao", Map.of(
                "code", "k-code-noemail",
                "redirect_uri", "http://localhost:8081/oauth/kakao/callback",
                "nickname", "KakaoGuest"
        ));
        assertThat(kakaoNoEmail.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> guestUser = (Map<String, Object>) kakaoNoEmail.getBody().get("user");
        assertThat(guestUser.get("email")).isNull();
        assertThat(guestUser.get("is_email_verified")).isEqualTo(false);

        ResponseEntity<Map> kakaoNoEmail2 = postJson("/v1/auth/oauth/kakao", Map.of(
                "code", "k-code-noemail-2",
                "redirect_uri", "http://localhost:8081/oauth/kakao/callback",
                "nickname", "KakaoGuest2"
        ));
        assertThat(kakaoNoEmail2.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Map<String, Object>) kakaoNoEmail2.getBody().get("user")).get("id"))
                .isNotEqualTo(guestUser.get("id"));

        // 7. Unverified email-only account reservation is released when a trusted social login claims the email
        //    (creates a brand-new social user; does NOT link to the unverified account; invalidates old password/tokens)
        postJson("/v1/auth/email/signup", Map.of(
                "email", "victim@gmail.com",
                "password", "AttackerPassword123!",
                "nickname", "PreRegNick"
        ));
        String staleVerifyToken = lastVerificationToken.get();
        String squatterUserId = userRepository.findByEmail("victim@gmail.com").orElseThrow().getId();

        when(oauthProviderClient.exchangeGoogle(eq("g-victim"), eq("http://localhost:8081/oauth/google/callback"), isNull()))
                .thenReturn(new SocialProfile("google", "g-sub-victim", "victim@gmail.com", true, "Real Victim"));

        ResponseEntity<Map> victimPending = postJson("/v1/auth/oauth/google", Map.of(
                "code", "g-victim",
                "redirect_uri", "http://localhost:8081/oauth/google/callback"
        ));
        String victimSignupToken = signupToken(victimPending);
        ResponseEntity<Map> victimSocial = completeSignup(victimSignupToken, "RealVictim");
        assertThat(victimSocial.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> victimUser = (Map<String, Object>) victimSocial.getBody().get("user");
        assertThat(victimUser.get("id")).isNotEqualTo(squatterUserId);
        assertThat(victimUser.get("email")).isEqualTo("victim@gmail.com");
        assertThat(victimUser.get("is_email_verified")).isEqualTo(true);

        // Old unverified row had its email/password cleared and was deactivated; never linked to Google
        User releasedSquatter = userRepository.findById(squatterUserId).orElseThrow();
        assertThat(releasedSquatter.getEmail()).isNull();
        assertThat(releasedSquatter.getPasswordHash()).isNull();
        assertThat(releasedSquatter.isActive()).isFalse();
        assertThat(socialAccountRepository.findAllByUserId(squatterUserId)).isEmpty();

        // Old verification token and pre-registered password are both permanently invalidated
        ResponseEntity<Map> staleVerify = postJson("/v1/auth/email/verify", Map.of("token", staleVerifyToken));
        assertThat(staleVerify.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(errorCode(staleVerify)).isEqualTo("invalid_or_expired_verification_token");

        ResponseEntity<Map> attackerLogin = postJson("/v1/auth/email/login", Map.of(
                "email", "victim@gmail.com",
                "password", "AttackerPassword123!"
        ));
        assertThat(attackerLogin.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(errorCode(attackerLogin)).isEqualTo("invalid_credentials");

        // 7b. Verified email/password account MUST still block social login with 409 ["email"]
        createVerifiedUserAndLogin("verified-owner@gmail.com", "VerifiedOwner");
        when(oauthProviderClient.exchangeGoogle(eq("g-verified-conflict"), eq("http://localhost:8081/oauth/google/callback"), isNull()))
                .thenReturn(new SocialProfile("google", "g-sub-verified-conflict", "verified-owner@gmail.com", true, "Other"));
        ResponseEntity<Map> verifiedConflict = postJson("/v1/auth/oauth/google", Map.of(
                "code", "g-verified-conflict",
                "redirect_uri", "http://localhost:8081/oauth/google/callback"
        ));
        assertThat(verifiedConflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(errorCode(verifiedConflict)).isEqualTo("account_exists_with_different_method");
        assertThat(existingProviders(verifiedConflict)).containsExactly("email");
        assertThat(verifiedConflict.getBody().toString()).doesNotContain("verified-owner@gmail.com");

        // 8. Provider exchange failure -> 401 oauth_exchange_failed
        when(oauthProviderClient.exchangeGoogle(eq("bad-code"), eq("http://localhost:8081/oauth/google/callback"), isNull()))
                .thenThrow(new OAuthExchangeException("failed", "token_exchange", "invalid_grant", 400));

        ResponseEntity<Map> failedOAuth = postJson("/v1/auth/oauth/google", Map.of(
                "code", "bad-code",
                "redirect_uri", "http://localhost:8081/oauth/google/callback"
        ));
        assertThat(failedOAuth.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(errorCode(failedOAuth)).isEqualTo("oauth_exchange_failed");
    }

    @Test
    @SuppressWarnings("unchecked")
    void refreshReuseBeyondGraceWindowRevokesEntireFamilyAndEnforcesAbsoluteExpiry() {
        Map<String, Object> initial = createVerifiedUserAndLogin("family@example.com", "FamilyUser");
        String r1 = (String) initial.get("refresh_token");

        // Rotate R1 -> R2
        ResponseEntity<Map> rot1 = postJson("/v1/auth/refresh", Map.of("refresh_token", r1));
        assertThat(rot1.getStatusCode()).isEqualTo(HttpStatus.OK);
        String r2 = (String) rot1.getBody().get("refresh_token");
        assertThat(r2).isNotEqualTo(r1);

        // Move R1's revoked_at past the 5s grace window to simulate delayed stolen-token replay
        jdbcClient.sql("UPDATE refresh_sessions SET revoked_at = :past WHERE token_hash = :hash")
                .param("past", OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(30))
                .param("hash", authCrypto.tokenDigest(r1))
                .update();

        // Attacker replays stolen R1 beyond grace window -> 401 AND entire family (including R2) is revoked
        ResponseEntity<Map> replay = postJson("/v1/auth/refresh", Map.of("refresh_token", r1));
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(errorCode(replay)).isEqualTo("invalid_refresh_token");

        // Legitimate user trying R2 is now blocked (theft contained)
        ResponseEntity<Map> victimAttempt = postJson("/v1/auth/refresh", Map.of("refresh_token", r2));
        assertThat(victimAttempt.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(errorCode(victimAttempt)).isEqualTo("invalid_refresh_token");

        // Absolute 90-day expiry blocks refresh even if sliding expires_at is in future
        Map<String, Object> secondLogin = loginVerifiedUser("family@example.com");
        String rAbs = (String) secondLogin.get("refresh_token");
        jdbcClient.sql("UPDATE refresh_sessions SET absolute_expires_at = :past WHERE token_hash = :hash")
                .param("past", OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(1))
                .param("hash", authCrypto.tokenDigest(rAbs))
                .update();

        ResponseEntity<Map> absExpired = postJson("/v1/auth/refresh", Map.of("refresh_token", rAbs));
        assertThat(absExpired.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(errorCode(absExpired)).isEqualTo("invalid_refresh_token");
    }

    @Test
    @SuppressWarnings("unchecked")
    void concurrentRefreshRequestsAllowOneWinnerAndPreserveWinnerTokenViaGraceWindow() throws Exception {
        Map<String, Object> initial = createVerifiedUserAndLogin("race@example.com", "RaceUser");
        String sharedRefreshToken = (String) initial.get("refresh_token");

        int threads = 5;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<ResponseEntity<Map>>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            Callable<ResponseEntity<Map>> task = () -> {
                ready.countDown();
                start.await();
                return postJson("/v1/auth/refresh", Map.of("refresh_token", sharedRefreshToken));
            };
            futures.add(pool.submit(task));
        }
        ready.await();
        start.countDown();

        int okCount = 0;
        int unauthorizedCount = 0;
        String winnerNewRefreshToken = null;
        for (Future<ResponseEntity<Map>> f : futures) {
            ResponseEntity<Map> resp = f.get();
            if (resp.getStatusCode() == HttpStatus.OK) {
                okCount++;
                winnerNewRefreshToken = (String) resp.getBody().get("refresh_token");
            } else if (resp.getStatusCode() == HttpStatus.UNAUTHORIZED) {
                unauthorizedCount++;
            }
        }
        pool.shutdownNow();

        assertThat(okCount).isEqualTo(1);
        assertThat(unauthorizedCount).isEqualTo(threads - 1);
        assertThat(winnerNewRefreshToken).isNotBlank();

        // Crucial regression check: losers arriving within grace window must NOT kill the winner's new token!
        ResponseEntity<Map> followUp = postJson("/v1/auth/refresh", Map.of("refresh_token", winnerNewRefreshToken));
        assertThat(followUp.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @SuppressWarnings("unchecked")
    void inactiveUserBlockedEverywhereAndLogoutIsIdempotent() {
        Map<String, Object> tokens = createVerifiedUserAndLogin("inactive@example.com", "InactiveUser");
        String access = (String) tokens.get("access_token");
        String refresh = (String) tokens.get("refresh_token");
        String userId = (String) ((Map<String, Object>) tokens.get("user")).get("id");

        User user = userRepository.findById(userId).orElseThrow();
        user.setActive(false);
        userRepository.saveAndFlush(user);

        assertThat(getWithBearer("/v1/auth/me", access).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(errorCode(getWithBearer("/v1/auth/me", access))).isEqualTo("user_unavailable");

        ResponseEntity<Map> refreshResp = postJson("/v1/auth/refresh", Map.of("refresh_token", refresh));
        assertThat(refreshResp.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(errorCode(refreshResp)).isEqualTo("user_unavailable");

        ResponseEntity<Map> loginResp = postJson("/v1/auth/email/login", Map.of(
                "email", "inactive@example.com",
                "password", "StrongPassword2026!"
        ));
        assertThat(loginResp.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(errorCode(loginResp)).isEqualTo("user_unavailable");

        ResponseEntity<Map> logout1 = postJson("/v1/auth/logout", Map.of("refresh_token", refresh));
        ResponseEntity<Map> logout2 = postJson("/v1/auth/logout", Map.of("refresh_token", refresh));
        assertThat(logout1.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(logout2.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(logout1.getBody()).containsEntry("message", "logged_out");
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisRateLimiterIgnoresSpoofedXffHeadersAndEnforcesAccountBucket() {
        // 1. Pre-fill IP bucket for loopback (127.0.0.1 / ::1) to max=50
        for (String localIp : List.of("127.0.0.1", "0:0:0:0:0:0:0:1", "::1")) {
            String key = "rl:auth:_v1_auth_email_resend:" + localIp;
            redisTemplate.opsForValue().set(key, "50");
            redisTemplate.expire(key, java.time.Duration.ofSeconds(60));
        }

        // Even if attacker spoofs a random X-Forwarded-For value, direct client IP cannot bypass rate limit
        // (unless behind a trusted proxy configured via RemoteIpValve; here verify non-loopback spoofed header fails when key hit)
        // Note: in local TestRestTemplate, remoteAddr is 127.0.0.1 which matches internal-proxies, so we also verify
        // that account-level email hash bucket blocks distributed credential stuffing regardless of IP!
        String emailHash = authCrypto.tokenDigest("stuffed@example.com").substring(0, 16);
        String accountKey = "rl:auth:email_login:" + emailHash;
        redisTemplate.opsForValue().set(accountKey, "50");
        redisTemplate.expire(accountKey, java.time.Duration.ofSeconds(60));

        HttpHeaders spoofedHeaders = new HttpHeaders();
        spoofedHeaders.setContentType(MediaType.APPLICATION_JSON);
        spoofedHeaders.set("X-Forwarded-For", "198.51.100.99");
        ResponseEntity<Map> accountBlocked = restTemplate.postForEntity(
                "/v1/auth/email/login",
                new HttpEntity<>(Map.of("email", "stuffed@example.com", "password", "AnyPassword123!"), spoofedHeaders),
                Map.class
        );
        assertThat(accountBlocked.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(errorCode(accountBlocked)).isEqualTo("rate_limit_exceeded");

        // Direct loopback call without XFF hits IP bucket -> 429 + Retry-After header
        ResponseEntity<Map> ipBlocked = postJson("/v1/auth/email/resend", Map.of("email", "nobody@example.com"));
        assertThat(ipBlocked.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(ipBlocked.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNotBlank();
        assertThat(errorCode(ipBlocked)).isEqualTo("rate_limit_exceeded");
    }

    @Test
    @SuppressWarnings("unchecked")
    void fastApiNullFamilyLineageAndConcurrentRotationRevocationRaceAreFullyContained() throws Exception {
        Map<String, Object> initial = createVerifiedUserAndLogin("lineage@example.com", "LineageUser");
        String userId = (String) ((Map<String, Object>) initial.get("user")).get("id");
        String r1 = (String) initial.get("refresh_token");
        String r1Hash = authCrypto.tokenDigest(r1);
        String r1Id = jdbcClient.sql("SELECT id FROM refresh_sessions WHERE token_hash = :h")
                .param("h", r1Hash).query(String.class).single();

        // Simulate FastAPI co-running/rollback rotation: inserts R2 with family_id = NULL and links R1.replaced_by_id = R2.id
        String r2Raw = authCrypto.generateOpaqueToken();
        String r2Id = java.util.UUID.randomUUID().toString();
        OffsetDateTime past = OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(30);
        jdbcClient.sql("""
                INSERT INTO refresh_sessions (id, user_id, token_hash, expires_at, created_at)
                VALUES (:id, :uid, :hash, :exp, :created)
                """)
                .param("id", r2Id)
                .param("uid", userId)
                .param("hash", authCrypto.tokenDigest(r2Raw))
                .param("exp", OffsetDateTime.now(ZoneOffset.UTC).plusDays(30))
                .param("created", past)
                .update();
        jdbcClient.sql("UPDATE refresh_sessions SET revoked_at = :past, replaced_by_id = :r2 WHERE id = :r1")
                .param("past", past)
                .param("r2", r2Id)
                .param("r1", r1Id)
                .update();

        // Now simulate the READ COMMITTED interleaving:
        // Tx1 acquires the family lock, locks R2, inserts replacement R3 (uncommitted), then waits briefly
        // while Tx2 replays stale ancestor R1 beyond grace window.
        String r3Raw = authCrypto.generateOpaqueToken();
        String r3Id = java.util.UUID.randomUUID().toString();
        CountDownLatch tx1InsertedUncommitted = new CountDownLatch(1);
        CountDownLatch releaseTx1Commit = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);

        Future<?> tx1Future = pool.submit(() -> transactionTemplate.executeWithoutResult(status -> {
            String rootFamily = refreshSessionRepository.resolveRootFamilyId(r2Id).orElseThrow();
            refreshSessionRepository.lockFamily(rootFamily);
            jdbcClient.sql("""
                    INSERT INTO refresh_sessions (id, user_id, family_id, token_hash, expires_at, absolute_expires_at, created_at)
                    VALUES (:id, :uid, :fid, :hash, :exp, :abs, NOW())
                    """)
                    .param("id", r3Id)
                    .param("uid", userId)
                    .param("fid", rootFamily)
                    .param("hash", authCrypto.tokenDigest(r3Raw))
                    .param("exp", OffsetDateTime.now(ZoneOffset.UTC).plusDays(30))
                    .param("abs", OffsetDateTime.now(ZoneOffset.UTC).plusDays(90))
                    .update();
            jdbcClient.sql("UPDATE refresh_sessions SET revoked_at = NOW(), replaced_by_id = :r3 WHERE id = :r2")
                    .param("r3", r3Id)
                    .param("r2", r2Id)
                    .update();
            tx1InsertedUncommitted.countDown();
            try {
                releaseTx1Commit.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));

        tx1InsertedUncommitted.await();
        // Launch R1 replay while Tx1 has NOT committed R3 yet
        Future<ResponseEntity<Map>> replayFuture = pool.submit(
                () -> postJson("/v1/auth/refresh", Map.of("refresh_token", r1))
        );
        Thread.sleep(150);
        // Commit Tx1 (R2->R3); Tx2's family lock now unblocks and MUST revoke R3 as well
        releaseTx1Commit.countDown();

        tx1Future.get();
        ResponseEntity<Map> replayResp = replayFuture.get();
        pool.shutdownNow();

        assertThat(replayResp.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(errorCode(replayResp)).isEqualTo("invalid_refresh_token");

        // Crucial check: R3 (descended through FastAPI NULL row and rotated concurrently) MUST NOT survive!
        ResponseEntity<Map> r3Attempt = postJson("/v1/auth/refresh", Map.of("refresh_token", r3Raw));
        assertThat(r3Attempt.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(errorCode(r3Attempt)).isEqualTo("invalid_refresh_token");
    }

    @Test
    @SuppressWarnings("unchecked")
    void nfkcLigatureNicknameAndLongKakaoDisplayNameSucceedSafely() {
        // NFKC ligature 'ﬀ' (1 raw char) normalizes to 'ff' (2 valid chars) and must pass signup
        ResponseEntity<Map> ligatureSignup = postJson("/v1/auth/email/signup", Map.of(
                "email", "ligature@example.com",
                "password", "StrongPassword2026!",
                "nickname", "\uFB00"
        ));
        assertThat(ligatureSignup.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);

        // 200-char Kakao profile nickname must be safely truncated to VARCHAR(100) without 500 error
        String longKakaoName = "위".repeat(150) + "A".repeat(50);
        when(oauthProviderClient.exchangeKakao(eq("k-long-name"), eq("http://localhost:8081/oauth/kakao/callback"), isNull()))
                .thenReturn(new SocialProfile("kakao", "k-sub-long", null, false, longKakaoName));

        ResponseEntity<Map> kakaoResp = postJson("/v1/auth/oauth/kakao", Map.of(
                "code", "k-long-name",
                "redirect_uri", "http://localhost:8081/oauth/kakao/callback",
                "nickname", "LongNameUser"
        ));
        assertThat(kakaoResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> user = (Map<String, Object>) kakaoResp.getBody().get("user");
        String storedDisplayName = (String) user.get("display_name");
        assertThat(storedDisplayName).isNotNull();
        assertThat(storedDisplayName.codePointCount(0, storedDisplayName.length())).isEqualTo(100);
    }

    @Test
    @SuppressWarnings("unchecked")
    void appleOAuthPreflightSignupReloginAndNoEmailFlow() {
        String idToken = "eyJhbGciOiJSUzI1NiIsImtpZCI6InRlc3QifQ.payload.signature";
        String nonce = "raw-nonce-value-00000001";

        when(oauthProviderClient.verifyAppleIdentityToken(eq(idToken), eq(nonce), eq("Kim Apple")))
                .thenReturn(new SocialProfile("apple", "apple-sub-001", "relay@privaterelay.appleid.com", true, "Kim Apple"));

        when(oauthProviderClient.exchangeAppleCode("apple-code-1", "apple-sub-001"))
                .thenReturn("apple-rt-v1");
        ResponseEntity<Map> missingNick = postJson("/v1/auth/oauth/apple", Map.of(
                "identity_token", idToken,
                "authorization_code", "apple-code-1",
                "nonce", nonce,
                "full_name", "Kim Apple"
        ));
        assertThat(missingNick.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCode(missingNick)).isEqualTo("nickname_required");
        assertThat(missingNick.getBody().toString()).doesNotContain("apple-rt-v1");
        ResponseEntity<Map> signup = completeSignup(signupToken(missingNick), "AppleTaster");
        verify(oauthProviderClient).exchangeAppleCode("apple-code-1", "apple-sub-001");
        assertThat(signup.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> user = (Map<String, Object>) signup.getBody().get("user");
        assertThat(user.get("email")).isEqualTo("relay@privaterelay.appleid.com");
        assertThat(user.get("nickname")).isEqualTo("AppleTaster");
        assertThat(user.get("display_name")).isEqualTo("Kim Apple");
        assertThat(user.get("is_email_verified")).isEqualTo(true);
        assertThat(signup.getBody().toString()).doesNotContain("apple-rt-v1");

        SocialAccount stored = socialAccountRepository.findByProviderAndProviderSubject("apple", "apple-sub-001").orElseThrow();
        assertThat(stored.getProviderRefreshToken()).isEqualTo("apple-rt-v1");

        // 3. Re-login without nickname refreshes stored provider_refresh_token
        String idToken2 = "eyJhbGciOiJSUzI1NiIsImtpZCI6InRlc3QyIn0.payload2.signature2";
        when(oauthProviderClient.verifyAppleIdentityToken(eq(idToken2), eq("raw-nonce-value-00000002"), isNull()))
                .thenReturn(new SocialProfile("apple", "apple-sub-001", null, false, null));
        when(oauthProviderClient.exchangeAppleCode(eq("apple-code-2"), eq("apple-sub-001")))
                .thenReturn("apple-rt-v2");

        ResponseEntity<Map> relogin = postJson("/v1/auth/oauth/apple", Map.of(
                "identity_token", idToken2,
                "authorization_code", "apple-code-2",
                "nonce", "raw-nonce-value-00000002"
        ));
        assertThat(relogin.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Map<String, Object>) relogin.getBody().get("user")).get("id")).isEqualTo(user.get("id"));
        SocialAccount updated = socialAccountRepository.findByProviderAndProviderSubject("apple", "apple-sub-001").orElseThrow();
        assertThat(updated.getProviderRefreshToken()).isEqualTo("apple-rt-v2");
    }

    @Test
    void kakaoSignupTokenExpiresAndOnlyOneConcurrentRequestCanUseIt() throws Exception {
        String redirect = "http://localhost:8081/oauth/kakao/callback";
        when(oauthProviderClient.exchangeKakao(eq("k-expiring-code"), eq(redirect), isNull()))
                .thenReturn(new SocialProfile("kakao", "k-expiring-sub", null, false, null));
        when(oauthProviderClient.exchangeKakao(eq("k-current-code"), eq(redirect), isNull()))
                .thenReturn(new SocialProfile("kakao", "k-current-sub", null, false, null));

        String expiredToken = signupToken(postJson("/v1/auth/oauth/kakao", Map.of(
                "redirect_uri", redirect, "code", "k-expiring-code")));
        jdbcClient.sql("UPDATE pending_social_signups SET expires_at = CURRENT_TIMESTAMP WHERE token_hash = :hash")
                .param("hash", authCrypto.tokenDigest(expiredToken)).update();
        assertInvalidSignupToken(completeSignup(expiredToken, "KakaoTaster"));
        assertInvalidSignupToken(completeSignup("not-a-signup-token", "KakaoTaster"));

        String token = signupToken(postJson("/v1/auth/oauth/kakao", Map.of(
                "redirect_uri", redirect, "code", "k-current-code")));
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            CountDownLatch start = new CountDownLatch(1);
            Callable<ResponseEntity<Map>> complete = () -> {
                start.await();
                return completeSignup(token, "KakaoTaster");
            };
            Future<ResponseEntity<Map>> first = pool.submit(complete);
            Future<ResponseEntity<Map>> second = pool.submit(complete);
            start.countDown();
            List<ResponseEntity<Map>> results = List.of(first.get(), second.get());
            assertThat(results).extracting(ResponseEntity::getStatusCode)
                    .containsExactlyInAnyOrder(HttpStatus.OK, HttpStatus.BAD_REQUEST);
            results.stream().filter(result -> result.getStatusCode() != HttpStatus.OK)
                    .forEach(this::assertInvalidSignupToken);
        }
        assertThat(refreshSessionRepository.count()).isEqualTo(1);
        verify(oauthProviderClient).exchangeKakao("k-current-code", redirect, null);
    }

    @Test
    @SuppressWarnings("unchecked")
    void deleteMeRevokesAppleCascadesAllOwnedRowsAndPreservesAccountOnRevokeFailure() {
        // Seed a product so reviews/collection/scan_histories can reference it
        jdbcClient.sql("INSERT INTO products (id, name, category, country, source, is_active) " +
                        "VALUES ('del-prod-1', 'Laphroaig 10', '위스키', 'Scotland', 'test', true) " +
                        "ON CONFLICT (id) DO NOTHING")
                .update();

        String idToken = "eyJhbGciOiJSUzI1NiIsImtpZCI6ImRlbCJ9.payload.signature";
        String nonce = "raw-nonce-value-delete01";
        when(oauthProviderClient.verifyAppleIdentityToken(eq(idToken), eq(nonce), isNull()))
                .thenReturn(new SocialProfile("apple", "apple-del-sub", "del@example.com", true, null));
        when(oauthProviderClient.exchangeAppleCode(eq("apple-del-code"), eq("apple-del-sub")))
                .thenReturn("apple-del-rt");

        Map<String, Object> appleTokens = postJson("/v1/auth/oauth/apple", Map.of(
                "identity_token", idToken,
                "authorization_code", "apple-del-code",
                "nonce", nonce,
                "nickname", "DeleteTarget"
        )).getBody();
        String targetUserId = (String) ((Map<String, Object>) appleTokens.get("user")).get("id");
        String targetAccess = (String) appleTokens.get("access_token");
        String targetRefresh = (String) appleTokens.get("refresh_token");

        // Also attach a Kakao social account + owned collection, scan history, review, flavor observation
        socialAccountRepository.saveAndFlush(new SocialAccount(targetUserId, "kakao", "kakao-del-999", "del@example.com"));
        jdbcClient.sql("INSERT INTO user_products (user_id, product_id, is_favorite, tasted_at) VALUES (:u, 'del-prod-1', true, now())")
                .param("u", targetUserId).update();
        jdbcClient.sql("INSERT INTO scan_histories (id, user_id, matched_product_id, result_status, extraction, candidates) " +
                        "VALUES (gen_random_uuid(), :u, 'del-prod-1', 'HIT', '{}'::jsonb, '[]'::jsonb)")
                .param("u", targetUserId).update();
        java.util.UUID reviewId = java.util.UUID.randomUUID();
        jdbcClient.sql("INSERT INTO product_reviews (id, user_id, product_id, review_type, content_version, analysis_status, analysis_attempts) " +
                        "VALUES (:rid, :u, 'del-prod-1', 'short', 1, 'not_required', 0)")
                .param("rid", reviewId).param("u", targetUserId).update();
        jdbcClient.sql("INSERT INTO flavor_observations (id, product_id, source_type, review_id, peat_smoky, evidence) " +
                        "VALUES (gen_random_uuid(), 'del-prod-1', 'short_review', :rid, 9, '{}'::jsonb)")
                .param("rid", reviewId).update();

        // Another user must remain completely untouched
        Map<String, Object> otherTokens = createVerifiedUserAndLogin("other@example.com", "OtherSurvivor");
        String otherUserId = (String) ((Map<String, Object>) otherTokens.get("user")).get("id");

        // 1. Unauthenticated DELETE /v1/auth/me -> 401
        ResponseEntity<Map> unauth = restTemplate.exchange("/v1/auth/me", HttpMethod.DELETE, HttpEntity.EMPTY, Map.class);
        assertThat(unauth.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // 2. Transient Apple revoke failure -> 503 provider_revoke_failed, account preserved, Kakao NOT unlinked
        doThrow(new ProviderRevokeException("apple down", "apple", "http_error", 503, false))
                .when(oauthProviderClient).revokeAppleToken("apple-del-rt");
        ResponseEntity<Map> failedDel = deleteWithBearer("/v1/auth/me", targetAccess);
        assertThat(failedDel.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(errorCode(failedDel)).isEqualTo("provider_revoke_failed");
        assertThat(userRepository.findById(targetUserId)).isPresent();
        verify(oauthProviderClient, never()).unlinkKakaoUser(anyString());

        // 3. Permanent Apple config failure -> 500 provider_revoke_misconfigured, account preserved
        reset(oauthProviderClient);
        doThrow(new ProviderRevokeException("bad client", "apple", "invalid_client", 400, true))
                .when(oauthProviderClient).revokeAppleToken("apple-del-rt");
        ResponseEntity<Map> misconfiguredApple = deleteWithBearer("/v1/auth/me", targetAccess);
        assertThat(misconfiguredApple.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(errorCode(misconfiguredApple)).isEqualTo("provider_revoke_misconfigured");
        assertThat(userRepository.findById(targetUserId)).isPresent();
        verify(oauthProviderClient, never()).unlinkKakaoUser(anyString());

        // 4. Transient Kakao unlink failure -> 503 provider_revoke_failed, account preserved (A1: required contract)
        reset(oauthProviderClient);
        doThrow(new ProviderRevokeException("kakao temp err", "kakao", "http_error", 503, false))
                .when(oauthProviderClient).unlinkKakaoUser("kakao-del-999");
        ResponseEntity<Map> failedKakao = deleteWithBearer("/v1/auth/me", targetAccess);
        assertThat(failedKakao.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(errorCode(failedKakao)).isEqualTo("provider_revoke_failed");
        assertThat(userRepository.findById(targetUserId)).isPresent();

        // 5. Permanent Kakao config failure -> 500 provider_revoke_misconfigured, account preserved
        reset(oauthProviderClient);
        doThrow(new ProviderRevokeException("missing key", "kakao", "missing_credentials", null, true))
                .when(oauthProviderClient).unlinkKakaoUser("kakao-del-999");
        ResponseEntity<Map> misconfiguredKakao = deleteWithBearer("/v1/auth/me", targetAccess);
        assertThat(misconfiguredKakao.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(errorCode(misconfiguredKakao)).isEqualTo("provider_revoke_misconfigured");
        assertThat(userRepository.findById(targetUserId)).isPresent();

        // 6. Retry after both Apple revoke and Kakao unlink succeed -> 204 No Content
        reset(oauthProviderClient);
        ResponseEntity<Void> deleted = deleteWithBearerNoBody("/v1/auth/me", targetAccess);
        assertThat(deleted.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(oauthProviderClient).revokeAppleToken("apple-del-rt");
        verify(oauthProviderClient).unlinkKakaoUser("kakao-del-999");

        // All target user rows cascaded away, tokens rejected (including retry after lost 204), other user & product intact
        assertThat(userRepository.findById(targetUserId)).isEmpty();
        assertThat(jdbcClient.sql("SELECT count(*) FROM social_accounts WHERE user_id = :u").param("u", targetUserId).query(Long.class).single()).isZero();
        assertThat(jdbcClient.sql("SELECT count(*) FROM refresh_sessions WHERE user_id = :u").param("u", targetUserId).query(Long.class).single()).isZero();
        assertThat(jdbcClient.sql("SELECT count(*) FROM user_products WHERE user_id = :u").param("u", targetUserId).query(Long.class).single()).isZero();
        assertThat(jdbcClient.sql("SELECT count(*) FROM scan_histories WHERE user_id = :u").param("u", targetUserId).query(Long.class).single()).isZero();
        assertThat(jdbcClient.sql("SELECT count(*) FROM product_reviews WHERE user_id = :u").param("u", targetUserId).query(Long.class).single()).isZero();
        assertThat(jdbcClient.sql("SELECT count(*) FROM flavor_observations WHERE review_id = :rid").param("rid", reviewId).query(Long.class).single()).isZero();

        ResponseEntity<Map> retryDeleted = deleteWithBearer("/v1/auth/me", targetAccess);
        assertThat(retryDeleted.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(errorCode(retryDeleted)).isEqualTo("invalid_access_token");
        assertThat(getWithBearer("/v1/auth/me", targetAccess).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(postJson("/v1/auth/refresh", Map.of("refresh_token", targetRefresh)).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(userRepository.findById(otherUserId)).isPresent();
        assertThat(jdbcClient.sql("SELECT count(*) FROM products WHERE id = 'del-prod-1'").query(Long.class).single()).isEqualTo(1L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void appleLoginRevokesOrphanedRefreshTokenWhenDbPersistenceFailsAndOnPendingSignupExpiry() {
        // 1. Existing Apple user is deactivated between preflight and DB commit -> freshly exchanged token is revoked
        String idToken = "eyJhbGciOiJSUzI1NiIsImtpZCI6Im9ycGhhbiJ9.payload.signature";
        String nonce = "raw-nonce-value-orphan01";
        when(oauthProviderClient.verifyAppleIdentityToken(eq(idToken), eq(nonce), isNull()))
                .thenReturn(new SocialProfile("apple", "apple-orphan-sub", "orphan@example.com", true, null));
        when(oauthProviderClient.exchangeAppleCode(eq("orphan-code-1"), eq("apple-orphan-sub")))
                .thenReturn("apple-orphan-rt-1");

        ResponseEntity<Map> created = postJson("/v1/auth/oauth/apple", Map.of(
                "identity_token", idToken,
                "authorization_code", "orphan-code-1",
                "nonce", nonce,
                "nickname", "OrphanUser"
        ));
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.OK);
        String userId = (String) ((Map<String, Object>) created.getBody().get("user")).get("id");

        // Simulate concurrent deletion/deactivation occurring DURING exchangeAppleCode()
        when(oauthProviderClient.exchangeAppleCode(eq("orphan-code-2"), eq("apple-orphan-sub")))
                .thenAnswer(inv -> {
                    jdbcClient.sql("UPDATE users SET is_active = false WHERE id = :id").param("id", userId).update();
                    return "apple-orphan-rt-2";
                });
        ResponseEntity<Map> blocked = postJson("/v1/auth/oauth/apple", Map.of(
                "identity_token", idToken,
                "authorization_code", "orphan-code-2",
                "nonce", nonce
        ));
        assertThat(blocked.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(errorCode(blocked)).isEqualTo("user_unavailable");
        verify(oauthProviderClient).revokeAppleToken("apple-orphan-rt-2");

        // 2. Expired pending Apple signup revokes its stored refresh token during scheduled cleanup
        String pendingIdToken = "eyJhbGciOiJSUzI1NiIsImtpZCI6InBlbmRpbmcifQ.payload.signature";
        String pendingNonce = "raw-nonce-value-pending1";
        when(oauthProviderClient.verifyAppleIdentityToken(eq(pendingIdToken), eq(pendingNonce), isNull()))
                .thenReturn(new SocialProfile("apple", "apple-pending-sub", null, false, null));
        when(oauthProviderClient.exchangeAppleCode(eq("pending-code-1"), eq("apple-pending-sub")))
                .thenReturn("apple-pending-expired-rt");

        ResponseEntity<Map> pendingResp = postJson("/v1/auth/oauth/apple", Map.of(
                "identity_token", pendingIdToken,
                "authorization_code", "pending-code-1",
                "nonce", pendingNonce
        ));
        assertThat(pendingResp.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        String pendingToken = signupToken(pendingResp);
        jdbcClient.sql("UPDATE pending_social_signups SET expires_at = CURRENT_TIMESTAMP - interval '1 minute' WHERE token_hash = :h")
                .param("h", authCrypto.tokenDigest(pendingToken)).update();

        authService.processPendingSignupAndRevokeOutbox();
        verify(oauthProviderClient).revokeAppleToken("apple-pending-expired-rt");
    }

    @Test
    @SuppressWarnings("unchecked")
    void deleteAccountEnforcesTimeBudgetAndConcurrencyLimitWithSlowProvider() throws Exception {
        // 1. Slow provider exceeding budgetMs returns 503 promptly and preserves account
        Map<String, Object> slowUser = createVerifiedUserAndLogin("slow@example.com", "SlowUser");
        String slowUserId = (String) ((Map<String, Object>) slowUser.get("user")).get("id");
        String slowAccess = (String) slowUser.get("access_token");
        socialAccountRepository.saveAndFlush(new SocialAccount(slowUserId, "apple", "apple-slow-sub", "slow@example.com", "apple-slow-rt"));

        CountDownLatch slowRelease = new CountDownLatch(1);
        doAnswer(inv -> {
            slowRelease.await(5, TimeUnit.SECONDS);
            return null;
        }).when(oauthProviderClient).revokeAppleToken("apple-slow-rt");

        long prevBudget = authProperties.getAccountDeletion().getBudgetMs();
        authProperties.getAccountDeletion().setBudgetMs(300L);
        try {
            long startMs = System.currentTimeMillis();
            ResponseEntity<Map> resp = deleteWithBearer("/v1/auth/me", slowAccess);
            long elapsedMs = System.currentTimeMillis() - startMs;

            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(errorCode(resp)).isEqualTo("provider_revoke_failed");
            assertThat(elapsedMs).isLessThan(3_000L);
            assertThat(userRepository.findById(slowUserId)).isPresent();
        } finally {
            slowRelease.countDown();
            authProperties.getAccountDeletion().setBudgetMs(prevBudget);
        }

        // 2. Concurrency limit (maxConcurrent = 3) rejects 4th simultaneous deletion with 503 immediately
        reset(oauthProviderClient);
        int maxConcurrent = authProperties.getAccountDeletion().getMaxConcurrent();
        List<String> accessTokens = new ArrayList<>();
        List<String> userIds = new ArrayList<>();
        for (int i = 0; i < maxConcurrent + 1; i++) {
            Map<String, Object> u = createVerifiedUserAndLogin("conc" + i + "@example.com", "ConcUser_" + i);
            String uid = (String) ((Map<String, Object>) u.get("user")).get("id");
            userIds.add(uid);
            accessTokens.add((String) u.get("access_token"));
            socialAccountRepository.saveAndFlush(new SocialAccount(uid, "kakao", "kakao-conc-" + i, "conc" + i + "@example.com"));
        }

        CountDownLatch entered = new CountDownLatch(maxConcurrent);
        CountDownLatch releaseAll = new CountDownLatch(1);
        doAnswer(inv -> {
            entered.countDown();
            releaseAll.await(10, TimeUnit.SECONDS);
            return null;
        }).when(oauthProviderClient).unlinkKakaoUser(anyString());

        try (ExecutorService pool = Executors.newFixedThreadPool(maxConcurrent)) {
            List<Future<ResponseEntity<Void>>> inFlight = new ArrayList<>();
            for (int i = 0; i < maxConcurrent; i++) {
                String token = accessTokens.get(i);
                inFlight.add(pool.submit(() -> deleteWithBearerNoBody("/v1/auth/me", token)));
            }
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            ResponseEntity<Map> overflow = deleteWithBearer("/v1/auth/me", accessTokens.get(maxConcurrent));
            assertThat(overflow.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(errorCode(overflow)).isEqualTo("provider_revoke_failed");
            assertThat(userRepository.findById(userIds.get(maxConcurrent))).isPresent();

            releaseAll.countDown();
            for (Future<ResponseEntity<Void>> f : inFlight) {
                assertThat(f.get(5, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void deleteAccountLogsStructuredErrorWithPerProviderProgressOnPartialFailure() {
        Map<String, Object> tokens = createVerifiedUserAndLogin("partial@example.com", "PartialUser");
        String userId = (String) ((Map<String, Object>) tokens.get("user")).get("id");
        String access = (String) tokens.get("access_token");
        socialAccountRepository.saveAndFlush(new SocialAccount(userId, "apple", "apple-part-sub", "partial@example.com", "apple-part-rt-secret"));
        socialAccountRepository.saveAndFlush(new SocialAccount(userId, "kakao", "kakao-part-sub", "partial@example.com"));

        // Apple succeeds, then Kakao fails -> ERROR log must record apple_revoked=1/1 kakao_unlinked=0/1 without secret
        doThrow(new ProviderRevokeException("kakao outage", "kakao", "http_error", 503, false))
                .when(oauthProviderClient).unlinkKakaoUser("kakao-part-sub");

        Logger serviceLogger = (Logger) LoggerFactory.getLogger(AuthService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        serviceLogger.addAppender(appender);
        try {
            ResponseEntity<Map> resp = deleteWithBearer("/v1/auth/me", access);
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(errorCode(resp)).isEqualTo("provider_revoke_failed");
            assertThat(userRepository.findById(userId)).isPresent();

            List<ILoggingEvent> errorEvents = appender.list.stream()
                    .filter(e -> e.getLevel() == Level.ERROR)
                    .toList();
            assertThat(errorEvents).anySatisfy(ev -> {
                String msg = ev.getFormattedMessage();
                assertThat(msg).contains("ops.account_deletion_failed")
                        .contains("user_id=" + userId)
                        .contains("failed_provider=kakao")
                        .contains("apple_revoked=1/1")
                        .contains("kakao_unlinked=0/1")
                        .doesNotContain("apple-part-rt-secret");
            });
        } finally {
            serviceLogger.detachAppender(appender);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void revokeOutboxPersistsFailedOrphanAndExpiredTokensWithBoundedBatchAndDeletesOnlyOnSuccess() {
        // 1. Orphaned Apple token when immediate revoke fails is persisted in provider_revoke_outbox
        String idToken = "eyJhbGciOiJSUzI1NiIsImtpZCI6Im91dGJveCJ9.payload.signature";
        String nonce = "raw-nonce-value-outbox01";
        when(oauthProviderClient.verifyAppleIdentityToken(eq(idToken), eq(nonce), isNull()))
                .thenReturn(new SocialProfile("apple", "apple-outbox-sub", "outbox@example.com", true, null));
        when(oauthProviderClient.exchangeAppleCode(eq("outbox-code-1"), eq("apple-outbox-sub")))
                .thenReturn("apple-outbox-rt-1");

        ResponseEntity<Map> created = postJson("/v1/auth/oauth/apple", Map.of(
                "identity_token", idToken,
                "authorization_code", "outbox-code-1",
                "nonce", nonce,
                "nickname", "OutboxUser"
        ));
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.OK);
        String userId = (String) ((Map<String, Object>) created.getBody().get("user")).get("id");

        when(oauthProviderClient.exchangeAppleCode(eq("outbox-code-2"), eq("apple-outbox-sub")))
                .thenAnswer(inv -> {
                    jdbcClient.sql("UPDATE users SET is_active = false WHERE id = :id").param("id", userId).update();
                    return "apple-outbox-orphan-rt";
                });
        doThrow(new ProviderRevokeException("apple down", "apple", "http_error", 503, false))
                .when(oauthProviderClient).revokeAppleToken("apple-outbox-orphan-rt");

        ResponseEntity<Map> blocked = postJson("/v1/auth/oauth/apple", Map.of(
                "identity_token", idToken,
                "authorization_code", "outbox-code-2",
                "nonce", nonce
        ));
        assertThat(blocked.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(jdbcClient.sql("SELECT count(*) FROM provider_revoke_outbox WHERE token_value = 'apple-outbox-orphan-rt'")
                .query(Long.class).single()).isEqualTo(1L);

        // 2. Retry while Apple is still failing keeps row in outbox and increments attempts
        authService.processPendingSignupAndRevokeOutbox();
        assertThat(jdbcClient.sql("SELECT attempts FROM provider_revoke_outbox WHERE token_value = 'apple-outbox-orphan-rt'")
                .query(Integer.class).single()).isEqualTo(1);

        // 3. Once Apple recovers and row is due again, outbox revokes and deletes row
        reset(oauthProviderClient);
        jdbcClient.sql("UPDATE provider_revoke_outbox SET next_attempt_at = CURRENT_TIMESTAMP - interval '1 second'")
                .update();
        assertThat(authService.processPendingSignupAndRevokeOutbox()).isEqualTo(1);
        verify(oauthProviderClient).revokeAppleToken("apple-outbox-orphan-rt");
        assertThat(jdbcClient.sql("SELECT count(*) FROM provider_revoke_outbox").query(Long.class).single()).isZero();

        // 4. Expired pending signups move in bounded batches (batchSize = 2 for 3 expired rows)
        for (int i = 1; i <= 3; i++) {
            jdbcClient.sql("""
                    INSERT INTO pending_social_signups
                        (token_hash, provider, provider_subject, email, email_verified, display_name,
                         provider_refresh_token, expires_at)
                    VALUES (:h, 'apple', :s, null, false, null, :rt, CURRENT_TIMESTAMP - interval '5 minutes')
                    """)
                    .param("h", "expired-batch-hash-" + i)
                    .param("s", "apple-batch-sub-" + i)
                    .param("rt", "apple-batch-rt-" + i)
                    .update();
        }
        int prevBatch = authProperties.getCleanup().getBatchSize();
        authProperties.getCleanup().setBatchSize(2);
        try {
            assertThat(authService.processPendingSignupAndRevokeOutbox()).isEqualTo(2);
            assertThat(jdbcClient.sql("SELECT count(*) FROM pending_social_signups").query(Long.class).single()).isEqualTo(1L);
            assertThat(authService.processPendingSignupAndRevokeOutbox()).isEqualTo(1);
            assertThat(jdbcClient.sql("SELECT count(*) FROM pending_social_signups").query(Long.class).single()).isZero();
            assertThat(jdbcClient.sql("SELECT count(*) FROM provider_revoke_outbox").query(Long.class).single()).isZero();
        } finally {
            authProperties.getCleanup().setBatchSize(prevBatch);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void deleteAccountInvalidatesPendingSocialSignupsAndEnqueuesAppleTokensForRevoke() {
        // 1. User starts Apple login without nickname -> receives pending signup_token
        String idToken = "eyJhbGciOiJSUzI1NiIsImtpZCI6InBlbmQtZGVsIn0.payload.signature";
        String nonce = "raw-nonce-value-penddel1";
        when(oauthProviderClient.verifyAppleIdentityToken(eq(idToken), eq(nonce), isNull()))
                .thenReturn(new SocialProfile("apple", "apple-penddel-sub", "penddel@example.com", true, null));
        when(oauthProviderClient.exchangeAppleCode(eq("penddel-code-1"), eq("apple-penddel-sub")))
                .thenReturn("apple-penddel-pending-rt");

        ResponseEntity<Map> firstPending = postJson("/v1/auth/oauth/apple", Map.of(
                "identity_token", idToken,
                "authorization_code", "penddel-code-1",
                "nonce", nonce
        ));
        String staleSignupToken = signupToken(firstPending);

        // 2. User completes signup via a fresh Apple login with nickname (leaving stale pending_social_signups row behind)
        when(oauthProviderClient.exchangeAppleCode(eq("penddel-code-2"), eq("apple-penddel-sub")))
                .thenReturn("apple-penddel-active-rt");
        ResponseEntity<Map> loggedIn = postJson("/v1/auth/oauth/apple", Map.of(
                "identity_token", idToken,
                "authorization_code", "penddel-code-2",
                "nonce", nonce,
                "nickname", "PendDelUser"
        ));
        assertThat(loggedIn.getStatusCode()).isEqualTo(HttpStatus.OK);
        String accessToken = (String) loggedIn.getBody().get("access_token");

        assertThat(jdbcClient.sql("SELECT count(*) FROM pending_social_signups WHERE provider = 'apple' AND provider_subject = 'apple-penddel-sub'")
                .query(Long.class).single()).isEqualTo(1L);

        // 3. User deletes account -> active Apple token revoked, pending signup invalidated & its Apple token enqueued to outbox
        ResponseEntity<Void> deleted = deleteWithBearerNoBody("/v1/auth/me", accessToken);
        assertThat(deleted.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(oauthProviderClient).revokeAppleToken("apple-penddel-active-rt");

        assertThat(jdbcClient.sql("SELECT count(*) FROM pending_social_signups WHERE provider = 'apple' AND provider_subject = 'apple-penddel-sub'")
                .query(Long.class).single()).isZero();
        assertThat(jdbcClient.sql("SELECT count(*) FROM provider_revoke_outbox WHERE token_value = 'apple-penddel-pending-rt'")
                .query(Long.class).single()).isEqualTo(1L);

        // 4. Attempting /v1/auth/oauth/complete with the pre-deletion signup_token MUST fail with 400
        assertInvalidSignupToken(completeSignup(staleSignupToken, "ZombieAccount"));
        assertThat(userRepository.count()).isZero();

        // 5. Outbox worker revokes the invalidated pending signup's Apple token and removes it from outbox
        assertThat(authService.processPendingSignupAndRevokeOutbox()).isEqualTo(1);
        verify(oauthProviderClient).revokeAppleToken("apple-penddel-pending-rt");
        assertThat(jdbcClient.sql("SELECT count(*) FROM provider_revoke_outbox").query(Long.class).single()).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void concurrentCompleteSocialSignupAndDeleteAccountNeverDeadlock() throws Exception {
        for (int i = 0; i < 5; i++) {
            String sub = "apple-compdel-sub-" + i;
            String idToken = "eyJhbGciOiJSUzI1NiIsImtpZCI6ImNk" + i + "In0.payload.signature";
            String nonce = "raw-nonce-compdel-0000" + i;
            when(oauthProviderClient.verifyAppleIdentityToken(eq(idToken), eq(nonce), isNull()))
                    .thenReturn(new SocialProfile("apple", sub, "compdel" + i + "@example.com", true, null));
            when(oauthProviderClient.exchangeAppleCode(eq("cd-code-pending-" + i), eq(sub)))
                    .thenReturn("apple-cd-pending-rt-" + i);
            when(oauthProviderClient.exchangeAppleCode(eq("cd-code-active-" + i), eq(sub)))
                    .thenReturn("apple-cd-active-rt-" + i);

            String pendingToken = signupToken(postJson("/v1/auth/oauth/apple", Map.of(
                    "identity_token", idToken,
                    "authorization_code", "cd-code-pending-" + i,
                    "nonce", nonce
            )));
            ResponseEntity<Map> created = postJson("/v1/auth/oauth/apple", Map.of(
                    "identity_token", idToken,
                    "authorization_code", "cd-code-active-" + i,
                    "nonce", nonce,
                    "nickname", "CompDel_" + i
            ));
            assertThat(created.getStatusCode()).isEqualTo(HttpStatus.OK);
            String userId = (String) ((Map<String, Object>) created.getBody().get("user")).get("id");
            String accessToken = (String) created.getBody().get("access_token");

            String zombieNickname = "ZombieCompDel_" + i;
            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                CountDownLatch start = new CountDownLatch(1);
                Future<ResponseEntity<Void>> delFuture = pool.submit(() -> {
                    start.await();
                    return deleteWithBearerNoBody("/v1/auth/me", accessToken);
                });
                Future<ResponseEntity<Map>> completeFuture = pool.submit(() -> {
                    start.await();
                    return completeSignup(pendingToken, zombieNickname);
                });
                start.countDown();
                ResponseEntity<Void> delResp = delFuture.get(10, TimeUnit.SECONDS);
                ResponseEntity<Map> compResp = completeFuture.get(10, TimeUnit.SECONDS);

                assertThat(delResp.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
                assertThat(compResp.getStatusCode()).isIn(HttpStatus.OK, HttpStatus.BAD_REQUEST);
                if (compResp.getStatusCode() == HttpStatus.BAD_REQUEST) {
                    assertInvalidSignupToken(compResp);
                }
            }

            assertThat(userRepository.findById(userId)).isEmpty();
            assertThat(jdbcClient.sql("SELECT count(*) FROM pending_social_signups WHERE provider = 'apple' AND provider_subject = :s")
                    .param("s", sub).query(Long.class).single()).isZero();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void appleLoginDuringConcurrentAccountDeletionRefusesPendingSignupAndEnqueuesOutbox() {
        String idToken = "eyJhbGciOiJSUzI1NiIsImtpZCI6ImRlbHJhY2UifQ.payload.signature";
        String nonce = "raw-nonce-delrace-00001";
        when(oauthProviderClient.verifyAppleIdentityToken(eq(idToken), eq(nonce), isNull()))
                .thenReturn(new SocialProfile("apple", "apple-delrace-sub", "delrace@example.com", true, null));
        when(oauthProviderClient.exchangeAppleCode(eq("delrace-code-1"), eq("apple-delrace-sub")))
                .thenReturn("apple-delrace-rt-1");

        ResponseEntity<Map> created = postJson("/v1/auth/oauth/apple", Map.of(
                "identity_token", idToken,
                "authorization_code", "delrace-code-1",
                "nonce", nonce,
                "nickname", "DelRaceUser"
        ));
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.OK);
        String accessToken = (String) created.getBody().get("access_token");

        // Concurrent deletion commits WHILE Apple code exchange is in flight, and immediate revoke of new token fails transiently
        when(oauthProviderClient.exchangeAppleCode(eq("delrace-code-2"), eq("apple-delrace-sub")))
                .thenAnswer(inv -> {
                    ResponseEntity<Void> del = deleteWithBearerNoBody("/v1/auth/me", accessToken);
                    assertThat(del.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
                    return "apple-delrace-rt-2";
                });
        doThrow(new ProviderRevokeException("apple temp down", "apple", "http_error", 503, false))
                .when(oauthProviderClient).revokeAppleToken("apple-delrace-rt-2");

        ResponseEntity<Map> relogin = postJson("/v1/auth/oauth/apple", Map.of(
                "identity_token", idToken,
                "authorization_code", "delrace-code-2",
                "nonce", nonce
        ));
        assertThat(relogin.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(errorCode(relogin)).isEqualTo("user_unavailable");
        assertThat(jdbcClient.sql("SELECT count(*) FROM pending_social_signups").query(Long.class).single()).isZero();
        assertThat(jdbcClient.sql("SELECT count(*) FROM provider_revoke_outbox WHERE token_value = 'apple-delrace-rt-2'")
                .query(Long.class).single()).isEqualTo(1L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void socialEmailConflictBlocksAutoLinkAcrossApplePrivateRelayKakaoUnverifiedAndCompleteSignup() {
        String googleRedirect = "http://localhost:8081/oauth/google/callback";
        String kakaoRedirect = "http://localhost:8081/oauth/kakao/callback";

        // 1. Existing Google account with verified email
        when(oauthProviderClient.exchangeGoogle(eq("g-b2-1"), eq(googleRedirect), isNull()))
                .thenReturn(new SocialProfile("google", "g-b2-sub-1", "shared-b2@example.com", true, "GoogleOwner"));
        ResponseEntity<Map> googleCreated = postJson("/v1/auth/oauth/google", Map.of(
                "code", "g-b2-1", "redirect_uri", googleRedirect, "nickname", "GoogleOwner"
        ));
        assertThat(googleCreated.getStatusCode()).isEqualTo(HttpStatus.OK);
        String googleUserId = (String) ((Map<String, Object>) googleCreated.getBody().get("user")).get("id");

        // 2. Apple login with same verified email is blocked BEFORE exchangeAppleCode (no orphaned Apple RT)
        String appleConflictToken = "eyJhbGciOiJSUzI1NiIsImtpZCI6ImIyMSJ9.payload.signature";
        String appleNonce1 = "raw-nonce-b2-conflict-01";
        when(oauthProviderClient.verifyAppleIdentityToken(eq(appleConflictToken), eq(appleNonce1), isNull()))
                .thenReturn(new SocialProfile("apple", "apple-b2-sub-1", "shared-b2@example.com", true, null));
        ResponseEntity<Map> appleConflict = postJson("/v1/auth/oauth/apple", Map.of(
                "identity_token", appleConflictToken,
                "authorization_code", "apple-b2-code-1",
                "nonce", appleNonce1,
                "nickname", "AppleNew"
        ));
        assertThat(appleConflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(errorCode(appleConflict)).isEqualTo("account_exists_with_different_method");
        assertThat(existingProviders(appleConflict)).containsExactly("google");
        assertThat(appleConflict.getBody().toString())
                .doesNotContain("shared-b2@example.com")
                .doesNotContain(googleUserId);
        verify(oauthProviderClient, never()).exchangeAppleCode(eq("apple-b2-code-1"), anyString());
        assertThat(socialAccountRepository.findByProviderAndProviderSubject("apple", "apple-b2-sub-1")).isEmpty();

        // 3. Apple login where another verified account registers the same email DURING exchangeAppleCode -> 409 + orphan RT outboxed
        String appleRaceToken = "eyJhbGciOiJSUzI1NiIsImtpZCI6ImIyMiJ9.payload.signature";
        String appleNonce2 = "raw-nonce-b2-race-000002";
        when(oauthProviderClient.verifyAppleIdentityToken(eq(appleRaceToken), eq(appleNonce2), isNull()))
                .thenReturn(new SocialProfile("apple", "apple-b2-race-sub", "race-b2@example.com", true, null));
        when(oauthProviderClient.exchangeAppleCode(eq("apple-b2-race-code"), eq("apple-b2-race-sub")))
                .thenAnswer(inv -> {
                    createVerifiedUserAndLogin("race-b2@example.com", "EmailRaceWinner");
                    return "apple-b2-orphan-rt";
                });
        doThrow(new ProviderRevokeException("apple temp down", "apple", "http_error", 503, false))
                .when(oauthProviderClient).revokeAppleToken("apple-b2-orphan-rt");

        ResponseEntity<Map> appleRaceConflict = postJson("/v1/auth/oauth/apple", Map.of(
                "identity_token", appleRaceToken,
                "authorization_code", "apple-b2-race-code",
                "nonce", appleNonce2,
                "nickname", "AppleRaceLoser"
        ));
        assertThat(appleRaceConflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(errorCode(appleRaceConflict)).isEqualTo("account_exists_with_different_method");
        assertThat(existingProviders(appleRaceConflict)).containsExactly("email");
        assertThat(jdbcClient.sql("SELECT count(*) FROM provider_revoke_outbox WHERE token_value = 'apple-b2-orphan-rt'")
                .query(Long.class).single()).isEqualTo(1L);

        // 4. Apple Private Relay: distinct relay emails create separate accounts; re-login works; colliding relay email returns 409
        String relayTokenA = "eyJhbGciOiJSUzI1NiIsImtpZCI6InJlbGEifQ.payload.signature";
        String relayNonceA = "raw-nonce-relay-a-000001";
        when(oauthProviderClient.verifyAppleIdentityToken(eq(relayTokenA), eq(relayNonceA), isNull()))
                .thenReturn(new SocialProfile("apple", "apple-relay-a", "a111@privaterelay.appleid.com", true, null));
        when(oauthProviderClient.exchangeAppleCode(eq("relay-code-a1"), eq("apple-relay-a")))
                .thenReturn("apple-relay-rt-a1");
        ResponseEntity<Map> relayUserA = postJson("/v1/auth/oauth/apple", Map.of(
                "identity_token", relayTokenA, "authorization_code", "relay-code-a1", "nonce", relayNonceA, "nickname", "RelayUserA"
        ));
        assertThat(relayUserA.getStatusCode()).isEqualTo(HttpStatus.OK);
        String relayUserAId = (String) ((Map<String, Object>) relayUserA.getBody().get("user")).get("id");

        // Same Apple identity re-login (without email claim, as Apple omits email after first login) succeeds cleanly
        when(oauthProviderClient.verifyAppleIdentityToken(eq(relayTokenA), eq(relayNonceA), isNull()))
                .thenReturn(new SocialProfile("apple", "apple-relay-a", null, false, null));
        when(oauthProviderClient.exchangeAppleCode(eq("relay-code-a2"), eq("apple-relay-a")))
                .thenReturn("apple-relay-rt-a2");
        ResponseEntity<Map> relayUserARelogin = postJson("/v1/auth/oauth/apple", Map.of(
                "identity_token", relayTokenA, "authorization_code", "relay-code-a2", "nonce", relayNonceA
        ));
        assertThat(relayUserARelogin.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Map<String, Object>) relayUserARelogin.getBody().get("user")).get("id")).isEqualTo(relayUserAId);

        // Different Apple Private Relay email creates an independent account cleanly
        String relayTokenB = "eyJhbGciOiJSUzI1NiIsImtpZCI6InJlbGIifQ.payload.signature";
        String relayNonceB = "raw-nonce-relay-b-000002";
        when(oauthProviderClient.verifyAppleIdentityToken(eq(relayTokenB), eq(relayNonceB), isNull()))
                .thenReturn(new SocialProfile("apple", "apple-relay-b", "b222@privaterelay.appleid.com", true, null));
        when(oauthProviderClient.exchangeAppleCode(eq("relay-code-b1"), eq("apple-relay-b")))
                .thenReturn("apple-relay-rt-b1");
        ResponseEntity<Map> relayUserB = postJson("/v1/auth/oauth/apple", Map.of(
                "identity_token", relayTokenB, "authorization_code", "relay-code-b1", "nonce", relayNonceB, "nickname", "RelayUserB"
        ));
        assertThat(relayUserB.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Map<String, Object>) relayUserB.getBody().get("user")).get("id")).isNotEqualTo(relayUserAId);

        // Colliding with existing Private Relay email from another provider returns 409 ["apple"] without leaking relay address
        when(oauthProviderClient.exchangeGoogle(eq("g-relay-collide"), eq(googleRedirect), isNull()))
                .thenReturn(new SocialProfile("google", "g-relay-collide-sub", "a111@privaterelay.appleid.com", true, null));
        ResponseEntity<Map> relayCollision = postJson("/v1/auth/oauth/google", Map.of(
                "code", "g-relay-collide", "redirect_uri", googleRedirect
        ));
        assertThat(relayCollision.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(errorCode(relayCollision)).isEqualTo("account_exists_with_different_method");
        assertThat(existingProviders(relayCollision)).containsExactly("apple");
        assertThat(relayCollision.getBody().toString()).doesNotContain("a111@privaterelay.appleid.com");

        // 5. Untrusted/unverified emails matching an existing account neither auto-link, nor leak 409, nor collide on users_email_key
        when(oauthProviderClient.exchangeKakao(eq("k-unverified-same"), eq(kakaoRedirect), isNull()))
                .thenReturn(new SocialProfile("kakao", "k-unverified-sub", "shared-b2@example.com", false, "UnverifiedKakao"));
        ResponseEntity<Map> unverifiedKakao = postJson("/v1/auth/oauth/kakao", Map.of(
                "code", "k-unverified-same", "redirect_uri", kakaoRedirect, "nickname", "UnverifiedKakao"
        ));
        assertThat(unverifiedKakao.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> unverifiedUser = (Map<String, Object>) unverifiedKakao.getBody().get("user");
        assertThat(unverifiedUser.get("id")).isNotEqualTo(googleUserId);
        assertThat(unverifiedUser.get("email")).isNull();

        when(oauthProviderClient.exchangeGoogle(eq("g-untrusted-same"), eq(googleRedirect), isNull()))
                .thenReturn(new SocialProfile("google", "g-untrusted-sub", "shared-b2@example.com", false, "UntrustedGoogle"));
        ResponseEntity<Map> untrustedGoogle = postJson("/v1/auth/oauth/google", Map.of(
                "code", "g-untrusted-same", "redirect_uri", googleRedirect, "nickname", "UntrustedGoogle"
        ));
        assertThat(untrustedGoogle.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> untrustedGoogleUser = (Map<String, Object>) untrustedGoogle.getBody().get("user");
        assertThat(untrustedGoogleUser.get("id"))
                .isNotEqualTo(googleUserId)
                .isNotEqualTo(unverifiedUser.get("id"));
        assertThat(untrustedGoogleUser.get("email")).isNull();

        // 6. Pending Apple signup whose email gets registered by a verified account before /v1/auth/oauth/complete:
        //    returns 409, immediately deletes pending_social_signups row, and enqueues Apple token to provider_revoke_outbox
        String pendingAppleToken = "eyJhbGciOiJSUzI1NiIsImtpZCI6ImIyNiJ9.payload.signature";
        String pendingAppleNonce = "raw-nonce-b2-pend-000006";
        when(oauthProviderClient.verifyAppleIdentityToken(eq(pendingAppleToken), eq(pendingAppleNonce), isNull()))
                .thenReturn(new SocialProfile("apple", "apple-pending-b2-sub", "pending-b2@example.com", true, null));
        when(oauthProviderClient.exchangeAppleCode(eq("apple-pending-b2-code"), eq("apple-pending-b2-sub")))
                .thenReturn("apple-pending-b2-rt");
        String pendingToken = signupToken(postJson("/v1/auth/oauth/apple", Map.of(
                "identity_token", pendingAppleToken,
                "authorization_code", "apple-pending-b2-code",
                "nonce", pendingAppleNonce
        )));
        createVerifiedUserAndLogin("pending-b2@example.com", "BeatPending");

        ResponseEntity<Map> completeConflict = completeSignup(pendingToken, "LateAppleUser");
        assertThat(completeConflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(errorCode(completeConflict)).isEqualTo("account_exists_with_different_method");
        assertThat(existingProviders(completeConflict)).containsExactly("email");
        assertThat(socialAccountRepository.findByProviderAndProviderSubject("apple", "apple-pending-b2-sub")).isEmpty();
        assertThat(jdbcClient.sql("SELECT count(*) FROM pending_social_signups WHERE provider_subject = 'apple-pending-b2-sub'")
                .query(Long.class).single()).isZero();
        assertThat(jdbcClient.sql("SELECT count(*) FROM provider_revoke_outbox WHERE token_value = 'apple-pending-b2-rt'")
                .query(Long.class).single()).isEqualTo(1L);
        assertInvalidSignupToken(completeSignup(pendingToken, "RetryDeadToken"));

        reset(oauthProviderClient);
        jdbcClient.sql("DELETE FROM provider_revoke_outbox WHERE token_value <> 'apple-pending-b2-rt'").update();
        assertThat(authService.processPendingSignupAndRevokeOutbox()).isEqualTo(1);
        verify(oauthProviderClient).revokeAppleToken("apple-pending-b2-rt");
        assertThat(jdbcClient.sql("SELECT count(*) FROM provider_revoke_outbox").query(Long.class).single()).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void concurrentSignupWithSameEmailReturns409AndNeverLeaksEmailToLogs() throws Exception {
        String googleRedirect = "http://localhost:8081/oauth/google/callback";
        String kakaoRedirect = "http://localhost:8081/oauth/kakao/callback";

        Logger rootLogger = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        rootLogger.addAppender(appender);
        try {
            for (int i = 0; i < 5; i++) {
                reset(oauthProviderClient);
                String email = "conc-pii-leak-" + i + "@gmail.com";
                String gCode = "g-conc-" + i;
                String kCode = "k-conc-" + i;
                String gNick = "ConcG_" + i;
                String kNick = "ConcK_" + i;
                when(oauthProviderClient.exchangeGoogle(eq(gCode), eq(googleRedirect), isNull()))
                        .thenReturn(new SocialProfile("google", "g-conc-sub-" + i, email, true, "GoogleConc"));
                when(oauthProviderClient.exchangeKakao(eq(kCode), eq(kakaoRedirect), isNull()))
                        .thenReturn(new SocialProfile("kakao", "k-conc-sub-" + i, email, true, "KakaoConc"));

                try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                    CountDownLatch start = new CountDownLatch(1);
                    Future<ResponseEntity<Map>> gFuture = pool.submit(() -> {
                        start.await();
                        return postJson("/v1/auth/oauth/google", Map.of(
                                "code", gCode, "redirect_uri", googleRedirect, "nickname", gNick
                        ));
                    });
                    Future<ResponseEntity<Map>> kFuture = pool.submit(() -> {
                        start.await();
                        return postJson("/v1/auth/oauth/kakao", Map.of(
                                "code", kCode, "redirect_uri", kakaoRedirect, "nickname", kNick
                        ));
                    });
                    start.countDown();
                    ResponseEntity<Map> gResp = gFuture.get(10, TimeUnit.SECONDS);
                    ResponseEntity<Map> kResp = kFuture.get(10, TimeUnit.SECONDS);

                    assertThat(List.of(gResp.getStatusCode(), kResp.getStatusCode()))
                            .containsExactlyInAnyOrder(HttpStatus.OK, HttpStatus.CONFLICT);
                    ResponseEntity<Map> loser = gResp.getStatusCode() == HttpStatus.CONFLICT ? gResp : kResp;
                    String expectedWinnerProvider = gResp.getStatusCode() == HttpStatus.OK ? "google" : "kakao";
                    assertThat(errorCode(loser)).isEqualTo("account_exists_with_different_method");
                    assertThat(existingProviders(loser)).containsExactly(expectedWinnerProvider);
                    assertThat(loser.getBody().toString()).doesNotContain(email);
                }
            }

            String allLogs = appender.list.stream()
                    .map(ev -> ev.getLoggerName() + " " + ev.getFormattedMessage())
                    .reduce("", (a, b) -> a + "\n" + b);
            assertThat(allLogs)
                    .doesNotContain("conc-pii-leak-")
                    .doesNotContain("SqlExceptionHelper");
        } finally {
            rootLogger.detachAppender(appender);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void concurrentVerifyEmailAndSocialReclaimOfUnverifiedAccountAreLinearizableAndNeverDeadlock() throws Exception {
        String googleRedirect = "http://localhost:8081/oauth/google/callback";
        for (int i = 0; i < 5; i++) {
            reset(oauthProviderClient);
            String email = "reclaim-race-" + i + "@gmail.com";
            postJson("/v1/auth/email/signup", Map.of(
                    "email", email,
                    "password", "StrongPassword2026!",
                    "nickname", "UnverNick_" + i
            ));
            String verifyToken = lastVerificationToken.get();
            String unverifiedUserId = userRepository.findByEmail(email).orElseThrow().getId();

            String gCode = "g-reclaim-" + i;
            String gNick = "SocialClaim_" + i;
            when(oauthProviderClient.exchangeGoogle(eq(gCode), eq(googleRedirect), isNull()))
                    .thenReturn(new SocialProfile("google", "g-reclaim-sub-" + i, email, true, "ReclaimUser"));

            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                CountDownLatch start = new CountDownLatch(1);
                Future<ResponseEntity<Map>> verifyFuture = pool.submit(() -> {
                    start.await();
                    return postJson("/v1/auth/email/verify", Map.of("token", verifyToken));
                });
                Future<ResponseEntity<Map>> socialFuture = pool.submit(() -> {
                    start.await();
                    return postJson("/v1/auth/oauth/google", Map.of(
                            "code", gCode, "redirect_uri", googleRedirect, "nickname", gNick
                    ));
                });
                start.countDown();
                ResponseEntity<Map> verifyResp = verifyFuture.get(10, TimeUnit.SECONDS);
                ResponseEntity<Map> socialResp = socialFuture.get(10, TimeUnit.SECONDS);

                if (verifyResp.getStatusCode() == HttpStatus.OK) {
                    // Email verification committed first -> social signup MUST see 409 ["email"]
                    assertThat(socialResp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(errorCode(socialResp)).isEqualTo("account_exists_with_different_method");
                    assertThat(existingProviders(socialResp)).containsExactly("email");
                } else {
                    // Social signup reclaimed unverified reservation first -> new social user created, verify token rejected
                    assertThat(socialResp.getStatusCode()).isEqualTo(HttpStatus.OK);
                    assertThat(((Map<String, Object>) socialResp.getBody().get("user")).get("id"))
                            .isNotEqualTo(unverifiedUserId);
                    assertThat(verifyResp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(errorCode(verifyResp)).isEqualTo("invalid_or_expired_verification_token");
                }
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void applePreflightWaitsForInFlightAccountDeletionAndSucceedsAfterCommit() throws Exception {
        Map<String, Object> existing = createVerifiedUserAndLogin("apple-preflight-del@gmail.com", "PreDelOwner");
        String existingUserId = (String) ((Map<String, Object>) existing.get("user")).get("id");
        String existingAccess = (String) existing.get("access_token");
        socialAccountRepository.saveAndFlush(new SocialAccount(existingUserId, "kakao", "kakao-preflight-del", "apple-preflight-del@gmail.com"));

        CountDownLatch delEntered = new CountDownLatch(1);
        CountDownLatch delRelease = new CountDownLatch(1);
        doAnswer(inv -> {
            delEntered.countDown();
            delRelease.await(5, TimeUnit.SECONDS);
            return null;
        }).when(oauthProviderClient).unlinkKakaoUser("kakao-preflight-del");

        String appleIdToken = "eyJhbGciOiJSUzI1NiIsImtpZCI6InByZWRlbCJ9.payload.signature";
        String appleNonce = "raw-nonce-predel-000001";
        when(oauthProviderClient.verifyAppleIdentityToken(eq(appleIdToken), eq(appleNonce), isNull()))
                .thenReturn(new SocialProfile("apple", "apple-preflight-sub", "apple-preflight-del@gmail.com", true, null));
        when(oauthProviderClient.exchangeAppleCode(eq("apple-predel-code"), eq("apple-preflight-sub")))
                .thenReturn("apple-predel-rt");

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<ResponseEntity<Void>> delFuture = pool.submit(() -> deleteWithBearerNoBody("/v1/auth/me", existingAccess));
            assertThat(delEntered.await(5, TimeUnit.SECONDS)).isTrue();

            Future<ResponseEntity<Map>> appleFuture = pool.submit(() -> postJson("/v1/auth/oauth/apple", Map.of(
                    "identity_token", appleIdToken,
                    "authorization_code", "apple-predel-code",
                    "nonce", appleNonce,
                    "nickname", "FreshAppleUser"
            )));
            Thread.sleep(150);
            delRelease.countDown();

            ResponseEntity<Void> delResp = delFuture.get(10, TimeUnit.SECONDS);
            ResponseEntity<Map> appleResp = appleFuture.get(10, TimeUnit.SECONDS);
            assertThat(delResp.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
            assertThat(appleResp.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(((Map<String, Object>) appleResp.getBody().get("user")).get("id")).isNotEqualTo(existingUserId);
            assertThat(userRepository.findById(existingUserId)).isEmpty();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void applePreflightLockTimeoutReturns503WithoutBurningCodeForBothLinkedAndNewUsers() throws Exception {
        int prevLockTimeout = authProperties.getAccountDeletion().getLockTimeoutMs();
        authProperties.getAccountDeletion().setLockTimeoutMs(200);
        try {
            // 1. Already-linked Apple user whose deletion holds users(id) FOR UPDATE > lockTimeoutMs:
            //    MUST return retryable 503 (NEVER 409 ["apple"]) and MUST NOT call exchangeAppleCode
            String linkedIdToken = "eyJhbGciOiJSUzI1NiIsImtpZCI6Imx0MSJ9.payload.signature";
            String linkedNonce = "raw-nonce-locktimeout-01";
            when(oauthProviderClient.verifyAppleIdentityToken(eq(linkedIdToken), eq(linkedNonce), isNull()))
                    .thenReturn(new SocialProfile("apple", "apple-lt-linked-sub", "lt-linked@privaterelay.appleid.com", true, null));
            when(oauthProviderClient.exchangeAppleCode(eq("lt-init-code"), eq("apple-lt-linked-sub")))
                    .thenReturn("apple-lt-linked-rt");

            ResponseEntity<Map> created = postJson("/v1/auth/oauth/apple", Map.of(
                    "identity_token", linkedIdToken,
                    "authorization_code", "lt-init-code",
                    "nonce", linkedNonce,
                    "nickname", "AppleLtLinked"
            ));
            assertThat(created.getStatusCode()).isEqualTo(HttpStatus.OK);
            String linkedAccess = (String) created.getBody().get("access_token");

            CountDownLatch delEntered = new CountDownLatch(1);
            CountDownLatch delRelease = new CountDownLatch(1);
            doAnswer(inv -> {
                delEntered.countDown();
                delRelease.await(5, TimeUnit.SECONDS);
                return null;
            }).when(oauthProviderClient).revokeAppleToken("apple-lt-linked-rt");

            try (ExecutorService pool = Executors.newFixedThreadPool(1)) {
                Future<ResponseEntity<Void>> delFuture = pool.submit(() -> deleteWithBearerNoBody("/v1/auth/me", linkedAccess));
                assertThat(delEntered.await(5, TimeUnit.SECONDS)).isTrue();

                ResponseEntity<Map> reloginDuringLock = postJson("/v1/auth/oauth/apple", Map.of(
                        "identity_token", linkedIdToken,
                        "authorization_code", "lt-relogin-code",
                        "nonce", linkedNonce
                ));
                assertThat(reloginDuringLock.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                assertThat(errorCode(reloginDuringLock)).isEqualTo("auth_temporarily_unavailable");
                assertThat(reloginDuringLock.getHeaders().getCacheControl()).contains("no-store");
                assertThat(reloginDuringLock.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("5");
                verify(oauthProviderClient, never()).exchangeAppleCode(eq("lt-relogin-code"), anyString());

                delRelease.countDown();
                assertThat(delFuture.get(10, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
            }

            // 2. Different new Apple user matching an email whose account deletion holds lock > lockTimeoutMs:
            //    MUST also return retryable 503 (NEVER premature 409) and MUST NOT call exchangeAppleCode
            reset(oauthProviderClient);
            Map<String, Object> emailOwner = createVerifiedUserAndLogin("lt-other@gmail.com", "EmailLtOwner");
            String ownerId = (String) ((Map<String, Object>) emailOwner.get("user")).get("id");
            String ownerAccess = (String) emailOwner.get("access_token");
            socialAccountRepository.saveAndFlush(new SocialAccount(ownerId, "kakao", "kakao-lt-other", "lt-other@gmail.com"));

            CountDownLatch del2Entered = new CountDownLatch(1);
            CountDownLatch del2Release = new CountDownLatch(1);
            doAnswer(inv -> {
                del2Entered.countDown();
                del2Release.await(5, TimeUnit.SECONDS);
                return null;
            }).when(oauthProviderClient).unlinkKakaoUser("kakao-lt-other");

            String newAppleToken = "eyJhbGciOiJSUzI1NiIsImtpZCI6Imx0MiJ9.payload.signature";
            String newAppleNonce = "raw-nonce-locktimeout-02";
            when(oauthProviderClient.verifyAppleIdentityToken(eq(newAppleToken), eq(newAppleNonce), isNull()))
                    .thenReturn(new SocialProfile("apple", "apple-lt-new-sub", "lt-other@gmail.com", true, null));

            try (ExecutorService pool = Executors.newFixedThreadPool(1)) {
                Future<ResponseEntity<Void>> delFuture = pool.submit(() -> deleteWithBearerNoBody("/v1/auth/me", ownerAccess));
                assertThat(del2Entered.await(5, TimeUnit.SECONDS)).isTrue();

                ResponseEntity<Map> newLoginDuringLock = postJson("/v1/auth/oauth/apple", Map.of(
                        "identity_token", newAppleToken,
                        "authorization_code", "lt-new-code",
                        "nonce", newAppleNonce,
                        "nickname", "AppleLtNew"
                ));
                assertThat(newLoginDuringLock.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                assertThat(errorCode(newLoginDuringLock)).isEqualTo("auth_temporarily_unavailable");
                assertThat(newLoginDuringLock.getHeaders().getCacheControl()).contains("no-store");
                assertThat(newLoginDuringLock.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("5");
                verify(oauthProviderClient, never()).exchangeAppleCode(eq("lt-new-code"), anyString());

                del2Release.countDown();
                assertThat(delFuture.get(10, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
            }
        } finally {
            authProperties.getAccountDeletion().setLockTimeoutMs(prevLockTimeout);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void legacyPendingSocialSignupsWithoutTrustVersionDowngradeGoogleAndKakaoButPreserveApple() {
        // Seed an existing verified email account and an unverified email reservation
        Map<String, Object> verified = createVerifiedUserAndLogin("legacy-verified@company.com", "LegacyVerified");
        String verifiedUserId = (String) ((Map<String, Object>) verified.get("user")).get("id");

        postJson("/v1/auth/email/signup", Map.of(
                "email", "legacy-unverified@company.com",
                "password", "StrongPassword2026!",
                "nickname", "LegacyUnver"
        ));
        String unverifiedUserId = userRepository.findByEmail("legacy-unverified@company.com").orElseThrow().getId();

        // 1. Legacy Google pending row (email_trust_version = NULL, stored email_verified = true) matching verified email:
        //    MUST be treated as untrusted -> creates independent user with email=NULL (no 409, no auto-link)
        String legacyGoogleRawToken = "legacy-google-token-verified-match";
        jdbcClient.sql("""
                INSERT INTO pending_social_signups
                    (token_hash, provider, provider_subject, email, email_verified, email_trust_version, display_name, expires_at)
                VALUES
                    (:h, 'google', 'g-legacy-1', 'legacy-verified@company.com', true, NULL, 'Legacy Google', clock_timestamp() + interval '10 minutes')
                """)
                .param("h", authCrypto.tokenDigest(legacyGoogleRawToken))
                .update();

        ResponseEntity<Map> legacyGoogleResp = completeSignup(legacyGoogleRawToken, "LegacyGoogleNew");
        assertThat(legacyGoogleResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> legacyGoogleUser = (Map<String, Object>) legacyGoogleResp.getBody().get("user");
        assertThat(legacyGoogleUser.get("id")).isNotEqualTo(verifiedUserId);
        assertThat(legacyGoogleUser.get("email")).isNull();
        assertThat(legacyGoogleUser.get("is_email_verified")).isEqualTo(false);

        // 2. Legacy Google pending row (email_trust_version = NULL) matching unverified email reservation:
        //    MUST NOT reclaim the unverified email reservation; creates independent email=NULL user
        String legacyGoogleUnverToken = "legacy-google-token-unverified-match";
        jdbcClient.sql("""
                INSERT INTO pending_social_signups
                    (token_hash, provider, provider_subject, email, email_verified, email_trust_version, display_name, expires_at)
                VALUES
                    (:h, 'google', 'g-legacy-2', 'legacy-unverified@company.com', true, NULL, 'Legacy Google 2', clock_timestamp() + interval '10 minutes')
                """)
                .param("h", authCrypto.tokenDigest(legacyGoogleUnverToken))
                .update();

        ResponseEntity<Map> legacyGoogleUnverResp = completeSignup(legacyGoogleUnverToken, "LegacyGoogle2");
        assertThat(legacyGoogleUnverResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Map<String, Object>) legacyGoogleUnverResp.getBody().get("user")).get("email")).isNull();
        // Unverified email account was NOT disturbed
        User untouchedUnver = userRepository.findById(unverifiedUserId).orElseThrow();
        assertThat(untouchedUnver.getEmail()).isEqualTo("legacy-unverified@company.com");
        assertThat(untouchedUnver.isActive()).isTrue();

        // 3. Legacy Kakao pending row (email_trust_version = NULL) matching verified email:
        //    MUST be treated as untrusted -> independent email=NULL user
        String legacyKakaoRawToken = "legacy-kakao-token-verified-match";
        jdbcClient.sql("""
                INSERT INTO pending_social_signups
                    (token_hash, provider, provider_subject, email, email_verified, email_trust_version, display_name, expires_at)
                VALUES
                    (:h, 'kakao', 'k-legacy-1', 'legacy-verified@company.com', true, NULL, 'Legacy Kakao', clock_timestamp() + interval '10 minutes')
                """)
                .param("h", authCrypto.tokenDigest(legacyKakaoRawToken))
                .update();

        ResponseEntity<Map> legacyKakaoResp = completeSignup(legacyKakaoRawToken, "LegacyKakaoNew");
        assertThat(legacyKakaoResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Map<String, Object>) legacyKakaoResp.getBody().get("user")).get("email")).isNull();

        // 4. Legacy Apple pending row (email_trust_version = NULL, stored email_verified = true):
        //    Apple trust criteria did NOT change -> still preserves email_verified=true (blocks with 409 & outboxes RT)
        String legacyAppleRawToken = "legacy-apple-token-verified-match";
        jdbcClient.sql("""
                INSERT INTO pending_social_signups
                    (token_hash, provider, provider_subject, email, email_verified, email_trust_version, provider_refresh_token, expires_at)
                VALUES
                    (:h, 'apple', 'a-legacy-1', 'legacy-verified@company.com', true, NULL, 'apple-legacy-rt', clock_timestamp() + interval '10 minutes')
                """)
                .param("h", authCrypto.tokenDigest(legacyAppleRawToken))
                .update();

        ResponseEntity<Map> legacyAppleResp = completeSignup(legacyAppleRawToken, "LegacyAppleNew");
        assertThat(legacyAppleResp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(errorCode(legacyAppleResp)).isEqualTo("account_exists_with_different_method");
        assertThat(existingProviders(legacyAppleResp)).containsExactly("email");
        assertThat(jdbcClient.sql("SELECT count(*) FROM provider_revoke_outbox WHERE token_value = 'apple-legacy-rt'")
                .query(Long.class).single()).isEqualTo(1L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void reclaimingUnverifiedEmailAccountAlsoReleasesItsNicknameForImmediateReuse() {
        String googleRedirect = "http://localhost:8081/oauth/google/callback";

        // 1. Unverified email account reserves both email and nickname "SameNickOwner"
        postJson("/v1/auth/email/signup", Map.of(
                "email", "samenick-reclaim@gmail.com",
                "password", "StrongPassword2026!",
                "nickname", "SameNickOwner"
        ));
        String squatterId = userRepository.findByEmail("samenick-reclaim@gmail.com").orElseThrow().getId();

        // Third-party nickname to verify rollback when colliding with someone else's nickname
        createVerifiedUserAndLogin("thirdparty@gmail.com", "ThirdPartyNick");

        // 2. Trusted Google signup trying third-party nickname fails with 409 nickname_already_taken
        //    and rolls back without touching the unverified account
        when(oauthProviderClient.exchangeGoogle(eq("g-samenick-1"), eq(googleRedirect), isNull()))
                .thenReturn(new SocialProfile("google", "g-samenick-sub", "samenick-reclaim@gmail.com", true, "Owner"));
        ResponseEntity<Map> thirdPartyCollision = postJson("/v1/auth/oauth/google", Map.of(
                "code", "g-samenick-1", "redirect_uri", googleRedirect, "nickname", "ThirdPartyNick"
        ));
        assertThat(thirdPartyCollision.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(errorCode(thirdPartyCollision)).isEqualTo("nickname_already_taken");
        assertThat(userRepository.findById(squatterId).orElseThrow().getEmail()).isEqualTo("samenick-reclaim@gmail.com");
        assertThat(userRepository.findById(squatterId).orElseThrow().getNickname()).isEqualTo("SameNickOwner");

        // 3. Trusted Google signup choosing the EXACT same nickname "SameNickOwner" succeeds:
        //    unverified row loses both email & nickname (tombstone ~...) and new social user gets "SameNickOwner"
        ResponseEntity<Map> reclaimed = postJson("/v1/auth/oauth/google", Map.of(
                "code", "g-samenick-1", "redirect_uri", googleRedirect, "nickname", "SameNickOwner"
        ));
        assertThat(reclaimed.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> newUser = (Map<String, Object>) reclaimed.getBody().get("user");
        assertThat(newUser.get("id")).isNotEqualTo(squatterId);
        assertThat(newUser.get("nickname")).isEqualTo("SameNickOwner");
        assertThat(newUser.get("email")).isEqualTo("samenick-reclaim@gmail.com");

        User released = userRepository.findById(squatterId).orElseThrow();
        assertThat(released.getEmail()).isNull();
        assertThat(released.getPasswordHash()).isNull();
        assertThat(released.isActive()).isFalse();
        assertThat(released.getNickname()).startsWith("~");
        assertThat(released.getNicknameKey()).startsWith("~");

        // 4. Apple direct signup with the SAME nickname as an unverified email account also passes preflight & succeeds
        postJson("/v1/auth/email/signup", Map.of(
                "email", "apple-samenick@gmail.com",
                "password", "StrongPassword2026!",
                "nickname", "AppleSameNick"
        ));
        String appleSquatterId = userRepository.findByEmail("apple-samenick@gmail.com").orElseThrow().getId();
        String appleToken = "eyJhbGciOiJSUzI1NiIsImtpZCI6ImFzbjEifQ.payload.signature";
        String appleNonce = "raw-nonce-applesamenick1";
        when(oauthProviderClient.verifyAppleIdentityToken(eq(appleToken), eq(appleNonce), isNull()))
                .thenReturn(new SocialProfile("apple", "apple-samenick-sub", "apple-samenick@gmail.com", true, null));
        when(oauthProviderClient.exchangeAppleCode(eq("apple-samenick-code"), eq("apple-samenick-sub")))
                .thenReturn("apple-samenick-rt");

        ResponseEntity<Map> appleReclaimed = postJson("/v1/auth/oauth/apple", Map.of(
                "identity_token", appleToken,
                "authorization_code", "apple-samenick-code",
                "nonce", appleNonce,
                "nickname", "AppleSameNick"
        ));
        assertThat(appleReclaimed.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> appleUser = (Map<String, Object>) appleReclaimed.getBody().get("user");
        assertThat(appleUser.get("id")).isNotEqualTo(appleSquatterId);
        assertThat(appleUser.get("nickname")).isEqualTo("AppleSameNick");
        assertThat(userRepository.findById(appleSquatterId).orElseThrow().getNickname()).startsWith("~");
    }

    @Test
    @SuppressWarnings("unchecked")
    void socialLoginWithSameEmailDuringAccountDeletionHandlesRollbackCommitAndConcurrentRace() throws Exception {
        String kakaoRedirect = "http://localhost:8081/oauth/kakao/callback";

        // 1. Account deletion paused mid-revoke -> ROLLS BACK (503) -> waiting Kakao login with same email gets 409 ["apple"]
        Map<String, Object> rbUser = createVerifiedUserAndLogin("mid-del-rb@example.com", "MidDelRollback");
        String rbUserId = (String) ((Map<String, Object>) rbUser.get("user")).get("id");
        String rbAccess = (String) rbUser.get("access_token");
        socialAccountRepository.saveAndFlush(new SocialAccount(rbUserId, "apple", "apple-mid-rb", "mid-del-rb@example.com", "rt-mid-rb"));

        CountDownLatch rbEntered = new CountDownLatch(1);
        CountDownLatch rbRelease = new CountDownLatch(1);
        doAnswer(inv -> {
            rbEntered.countDown();
            rbRelease.await(5, TimeUnit.SECONDS);
            throw new ProviderRevokeException("apple temp down", "apple", "http_error", 503, false);
        }).when(oauthProviderClient).revokeAppleToken("rt-mid-rb");
        when(oauthProviderClient.exchangeKakao(eq("k-mid-rb"), eq(kakaoRedirect), isNull()))
                .thenReturn(new SocialProfile("kakao", "kakao-mid-rb", "mid-del-rb@example.com", true, "KakaoRb"));

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<ResponseEntity<Map>> delFuture = pool.submit(() -> deleteWithBearer("/v1/auth/me", rbAccess));
            assertThat(rbEntered.await(5, TimeUnit.SECONDS)).isTrue();

            Future<ResponseEntity<Map>> kakaoFuture = pool.submit(() -> postJson("/v1/auth/oauth/kakao", Map.of(
                    "redirect_uri", kakaoRedirect, "code", "k-mid-rb", "nickname", "KakaoAfterRb"
            )));
            Thread.sleep(150);
            rbRelease.countDown();

            ResponseEntity<Map> delResp = delFuture.get(10, TimeUnit.SECONDS);
            ResponseEntity<Map> kakaoResp = kakaoFuture.get(10, TimeUnit.SECONDS);
            assertThat(delResp.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(kakaoResp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(errorCode(kakaoResp)).isEqualTo("account_exists_with_different_method");
            assertThat(existingProviders(kakaoResp)).containsExactly("apple", "email");
            assertThat(socialAccountRepository.findByProviderAndProviderSubject("kakao", "kakao-mid-rb")).isEmpty();
        }

        // 2. Account deletion paused mid-revoke -> COMMITS (204) -> waiting Kakao login with same email succeeds as new account
        reset(oauthProviderClient);
        Map<String, Object> okUser = createVerifiedUserAndLogin("mid-del-ok@example.com", "MidDelCommit");
        String okUserId = (String) ((Map<String, Object>) okUser.get("user")).get("id");
        String okAccess = (String) okUser.get("access_token");
        socialAccountRepository.saveAndFlush(new SocialAccount(okUserId, "apple", "apple-mid-ok", "mid-del-ok@example.com", "rt-mid-ok"));

        CountDownLatch okEntered = new CountDownLatch(1);
        CountDownLatch okRelease = new CountDownLatch(1);
        doAnswer(inv -> {
            okEntered.countDown();
            okRelease.await(5, TimeUnit.SECONDS);
            return null;
        }).when(oauthProviderClient).revokeAppleToken("rt-mid-ok");
        when(oauthProviderClient.exchangeKakao(eq("k-mid-ok"), eq(kakaoRedirect), isNull()))
                .thenReturn(new SocialProfile("kakao", "kakao-mid-ok", "mid-del-ok@example.com", true, "KakaoOk"));

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<ResponseEntity<Void>> delFuture = pool.submit(() -> deleteWithBearerNoBody("/v1/auth/me", okAccess));
            assertThat(okEntered.await(5, TimeUnit.SECONDS)).isTrue();

            Future<ResponseEntity<Map>> kakaoFuture = pool.submit(() -> postJson("/v1/auth/oauth/kakao", Map.of(
                    "redirect_uri", kakaoRedirect, "code", "k-mid-ok", "nickname", "KakaoAfterDel"
            )));
            Thread.sleep(150);
            okRelease.countDown();

            ResponseEntity<Void> delResp = delFuture.get(10, TimeUnit.SECONDS);
            ResponseEntity<Map> kakaoResp = kakaoFuture.get(10, TimeUnit.SECONDS);
            assertThat(delResp.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
            assertThat(kakaoResp.getStatusCode()).isEqualTo(HttpStatus.OK);
            String newUserId = (String) ((Map<String, Object>) kakaoResp.getBody().get("user")).get("id");
            assertThat(newUserId).isNotEqualTo(okUserId);
            assertThat(userRepository.findById(okUserId)).isEmpty();
        }

        // 3. Repeated simultaneous race: deleteAccount vs same-email social login never deadlocks and never auto-links
        for (int i = 0; i < 5; i++) {
            reset(oauthProviderClient);
            String email = "conflict-race-" + i + "@example.com";
            String kakaoSub = "kakao-conflict-race-" + i;
            Map<String, Object> tokens = createVerifiedUserAndLogin(email, "ConflictRace_" + i);
            String userId = (String) ((Map<String, Object>) tokens.get("user")).get("id");
            String accessToken = (String) tokens.get("access_token");

            String kakaoCode = "k-race-code-" + i;
            when(oauthProviderClient.exchangeKakao(eq(kakaoCode), eq(kakaoRedirect), isNull()))
                    .thenReturn(new SocialProfile("kakao", kakaoSub, email, true, "KakaoRace"));

            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                CountDownLatch start = new CountDownLatch(1);
                Future<ResponseEntity<Void>> delFuture = pool.submit(() -> {
                    start.await();
                    return deleteWithBearerNoBody("/v1/auth/me", accessToken);
                });
                Future<ResponseEntity<Map>> socialFuture = pool.submit(() -> {
                    start.await();
                    return postJson("/v1/auth/oauth/kakao", Map.of(
                            "redirect_uri", kakaoRedirect,
                            "code", kakaoCode
                    ));
                });
                start.countDown();
                ResponseEntity<Void> delResp = delFuture.get(10, TimeUnit.SECONDS);
                ResponseEntity<Map> socialResp = socialFuture.get(10, TimeUnit.SECONDS);

                assertThat(delResp.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
                assertThat(socialResp.getStatusCode()).isIn(HttpStatus.CONFLICT, HttpStatus.UNPROCESSABLE_ENTITY);
                if (socialResp.getStatusCode() == HttpStatus.CONFLICT) {
                    assertThat(errorCode(socialResp)).isEqualTo("account_exists_with_different_method");
                    assertThat(existingProviders(socialResp)).containsExactly("email");
                }
            }
            assertThat(userRepository.findById(userId)).isEmpty();
            assertThat(socialAccountRepository.findByProviderAndProviderSubject("kakao", kakaoSub)).isEmpty();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void concurrentDeleteAccountAndRefreshRotationNeverDeadlock() throws Exception {
        for (int i = 0; i < 5; i++) {
            Map<String, Object> tokens = createVerifiedUserAndLogin("race" + i + "@example.com", "RaceUser_" + i);
            String access = (String) tokens.get("access_token");
            String refresh = (String) tokens.get("refresh_token");

            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                CountDownLatch start = new CountDownLatch(1);
                Future<ResponseEntity<Void>> delFuture = pool.submit(() -> {
                    start.await();
                    return deleteWithBearerNoBody("/v1/auth/me", access);
                });
                Future<ResponseEntity<Map>> refFuture = pool.submit(() -> {
                    start.await();
                    return postJson("/v1/auth/refresh", Map.of("refresh_token", refresh));
                });
                start.countDown();
                ResponseEntity<Void> delResp = delFuture.get();
                ResponseEntity<Map> refResp = refFuture.get();

                assertThat(delResp.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
                // Refresh either succeeded just before delete committed (200) or saw deletion cleanly (401); NEVER 500 deadlock
                assertThat(refResp.getStatusCode()).isIn(HttpStatus.OK, HttpStatus.UNAUTHORIZED);
                if (refResp.getStatusCode() == HttpStatus.OK) {
                    String rotatedRefresh = (String) refResp.getBody().get("refresh_token");
                    assertThat(postJson("/v1/auth/refresh", Map.of("refresh_token", rotatedRefresh)).getStatusCode())
                            .isEqualTo(HttpStatus.UNAUTHORIZED);
                }
            }
        }
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> deleteWithBearer(String path, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return restTemplate.exchange(path, HttpMethod.DELETE, new HttpEntity<>(headers), Map.class);
    }

    private ResponseEntity<Void> deleteWithBearerNoBody(String path, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return restTemplate.exchange(path, HttpMethod.DELETE, new HttpEntity<>(headers), Void.class);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> createVerifiedUserAndLogin(String email, String nickname) {
        postJson("/v1/auth/email/signup", Map.of(
                "email", email,
                "password", "StrongPassword2026!",
                "nickname", nickname
        ));
        ResponseEntity<Map> verified = postJson("/v1/auth/email/verify", Map.of("token", lastVerificationToken.get()));
        assertThat(verified.getStatusCode()).isEqualTo(HttpStatus.OK);
        return verified.getBody();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> loginVerifiedUser(String email) {
        ResponseEntity<Map> login = postJson("/v1/auth/email/login", Map.of(
                "email", email,
                "password", "StrongPassword2026!"
        ));
        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);
        return login.getBody();
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> postJson(String path, Map<String, Object> payload) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restTemplate.postForEntity(path, new HttpEntity<>(payload, headers), Map.class);
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> getWithBearer(String path, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return restTemplate.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), Map.class);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private ResponseEntity<Map> completeSignup(String token, String nickname) {
        return postJson("/v1/auth/oauth/complete", Map.of("signup_token", token, "nickname", nickname));
    }

    private String signupToken(ResponseEntity<Map> response) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCode(response)).isEqualTo("nickname_required");
        String token = (String) ((Map<?, ?>) response.getBody().get("error")).get("signup_token");
        assertThat(token).isNotBlank();
        return token;
    }

    private void assertInvalidSignupToken(ResponseEntity<Map> response) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(errorCode(response)).isEqualTo("invalid_or_expired_signup_token");
    }

    @SuppressWarnings("unchecked")
    private List<String> existingProviders(ResponseEntity<Map> response) {
        Map<String, Object> body = response.getBody();
        assertThat(body).isNotNull();
        Map<String, Object> error = (Map<String, Object>) body.get("error");
        assertThat(error).isNotNull();
        Object providers = error.get("existing_providers");
        assertThat(providers).isInstanceOf(List.class);
        return (List<String>) providers;
    }

    private String errorCode(ResponseEntity<Map> response) {
        Map<String, Object> body = response.getBody();
        assertThat(body).isNotNull();
        Map<String, Object> error = (Map<String, Object>) body.get("error");
        assertThat(error).isNotNull();
        return (String) error.get("code");
    }
}
