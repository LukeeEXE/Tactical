-- Tactical schema v2 (Phase 4): hidden matchmaking rating per player and mode. Never shown to players.
CREATE TABLE player_mmr (
    uuid        TEXT    NOT NULL,
    mode        TEXT    NOT NULL,
    mmr         REAL    NOT NULL,
    matches     INTEGER NOT NULL DEFAULT 0,
    wins        INTEGER NOT NULL DEFAULT 0,
    updated_at  INTEGER NOT NULL,
    PRIMARY KEY (uuid, mode)
);
