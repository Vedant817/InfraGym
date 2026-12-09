package com.archforge.design.domain;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The problem state machine, without a database.
 *
 * This is the half of invariant #13 that the row lock exists to protect: the lock makes
 * a stale save see the current status, and this proves the status guard then refuses.
 * The concurrent path itself needs a container-backed test.
 */
class ProblemEntityTest {

    private static ProblemEntity proposal() {
        return ProblemEntity.proposal("slug", "Title", null, "statement",
                ProblemDifficulty.MEDIUM, "[]", "normal", null, "[]", 70, 0, "author", "Author");
    }

    @Test
    void aPublishedProblemCannotBeRewrittenByAStaleSave() {
        ProblemEntity problem = proposal();
        problem.submitForReview();
        problem.publish("ok");

        assertThatThrownBy(() -> problem.rewrite("slug", "Changed", null, "changed",
                ProblemDifficulty.EASY, "[]", "normal", null, "[]", 10, 0))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PUBLISHED");
        // And the brief is untouched.
        assertThat(problem.getTitle()).isEqualTo("Title");
    }

    @Test
    void onlyADraftOrARejectedProblemIsEditable() {
        ProblemEntity draft = proposal();
        assertThat(draft.getStatus().isEditable()).isTrue();
        draft.submitForReview();
        assertThat(draft.getStatus().isEditable()).isFalse();
        draft.reject("fix it");
        assertThat(draft.getStatus().isEditable()).isTrue();
        // Resubmission is allowed after a rejection, but never after publication.
        draft.submitForReview();
        draft.publish(null);
        assertThat(draft.getStatus().isEditable()).isFalse();
    }

    @Test
    void invalidTransitionsAreRefused() {
        ProblemEntity draft = proposal();
        assertThatThrownBy(() -> draft.publish(null))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> draft.reject("no"))
                .isInstanceOf(IllegalStateException.class);
        draft.submitForReview();
        assertThatThrownBy(draft::submitForReview)
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void slugsAreStableIdentifiers() {
        assertThat(ProblemEntity.slugify("Design:  URL  Shortener!")).isEqualTo("design-url-shortener");
        assertThat(ProblemEntity.slugify("  --edge-- ")).isEqualTo("edge");
        assertThat(ProblemEntity.slugify(null)).isEmpty();
    }
}
