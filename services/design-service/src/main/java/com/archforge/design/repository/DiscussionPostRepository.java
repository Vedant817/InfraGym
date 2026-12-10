package com.archforge.design.repository;

import com.archforge.design.domain.DiscussionPostEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

/** The global discussion, newest first. */
public interface DiscussionPostRepository extends JpaRepository<DiscussionPostEntity, UUID> {

    List<DiscussionPostEntity> findAllByOrderByCreatedAtDesc(Pageable pageable);
}
