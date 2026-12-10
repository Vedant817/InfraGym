package com.archforge.design.domain;

import com.archforge.contracts.canvas.Topology;
import com.archforge.contracts.lifecycle.SubmissionStatus;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Random;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Status monotonicity of a submission, over generated transition sequences.
 *
 * Lifecycle events are delivered at least once, from two topics, in no guaranteed
 * order. The invariant that keeps the UI honest is: a status never moves backwards,
 * and a terminal status is final. One example per status would not cover the
 * interleavings; 50 trials x 50 random events does.
 */
class SubmissionStatusPropertyTest {

    private static SubmissionEntity submission() {
        return SubmissionEntity.create(UUID.randomUUID(), UUID.randomUUID(), "owner",
                "normal", null, "{}", Topology.empty(), Instant.now(), null);
    }

    @Test
    void aStatusNeverMovesBackwardsAndATerminalOneIsFinal() {
        Random random = new Random(5);
        SubmissionStatus[] all = SubmissionStatus.values();
        for (int trial = 0; trial < 50; trial++) {
            SubmissionEntity submission = submission();
            for (int step = 0; step < 50; step++) {
                SubmissionStatus before = submission.getStatus();
                SubmissionStatus next = all[random.nextInt(all.length)];

                boolean changed = submission.transitionTo(next);
                SubmissionStatus after = submission.getStatus();

                if (before.isTerminal()) {
                    assertThat(after).as("a terminal status is final").isEqualTo(before);
                    assertThat(changed).isFalse();
                } else {
                    // Only the event's status, the current one, or a forward move.
                    assertThat(after).isIn(before, next);
                    if (changed) {
                        assertThat(next == before).as("a change moved to the event's status").isFalse();
                        assertThat(next.isTerminal() || next.ordinal() > before.ordinal())
                                .as("a non-terminal event never rewinds %s -> %s", before, next)
                                .isTrue();
                    }
                }
                if (after.isTerminal()) {
                    assertThat(submission.transitionTo(all[random.nextInt(all.length)])).isFalse();
                    assertThat(submission.getStatus()).isEqualTo(after);
                }
            }
        }
    }
}
