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

/** One post in the global discussion, not tied to a problem. */
@Entity
@Table(name = "discussion_posts", indexes = {
        @Index(name = "idx_discussion_posts_created", columnList = "createdAt")
})
@Getter
@NoArgsConstructor(access = lombok.AccessLevel.PROTECTED)
public class DiscussionPostEntity {

    @Id
    private UUID id;

    @Column(name = "author_id", nullable = false, length = 128)
    private String authorId;

    @Column(name = "author_name", length = 128)
    private String authorName;

    @Column(nullable = false, columnDefinition = "text")
    private String body;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public static DiscussionPostEntity create(String authorId, String authorName, String body) {
        DiscussionPostEntity post = new DiscussionPostEntity();
        post.id = UUID.randomUUID();
        post.authorId = authorId;
        post.authorName = authorName;
        post.body = body;
        post.createdAt = Instant.now();
        return post;
    }
}
