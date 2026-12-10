package com.archforge.design.domain;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Random;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The accounting invariant, exactly as reconciles() defines it: the identity holds
 * within one request, and a gap larger than that does not. The first attempt at this
 * test asserted an exact-zero tolerance and failed -- which is how the real formula
 * (a one-request tolerance) was found.
 */
class SimulationAccountingPropertyTest {

    private static SimulationEntity run(double offered, double served, double failed, double queued) {
        SimulationEntity simulation = SimulationEntity.of(UUID.randomUUID(), UUID.randomUUID(), "normal");
        simulation.apply("completed", 10, 10, 1000, offered, served, failed, queued,
                "[]", null, Instant.now(), Instant.now());
        return simulation;
    }

    @Test
    void reconciliationMeansWithinOneRequestOfTheIdentity() {
        assertThat(run(0, 0, 0, 0).reconciles()).as("an empty run reconciles").isTrue();
        Random random = new Random(9);
        for (int trial = 0; trial < 100; trial++) {
            double offered = 10 + random.nextInt(1_000_000);
            double failed = random.nextInt((int) offered);
            double queued = random.nextInt((int) (offered - failed) + 1);
            double served = offered - failed - queued;

            assertThat(run(offered, served, failed, queued).reconciles()).as("exact").isTrue();
            assertThat(run(offered, served - 1.0, failed, queued).reconciles()).as("gap 1").isTrue();
            assertThat(run(offered, Math.max(0, served - 1.5), failed, queued).reconciles())
                    .as("gap 1.5").isFalse();
        }
    }
}
