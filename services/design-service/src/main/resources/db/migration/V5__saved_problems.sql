-- Problems a user saved for later.
--
-- Keyed by (user, problem): saving twice is the same row, not a second entry.
-- The cascade keeps a deleted problem out of everybody's list.

CREATE TABLE saved_problems (
    user_id     VARCHAR(128) NOT NULL,
    problem_id  UUID         NOT NULL REFERENCES problems (id) ON DELETE CASCADE,
    saved_at    TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (user_id, problem_id)
);

CREATE INDEX idx_saved_problems_user ON saved_problems (user_id, saved_at DESC);
