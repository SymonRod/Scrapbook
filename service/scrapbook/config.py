"""Configuration read from environment variables (see CONTRACT.md)."""

from __future__ import annotations

import os
import uuid
from dataclasses import dataclass, field
from pathlib import Path

MB = 1024 * 1024


def _int_env(env: dict[str, str], name: str, default: int, minimum: int = 1) -> int:
    raw = env.get(name, "").strip()
    if not raw:
        return default
    try:
        value = int(raw)
    except ValueError as exc:
        raise ValueError(f"{name} must be an integer, got {raw!r}") from exc
    if value < minimum:
        raise ValueError(f"{name} must be at least {minimum}, got {value}")
    return value


def normalize_uuid(raw: str) -> str:
    """Dashed, lowercase UUID. The undashed form is accepted too."""
    return str(uuid.UUID(raw.strip()))


@dataclass(frozen=True)
class Settings:
    data_dir: Path = Path("/data")
    title: str = "Scrapbook"
    usercache: Path | None = None
    admin_uuids: frozenset[str] = field(default_factory=frozenset)
    max_upload_bytes: int = 25 * MB
    quota_bytes: int = 5120 * MB
    rate_per_minute: int = 30
    auth_rate_per_minute: int = 20
    token_days: int = 30
    session_url: str = "https://sessionserver.mojang.com"
    auth_insecure: bool = False
    # Internal values, not exposed as environment variables.
    challenge_ttl_seconds: int = 60
    # Avatars: refresh at most this often, retry a failure after this long, and
    # wait at most this long before answering with the placeholder.
    avatar_refresh_seconds: float = 86400
    avatar_retry_seconds: float = 300
    avatar_wait_seconds: float = 2.0
    # Largest body accepted on every route except the upload one.
    max_json_bytes: int = 64 * 1024
    session_timeout_seconds: float = 5.0
    # Largest accepted pixel count: protects against small PNGs that expand into
    # huge images in memory (decompression bombs). 8K is 33 million pixels.
    max_image_pixels: int = 40_000_000
    # Concurrent image processing jobs (bounds memory use).
    image_workers: int = 2

    @property
    def db_path(self) -> Path:
        return self.data_dir / "db.sqlite3"

    @property
    def media_dir(self) -> Path:
        return self.data_dir / "media"

    @classmethod
    def from_env(cls, env: dict[str, str] | None = None) -> "Settings":
        env = dict(os.environ if env is None else env)
        usercache_raw = env.get("SCRAPBOOK_USERCACHE", "").strip()
        admins = set()
        for part in env.get("SCRAPBOOK_ADMIN_UUIDS", "").split(","):
            if part.strip():
                try:
                    admins.add(normalize_uuid(part))
                except ValueError as exc:
                    raise ValueError(f"SCRAPBOOK_ADMIN_UUIDS contains an invalid UUID: {part!r}") from exc
        return cls(
            data_dir=Path(env.get("SCRAPBOOK_DATA_DIR", "").strip() or "/data"),
            title=(env.get("SCRAPBOOK_TITLE", "").strip() or "Scrapbook")[:100],
            usercache=Path(usercache_raw) if usercache_raw else None,
            admin_uuids=frozenset(admins),
            max_upload_bytes=_int_env(env, "SCRAPBOOK_MAX_UPLOAD_MB", 25) * MB,
            quota_bytes=_int_env(env, "SCRAPBOOK_QUOTA_MB", 5120) * MB,
            rate_per_minute=_int_env(env, "SCRAPBOOK_RATE_PER_MINUTE", 30),
            auth_rate_per_minute=_int_env(env, "SCRAPBOOK_AUTH_RATE_PER_MINUTE", 20),
            token_days=_int_env(env, "SCRAPBOOK_TOKEN_DAYS", 30),
            session_url=(env.get("SCRAPBOOK_SESSION_URL", "").strip() or "https://sessionserver.mojang.com").rstrip("/"),
            auth_insecure=env.get("SCRAPBOOK_AUTH_INSECURE", "0").strip().lower() in {"1", "true", "yes", "on"},
        )
