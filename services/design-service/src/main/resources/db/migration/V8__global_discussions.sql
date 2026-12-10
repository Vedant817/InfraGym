-- The global discussion section: posts not tied to one problem.
CREATE TABLE discussion_posts (
    id          UUID PRIMARY KEY,
    author_id   VARCHAR(128) NOT NULL,
    author_name VARCHAR(128),
    body        TEXT         NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL
);
CREATE INDEX idx_discussion_posts_created ON discussion_posts (created_at DESC);
