package app.bottleuniverse.auth.service;

import app.bottleuniverse.auth.config.AuthProperties;
import app.bottleuniverse.auth.dto.AuthDtos;
import app.bottleuniverse.auth.entity.EmailVerification;
import app.bottleuniverse.auth.entity.RefreshSession;
import app.bottleuniverse.auth.entity.SocialAccount;
import app.bottleuniverse.auth.entity.User;
import app.bottleuniverse.auth.external.OAuthExchangeException;
import app.bottleuniverse.auth.external.OAuthProviderClient;
import app.bottleuniverse.auth.external.SocialProfile;
import app.bottleuniverse.auth.external.VerificationMailer;
import app.bottleuniverse.auth.repository.EmailVerificationRepository;
import app.bottleuniverse.auth.repository.RefreshSessionRepository;
import app.bottleuniverse.auth.repository.SocialAccountRepository;
import app.bottleuniverse.auth.repository.UserRepository;
import app.bottleuniverse.auth.security.AuthCrypto;
import app.bottleuniverse.auth.security.JwtTokenProvider;
import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

/**
 * 이메일·Google/Kakao OAuth·JWT·Refresh Session Family 인증 핵심 서비스.
 *
 * <p>외부 I/O(SMTP 메일 발송, OAuth 코드 교환)는 DB 트랜잭션 경계 밖에서 실행하여
 * 커넥션 풀 점유를 방지한다.
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private final UserRepository userRepository;
    private final SocialAccountRepository socialAccountRepository;
    private final EmailVerificationRepository emailVerificationRepository;
    private final RefreshSessionRepository refreshSessionRepository;
    private final RefreshFamilyRevoker refreshFamilyRevoker;
    private final AuthCrypto authCrypto;
    private final JwtTokenProvider jwtTokenProvider;
    private final AuthProperties authProperties;
    private final OAuthProviderClient oauthProviderClient;
    private final VerificationMailer verificationMailer;
    private final TransactionTemplate transactionTemplate;

    public AuthService(
            UserRepository userRepository,
            SocialAccountRepository socialAccountRepository,
            EmailVerificationRepository emailVerificationRepository,
            RefreshSessionRepository refreshSessionRepository,
            RefreshFamilyRevoker refreshFamilyRevoker,
            AuthCrypto authCrypto,
            JwtTokenProvider jwtTokenProvider,
            AuthProperties authProperties,
            OAuthProviderClient oauthProviderClient,
            VerificationMailer verificationMailer,
            TransactionTemplate transactionTemplate
    ) {
        this.userRepository = userRepository;
        this.socialAccountRepository = socialAccountRepository;
        this.emailVerificationRepository = emailVerificationRepository;
        this.refreshSessionRepository = refreshSessionRepository;
        this.refreshFamilyRevoker = refreshFamilyRevoker;
        this.authCrypto = authCrypto;
        this.jwtTokenProvider = jwtTokenProvider;
        this.authProperties = authProperties;
        this.oauthProviderClient = oauthProviderClient;
        this.verificationMailer = verificationMailer;
        this.transactionTemplate = transactionTemplate;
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
        String rawToken = transactionTemplate.execute(status -> {
            User user = userRepository.findByEmail(normalizedEmail).orElse(null);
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
            EmailVerification record = emailVerificationRepository.findForUpdateByTokenHash(digest)
                    .orElseThrow(() -> new ApiException(ErrorCode.INVALID_OR_EXPIRED_VERIFICATION_TOKEN));

            OffsetDateTime now = nowUtc();
            if (record.getUsedAt() != null || !record.getExpiresAt().isAfter(now)) {
                throw new ApiException(ErrorCode.INVALID_OR_EXPIRED_VERIFICATION_TOKEN);
            }
            User user = userRepository.findById(record.getUserId()).orElse(null);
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
        User user = userRepository.findByEmail(normalizedEmail).orElse(null);

        // Always execute Argon2id verification (with dummy hash if absent) to prevent timing enumeration.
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

        try {
            return transactionTemplate.execute(status -> {
                User user = authenticateOrRegisterSocial(profile, request.nickname());
                return issueNewSessionTokens(user, nowUtc());
            });
        } catch (DataIntegrityViolationException ex) {
            return recoverSocialIntegrityConflict(profile, request.nickname());
        }
    }

    public AuthDtos.TokenResponse refresh(AuthDtos.RefreshRequest request) {
        String digest = authCrypto.tokenDigest(request.refreshToken());
        return transactionTemplate.execute(status -> {
            RefreshSession session = refreshSessionRepository.findForUpdateByTokenHash(digest)
                    .orElseThrow(() -> new ApiException(ErrorCode.INVALID_REFRESH_TOKEN));

            OffsetDateTime now = nowUtc();
            if (session.getRevokedAt() != null) {
                if (session.getReplacedById() != null) {
                    // Reuse of an already-rotated refresh token indicates potential theft:
                    // revoke the entire session family in an independent transaction so rollback never undoes it.
                    refreshFamilyRevoker.revokeEntireFamily(session.getFamilyId(), session.getUserId(), now);
                }
                throw new ApiException(ErrorCode.INVALID_REFRESH_TOKEN);
            }

            if (!session.getExpiresAt().isAfter(now) || !session.getAbsoluteExpiresAt().isAfter(now)) {
                throw new ApiException(ErrorCode.INVALID_REFRESH_TOKEN);
            }

            User user = userRepository.findById(session.getUserId()).orElse(null);
            if (user == null || !user.isActive()) {
                throw new ApiException(ErrorCode.USER_UNAVAILABLE);
            }

            String newRawRefresh = authCrypto.generateOpaqueToken();
            OffsetDateTime slidingExpires = now.plusDays(authProperties.getRefreshTokenDays());
            RefreshSession replacement = RefreshSession.rotateWithinFamily(
                    session,
                    authCrypto.tokenDigest(newRawRefresh),
                    now,
                    slidingExpires
            );
            refreshSessionRepository.saveAndFlush(replacement);
            session.revokeAndReplace(now, replacement.getId());

            JwtTokenProvider.IssuedAccessToken issued = jwtTokenProvider.issueAccessToken(user.getId());
            return AuthDtos.TokenResponse.bearer(issued.token(), newRawRefresh, issued.expiresInSeconds(), user);
        });
    }

    public void logout(AuthDtos.RefreshRequest request) {
        String digest = authCrypto.tokenDigest(request.refreshToken());
        transactionTemplate.executeWithoutResult(status -> {
            Optional<RefreshSession> found = refreshSessionRepository.findForUpdateByTokenHash(digest);
            found.ifPresent(session -> session.revoke(nowUtc()));
        });
    }

    private User authenticateOrRegisterSocial(SocialProfile profile, String requestedNickname) {
        Optional<SocialAccount> existingSocial = socialAccountRepository
                .findByProviderAndProviderSubject(profile.provider(), profile.subject());
        if (existingSocial.isPresent()) {
            User user = userRepository.findById(existingSocial.get().getUserId()).orElse(null);
            if (user == null || !user.isActive()) {
                throw new ApiException(ErrorCode.USER_UNAVAILABLE);
            }
            return user;
        }

        String providerEmail = profile.email() != null ? authCrypto.normalizeEmail(profile.email()) : null;
        String trustedEmail = profile.emailVerified() ? providerEmail : null;
        User user = trustedEmail != null ? userRepository.findByEmail(trustedEmail).orElse(null) : null;

        if (user == null) {
            if (requestedNickname == null || requestedNickname.isBlank()) {
                throw new ApiException(ErrorCode.NICKNAME_REQUIRED);
            }
            AuthCrypto.NormalizedNickname normalized = authCrypto.normalizeNickname(requestedNickname);
            if (userRepository.existsByNicknameKey(normalized.key())) {
                throw new ApiException(ErrorCode.NICKNAME_ALREADY_TAKEN);
            }
            user = User.createSocialUser(trustedEmail, normalized.value(), normalized.key(), profile.displayName());
            userRepository.saveAndFlush(user);
        } else {
            if (!user.isActive()) {
                throw new ApiException(ErrorCode.USER_UNAVAILABLE);
            }
            user.setEmailVerified(true);
            if ((user.getDisplayName() == null || user.getDisplayName().isBlank()) && profile.displayName() != null) {
                user.setDisplayName(profile.displayName());
            }
            userRepository.saveAndFlush(user);
        }

        socialAccountRepository.saveAndFlush(new SocialAccount(
                user.getId(),
                profile.provider(),
                profile.subject(),
                providerEmail
        ));
        return user;
    }

    private AuthDtos.TokenResponse recoverSocialIntegrityConflict(SocialProfile profile, String requestedNickname) {
        if (requestedNickname != null && !requestedNickname.isBlank()) {
            AuthCrypto.NormalizedNickname normalized = authCrypto.normalizeNickname(requestedNickname);
            if (userRepository.existsByNicknameKey(normalized.key())) {
                throw new ApiException(ErrorCode.NICKNAME_ALREADY_TAKEN);
            }
        }
        return transactionTemplate.execute(status -> {
            SocialAccount existing = socialAccountRepository
                    .findByProviderAndProviderSubject(profile.provider(), profile.subject())
                    .orElseThrow(() -> new ApiException(ErrorCode.SOCIAL_ACCOUNT_CONFLICT));
            User user = userRepository.findById(existing.getUserId()).orElse(null);
            if (user == null || !user.isActive()) {
                throw new ApiException(ErrorCode.USER_UNAVAILABLE);
            }
            return issueNewSessionTokens(user, nowUtc());
        });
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

    private OffsetDateTime nowUtc() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }
}
