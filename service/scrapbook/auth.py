"""Authentication: challenges (serverId), session server check, tokens.

The handshake is the one of an online-mode Minecraft server: the client calls
joinServer with the serverId we hand out, then we ask Mojang (hasJoined) whether
that name really joined with that serverId.
"""

from __future__ import annotations

import hashlib
import json
import logging
import re
import secrets
import threading
import uuid
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from pathlib import Path

import httpx

from .config import Settings, normalize_uuid
from .db import Database

log = logging.getLogger("scrapbook.auth")

USERNAME_RE = re.compile(r"^[A-Za-z0-9_]{1,16}$")
SERVER_ID_RE = re.compile(r"^[0-9a-f]{40}$")
TOKEN_RE = re.compile(r"^[A-Za-z0-9_-]{20,128}$")


def utcnow() -> datetime:
    return datetime.now(timezone.utc)


def iso(dt: datetime) -> str:
    return dt.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def hash_token(token: str) -> str:
    return hashlib.sha256(token.encode("ascii")).hexdigest()


def join_hash(server_id: str) -> str:
    """Value the mod passes to joinServer and we pass to hasJoined.

    Derived from the serverId so that the mod never hands a value chosen by the
    service to joinServer (see CONTRACT.md, Authentication)."""
    return hashlib.sha1(f"scrapbook:{server_id}".encode("utf-8")).hexdigest()


def offline_uuid(name: str) -> str:
    """Minecraft offline UUID: UUID.nameUUIDFromBytes("OfflinePlayer:<name>")."""
    digest = hashlib.md5(f"OfflinePlayer:{name}".encode("utf-8")).digest()
    return str(uuid.UUID(bytes=digest, version=3))


@dataclass(frozen=True)
class Player:
    uuid: str
    name: str


# --- Challenges -----------------------------------------------------------------

def create_challenge(db: Database, username: str, ttl: int, now: float) -> str:
    server_id = secrets.token_hex(20)  # 40 lowercase hex characters
    with db.connect() as conn:
        conn.execute("DELETE FROM challenges WHERE expires_at < ?", (now,))
        conn.execute(
            "INSERT INTO challenges (server_id, username, expires_at) VALUES (?, ?, ?)",
            (server_id, username.lower(), now + ttl),
        )
    return server_id


def consume_challenge(db: Database, username: str, server_id: str, now: float) -> bool:
    """Consume the challenge (valid once, even if the check then fails)."""
    with db.connect() as conn:
        row = conn.execute(
            "DELETE FROM challenges WHERE server_id = ? RETURNING username, expires_at",
            (server_id,),
        ).fetchone()
    if row is None:
        return False
    same_user = secrets.compare_digest(row["username"].encode(), username.lower().encode())
    return same_user and row["expires_at"] >= now


# --- Session server ----------------------------------------------------------

class SessionServerError(Exception):
    """The session server did not give a usable answer."""


async def has_joined(client: httpx.AsyncClient, base_url: str, username: str, server_id: str) -> Player | None:
    """None if Mojang rejects (204), otherwise the confirmed identity."""
    try:
        resp = await client.get(
            f"{base_url}/session/minecraft/hasJoined",
            params={"username": username, "serverId": join_hash(server_id)},
        )
    except httpx.HTTPError as exc:
        raise SessionServerError(str(exc)) from exc
    if resp.status_code == 204:
        return None
    if resp.status_code != 200:
        raise SessionServerError(f"status {resp.status_code}")
    try:
        data = resp.json()
        player_uuid = normalize_uuid(str(data["id"]))
        name = str(data["name"])
    except (ValueError, KeyError, TypeError) as exc:
        raise SessionServerError("invalid response") from exc
    if not USERNAME_RE.fullmatch(name) or name.lower() != username.lower():
        raise SessionServerError("returned name differs from the requested one")
    return Player(uuid=player_uuid, name=name)


# --- Allowed players (usercache.json) --------------------------------------

class Allowlist:
    """UUIDs listed in usercache.json, re-read when it changes (mtime and size).

    With no path configured everyone is allowed. If the file cannot be read the
    last valid list is kept; if none was ever read, nobody is allowed.
    """

    def __init__(self, path: Path | None):
        self.path = path
        self._lock = threading.Lock()
        self._stamp: tuple[int, int] | None = None
        self._uuids: frozenset[str] = frozenset()

    @property
    def enabled(self) -> bool:
        return self.path is not None

    def allows(self, player_uuid: str) -> bool:
        if self.path is None:
            return True
        self._refresh()
        return player_uuid in self._uuids

    def _refresh(self) -> None:
        assert self.path is not None
        try:
            st = self.path.stat()
        except OSError as exc:
            log.warning("usercache not readable (%s): %s", self.path, exc)
            return
        stamp = (st.st_mtime_ns, st.st_size)
        if stamp == self._stamp:
            return
        with self._lock:
            if stamp == self._stamp:
                return
            try:
                entries = json.loads(self.path.read_text(encoding="utf-8"))
                if not isinstance(entries, list):
                    raise ValueError("not an array")
                uuids = set()
                for entry in entries:
                    if isinstance(entry, dict) and isinstance(entry.get("uuid"), str):
                        try:
                            uuids.add(normalize_uuid(entry["uuid"]))
                        except ValueError:
                            continue
            except (OSError, ValueError) as exc:
                # May happen while the server rewrites the file: we will try again.
                log.warning("usercache invalid (%s): %s", self.path, exc)
                return
            self._uuids = frozenset(uuids)
            self._stamp = stamp
            log.info("usercache reloaded: %d allowed players", len(uuids))


# --- Token ---------------------------------------------------------------------

def issue_token(db: Database, player: Player, days: int) -> tuple[str, datetime]:
    token = secrets.token_urlsafe(32)
    now = utcnow()
    expires = now + timedelta(days=days)
    with db.transaction() as conn:
        conn.execute(
            "INSERT INTO players (uuid, name, updated_at) VALUES (?, ?, ?) "
            "ON CONFLICT(uuid) DO UPDATE SET name = excluded.name, updated_at = excluded.updated_at",
            (player.uuid, player.name, iso(now)),
        )
        conn.execute("DELETE FROM tokens WHERE expires_at < ?", (iso(now),))
        conn.execute(
            "INSERT INTO tokens (token_hash, player_uuid, created_at, expires_at) VALUES (?, ?, ?, ?)",
            (hash_token(token), player.uuid, iso(now), iso(expires)),
        )
    return token, expires


def known_player(db: Database, player_uuid: str) -> bool:
    """True if this player has authenticated before (they stay allowed even after
    dropping out of usercache.json, which only keeps recent profiles)."""
    with db.connect() as conn:
        return conn.execute("SELECT 1 FROM players WHERE uuid = ?", (player_uuid,)).fetchone() is not None


def lookup_token(db: Database, token: str) -> Player | None:
    """Lookup is by the SHA-256 hash of a high-entropy secret: an index lookup
    reveals nothing useful about the token, so no constant-time compare is needed."""
    if not TOKEN_RE.fullmatch(token):
        return None
    with db.connect() as conn:
        row = conn.execute(
            "SELECT p.uuid, p.name, t.expires_at FROM tokens t JOIN players p ON p.uuid = t.player_uuid "
            "WHERE t.token_hash = ?",
            (hash_token(token),),
        ).fetchone()
    if row is None or row["expires_at"] <= iso(utcnow()):
        return None
    return Player(uuid=row["uuid"], name=row["name"])
