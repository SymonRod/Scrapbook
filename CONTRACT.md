# Scrapbook: contract between the mod and the service

Scrapbook lets the players of a Minecraft server share their screenshots. Two components:

- `service/`: HTTP API, on-disk storage and web gallery (Python, FastAPI).
- `mod/`: **client-only** NeoForge 1.21.1 mod (`scrapbook`) that uploads
  screenshots and shows the gallery in game.

No mod runs on the Minecraft server. This file is the source of truth for the
interface between the two: whoever changes something here must change both sides.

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

**Development mode.** With `SCRAPBOOK_AUTH_INSECURE=1` step 3 does not call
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
    "thumbWebp": "/media/k3v9x2m4q7tz/thumb.webp",
    "viewWebp": "/media/k3v9x2m4q7tz/view.webp",
    "original": "/media/k3v9x2m4q7tz/original.png"
  }
}
```

- `id`: random, unguessable, `[a-z0-9]` only, at least 12 characters.
- `caption`: optional text, 200 characters at most. The service removes `§`
  (Minecraft formatting codes) and rejects control characters.
- `world`: `null` for old screenshots uploaded from the folder; `biome` may be
  missing. `owner.name` is the last name the service has seen.
- `urls`: paths relative to `<base>`.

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
the variants (see Media) before answering.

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

## Media

`GET /media/{id}/{variant}`:

| Variant | Content | Used by |
|---|---|---|
| `thumb.png` | PNG, fitted in 384×216, aspect ratio kept | mod (grid) |
| `thumb.webp` | same, WebP | web |
| `view.webp` | WebP fitted in 1920×1080 | web |
| `original.png` | the uploaded file, byte for byte | mod (full screen), download |

- Public screenshot: no authentication. Private: the owner's token, otherwise 404.
- Public: `Cache-Control: public, max-age=300` plus an `ETag` (conditional
  requests answer 304). The content of an `id` never changes, but its visibility
  can: a short lifetime keeps a screenshot made private or deleted from being
  served by caches for long. Private: `Cache-Control: private, no-store`.
- The mod uses PNG because Minecraft's `NativeImage` reads nothing else.

## Web gallery

`GET /` serves a single page (static files of the service) that uses the same
API: grid of public screenshots, newest first, filter by player, large view with
author, date, dimension and coordinates, link to the original, progressive
loading. Read-only. Texts in English, with an Italian translation chosen from
the browser language. The page title comes from `SCRAPBOOK_TITLE`.

## Service limits and configuration

Environment variables:

| Variable | Default | Meaning |
|---|---|---|
| `SCRAPBOOK_DATA_DIR` | `/data` | Storage: `db.sqlite3` and `media/` |
| `SCRAPBOOK_TITLE` | `Scrapbook` | Title shown by the web gallery |
| `SCRAPBOOK_USERCACHE` | empty | Path of the Minecraft server's `usercache.json` (mounted read-only). If set, only players listed there can authenticate; re-read when it changes. If empty, anyone with a Minecraft account |
| `SCRAPBOOK_ADMIN_UUIDS` | empty | Comma separated UUIDs that may delete any screenshot |
| `SCRAPBOOK_MAX_UPLOAD_MB` | `25` | Largest file |
| `SCRAPBOOK_QUOTA_MB` | `5120` | Space per player (sum of the originals) |
| `SCRAPBOOK_RATE_PER_MINUTE` | `30` | Uploads per minute per player |
| `SCRAPBOOK_AUTH_RATE_PER_MINUTE` | `20` | Authentication requests (challenge and verify together) per minute per client IP address |
| `SCRAPBOOK_TOKEN_DAYS` | `30` | Token lifetime |
| `SCRAPBOOK_SESSION_URL` | `https://sessionserver.mojang.com` | Session server base (tests use a fake one) |
| `SCRAPBOOK_AUTH_INSECURE` | `0` | Development mode, see Authentication |

The client IP address is taken from `X-Forwarded-For` only when the request
comes from a trusted proxy (uvicorn's `FORWARDED_ALLOW_IPS`, default loopback
only; set it to the reverse proxy's address).

Storage sits behind an interface (`save`, `open`, `delete` by key) with a
filesystem implementation only: S3 can be added later without touching the rest.
Tokens are kept in the database as hashes only.

## Mod behaviour

- **After every screenshot** (F2), if automatic upload is on and the game is
  connected to one of the configured `serverAddresses` (any multiplayer server
  if the list is empty): upload in the background, never on the render thread. When done,
  a toast "Screenshot uploaded" and a chat message with the clickable actions
  `[Publish]` and `[Open gallery]`. On failure the toast says so and the
  screenshot stays queued for another attempt; the local file is never touched.
- **Xaero's Minimap (optional).** If it is installed, the viewer of a screenshot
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
- **Client configuration** (`config/scrapbook-client.toml`): `baseUrl` (default
  empty), `serverAddresses` (list of Minecraft server host names or addresses,
  default empty; compared case-insensitively, port ignored), `autoUpload`
  (default `true`), `shareByDefault` (default `false`: new screenshots start
  private).
- **Languages:** `en_us` (source) and `it_it`.

## Later (not in this version)

Chat announcement over RCON when someone publishes, BlueMap markers and "take
me there" from the gallery. The `world` data is already stored for this.
