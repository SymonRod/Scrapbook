"""Fixes from the independent review: body limit, joinHash, per-IP auth rate,
media revalidation, sticky allowlist, caption sanitizing."""

import asyncio
import json
import os

from conftest import bearer, login, make_png, player_uuid, upload
from fastapi.testclient import TestClient

from scrapbook.ratelimit import RateLimiter

# --- 1. body limit on JSON routes ------------------------------------------------


def test_large_json_body_rejected_by_content_length(client):
    body = json.dumps({"username": "Steve", "padding": "x" * (1024 * 1024)})
    r = client.post("/api/v1/auth/challenge", content=body, headers={"Content-Type": "application/json"})
    assert r.status_code == 413
    assert r.json()["error"]["code"] == "too_large"
    token = login(client, "Steve")
    sid = upload(client, token).json()["id"]
    r = client.patch(f"/api/v1/screenshots/{sid}", headers=bearer(token), json={"caption": "x", "pad": "y" * 70_000})
    assert r.status_code == 413
    # Just under the limit is fine.
    r = client.post("/api/v1/auth/challenge", json={"username": "Steve", "pad": "x" * 60_000})
    assert r.status_code == 200


def _asgi_post(app, path, chunks, headers):
    """Drive the app directly with a streamed body; returns (status, chunks read)."""
    state = {"read": 0}
    sent = []

    async def receive():
        i = state["read"]
        state["read"] += 1
        if i >= len(chunks):
            return {"type": "http.disconnect"}
        return {"type": "http.request", "body": chunks[i], "more_body": i < len(chunks) - 1}

    async def send(message):
        sent.append(message)

    scope = {
        "type": "http", "asgi": {"version": "3.0"}, "http_version": "1.1", "method": "POST",
        "scheme": "http", "path": path, "raw_path": path.encode(), "query_string": b"", "root_path": "",
        "client": ("127.0.0.1", 1), "server": ("test", 80),
        "headers": [(b"host", b"test"), *headers],
    }
    asyncio.run(app(scope, receive, send))
    return sent[0]["status"], state["read"]


def test_large_json_body_rejected_while_streaming(client):
    """Without Content-Length (chunked) the bytes are counted as they arrive."""
    chunks = [b'{"username": "Steve", "pad": "'] + [b"x" * 16384] * 10_000  # 160 MB if fully read
    status, read = _asgi_post(client.app, "/api/v1/auth/challenge", chunks,
                              [(b"content-type", b"application/json"), (b"transfer-encoding", b"chunked")])
    assert status == 413
    assert read <= 6  # 64 KiB / 16 KiB + 1


def test_small_streamed_json_body_still_works(client):
    chunks = [b'{"username": ', b'"Steve"}']
    status, _ = _asgi_post(client.app, "/api/v1/auth/challenge", chunks, [(b"content-type", b"application/json")])
    assert status == 200


def test_upload_route_keeps_its_own_limit(client):
    token = login(client, "Steve")
    png = make_png(300, 300, noise=True)
    assert len(png) > 64 * 1024
    assert upload(client, token, png).status_code == 201


# --- 2. joinHash ------------------------------------------------------------------


def test_raw_server_id_join_is_rejected(client):
    """A client that joins with the raw serverId (not the derived joinHash) fails."""
    server_id = client.post("/api/v1/auth/challenge", json={"username": "Steve"}).json()["serverId"]
    client.session_server.join_raw("Steve", server_id, player_uuid("Steve"))
    r = client.post("/api/v1/auth/verify", json={"username": "Steve", "serverId": server_id})
    assert r.status_code == 401


# --- 3. per-IP authentication rate --------------------------------------------------


def test_auth_rate_limit_per_ip(make_client):
    client = make_client(auth_rate_per_minute=3)
    for _ in range(2):
        assert client.post("/api/v1/auth/challenge", json={"username": "Steve"}).status_code == 200
    # verify counts too
    assert client.post("/api/v1/auth/verify", json={"username": "Steve", "serverId": "a" * 40}).status_code == 401
    r = client.post("/api/v1/auth/challenge", json={"username": "Steve"})
    assert r.status_code == 429
    assert r.json()["error"]["code"] == "rate_limited"
    assert 1 <= int(r.headers["Retry-After"]) <= 60
    assert client.post("/api/v1/auth/verify", json={"username": "Steve", "serverId": "a" * 40}).status_code == 429
    # Another address is not affected.
    with TestClient(client.app, client=("203.0.113.9", 4000)) as other:
        assert other.post("/api/v1/auth/challenge", json={"username": "Steve"}).status_code == 200


def test_rate_limiter_memory_is_bounded():
    now = [0.0]
    limiter = RateLimiter(per_minute=5, clock=lambda: now[0], max_keys=100)
    for i in range(5000):
        now[0] += 0.001
        assert limiter.hit(f"10.0.{i // 256}.{i % 256}") == 0
    assert len(limiter) <= 100
    # A key still active keeps its count while it is recent.
    for _ in range(5):
        limiter.hit("attacker")
    assert limiter.hit("attacker") > 0
    # Idle keys go away.
    now[0] += 120
    for i in range(101):
        limiter.hit(f"new-{i}")
    assert len(limiter) <= 100


# --- 4. media cache and revalidation ---------------------------------------------------


def test_public_media_etag_and_304(client):
    token = login(client, "Steve")
    sid = upload(client, token, public=True).json()["id"]
    r = client.get(f"/media/{sid}/thumb.webp")
    assert r.status_code == 200
    assert r.headers["cache-control"] == "public, max-age=300"
    etag = r.headers["etag"]
    r2 = client.get(f"/media/{sid}/thumb.webp", headers={"If-None-Match": etag})
    assert r2.status_code == 304
    assert r2.content == b""
    assert r2.headers["etag"] == etag
    assert client.get(f"/media/{sid}/thumb.webp", headers={"If-None-Match": '"other"'}).status_code == 200
    # Made private: revalidation no longer succeeds for others.
    client.patch(f"/api/v1/screenshots/{sid}", headers=bearer(token), json={"public": False})
    assert client.get(f"/media/{sid}/thumb.webp", headers={"If-None-Match": etag}).status_code == 404
    r3 = client.get(f"/media/{sid}/thumb.webp", headers={**bearer(token), "If-None-Match": etag})
    assert r3.status_code == 200
    assert r3.headers["cache-control"] == "private, no-store"


# --- 5. allowlist is sticky for known players ------------------------------------------


def test_known_player_stays_allowed_after_leaving_usercache(make_client, tmp_path):
    cache = tmp_path / "usercache.json"
    cache.write_text(json.dumps([{"name": "Steve", "uuid": player_uuid("Steve"), "expiresOn": "x"}]))
    client = make_client(usercache=cache)
    login(client, "Steve")
    cache.write_text(json.dumps([{"name": "Alex", "uuid": player_uuid("Alex"), "expiresOn": "x"}]))
    st = os.stat(cache)
    os.utime(cache, ns=(st.st_atime_ns, st.st_mtime_ns + 5_000_000_000))
    login(client, "Steve")  # dropped out of the cache, but known
    login(client, "Alex")
    server_id = client.post("/api/v1/auth/challenge", json={"username": "Stranger"}).json()["serverId"]
    client.session_server.join("Stranger", server_id, player_uuid("Stranger"))
    r = client.post("/api/v1/auth/verify", json={"username": "Stranger", "serverId": server_id})
    assert r.status_code == 403


# --- 7. section sign removed from captions ------------------------------------------------


def test_section_sign_removed_from_caption(client):
    token = login(client, "Steve")
    s = upload(client, token, caption="§aGreen §lbase").json()
    assert s["caption"] == "aGreen lbase"
    r = client.patch(f"/api/v1/screenshots/{s['id']}", headers=bearer(token), json={"caption": "§§"})
    assert r.json()["caption"] is None
