package com.archforge.design.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/** One discussion post on a problem. */
@Entity
@Table(name = "problem_posts", indexes = {
        @Index(name = "idx_problem_posts_problem", columnList = "problemId, createdAt")
})
@Getter
@NoArgsConstructor(access = lombok.AccessLevel.PROTECTED)
public class ProblemPostEntity {

    @Id
    private UUID id;

    @Column(name = "problem_id", nullable = false)
    private UUID problemId;

    @Column(name = "author_id", nullable = false, length = 128)
    private String authorId;

    @Column(name = "author_name", length = 128)
    private String authorName;

    @Column(nullable = false, columnDefinition = "text")
    private String body;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public static ProblemPostEntity create(UUID problemId, String authorId, String authorName,
                                           String body) {
        ProblemPostEntity post = new ProblemPostEntity();
        post.id = UUID.randomUUID();
        post.problemId = problemId;
        post.authorId = authorId;
        post.authorName = authorName;
        post.body = body;
        post.createdAt = Instant.now();
        return post;
    }
}
