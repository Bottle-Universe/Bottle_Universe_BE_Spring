package app.bottleuniverse.auth.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

@Entity
@Table(name = "users")
public class User {

    @Id
    @Column(name = "id", length = 36, nullable = false)
    private String id;

    @Column(name = "email", length = 320, unique = true)
    private String email;

    @Column(name = "password_hash", length = 255)
    private String passwordHash;

    @Column(name = "display_name", length = 100)
    private String displayName;

    @Column(name = "nickname", length = 20, nullable = false)
    private String nickname;

    @Column(name = "nickname_key", length = 20, nullable = false, unique = true)
    private String nicknameKey;

    @Column(name = "is_email_verified", nullable = false)
    private boolean emailVerified;

    @Column(name = "is_active", nullable = false)
    private boolean active = true;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    protected User() {
    }

    public static User createEmailUser(String email, String passwordHash, String nickname, String nicknameKey, String displayName) {
        User u = new User();
        u.id = UUID.randomUUID().toString();
        u.email = email;
        u.passwordHash = passwordHash;
        u.nickname = nickname;
        u.nicknameKey = nicknameKey;
        u.displayName = displayName;
        u.emailVerified = false;
        u.active = true;
        return u;
    }

    public static User createSocialUser(String trustedEmail, String nickname, String nicknameKey, String displayName) {
        User u = new User();
        u.id = UUID.randomUUID().toString();
        u.email = trustedEmail;
        u.passwordHash = null;
        u.nickname = nickname;
        u.nicknameKey = nicknameKey;
        u.displayName = displayName;
        u.emailVerified = trustedEmail != null;
        u.active = true;
        return u;
    }

    @PrePersist
    void prePersist() {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        if (createdAt == null) {
            createdAt = now;
        }
        if (updatedAt == null) {
            updatedAt = now;
        }
    }

    @PreUpdate
    void preUpdate() {
        updatedAt = OffsetDateTime.now(ZoneOffset.UTC);
    }

    public String getId() {
        return id;
    }

    public String getEmail() {
        return email;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public void clearPasswordHash() {
        this.passwordHash = null;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public String getNickname() {
        return nickname;
    }

    public String getNicknameKey() {
        return nicknameKey;
    }

    public boolean isEmailVerified() {
        return emailVerified;
    }

    public void setEmailVerified(boolean emailVerified) {
        this.emailVerified = emailVerified;
    }

    public boolean isActive() {
        return active;
    }

    public void setActive(boolean active) {
        this.active = active;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }
}
