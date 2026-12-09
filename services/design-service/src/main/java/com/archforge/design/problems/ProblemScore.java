package com.archforge.design.problems;

import java.util.List;

/**
 * The verdict a problem's rubric gives one run.
 *
 * <p>{@code totalScore} is the weighted share of passed criteria scaled to 100, so two
 * problems with different rubrics are comparable on the leaderboard. {@code passed} is the
 * problem's own bar: the score reached its passing score and every required criterion held.
 */
public record ProblemScore(int totalScore, int maxScore, boolean passed,
                           List<RubricOutcome> outcomes) {
}
