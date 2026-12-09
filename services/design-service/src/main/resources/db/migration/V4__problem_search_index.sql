-- Index the catalog's substring search.
--
-- The browse query matches `q` against the title and summary with a leading
-- wildcard, which no btree index can serve. pg_trgm makes `%needle%` indexable.
-- The catalog is small today; this is what keeps it fast when it is not.

CREATE EXTENSION IF NOT EXISTS pg_trgm;

CREATE INDEX IF NOT EXISTS idx_problems_title_trgm
    ON problems USING gin (title gin_trgm_ops);
CREATE INDEX IF NOT EXISTS idx_problems_summary_trgm
    ON problems USING gin (summary gin_trgm_ops);
