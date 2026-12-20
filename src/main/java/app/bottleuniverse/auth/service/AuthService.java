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
import app.bottleuniverse.auth.repository.ProviderRevokeOutboxRepository;
import app.bottleuniverse.auth.repository.RefreshSessionRepository;
import app.bottleuniverse.auth.repository.SocialAccountRepository;
import app.bottleuniverse.auth.repository.SocialSignupRepository;
import app.bottleuniverse.auth.repository.UserRepository;
import app.bottleuniverse.auth.security.AuthCrypto;
import app.bottleuniverse.auth.security.AuthRateLimiter;
import app.bottleuniverse.auth.security.JwtTokenProvider;
import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import jakarta.annotation.PreDestroy;
import jakarta.persistence.LockTimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * 이메일·Google/Kakao OAuth·JWT·Refresh Session Family 인증 핵심 서비스.
 *
 * <ul>
 *   <li>외부 I/O(SMTP, OAuth 코드 교환)는 DB 트랜잭션 경계 밖에서 실행</li>
 *   <li>동시 Refresh 경합은 {@code FOR UPDATE} + Grace Window(기본 5초)로 승자 토큰을 보호하고,
 *       Grace 이후 재사용만 커넥션 1개 분리 트랜잭션으로 패밀리 전체 폐기</li>
 *   <li>새 소셜 로그인에서 {@code (provider, provider_subject)}가 미연결이면 이메일 일치만으로 기존 계정에
 *       자동 연결하지 않고 {@code 409 account_exists_with_different_method}(기존 가입 수단 종류만 포함)를 반환</li>
 *   <li>로그인·재발송에 정규화 이메일 해시 단위 Redis Rate Limit 이중 적용</li>
 * </ul>
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    private static final int MAX_DELETE_LOCK_RETRIES = 5;

    private final UserRepository userRepository;
    private final SocialAccountRepository socialAccountRepository;
    private final SocialSignupRepository socialSignupRepository;
    private final ProviderRevokeOutboxRepository providerRevokeOutboxRepository;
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
    private final JdbcClient jdbcClient;
    private final Semaphore accountDeletionSemaphore;
    private final ExecutorService revokeExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public AuthService(
            UserRepository userRepository,
            SocialAccountRepository socialAccountRepository,
            SocialSignupRepository socialSignupRepository,
            ProviderRevokeOutboxRepository providerRevokeOutboxRepository,
            EmailVerificationRepository emailVerificationRepository,
            RefreshSessionRepository refreshSessionRepository,
            RefreshFamilyRevoker refreshFamilyRevoker,
            AuthCrypto authCrypto,
            JwtTokenProvider jwtTokenProvider,
            AuthProperties authProperties,
            AuthRateLimiter authRateLimiter,
            OAuthProviderClient oauthProviderClient,
            VerificationMailer verificationMailer,
            TransactionTemplate transactionTemplate,
            JdbcClient jdbcClient
    ) {
        this.userRepository = userRepository;
        this.socialAccountRepository = socialAccountRepository;
        this.socialSignupRepository = socialSignupRepository;
        this.providerRevokeOutboxRepository = providerRevokeOutboxRepository;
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
        this.jdbcClient = jdbcClient;
        this.accountDeletionSemaphore = new Semaphore(Math.max(1, authProperties.getAccountDeletion().getMaxConcurrent()));
    }

    @PreDestroy
    void shutdownRevokeExecutor() {
        revokeExecutor.shutdownNow();
    }

    private sealed interface RefreshOutcome permits RefreshOutcome.Rotated, RefreshOutcome.Rejected {
        record Rotated(AuthDtos.TokenResponse tokens) implements RefreshOutcome {}
        record Rejected(ErrorCode errorCode) implements RefreshOutcome {}
    }

    private sealed interface SocialLoginOutcome permits
            SocialLoginOutcome.Authenticated,
            SocialLoginOutcome.SignupRequired,
            SocialLoginOutcome.EmailConflict {
        record Authenticated(AuthDtos.TokenResponse tokens) implements SocialLoginOutcome {}
        record SignupRequired(String signupToken) implements SocialLoginOutcome {}
        record EmailConflict(List<String> existingProviders) implements SocialLoginOutcome {}
    }

    private record SocialIdentityKey(String provider, String subject) implements Comparable<SocialIdentityKey> {
        @Override
        public int compareTo(SocialIdentityKey other) {
            int byProvider = this.provider.compareTo(other.provider);
            return byProvider != 0 ? byProvider : this.subject.compareTo(other.subject);
        }
    }

    private enum DeletionAttemptOutcome {
        DONE,
        RETRY_LOCKS
    }

    public void signupEmail(AuthDtos.EmailSignupRequest request) {
        String normalizedEmail = authCrypto.normalizeEmail(request.email());
        AuthCrypto.NormalizedNickname nickname = authCrypto.normalizeNickname(request.nickname());
        String passwordHash = authCrypto.hashPassword(request.password());

        String rawToken = transactionTemplate.execute(status -> {
            if (userRepository.findByEmail(normalizedEmail).isPresent()) {
                throw new ApiException(ErrorCode.EMAIL_ALREADY_REGISTERED);
            }
            if (userRepository.existsByNicknameKey(nickname.key())) {
                throw new ApiException(ErrorCode.NICKNAME_ALREADY_TAKEN);
            }
            String userId = UUID.randomUUID().toString();
            OffsetDateTime now = nowUtc();
            boolean inserted = insertUserIfAbsent(
                    userId,
                    normalizedEmail,
                    passwordHash,
                    truncateDisplayName(request.displayName()),
                    nickname.value(),
                    nickname.key(),
                    false,
                    now
            );
            if (!inserted) {
                if (userRepository.existsByNicknameKey(nickname.key())) {
                    throw new ApiException(ErrorCode.NICKNAME_ALREADY_TAKEN);
                }
                throw new ApiException(ErrorCode.EMAIL_ALREADY_REGISTERED);
            }

            String token = authCrypto.generateOpaqueToken();
            OffsetDateTime expiresAt = now.plusHours(authProperties.getEmailVerificationHours());
            emailVerificationRepository.save(new EmailVerification(
                    userId,
                    authCrypto.tokenDigest(token),
                    expiresAt
            ));
            return token;
        });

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

        return loginVerifiedSocial(profile, request.nickname(), false);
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

        // 신규 가입에 닉네임이 주어졌다면 Apple 코드를 교환하기 전에 검증하고, 기존 계정 여부도 기록한다.
        boolean expectedExistingAccount = preflightSocialLogin(verifiedProfile, request.nickname());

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
            return loginVerifiedSocial(profileWithToken, request.nickname(), expectedExistingAccount);
        } catch (SocialSignupRequiredException ex) {
            // Refresh token is safely stored in pending_social_signups until signup completes or expires.
            throw ex;
        } catch (RuntimeException ex) {
            revokeOrphanedAppleToken(appleRefreshToken);
            throw ex;
        }
    }

    private void revokeOrphanedAppleToken(String appleRefreshToken) {
        if (appleRefreshToken == null || appleRefreshToken.isBlank()) {
            return;
        }
        try {
            oauthProviderClient.revokeAppleToken(appleRefreshToken);
        } catch (ProviderRevokeException revokeEx) {
            if (revokeEx.permanent()) {
                log.error("ops.provider_revoke_misconfigured context=orphaned_apple_login provider={} reason={} http_status={}",
                        revokeEx.provider(), revokeEx.reason(), revokeEx.httpStatus());
            } else {
                log.warn("Failed to revoke orphaned Apple token immediately; enqueuing to durable outbox reason={} http_status={}",
                        revokeEx.reason(), revokeEx.httpStatus());
            }
            try {
                providerRevokeOutboxRepository.enqueueAppleRevoke(appleRefreshToken);
            } catch (Exception enqueueEx) {
                log.error("ops.provider_revoke_outbox_enqueue_failed reason={}", enqueueEx.getClass().getSimpleName());
            }
        }
    }

    /**
     * 만료된 소셜 가입 대기 행을 배치 단위로 {@code provider_revoke_outbox}로 이관하고,
     * 기한이 도래한 Outbox 항목의 Apple 토큰을 폐기한다.
     * 실제 revoke가 성공한 경우에만 Outbox 행을 삭제하므로 프로세스 종료·일시 장애에도 토큰이 유실되지 않는다.
     */
    public int processPendingSignupAndRevokeOutbox() {
        int batchSize = Math.max(1, authProperties.getCleanup().getBatchSize());
        int leaseSeconds = Math.max(10, authProperties.getCleanup().getLeaseSeconds());

        transactionTemplate.executeWithoutResult(status -> socialSignupRepository.moveExpiredToOutbox(batchSize));

        List<ProviderRevokeOutboxRepository.OutboxEntry> claimed = transactionTemplate.execute(
                status -> providerRevokeOutboxRepository.claimDueBatch(batchSize, leaseSeconds));
        if (claimed == null || claimed.isEmpty()) {
            return 0;
        }

        int succeeded = 0;
        for (ProviderRevokeOutboxRepository.OutboxEntry entry : claimed) {
            try {
                oauthProviderClient.revokeAppleToken(entry.tokenValue());
                providerRevokeOutboxRepository.deleteById(entry.id());
                succeeded++;
            } catch (ProviderRevokeException ex) {
                if (ex.permanent()) {
                    log.error("ops.provider_revoke_outbox_misconfigured outbox_id={} provider={} attempts={} reason={} http_status={}",
                            entry.id(), ex.provider(), entry.attempts() + 1, ex.reason(), ex.httpStatus());
                    providerRevokeOutboxRepository.recordFailure(entry.id(), ex.reason(), 3600L);
                } else {
                    long backoffSeconds = Math.min(3600L, 30L * (1L << Math.min(entry.attempts(), 7)));
                    log.warn("Provider revoke outbox retry scheduled outbox_id={} provider={} attempts={} backoff_sec={} reason={} http_status={}",
                            entry.id(), ex.provider(), entry.attempts() + 1, backoffSeconds, ex.reason(), ex.httpStatus());
                    providerRevokeOutboxRepository.recordFailure(entry.id(), ex.reason(), backoffSeconds);
                }
            }
        }
        return succeeded;
    }

    private AuthDtos.TokenResponse loginVerifiedSocial(
            SocialProfile profile,
            String nickname,
            boolean expectedExistingAccount
    ) {
        // Canonical lock order across ALL social & account-deletion paths:
        // Level 1: sorted social_identity:(provider, subject) advisory lock
        // Level 2: users(id) FOR UPDATE
        // Level 3: refresh_family advisory lock
        // Level 4: child rows (pending_social_signups, social_accounts, refresh_sessions, outbox)
        SocialLoginOutcome outcome;
        try {
            outcome = transactionTemplate.execute(status -> {
                socialSignupRepository.lockSocialIdentity(profile.provider(), profile.subject());
                return authenticateOrRegisterSocial(profile, nickname, expectedExistingAccount);
            });
        } catch (DataIntegrityViolationException ex) {
            return transactionTemplate.execute(status -> {
                socialSignupRepository.lockSocialIdentity(profile.provider(), profile.subject());
                return recoverSocialIntegrityConflict(profile, nickname);
            });
        }
        if (outcome instanceof SocialLoginOutcome.SignupRequired(String signupToken)) {
            throw new SocialSignupRequiredException(signupToken);
        }
        if (outcome instanceof SocialLoginOutcome.Authenticated(AuthDtos.TokenResponse tokens)) {
            return tokens;
        }
        throw new ApiException(ErrorCode.OAUTH_EXCHANGE_FAILED);
    }

    public AuthDtos.TokenResponse completeSocialSignup(AuthDtos.OAuthCompleteRequest request) {
        String digest = authCrypto.tokenDigest(request.signupToken());
        SocialLoginOutcome outcome;
        try {
            outcome = transactionTemplate.execute(status -> {
                SocialProfile profile = lockAndConsumeSignupToken(digest);
                String nickname = authCrypto.normalizeNickname(request.nickname()).value();
                return executeCompleteWithConflictOutbox(
                        profile,
                        () -> authenticateOrRegisterSocial(profile, nickname, false)
                );
            });
        } catch (DataIntegrityViolationException ex) {
            outcome = transactionTemplate.execute(status -> {
                SocialProfile profile = lockAndConsumeSignupToken(digest);
                return executeCompleteWithConflictOutbox(
                        profile,
                        () -> new SocialLoginOutcome.Authenticated(recoverSocialIntegrityConflict(profile, request.nickname()))
                );
            });
        }
        if (outcome instanceof SocialLoginOutcome.Authenticated(AuthDtos.TokenResponse tokens)) {
            return tokens;
        }
        if (outcome instanceof SocialLoginOutcome.EmailConflict(List<String> existingProviders)) {
            throw new AccountExistsWithDifferentMethodException(existingProviders);
        }
        throw new ApiException(ErrorCode.NICKNAME_REQUIRED);
    }

    private SocialLoginOutcome executeCompleteWithConflictOutbox(
            SocialProfile profile,
            Supplier<SocialLoginOutcome> action
    ) {
        try {
            return action.get();
        } catch (AccountExistsWithDifferentMethodException conflict) {
            // Terminal email conflict: keep the consumed pending_social_signups row deleted and
            // atomically enqueue any Apple refresh token into provider_revoke_outbox in this transaction.
            if ("apple".equals(profile.provider())
                    && profile.providerRefreshToken() != null
                    && !profile.providerRefreshToken().isBlank()) {
                providerRevokeOutboxRepository.enqueueAppleRevoke(profile.providerRefreshToken());
            }
            return new SocialLoginOutcome.EmailConflict(conflict.existingProviders());
        }
    }

    private SocialProfile lockAndConsumeSignupToken(String digest) {
        SocialSignupRepository.PendingIdentity identity = socialSignupRepository
                .findPendingIdentityByTokenHash(digest)
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_OR_EXPIRED_SIGNUP_TOKEN));
        // Level 1: acquire social_identity advisory lock BEFORE touching pending_social_signups or users(id)
        // so completeSocialSignup, loginVerifiedSocial, and deleteAccount share the exact same lock order.
        socialSignupRepository.lockSocialIdentity(identity.provider(), identity.providerSubject());
        return consumeSignupToken(digest);
    }

    private SocialProfile consumeSignupToken(String digest) {
        return socialSignupRepository.deleteUnexpired(digest)
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_OR_EXPIRED_SIGNUP_TOKEN));
    }

    public void deleteAccount(String userId) {
        if (!accountDeletionSemaphore.tryAcquire()) {
            log.warn("account_deletion.concurrency_limit_reached user_id={} max_concurrent={}",
                    userId, authProperties.getAccountDeletion().getMaxConcurrent());
            throw new ApiException(ErrorCode.PROVIDER_REVOKE_FAILED);
        }
        try {
            Instant deadline = Instant.now().plusMillis(Math.max(100L, authProperties.getAccountDeletion().getBudgetMs()));
            int lockTimeoutMs = Math.max(100, authProperties.getAccountDeletion().getLockTimeoutMs());

            // Canonical lock order: ALWAYS acquire sorted social_identity advisory locks (Level 1)
            // BEFORE users(id) FOR UPDATE (Level 2), then re-verify the linked social accounts have not
            // grown since the pre-read. If a concurrent login linked a new social account in between,
            // end the transaction cleanly (releasing locks) and retry with the expanded sorted lock set.
            List<SocialIdentityKey> expectedIdentities = distinctSortedIdentities(
                    socialAccountRepository.findAllByUserId(userId));

            for (int attempt = 1; attempt <= MAX_DELETE_LOCK_RETRIES; attempt++) {
                final List<SocialIdentityKey> lockTargets = expectedIdentities;
                List<SocialIdentityKey> nextIdentities = new ArrayList<>();
                DeletionAttemptOutcome outcome;
                try {
                    outcome = transactionTemplate.execute(status -> {
                        jdbcClient.sql("SET LOCAL lock_timeout = '" + lockTimeoutMs + "ms'").update();

                        for (SocialIdentityKey identity : lockTargets) {
                            socialSignupRepository.lockSocialIdentity(identity.provider(), identity.subject());
                        }

                        User lockedUser = userRepository.findForUpdateById(userId).orElse(null);
                        if (lockedUser == null) {
                            return DeletionAttemptOutcome.DONE;
                        }

                        List<SocialAccount> currentSocials = socialAccountRepository.findAllByUserId(userId).stream()
                                .sorted(Comparator.comparing(SocialAccount::getProvider)
                                        .thenComparing(SocialAccount::getProviderSubject))
                                .toList();
                        List<SocialIdentityKey> actualIdentities = distinctSortedIdentities(currentSocials);
                        if (!new HashSet<>(lockTargets).containsAll(actualIdentities)) {
                            nextIdentities.addAll(actualIdentities);
                            return DeletionAttemptOutcome.RETRY_LOCKS;
                        }

                        List<String> pendingAppleTokens = new ArrayList<>();
                        for (SocialIdentityKey identity : actualIdentities) {
                            pendingAppleTokens.addAll(socialSignupRepository.deleteByProviderAndSubjectReturningAppleTokens(
                                    identity.provider(), identity.subject()));
                        }

                        Set<String> revokedAppleTokens = revokeRequiredExternalLinks(userId, currentSocials, deadline);
                        for (String pendingAppleToken : pendingAppleTokens) {
                            if (!revokedAppleTokens.contains(pendingAppleToken)) {
                                providerRevokeOutboxRepository.enqueueAppleRevoke(pendingAppleToken);
                            }
                        }

                        userRepository.delete(lockedUser);
                        userRepository.flush();
                        return DeletionAttemptOutcome.DONE;
                    });
                } catch (RuntimeException ex) {
                    if (isLockTimeoutException(ex)) {
                        log.error("ops.account_deletion_failed user_id={} failed_provider=database reason=lock_timeout http_status=null permanent=false apple_revoked=0/0 kakao_unlinked=0/0",
                                userId);
                        throw new ApiException(ErrorCode.PROVIDER_REVOKE_FAILED);
                    }
                    throw ex;
                }

                if (outcome == DeletionAttemptOutcome.DONE) {
                    return;
                }
                expectedIdentities = nextIdentities;
            }

            log.error("ops.account_deletion_failed user_id={} failed_provider=database reason=concurrent_social_link_change http_status=null permanent=false apple_revoked=0/0 kakao_unlinked=0/0",
                    userId);
            throw new ApiException(ErrorCode.PROVIDER_REVOKE_FAILED);
        } finally {
            accountDeletionSemaphore.release();
        }
    }

    private static List<SocialIdentityKey> distinctSortedIdentities(List<SocialAccount> socials) {
        TreeSet<SocialIdentityKey> sorted = new TreeSet<>();
        for (SocialAccount social : socials) {
            sorted.add(new SocialIdentityKey(social.getProvider(), social.getProviderSubject()));
        }
        return List.copyOf(sorted);
    }

    private Set<String> revokeRequiredExternalLinks(String userId, List<SocialAccount> socials, Instant deadline) {
        Set<String> appleTokens = new LinkedHashSet<>();
        Set<String> kakaoSubjects = new LinkedHashSet<>();
        for (SocialAccount social : socials) {
            if ("apple".equals(social.getProvider())
                    && social.getProviderRefreshToken() != null
                    && !social.getProviderRefreshToken().isBlank()) {
                appleTokens.add(social.getProviderRefreshToken());
            }
            if ("kakao".equals(social.getProvider())
                    && social.getProviderSubject() != null
                    && !social.getProviderSubject().isBlank()) {
                kakaoSubjects.add(social.getProviderSubject());
            }
        }

        int appleTotal = appleTokens.size();
        int kakaoTotal = kakaoSubjects.size();
        int appleRevoked = 0;
        int kakaoUnlinked = 0;

        for (String rt : appleTokens) {
            try {
                runWithBudget("apple", deadline, () -> oauthProviderClient.revokeAppleToken(rt));
                appleRevoked++;
            } catch (ProviderRevokeException ex) {
                throw handleDeletionRevokeFailure(userId, ex, appleRevoked, appleTotal, kakaoUnlinked, kakaoTotal);
            }
        }
        for (String subject : kakaoSubjects) {
            try {
                runWithBudget("kakao", deadline, () -> oauthProviderClient.unlinkKakaoUser(subject));
                kakaoUnlinked++;
            } catch (ProviderRevokeException ex) {
                throw handleDeletionRevokeFailure(userId, ex, appleRevoked, appleTotal, kakaoUnlinked, kakaoTotal);
            }
        }
        return appleTokens;
    }

    private void runWithBudget(String provider, Instant deadline, Runnable task) {
        long remainingMs = Duration.between(Instant.now(), deadline).toMillis();
        if (remainingMs <= 0) {
            throw new ProviderRevokeException("Account deletion time budget exceeded", provider, "budget_exceeded", null, false);
        }
        Future<?> future = revokeExecutor.submit(task);
        try {
            future.get(remainingMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            future.cancel(true);
            throw new ProviderRevokeException("Account deletion time budget exceeded", provider, "budget_exceeded", null, false);
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof ProviderRevokeException revokeEx) {
                throw revokeEx;
            }
            if (ex.getCause() instanceof RuntimeException runtimeEx) {
                throw runtimeEx;
            }
            throw new ProviderRevokeException("Unexpected provider revocation failure", provider, "unexpected_error", null, false);
        } catch (InterruptedException ex) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new ProviderRevokeException("Account deletion interrupted", provider, "interrupted", null, false);
        }
    }

    private ApiException handleDeletionRevokeFailure(
            String userId,
            ProviderRevokeException ex,
            int appleRevoked,
            int appleTotal,
            int kakaoUnlinked,
            int kakaoTotal
    ) {
        log.error("ops.account_deletion_failed user_id={} failed_provider={} reason={} http_status={} permanent={} apple_revoked={}/{} kakao_unlinked={}/{}",
                userId, ex.provider(), ex.reason(), ex.httpStatus(), ex.permanent(),
                appleRevoked, appleTotal, kakaoUnlinked, kakaoTotal);
        if (ex.permanent()) {
            log.error("ops.provider_revoke_misconfigured user_id={} provider={} reason={} http_status={}",
                    userId, ex.provider(), ex.reason(), ex.httpStatus());
            return new ApiException(ErrorCode.PROVIDER_REVOKE_MISCONFIGURED);
        }
        return new ApiException(ErrorCode.PROVIDER_REVOKE_FAILED);
    }

    private static boolean isLockTimeoutException(Throwable ex) {
        Throwable cursor = ex;
        while (cursor != null) {
            if (cursor instanceof LockTimeoutException
                    || cursor instanceof PessimisticLockingFailureException
                    || cursor instanceof QueryTimeoutException) {
                return true;
            }
            if (cursor instanceof SQLException sqlEx && "55P03".equals(sqlEx.getSQLState())) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private boolean preflightSocialLogin(SocialProfile profile, String requestedNickname) {
        int lockTimeoutMs = Math.max(100, authProperties.getAccountDeletion().getLockTimeoutMs());
        try {
            Boolean existing = transactionTemplate.execute(status -> {
                jdbcClient.sql("SET LOCAL lock_timeout = '" + lockTimeoutMs + "ms'").update();

                Optional<SocialAccount> existingSocial = socialAccountRepository
                        .findByProviderAndProviderSubject(profile.provider(), profile.subject());
                if (existingSocial.isPresent()) {
                    User user = userRepository.findForUpdateById(existingSocial.get().getUserId()).orElse(null);
                    if (user == null || !user.isActive()) {
                        throw new ApiException(ErrorCode.USER_UNAVAILABLE);
                    }
                    return true;
                }

                String providerEmail = profile.email() != null ? authCrypto.normalizeEmail(profile.email()) : null;
                String trustedEmail = profile.emailVerified() ? providerEmail : null;
                String reclaimableNicknameKey = null;
                if (trustedEmail != null) {
                    // Wait for any in-flight account deletion (bounded by lock_timeout) so a user re-registering
                    // right as deletion commits does not receive a spurious 409 before Apple code exchange.
                    Optional<User> existingByEmail = userRepository.findForUpdateByEmail(trustedEmail);
                    if (existingByEmail.isPresent()) {
                        if (!isReclaimableUnverifiedEmailAccount(existingByEmail.get())) {
                            throw new AccountExistsWithDifferentMethodException(resolveExistingAuthMethods(existingByEmail.get()));
                        }
                        reclaimableNicknameKey = existingByEmail.get().getNicknameKey();
                    }
                }

                if (requestedNickname == null || requestedNickname.isBlank()) {
                    return false;
                }
                AuthCrypto.NormalizedNickname normalized = authCrypto.normalizeNickname(requestedNickname);
                if (!normalized.key().equals(reclaimableNicknameKey)
                        && userRepository.existsByNicknameKey(normalized.key())) {
                    throw new ApiException(ErrorCode.NICKNAME_ALREADY_TAKEN);
                }
                return false;
            });
            return Boolean.TRUE.equals(existing);
        } catch (RuntimeException ex) {
            if (isLockTimeoutException(ex)) {
                // Never synthesize 409 on lock_timeout: the locked row may belong to this exact (provider, subject)
                // or to an account currently completing deletion. Return retryable 503 without burning Apple's code.
                log.warn("Preflight social login lock_timeout provider={}", profile.provider());
                throw new ApiException(ErrorCode.AUTH_TEMPORARILY_UNAVAILABLE);
            }
            throw ex;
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

    private SocialLoginOutcome authenticateOrRegisterSocial(
            SocialProfile profile,
            String requestedNickname,
            boolean expectedExistingAccount
    ) {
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
            return new SocialLoginOutcome.Authenticated(issueNewSessionTokens(user, nowUtc()));
        }

        String providerEmail = profile.email() != null ? authCrypto.normalizeEmail(profile.email()) : null;
        String trustedEmail = profile.emailVerified() ? providerEmail : null;
        User existingByEmail = trustedEmail != null ? userRepository.findForUpdateByEmail(trustedEmail).orElse(null) : null;
        boolean reclaimableUnverified = false;
        if (existingByEmail != null) {
            if (isReclaimableUnverifiedEmailAccount(existingByEmail)) {
                reclaimableUnverified = true;
            } else {
                // Never auto-link a new (provider, subject) solely by matching email, even when the provider asserts
                // email_verified=true. Return 409 with existing provider types only (no PII).
                throw new AccountExistsWithDifferentMethodException(resolveExistingAuthMethods(existingByEmail));
            }
        }

        if (expectedExistingAccount) {
            // Existing account vanished (e.g. concurrently deleted during Apple code exchange).
            // Refuse to silently convert this login into a pending signup so the Apple token is revoked/outboxed.
            throw new ApiException(ErrorCode.USER_UNAVAILABLE);
        }
        if (requestedNickname == null || requestedNickname.isBlank()) {
            String token = authCrypto.generateOpaqueToken();
            socialSignupRepository.save(authCrypto.tokenDigest(token), profile);
            return new SocialLoginOutcome.SignupRequired(token);
        }
        AuthCrypto.NormalizedNickname normalized = authCrypto.normalizeNickname(requestedNickname);
        if (reclaimableUnverified) {
            // Release email AND nickname reservation BEFORE nickname uniqueness check so the legitimate
            // owner can register with the exact same nickname. If a third party owns the nickname,
            // throwing NICKNAME_ALREADY_TAKEN rolls back this transaction cleanly.
            releaseUnverifiedEmailReservation(existingByEmail, profile.provider());
        }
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
                return new SocialLoginOutcome.Authenticated(issueNewSessionTokens(winner, nowUtc()));
            }
            throw new ApiException(ErrorCode.NICKNAME_ALREADY_TAKEN);
        }

        String safeDisplayName = truncateDisplayName(profile.displayName());
        String newUserId = insertSocialUserResolvingConflicts(
                profile,
                trustedEmail,
                normalized,
                safeDisplayName
        );
        if (newUserId == null) {
            // Another request with the same (provider, subject) won the race and created the user.
            SocialAccount winnerSocial = socialAccountRepository
                    .findByProviderAndProviderSubject(profile.provider(), profile.subject())
                    .orElseThrow(() -> new ApiException(ErrorCode.SOCIAL_ACCOUNT_CONFLICT));
            User winner = userRepository.findForUpdateById(winnerSocial.getUserId()).orElse(null);
            if (winner == null || !winner.isActive()) {
                throw new ApiException(ErrorCode.USER_UNAVAILABLE);
            }
            return new SocialLoginOutcome.Authenticated(issueNewSessionTokens(winner, nowUtc()));
        }

        boolean socialInserted = insertSocialAccountIfAbsent(
                newUserId,
                profile.provider(),
                profile.subject(),
                providerEmail,
                profile.providerRefreshToken(),
                nowUtc()
        );
        if (!socialInserted) {
            throw new ApiException(ErrorCode.SOCIAL_ACCOUNT_CONFLICT);
        }
        User createdUser = userRepository.findById(newUserId)
                .orElseThrow(() -> new ApiException(ErrorCode.SOCIAL_ACCOUNT_CONFLICT));
        return new SocialLoginOutcome.Authenticated(issueNewSessionTokens(createdUser, nowUtc()));
    }

    /**
     * {@code INSERT ... ON CONFLICT DO NOTHING}로 사용자 행을 생성해 동시 가입 경합 시
     * PostgreSQL unique 예외 및 Hibernate {@code SqlExceptionHelper} 로그(이메일 PII 포함)를 원천 차단한다.
     *
     * @return 새로 생성된 {@code user_id}, 또는 동일 {@code (provider, subject)}가 이미 승리한 경우 {@code null}
     */
    private String insertSocialUserResolvingConflicts(
            SocialProfile profile,
            String trustedEmail,
            AuthCrypto.NormalizedNickname normalizedNickname,
            String safeDisplayName
    ) {
        for (int attempt = 0; attempt < 2; attempt++) {
            String candidateId = UUID.randomUUID().toString();
            OffsetDateTime now = nowUtc();
            boolean inserted = insertUserIfAbsent(
                    candidateId,
                    trustedEmail,
                    null,
                    safeDisplayName,
                    normalizedNickname.value(),
                    normalizedNickname.key(),
                    trustedEmail != null,
                    now
            );
            if (inserted) {
                return candidateId;
            }

            if (socialAccountRepository.findByProviderAndProviderSubject(profile.provider(), profile.subject()).isPresent()) {
                return null;
            }
            if (trustedEmail != null) {
                Optional<User> conflictingByEmail = userRepository.findForUpdateByEmail(trustedEmail);
                if (conflictingByEmail.isPresent()) {
                    if (attempt == 0 && isReclaimableUnverifiedEmailAccount(conflictingByEmail.get())) {
                        releaseUnverifiedEmailReservation(conflictingByEmail.get(), profile.provider());
                        continue;
                    }
                    throw new AccountExistsWithDifferentMethodException(resolveExistingAuthMethods(conflictingByEmail.get()));
                }
            }
            if (userRepository.existsByNicknameKey(normalizedNickname.key())) {
                throw new ApiException(ErrorCode.NICKNAME_ALREADY_TAKEN);
            }
            throw new ApiException(ErrorCode.SOCIAL_ACCOUNT_CONFLICT);
        }
        throw new ApiException(ErrorCode.SOCIAL_ACCOUNT_CONFLICT);
    }

    private boolean insertUserIfAbsent(
            String id,
            String email,
            String passwordHash,
            String displayName,
            String nickname,
            String nicknameKey,
            boolean emailVerified,
            OffsetDateTime now
    ) {
        return jdbcClient.sql("""
                INSERT INTO users
                    (id, email, password_hash, display_name, nickname, nickname_key,
                     is_email_verified, is_active, created_at, updated_at)
                VALUES
                    (:id, :email, :passwordHash, :displayName, :nickname, :nicknameKey,
                     :emailVerified, true, :createdAt, :updatedAt)
                ON CONFLICT DO NOTHING
                RETURNING id
                """)
                .param("id", id)
                .param("email", email)
                .param("passwordHash", passwordHash)
                .param("displayName", displayName)
                .param("nickname", nickname)
                .param("nicknameKey", nicknameKey)
                .param("emailVerified", emailVerified)
                .param("createdAt", now)
                .param("updatedAt", now)
                .query(String.class)
                .optional()
                .isPresent();
    }

    private boolean insertSocialAccountIfAbsent(
            String userId,
            String provider,
            String providerSubject,
            String providerEmail,
            String providerRefreshToken,
            OffsetDateTime now
    ) {
        return jdbcClient.sql("""
                INSERT INTO social_accounts
                    (id, user_id, provider, provider_subject, email, provider_refresh_token, created_at)
                VALUES
                    (:id, :userId, :provider, :providerSubject, :email, :refreshToken, :createdAt)
                ON CONFLICT (provider, provider_subject) DO NOTHING
                RETURNING id
                """)
                .param("id", UUID.randomUUID().toString())
                .param("userId", userId)
                .param("provider", provider)
                .param("providerSubject", providerSubject)
                .param("email", providerEmail)
                .param("refreshToken", providerRefreshToken)
                .param("createdAt", now)
                .query(String.class)
                .optional()
                .isPresent();
    }

    private boolean isReclaimableUnverifiedEmailAccount(User existingUser) {
        return !existingUser.isEmailVerified()
                && socialAccountRepository.findAllByUserId(existingUser.getId()).isEmpty();
    }

    private void releaseUnverifiedEmailReservation(User existingUser, String provider) {
        OffsetDateTime now = nowUtc();
        emailVerificationRepository.invalidateUnusedByUserId(existingUser.getId(), now);
        refreshSessionRepository.revokeActiveByUserId(existingUser.getId(), now);
        // Tombstone nickname/nickname_key uses leading '~' (disallowed in user nicknames) + 19 hex chars of SHA-256(id)
        // so it satisfies VARCHAR(20) NOT NULL UNIQUE while immediately freeing the original nickname for reuse.
        String tombstoneNickname = "~" + authCrypto.tokenDigest(existingUser.getId()).substring(0, 19);
        jdbcClient.sql("""
                UPDATE users
                SET email = NULL,
                    password_hash = NULL,
                    nickname = :tombstone,
                    nickname_key = :tombstone,
                    is_active = false,
                    updated_at = :now
                WHERE id = :id
                """)
                .param("tombstone", tombstoneNickname)
                .param("now", now)
                .param("id", existingUser.getId())
                .update();
        log.info("security.unverified_email_reservation_released reclaimed_user_id={} provider={}",
                existingUser.getId(), provider);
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
        String providerEmail = profile.email() != null ? authCrypto.normalizeEmail(profile.email()) : null;
        String trustedEmail = profile.emailVerified() ? providerEmail : null;
        if (trustedEmail != null) {
            Optional<User> existingByEmail = userRepository.findForUpdateByEmail(trustedEmail);
            if (existingByEmail.isPresent()) {
                throw new AccountExistsWithDifferentMethodException(resolveExistingAuthMethods(existingByEmail.get()));
            }
        }
        if (requestedNickname != null && !requestedNickname.isBlank()) {
            AuthCrypto.NormalizedNickname normalized = authCrypto.normalizeNickname(requestedNickname);
            if (userRepository.existsByNicknameKey(normalized.key())) {
                throw new ApiException(ErrorCode.NICKNAME_ALREADY_TAKEN);
            }
        }
        throw new ApiException(ErrorCode.SOCIAL_ACCOUNT_CONFLICT);
    }

    private List<String> resolveExistingAuthMethods(User existingUser) {
        TreeSet<String> methods = new TreeSet<>();
        if (existingUser.getPasswordHash() != null && !existingUser.getPasswordHash().isBlank()) {
            methods.add("email");
        }
        for (SocialAccount social : socialAccountRepository.findAllByUserId(existingUser.getId())) {
            if (social.getProvider() != null && !social.getProvider().isBlank()) {
                methods.add(social.getProvider());
            }
        }
        return List.copyOf(methods);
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
