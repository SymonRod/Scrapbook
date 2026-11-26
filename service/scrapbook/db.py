"""SQLite database: players, tokens, authentication challenges and screenshots.

Every operation opens a short-lived connection; the functions are blocking and
must run outside the event loop (plain `def` FastAPI endpoints or the threadpool).
"""

from __future__ import annotations

import sqlite3
from contextlib import contextmanager
from pathlib import Path
from typing import Iterator

SCHEMA = """
CREATE TABLE IF NOT EXISTS players (
    uuid        TEXT PRIMARY KEY,
    name        TEXT NOT NULL,
    updated_at  TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS tokens (
    token_hash  TEXT PRIMARY KEY,
    player_uuid TEXT NOT NULL REFERENCES players(uuid),
    created_at  TEXT NOT NULL,
    expires_at  TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS tokens_expiry ON tokens(expires_at);

CREATE TABLE IF NOT EXISTS challenges (
    server_id   TEXT PRIMARY KEY,
    username    TEXT NOT NULL,
    expires_at  REAL NOT NULL
);

CREATE TABLE IF NOT EXISTS avatars (
    uuid         TEXT PRIMARY KEY,
    fetched_at   REAL,          -- last successful refresh (unix time)
    attempted_at REAL NOT NULL  -- last attempt, successful or not
);

CREATE TABLE IF NOT EXISTS screenshots (
    id          TEXT PRIMARY KEY,
    owner_uuid  TEXT NOT NULL REFERENCES players(uuid),
    public      INTEGER NOT NULL DEFAULT 0,
    caption     TEXT,
    taken_at    TEXT NOT NULL,
    uploaded_at TEXT NOT NULL,
    width       INTEGER NOT NULL,
    height      INTEGER NOT NULL,
    size_bytes  INTEGER NOT NULL,
    sha256      TEXT NOT NULL,
    world_json  TEXT,
    UNIQUE (owner_uuid, sha256)
);
CREATE INDEX IF NOT EXISTS screenshots_order ON screenshots(taken_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS screenshots_public_order ON screenshots(public, taken_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS screenshots_owner_order ON screenshots(owner_uuid, taken_at DESC, id DESC);
"""


class Database:
    def __init__(self, path: Path):
        self.path = path

    def init(self) -> None:
        self.path.parent.mkdir(parents=True, exist_ok=True)
        with self.connect() as conn:
            conn.execute("PRAGMA journal_mode=WAL")
            conn.executescript(SCHEMA)

    @contextmanager
    def connect(self) -> Iterator[sqlite3.Connection]:
        """Autocommit connection; use `transaction` for transactions."""
        conn = sqlite3.connect(self.path, timeout=15, isolation_level=None)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA foreign_keys=ON")
        conn.execute("PRAGMA busy_timeout=15000")
        try:
            yield conn
        finally:
            conn.close()

    @contextmanager
    def transaction(self) -> Iterator[sqlite3.Connection]:
        """Transaction that takes the write lock immediately (BEGIN IMMEDIATE)."""
        with self.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            try:
                yield conn
            except BaseException:
                conn.execute("ROLLBACK")
                raise
            else:
                conn.execute("COMMIT")
