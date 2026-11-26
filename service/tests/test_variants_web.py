import io

import pytest
from conftest import bearer, login, make_png, upload
from PIL import Image

from scrapbook.images import contain_size


@pytest.mark.parametrize(
    "size, thumb, view",
    [
        ((1920, 1080), (384, 216), (1920, 1080)),
        ((3840, 2160), (384, 216), (1920, 1080)),
        ((2560, 1440), (384, 216), (1920, 1080)),
        ((1000, 1000), (216, 216), (1000, 1000)),  # never enlarged
        ((500, 2000), (54, 216), (270, 1080)),
        ((3440, 1440), (384, 161), (1920, 804)),
        ((200, 100), (200, 100), (200, 100)),
    ],
)
def test_variant_sizes(client, size, thumb, view):
    token = login(client, "Steve")
    png = make_png(*size)
    s = upload(client, token, png, public=True).json()
    assert (s["width"], s["height"]) == size

    def dims(variant, fmt):
        r = client.get(f"/media/{s['id']}/{variant}")
        assert r.status_code == 200
        img = Image.open(io.BytesIO(r.content))
        assert img.format == fmt
        return img.size

    assert dims("thumb.png", "PNG") == thumb
    assert dims("thumb.webp", "WEBP") == thumb
    assert dims("view.webp", "WEBP") == view
    assert client.get(f"/media/{s['id']}/original.png").content == png


def test_contain_size():
    assert contain_size(1920, 1080, (384, 216)) == (384, 216)
    assert contain_size(100, 50, (384, 216)) == (100, 50)


def test_rgba_and_palette_png(client):
    token = login(client, "Steve")
    for mode in ("RGBA", "P", "L", "LA", "I;16"):
        buf = io.BytesIO()
        Image.new(mode, (640, 360)).save(buf, "PNG")
        r = upload(client, token, buf.getvalue() + b"", public=True)
        assert r.status_code in (200, 201), (mode, r.text)


def test_web_page(client):
    r = client.get("/")
    assert r.status_code == 200
    assert r.headers["content-type"].startswith("text/html")
    assert '<html lang="en">' in r.text
    assert "<title>Scrapbook</title>" in r.text
    assert "default-src 'none'" in r.headers["content-security-policy"]
    for asset in ("/static/app.js", "/static/style.css", "/static/favicon.svg"):
        assert client.get(asset).status_code == 200, asset
    assert client.get("/static/../scrapbook/app.py").status_code == 404


def test_unknown_route_error_format(client):
    r = client.get("/api/v1/missing")
    assert r.status_code == 404
    assert r.json() == {"error": {"code": "not_found", "message": "Not found."}}


def test_web_title_is_configurable_and_escaped(make_client):
    client = make_client(title='Our <World> & "Friends"')
    r = client.get("/")
    assert "<title>Our &lt;World&gt; &amp; &quot;Friends&quot;</title>" in r.text
    assert "{{TITLE}}" not in r.text
    assert "<World>" not in r.text


def test_settings_from_env():
    from scrapbook.config import Settings

    s = Settings.from_env({
        "SCRAPBOOK_TITLE": "My Server",
        "SCRAPBOOK_MAX_UPLOAD_MB": "10",
        "SCRAPBOOK_ADMIN_UUIDS": "069A79F444E94726A5BEFCA90E38AAF5, ",
        "SCRAPBOOK_AUTH_INSECURE": "1",
        "SCRAPBOOK_SESSION_URL": "http://fake/",
    })
    assert s.title == "My Server"
    assert s.max_upload_bytes == 10 * 1024 * 1024
    assert s.admin_uuids == frozenset({"069a79f4-44e9-4726-a5be-fca90e38aaf5"})
    assert s.auth_insecure is True
    assert s.session_url == "http://fake"
    defaults = Settings.from_env({})
    assert defaults.title == "Scrapbook" and defaults.auth_insecure is False
