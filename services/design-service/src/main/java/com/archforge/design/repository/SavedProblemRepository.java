package com.archforge.design.repository;

import com.archforge.design.domain.SavedProblemEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

/** A user's saved problems. Every read is owner-scoped by the caller. */
public interface SavedProblemRepository
        extends JpaRepository<SavedProblemEntity, SavedProblemEntity.Key> {

    List<SavedProblemEntity> findByUserIdOrderBySavedAtDesc(String userId, Pageable pageable);
}
