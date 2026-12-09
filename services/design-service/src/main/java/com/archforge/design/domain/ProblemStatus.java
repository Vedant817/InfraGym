package com.archforge.design.domain;

/**
 * Where a problem is in its life.
 *
 * <p>The only transition that makes a problem visible to everyone is
 * {@code IN_REVIEW -> PUBLISHED}, and only a reviewer can take it. A proposal is editable
 * while it is a draft or after it was sent back; once published its content is frozen
 * because submissions were scored against it.
 */
public enum ProblemStatus {
    /** The author is still writing it. Visible to the author and reviewers only. */
    DRAFT,
    /** Submitted for review. Visible to the author and reviewers only. */
    IN_REVIEW,
    /** Live in the catalog and solvable. */
    PUBLISHED,
    /** A reviewer sent it back with notes. Editable again by the author. */
    REJECTED,
    /** Withdrawn from the catalog. Existing results are kept. */
    ARCHIVED;

    public boolean isPublic() {
        return this == PUBLISHED;
    }

    /** Whether the author may still rewrite the brief. */
    public boolean isEditable() {
        return this == DRAFT || this == REJECTED;
    }
}
