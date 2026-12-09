-- The problem library, its scoring, and the leaderboard.
--
-- A problem is a system-design brief: a statement, constraints, a starter topology and a
-- rubric. Anyone may propose one; only a reviewer publishes it. A submission may answer a
-- problem, and when its evaluation arrives the rubric is scored against the measured run and
-- the best score per user is folded into leaderboard_entries.
--
-- The rubric is jsonb rather than a table because it is one document that is always read
-- whole with its problem, and never queried by criterion. problem_results keeps the scored
-- copy so a later rubric edit does not rewrite history: a run is scored by the rubric that
-- was published when it ran.

CREATE TABLE problems (
    id                  UUID PRIMARY KEY,
    slug                VARCHAR(128) NOT NULL UNIQUE,
    title               VARCHAR(255) NOT NULL,
    summary             TEXT,
    statement           TEXT         NOT NULL,
    difficulty          VARCHAR(16)  NOT NULL,
    -- Free-form labels ("caching", "consistency") used for filtering.
    tags                JSONB        NOT NULL DEFAULT '[]',
    -- The workload a solution to this problem is simulated with.
    scenario            VARCHAR(64)  NOT NULL DEFAULT 'normal',
    -- The topology the editor opens with. Null means an empty canvas.
    starter_topology    JSONB,
    rubric              JSONB        NOT NULL DEFAULT '[]',
    -- The score a solution has to reach to count as solved.
    passing_score       INTEGER      NOT NULL DEFAULT 70,
    -- Advisory only; 0 means no limit. The pipeline itself has no wall-clock cut-off.
    time_limit_seconds  INTEGER      NOT NULL DEFAULT 0,
    status              VARCHAR(16)  NOT NULL DEFAULT 'DRAFT',
    author_id           VARCHAR(128) NOT NULL,
    author_name         VARCHAR(128),
    review_notes        TEXT,
    published_at        TIMESTAMPTZ,
    created_at          TIMESTAMPTZ  NOT NULL,
    updated_at          TIMESTAMPTZ  NOT NULL
);

-- The browse query: published problems by difficulty. The partial index keeps drafts and
-- rejected proposals out of the index the catalog reads.
CREATE INDEX idx_problems_published ON problems (difficulty, published_at DESC)
    WHERE status = 'PUBLISHED';
CREATE INDEX idx_problems_author ON problems (author_id, updated_at DESC);
CREATE INDEX idx_problems_status ON problems (status, updated_at DESC);

COMMENT ON TABLE problems IS
    'System-design challenges. jsonb rubric is parsed and scored by ProblemScorer; a run keeps '
    'its scored copy in problem_results so later rubric edits cannot rewrite past verdicts.';

ALTER TABLE submissions ADD COLUMN problem_id UUID REFERENCES problems (id) ON DELETE SET NULL;
CREATE INDEX idx_submissions_problem ON submissions (problem_id, submitted_at DESC);

CREATE TABLE problem_results (
    submission_id   UUID PRIMARY KEY REFERENCES submissions (id) ON DELETE CASCADE,
    problem_id      UUID         NOT NULL REFERENCES problems (id) ON DELETE CASCADE,
    user_id         VARCHAR(128) NOT NULL,
    total_score     INTEGER      NOT NULL,
    max_score       INTEGER      NOT NULL,
    passed          BOOLEAN      NOT NULL,
    -- [{key, title, weight, passed, observed, expected, detail}]
    rubric_results  JSONB        NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL
);

CREATE INDEX idx_problem_results_problem ON problem_results (problem_id, total_score DESC, created_at ASC);
CREATE INDEX idx_problem_results_user ON problem_results (user_id, created_at DESC);

COMMENT ON TABLE problem_results IS
    'One scored problem submission. Keyed by submission so a redelivered evaluation cannot '
    'score the same run twice.';

CREATE TABLE leaderboard_entries (
    problem_id          UUID         NOT NULL REFERENCES problems (id) ON DELETE CASCADE,
    user_id             VARCHAR(128) NOT NULL,
    best_score          INTEGER      NOT NULL,
    best_submission_id  UUID         NOT NULL,
    attempts            INTEGER      NOT NULL DEFAULT 1,
    first_solved_at     TIMESTAMPTZ,
    updated_at          TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (problem_id, user_id)
);

-- "Who leads this problem": best score first, and the earlier achiever wins a tie.
CREATE INDEX idx_leaderboard_problem ON leaderboard_entries (problem_id, best_score DESC, updated_at ASC);
CREATE INDEX idx_leaderboard_user ON leaderboard_entries (user_id, best_score DESC);

COMMENT ON TABLE leaderboard_entries IS
    'Best score per user per problem, folded from problem_results in the same transaction. '
    'Denormalised so the leaderboard is one indexed read rather than an aggregate over every run.';
