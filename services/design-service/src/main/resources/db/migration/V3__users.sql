-- Registered accounts.
--
-- The platform used to authenticate one in-memory Basic account. That is a
-- deployment credential, not a user: it cannot register, cannot be one of
-- thousands, and puts the user's actual password on every request.
--
-- username_key is the lowercase form and is what lookup and uniqueness use, so
-- "Alice" and "alice" cannot both exist. username keeps the author's casing for
-- display. password_hash is BCrypt and is never read by anything but the login
-- check.
--
-- role is a single value, not a set: a user is USER or ADMIN. A platform this
-- size does not need a permission model yet, and a half-built one is worse than
-- an explicit two-valued field.

CREATE TABLE users (
    id              UUID PRIMARY KEY,
    username        VARCHAR(64)  NOT NULL,
    username_key    VARCHAR(64)  NOT NULL UNIQUE,
    display_name    VARCHAR(128),
    password_hash   VARCHAR(100) NOT NULL,
    role            VARCHAR(16)  NOT NULL DEFAULT 'USER',
    created_at      TIMESTAMPTZ  NOT NULL,
    last_login_at   TIMESTAMPTZ
);

CREATE INDEX idx_users_created ON users (created_at DESC);

COMMENT ON TABLE users IS
    'Registered accounts. username_key is the case-insensitive identity; password_hash is BCrypt.';
