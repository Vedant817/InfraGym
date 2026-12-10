-- How far the model's own verdict moved between repeated samples.
--
-- The deterministic score cannot vary, but the narrative is a model output: the same design
-- can draw "needs work" once and "at risk" the next time. Storing the spread lets the run page
-- say "unstable" beside the verdict instead of presenting one draw as authoritative.
--
-- Nullable rather than defaulted: a stable narrative, or one recorded before this existed,
-- has no spread to report, and NULL is what the reader interprets as stable. An empty object
-- would claim samples were taken and agreed, which the stored bytes would not support.
ALTER TABLE evaluations
    ADD COLUMN narrative_spread JSONB;
