-- Full-text catalog search, alongside the trigram LIKE from V4.
--
-- A reader types a concept ("cache"), not a substring, and the concept may live in
-- the tags. The tsvector is generated from exactly the fields a reader sees -- title
-- and tags weighted A, summary B -- so the GIN index cannot drift from the row: every
-- insert, rewrite and tag edit recomputes it in the same statement. The column is
-- additive and nullable-by-generation: existing rows are backfilled by the table
-- rewrite, nothing is dropped or renamed, and inserts that never mention it still work.
-- The LIKE predicate stays in the query for partial words that stemming does not cover.

ALTER TABLE problems ADD COLUMN search_vector tsvector GENERATED ALWAYS AS (
    setweight(to_tsvector('english', coalesce(title, '')), 'A')
    || setweight(to_tsvector('english', coalesce(tags, '[]'::jsonb)::text), 'A')
    || setweight(to_tsvector('english', coalesce(summary, '')), 'B')
) STORED;

CREATE INDEX IF NOT EXISTS idx_problems_search_vector
    ON problems USING gin (search_vector);
