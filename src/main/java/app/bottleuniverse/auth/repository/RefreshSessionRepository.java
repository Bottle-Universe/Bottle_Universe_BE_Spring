package app.bottleuniverse.auth.repository;

import app.bottleuniverse.auth.entity.RefreshSession;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

public interface RefreshSessionRepository extends JpaRepository<RefreshSession, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT rs FROM RefreshSession rs WHERE rs.tokenHash = :tokenHash")
    Optional<RefreshSession> findForUpdateByTokenHash(@Param("tokenHash") String tokenHash);

    Optional<RefreshSession> findByTokenHash(String tokenHash);

    List<RefreshSession> findAllByFamilyId(String familyId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE RefreshSession rs SET rs.revokedAt = :now WHERE rs.familyId = :familyId AND rs.revokedAt IS NULL")
    int revokeActiveByFamilyId(@Param("familyId") String familyId, @Param("now") OffsetDateTime now);
}
