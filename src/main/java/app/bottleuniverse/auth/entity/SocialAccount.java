package app.bottleuniverse.auth.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

@Entity
@Table(name = "social_accounts")
public class SocialAccount {

    @Id
    @Column(name = "id", length = 36, nullable = false)
    private String id;

    @Column(name = "user_id", length = 36, nullable = false)
    private String userId;

    @Column(name = "provider", length = 20, nullable = false)
    private String provider;

    @Column(name = "provider_subject", length = 255, nullable = false)
    private String providerSubject;

    @Column(name = "email", length = 320)
    private String email;

    @Column(name = "provider_refresh_token", columnDefinition = "text")
    private String providerRefreshToken;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    protected SocialAccount() {
    }

    public SocialAccount(String userId, String provider, String providerSubject, String email) {
        this(userId, provider, providerSubject, email, null);
    }

    public SocialAccount(
            String userId,
            String provider,
            String providerSubject,
            String email,
            String providerRefreshToken
    ) {
        this.id = UUID.randomUUID().toString();
        this.userId = userId;
        this.provider = provider;
        this.providerSubject = providerSubject;
        this.email = email;
        this.providerRefreshToken = providerRefreshToken;
        this.createdAt = OffsetDateTime.now(ZoneOffset.UTC);
    }

    @PrePersist
    void prePersist() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        if (createdAt == null) {
            createdAt = OffsetDateTime.now(ZoneOffset.UTC);
        }
    }

    public String getId() {
        return id;
    }

    public String getUserId() {
        return userId;
    }

    public String getProvider() {
        return provider;
    }

    public String getProviderSubject() {
        return providerSubject;
    }

    public String getEmail() {
        return email;
    }

    public String getProviderRefreshToken() {
        return providerRefreshToken;
    }

    public void setProviderRefreshToken(String providerRefreshToken) {
        this.providerRefreshToken = providerRefreshToken;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }
}
