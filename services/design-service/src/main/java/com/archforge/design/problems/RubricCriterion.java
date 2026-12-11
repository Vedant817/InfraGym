package com.archforge.design.problems;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * One line of a problem's rubric.
 *
 * <p>A criterion is a checkable claim about a run, not prose advice. {@code kind} decides
 * what it reads:
 *
 * <ul>
 *   <li>{@code METRIC} -- aggregate the run's measurements by {@code metric} and compare the
 *       result with {@code threshold} using {@code operator}.</li>
 *   <li>{@code COMPONENT} -- the submitted topology contains at least one node of
 *       {@code nodeType}.</li>
 *   <li>{@code REDUNDANCY} -- the topology contains at least {@code threshold} nodes of
 *       {@code nodeType}, so a single instance is not a single point of failure.</li>
 *   <li>{@code EVALUATION} -- the evaluator's overall score is at least {@code threshold}.</li>
 * </ul>
 *
 * <p>{@code weight} is relative: the problem's score is the share of total weight that
 * passed, scaled to 100. A {@code required} criterion must pass for the solution to count as
 * solved even if the weighted score is above the problem's passing score.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RubricCriterion(
        String key,
        String title,
        String description,
        int weight,
        Kind kind,
        String metric,
        Operator operator,
        double threshold,
        String nodeType,
        boolean required) {

    public enum Kind { METRIC, COMPONENT, REDUNDANCY, EVALUATION }

    public enum Operator { LTE, GTE, EQ }

    public RubricCriterion {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("A rubric criterion needs a key");
        }
        if (kind == null) {
            throw new IllegalArgumentException("Criterion '" + key + "' needs a kind");
        }
        if (kind == Kind.METRIC && (metric == null || metric.isBlank())) {
            throw new IllegalArgumentException("Criterion '" + key + "' is a METRIC but names no metric");
        }
        if (kind == Kind.METRIC && operator == null) {
            throw new IllegalArgumentException("Criterion '" + key + "' is a METRIC but names no operator");
        }
        if ((kind == Kind.COMPONENT || kind == Kind.REDUNDANCY)
                && (nodeType == null || nodeType.isBlank())) {
            throw new IllegalArgumentException(
                    "Criterion '" + key + "' is " + kind + " but names no nodeType");
        }
        if (kind == Kind.REDUNDANCY && threshold < 1) {
            throw new IllegalArgumentException(
                    "Criterion '" + key + "' needs a redundancy threshold of at least 1");
        }
        if (weight <= 0) {
            throw new IllegalArgumentException("Criterion '" + key + "' needs a positive weight");
        }
        if (title == null || title.isBlank()) {
            title = key;
        }
    }

    /** Parses the stored JSON array, naming the offending entry when one is malformed. */
    public static List<RubricCriterion> parseList(String json, ObjectMapper mapper) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            RubricCriterion[] parsed = mapper.readValue(json, RubricCriterion[].class);
            // A null element deserialises happily and would then fail inside List.of with a
            // bare NullPointerException, whose message ("null") names neither the entry nor
            // the problem. Refusing it here keeps the error actionable: the index is the
            // only identity a null element has.
            for (int i = 0; i < parsed.length; i++) {
                if (parsed[i] == null) {
                    throw new IllegalArgumentException("Rubric entry " + i
                            + " is null; every criterion needs a key and a kind");
                }
            }
            return List.of(parsed);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Rubric is not a valid JSON array of criteria: "
                    + e.getMessage(), e);
        }
    }

    /** Normalises case so "metric" from a hand-written proposal is the same as "METRIC". */
    public static Kind parseKind(String raw) {
        if (raw == null) {
            return null;
        }
        try {
            return Kind.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unknown rubric kind '" + raw
                    + "'. Accepted: METRIC, COMPONENT, REDUNDANCY, EVALUATION");
        }
    }

    public static Operator parseOperator(String raw) {
        if (raw == null) {
            return null;
        }
        try {
            return Operator.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unknown rubric operator '" + raw
                    + "'. Accepted: LTE, GTE, EQ");
        }
    }

    /** Drops nulls so a serialized rubric stays compact and readable in the database. */
    public RubricCriterion normalized() {
        return new RubricCriterion(key.trim(), title, description,
                weight <= 0 ? 10 : weight, kind,
                metric == null ? null : metric.trim(),
                operator, threshold,
                nodeType == null ? null : nodeType.trim().toUpperCase(Locale.ROOT), required);
    }

    /** All criteria in declaration order, validated. */
    public static List<RubricCriterion> validate(List<RubricCriterion> criteria) {
        if (criteria == null) {
            return List.of();
        }
        List<RubricCriterion> normalized = new ArrayList<>();
        java.util.Set<String> keys = new java.util.HashSet<>();
        for (RubricCriterion criterion : criteria) {
            if (criterion == null) {
                continue;
            }
            RubricCriterion next = criterion.normalized();
            if (!keys.add(next.key())) {
                throw new IllegalArgumentException("Duplicate rubric criterion key '" + next.key() + "'");
            }
            normalized.add(next);
        }
        return List.copyOf(normalized);
    }
}
