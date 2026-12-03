-- Tactical schema v3 (Phase 4): players a player ignores (no chat, no party / friend invites, muted in voice).
CREATE TABLE player_ignores (
    uuid         TEXT    NOT NULL,
    ignored_uuid TEXT    NOT NULL,
    created_at   INTEGER NOT NULL,
    PRIMARY KEY (uuid, ignored_uuid)
);
