package com.archforge.design.repository;

import com.archforge.design.domain.SavedProblemEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** A user's saved problems. Every read is owner-scoped by the caller. */
public interface SavedProblemRepository
        extends JpaRepository<SavedProblemEntity, SavedProblemEntity.Key> {

    /**
     * Inserts the pair once, atomically.
     *
     * <p>A read-then-insert is not idempotent under concurrency: two callers both
     * see no row and the loser dies on the primary key. The conflict clause is the
     * idempotency the read wanted, without the window between the two statements,
     * and {@code DO NOTHING} keeps the first save's timestamp.
     *
     * @return 1 when the row was inserted, 0 when it was already saved
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            INSERT INTO saved_problems (user_id, problem_id, saved_at)
            VALUES (:userId, :problemId, :savedAt)
            ON CONFLICT (user_id, problem_id) DO NOTHING
            """, nativeQuery = true)
    int insertIfAbsent(@Param("userId") String userId,
                       @Param("problemId") UUID problemId,
                       @Param("savedAt") Instant savedAt);

    List<SavedProblemEntity> findByUserIdOrderBySavedAtDesc(String userId, Pageable pageable);
}
