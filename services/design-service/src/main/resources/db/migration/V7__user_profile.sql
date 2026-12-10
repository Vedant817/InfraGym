-- Public profile fields. Nullable: an account exists before it has a profile.
-- links is jsonb because it is a list of {label,url} that is always read whole.
ALTER TABLE users ADD COLUMN bio TEXT;
ALTER TABLE users ADD COLUMN links JSONB;
