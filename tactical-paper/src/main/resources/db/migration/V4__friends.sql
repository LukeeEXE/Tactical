-- Tactical schema v4 (Phase 4): friends (one row per direction) and players who may not send you friend requests.
CREATE TABLE friends (
    uuid        TEXT    NOT NULL,
    friend_uuid TEXT    NOT NULL,
    since       INTEGER NOT NULL,
    PRIMARY KEY (uuid, friend_uuid)
);
CREATE TABLE friend_blocks (
    uuid         TEXT    NOT NULL,
    blocked_uuid TEXT    NOT NULL,
    created_at   INTEGER NOT NULL,
    PRIMARY KEY (uuid, blocked_uuid)
);
