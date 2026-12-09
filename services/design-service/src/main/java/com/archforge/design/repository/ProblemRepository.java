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

/** The problem library. Reads are public catalog reads; writes are author-scoped by service code. */
public interface ProblemRepository extends JpaRepository<ProblemEntity, UUID> {

    Optional<ProblemEntity> findBySlug(String slug);

    boolean existsBySlug(String slug);

    List<ProblemEntity> findByAuthorIdOrderByUpdatedAtDesc(String authorId, Pageable pageable);

    List<ProblemEntity> findByStatusOrderByUpdatedAtDesc(ProblemStatus status, Pageable pageable);

    long countByStatus(ProblemStatus status);

    /**
     * The catalog browse query.
     *
     * <p>Only published problems are returned here, whatever the caller's role: drafts and
     * rejected proposals have their own author-scoped listing. {@code q} is matched against
     * the title and summary with a leading wildcard, which cannot use a btree index -- the
     * catalog is small and read-mostly, and a trigram index is the fix once it is not.
     */
    @Query("""
            SELECT p FROM ProblemEntity p
            WHERE p.status = com.archforge.design.domain.ProblemStatus.PUBLISHED
              AND (:difficulty IS NULL OR p.difficulty = :difficulty)
              AND (:q IS NULL OR LOWER(p.title) LIKE :q OR LOWER(COALESCE(p.summary, '')) LIKE :q)
            ORDER BY p.publishedAt DESC
            """)
    List<ProblemEntity> browse(@Param("difficulty") ProblemDifficulty difficulty,
                               @Param("q") String q,
                               Pageable pageable);
}
