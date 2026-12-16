package app.bottleuniverse.auth.repository;

import app.bottleuniverse.auth.entity.EmailVerification;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.Optional;

public interface EmailVerificationRepository extends JpaRepository<EmailVerification, String> {

    @Query("SELECT ev.userId FROM EmailVerification ev WHERE ev.tokenHash = :tokenHash")
    Optional<String> findUserIdByTokenHash(@Param("tokenHash") String tokenHash);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT ev FROM EmailVerification ev WHERE ev.tokenHash = :tokenHash")
    Optional<EmailVerification> findForUpdateByTokenHash(@Param("tokenHash") String tokenHash);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE EmailVerification ev SET ev.usedAt = :now WHERE ev.userId = :userId AND ev.usedAt IS NULL")
    int invalidateUnusedByUserId(@Param("userId") String userId, @Param("now") OffsetDateTime now);
}
