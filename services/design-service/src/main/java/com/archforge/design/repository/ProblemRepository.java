package com.archforge.design.repository;

import com.archforge.design.domain.ProblemDifficulty;
import com.archforge.design.domain.ProblemEntity;
import com.archforge.design.domain.ProblemStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** The problem library. Reads are catalog reads; writes are author-scoped by service code. */
public interface ProblemRepository extends JpaRepository<ProblemEntity, UUID> {

    /**
     * The same row, locked until the transaction ends.
     *
     * Used by every state-changing operation: an author can be editing a draft while a
     * reviewer publishes it, and without the lock the author's later save would write
     * stale content over a published problem -- the published row would keep its status
     * but lose the brief submissions were scored against.
     */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM ProblemEntity p WHERE p.id = :id")
    Optional<ProblemEntity> findByIdForUpdate(@Param("id") UUID id);

    Optional<ProblemEntity> findBySlug(String slug);

    boolean existsBySlug(String slug);

    long countByStatus(ProblemStatus status);

    /**
     * One query for the catalog, an author's proposals and a reviewer's queue.
     *
     * <p>Every filter is applied in SQL before the page limit. Filtering in Java after the
     * limit is the classic bug where the one problem matching a tag is the 51st newest and
     * the page comes back empty. A null argument means "no filter", so the catalog passes
     * {@code status = PUBLISHED} while an author listing passes their id and no status.
     *
     * <p>{@code tagPattern} is the JSON text of the tags array matched with LIKE
     * ({@code %"caching"%}): exact enough for the quoted tag, and good enough until the
     * catalog is large enough to deserve a jsonb GIN index. {@code q} has a leading wildcard
     * and cannot use a btree index; a trigram index is the fix when it matters.
     */
    @Query("""
            SELECT p FROM ProblemEntity p
            WHERE (:status IS NULL OR p.status = :status)
              AND (:authorId IS NULL OR p.authorId = :authorId)
              AND (:difficulty IS NULL OR p.difficulty = :difficulty)
              AND (:q IS NULL OR LOWER(p.title) LIKE :q OR LOWER(COALESCE(p.summary, '')) LIKE :q)
              AND (:tagPattern IS NULL OR LOWER(CAST(p.tags AS string)) LIKE :tagPattern)
            ORDER BY p.updatedAt DESC
            """)
    List<ProblemEntity> search(@Param("status") ProblemStatus status,
                               @Param("authorId") String authorId,
                               @Param("difficulty") ProblemDifficulty difficulty,
                               @Param("q") String q,
                               @Param("tagPattern") String tagPattern,
                               Pageable pageable);
}
