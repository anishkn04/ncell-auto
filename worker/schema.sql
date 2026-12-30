-- Anonymous active-user schema for ncell-lite-stats (Cloudflare D1)
-- Zero PII: stores only random app-generated UUID, app version, and Android SDK level.

CREATE TABLE IF NOT EXISTS installs (
    id TEXT PRIMARY KEY,
    first_seen TEXT NOT NULL,
    last_seen TEXT NOT NULL,
    version TEXT NOT NULL,
    sdk INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS daily_active (
    day TEXT NOT NULL,
    install_id TEXT NOT NULL,
    version TEXT NOT NULL,
    PRIMARY KEY (day, install_id)
) WITHOUT ROWID;

CREATE INDEX IF NOT EXISTS idx_installs_last_seen ON installs(last_seen);
CREATE INDEX IF NOT EXISTS idx_installs_first_seen ON installs(first_seen);
