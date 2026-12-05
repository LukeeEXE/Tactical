-- Tactical schema v5 (moderation): mutes (chat / voice, temporary or permanent), filter offenses, player reports.
CREATE TABLE mutes (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    uuid        TEXT    NOT NULL,
    channel     TEXT    NOT NULL,              -- chat | voice
    reason      TEXT    NOT NULL,
    staff_uuid  TEXT,                          -- null: automatic
    created_at  INTEGER NOT NULL,
    expires_at  INTEGER,                       -- null: permanent
    revoked_by  TEXT,
    revoked_at  INTEGER
);
CREATE INDEX idx_mutes_uuid ON mutes (uuid);
CREATE TABLE offenses (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    uuid        TEXT    NOT NULL,
    channel     TEXT    NOT NULL,              -- chat | voice
    category    TEXT    NOT NULL,              -- the filter category (the words themselves are not stored)
    created_at  INTEGER NOT NULL
);
CREATE INDEX idx_offenses_uuid ON offenses (uuid);
CREATE TABLE reports (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    reporter_uuid TEXT    NOT NULL,
    reporter_name TEXT    NOT NULL,
    target_uuid   TEXT    NOT NULL,
    target_name   TEXT    NOT NULL,
    reason        TEXT    NOT NULL,
    details       TEXT,
    match_id      TEXT,
    created_at    INTEGER NOT NULL,
    status        TEXT    NOT NULL DEFAULT 'OPEN',   -- OPEN | CLOSED
    handled_by    TEXT,
    handled_at    INTEGER,
    note          TEXT
);
CREATE INDEX idx_reports_status ON reports (status);
