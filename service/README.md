# Scrapbook service

Backend of Scrapbook, which lets the players of a Minecraft server share their
screenshots: the API used by the client mod, on-disk storage and a read-only web
gallery. The interface is defined in [`../CONTRACT.md`](../CONTRACT.md), which
is authoritative.

Python 3.13, FastAPI, SQLite, Pillow.

```
scrapbook/service/
  scrapbook/
    app.py        routes: API v1, /media, web page
    auth.py       challenges, Mojang session server, usercache.json, tokens
    images.py     PNG validation and variants (thumb.png, thumb.webp, view.webp)
    storage.py    storage by key (save/open/delete), filesystem backend
    db.py         SQLite schema
    models.py     JSON bodies, cursors, serialization
    config.py     environment variables
    web/          web gallery (HTML, CSS, JS, no build step; English + Italian)
  tests/          pytest, with a fake session server
```

## Running locally

From `scrapbook/service/`:

```sh
python3 -m venv .venv
.venv/bin/pip install -r requirements-dev.txt
SCRAPBOOK_DATA_DIR=./data SCRAPBOOK_AUTH_INSECURE=1 \
  .venv/bin/uvicorn scrapbook.main:app --reload --port 8080
```

Then open http://localhost:8080/. With `SCRAPBOOK_AUTH_INSECURE=1` the service
does not ask Mojang and accepts any name (offline UUID): it is meant for
development clients. **Never use it in production**; the service logs a warning
at startup when it is on.

## Tests

```sh
.venv/bin/pytest
```

If your Python version gives trouble, run them in the container:

```sh
docker build -t scrapbook .
docker run --rm -u 0 -v "$PWD":/src:ro -w /src -e PYTHONDONTWRITEBYTECODE=1 \
  scrapbook sh -c "pip install -q pytest && pytest -p no:cacheprovider"
```

## Environment variables

| Variable | Default | Meaning |
|---|---|---|
| `SCRAPBOOK_DATA_DIR` | `/data` | `db.sqlite3` and `media/` |
| `SCRAPBOOK_TITLE` | `Scrapbook` | Title shown by the web gallery |
| `SCRAPBOOK_USERCACHE` | empty | The server's `usercache.json`: if set, only players listed there (or who signed in before) can sign in; re-read when it changes |
| `SCRAPBOOK_ADMIN_UUIDS` | empty | Comma separated UUIDs that may delete any screenshot |
| `SCRAPBOOK_MAX_UPLOAD_MB` | `25` | Largest file |
| `SCRAPBOOK_QUOTA_MB` | `5120` | Space per player (sum of the originals) |
| `SCRAPBOOK_RATE_PER_MINUTE` | `30` | Uploads per minute per player |
| `SCRAPBOOK_AUTH_RATE_PER_MINUTE` | `20` | Authentication requests (challenge and verify together) per minute per client IP |
| `SCRAPBOOK_TOKEN_DAYS` | `30` | Token lifetime |
| `SCRAPBOOK_SESSION_URL` | `https://sessionserver.mojang.com` | Session server (tests use a fake one) |
| `SCRAPBOOK_AUTH_INSECURE` | `0` | Development mode |
| `FORWARDED_ALLOW_IPS` | `127.0.0.1,::1` | uvicorn's own variable: proxies whose `X-Forwarded-For` is trusted (see below) |

Every request body is capped at 64 KiB, except the screenshot upload, which has
its own limit (`SCRAPBOOK_MAX_UPLOAD_MB`). Both are enforced while the body is
read, not after.

### Who may sign in

`usercache.json` is only an approximation of "players of this server": the
Minecraft server keeps at most 1000 recent profiles there, including names it
merely looked up (for example with `/whitelist add` or `/op`) without the player
ever joining. To avoid locking out regulars who drop out of the file, a player
who has signed in to Scrapbook once stays allowed for good. There is no ban
list yet: removing someone from `usercache.json` does not lock them out.

## Deploying with compose

The service must be mounted at the root of its own host name (for example
`https://scrapbook.example.com/`), not under a sub-path: the web page and the
API URLs are absolute (`/api/v1`, `/media/`, `/static/`).

Start from [`compose.example.yml`](compose.example.yml): a single service, the
storage folder as a volume, `usercache.json` mounted read-only, the container
running as UID/GID 1000 (the storage folder must belong to that user).

```sh
cp compose.example.yml compose.yml   # set paths, port, title, administrators
mkdir -p /path/to/scrapbook-data && chown 1000:1000 /path/to/scrapbook-data
docker compose up -d --build
curl -s http://localhost:8080/api/v1/health
```

Notes:

- `usercache.json` is mounted as a single file, and a bind mount follows the
  inode. The Minecraft server rewrites it in place, so changes are seen; if it
  were ever replaced through a rename, the container would need a restart (or
  mount the folder instead).
- **Client IP and the reverse proxy.** The per-IP authentication limit needs
  the real client address. uvicorn takes it from `X-Forwarded-For` only for
  requests coming from an address listed in `FORWARDED_ALLOW_IPS` (default:
  loopback only). Behind a proxy, set it to the address the proxy has as seen
  from inside the container (the Docker network gateway for a proxy on the
  host, the proxy container's IP otherwise); otherwise every player shares the
  proxy's limit. Never set it to `*` if the port is reachable without the proxy:
  clients could then forge their address. The example publishes the port on
  `127.0.0.1` only for this reason.
- **Body size on the proxy.** Also cap request bodies at the proxy, a little
  above `SCRAPBOOK_MAX_UPLOAD_MB` (e.g. Traefik's `buffering` middleware with
  `maxRequestBodyBytes`, nginx `client_max_body_size 26m`), so oversized
  requests are dropped before they reach the service.
- If you put a login in front of the gallery (reverse proxy), exclude `/api/`
  and `/media/`, or the mod stops working.
- Backup: copy the storage folder. For a consistent copy of `db.sqlite3` while
  the service runs, use `sqlite3 db.sqlite3 ".backup copy.sqlite3"`.
- The rate limits live in memory: they apply to a single process, which is how
  the container runs, and reset on restart.

## Player avatars

`GET /api/v1/players/{uuid}/avatar.png` serves the face of a player's skin as a
64×64 PNG, used by the web gallery. The service fetches the skin from Mojang
itself (session server profile, then `textures.minecraft.net`), stores the face
under `media/avatars/` and refreshes it at most once a day, so a skin change
shows up within 24 hours. Nothing is fetched for a UUID that is not a player of
this service; a generated placeholder is served instead, and also while Mojang
is unreachable. The service needs outbound HTTPS to `sessionserver.mojang.com`
and `textures.minecraft.net`.
