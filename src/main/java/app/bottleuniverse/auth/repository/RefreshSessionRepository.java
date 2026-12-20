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

    interface SessionLookup {
        String getId();
        String getUserId();
    }

    /**
     * Hibernate 1차 캐시에 엔티티를 적재하지 않고 세션 ID·소유자 ID만 경량 조회한다.
     * (사용자 행 잠금 및 패밀리 락 대기 후 {@link #findForUpdateByTokenHash}가 최신 커밋 스냅샷을 읽도록 보장)
     */
    @Query("SELECT rs.id AS id, rs.userId AS userId FROM RefreshSession rs WHERE rs.tokenHash = :tokenHash")
    Optional<SessionLookup> findIdAndUserIdByTokenHash(@Param("tokenHash") String tokenHash);

    @Query("SELECT rs.id FROM RefreshSession rs WHERE rs.tokenHash = :tokenHash")
    Optional<String> findIdByTokenHash(@Param("tokenHash") String tokenHash);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT rs FROM RefreshSession rs WHERE rs.tokenHash = :tokenHash")
    Optional<RefreshSession> findForUpdateByTokenHash(@Param("tokenHash") String tokenHash);

    /**
     * FastAPI 병행/롤백 중 {@code family_id = NULL}로 삽입된 후손 세션이라도
     * {@code replaced_by_id} 체인을 루트까지 역추적해 일관된 패밀리 키를 반환한다.
     * PostgreSQL {@code CYCLE} 절로 길이 제한 없이 순환만 안전하게 차단한다.
     */
    @Query(value = """
            WITH RECURSIVE ancestors(id, family_id, depth) AS (
                SELECT id, family_id, 0
                FROM refresh_sessions
                WHERE id = :sessionId
                UNION ALL
                SELECT p.id, p.family_id, a.depth + 1
                FROM refresh_sessions p
                JOIN ancestors a ON p.replaced_by_id = a.id
            ) CYCLE id SET is_cycle USING path
            SELECT COALESCE(family_id, id)
            FROM ancestors
            WHERE NOT is_cycle
            ORDER BY depth DESC
            LIMIT 1
            """, nativeQuery = true)
    Optional<String> resolveRootFamilyId(@Param("sessionId") String sessionId);

    /**
     * 패밀리 단위의 트랜잭션 범위 advisory lock을 획득해, 동시 회전(R2→R3)과
     * 탈취 재사용 폐기(R1 replay)가 PostgreSQL READ COMMITTED 스냅샷 경합 없이 직렬화되도록 보장한다.
     */
    @Query(value = "SELECT 1 FROM pg_advisory_xact_lock(hashtextextended('refresh_family:' || :familyId, 0))",
            nativeQuery = true)
    Integer lockFamily(@Param("familyId") String familyId);

    /**
     * {@code family_id} 일치 행뿐 아니라 FastAPI 병행/롤백 중 {@code family_id = NULL}로
     * 이어진 {@code replaced_by_id} 양방향 계보 전체의 활성 세션을 일괄 폐기한다.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            WITH RECURSIVE lineage(id, family_id, replaced_by_id) AS (
                SELECT id, family_id, replaced_by_id
                FROM refresh_sessions
                WHERE id = :sessionId
                   OR family_id = :familyId
                   OR (family_id IS NULL AND id = :familyId)
                UNION
                SELECT rs.id, rs.family_id, rs.replaced_by_id
                FROM refresh_sessions rs
                JOIN lineage l
                  ON rs.id = l.replaced_by_id
                  OR rs.replaced_by_id = l.id
                  OR (rs.family_id IS NOT NULL AND (rs.family_id = l.id OR rs.family_id = l.family_id))
            )
            UPDATE refresh_sessions
            SET revoked_at = :now
            WHERE id IN (SELECT id FROM lineage)
              AND revoked_at IS NULL
            """, nativeQuery = true)
    int revokeActiveLineage(
            @Param("sessionId") String sessionId,
            @Param("familyId") String familyId,
            @Param("now") OffsetDateTime now
    );

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE RefreshSession rs SET rs.revokedAt = :now WHERE rs.userId = :userId AND rs.revokedAt IS NULL")
    int revokeActiveByUserId(@Param("userId") String userId, @Param("now") OffsetDateTime now);
}
