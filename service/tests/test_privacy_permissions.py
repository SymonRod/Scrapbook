from conftest import bearer, login, make_png, player_uuid, upload

VARIANTS = ["thumb.png", "thumb.webp", "view.webp", "original.png"]


def test_private_invisible_to_others(client):
    owner = login(client, "Alice")
    other = login(client, "Bob")
    s = upload(client, owner, public=False).json()
    sid = s["id"]

    # API: single item and lists
    assert client.get(f"/api/v1/screenshots/{sid}").status_code == 404
    assert client.get(f"/api/v1/screenshots/{sid}", headers=bearer(other)).status_code == 404
    assert client.get(f"/api/v1/screenshots/{sid}", headers=bearer(owner)).status_code == 200
    assert client.get("/api/v1/screenshots").json()["items"] == []
    assert client.get("/api/v1/screenshots", headers=bearer(other)).json()["items"] == []
    assert client.get("/api/v1/screenshots", params={"owner": s["owner"]["uuid"]}).json()["items"] == []
    assert client.get("/api/v1/screenshots", params={"scope": "mine"}, headers=bearer(other)).json()["items"] == []
    assert client.get("/api/v1/players").json()["items"] == []

    # Media
    for v in VARIANTS:
        for headers in ({}, bearer(other), bearer("made-up-but-well-formed-token")):
            r = client.get(f"/media/{sid}/{v}", headers=headers)
            assert r.status_code == 404, (v, headers)
            assert r.json()["error"]["code"] == "not_found"
        r = client.get(f"/media/{sid}/{v}", headers=bearer(owner))
        assert r.status_code == 200
        assert r.headers["cache-control"] == "private, no-store"


def test_public_media(client):
    owner = login(client, "Alice")
    png = make_png(100, 50)
    sid = upload(client, owner, png, public=True).json()["id"]
    types = {"thumb.png": "image/png", "thumb.webp": "image/webp", "view.webp": "image/webp", "original.png": "image/png"}
    for v, ctype in types.items():
        r = client.get(f"/media/{sid}/{v}")
        assert r.status_code == 200
        assert r.headers["content-type"] == ctype
        assert r.headers["cache-control"] == "public, max-age=300"
        assert r.headers["etag"]
        assert r.headers["x-content-type-options"] == "nosniff"
    assert client.get(f"/media/{sid}/original.png").content == png


def test_media_bad_paths(client):
    owner = login(client, "Alice")
    sid = upload(client, owner, public=True).json()["id"]
    for path in [f"/media/{sid}/secret.txt", f"/media/{sid}/..%2f..%2fdb.sqlite3", "/media/..%2fdb.sqlite3/original.png",
                 f"/media/{sid.upper()}/original.png", "/media/abc/original.png", f"/media/{sid}/../../db.sqlite3"]:
        assert client.get(path).status_code == 404, path


def test_patch_permissions(client):
    owner = login(client, "Alice")
    other = login(client, "Bob")
    sid = upload(client, owner, public=False).json()["id"]

    assert client.patch(f"/api/v1/screenshots/{sid}", json={"public": True}).status_code == 401
    # Private: it does not exist for others.
    assert client.patch(f"/api/v1/screenshots/{sid}", json={"public": True}, headers=bearer(other)).status_code == 404

    r = client.patch(f"/api/v1/screenshots/{sid}", json={"public": True, "caption": "The first mech"}, headers=bearer(owner))
    assert r.status_code == 200
    assert r.json()["public"] is True and r.json()["caption"] == "The first mech"
    assert client.get(f"/api/v1/screenshots/{sid}").status_code == 200
    assert client.get(f"/media/{sid}/thumb.webp").status_code == 200

    # Public: others can see it but not change it.
    r = client.patch(f"/api/v1/screenshots/{sid}", json={"caption": "mine!"}, headers=bearer(other))
    assert r.status_code == 403
    assert r.json()["error"]["code"] == "forbidden"

    # Caption only: public unchanged. A null caption removes it.
    r = client.patch(f"/api/v1/screenshots/{sid}", json={"caption": None}, headers=bearer(owner))
    assert r.json()["caption"] is None and r.json()["public"] is True
    r = client.patch(f"/api/v1/screenshots/{sid}", json={}, headers=bearer(owner))
    assert r.status_code == 200 and r.json()["public"] is True

    assert client.patch(f"/api/v1/screenshots/{sid}", json={"caption": "x" * 201}, headers=bearer(owner)).status_code == 400
    assert client.patch(f"/api/v1/screenshots/{sid}", json={"public": None}, headers=bearer(owner)).status_code == 400
    assert client.patch(f"/api/v1/screenshots/{sid}", json={"public": "no"}, headers=bearer(owner)).status_code == 400

    # Private again: gone for others.
    client.patch(f"/api/v1/screenshots/{sid}", json={"public": False}, headers=bearer(owner))
    assert client.get(f"/api/v1/screenshots/{sid}").status_code == 404
    assert client.get(f"/media/{sid}/thumb.webp").status_code == 404
    assert client.patch("/api/v1/screenshots/missing000000", json={}, headers=bearer(owner)).status_code == 404


def test_delete_by_owner_removes_files(client):
    owner = login(client, "Alice")
    sid = upload(client, owner, public=True).json()["id"]
    folder = client.settings.media_dir / sid
    assert len(list(folder.iterdir())) == 4
    r = client.delete(f"/api/v1/screenshots/{sid}", headers=bearer(owner))
    assert r.status_code == 204
    assert not folder.exists()
    assert client.get(f"/api/v1/screenshots/{sid}", headers=bearer(owner)).status_code == 404
    assert client.get(f"/media/{sid}/original.png").status_code == 404
    assert client.get("/api/v1/me", headers=bearer(owner)).json()["usedBytes"] == 0
    assert client.delete(f"/api/v1/screenshots/{sid}", headers=bearer(owner)).status_code == 404


def test_delete_by_other_and_admin(make_client):
    admin_uuid = player_uuid("Admin")
    client = make_client(admin_uuids=frozenset({admin_uuid}))
    owner = login(client, "Alice")
    other = login(client, "Bob")
    admin = login(client, "Admin")
    public_id = upload(client, owner, public=True).json()["id"]
    private_id = upload(client, owner, public=False).json()["id"]

    assert client.delete(f"/api/v1/screenshots/{public_id}").status_code == 401
    assert client.delete(f"/api/v1/screenshots/{public_id}", headers=bearer(other)).status_code == 403
    assert client.delete(f"/api/v1/screenshots/{private_id}", headers=bearer(other)).status_code == 404
    assert client.get(f"/api/v1/screenshots/{public_id}").status_code == 200

    # The administrator can delete anything, private ones included, but not edit.
    assert client.patch(f"/api/v1/screenshots/{public_id}", json={"caption": "x"}, headers=bearer(admin)).status_code == 403
    assert client.delete(f"/api/v1/screenshots/{public_id}", headers=bearer(admin)).status_code == 204
    assert client.delete(f"/api/v1/screenshots/{private_id}", headers=bearer(admin)).status_code == 204
    assert not (client.settings.media_dir / public_id).exists()
    assert not (client.settings.media_dir / private_id).exists()
    assert client.get("/api/v1/me", headers=bearer(owner)).json()["count"] == 0
