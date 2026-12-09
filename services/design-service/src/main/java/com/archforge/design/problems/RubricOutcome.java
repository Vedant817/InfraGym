package com.archforge.design.problems;

/** What one rubric criterion observed on a run, and whether that passed. */
public record RubricOutcome(
        String key,
        String title,
        int weight,
        boolean passed,
        Double observed,
        Double expected,
        String detail) {
}
