package com.archforge.design.repository;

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
     * the page comes back empty. An empty argument means "no filter", so the catalog passes
     * {@code status = PUBLISHED} while an author listing passes their id and no status.
     *
     * <p>{@code q} is matched two ways: the stemmed full-text index over title, tags and
     * summary ({@code search_vector}, V11) catches the concept a reader typed -- "cache"
     * finds everything tagged "caching" -- and the trigram {@code LIKE} on title/summary
     * keeps partial words, which stemming would miss. They are ORed rather than swapped,
     * so the change can only add results. Rows are ranked by {@code ts_rank_cd}; an empty
     * query ranks every row zero, so a tag-only or filtered listing keeps newest-first.
     *
     * <p>Native because HQL has no {@code @@} operator, and {@code tsvector @@ tsquery} is
     * the only form the GIN index can serve -- a rank comparison would compute a rank for
     * every row. Optional filters arrive as empty strings rather than nulls: a native
     * query has no entity attribute to infer a null parameter's type from, and Postgres
     * rejects an untyped {@code ? IS NULL}. Callers render enums with {@code name()}.
     *
     * <p>{@code tagPattern} is the JSON text of the tags array matched with LIKE
     * ({@code %"caching"%}): exact enough for the quoted tag, and good enough until the
     * catalog is large enough to deserve a jsonb GIN index.
     */
    @Query(value = """
            SELECT p.* FROM problems p
            WHERE (:status = '' OR p.status = :status)
              AND (:authorId = '' OR p.author_id = :authorId)
              AND (:difficulty = '' OR p.difficulty = :difficulty)
              AND (:q = ''
                   OR p.search_vector @@ websearch_to_tsquery('english', :q)
                   OR LOWER(p.title) LIKE :qPattern
                   OR LOWER(COALESCE(p.summary, '')) LIKE :qPattern)
              AND (:tagPattern = '' OR LOWER(CAST(p.tags AS text)) LIKE :tagPattern)
            ORDER BY ts_rank_cd(p.search_vector,
                              websearch_to_tsquery('english', :q)) DESC,
                     p.updated_at DESC
            """, nativeQuery = true)
    List<ProblemEntity> search(@Param("status") String status,
                               @Param("authorId") String authorId,
                               @Param("difficulty") String difficulty,
                               @Param("q") String q,
                               @Param("qPattern") String qPattern,
                               @Param("tagPattern") String tagPattern,
                               Pageable pageable);
}
