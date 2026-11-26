"""Player avatars: skin face extraction, caching and fetch safety."""

import asyncio
import io
import time

import httpx
import pytest
from conftest import login, player_uuid
from PIL import Image

from scrapbook.avatars import AvatarService, face_from_skin

RED = (200, 30, 30, 255)
BLUE = (20, 40, 220, 255)
HALF_GREEN = (0, 255, 0, 128)


def png_bytes(img: Image.Image) -> bytes:
    buf = io.BytesIO()
    img.save(buf, "PNG")
    return buf.getvalue()


def synthetic_skin(height=64, hat=True, opaque_overlay=False) -> bytes:
    skin = Image.new("RGBA", (64, height), (0, 0, 0, 0))
    for x in range(8, 16):
        for y in range(8, 16):
            skin.putpixel((x, y), RED)
    skin.putpixel((8, 8), (200, 30, 30, 0))  # transparent base pixel: drawn opaque anyway
    if opaque_overlay:
        for x in range(32, 64):
            for y in range(0, 16):
                skin.putpixel((x, y), (0, 0, 0, 255))
    elif hat:
        skin.putpixel((40, 8), BLUE)  # top-left hat pixel, opaque
        skin.putpixel((41, 8), HALF_GREEN)  # next one, half transparent
    return png_bytes(skin)


def block(img: Image.Image, bx: int, by: int):
    """Colour of the 8x8 block (bx, by) of a 64x64 avatar, checking it is uniform."""
    colors = {img.getpixel((bx * 8 + dx, by * 8 + dy)) for dx in range(8) for dy in range(8)}
    assert len(colors) == 1, colors
    return colors.pop()


def open_avatar(data: bytes) -> Image.Image:
    img = Image.open(io.BytesIO(data))
    assert img.format == "PNG" and img.size == (64, 64)
    return img.convert("RGBA")


# --- extraction --------------------------------------------------------------------


def test_face_and_hat_layer():
    img = open_avatar(face_from_skin(synthetic_skin()))
    assert block(img, 0, 0) == BLUE
    blended = block(img, 1, 0)
    # 50% green over red
    assert blended[3] == 255
    assert abs(blended[0] - 100) <= 2 and abs(blended[1] - 143) <= 2 and abs(blended[2] - 15) <= 2
    for bx in range(8):
        for by in range(8):
            if (bx, by) not in ((0, 0), (1, 0)):
                assert block(img, bx, by) == RED


def test_legacy_64x32_skin():
    # Overlay with transparency: hat applied.
    img = open_avatar(face_from_skin(synthetic_skin(height=32)))
    assert block(img, 0, 0) == BLUE
    # Fully opaque overlay area: treated as "no hat", like the game does.
    img = open_avatar(face_from_skin(synthetic_skin(height=32, opaque_overlay=True)))
    assert block(img, 0, 0) == RED and block(img, 7, 7) == RED


def test_invalid_skins_rejected():
    from scrapbook.avatars import AvatarError

    with pytest.raises(AvatarError):
        face_from_skin(png_bytes(Image.new("RGBA", (128, 128))))
    with pytest.raises(AvatarError):
        face_from_skin(b"not a png")


# --- endpoint ------------------------------------------------------------------------


def avatar(client, uuid):
    r = client.get(f"/api/v1/players/{uuid}/avatar.png")
    assert r.status_code == 200, r.text
    assert r.headers["content-type"] == "image/png"
    assert r.headers["cache-control"] == "public, max-age=3600"
    return r


def placeholder(client):
    return client.app.state.services.avatars.placeholder


def test_known_player_gets_face_and_cache_is_used(client):
    login(client, "Steve")
    pid = player_uuid("Steve")
    client.session_server.set_skin(pid, synthetic_skin())
    r = avatar(client, pid)
    assert block(open_avatar(r.content), 0, 0) == BLUE
    for _ in range(4):
        assert avatar(client, pid).content == r.content
    # Undashed and uppercase forms are the same player.
    assert avatar(client, pid.replace("-", "").upper()).content == r.content
    assert client.session_server.count("/session/minecraft/profile/") == 1
    assert client.session_server.count("/textures/") == 1
    # Conditional request.
    r2 = client.get(f"/api/v1/players/{pid}/avatar.png", headers={"If-None-Match": r.headers["etag"]})
    assert r2.status_code == 304


def test_unknown_uuid_gets_placeholder_without_fetching(client):
    stranger = player_uuid("Stranger")
    client.session_server.set_skin(stranger, synthetic_skin())
    r = avatar(client, stranger)
    assert r.content == placeholder(client)
    assert client.session_server.requests == []


def test_malformed_uuid(client):
    for bad in ["nope", "1234", "../../etc/passwd", "g" * 32, "069a79f4-44e9-4726-a5be-fca90e38aaf5x"]:
        r = client.get(f"/api/v1/players/{bad}/avatar.png")
        assert r.status_code in (400, 404), bad
        if r.status_code == 400:
            assert r.json()["error"]["code"] == "bad_request"
    assert client.get("/api/v1/players/nope/avatar.png").status_code == 400


def test_session_server_down_placeholder_then_retry_later(make_client):
    client = make_client(avatar_retry_seconds=300)
    login(client, "Steve")
    pid = player_uuid("Steve")
    client.session_server.set_skin(pid, synthetic_skin())
    client.session_server.requests.clear()
    client.session_server.fail_with = 503
    assert avatar(client, pid).content == placeholder(client)
    # A failure is not retried right away.
    client.session_server.fail_with = None
    assert avatar(client, pid).content == placeholder(client)
    assert client.session_server.count("/session/minecraft/profile/") == 1


def test_session_server_down_keeps_last_copy(make_client):
    client = make_client(avatar_refresh_seconds=0, avatar_retry_seconds=0)
    login(client, "Steve")
    pid = player_uuid("Steve")
    client.session_server.set_skin(pid, synthetic_skin())
    good = avatar(client, pid).content
    assert good != placeholder(client)
    client.session_server.fail_with = 500
    for _ in range(3):
        assert avatar(client, pid).content == good


def test_skin_on_disallowed_host_is_refused(client):
    login(client, "Steve")
    pid = player_uuid("Steve")
    uuid32 = pid.replace("-", "")
    for url in ["http://169.254.169.254/latest/meta-data", "https://textures.minecraft.net.evil.example/x",
                "file:///etc/passwd", "https://user@textures.minecraft.net/x"]:
        client.session_server.profiles[uuid32] = url
        services = client.app.state.services
        with services.db.connect() as conn:
            conn.execute("DELETE FROM avatars")
        assert avatar(client, pid).content == placeholder(client)


def test_reachable_but_disallowed_host_is_not_contacted(client):
    """Same fake server under another host name: reachable, but not allowed."""
    login(client, "Steve")
    pid = player_uuid("Steve")
    path = client.session_server.set_skin(pid, synthetic_skin())
    port = client.session_server.url.rsplit(":", 1)[1]
    client.session_server.profiles[pid.replace("-", "")] = f"http://localhost:{port}{path}"
    assert avatar(client, pid).content == placeholder(client)
    assert client.session_server.count("/textures/") == 0


def test_allowed_skin_hosts():
    svc = AvatarService(None, None, "https://sessionserver.mojang.com")
    ok = svc._allowed_skin_url
    assert ok(httpx.URL("http://textures.minecraft.net/texture/abc"))
    assert ok(httpx.URL("https://textures.minecraft.net/texture/abc"))
    assert ok(httpx.URL("https://sessionserver.mojang.com/anything"))
    assert not ok(httpx.URL("http://sessionserver.mojang.com/anything"))  # different origin
    assert not ok(httpx.URL("https://textures.minecraft.net.evil.example/x"))
    assert not ok(httpx.URL("https://evil.example/textures.minecraft.net"))
    assert not ok(httpx.URL("ftp://textures.minecraft.net/x"))


def test_slow_session_server_answers_placeholder_quickly(make_client):
    client = make_client(avatar_wait_seconds=0.3)
    login(client, "Steve")
    pid = player_uuid("Steve")
    client.session_server.set_skin(pid, synthetic_skin())
    client.session_server.delay = 1.0
    start = time.monotonic()
    assert avatar(client, pid).content == placeholder(client)
    assert time.monotonic() - start < 0.9
    # The fetch carries on in the background; later the real face is served.
    deadline = time.monotonic() + 5
    while time.monotonic() < deadline:
        time.sleep(0.2)
        data = avatar(client, pid).content
        if data != placeholder(client):
            break
    assert block(open_avatar(data), 0, 0) == BLUE
    assert client.session_server.count("/session/minecraft/profile/") == 1


def test_concurrent_requests_fetch_once(client, session_server):
    login(client, "Steve")
    pid = player_uuid("Steve")
    session_server.set_skin(pid, synthetic_skin())
    session_server.requests.clear()
    session_server.delay = 0.3
    services = client.app.state.services
    svc = AvatarService(services.db, services.storage, session_server.url, wait_seconds=5)

    async def run():
        async with httpx.AsyncClient(timeout=5) as http:
            svc.http = http
            return await asyncio.gather(*(svc.get(pid) for _ in range(10)))

    results = asyncio.run(run())
    assert all(not r.placeholder for r in results)
    assert len({r.png for r in results}) == 1
    assert session_server.count("/session/minecraft/profile/") == 1
    assert session_server.count("/textures/") == 1


def test_player_without_custom_skin(client):
    login(client, "Steve")
    pid = player_uuid("Steve")
    client.session_server.profiles[pid.replace("-", "")] = None
    assert avatar(client, pid).content == placeholder(client)
    avatar(client, pid)
    assert client.session_server.count("/session/minecraft/profile/") == 1


@pytest.mark.parametrize("send_length", [True, False])
def test_oversized_skin_refused(client, send_length):
    """Refused from Content-Length, or while streaming when there is none."""
    login(client, "Steve")
    pid = player_uuid("Steve")
    skin = Image.new("RGBA", (64, 64))
    for x in range(8, 16):
        for y in range(8, 16):
            skin.putpixel((x, y), RED)
    info = __import__("PIL.PngImagePlugin", fromlist=["PngInfo"]).PngInfo()
    info.add_text("padding", "x" * (300 * 1024))  # still a valid 64x64 PNG
    buf = io.BytesIO()
    skin.save(buf, "PNG", pnginfo=info)
    client.session_server.set_skin(pid, buf.getvalue())
    client.session_server.send_length = send_length
    assert avatar(client, pid).content == placeholder(client)
