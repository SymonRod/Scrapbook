"""FastAPI application: API v1, media and web gallery."""

from __future__ import annotations

import asyncio
import hashlib
import html
import io
import logging
import re
import secrets
import sqlite3
import string
import time
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any, AsyncIterator

import anyio
import httpx
from fastapi import FastAPI, Query, Request
from fastapi.responses import FileResponse, HTMLResponse, JSONResponse, Response, StreamingResponse
from fastapi.staticfiles import StaticFiles
from pydantic import ValidationError
from starlette.concurrency import run_in_threadpool
from starlette.datastructures import UploadFile
from starlette.formparsers import MultiPartException, MultiPartParser

from . import auth
from .auth import Allowlist, Player, SessionServerError, iso, utcnow
from .avatars import AvatarService
from .config import Settings, normalize_uuid
from .db import Database
from .errors import ApiError, bad_request, error_response, forbidden, install_handlers, not_found, unauthorized
from .images import VARIANTS, InvalidImage, process_png
from .models import (
    ID_RE,
    ChallengeIn,
    PatchIn,
    UploadMeta,
    VerifyIn,
    decode_cursor,
    encode_cursor,
    screenshot_json,
    taken_at_str,
    world_to_json,
)
from .ratelimit import RateLimiter
from .storage import FilesystemStorage, Storage

log = logging.getLogger("scrapbook")

WEB_DIR = Path(__file__).parent / "web"
ID_ALPHABET = string.ascii_lowercase + string.digits
ID_LENGTH = 16
MAX_ACTIVE_CHALLENGES = 10_000
# Allowance for the `meta` part and multipart headers on top of the file.
MULTIPART_OVERHEAD = 256 * 1024
META_MAX_BYTES = 64 * 1024

SELECT_SCREENSHOT = (
    "SELECT s.*, p.name AS owner_name FROM screenshots s JOIN players p ON p.uuid = s.owner_uuid"
)

# The content of an id never changes but its visibility can: keep cache
# lifetimes short and let clients revalidate with the ETag.
CACHE_PUBLIC = "public, max-age=300"
CACHE_PRIVATE = "private, no-store"

CSP = (
    "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; "
    "connect-src 'self'; font-src 'self'; manifest-src 'self'; base-uri 'none'; "
    "form-action 'none'; frame-ancestors 'none'"
)


class BodyTooLarge(Exception):
    pass


class BodyLimit:
    """Pure ASGI middleware capping request bodies at `limit` bytes.

    Applies to every route except the screenshot upload, which streams and
    enforces its own limit. The (small) body is buffered here while counting,
    so the limit holds whether or not Content-Length is sent, and the app then
    receives it replayed in one message.
    """

    def __init__(self, app, limit: int, exempt: set[tuple[str, str]]):
        self.app = app
        self.limit = limit
        self.exempt = exempt

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http" or (scope["method"], scope["path"]) in self.exempt:
            return await self.app(scope, receive, send)

        for name, value in scope.get("headers", []):
            if name == b"content-length":
                try:
                    declared = int(value)
                except ValueError:
                    return await self._reject(scope, send, 400, "bad_request", "Invalid Content-Length.")
                if declared > self.limit:
                    return await self._reject(scope, send, 413, "too_large", self._message())

        chunks: list[bytes] = []
        size = 0
        while True:
            message = await receive()
            if message["type"] == "http.disconnect":
                return
            body = message.get("body", b"")
            size += len(body)
            if size > self.limit:
                return await self._reject(scope, send, 413, "too_large", self._message())
            chunks.append(body)
            if not message.get("more_body", False):
                break

        replayed = False

        async def replay():
            nonlocal replayed
            if not replayed:
                replayed = True
                return {"type": "http.request", "body": b"".join(chunks), "more_body": False}
            return await receive()

        await self.app(scope, replay, send)

    def _message(self) -> str:
        return f"Request body over the {self.limit // 1024} KiB limit."

    @staticmethod
    async def _reject(scope, send, status: int, code: str, message: str) -> None:
        response = error_response(status, code, message, {"Connection": "close"})
        await response(scope, None, send)


class SecurityHeaders:
    """Pure ASGI middleware (does not touch the request stream)."""

    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http":
            return await self.app(scope, receive, send)

        async def send_wrapper(message):
            if message["type"] == "http.response.start":
                headers = list(message.get("headers", []))
                names = {k.lower() for k, _ in headers}
                extra = {
                    b"x-content-type-options": b"nosniff",
                    b"referrer-policy": b"no-referrer",
                    b"x-frame-options": b"DENY",
                    b"content-security-policy": CSP.encode(),
                    b"cross-origin-resource-policy": b"same-origin",
                }
                for k, v in extra.items():
                    if k not in names:
                        headers.append((k, v))
                message = {**message, "headers": headers}
            await send(message)

        await self.app(scope, receive, send_wrapper)


class Services:
    def __init__(self, settings: Settings, storage: Storage | None = None):
        self.settings = settings
        self.db = Database(settings.db_path)
        self.storage = storage or FilesystemStorage(settings.media_dir)
        self.allowlist = Allowlist(settings.usercache)
        self.rate = RateLimiter(settings.rate_per_minute)
        self.auth_rate = RateLimiter(settings.auth_rate_per_minute)
        self.http: httpx.AsyncClient | None = None
        self.image_slots: asyncio.Semaphore | None = None
        self.avatars = AvatarService(
            self.db,
            self.storage,
            settings.session_url,
            refresh_seconds=settings.avatar_refresh_seconds,
            retry_seconds=settings.avatar_retry_seconds,
            wait_seconds=settings.avatar_wait_seconds,
        )


def create_app(settings: Settings | None = None, storage: Storage | None = None) -> FastAPI:
    settings = settings or Settings.from_env()
    services = Services(settings, storage)

    @asynccontextmanager
    async def lifespan(_: FastAPI) -> AsyncIterator[None]:
        services.db.init()
        services.image_slots = asyncio.Semaphore(settings.image_workers)
        services.http = httpx.AsyncClient(
            timeout=httpx.Timeout(settings.session_timeout_seconds),
            headers={"User-Agent": "scrapbook/1"},
            follow_redirects=False,
        )
        services.avatars.http = services.http
        if settings.auth_insecure:
            banner = "!" * 72
            log.warning(
                "\n%s\n!!  SCRAPBOOK_AUTH_INSECURE=1: DEVELOPMENT MODE IS ON\n"
                "!!  Mojang is NOT consulted: anyone can authenticate with any\n"
                "!!  name. Never use this in production.\n%s",
                banner,
                banner,
            )
        if settings.usercache:
            log.info("Allowed players read from %s", settings.usercache)
        else:
            log.info("SCRAPBOOK_USERCACHE is empty: anyone with a Minecraft account is allowed")
        try:
            yield
        finally:
            await services.avatars.close()
            await services.http.aclose()

    app = FastAPI(
        title="Scrapbook",
        lifespan=lifespan,
        docs_url=None,
        redoc_url=None,
        openapi_url=None,
    )
    app.state.services = services
    install_handlers(app)
    app.add_middleware(BodyLimit, limit=settings.max_json_bytes, exempt={("POST", "/api/v1/screenshots")})
    app.add_middleware(SecurityHeaders)  # added last = outermost: also covers BodyLimit's 413

    db = services.db
    storage = services.storage

    # --- authentication -------------------------------------------------------

    def optional_player(request: Request) -> Player | None:
        header = request.headers.get("authorization")
        if not header:
            return None
        scheme, _, token = header.partition(" ")
        if scheme.lower() != "bearer" or not token.strip():
            raise unauthorized("Invalid Authorization header.")
        player = auth.lookup_token(db, token.strip())
        if player is None:
            raise unauthorized("Expired or invalid token.")
        return player

    def required_player(request: Request) -> Player:
        player = optional_player(request)
        if player is None:
            raise unauthorized("Authentication required.")
        return player

    def check_auth_rate(request: Request) -> None:
        # The client address is the proxy's unless uvicorn trusts it
        # (FORWARDED_ALLOW_IPS) and takes X-Forwarded-For instead.
        ip = request.client.host if request.client else "unknown"
        retry_after = services.auth_rate.hit(ip)
        if retry_after:
            raise ApiError(
                429, "rate_limited", "Too many authentication requests, try again later.",
                {"Retry-After": str(retry_after)},
            )

    @app.post("/api/v1/auth/challenge")
    def challenge(body: ChallengeIn, request: Request) -> dict[str, Any]:
        check_auth_rate(request)
        if not auth.USERNAME_RE.fullmatch(body.username):
            raise bad_request("Invalid player name.")
        now = time.time()
        with db.connect() as conn:
            active = conn.execute("SELECT COUNT(*) FROM challenges WHERE expires_at >= ?", (now,)).fetchone()[0]
        if active >= MAX_ACTIVE_CHALLENGES:
            raise ApiError(429, "rate_limited", "Too many requests, try again shortly.", {"Retry-After": "30"})
        server_id = auth.create_challenge(db, body.username, settings.challenge_ttl_seconds, now)
        return {"serverId": server_id, "expiresIn": settings.challenge_ttl_seconds}

    @app.post("/api/v1/auth/verify")
    async def verify(body: VerifyIn, request: Request) -> dict[str, Any]:
        check_auth_rate(request)
        if not auth.USERNAME_RE.fullmatch(body.username) or not auth.SERVER_ID_RE.fullmatch(body.serverId):
            raise bad_request("Invalid player name or serverId.")
        ok = await run_in_threadpool(auth.consume_challenge, db, body.username, body.serverId, time.time())
        if not ok:
            raise unauthorized("Unknown, already used or expired serverId.")

        if settings.auth_insecure:
            player = Player(uuid=auth.offline_uuid(body.username), name=body.username)
        else:
            assert services.http is not None
            try:
                player = await auth.has_joined(services.http, settings.session_url, body.username, body.serverId)
            except SessionServerError as exc:
                log.warning("session server unavailable: %s", exc)
                raise ApiError(502, "session_unavailable", "Minecraft's session server is not answering, try again later.")
            if player is None:
                raise unauthorized("Mojang does not confirm the identity: join with this serverId first.")
            allowed = await run_in_threadpool(services.allowlist.allows, player.uuid) or await run_in_threadpool(
                auth.known_player, db, player.uuid
            )
            if not allowed:
                raise ApiError(403, "player_not_allowed", "This player has never played on the server.")

        token, expires = await run_in_threadpool(auth.issue_token, db, player, settings.token_days)
        return {
            "token": token,
            "expiresAt": iso(expires),
            "player": {"uuid": player.uuid, "name": player.name},
        }

    # --- information ----------------------------------------------------------

    @app.get("/api/v1/health")
    def health() -> dict[str, str]:
        return {"status": "ok"}

    @app.get("/api/v1/me")
    def me(request: Request) -> dict[str, Any]:
        player = required_player(request)
        with db.connect() as conn:
            row = conn.execute(
                "SELECT COUNT(*) AS n, COALESCE(SUM(size_bytes), 0) AS used FROM screenshots WHERE owner_uuid = ?",
                (player.uuid,),
            ).fetchone()
        return {
            "player": {"uuid": player.uuid, "name": player.name},
            "count": row["n"],
            "usedBytes": row["used"],
            "quotaBytes": settings.quota_bytes,
            "maxUploadBytes": settings.max_upload_bytes,
        }

    @app.get("/api/v1/players/{player}/avatar.png")
    async def player_avatar(player: str, request: Request) -> Response:
        if not _UUID_RE.fullmatch(player):
            raise bad_request("Invalid player UUID.")
        result = await services.avatars.get(normalize_uuid(player))
        etag = '"' + hashlib.sha256(result.png).hexdigest()[:32] + '"'
        headers = {"Cache-Control": "public, max-age=3600", "ETag": etag}
        if _etag_matches(request.headers.get("if-none-match"), etag):
            return Response(status_code=304, headers=headers)
        return Response(result.png, media_type="image/png", headers=headers)

    @app.get("/api/v1/players")
    def players() -> dict[str, Any]:
        with db.connect() as conn:
            rows = conn.execute(
                "SELECT p.uuid, p.name, COUNT(*) AS n FROM screenshots s JOIN players p ON p.uuid = s.owner_uuid "
                "WHERE s.public = 1 GROUP BY p.uuid ORDER BY lower(p.name), p.uuid"
            ).fetchall()
        return {"items": [{"uuid": r["uuid"], "name": r["name"], "publicCount": r["n"]} for r in rows]}

    # --- screenshot -----------------------------------------------------------

    def fetch(conn: sqlite3.Connection, sid: str) -> sqlite3.Row | None:
        if not ID_RE.fullmatch(sid):
            return None
        return conn.execute(f"{SELECT_SCREENSHOT} WHERE s.id = ?", (sid,)).fetchone()

    def fetch_by_hash(conn: sqlite3.Connection, owner: str, sha: str) -> sqlite3.Row | None:
        return conn.execute(
            f"{SELECT_SCREENSHOT} WHERE s.owner_uuid = ? AND s.sha256 = ?", (owner, sha)
        ).fetchone()

    @app.get("/api/v1/screenshots")
    def list_screenshots(
        request: Request,
        scope: str = Query("public"),
        owner: str | None = Query(None),
        limit: int = Query(40, ge=1, le=100),
        cursor: str | None = Query(None),
    ) -> dict[str, Any]:
        player = optional_player(request)
        where: list[str] = []
        params: list[Any] = []
        if scope == "public":
            where.append("s.public = 1")
            if owner is not None:
                try:
                    params.append(normalize_uuid(owner))
                except ValueError:
                    raise bad_request("Invalid owner parameter.")
                where.append("s.owner_uuid = ?")
        elif scope == "mine":
            if player is None:
                raise unauthorized("scope=mine requires authentication.")
            if owner is not None:
                raise bad_request("The owner parameter is only allowed with scope=public.")
            where.append("s.owner_uuid = ?")
            params.append(player.uuid)
        else:
            raise bad_request("scope must be public or mine.")
        if cursor:
            try:
                c_taken, c_id = decode_cursor(cursor)
            except Exception:
                raise bad_request("Invalid cursor.")
            where.append("(s.taken_at < ? OR (s.taken_at = ? AND s.id < ?))")
            params += [c_taken, c_taken, c_id]
        sql = f"{SELECT_SCREENSHOT} WHERE {' AND '.join(where)} ORDER BY s.taken_at DESC, s.id DESC LIMIT ?"
        params.append(limit + 1)
        with db.connect() as conn:
            rows = conn.execute(sql, params).fetchall()
        next_cursor = None
        if len(rows) > limit:
            rows = rows[:limit]
            next_cursor = encode_cursor(rows[-1]["taken_at"], rows[-1]["id"])
        return {"items": [screenshot_json(r) for r in rows], "nextCursor": next_cursor}

    @app.get("/api/v1/screenshots/{sid}")
    def get_screenshot(sid: str, request: Request) -> dict[str, Any]:
        player = optional_player(request)
        with db.connect() as conn:
            row = fetch(conn, sid)
        if row is None or (not row["public"] and (player is None or player.uuid != row["owner_uuid"])):
            raise not_found("Screenshot not found.")
        return screenshot_json(row)

    @app.patch("/api/v1/screenshots/{sid}")
    def patch_screenshot(sid: str, body: PatchIn, request: Request) -> dict[str, Any]:
        player = required_player(request)
        with db.transaction() as conn:
            row = fetch(conn, sid)
            if row is None or (not row["public"] and player.uuid != row["owner_uuid"]):
                raise not_found("Screenshot not found.")
            if player.uuid != row["owner_uuid"]:
                raise forbidden()
            fields = body.model_fields_set
            if "public" in fields and body.public is not None:
                conn.execute("UPDATE screenshots SET public = ? WHERE id = ?", (int(body.public), sid))
            if "caption" in fields:
                conn.execute("UPDATE screenshots SET caption = ? WHERE id = ?", (body.caption, sid))
            row = fetch(conn, sid)
        return screenshot_json(row)

    @app.delete("/api/v1/screenshots/{sid}", status_code=204)
    def delete_screenshot(sid: str, request: Request) -> Response:
        player = required_player(request)
        is_admin = player.uuid in settings.admin_uuids
        with db.transaction() as conn:
            row = fetch(conn, sid)
            is_owner = row is not None and player.uuid == row["owner_uuid"]
            if row is None or (not row["public"] and not is_owner and not is_admin):
                raise not_found("Screenshot not found.")
            if not is_owner and not is_admin:
                raise forbidden()
            conn.execute("DELETE FROM screenshots WHERE id = ?", (sid,))
        for variant in VARIANTS:
            try:
                storage.delete(f"{sid}/{variant}")
            except OSError as exc:
                log.error("could not delete %s/%s: %s", sid, variant, exc)
        log.info("screenshot %s deleted by %s%s", sid, player.name, " (administrator)" if not is_owner else "")
        return Response(status_code=204)

    # --- upload ---------------------------------------------------------------

    @app.post("/api/v1/screenshots")
    async def upload(request: Request) -> Response:
        player = await run_in_threadpool(required_player, request)

        retry_after = services.rate.hit(player.uuid)
        if retry_after:
            raise ApiError(
                429, "rate_limited", "Too many uploads, wait a moment.", {"Retry-After": str(retry_after)}
            )

        content_type = request.headers.get("content-type", "")
        if not content_type.lower().startswith("multipart/form-data"):
            raise bad_request("A multipart/form-data body with the parts file and meta is required.")
        body_limit = settings.max_upload_bytes + MULTIPART_OVERHEAD
        declared = request.headers.get("content-length")
        if declared is not None:
            try:
                if int(declared) > body_limit:
                    raise _too_large(settings)
            except ValueError:
                raise bad_request("Invalid Content-Length.")

        async def limited_stream() -> AsyncIterator[bytes]:
            total = 0
            async for chunk in request.stream():
                total += len(chunk)
                if total > body_limit:
                    raise BodyTooLarge()
                yield chunk

        parser = MultiPartParser(
            request.headers, limited_stream(), max_files=2, max_fields=4, max_part_size=META_MAX_BYTES
        )
        try:
            form = await parser.parse()
        except BodyTooLarge:
            raise _too_large(settings)
        except MultiPartException:
            raise bad_request("Invalid multipart body.")

        try:
            file = form.get("file")
            meta_raw = form.get("meta")
            if not isinstance(file, UploadFile):
                raise bad_request("The file part is missing.")
            if isinstance(meta_raw, UploadFile):
                meta_bytes = await meta_raw.read(META_MAX_BYTES + 1)
                if len(meta_bytes) > META_MAX_BYTES:
                    raise bad_request("The meta part is too large.")
                meta_raw = meta_bytes.decode("utf-8", errors="replace")
            if not isinstance(meta_raw, str):
                raise bad_request("The meta part is missing.")
            try:
                meta = UploadMeta.model_validate_json(meta_raw)
            except ValidationError as exc:
                fields = ", ".join(".".join(str(p) for p in e["loc"]) or "meta" for e in exc.errors()[:3])
                raise bad_request(f"Invalid meta ({fields}).")

            size = file.size if file.size is not None else await run_in_threadpool(_file_size, file.file)
            if size > settings.max_upload_bytes:
                raise _too_large(settings)
            if size == 0:
                raise ApiError(415, "unsupported_media", "The file is empty.")

            sha = await run_in_threadpool(_sha256, file.file)

            def existing_or_used() -> tuple[sqlite3.Row | None, int]:
                with db.connect() as conn:
                    row = fetch_by_hash(conn, player.uuid, sha)
                    used = conn.execute(
                        "SELECT COALESCE(SUM(size_bytes), 0) FROM screenshots WHERE owner_uuid = ?", (player.uuid,)
                    ).fetchone()[0]
                return row, used

            existing, used = await run_in_threadpool(existing_or_used)
            if existing is not None:
                return JSONResponse(screenshot_json(existing), status_code=200)
            if used + size > settings.quota_bytes:
                raise _quota_exceeded()

            assert services.image_slots is not None
            async with services.image_slots:
                try:
                    processed = await run_in_threadpool(process_png, file.file, settings.max_image_pixels)
                except InvalidImage as exc:
                    raise ApiError(415, "unsupported_media", f"Not a valid PNG: {exc}.")

            sid = "".join(secrets.choice(ID_ALPHABET) for _ in range(ID_LENGTH))
            keys = [f"{sid}/{name}" for name in VARIANTS]
            now = iso(utcnow())

            def insert() -> tuple[sqlite3.Row, bool]:
                with db.transaction() as conn:
                    dup = fetch_by_hash(conn, player.uuid, sha)
                    if dup is not None:
                        return dup, False
                    used_now = conn.execute(
                        "SELECT COALESCE(SUM(size_bytes), 0) FROM screenshots WHERE owner_uuid = ?", (player.uuid,)
                    ).fetchone()[0]
                    if used_now + size > settings.quota_bytes:
                        raise _quota_exceeded()
                    conn.execute(
                        "INSERT INTO screenshots (id, owner_uuid, public, caption, taken_at, uploaded_at, width, "
                        "height, size_bytes, sha256, world_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        (
                            sid,
                            player.uuid,
                            int(meta.public),
                            meta.caption,
                            taken_at_str(meta.takenAt),
                            now,
                            processed.width,
                            processed.height,
                            size,
                            sha,
                            world_to_json(meta.world),
                        ),
                    )
                    return fetch(conn, sid), True

            # Writing the files and recording the row must not be split by a
            # cancellation (e.g. the client disconnects): the threadpool work would
            # finish anyway, leaving either orphan files or a row without media.
            # Files are removed only when the insert really failed.
            with anyio.CancelScope(shield=True):
                await run_in_threadpool(_store_all, storage, sid, file.file, processed.variants)
                try:
                    row, created = await run_in_threadpool(insert)
                except Exception:
                    await run_in_threadpool(_delete_all, storage, keys)
                    raise
                if not created:
                    await run_in_threadpool(_delete_all, storage, keys)
            if not created:
                return JSONResponse(screenshot_json(row), status_code=200)
            log.info("screenshot %s uploaded by %s (%d bytes)", sid, player.name, size)
            return JSONResponse(screenshot_json(row), status_code=201)
        finally:
            await form.close()

    # --- media ----------------------------------------------------------------

    @app.get("/media/{sid}/{variant}")
    def media(sid: str, variant: str, request: Request) -> Response:
        if variant not in VARIANTS or not ID_RE.fullmatch(sid):
            raise not_found()
        with db.connect() as conn:
            row = conn.execute("SELECT owner_uuid, public FROM screenshots WHERE id = ?", (sid,)).fetchone()
        if row is None:
            raise not_found()
        if row["public"]:
            cache = CACHE_PUBLIC
        else:
            # Invalid token = anonymous: a private screenshot always answers 404.
            try:
                player = optional_player(request)
            except ApiError:
                player = None
            if player is None or player.uuid != row["owner_uuid"]:
                raise not_found()
            cache = CACHE_PRIVATE
        key = f"{sid}/{variant}"
        media_type = VARIANTS[variant][1]
        headers = {"Cache-Control": cache}
        if variant == "original.png":
            headers["Content-Disposition"] = f'inline; filename="{sid}.png"'
        if row["public"]:
            # The bytes behind an id never change, so id + variant is a strong ETag.
            etag = f'"{sid}-{variant.replace(".", "-")}"'
            headers["ETag"] = etag
            if _etag_matches(request.headers.get("if-none-match"), etag):
                return Response(status_code=304, headers=headers)
        path = storage.local_path(key)
        if path is not None:
            return FileResponse(path, media_type=media_type, headers=headers)
        try:
            handle = storage.open(key)
        except FileNotFoundError:
            raise not_found()

        def chunks():
            with handle:
                while block := handle.read(256 * 1024):
                    yield block

        return StreamingResponse(chunks(), media_type=media_type, headers=headers)

    # --- web gallery ----------------------------------------------------------

    # The title is written into the page server side (escaped), so no inline
    # script is needed and the CSP stays strict. app.js reads it from the DOM.
    index_html = (WEB_DIR / "index.html").read_text(encoding="utf-8").replace(
        "{{TITLE}}", html.escape(settings.title, quote=True)
    )

    @app.get("/", include_in_schema=False)
    def index() -> Response:
        return HTMLResponse(index_html, headers={"Cache-Control": "no-cache"})

    app.mount("/static", StaticFiles(directory=WEB_DIR), name="static")

    return app


_UUID_RE = re.compile(r"^[0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12}$")


def _etag_matches(if_none_match: str | None, etag: str) -> bool:
    if not if_none_match:
        return False
    tags = [t.strip() for t in if_none_match.split(",")]
    return "*" in tags or etag in tags or f"W/{etag}" in tags


def _too_large(settings: Settings) -> ApiError:
    mb = settings.max_upload_bytes // (1024 * 1024)
    return ApiError(413, "too_large", f"The file is over the {mb} MB limit.")


def _quota_exceeded() -> ApiError:
    return ApiError(413, "quota_exceeded", "You have used up your space: delete some screenshots.")


def _file_size(f) -> int:
    f.seek(0, 2)
    size = f.tell()
    f.seek(0)
    return size


def _sha256(f) -> str:
    f.seek(0)
    h = hashlib.sha256()
    while block := f.read(1024 * 1024):
        h.update(block)
    f.seek(0)
    return h.hexdigest()


def _store_all(storage: Storage, sid: str, original, variants: dict[str, bytes]) -> None:
    saved = []
    try:
        storage.save(f"{sid}/original.png", original)
        saved.append(f"{sid}/original.png")
        for name, data in variants.items():
            storage.save(f"{sid}/{name}", io.BytesIO(data))
            saved.append(f"{sid}/{name}")
    except BaseException:
        _delete_all(storage, saved)
        raise


def _delete_all(storage: Storage, keys: list[str]) -> None:
    for key in keys:
        try:
            storage.delete(key)
        except OSError as exc:
            log.error("could not delete %s: %s", key, exc)
