"""Shared fixtures: fake session server, app on a temporary folder, test PNGs."""

from __future__ import annotations

import base64
import dataclasses
import time
import hashlib
import io
import json
import os
import threading
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

import pytest
from fastapi.testclient import TestClient
from PIL import Image

from scrapbook.app import create_app
from scrapbook.config import Settings


def mod_join_hash(server_id: str) -> str:
    """The mod's derivation, written out from CONTRACT.md (not imported from the service)."""
    return hashlib.sha1(("scrapbook:" + server_id).encode("utf-8")).hexdigest()


class FakeSessionServer:
    """Mimics sessionserver.mojang.com: hasJoined answers 200 only for the
    (name, serverId) pairs registered with `join`, otherwise 204."""

    def __init__(self):
        self.joined: dict[tuple[str, str], tuple[str, str]] = {}
        self.requests: list[dict] = []
        self.fail_with: int | None = None
        self.delay = 0.0
        self.send_length = True  # False: body ends at connection close (no Content-Length)
        # uuid32 -> skin URL (None = profile without a custom skin)
        self.profiles: dict[str, str | None] = {}
        self.files: dict[str, bytes] = {}
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):  # noqa: N802
                url = urlparse(self.path)
                q = {k: v[0] for k, v in parse_qs(url.query).items()}
                outer.requests.append({"path": url.path, **q})
                if outer.fail_with:
                    self.send_response(outer.fail_with)
                    self.end_headers()
                    return
                if outer.delay:
                    time.sleep(outer.delay)
                if url.path.startswith("/session/minecraft/profile/"):
                    return self._profile(url.path.rsplit("/", 1)[1])
                if url.path in outer.files:
                    return self._send(200, outer.files[url.path], "image/png")
                key = (q.get("username", ""), q.get("serverId", ""))
                if url.path == "/session/minecraft/hasJoined" and key in outer.joined:
                    pid, name = outer.joined[key]
                    body = json.dumps({"id": pid, "name": name, "properties": []}).encode()
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                else:
                    self.send_response(204)
                    self.end_headers()

            def _profile(self, uuid32):
                if uuid32 not in outer.profiles:
                    return self._send(204, b"", "text/plain")
                skin_url = outer.profiles[uuid32]
                textures = {"timestamp": 0, "profileId": uuid32, "profileName": "x", "textures": {}}
                if skin_url is not None:
                    textures["textures"]["SKIN"] = {"url": skin_url}
                value = base64.b64encode(json.dumps(textures).encode()).decode()
                body = json.dumps({"id": uuid32, "name": "x", "properties": [{"name": "textures", "value": value}]})
                self._send(200, body.encode(), "application/json")

            def _send(self, status, body, ctype):
                self.send_response(status)
                self.send_header("Content-Type", ctype)
                if outer.send_length:
                    self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = f"http://127.0.0.1:{self.server.server_address[1]}"
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def join(self, name: str, server_id: str, player_uuid: str) -> None:
        """What the mod does: joinServer with the joinHash derived from serverId."""
        self.join_raw(name, mod_join_hash(server_id), player_uuid)

    def join_raw(self, name: str, value: str, player_uuid: str) -> None:
        """joinServer with an arbitrary value (for negative tests)."""
        self.joined[(name, value)] = (player_uuid.replace("-", ""), name)

    def set_skin(self, player_uuid: str, png: bytes) -> str:
        """Publish a skin for a player, served by this fake server."""
        uuid32 = player_uuid.replace("-", "")
        path = f"/textures/{uuid32}"
        self.files[path] = png
        self.profiles[uuid32] = self.url + path
        return path

    def count(self, prefix: str) -> int:
        return sum(1 for r in self.requests if r["path"].startswith(prefix))

    def close(self):
        self.server.shutdown()
        self.server.server_close()


@pytest.fixture
def session_server():
    srv = FakeSessionServer()
    yield srv
    srv.close()


@pytest.fixture
def make_client(tmp_path, session_server):
    """Build a TestClient with custom settings."""
    clients = []

    def factory(**overrides) -> TestClient:
        base = Settings(data_dir=tmp_path / "data", session_url=session_server.url)
        settings = dataclasses.replace(base, **overrides)
        client = TestClient(create_app(settings))
        client.__enter__()
        client.settings = settings
        client.session_server = session_server
        clients.append(client)
        return client

    yield factory
    for c in clients:
        c.__exit__(None, None, None)


@pytest.fixture
def client(make_client):
    return make_client()


def player_uuid(name: str) -> str:
    return str(uuid.uuid5(uuid.NAMESPACE_DNS, f"{name}.players.test"))


def login(client: TestClient, name: str, pid: str | None = None) -> str:
    """Full handshake against the fake session server; returns the token."""
    pid = pid or player_uuid(name)
    r = client.post("/api/v1/auth/challenge", json={"username": name})
    assert r.status_code == 200, r.text
    server_id = r.json()["serverId"]
    client.session_server.join(name, server_id, pid)
    r = client.post("/api/v1/auth/verify", json={"username": name, "serverId": server_id})
    assert r.status_code == 200, r.text
    return r.json()["token"]


def bearer(token: str) -> dict[str, str]:
    return {"Authorization": f"Bearer {token}"}


def make_png(width: int = 64, height: int = 36, seed: int | None = None, noise: bool = False) -> bytes:
    """A valid PNG; a different `seed` gives different content (and SHA-256)."""
    if noise:
        img = Image.frombytes("RGB", (width, height), os.urandom(width * height * 3))
    else:
        img = Image.linear_gradient("L").resize((width, height)).convert("RGB")
        seed = seed if seed is not None else int.from_bytes(os.urandom(4), "big")
        img.putpixel((0, 0), (seed & 255, (seed >> 8) & 255, (seed >> 16) & 255))
        img.putpixel((min(1, width - 1), 0), ((seed >> 24) & 255, 7, 9))
    buf = io.BytesIO()
    img.save(buf, "PNG")
    return buf.getvalue()


def upload(client: TestClient, token: str, png: bytes | None = None, **meta):
    meta.setdefault("takenAt", "2026-11-26T20:15:03Z")
    png = png if png is not None else make_png()
    return client.post(
        "/api/v1/screenshots",
        headers=bearer(token),
        files={"file": ("screenshot.png", png, "image/png")},
        data={"meta": json.dumps(meta)},
    )
