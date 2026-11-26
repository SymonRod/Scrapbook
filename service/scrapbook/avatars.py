"""Player avatars: the face of the Minecraft skin, cached on disk.

Flow for a known player: session server profile -> `textures` property (base64
JSON) -> skin URL on textures.minecraft.net -> PNG -> face + hat layer -> 64x64.

Safety rules:
- nothing is fetched for a UUID that is not a player of this service (the
  endpoint is anonymous and must not become an amplifier towards Mojang);
- skins are downloaded only from textures.minecraft.net or from the origin of
  SCRAPBOOK_SESSION_URL (used by tests), no redirects, bounded size, timeout;
- at most one fetch in flight per UUID, at most one successful refresh a day,
  and after a failure no new attempt for a few minutes.
"""

from __future__ import annotations

import asyncio
import base64
import binascii
import io
import json
import logging
import time
from dataclasses import dataclass

import httpx
from PIL import Image
from starlette.concurrency import run_in_threadpool

from .db import Database
from .storage import Storage

log = logging.getLogger("scrapbook.avatars")

AVATAR_SIZE = 64
MAX_SKIN_BYTES = 256 * 1024
MAX_PROFILE_BYTES = 64 * 1024
SKIN_HOSTS = {"textures.minecraft.net"}


class AvatarError(Exception):
    pass


def avatar_key(uuid32: str) -> str:
    return f"avatars/{uuid32}.png"


# --- image work (blocking) --------------------------------------------------------


def _encode_png(img: Image.Image) -> bytes:
    buf = io.BytesIO()
    img.save(buf, "PNG", optimize=True)
    return buf.getvalue()


def make_placeholder() -> bytes:
    """A neutral, generated 8x8 head scaled to 64x64 (no Mojang assets)."""
    base, light, dark = (92, 98, 106, 255), (116, 123, 132, 255), (58, 62, 68, 255)
    rows = [
        "LLLLLLLL",
        "LBBBBBBL",
        "BBBBBBBB",
        "BBBBBBBB",
        "BDDBBDDB",
        "BBBBBBBB",
        "BBBDDBBB",
        "BBBBBBBB",
    ]
    colors = {"B": base, "L": light, "D": dark}
    img = Image.new("RGBA", (8, 8))
    for y, row in enumerate(rows):
        for x, ch in enumerate(row):
            img.putpixel((x, y), colors[ch])
    return _encode_png(img.resize((AVATAR_SIZE, AVATAR_SIZE), Image.Resampling.NEAREST))


def face_from_skin(data: bytes) -> bytes:
    """Face (8,8)-(16,16) with the hat layer (40,8)-(48,16) composited on top,
    scaled to 64x64 without smoothing. Accepts 64x64 and legacy 64x32 skins."""
    try:
        with Image.open(io.BytesIO(data), formats=["PNG"]) as img:
            if img.size not in ((64, 64), (64, 32)):
                raise AvatarError(f"unexpected skin size {img.size}")
            img.load()
            skin = img.convert("RGBA")
    except AvatarError:
        raise
    except Exception as exc:
        raise AvatarError("skin is not a valid PNG") from exc

    # The game draws the base layer opaque, whatever its alpha.
    face = skin.crop((8, 8, 16, 16))
    face.putalpha(255)
    hat = skin.crop((40, 8, 48, 16))
    if skin.height == 32 and _fully_opaque(skin.crop((32, 0, 64, 16))):
        # Legacy skins: like the game, a fully opaque overlay area means
        # "no overlay" (old skins often filled it with a solid colour).
        hat = Image.new("RGBA", (8, 8))
    face = Image.alpha_composite(face, hat)
    return _encode_png(face.resize((AVATAR_SIZE, AVATAR_SIZE), Image.Resampling.NEAREST))


def _fully_opaque(region: Image.Image) -> bool:
    lo, _ = region.getchannel("A").getextrema()
    return lo >= 128


# --- service --------------------------------------------------------------------------


@dataclass
class AvatarResult:
    png: bytes
    placeholder: bool


class AvatarService:
    def __init__(
        self,
        db: Database,
        storage: Storage,
        session_url: str,
        refresh_seconds: float = 86400,
        retry_seconds: float = 300,
        wait_seconds: float = 2.0,
        fetch_deadline: float = 20.0,
        clock=time.time,
    ):
        self.db = db
        self.storage = storage
        self.session_url = session_url.rstrip("/")
        self.session_origin = httpx.URL(self.session_url)
        self.refresh_seconds = refresh_seconds
        self.retry_seconds = retry_seconds
        self.wait_seconds = wait_seconds
        self.fetch_deadline = fetch_deadline
        self.clock = clock
        self.placeholder = make_placeholder()
        self.http: httpx.AsyncClient | None = None
        self._inflight: dict[str, asyncio.Task] = {}

    async def close(self) -> None:
        for task in list(self._inflight.values()):
            task.cancel()
        self._inflight.clear()

    async def get(self, player_uuid: str) -> AvatarResult:
        """Avatar for a dashed lowercase UUID. Never raises for fetch problems."""
        uuid32 = player_uuid.replace("-", "")
        known, fetched_at, attempted_at = await run_in_threadpool(self._state, player_uuid)
        if not known:
            return AvatarResult(self.placeholder, True)

        cached = await run_in_threadpool(self._read_cached, uuid32)
        now = self.clock()
        stale = fetched_at is None or now - fetched_at >= self.refresh_seconds
        may_try = attempted_at is None or now - attempted_at >= self.retry_seconds
        if stale and may_try:
            task = self._inflight.get(uuid32)
            if task is None:
                task = asyncio.create_task(self._refresh(player_uuid, uuid32))
                self._inflight[uuid32] = task
                task.add_done_callback(lambda _t, k=uuid32: self._inflight.pop(k, None))
            if cached is None:
                # Nothing to show yet: wait a little, then fall back to the placeholder
                # (the fetch carries on in the background).
                try:
                    await asyncio.wait_for(asyncio.shield(task), self.wait_seconds)
                except (asyncio.TimeoutError, Exception):
                    pass
                cached = await run_in_threadpool(self._read_cached, uuid32)
        if cached is not None:
            return AvatarResult(cached, False)
        return AvatarResult(self.placeholder, True)

    # --- database and storage (blocking) ---

    def _state(self, player_uuid: str) -> tuple[bool, float | None, float | None]:
        with self.db.connect() as conn:
            if conn.execute("SELECT 1 FROM players WHERE uuid = ?", (player_uuid,)).fetchone() is None:
                return False, None, None
            row = conn.execute(
                "SELECT fetched_at, attempted_at FROM avatars WHERE uuid = ?", (player_uuid,)
            ).fetchone()
        if row is None:
            return True, None, None
        return True, row["fetched_at"], row["attempted_at"]

    def _record(self, player_uuid: str, success: bool) -> None:
        now = self.clock()
        with self.db.connect() as conn:
            conn.execute(
                "INSERT INTO avatars (uuid, fetched_at, attempted_at) VALUES (?, ?, ?) "
                "ON CONFLICT(uuid) DO UPDATE SET attempted_at = excluded.attempted_at, "
                "fetched_at = COALESCE(excluded.fetched_at, avatars.fetched_at)",
                (player_uuid, now if success else None, now),
            )

    def _read_cached(self, uuid32: str) -> bytes | None:
        try:
            with self.storage.open(avatar_key(uuid32)) as f:
                return f.read()
        except FileNotFoundError:
            return None

    def _store(self, uuid32: str, png: bytes | None) -> None:
        if png is None:
            self.storage.delete(avatar_key(uuid32))
        else:
            self.storage.save(avatar_key(uuid32), io.BytesIO(png))

    # --- fetching ---

    async def _refresh(self, player_uuid: str, uuid32: str) -> None:
        try:
            # Overall deadline: per-operation timeouts alone would let a server
            # that drips bytes keep the fetch alive for a long time.
            async with asyncio.timeout(self.fetch_deadline):
                await self._fetch_and_store(player_uuid, uuid32)
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            log.warning("avatar for %s not refreshed: %s", player_uuid, exc or exc.__class__.__name__)
            try:
                await run_in_threadpool(self._record, player_uuid, False)
            except Exception:
                log.exception("could not record avatar failure")

    async def _fetch_and_store(self, player_uuid: str, uuid32: str) -> None:
        skin_url = await self._skin_url(uuid32)
        png = None
        if skin_url is not None:
            skin = await self._download(skin_url, MAX_SKIN_BYTES)
            png = await run_in_threadpool(face_from_skin, skin)
        # No custom skin: the player uses a default skin, which we do not ship;
        # the placeholder stands in for it (and an old face is removed).
        await run_in_threadpool(self._store, uuid32, png)
        await run_in_threadpool(self._record, player_uuid, True)

    async def _skin_url(self, uuid32: str) -> httpx.URL | None:
        data = await self._download(
            httpx.URL(f"{self.session_url}/session/minecraft/profile/{uuid32}"), MAX_PROFILE_BYTES
        )
        try:
            profile = json.loads(data)
            textures = next(p["value"] for p in profile.get("properties", []) if p.get("name") == "textures")
            decoded = json.loads(base64.b64decode(textures, validate=False))
        except (ValueError, StopIteration, KeyError, TypeError, AttributeError, binascii.Error) as exc:
            raise AvatarError("profile without readable textures") from exc
        skin = (decoded.get("textures") or {}).get("SKIN") if isinstance(decoded, dict) else None
        if not skin:
            return None
        url = skin.get("url") if isinstance(skin, dict) else None
        if not isinstance(url, str):
            raise AvatarError("skin without url")
        parsed = httpx.URL(url)
        if not self._allowed_skin_url(parsed):
            raise AvatarError(f"skin host not allowed: {parsed.host!r}")
        return parsed

    def _allowed_skin_url(self, url: httpx.URL) -> bool:
        if url.scheme not in ("http", "https") or url.userinfo:
            return False
        if url.host in SKIN_HOSTS:
            return True
        o = self.session_origin
        return (url.scheme, url.host, url.port) == (o.scheme, o.host, o.port)

    async def _download(self, url: httpx.URL, limit: int) -> bytes:
        assert self.http is not None
        try:
            async with self.http.stream("GET", url) as resp:
                if resp.status_code != 200:
                    raise AvatarError(f"{url.host} answered {resp.status_code}")
                declared = resp.headers.get("content-length")
                if declared and declared.isdigit() and int(declared) > limit:
                    raise AvatarError("response too large")
                chunks, size = [], 0
                async for chunk in resp.aiter_bytes():
                    size += len(chunk)
                    if size > limit:
                        raise AvatarError("response too large")
                    chunks.append(chunk)
                return b"".join(chunks)
        except httpx.HTTPError as exc:
            raise AvatarError(f"{url.host}: {exc.__class__.__name__}") from exc
