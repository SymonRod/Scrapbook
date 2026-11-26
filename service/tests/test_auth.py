import json
import os
import re
import sqlite3
import time

from conftest import bearer, login, mod_join_hash, player_uuid

from scrapbook.auth import hash_token, offline_uuid


def challenge(client, name="Steve"):
    r = client.post("/api/v1/auth/challenge", json={"username": name})
    assert r.status_code == 200
    return r.json()


def test_challenge_format(client):
    data = challenge(client)
    assert re.fullmatch(r"[0-9a-f]{40}", data["serverId"])
    assert data["expiresIn"] == 60
    assert challenge(client)["serverId"] != data["serverId"]


def test_full_handshake(client):
    pid = player_uuid("Steve")
    server_id = challenge(client)["serverId"]
    client.session_server.join("Steve", server_id, pid)
    r = client.post("/api/v1/auth/verify", json={"username": "Steve", "serverId": server_id})
    assert r.status_code == 200, r.text
    body = r.json()
    assert body["player"] == {"uuid": pid, "name": "Steve"}
    assert re.fullmatch(r"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ", body["expiresAt"])
    # The session server was called with the right parameters.
    req = client.session_server.requests[-1]
    assert req == {"path": "/session/minecraft/hasJoined", "username": "Steve", "serverId": mod_join_hash(server_id)}

    me = client.get("/api/v1/me", headers=bearer(body["token"]))
    assert me.status_code == 200
    assert me.json() == {
        "player": {"uuid": pid, "name": "Steve"},
        "count": 0,
        "usedBytes": 0,
        "quotaBytes": client.settings.quota_bytes,
        "maxUploadBytes": client.settings.max_upload_bytes,
    }


def test_token_stored_only_as_hash(client):
    token = login(client, "Steve")
    conn = sqlite3.connect(client.settings.db_path)
    rows = [r[0] for r in conn.execute("SELECT token_hash FROM tokens")]
    conn.close()
    assert rows == [hash_token(token)]
    assert token not in rows


def test_mojang_rejects_with_204(client):
    server_id = challenge(client)["serverId"]
    # no join: the session server answers 204
    r = client.post("/api/v1/auth/verify", json={"username": "Steve", "serverId": server_id})
    assert r.status_code == 401
    assert r.json()["error"]["code"] == "unauthorized"


def test_server_id_single_use(client):
    server_id = challenge(client)["serverId"]
    client.session_server.join("Steve", server_id, player_uuid("Steve"))
    body = {"username": "Steve", "serverId": server_id}
    assert client.post("/api/v1/auth/verify", json=body).status_code == 200
    r = client.post("/api/v1/auth/verify", json=body)
    assert r.status_code == 401


def test_server_id_consumed_even_on_failure(client):
    server_id = challenge(client)["serverId"]
    body = {"username": "Steve", "serverId": server_id}
    assert client.post("/api/v1/auth/verify", json=body).status_code == 401  # 204 from Mojang
    client.session_server.join("Steve", server_id, player_uuid("Steve"))
    assert client.post("/api/v1/auth/verify", json=body).status_code == 401


def test_server_id_expired(make_client):
    client = make_client(challenge_ttl_seconds=1)
    server_id = challenge(client)["serverId"]
    client.session_server.join("Steve", server_id, player_uuid("Steve"))
    time.sleep(1.2)
    r = client.post("/api/v1/auth/verify", json={"username": "Steve", "serverId": server_id})
    assert r.status_code == 401
    assert client.session_server.requests == []  # expired: Mojang is not even called


def test_server_id_bound_to_username(client):
    server_id = challenge(client, "Steve")["serverId"]
    client.session_server.join("Mallory", server_id, player_uuid("Mallory"))
    r = client.post("/api/v1/auth/verify", json={"username": "Mallory", "serverId": server_id})
    assert r.status_code == 401


def test_unknown_server_id(client):
    r = client.post("/api/v1/auth/verify", json={"username": "Steve", "serverId": "a" * 40})
    assert r.status_code == 401


def test_bad_inputs(client):
    assert client.post("/api/v1/auth/challenge", json={"username": "../etc"}).status_code == 400
    assert client.post("/api/v1/auth/challenge", json={"username": "x" * 17}).status_code == 400
    assert client.post("/api/v1/auth/challenge", json={}).status_code == 400
    r = client.post("/api/v1/auth/verify", json={"username": "Steve", "serverId": "XYZ"})
    assert r.status_code == 400
    assert r.json()["error"]["code"] == "bad_request"


def test_session_server_down(make_client, session_server):
    client = make_client()
    session_server.fail_with = 500
    server_id = challenge(client)["serverId"]
    r = client.post("/api/v1/auth/verify", json={"username": "Steve", "serverId": server_id})
    assert r.status_code == 502
    assert r.json()["error"]["code"] == "session_unavailable"


def write_usercache(path, entries):
    path.write_text(json.dumps(entries), encoding="utf-8")


def test_player_not_in_usercache(make_client, tmp_path):
    cache = tmp_path / "usercache.json"
    write_usercache(cache, [{"name": "Steve", "uuid": player_uuid("Steve"), "expiresOn": "2027-01-01 10:00:00 +0100"}])
    client = make_client(usercache=cache)

    login(client, "Steve")  # listed: allowed

    server_id = challenge(client, "Stranger")["serverId"]
    client.session_server.join("Stranger", server_id, player_uuid("Stranger"))
    r = client.post("/api/v1/auth/verify", json={"username": "Stranger", "serverId": server_id})
    assert r.status_code == 403
    assert r.json()["error"]["code"] == "player_not_allowed"

    # The Minecraft server updates usercache.json: the file is re-read.
    write_usercache(cache, [
        {"name": "Steve", "uuid": player_uuid("Steve"), "expiresOn": "2027-01-01 10:00:00 +0100"},
        {"name": "Stranger", "uuid": player_uuid("Stranger").replace("-", "").upper(), "expiresOn": "2027-01-01 10:00:00 +0100"},
    ])
    st = os.stat(cache)
    os.utime(cache, ns=(st.st_atime_ns, st.st_mtime_ns + 5_000_000_000))
    login(client, "Stranger")


def test_usercache_missing_denies_everyone(make_client, tmp_path):
    client = make_client(usercache=tmp_path / "missing.json")
    server_id = challenge(client)["serverId"]
    client.session_server.join("Steve", server_id, player_uuid("Steve"))
    r = client.post("/api/v1/auth/verify", json={"username": "Steve", "serverId": server_id})
    assert r.status_code == 403


def test_insecure_mode(make_client, caplog):
    with caplog.at_level("WARNING"):
        client = make_client(auth_insecure=True)
    assert "SCRAPBOOK_AUTH_INSECURE" in caplog.text
    server_id = challenge(client, "Dev")["serverId"]
    r = client.post("/api/v1/auth/verify", json={"username": "Dev", "serverId": server_id})
    assert r.status_code == 200, r.text
    assert r.json()["player"] == {"uuid": offline_uuid("Dev"), "name": "Dev"}
    assert client.session_server.requests == []  # Mojang not called
    # The serverId is still valid only once.
    r = client.post("/api/v1/auth/verify", json={"username": "Dev", "serverId": server_id})
    assert r.status_code == 401


def test_offline_uuid_matches_java():
    # UUID.nameUUIDFromBytes("OfflinePlayer:Notch".getBytes(UTF_8))
    assert offline_uuid("Notch") == "b50ad385-829d-3141-a216-7e7d7539ba7f"


def test_invalid_or_expired_token(client):
    assert client.get("/api/v1/me").status_code == 401
    assert client.get("/api/v1/me", headers=bearer("x" * 43)).status_code == 401
    assert client.get("/api/v1/me", headers={"Authorization": "Basic abc"}).status_code == 401
    token = login(client, "Steve")
    conn = sqlite3.connect(client.settings.db_path)
    conn.execute("UPDATE tokens SET expires_at = '2000-01-01T00:00:00Z'")
    conn.commit()
    conn.close()
    r = client.get("/api/v1/me", headers=bearer(token))
    assert r.status_code == 401
    assert r.json()["error"]["code"] == "unauthorized"


def test_name_updated_on_login(client):
    pid = player_uuid("OldName")
    login(client, "OldName", pid)
    token = login(client, "NewName", pid)
    assert client.get("/api/v1/me", headers=bearer(token)).json()["player"]["name"] == "NewName"


def test_health(client):
    assert client.get("/api/v1/health").json() == {"status": "ok"}
