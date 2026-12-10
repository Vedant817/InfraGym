package com.archforge.design.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** One problem a user saved. The composite key makes saving twice a no-op. */
@Entity
@Table(name = "saved_problems", indexes = {
        @Index(name = "idx_saved_problems_user", columnList = "userId, savedAt")
})
@IdClass(SavedProblemEntity.Key.class)
@Getter
@NoArgsConstructor(access = lombok.AccessLevel.PROTECTED)
public class SavedProblemEntity {

    @Id
    @Column(name = "user_id", length = 128)
    private String userId;

    @Id
    @Column(name = "problem_id")
    private UUID problemId;

    @Column(name = "saved_at", nullable = false)
    private Instant savedAt;

    public static SavedProblemEntity of(String userId, UUID problemId) {
        SavedProblemEntity saved = new SavedProblemEntity();
        saved.userId = userId;
        saved.problemId = problemId;
        saved.savedAt = Instant.now();
        return saved;
    }

    public static class Key implements Serializable {
        private String userId;
        private UUID problemId;

        public Key() {
        }

        public Key(String userId, UUID problemId) {
            this.userId = userId;
            this.problemId = problemId;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Key other)) return false;
            return Objects.equals(userId, other.userId) && Objects.equals(problemId, other.problemId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(userId, problemId);
        }
    }
}
