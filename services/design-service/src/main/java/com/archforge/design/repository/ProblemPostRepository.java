package com.archforge.design.repository;

import com.archforge.design.domain.ProblemPostEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

/** Problem discussion posts, read newest first. */
public interface ProblemPostRepository extends JpaRepository<ProblemPostEntity, UUID> {

    List<ProblemPostEntity> findByProblemIdOrderByCreatedAtDesc(UUID problemId, Pageable pageable);
}
