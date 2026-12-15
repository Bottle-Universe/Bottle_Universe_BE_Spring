package app.bottleuniverse.auth.repository;

import app.bottleuniverse.auth.entity.RefreshSession;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.Optional;

public interface RefreshSessionRepository extends JpaRepository<RefreshSession, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT rs FROM RefreshSession rs WHERE rs.tokenHash = :tokenHash")
    Optional<RefreshSession> findForUpdateByTokenHash(@Param("tokenHash") String tokenHash);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE RefreshSession rs SET rs.revokedAt = :now "
            + "WHERE (rs.familyId = :familyId OR (rs.familyId IS NULL AND rs.id = :familyId)) "
            + "AND rs.revokedAt IS NULL")
    int revokeActiveByFamilyId(@Param("familyId") String familyId, @Param("now") OffsetDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE RefreshSession rs SET rs.revokedAt = :now WHERE rs.userId = :userId AND rs.revokedAt IS NULL")
    int revokeActiveByUserId(@Param("userId") String userId, @Param("now") OffsetDateTime now);
}
