-- Discussion posts on a problem.
-- One flat table: a post is a post, and threading can be added later with a
-- parent_id rather than being guessed at now. The cascade keeps a deleted
-- problem from leaving orphaned discussion behind.
CREATE TABLE problem_posts (
    id          UUID PRIMARY KEY,
    problem_id  UUID         NOT NULL REFERENCES problems (id) ON DELETE CASCADE,
    author_id   VARCHAR(128) NOT NULL,
    author_name VARCHAR(128),
    body        TEXT         NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL
);
CREATE INDEX idx_problem_posts_problem ON problem_posts (problem_id, created_at DESC);
