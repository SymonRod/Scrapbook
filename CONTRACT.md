# Scrapbook: contract between the mod and the service

Scrapbook lets the players of a Minecraft server share their screenshots. One
NeoForge 1.21.1 mod (`scrapbook`, folder `mod/`) with two sides:

- **Client**: uploads screenshots and shows the gallery in game
  (`tech.serod.scrapbook.client`, with the Minecraft-free API client in
  `tech.serod.scrapbook.api`).
- **Service**: on a dedicated server the same jar runs the HTTP API, the on-disk
  storage and the web gallery inside the Minecraft server process
  (`tech.serod.scrapbook.server`, plain Java with no Minecraft classes, started
  and stopped by `tech.serod.scrapbook.neoforge.ScrapbookServerMod`). It never
  runs on the integrated (single player or LAN) server.

The two sides talk over HTTP only, never over the game connection: the mod is
optional on both sides (a client with it can join a server without it and the
other way round). This file is the source of truth for the interface between
them: whoever changes something here must change both sides.

Everything is written in English (code, comments, logs, docs, default texts).
Italian is shipped as a translation (`it_it` in the mod, browser language on the web).
Nothing in the code may be specific to one server: addresses and names come
from configuration.

## General rules

- API base: `<base>/api/v1`. `<base>` is a configuration entry in the mod.
- UTF-8 JSON, camelCase field names, ISO 8601 UTC dates (`2026-11-26T20:15:03Z`).
- UUIDs always dashed and lowercase.
- Authentication: `Authorization: Bearer <token>`. Where it says "optional",
  a request without a token sees only what is public.
- The web gallery has no login: it shows public screenshots only. If a login is
  ever put in front of it (reverse proxy), `/api/` and `/media/` must be excluded
  or the mod stops working.
- The service is mounted at the root of its host name, not under a sub-path.
- The mod accepts an `https://` `baseUrl` only; `http://` is allowed for loopback
  addresses (`localhost`, `127.0.0.1`, `[::1]`) for development.

### Errors

A fitting HTTP status and this body:

```json
{"error": {"code": "quota_exceeded", "message": "Human readable text in English"}}
```

| Status | `code` | When |
|---|---|---|
| 400 | `bad_request` | Invalid body or parameters |
| 401 | `unauthorized` | Missing, expired or invalid token |
| 403 | `forbidden` | The screenshot is not yours |
| 403 | `player_not_allowed` | The player has never played on the server |
| 404 | `not_found` | It does not exist, or it is private and you are not the owner |
| 413 | `too_large` | File over the limit, or a JSON body over 64 KiB |
| 413 | `quota_exceeded` | The player's space is used up |
| 415 | `unsupported_media` | Not a valid PNG |
| 429 | `rate_limited` | Too many uploads per player, or too many authentication requests per IP address (`Retry-After` header) |
| 502 | `session_unavailable` | Mojang's session server is not answering: retry later |
| 503 | `unavailable` | The service is overloaded or stopping (`Retry-After` header): retry later |

An invalid or expired token gives 401 even where authentication is optional (so
the mod redoes the handshake); the exception is `/media/`, where it counts as
anonymous. The upload rate limit counts every attempt, duplicates included: a
client uploading many files in a row (the old screenshots) must honour
`Retry-After` and resume. The mod shows the `code` through its own translated
texts, not the `message`.

## Authentication

The same handshake as an `online-mode` Minecraft server, with no password.

1. `POST /api/v1/auth/challenge`

   ```json
   {"username": "Steve"}
   ```
   Response 200:
   ```json
   {"serverId": "<40 random lowercase hex characters>", "expiresIn": 60}
   ```

2. The mod checks that `serverId` matches `^[0-9a-f]{40}$` (otherwise it stops)
   and computes `joinHash` = lowercase hex SHA-1 of the UTF-8 string
   `"scrapbook:" + serverId`. It then calls
   `Minecraft.getInstance().getMinecraftSessionService().joinServer(uuid, accessToken, joinHash)`.
   The derivation matters: the mod never passes a value chosen by the service to
   `joinServer`, so a hostile or impersonated service cannot make the player
   "join" a real Minecraft server on its behalf.

3. `POST /api/v1/auth/verify`

   ```json
   {"username": "Steve", "serverId": "<the one from step 1>"}
   ```
   The service calls
   `GET https://sessionserver.mojang.com/session/minecraft/hasJoined?username=…&serverId=<joinHash>`
   with the same `joinHash` derived from the `serverId`
   (200 with `id` and `name` = identity confirmed; 204 = rejected → 401). Each
   `serverId` is valid once. Then it checks that the UUID is among the allowed
   players (see Configuration). A player who has authenticated once stays
   allowed even after dropping out of `usercache.json`. Response 200:

   ```json
   {
     "token": "<opaque>",
     "expiresAt": "2026-12-26T20:15:03Z",
     "player": {"uuid": "…", "name": "Steve"}
   }
   ```

The mod keeps the token in memory and on disk (a file in the config folder, not
in the `.toml`), and on a 401 redoes the handshake once and repeats the request.

**Development mode.** With `authInsecure = true` step 3 does not call
Mojang and accepts any name, with Minecraft's offline UUID
(`UUID.nameUUIDFromBytes("OfflinePlayer:<name>")`). It exists for development
clients, which have no Mojang session. Off by default; when it is on the service
logs a very visible warning at startup. If `joinServer` fails the mod still goes
on to step 3: against a normal service it will get a 401.

## The `Screenshot` object

```json
{
  "id": "k3v9x2m4q7tz",
  "owner": {"uuid": "…", "name": "Steve"},
  "public": false,
  "caption": null,
  "takenAt": "2026-11-26T20:15:03Z",
  "uploadedAt": "2026-11-26T20:15:05Z",
  "width": 1920,
  "height": 1080,
  "sizeBytes": 3482211,
  "world": {
    "dimension": "minecraft:overworld",
    "x": -2662.5, "y": 136.0, "z": 2433.5,
    "yaw": 12.5, "pitch": -4.0,
    "biome": "minecraft:cherry_grove"
  },
  "urls": {
    "thumbPng": "/media/k3v9x2m4q7tz/thumb.png",
    "thumbJpeg": "/media/k3v9x2m4q7tz/thumb.jpg",
    "viewJpeg": "/media/k3v9x2m4q7tz/view.jpg",
    "original": "/media/k3v9x2m4q7tz/original.png"
  }
}
```

- `id`: random, unguessable, `[a-z0-9]` only, at least 12 characters.
- `caption`: optional text, 200 characters at most. The service removes `§`
  (Minecraft formatting codes) and rejects control characters.
- `world`: `null` for old screenshots uploaded from the folder; `biome` may be
  missing. `owner.name` is the last name the service has seen.
- `urls`: paths relative to `<base>`. Until version 1.0 of the mod the web
  variants were WebP (`thumbWebp`, `viewWebp`); they are JPEG now, because the
  JDK has no WebP encoder. The mod only uses `thumbPng` and `original`.

## Endpoints

### `GET /api/v1/health`
`{"status": "ok"}`. No authentication.

### `GET /api/v1/me` (authentication required)

```json
{
  "player": {"uuid": "…", "name": "Steve"},
  "count": 42,
  "usedBytes": 151234567,
  "quotaBytes": 5368709120,
  "maxUploadBytes": 26214400
}
```

### `POST /api/v1/screenshots` (authentication required)

`multipart/form-data` with two parts:

- `file`: the PNG, exactly as the game saved it.
- `meta`: a JSON string:

  ```json
  {
    "takenAt": "2026-11-26T20:15:03Z",
    "public": false,
    "caption": null,
    "world": { "dimension": "…", "x": 0, "y": 0, "z": 0, "yaw": 0, "pitch": 0, "biome": "…" }
  }
  ```
  `takenAt` is required; `public` (default `false`), `caption` and `world` are optional.

Response **201** with the `Screenshot`. If the same player already uploaded an
identical file (same SHA-256) it answers **200** with the existing `Screenshot`,
unchanged: re-uploading the old screenshots folder creates no duplicates.

The service checks that it really is a decodable PNG, reads its size and builds
the variants (see Media) before answering. Before anything is decoded the PNG
header is checked: at most 40 million pixels, at most 16384 pixels per side, a
long side at most 8 times the short one, and at most as many bytes to inflate
as an 8-bit RGBA image of the maximum size (so 16-bit images may have half the
pixels); every chunk checksum is verified and metadata is bounded (4 MiB in
all, compressed text and ICC profiles counted inflated). Anything else is a 415.
Large images are subsampled while decoding (at most twice the `view.jpg` size
per axis, and a decoded raster of at most 33 MB), so any accepted upload needs
about 45 MB of heap at most. Images are processed one at a time on a single
thread.

### `GET /api/v1/screenshots` (authentication optional)

Parameters:

| Name | Values | Notes |
|---|---|---|
| `scope` | `public` (default), `mine` | `mine` needs the token and includes private ones |
| `owner` | UUID | Only with `scope=public`: filter by player |
| `limit` | 1–100, default 40 | |
| `cursor` | opaque string | `nextCursor` of the previous page |

Order: `takenAt` descending (ties: `id` descending). Response:

```json
{"items": [ /* Screenshot */ ], "nextCursor": "…or null"}
```

### `GET /api/v1/screenshots/{id}` (authentication optional)
The `Screenshot`. 404 if it is private and the caller is not the owner.

### `PATCH /api/v1/screenshots/{id}` (owner only)

```json
{"public": true, "caption": "The first mech"}
```
Both fields optional; `"caption": null` removes it. Answers with the updated `Screenshot`.

### `DELETE /api/v1/screenshots/{id}` (owner or administrator)
204. The files are deleted too.

### `GET /api/v1/players` (no authentication)
Players with at least one public screenshot, for filters:

```json
{"items": [{"uuid": "…", "name": "Steve", "publicCount": 12}]}
```

### `GET /api/v1/players/{uuid}/avatar.png` (no authentication)
The player's face as a 64×64 PNG: the 8×8 face of the skin with the hat layer on
top, scaled without smoothing. The service builds it from the skin published by
Mojang (session server profile → `textures.minecraft.net`), keeps it on disk and
refreshes it at most once a day; the browser never contacts Mojang. If the skin
cannot be obtained it serves the last one it has, or a neutral placeholder: this
endpoint always answers 200 with an image for a well-formed UUID, known or not
(400 otherwise), and never fetches anything for a UUID that is not a player of
this service. `Cache-Control: public, max-age=3600`. Used by the web gallery
next to the player's name; the mod uses the game's own skin rendering.

### `GET /api/v1/integrations` (no authentication)
Where the web gallery can send the reader, for its "Show on map" link:

```json
{"blueMap": {"url": "https://map.example.com",
             "maps": {"minecraft:overworld": "world", "minecraft:the_nether": "world_the_nether"}}}
```

`blueMap` is `null` unless `blueMapUrl` is set (and is an `http://` or `https://`
address). `maps` is BlueMap's map id for each dimension; the service knows it only while
BlueMap is loaded, so it is empty before BlueMap has started and after it was
disabled, and the gallery shows no link for a dimension that is not listed. If several
BlueMap maps show the same dimension, the first one BlueMap lists is used. `Cache-Control:
public, max-age=30`.

## Media

`GET /media/{id}/{variant}`:

| Variant | Content | Used by |
|---|---|---|
| `thumb.png` | PNG, fitted in 384×216, aspect ratio kept | mod (grid) |
| `thumb.jpg` | same, JPEG (quality 80) | web |
| `view.jpg` | JPEG (quality 85) fitted in 1920×1080 | web |
| `original.png` | the uploaded file, byte for byte | mod (full screen), download |

Variants are never enlarged; downscaling is an area average. Screenshots
migrated from the Python service come with WebP variants only: the service
builds the missing JPEG ones in the background when it starts (and deletes the
old `.webp` files), and builds a variant on the spot when it is requested
before that.

- Public screenshot: no authentication. Private: the owner's token, otherwise 404.
- Public: `Cache-Control: public, max-age=300` plus an `ETag` (conditional
  requests answer 304). The content of an `id` never changes, but its visibility
  can: a short lifetime keeps a screenshot made private or deleted from being
  served by caches for long. Private: `Cache-Control: private, no-store`.
- The mod uses PNG because Minecraft's `NativeImage` reads nothing else.
- `Cross-Origin-Resource-Policy`: every response of the service carries `same-origin`,
  except the media of a **public** screenshot (200 and 304), which carries
  `cross-origin` so that other sites can embed it: the BlueMap page shows the thumbnails in
  its marker popups. Private media (and every 404) stays `same-origin`.

## Web gallery

`GET /` serves a single page (static files of the service) that uses the same
API: grid of public screenshots, newest first, filter by player, large view with
author, date, dimension and coordinates, link to the original, progressive
loading. When `blueMapUrl` is set and BlueMap knows the dimension of a screenshot
(`/api/v1/integrations`), the large view also has a "Show on map" link (see BlueMap). Read-only. Texts in English, with an Italian translation chosen from
the browser language. The page title comes from the `title` setting. The files
ship in the jar under `scrapbook-web/` (outside `assets/`, so the client's
resource manager never sees them) and are served at `/` and `/static/`.

## Service limits and configuration

The service reads `config/scrapbook-server.toml` on the dedicated server (a
NeoForge configuration file of type COMMON, registered only on a dedicated
server, so clients never create it; it is read when the server has started, so
a change needs a server restart):

| Key | Default | Meaning |
|---|---|---|
| `enabled` | `true` | Run the service with the Minecraft server |
| `port` | `8102` | TCP port of the HTTP service |
| `bindAddress` | `0.0.0.0` | Address to listen on: every interface by default (needed in containers); `127.0.0.1` when the reverse proxy runs on the same machine, otherwise let only the proxy reach the port |
| `dataDir` | `scrapbook` | Storage folder, relative to the server folder unless absolute: `store/` and `media/` |
| `title` | `Scrapbook` | Title shown by the web gallery |
| `restrictToKnownPlayers` | `true` | Only players listed in `usercache.json` (or who authenticated before) can authenticate; re-read when it changes. `false`: anyone with a Minecraft account |
| `usercache` | empty | The `usercache.json` to read; empty means the server's own |
| `adminUuids` | `[]` | UUIDs that may delete any screenshot |
| `maxUploadMb` | `25` | Largest file |
| `quotaMb` | `5120` | Space per player (sum of the originals) |
| `ratePerMinute` | `30` | Uploads per minute per player |
| `authRatePerMinute` | `20` | Authentication requests (challenge and verify together) per minute per client IP address |
| `tokenDays` | `30` | Token lifetime |
| `trustedProxies` | `["127.0.0.1", "::1"]` | Addresses or CIDR ranges of reverse proxies whose `X-Forwarded-For` is trusted. A proxy on another host or container must be listed, or every player counts as the same client for `authRatePerMinute` |
| `publicUrl` | empty | External address of the gallery, for integrations (e.g. map markers) |
| `blueMapUrl` | empty | External address of BlueMap, for the gallery's "Show on map" link |
| `blueMapMarkers` | `true` | BlueMap integration: markers for public screenshots (only if BlueMap is installed) |
| `blueMapMarkerSetLabel` | `Scrapbook` | Name of the marker set in the BlueMap menu |
| `blueMapMarkersDefaultHidden` | `false` | The marker set starts switched off in the BlueMap menu |
| `sessionUrl` | `https://sessionserver.mojang.com` | Session server base (tests use a fake one) |
| `authInsecure` | `false` | Development mode, see Authentication |

The client IP address is taken from `X-Forwarded-For` only when the request
comes from a trusted proxy: the right-most address in the header that is not
itself a trusted proxy. The service speaks plain HTTP; since the mod requires
`https://`, it always sits behind a TLS reverse proxy in production.

The environment variables of the Python service are gone (`SCRAPBOOK_DATA_DIR`,
`SCRAPBOOK_TITLE`, `SCRAPBOOK_USERCACHE`, `SCRAPBOOK_ADMIN_UUIDS`,
`SCRAPBOOK_MAX_UPLOAD_MB`, `SCRAPBOOK_QUOTA_MB`, `SCRAPBOOK_RATE_PER_MINUTE`,
`SCRAPBOOK_AUTH_RATE_PER_MINUTE`, `SCRAPBOOK_TOKEN_DAYS`,
`SCRAPBOOK_SESSION_URL`, `SCRAPBOOK_AUTH_INSECURE`, and uvicorn's
`FORWARDED_ALLOW_IPS`): each has the key of the same meaning above.

Every request body is capped at 64 KiB, except the screenshot upload, which has
its own limit; both are enforced while the body is read. When a declared
`Content-Length` is over the limit, the service reads (and discards) the body
before answering 413 only up to a bound (twice the limit; 4 MiB for JSON routes
with a valid token), so that the client sees the 413; beyond it the connection
is closed. Anonymous clients can never make it read more than 128 KiB. Uploads are streamed
to a temporary file in the data folder, never held in memory.

**Storage.** Metadata lives in JSON files under `store/` (`players.json`,
`tokens.json`, `avatars.json`, one `screenshots/<id>.json` per screenshot),
loaded into memory at startup and rewritten atomically (temporary file, flush,
rename) on every change, so a crash never leaves a broken file. Media files sit
behind an interface (`save`, `open`, `delete` by key) with a filesystem
implementation only (`media/<id>/<variant>`, avatars in `media/avatars/`): S3
can be added later without touching the rest. Tokens are stored as SHA-256
hashes only. `tools/migrate_from_python_service.py` converts the data folder of
the old Python service (its `db.sqlite3`), keeping players, screenshots, tokens
and avatar records; the service refuses to start on a folder that still has
only the old database.

**Threads.** Nothing runs on the Minecraft server thread: the service starts
after the server has started, on its own daemon threads: a small HTTP pool with
a bounded queue (when it is full the request gets 503), one image thread (every
decode and encode, so at most one core and a bounded amount of heap), two
threads for avatar fetches, one for integration events and one HTTP watchdog.
Thread priorities are not relied on (the JVM ignores them on Linux by
default): the protection of the game is that the CPU-heavy work is confined to
one thread, and the rebuild of migrated variants at startup pauses after each
screenshot for twice as long as it took (at most a third of one core). It stops
when the server stops, within a few seconds at most.

**Slow clients.** The JDK HTTP server has no timeouts of its own, so the service
watches every exchange: the request line and headers must arrive within 20 s;
while the body is read or the response written, a client that moves less than
8 KiB/s during three 10 s periods in a row in which the worker was waiting on
it is disconnected (a slow but steady upload is not); closing an exchange must
end within 15 s. Only time spent waiting on the network counts, never the
service's own work. A reverse proxy that buffers requests and responses (nginx
and Caddy do by default) absorbs slow clients before they reach the service.

**Integration hooks** (for server-side integrations such as map markers):
`ScrapbookServer.addListener(ScreenshotListener)` is notified, on a dedicated
service thread, when a screenshot becomes public, stops being public, is
deleted, or a public one changes caption;
`ScrapbookServer.publicScreenshotsWithWorld()` lists the public screenshots
that have `world` data (an immutable snapshot, replaced after every change and
read without any lock: it never blocks). Listener events are queued (10,000 at
most); if a listener falls that far behind, further events are dropped with a
log line and, once the backlog is gone, `ScreenshotListener.eventsLost()` asks
it to rebuild from that list. The running service is
`ScrapbookServerMod.service()`. `ScrapbookServer.setBlueMapMaps(...)` is how the BlueMap
integration tells the service which map shows which dimension (see BlueMap).

## BlueMap

Optional integration on the dedicated server (`neoforge/BlueMapIntegration`; the only
class that touches BlueMap types, loaded only when `ModList.isLoaded("bluemap")`, declared
as an optional dependency of the server side, with version range `*`: FML refuses to
load when an installed optional dependency is outside its range, so no version is ever
excluded there). Built against BlueMapAPI 2.7.x (the API of BlueMap 5.x), compile time
only. If the BlueMap classes cannot be linked it logs one line and the markers are off;
Scrapbook is unaffected. `blueMapMarkers = false` switches
it off.

**Markers.** On every BlueMap map whose world shows the dimension of a screenshot
(BlueMap's world id is `<save folder>#<dimension id>`) there is a marker set `scrapbook`
(label `blueMapMarkerSetLabel`, toggleable in the map menu) with one POI marker per
public screenshot that has `world` data, at its x, y, z, with the screenshot id as marker
id. Markers do not depend on rendering: they are served with BlueMap's live data
(`/maps/<map id>/live/markers.json`), which BlueMap caches for about 10 seconds, so a
change shows up on the map within that time. The set is rebuilt from
`publicScreenshotsWithWorld()` whenever BlueMap enables (start, `/bluemap reload`), and kept
in step through the listener while it runs (published, unpublished, deleted, caption
changed). Either mod may start first: `BlueMapAPI.onEnable` calls back at once if BlueMap
is already running.

**Popup** (the marker's `detail`, HTML, all user text escaped): the thumbnail
(`<publicUrl>/media/<id>/thumb.jpg`) linked to the full image (`view.jpg`), the caption in
bold, "by <author> · <date> UTC", and links "Full image" and "Open in the gallery"
(`<publicUrl>/#<id>`). The marker label is the caption, or "Screenshot by <author>"
(60 characters at most, no angle brackets). The popup texts are English.

**Without `publicUrl`** (empty or not `http(s)`) the map page cannot reach the images:
the popups are text only (caption, author, date), without picture or links, and one
warning is logged at startup.

**"Show on map" link** in the gallery's large view:
`<blueMapUrl>/#<map id>:<x>:<y>:<z>:60:0:0.8:0:0:perspective` (BlueMap 5's address format
`#map:x:y:z:distance:rotation:angle:tilt:ortho:mode`; x, y and z rounded to one decimal),
with the map id for the dimension from `/api/v1/integrations`. No link when the dimension
has no map, BlueMap is not loaded, `blueMapUrl` is not set, or the map id contains
characters other than letters, digits, `_`, `.` and `-` (BlueMap does not decode the
address).

## Mod behaviour

- **After every screenshot** (F2), if automatic upload is on and the game is
  connected to one of the configured `serverAddresses` (any multiplayer server
  if the list is empty): upload in the background, never on the render thread. When done,
  a toast "Screenshot uploaded" and a chat message with the clickable actions
  `[Publish]` and `[Open gallery]`. On failure the toast says so and the
  screenshot stays queued for another attempt; the local file is never touched.
- **Xaero's Minimap (optional, any version: one the integration cannot use only
  switches it off).** If it is installed and the player is in a world on the
  configured server (the same rule as automatic uploads: `serverAddresses`, never in
  single player), the viewer of a screenshot
  with `world` data has an "Add waypoint" button: it creates a waypoint named after
  the caption (or the owner), at the screenshot's position, in the waypoint world of
  its dimension. If Xaero has no such world yet (a dimension never visited on this
  server) or its API fails, nothing is added and the position is shown in chat.
- **In single player, or on another server,** there is no automatic upload; the
  manual one remains.
- **Upload queue.** An entry is dropped only when `POST /screenshots` itself
  answers 400, 413 or 415, or the local file is gone. Anything else (handshake
  failures, 401, 403 `player_not_allowed`, 404, 405, 5xx, network errors) pauses
  the whole queue with growing delays and makes a single attempt per pause, not
  one per entry. The queue holds 500 entries at most (the oldest are dropped).
- **Not configured:** with an empty `baseUrl` the mod does nothing on its own,
  and the gallery screen explains how to set it.
- **Gallery screen** (configurable key, default `G`, category "Scrapbook"):
  tabs "Mine" and "Everyone", thumbnail grid with progressive loading and disk
  cache, full screen view with author (skin head), date, dimension and
  coordinates, buttons Publish / Make private, Delete (with confirmation), and in
  the "Mine" tab the button "Upload old screenshots" that sends the content of
  the `screenshots/` folder.
- **Style:** vanilla widgets and sprites, so it follows resource packs.
- **Client configuration** (`config/scrapbook-client.toml`, created on clients only): `baseUrl` (default
  empty), `serverAddresses` (list of Minecraft server host names or addresses,
  default empty; compared case-insensitively, port ignored), `autoUpload`
  (default `true`), `shareByDefault` (default `false`: new screenshots start
  private).
- **Languages:** `en_us` (source) and `it_it`.

## Later (not in this version)

Chat announcement over RCON when someone publishes, and "take me there" from the
gallery. The `world` data is already stored for this.
