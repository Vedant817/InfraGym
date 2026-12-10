-- What produced an evaluation, pinned beside its score.
--
-- A design that scores 50 one run and 60 the next has not been measured twice unless the
-- difference can be attributed: a different prompt, a different model, or different sampling
-- parameters. Nullable rather than defaulted, because rows written before this existed
-- genuinely have no provenance and NULL says "unknown" where a default would claim a value.
ALTER TABLE evaluations
    ADD COLUMN prompt_version   VARCHAR(64),
    ADD COLUMN model_parameters JSONB;
