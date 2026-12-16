package app.bottleuniverse.auth.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.OffsetDateTime;
import java.util.UUID;

@Entity
@Table(name = "refresh_sessions")
public class RefreshSession {

    @Id
    @Column(name = "id", length = 36, nullable = false)
    private String id;

    @Column(name = "user_id", length = 36, nullable = false)
    private String userId;

    // Nullable during expand phase for zero-downtime co-running/rollback with FastAPI.
    @Column(name = "family_id", length = 36)
    private String familyId;

    @Column(name = "token_hash", length = 64, nullable = false, unique = true)
    private String tokenHash;

    @Column(name = "expires_at", nullable = false)
    private OffsetDateTime expiresAt;

    // Nullable during expand phase for zero-downtime co-running/rollback with FastAPI.
    @Column(name = "absolute_expires_at")
    private OffsetDateTime absoluteExpiresAt;

    @Column(name = "revoked_at")
    private OffsetDateTime revokedAt;

    @Column(name = "replaced_by_id", length = 36)
    private String replacedById;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    protected RefreshSession() {
    }

    public static RefreshSession startNewFamily(
            String userId,
            String tokenHash,
            OffsetDateTime now,
            OffsetDateTime expiresAt,
            OffsetDateTime absoluteExpiresAt
    ) {
        RefreshSession s = new RefreshSession();
        s.id = UUID.randomUUID().toString();
        s.familyId = s.id;
        s.userId = userId;
        s.tokenHash = tokenHash;
        s.createdAt = now;
        s.expiresAt = expiresAt;
        s.absoluteExpiresAt = absoluteExpiresAt;
        return s;
    }

    public static RefreshSession rotateWithinFamily(
            RefreshSession previous,
            String resolvedFamilyId,
            String tokenHash,
            OffsetDateTime now,
            OffsetDateTime slidingExpiresAt,
            int absoluteDaysFallback
    ) {
        OffsetDateTime effectiveAbs = previous.effectiveAbsoluteExpiresAt(absoluteDaysFallback);
        RefreshSession next = new RefreshSession();
        next.id = UUID.randomUUID().toString();
        next.familyId = (resolvedFamilyId != null && !resolvedFamilyId.isBlank())
                ? resolvedFamilyId
                : previous.effectiveFamilyId();
        next.userId = previous.userId;
        next.tokenHash = tokenHash;
        next.createdAt = now;
        next.absoluteExpiresAt = effectiveAbs;
        next.expiresAt = slidingExpiresAt.isAfter(effectiveAbs) ? effectiveAbs : slidingExpiresAt;
        return next;
    }

    public String effectiveFamilyId() {
        return familyId != null ? familyId : id;
    }

    public OffsetDateTime effectiveAbsoluteExpiresAt(int absoluteDaysFallback) {
        return absoluteExpiresAt != null ? absoluteExpiresAt : createdAt.plusDays(absoluteDaysFallback);
    }

    public void revokeAndReplace(OffsetDateTime now, String replacementId) {
        this.revokedAt = now;
        this.replacedById = replacementId;
    }

    public void revoke(OffsetDateTime now) {
        if (this.revokedAt == null) {
            this.revokedAt = now;
        }
    }

    public String getId() {
        return id;
    }

    public String getUserId() {
        return userId;
    }

    public String getFamilyId() {
        return familyId;
    }

    public String getTokenHash() {
        return tokenHash;
    }

    public OffsetDateTime getExpiresAt() {
        return expiresAt;
    }

    public OffsetDateTime getAbsoluteExpiresAt() {
        return absoluteExpiresAt;
    }

    public OffsetDateTime getRevokedAt() {
        return revokedAt;
    }

    public String getReplacedById() {
        return replacedById;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }
}
