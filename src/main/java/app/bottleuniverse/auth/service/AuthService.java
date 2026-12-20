package app.bottleuniverse.auth.service;

import app.bottleuniverse.auth.config.AuthProperties;
import app.bottleuniverse.auth.dto.AuthDtos;
import app.bottleuniverse.auth.entity.EmailVerification;
import app.bottleuniverse.auth.entity.RefreshSession;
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
import app.bottleuniverse.auth.repository.SocialSignupRepository;
import app.bottleuniverse.auth.repository.UserRepository;
import app.bottleuniverse.auth.security.AuthCrypto;
import app.bottleuniverse.auth.security.AuthRateLimiter;
import app.bottleuniverse.auth.security.JwtTokenProvider;
import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 이메일·Google/Kakao OAuth·JWT·Refresh Session Family 인증 핵심 서비스.
 *
 * <ul>
 *   <li>외부 I/O(SMTP, OAuth 코드 교환)는 DB 트랜잭션 경계 밖에서 실행</li>
 *   <li>동시 Refresh 경합은 {@code FOR UPDATE} + Grace Window(기본 5초)로 승자 토큰을 보호하고,
 *       Grace 이후 재사용만 커넥션 1개 분리 트랜잭션으로 패밀리 전체 폐기</li>
 *   <li>미인증 이메일 계정에 소셜 자동 연결 시 기존 비밀번호 해시를 무효화해 Pre-Account Takeover 차단</li>
 *   <li>로그인·재발송에 정규화 이메일 해시 단위 Redis Rate Limit 이중 적용</li>
 * </ul>
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private final UserRepository userRepository;
    private final SocialAccountRepository socialAccountRepository;
    private final SocialSignupRepository socialSignupRepository;
    private final EmailVerificationRepository emailVerificationRepository;
    private final RefreshSessionRepository refreshSessionRepository;
    private final RefreshFamilyRevoker refreshFamilyRevoker;
    private final AuthCrypto authCrypto;
    private final JwtTokenProvider jwtTokenProvider;
    private final AuthProperties authProperties;
    private final AuthRateLimiter authRateLimiter;
    private final OAuthProviderClient oauthProviderClient;
    private final VerificationMailer verificationMailer;
    private final TransactionTemplate transactionTemplate;

    public AuthService(
            UserRepository userRepository,
            SocialAccountRepository socialAccountRepository,
            SocialSignupRepository socialSignupRepository,
            EmailVerificationRepository emailVerificationRepository,
            RefreshSessionRepository refreshSessionRepository,
            RefreshFamilyRevoker refreshFamilyRevoker,
            AuthCrypto authCrypto,
            JwtTokenProvider jwtTokenProvider,
            AuthProperties authProperties,
            AuthRateLimiter authRateLimiter,
            OAuthProviderClient oauthProviderClient,
            VerificationMailer verificationMailer,
            TransactionTemplate transactionTemplate
    ) {
        this.userRepository = userRepository;
        this.socialAccountRepository = socialAccountRepository;
        this.socialSignupRepository = socialSignupRepository;
        this.emailVerificationRepository = emailVerificationRepository;
        this.refreshSessionRepository = refreshSessionRepository;
        this.refreshFamilyRevoker = refreshFamilyRevoker;
        this.authCrypto = authCrypto;
        this.jwtTokenProvider = jwtTokenProvider;
        this.authProperties = authProperties;
        this.authRateLimiter = authRateLimiter;
        this.oauthProviderClient = oauthProviderClient;
        this.verificationMailer = verificationMailer;
        this.transactionTemplate = transactionTemplate;
    }

    private sealed interface RefreshOutcome permits RefreshOutcome.Rotated, RefreshOutcome.Rejected {
        record Rotated(AuthDtos.TokenResponse tokens) implements RefreshOutcome {}
        record Rejected(ErrorCode errorCode) implements RefreshOutcome {}
    }

    public void signupEmail(AuthDtos.EmailSignupRequest request) {
        String normalizedEmail = authCrypto.normalizeEmail(request.email());
        AuthCrypto.NormalizedNickname nickname = authCrypto.normalizeNickname(request.nickname());
        String passwordHash = authCrypto.hashPassword(request.password());

        String rawToken;
        try {
            rawToken = transactionTemplate.execute(status -> {
                if (userRepository.findByEmail(normalizedEmail).isPresent()) {
                    throw new ApiException(ErrorCode.EMAIL_ALREADY_REGISTERED);
                }
                if (userRepository.existsByNicknameKey(nickname.key())) {
                    throw new ApiException(ErrorCode.NICKNAME_ALREADY_TAKEN);
                }
                User user = User.createEmailUser(
                        normalizedEmail,
                        passwordHash,
                        nickname.value(),
                        nickname.key(),
                        request.displayName()
                );
                userRepository.saveAndFlush(user);

                String token = authCrypto.generateOpaqueToken();
                OffsetDateTime expiresAt = nowUtc().plusHours(authProperties.getEmailVerificationHours());
                emailVerificationRepository.save(new EmailVerification(
                        user.getId(),
                        authCrypto.tokenDigest(token),
                        expiresAt
                ));
                return token;
            });
        } catch (DataIntegrityViolationException ex) {
            if (userRepository.existsByNicknameKey(nickname.key())) {
                throw new ApiException(ErrorCode.NICKNAME_ALREADY_TAKEN);
            }
            throw new ApiException(ErrorCode.EMAIL_ALREADY_REGISTERED);
        }

        verificationMailer.sendVerificationEmail(normalizedEmail, rawToken);
    }

    public void resendVerification(AuthDtos.ResendVerificationRequest request) {
        String normalizedEmail = authCrypto.normalizeEmail(request.email());
        enforceAccountRateLimit("email_resend", normalizedEmail);

        String rawToken = transactionTemplate.execute(status -> {
            User user = userRepository.findForUpdateByEmail(normalizedEmail).orElse(null);
            if (user == null || !user.isActive() || user.isEmailVerified() || user.getPasswordHash() == null) {
                return null;
            }
            OffsetDateTime now = nowUtc();
            emailVerificationRepository.invalidateUnusedByUserId(user.getId(), now);

            String token = authCrypto.generateOpaqueToken();
            emailVerificationRepository.save(new EmailVerification(
                    user.getId(),
                    authCrypto.tokenDigest(token),
                    now.plusHours(authProperties.getEmailVerificationHours())
            ));
            return token;
        });

        if (rawToken != null) {
            verificationMailer.sendVerificationEmail(normalizedEmail, rawToken);
        }
    }

    public AuthDtos.TokenResponse verifyEmail(AuthDtos.VerifyEmailRequest request) {
        return transactionTemplate.execute(status -> {
            String digest = authCrypto.tokenDigest(request.token());
            String userId = emailVerificationRepository.findUserIdByTokenHash(digest)
                    .orElseThrow(() -> new ApiException(ErrorCode.INVALID_OR_EXPIRED_VERIFICATION_TOKEN));

            // Lock users BEFORE email_verifications to match resendVerification lock order and prevent deadlocks.
            User user = userRepository.findForUpdateById(userId).orElse(null);
            EmailVerification record = emailVerificationRepository.findForUpdateByTokenHash(digest)
                    .orElseThrow(() -> new ApiException(ErrorCode.INVALID_OR_EXPIRED_VERIFICATION_TOKEN));

            OffsetDateTime now = nowUtc();
            if (record.getUsedAt() != null || !record.getExpiresAt().isAfter(now)) {
                throw new ApiException(ErrorCode.INVALID_OR_EXPIRED_VERIFICATION_TOKEN);
            }
            if (user == null || !user.isActive()) {
                throw new ApiException(ErrorCode.USER_UNAVAILABLE);
            }
            record.markUsed(now);
            user.setEmailVerified(true);
            return issueNewSessionTokens(user, now);
        });
    }

    public AuthDtos.TokenResponse loginEmail(AuthDtos.EmailLoginRequest request) {
        String normalizedEmail = authCrypto.normalizeEmail(request.email());
        enforceAccountRateLimit("email_login", normalizedEmail);

        User user = userRepository.findByEmail(normalizedEmail).orElse(null);

        // Always verify with identical Argon2id cost (dummy hash when absent) to prevent timing enumeration.
        boolean passwordOk = authCrypto.verifyPassword(request.password(), user != null ? user.getPasswordHash() : null);
        if (user == null || !passwordOk) {
            throw new ApiException(ErrorCode.INVALID_CREDENTIALS);
        }
        if (!user.isActive()) {
            throw new ApiException(ErrorCode.USER_UNAVAILABLE);
        }
        if (!user.isEmailVerified()) {
            throw new ApiException(ErrorCode.EMAIL_NOT_VERIFIED);
        }

        String userId = user.getId();
        return transactionTemplate.execute(status -> {
            User managed = userRepository.findById(userId)
                    .orElseThrow(() -> new ApiException(ErrorCode.INVALID_CREDENTIALS));
            if (!managed.isActive()) {
                throw new ApiException(ErrorCode.USER_UNAVAILABLE);
            }
            return issueNewSessionTokens(managed, nowUtc());
        });
    }

    public AuthDtos.TokenResponse loginSocial(String provider, AuthDtos.OAuthCodeRequest request) {
        if (!authProperties.redirectUrisFor(provider).contains(request.redirectUri())) {
            throw new ApiException(ErrorCode.INVALID_REDIRECT_URI);
        }
        SocialProfile profile;
        try {
            profile = "google".equals(provider)
                    ? oauthProviderClient.exchangeGoogle(request.code(), request.redirectUri(), request.codeVerifier())
                    : oauthProviderClient.exchangeKakao(request.code(), request.redirectUri(), request.codeVerifier());
        } catch (OAuthExchangeException ex) {
            log.warn("OAuth login failed provider={} stage={} reason={} http_status={}",
                    provider, ex.stage(), ex.reason(), ex.httpStatus());
            throw new ApiException(ErrorCode.OAUTH_EXCHANGE_FAILED);
        }

        return loginVerifiedSocial(profile, request.nickname());
    }

    public AuthDtos.TokenResponse loginApple(AuthDtos.AppleOAuthRequest request) {
        SocialProfile verifiedProfile;
        try {
            verifiedProfile = oauthProviderClient.verifyAppleIdentityToken(
                    request.identityToken(),
                    request.nonce(),
                    request.fullName()
            );
        } catch (OAuthExchangeException ex) {
            log.warn("OAuth login failed provider=apple stage={} reason={} http_status={}",
                    ex.stage(), ex.reason(), ex.httpStatus());
            throw new ApiException(ErrorCode.OAUTH_EXCHANGE_FAILED);
        }

        // 신규 가입에 닉네임이 주어졌다면 Apple 코드를 교환하기 전에 검증한다.
        preflightSocialLogin(verifiedProfile, request.nickname());

        String appleRefreshToken;
        try {
            appleRefreshToken = oauthProviderClient.exchangeAppleCode(
                    request.authorizationCode(),
                    verifiedProfile.subject()
            );
        } catch (OAuthExchangeException ex) {
            log.warn("OAuth login failed provider=apple stage={} reason={} http_status={}",
                    ex.stage(), ex.reason(), ex.httpStatus());
            throw new ApiException(ErrorCode.OAUTH_EXCHANGE_FAILED);
        }

        SocialProfile profileWithToken = verifiedProfile.withProviderRefreshToken(appleRefreshToken);
        try {
            return loginVerifiedSocial(profileWithToken, request.nickname());
        } catch (SocialSignupRequiredException ex) {
            // Refresh token is safely stored in pending_social_signups until signup completes or expires.
            throw ex;
        } catch (RuntimeException ex) {
            revokeOrphanedAppleToken(appleRefreshToken);
            throw ex;
        }
    }

    private void revokeOrphanedAppleToken(String appleRefreshToken) {
        try {
            oauthProviderClient.revokeAppleToken(appleRefreshToken);
        } catch (ProviderRevokeException revokeEx) {
            log.warn("Failed to revoke orphaned Apple token after login persistence failure reason={} http_status={}",
                    revokeEx.reason(), revokeEx.httpStatus());
        }
    }

    @Scheduled(fixedDelay = 60_000)
    public void cleanupExpiredPendingSignups() {
        for (String expiredAppleToken : socialSignupRepository.deleteExpiredReturningAppleRefreshTokens()) {
            revokeOrphanedAppleToken(expiredAppleToken);
        }
    }

    private AuthDtos.TokenResponse loginVerifiedSocial(SocialProfile profile, String nickname) {
        try {
            return transactionTemplate.execute(status ->
                    issueNewSessionTokens(authenticateOrRegisterSocial(profile, nickname), nowUtc()));
        } catch (ApiException ex) {
            if (ex.errorCode() != ErrorCode.NICKNAME_REQUIRED) {
                throw ex;
            }
            String token = authCrypto.generateOpaqueToken();
            socialSignupRepository.save(authCrypto.tokenDigest(token), profile);
            throw new SocialSignupRequiredException(token);
        } catch (DataIntegrityViolationException ex) {
            return transactionTemplate.execute(status -> recoverSocialIntegrityConflict(profile, nickname));
        }
    }

    public AuthDtos.TokenResponse completeSocialSignup(AuthDtos.OAuthCompleteRequest request) {
        String digest = authCrypto.tokenDigest(request.signupToken());
        try {
            return transactionTemplate.execute(status -> {
                SocialProfile profile = consumeSignupToken(digest);
                String nickname = authCrypto.normalizeNickname(request.nickname()).value();
                return issueNewSessionTokens(authenticateOrRegisterSocial(profile, nickname), nowUtc());
            });
        } catch (DataIntegrityViolationException ex) {
            return transactionTemplate.execute(status ->
                    recoverSocialIntegrityConflict(consumeSignupToken(digest), request.nickname()));
        }
    }

    private SocialProfile consumeSignupToken(String digest) {
        return socialSignupRepository.deleteUnexpired(digest)
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_OR_EXPIRED_SIGNUP_TOKEN));
    }

    public void deleteAccount(String userId) {
        // Canonical lock order: ALWAYS lock users(id) FOR UPDATE BEFORE external revocations or child rows
        // so deleteAccount cannot deadlock with refresh/logout and never performs irreversible revocation
        // before acquiring exclusive ownership of the user row.
        transactionTemplate.executeWithoutResult(status -> {
            User lockedUser = userRepository.findForUpdateById(userId).orElse(null);
            if (lockedUser == null) {
                return;
            }
            List<SocialAccount> currentSocials = socialAccountRepository.findAllByUserId(userId);
            revokeRequiredExternalLinks(currentSocials);

            userRepository.delete(lockedUser);
            userRepository.flush();
        });
    }

    private void revokeRequiredExternalLinks(List<SocialAccount> socials) {
        Set<String> revokedAppleTokens = new HashSet<>();
        for (SocialAccount social : socials) {
            String rt = social.getProviderRefreshToken();
            if ("apple".equals(social.getProvider()) && rt != null && !rt.isBlank() && !revokedAppleTokens.contains(rt)) {
                try {
                    oauthProviderClient.revokeAppleToken(rt);
                } catch (ProviderRevokeException ex) {
                    throw mapRevokeFailure(ex);
                }
                revokedAppleTokens.add(rt);
            }
        }
        Set<String> unlinkedKakaoSubjects = new HashSet<>();
        for (SocialAccount social : socials) {
            String subject = social.getProviderSubject();
            if ("kakao".equals(social.getProvider()) && subject != null && !subject.isBlank()
                    && !unlinkedKakaoSubjects.contains(subject)) {
                try {
                    oauthProviderClient.unlinkKakaoUser(subject);
                } catch (ProviderRevokeException ex) {
                    throw mapRevokeFailure(ex);
                }
                unlinkedKakaoSubjects.add(subject);
            }
        }
    }

    private ApiException mapRevokeFailure(ProviderRevokeException ex) {
        if (ex.permanent()) {
            log.error("ops.provider_revoke_misconfigured provider={} reason={} http_status={}",
                    ex.provider(), ex.reason(), ex.httpStatus());
            return new ApiException(ErrorCode.PROVIDER_REVOKE_MISCONFIGURED);
        }
        log.warn("Provider revocation failed during account deletion provider={} reason={} http_status={}",
                ex.provider(), ex.reason(), ex.httpStatus());
        return new ApiException(ErrorCode.PROVIDER_REVOKE_FAILED);
    }

    private void preflightSocialLogin(SocialProfile profile, String requestedNickname) {
        Optional<SocialAccount> existingSocial = socialAccountRepository
                .findByProviderAndProviderSubject(profile.provider(), profile.subject());
        if (existingSocial.isPresent()) {
            User user = userRepository.findById(existingSocial.get().getUserId()).orElse(null);
            if (user == null || !user.isActive()) {
                throw new ApiException(ErrorCode.USER_UNAVAILABLE);
            }
            return;
        }

        String providerEmail = profile.email() != null ? authCrypto.normalizeEmail(profile.email()) : null;
        String trustedEmail = profile.emailVerified() ? providerEmail : null;
        if (trustedEmail != null) {
            Optional<User> existingByEmail = userRepository.findByEmail(trustedEmail);
            if (existingByEmail.isPresent()) {
                if (!existingByEmail.get().isActive()) {
                    throw new ApiException(ErrorCode.USER_UNAVAILABLE);
                }
                return;
            }
        }

        if (requestedNickname == null || requestedNickname.isBlank()) {
            return;
        }
        AuthCrypto.NormalizedNickname normalized = authCrypto.normalizeNickname(requestedNickname);
        if (userRepository.existsByNicknameKey(normalized.key())) {
            throw new ApiException(ErrorCode.NICKNAME_ALREADY_TAKEN);
        }
    }

    public AuthDtos.TokenResponse refresh(AuthDtos.RefreshRequest request) {
        String digest = authCrypto.tokenDigest(request.refreshToken());
        RefreshOutcome outcome = transactionTemplate.execute(status -> {
            RefreshSessionRepository.SessionLookup lookup = refreshSessionRepository
                    .findIdAndUserIdByTokenHash(digest)
                    .orElse(null);
            if (lookup == null) {
                return new RefreshOutcome.Rejected(ErrorCode.INVALID_REFRESH_TOKEN);
            }

            // Canonical lock order: lock users(id) FOR UPDATE BEFORE family advisory lock / refresh_sessions
            // so concurrent refresh rotation and deleteAccount(users -> CASCADE refresh_sessions) never deadlock.
            User user = userRepository.findForUpdateById(lookup.getUserId()).orElse(null);
            if (user == null) {
                return new RefreshOutcome.Rejected(ErrorCode.INVALID_REFRESH_TOKEN);
            }

            // Acquire family-scoped advisory lock BEFORE loading the RefreshSession entity into Hibernate's
            // 1st-level cache so concurrent rotation (R2->R3) and ancestor reuse revocation serialize strictly.
            String rootFamilyId = refreshSessionRepository.resolveRootFamilyId(lookup.getId())
                    .orElse(lookup.getId());
            refreshSessionRepository.lockFamily(rootFamilyId);

            RefreshSession session = refreshSessionRepository.findForUpdateByTokenHash(digest).orElse(null);
            if (session == null) {
                return new RefreshOutcome.Rejected(ErrorCode.INVALID_REFRESH_TOKEN);
            }

            OffsetDateTime now = nowUtc();
            if (session.getRevokedAt() != null) {
                if (session.getReplacedById() != null) {
                    Duration elapsed = Duration.between(session.getRevokedAt(), now);
                    if (elapsed.compareTo(Duration.ofSeconds(authProperties.getRefreshReuseGraceSeconds())) > 0) {
                        // Commit lineage revocation atomically inside this single transaction, then reject outside.
                        refreshFamilyRevoker.revokeEntireFamily(session.getId(), rootFamilyId, session.getUserId(), now);
                    }
                    // Within concurrent-refresh / mobile-retry grace window: reject without killing winner's session.
                }
                return new RefreshOutcome.Rejected(ErrorCode.INVALID_REFRESH_TOKEN);
            }

            OffsetDateTime effectiveAbs = session.effectiveAbsoluteExpiresAt(authProperties.getRefreshAbsoluteDays());
            if (!session.getExpiresAt().isAfter(now) || !effectiveAbs.isAfter(now)) {
                return new RefreshOutcome.Rejected(ErrorCode.INVALID_REFRESH_TOKEN);
            }

            if (!user.isActive()) {
                return new RefreshOutcome.Rejected(ErrorCode.USER_UNAVAILABLE);
            }

            String newRawRefresh = authCrypto.generateOpaqueToken();
            OffsetDateTime slidingExpires = now.plusDays(authProperties.getRefreshTokenDays());
            RefreshSession replacement = RefreshSession.rotateWithinFamily(
                    session,
                    rootFamilyId,
                    authCrypto.tokenDigest(newRawRefresh),
                    now,
                    slidingExpires,
                    authProperties.getRefreshAbsoluteDays()
            );
            refreshSessionRepository.saveAndFlush(replacement);
            session.revokeAndReplace(now, replacement.getId());

            JwtTokenProvider.IssuedAccessToken issued = jwtTokenProvider.issueAccessToken(user.getId());
            return new RefreshOutcome.Rotated(
                    AuthDtos.TokenResponse.bearer(issued.token(), newRawRefresh, issued.expiresInSeconds(), user)
            );
        });

        if (outcome instanceof RefreshOutcome.Rotated rotated) {
            return rotated.tokens();
        }
        if (outcome instanceof RefreshOutcome.Rejected rejected) {
            throw new ApiException(rejected.errorCode());
        }
        throw new ApiException(ErrorCode.INVALID_REFRESH_TOKEN);
    }

    public void logout(AuthDtos.RefreshRequest request) {
        String digest = authCrypto.tokenDigest(request.refreshToken());
        transactionTemplate.executeWithoutResult(status -> {
            RefreshSessionRepository.SessionLookup lookup = refreshSessionRepository
                    .findIdAndUserIdByTokenHash(digest)
                    .orElse(null);
            if (lookup == null) {
                return;
            }
            // Canonical lock order: lock users(id) FOR UPDATE before refresh_sessions.
            if (userRepository.findForUpdateById(lookup.getUserId()).isEmpty()) {
                return;
            }
            Optional<RefreshSession> found = refreshSessionRepository.findForUpdateByTokenHash(digest);
            found.ifPresent(session -> session.revoke(nowUtc()));
        });
    }

    private User authenticateOrRegisterSocial(SocialProfile profile, String requestedNickname) {
        Optional<SocialAccount> existingSocial = socialAccountRepository
                .findByProviderAndProviderSubject(profile.provider(), profile.subject());
        if (existingSocial.isPresent()) {
            SocialAccount social = existingSocial.get();
            User user = userRepository.findForUpdateById(social.getUserId()).orElse(null);
            if (user == null || !user.isActive()) {
                throw new ApiException(ErrorCode.USER_UNAVAILABLE);
            }
            if (profile.providerRefreshToken() != null && !profile.providerRefreshToken().isBlank()
                    && !profile.providerRefreshToken().equals(social.getProviderRefreshToken())) {
                social.setProviderRefreshToken(profile.providerRefreshToken());
                socialAccountRepository.saveAndFlush(social);
            }
            String safeDisplayName = truncateDisplayName(profile.displayName());
            if ((user.getDisplayName() == null || user.getDisplayName().isBlank()) && safeDisplayName != null) {
                user.setDisplayName(safeDisplayName);
                userRepository.saveAndFlush(user);
            }
            return user;
        }

        String providerEmail = profile.email() != null ? authCrypto.normalizeEmail(profile.email()) : null;
        String trustedEmail = profile.emailVerified() ? providerEmail : null;
        User user = trustedEmail != null ? userRepository.findForUpdateByEmail(trustedEmail).orElse(null) : null;

        if (user == null) {
            if (requestedNickname == null || requestedNickname.isBlank()) {
                throw new ApiException(ErrorCode.NICKNAME_REQUIRED);
            }
            AuthCrypto.NormalizedNickname normalized = authCrypto.normalizeNickname(requestedNickname);
            if (userRepository.existsByNicknameKey(normalized.key())) {
                Optional<SocialAccount> raceWinner = socialAccountRepository
                        .findByProviderAndProviderSubject(profile.provider(), profile.subject());
                if (raceWinner.isPresent()) {
                    User winner = userRepository.findForUpdateById(raceWinner.get().getUserId()).orElse(null);
                    if (winner == null || !winner.isActive()) {
                        throw new ApiException(ErrorCode.USER_UNAVAILABLE);
                    }
                    if (profile.providerRefreshToken() != null && !profile.providerRefreshToken().isBlank()) {
                        raceWinner.get().setProviderRefreshToken(profile.providerRefreshToken());
                        socialAccountRepository.saveAndFlush(raceWinner.get());
                    }
                    return winner;
                }
                throw new ApiException(ErrorCode.NICKNAME_ALREADY_TAKEN);
            }
            String safeDisplayName = truncateDisplayName(profile.displayName());
            user = User.createSocialUser(trustedEmail, normalized.value(), normalized.key(), safeDisplayName);
            userRepository.saveAndFlush(user);
        } else {
            if (!user.isActive()) {
                throw new ApiException(ErrorCode.USER_UNAVAILABLE);
            }
            // Pre-account takeover defense: if an attacker pre-registered an unverified email/password
            // account, scrub the unverified password and any pending tokens/sessions before linking.
            if (!user.isEmailVerified() && user.getPasswordHash() != null) {
                OffsetDateTime now = nowUtc();
                user.clearPasswordHash();
                emailVerificationRepository.invalidateUnusedByUserId(user.getId(), now);
                refreshSessionRepository.revokeActiveByUserId(user.getId(), now);
                log.warn("security.pre_account_takeover_mitigated user_id={} provider={}", user.getId(), profile.provider());
            }
            user.setEmailVerified(true);
            String safeDisplayName = truncateDisplayName(profile.displayName());
            if ((user.getDisplayName() == null || user.getDisplayName().isBlank()) && safeDisplayName != null) {
                user.setDisplayName(safeDisplayName);
            }
            userRepository.saveAndFlush(user);
        }

        socialAccountRepository.saveAndFlush(new SocialAccount(
                user.getId(),
                profile.provider(),
                profile.subject(),
                providerEmail,
                profile.providerRefreshToken()
        ));
        return user;
    }

    private AuthDtos.TokenResponse recoverSocialIntegrityConflict(SocialProfile profile, String requestedNickname) {
        // Resolve existing provider+subject FIRST so concurrent first-time social logins
        // authenticate the winning account instead of falsely throwing 409 nickname_already_taken.
        Optional<SocialAccount> existing = socialAccountRepository
                .findByProviderAndProviderSubject(profile.provider(), profile.subject());
        if (existing.isPresent()) {
            User user = userRepository.findForUpdateById(existing.get().getUserId()).orElse(null);
            if (user == null || !user.isActive()) {
                throw new ApiException(ErrorCode.USER_UNAVAILABLE);
            }
            if (profile.providerRefreshToken() != null && !profile.providerRefreshToken().isBlank()
                    && !profile.providerRefreshToken().equals(existing.get().getProviderRefreshToken())) {
                existing.get().setProviderRefreshToken(profile.providerRefreshToken());
                socialAccountRepository.saveAndFlush(existing.get());
            }
            return issueNewSessionTokens(user, nowUtc());
        }
        if (requestedNickname != null && !requestedNickname.isBlank()) {
            AuthCrypto.NormalizedNickname normalized = authCrypto.normalizeNickname(requestedNickname);
            if (userRepository.existsByNicknameKey(normalized.key())) {
                throw new ApiException(ErrorCode.NICKNAME_ALREADY_TAKEN);
            }
        }
        throw new ApiException(ErrorCode.SOCIAL_ACCOUNT_CONFLICT);
    }

    private AuthDtos.TokenResponse issueNewSessionTokens(User user, OffsetDateTime now) {
        if (!user.isActive()) {
            throw new ApiException(ErrorCode.USER_UNAVAILABLE);
        }
        JwtTokenProvider.IssuedAccessToken issued = jwtTokenProvider.issueAccessToken(user.getId());
        String rawRefresh = authCrypto.generateOpaqueToken();
        OffsetDateTime expiresAt = now.plusDays(authProperties.getRefreshTokenDays());
        OffsetDateTime absoluteExpiresAt = now.plusDays(authProperties.getRefreshAbsoluteDays());
        refreshSessionRepository.save(RefreshSession.startNewFamily(
                user.getId(),
                authCrypto.tokenDigest(rawRefresh),
                now,
                expiresAt,
                absoluteExpiresAt
        ));
        return AuthDtos.TokenResponse.bearer(issued.token(), rawRefresh, issued.expiresInSeconds(), user);
    }

    private void enforceAccountRateLimit(String bucket, String normalizedEmail) {
        String emailHash = authCrypto.tokenDigest(normalizedEmail).substring(0, 16);
        AuthRateLimiter.RateLimitDecision decision = authRateLimiter.check(bucket, emailHash);
        if (!decision.allowed()) {
            throw new ApiException(ErrorCode.RATE_LIMIT_EXCEEDED);
        }
    }

    private static String truncateDisplayName(String displayName) {
        if (displayName == null) {
            return null;
        }
        String trimmed = displayName.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.codePointCount(0, trimmed.length()) <= 100) {
            return trimmed;
        }
        int endIndex = trimmed.offsetByCodePoints(0, 100);
        return trimmed.substring(0, endIndex);
    }

    private OffsetDateTime nowUtc() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }
}
