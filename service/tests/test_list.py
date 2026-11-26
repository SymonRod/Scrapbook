from conftest import bearer, login, make_png, upload


def seed(client):
    a = login(client, "Alice")
    b = login(client, "Bob")
    created = []
    # 5 screenshots by Alice (3 public), 2 by Bob (1 public); two share the same takenAt.
    specs = [
        (a, "2026-11-20T10:00:00Z", True),
        (a, "2026-11-21T10:00:00Z", False),
        (a, "2026-11-22T10:00:00Z", True),
        (a, "2026-11-22T10:00:00Z", True),
        (a, "2026-11-23T10:00:00Z", False),
        (b, "2026-11-24T10:00:00Z", True),
        (b, "2026-11-25T10:00:00Z", False),
    ]
    for token, taken, public in specs:
        r = upload(client, token, make_png(), takenAt=taken, public=public)
        assert r.status_code == 201
        created.append(r.json())
    return a, b, created


def collect(client, params, headers=None):
    items, cursor, pages = [], None, 0
    while True:
        q = dict(params)
        if cursor:
            q["cursor"] = cursor
        r = client.get("/api/v1/screenshots", params=q, headers=headers or {})
        assert r.status_code == 200, r.text
        data = r.json()
        assert len(data["items"]) <= q.get("limit", 40)
        items += data["items"]
        pages += 1
        cursor = data["nextCursor"]
        if cursor is None:
            return items, pages


def expected_order(items):
    return sorted(items, key=lambda s: (s["takenAt"], s["id"]), reverse=True)


def test_public_scope_paginated(client):
    a, b, created = seed(client)
    items, pages = collect(client, {"limit": 2})
    public = [s for s in created if s["public"]]
    assert [s["id"] for s in items] == [s["id"] for s in expected_order(public)]
    assert pages == 2
    assert all(s["public"] for s in items)
    # Default with no parameters: everything on one page.
    r = client.get("/api/v1/screenshots").json()
    assert len(r["items"]) == 4 and r["nextCursor"] is None


def test_public_scope_owner_filter(client):
    a, b, created = seed(client)
    bob = created[-1]["owner"]["uuid"]
    items, _ = collect(client, {"owner": bob, "limit": 1})
    assert [s["id"] for s in items] == [created[5]["id"]]
    assert client.get("/api/v1/screenshots", params={"owner": "not-a-uuid"}).status_code == 400


def test_mine_scope(client):
    a, b, created = seed(client)
    items, pages = collect(client, {"scope": "mine", "limit": 2}, bearer(a))
    mine = created[:5]
    assert [s["id"] for s in items] == [s["id"] for s in expected_order(mine)]
    assert pages == 3
    assert any(not s["public"] for s in items)
    # Without a token: 401.
    assert client.get("/api/v1/screenshots", params={"scope": "mine"}).status_code == 401
    # owner only with scope=public.
    assert client.get("/api/v1/screenshots", params={"scope": "mine", "owner": created[0]["owner"]["uuid"]},
                      headers=bearer(a)).status_code == 400


def test_bad_params(client):
    assert client.get("/api/v1/screenshots", params={"limit": 0}).status_code == 400
    assert client.get("/api/v1/screenshots", params={"limit": 101}).status_code == 400
    assert client.get("/api/v1/screenshots", params={"scope": "everyone"}).status_code == 400
    r = client.get("/api/v1/screenshots", params={"cursor": "rotto!!"})
    assert r.status_code == 400
    assert r.json()["error"]["code"] == "bad_request"


def test_players(client):
    a, b, created = seed(client)
    r = client.get("/api/v1/players")
    assert r.status_code == 200
    items = r.json()["items"]
    assert [(p["name"], p["publicCount"]) for p in items] == [("Alice", 3), ("Bob", 1)]
    # Players with only private screenshots are not listed.
    c = login(client, "Carol")
    upload(client, c, make_png(), public=False)
    assert len(client.get("/api/v1/players").json()["items"]) == 2
