import io
import json
import re
import zlib
import struct

from conftest import bearer, login, make_png, upload
from PIL import Image


def test_upload_creates_screenshot(client):
    token = login(client, "Steve")
    png = make_png(320, 180)
    world = {"dimension": "minecraft:overworld", "x": -2662.5, "y": 136.0, "z": 2433.5,
             "yaw": 12.5, "pitch": -4.0, "biome": "minecraft:cherry_grove"}
    r = upload(client, token, png, public=False, caption="  The first mech ", world=world)
    assert r.status_code == 201, r.text
    s = r.json()
    assert re.fullmatch(r"[a-z0-9]{12,}", s["id"])
    assert s["owner"]["name"] == "Steve"
    assert s["public"] is False
    assert s["caption"] == "The first mech"
    assert s["takenAt"] == "2026-11-26T20:15:03Z"
    assert re.fullmatch(r"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ", s["uploadedAt"])
    assert (s["width"], s["height"], s["sizeBytes"]) == (320, 180, len(png))
    assert s["world"] == world
    assert s["urls"] == {
        "thumbPng": f"/media/{s['id']}/thumb.png",
        "thumbWebp": f"/media/{s['id']}/thumb.webp",
        "viewWebp": f"/media/{s['id']}/view.webp",
        "original": f"/media/{s['id']}/original.png",
    }
    me = client.get("/api/v1/me", headers=bearer(token)).json()
    assert me["count"] == 1 and me["usedBytes"] == len(png)


def test_upload_minimal_meta_and_world_without_biome(client):
    token = login(client, "Steve")
    r = upload(client, token, takenAt="2026-11-26T21:15:03+01:00")
    assert r.status_code == 201
    s = r.json()
    assert s["public"] is False and s["caption"] is None and s["world"] is None
    assert s["takenAt"] == "2026-11-26T20:15:03Z"
    r = upload(client, token, world={"dimension": "minecraft:the_nether", "x": 1, "y": 2, "z": 3, "yaw": 0, "pitch": 0})
    assert r.status_code == 201
    assert "biome" not in r.json()["world"]


def test_duplicate_returns_existing(client):
    token = login(client, "Steve")
    png = make_png()
    first = upload(client, token, png, caption="first")
    assert first.status_code == 201
    again = upload(client, token, png, caption="second", public=True)
    assert again.status_code == 200
    assert again.json() == first.json()  # unchanged
    assert client.get("/api/v1/me", headers=bearer(token)).json()["count"] == 1
    # Another player may upload the same file: it is their own screenshot.
    other = login(client, "Friend")
    assert upload(client, other, png).status_code == 201


def test_not_a_png(client):
    token = login(client, "Steve")
    r = upload(client, token, b"this is not a png" * 10)
    assert r.status_code == 415
    assert r.json()["error"]["code"] == "unsupported_media"
    jpeg = io.BytesIO()
    Image.new("RGB", (10, 10)).save(jpeg, "JPEG")
    assert upload(client, token, jpeg.getvalue()).status_code == 415
    # Truncated PNG: the header is right, the data is not.
    png = make_png(200, 200, noise=True)
    assert upload(client, token, png[: len(png) // 2]).status_code == 415
    # PNG signature followed by garbage.
    assert upload(client, token, b"\x89PNG\r\n\x1a\n" + b"\0" * 200).status_code == 415
    assert upload(client, token, b"").status_code == 415
    assert client.get("/api/v1/me", headers=bearer(token)).json()["count"] == 0


def _png_chunk(kind: bytes, data: bytes) -> bytes:
    return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data) & 0xFFFFFFFF)


def test_decompression_bomb_rejected(make_client):
    client = make_client(max_image_pixels=1_000_000)
    token = login(client, "Steve")
    # 20000x20000 1-bit grayscale PNG: a few kB on disk, 400 million pixels.
    w = h = 20000
    raw = zlib.compress((b"\0" + b"\0" * (w // 8)) * h, 9)
    bomb = (
        b"\x89PNG\r\n\x1a\n"
        + _png_chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 1, 0, 0, 0, 0))
        + _png_chunk(b"IDAT", raw)
        + _png_chunk(b"IEND", b"")
    )
    assert len(bomb) < 200_000
    r = upload(client, token, bomb)
    assert r.status_code == 415


def test_too_large(make_client):
    client = make_client(max_upload_bytes=300_000)
    token = login(client, "Steve")
    big = make_png(400, 400, noise=True)  # ~480 kB, over the limit
    assert len(big) > 300_000
    r = upload(client, token, big)
    assert r.status_code == 413
    assert r.json()["error"]["code"] == "too_large"


def test_too_large_streamed_without_content_length(make_client):
    """The limit also holds without Content-Length (chunked transfer)."""
    client = make_client(max_upload_bytes=100_000)
    token = login(client, "Steve")
    boundary = "testboundary"
    head = (
        f"--{boundary}\r\nContent-Disposition: form-data; name=\"meta\"\r\n\r\n"
        + json.dumps({"takenAt": "2026-11-26T20:15:03Z"})
        + f"\r\n--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.png\"\r\n"
        "Content-Type: image/png\r\n\r\n"
    ).encode()
    sent = {"bytes": 0}

    def body():
        yield head
        for _ in range(200):  # up to 12.8 MB if nobody stops us
            sent["bytes"] += 65536
            yield b"\x89" * 65536
        yield f"\r\n--{boundary}--\r\n".encode()

    r = client.post(
        "/api/v1/screenshots",
        headers={**bearer(token), "Content-Type": f"multipart/form-data; boundary={boundary}"},
        content=body(),
    )
    assert r.status_code == 413
    assert r.json()["error"]["code"] == "too_large"


def test_content_length_precheck(make_client):
    client = make_client(max_upload_bytes=100_000)
    token = login(client, "Steve")
    r = client.post(
        "/api/v1/screenshots",
        headers={**bearer(token), "Content-Type": "multipart/form-data; boundary=x", "Content-Length": "999999999"},
        content=b"--x--",
    )
    assert r.status_code == 413


def test_quota(make_client):
    png1 = make_png(300, 300, noise=True)
    png2 = make_png(300, 300, noise=True)
    client = make_client(quota_bytes=len(png1) + len(png2) // 2)
    token = login(client, "Steve")
    assert upload(client, token, png1).status_code == 201
    r = upload(client, token, png2)
    assert r.status_code == 413
    assert r.json()["error"]["code"] == "quota_exceeded"
    # A duplicate of an uploaded file does not count as new space.
    assert upload(client, token, png1).status_code == 200


def test_rate_limit(make_client):
    client = make_client(rate_per_minute=3)
    token = login(client, "Steve")
    for _ in range(3):
        assert upload(client, token).status_code == 201
    r = upload(client, token)
    assert r.status_code == 429
    assert r.json()["error"]["code"] == "rate_limited"
    assert 1 <= int(r.headers["Retry-After"]) <= 60
    # The limit is per player.
    other = login(client, "Friend")
    assert upload(client, other).status_code == 201


def test_bad_meta(client):
    token = login(client, "Steve")
    png = make_png()

    def post(meta_text):
        return client.post(
            "/api/v1/screenshots",
            headers=bearer(token),
            files={"file": ("a.png", png, "image/png")},
            data={"meta": meta_text},
        )

    assert post("not json").status_code == 400
    assert post(json.dumps({})).status_code == 400  # takenAt missing
    assert post(json.dumps({"takenAt": "ieri"})).status_code == 400
    assert post(json.dumps({"takenAt": "2026-11-26T20:15:03Z", "public": "yes"})).status_code == 400
    assert post(json.dumps({"takenAt": "2026-11-26T20:15:03Z", "caption": "x" * 201})).status_code == 400
    assert post(json.dumps({"takenAt": "2026-11-26T20:15:03Z", "world": {"dimension": "../../etc", "x": 0, "y": 0, "z": 0}})).status_code == 400
    r = client.post("/api/v1/screenshots", headers=bearer(token), files={"file": ("a.png", png, "image/png")})
    assert r.status_code == 400  # meta missing
    r = client.post("/api/v1/screenshots", headers=bearer(token), data={"meta": json.dumps({"takenAt": "2026-11-26T20:15:03Z"})})
    assert r.status_code == 400  # file missing
    r = client.post("/api/v1/screenshots", headers=bearer(token), json={"takenAt": "2026-11-26T20:15:03Z"})
    assert r.status_code == 400  # not multipart


def test_upload_requires_auth(client):
    r = client.post("/api/v1/screenshots", files={"file": ("a.png", make_png(), "image/png")},
                    data={"meta": json.dumps({"takenAt": "2026-11-26T20:15:03Z"})})
    assert r.status_code == 401


def test_filename_is_ignored(client):
    token = login(client, "Steve")
    r = client.post(
        "/api/v1/screenshots",
        headers=bearer(token),
        files={"file": ("../../../etc/passwd", make_png(), "image/png")},
        data={"meta": json.dumps({"takenAt": "2026-11-26T20:15:03Z"})},
    )
    assert r.status_code == 201
    sid = r.json()["id"]
    media = client.settings.media_dir
    assert sorted(p.name for p in (media / sid).iterdir()) == ["original.png", "thumb.png", "thumb.webp", "view.webp"]
    assert sorted(p.name for p in media.iterdir()) == [sid]


def test_stream_aborted_early_at_asgi_level(make_client):
    """At ASGI level: the service stops reading the body as soon as it goes
    over the limit, instead of receiving all of it and checking afterwards."""
    import asyncio

    client = make_client(max_upload_bytes=100_000)
    token = login(client, "Steve")
    boundary = "boundary"
    head = (
        f"--{boundary}\r\nContent-Disposition: form-data; name=\"meta\"\r\n\r\n"
        '{"takenAt": "2026-11-26T20:15:03Z"}'
        f"\r\n--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.png\"\r\n\r\n"
    ).encode()
    chunk = b"\x89" * 65536
    total_chunks = 1000  # 65 MB in total
    state = {"sent": 0}
    messages = []

    async def receive():
        if state["sent"] == 0:
            state["sent"] += 1
            return {"type": "http.request", "body": head, "more_body": True}
        state["sent"] += 1
        return {"type": "http.request", "body": chunk, "more_body": state["sent"] <= total_chunks}

    async def send(message):
        messages.append(message)

    scope = {
        "type": "http", "asgi": {"version": "3.0"}, "http_version": "1.1", "method": "POST",
        "scheme": "http", "path": "/api/v1/screenshots", "raw_path": b"/api/v1/screenshots",
        "query_string": b"", "root_path": "", "client": ("127.0.0.1", 1), "server": ("test", 80),
        "headers": [
            (b"host", b"test"),
            (b"authorization", f"Bearer {token}".encode()),
            (b"content-type", f"multipart/form-data; boundary={boundary}".encode()),
            (b"transfer-encoding", b"chunked"),
        ],
    }
    asyncio.run(client.app(scope, receive, send))
    assert messages[0]["status"] == 413
    # At most ~limit + allowance (256 kB) is read: a few 64 kB blocks, not 1000.
    assert state["sent"] < 10, state["sent"]
