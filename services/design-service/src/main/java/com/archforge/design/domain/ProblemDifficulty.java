package com.archforge.design.domain;

/** How hard a problem is presented as. Ordering is easiest first. */
public enum ProblemDifficulty {
    EASY,
    MEDIUM,
    HARD,
    EXPERT;

    /** Case-insensitive parse for query parameters; null for blank, throws for junk. */
    public static ProblemDifficulty from(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return valueOf(value.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Unknown difficulty '" + value + "'. Accepted: EASY, MEDIUM, HARD, EXPERT");
        }
    }
}
