-- Tactical schema v6: moderation warnings that must be acknowledged, and player profiles (rank, titles, region,
-- Discord link, cosmetics).
CREATE TABLE warnings (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    uuid            TEXT    NOT NULL,
    channel         TEXT    NOT NULL,          -- chat | voice
    category        TEXT    NOT NULL,          -- filter category (never the words)
    code            TEXT    NOT NULL,          -- typed with /acknowledge
    created_at      INTEGER NOT NULL,
    acknowledged_at INTEGER                    -- null: still pending (the player is muted until then)
);
CREATE INDEX warnings_uuid ON warnings (uuid);

CREATE TABLE profiles (
    uuid         TEXT PRIMARY KEY,
    rank         TEXT,                         -- rank id (ranks.yml), null: the default rank
    title        TEXT,                         -- equipped title id (titles.yml), null: none
    region       TEXT,                         -- region id chosen by the player, null: not set
    discord_id   TEXT,                         -- linked Discord account (snowflake), null: not linked
    discord_name TEXT,
    linked_at    INTEGER,
    hat          TEXT                          -- equipped hat cosmetic id, null: none
);

CREATE TABLE owned_titles (
    uuid       TEXT    NOT NULL,
    title      TEXT    NOT NULL,
    granted_at INTEGER NOT NULL,
    PRIMARY KEY (uuid, title)
);

CREATE TABLE weapon_skins (
    uuid   TEXT NOT NULL,
    weapon TEXT NOT NULL,                      -- weapon slot id (wooden_dagger, crossbow...)
    skin   TEXT NOT NULL,                      -- equipped skin id
    PRIMARY KEY (uuid, weapon)
);
