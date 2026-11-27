# Scrapbook: mod

Mod for NeoForge 21.1.x (Minecraft 1.21.1), mod id `scrapbook`. On clients it uploads
screenshots to a Scrapbook service and adds an in-game gallery to browse and publish them;
on a dedicated server it runs that service (HTTP API, storage, web gallery) inside the
Minecraft server. The interface between the two sides is in [`../CONTRACT.md`](../CONTRACT.md).

## Build

Java 21 is required; Gradle comes with the wrapper.

```sh
./gradlew build          # compiles, runs the tests, writes build/libs/scrapbook-<version>.jar
./gradlew test           # tests only: API client, and the service over real HTTP
./gradlew runClient      # development client (folder run/)
./gradlew runServer      # development dedicated server with the service (folder run/)
```

The same jar goes into the clients' and the server's `mods/` folder. It is optional on both
sides: a client with it can join a server without it, and the other way round (the two
sides talk over HTTP only).

## Layout

```
src/main/java/tech/serod/scrapbook/
  ScrapbookMod.java         client entry point (@Mod, dist = CLIENT)
  api/                      API client without Minecraft classes:
                            HTTP, JSON, handshake, token, upload queue, disk cache
  client/                   configuration, key, commands, screenshot event, notifications
  client/ui/                screens: gallery (tabs and grid) and full screen viewer
  neoforge/                 server entry point (@Mod, dist = DEDICATED_SERVER),
                            config/scrapbook-server.toml, optional BlueMap integration
  server/                   the service, without Minecraft classes (JDK, Gson, SLF4J only):
                            HTTP routes, JSON store, images, avatars, authentication
src/main/resources/scrapbook-web/   web gallery (HTML, CSS, JS, no build step)
src/test/java/.../api/      API client tests against a fake service, and against the real one
src/test/java/.../server/   service tests: the real service on an ephemeral port, a fake
                            Mojang session server, requests over HTTP
../tools/migrate_from_python_service.py   migration from the old Python service
```

Files created in game:

| Path | Contents |
|---|---|
| `config/scrapbook-client.toml` | configuration |
| `config/scrapbook/token.json` | service token (do not share it) |
| `scrapbook/queue.json` | screenshots waiting to be uploaded |
| `scrapbook/uploaded.json` | files already uploaded (for "Upload old screenshots") |
| `scrapbook/cache/` | thumbnails (max 128 MB) and originals (max 512 MB) |

## Configuration

`config/scrapbook-client.toml` (also from Mods → Scrapbook → Config, or the
"Configure…" button the gallery shows while the mod is not configured):

```toml
baseUrl = ""             # service address without /api/v1, e.g. "https://scrapbook.example.com"
serverAddresses = []     # e.g. ["play.example.com"]: where screenshots are uploaded automatically
autoUpload = true        # upload screenshots taken on those servers automatically
shareByDefault = false   # new screenshots start private
```

- `baseUrl` must use `https://`. `http://` is accepted only for loopback addresses
  (`localhost`, `127.0.0.1`, `[::1]`), for development. Any other address counts as not
  configured, and the gallery explains why.
- While `baseUrl` is empty or refused, the mod makes no network requests on its own:
  screenshots are ignored and the queue thread only checks the configuration every 30 s.
- `serverAddresses`: host names or addresses of the Minecraft servers where F2 uploads
  automatically (case-insensitive, port ignored). Empty means any multiplayer server.
  Elsewhere, and in single player, a chat line offers a manual `[Upload]`.
- A modpack can ship a preset `config/scrapbook-client.toml` with its own values.

### Upload queue

One upload at a time, at least 2.5 s apart. An entry is dropped only when the upload
itself is rejected (400, 413, 415) or the local file is gone. Any other failure (wrong
address, handshake, session, 5xx, network) pauses the whole queue with growing delays
(30 s doubling up to 1 h) and makes one attempt per pause; a 429 waits for `Retry-After`.
The queue holds at most 500 entries; "Upload old screenshots" feeds the folder in chunks
of 100 as the queue drains, so large folders are sent completely.

The key that opens the gallery is `G` (category "Scrapbook" in Options → Controls).

With FTB Library installed, a Scrapbook button also appears in its sidebar in the
inventory (`assets/scrapbook/sidebar_buttons/gallery.json`). It runs the client command
`/scrapbook open`. There is no code or dependency on FTB Library: without it the file is
simply ignored.

## Running the service on the server

Put the jar in the dedicated server's `mods/` folder. When the server has started, the
service starts listening (default port 8102) and logs `Scrapbook service listening on …`;
it stops when the server stops. It runs only on a dedicated server, never in single
player or on a LAN world. Everything it does runs on its own daemon threads, never on the
server thread: a small HTTP pool, one image thread (all decoding and encoding, so at most
one core and about 45 MB of heap however large the uploaded image), two threads for avatar
fetches. Thread priorities are not relied on (Linux ignores them unless the JVM is started
with special flags); the first start after a migration rebuilds the old screenshots'
variants in the background with pauses, using at most a third of one core. When the HTTP
pool and its queue are full, new requests get a quick 503, and clients that stall or
trickle are disconnected (see `CONTRACT.md`, "Slow clients").

### Configuration

`config/scrapbook-server.toml`, created at the first start (on the server only; a change
needs a restart):

```toml
enabled = true                  # run the service with this server
port = 8102
bindAddress = "0.0.0.0"         # every interface; "127.0.0.1" if the reverse proxy runs on this machine
dataDir = "scrapbook"           # relative to the server folder unless absolute
title = "Scrapbook"             # title of the web gallery
restrictToKnownPlayers = true   # only players who joined this server (usercache.json)
usercache = ""                  # empty: this server's own usercache.json
adminUuids = []                 # may delete any screenshot
maxUploadMb = 25
quotaMb = 5120
ratePerMinute = 30              # uploads per player
authRatePerMinute = 20          # sign-in requests per client IP address
tokenDays = 30
trustedProxies = ["127.0.0.1", "::1"]   # proxies whose X-Forwarded-For is trusted (add yours if remote)
publicUrl = ""                  # e.g. "https://scrapbook.example.com", for integrations
blueMapUrl = ""                 # e.g. "https://map.example.com": "Show on map" link in the gallery
blueMapMarkers = true           # BlueMap installed: public screenshots become map markers
blueMapMarkerSetLabel = "Scrapbook"     # name of the marker set in the BlueMap menu
blueMapMarkersDefaultHidden = false     # marker set starts switched off in the BlueMap menu
sessionUrl = "https://sessionserver.mojang.com"
authInsecure = false            # DEVELOPMENT ONLY: no Mojang check, any name accepted
```

The full table is in [`../CONTRACT.md`](../CONTRACT.md#service-limits-and-configuration).

**Who may sign in.** With `restrictToKnownPlayers` only players listed in the server's
`usercache.json` can sign in. That file is only an approximation of "players of this
server": Minecraft keeps at most 1000 recent profiles there, including names it merely
looked up (`/whitelist add`, `/op`). A player who has signed in once stays allowed for good,
so regulars who drop out of the file are not locked out. There is no ban list yet.

### Port and reverse proxy

The service speaks plain HTTP and the mod accepts only `https://` addresses (except
loopback), so put a TLS reverse proxy (Caddy, nginx, Traefik…) in front of it, at the
root of its own host name (for example `https://scrapbook.example.com/`), not under a
sub-path.

> **Two settings to check when the proxy is not on the same machine (or container) as
> the Minecraft server:**
>
> - **`trustedProxies` must list the proxy's address.** The default trusts only loopback.
>   Behind a proxy on another host, every request comes from the proxy's address, so
>   without it **all players count as one client** for the per-IP sign-in limit
>   (`authRatePerMinute`, 20 per minute): a few players signing in at once lock everyone
>   out for a minute. Add the proxy's address or CIDR range, e.g.
>   `trustedProxies = ["127.0.0.1", "::1", "10.0.0.5"]`.
> - **`bindAddress` defaults to `0.0.0.0`**: the service listens on every interface
>   (needed in containers, where the proxy reaches it over the container network).
>   Publish port 8102 only to the reverse proxy (firewall, or a container network without
>   a public port mapping), never to the internet: otherwise clients can bypass the proxy,
>   and could forge `X-Forwarded-For` if you trusted a broad range. When the proxy runs on
>   the same machine, set `bindAddress = "127.0.0.1"` instead.

- **Client IP.** The per-IP sign-in limit needs the real client address. It is taken
  from `X-Forwarded-For` only for requests coming from `trustedProxies` (see above).
  Never trust `*` or a broad range if the port is reachable without the proxy: clients
  could forge their address.
- **Body size.** Allow request bodies a little above `maxUploadMb` on the proxy
  (nginx `client_max_body_size 26m;`), and let it buffer requests (the default for
  nginx and Caddy): slow clients then hold the proxy, not the service's few threads.
- **Login in front of the gallery.** If you protect the web page, exclude `/api/` and
  `/media/`, or the mod stops working.
- Outbound HTTPS to `sessionserver.mojang.com` and `textures.minecraft.net` is needed
  (sign-in check and avatars).

A minimal Caddy example:

```
scrapbook.example.com {
    reverse_proxy 127.0.0.1:8102
}
```

### Data folder

```
scrapbook/
  store/format.json             store version
  store/players.json            players who signed in
  store/tokens.json             token hashes (never the tokens)
  store/avatars.json            avatar fetch times
  store/screenshots/<id>.json   one file per screenshot
  media/<id>/original.png thumb.png thumb.jpg view.jpg
  media/avatars/<uuid without dashes>.png
  tmp/                          uploads in progress (emptied at start)
```

Every change rewrites one small JSON file atomically, so a crash never corrupts the
store. To back up, copy the folder (ideally with the server stopped; otherwise copy
`store/` before `media/`).

### Migrating from the Python service

Older versions used a separate Python service with a `db.sqlite3`. To move its data:

1. Stop the old service, and copy its data folder (the one with `db.sqlite3` and
   `media/`) to the Minecraft server, for example as `scrapbook/` in the server folder.
2. Run, with Python 3.8 or newer (standard library only):

   ```sh
   python3 tools/migrate_from_python_service.py /path/to/server/scrapbook
   ```

   It reads `db.sqlite3` (without changing it) and writes `store/` next to it. Players,
   screenshots, tokens (so nobody has to sign in again) and avatar records are kept.
3. Point `dataDir` at that folder and start the server. The JPEG variants of the old
   screenshots are built in the background, one at a time, and the old `.webp` files are
   deleted; a variant requested before that is built on the spot. The old settings were
   environment variables (`SCRAPBOOK_*`, and `FORWARDED_ALLOW_IPS` for the proxies): they are
   not read any more, so put their values in `scrapbook-server.toml` under the keys of the
   table above (`SCRAPBOOK_QUOTA_MB` becomes `quotaMb`, `FORWARDED_ALLOW_IPS` becomes
   `trustedProxies`).
4. Point the reverse proxy at the service's port (`port`, 8102 by default), and delete
   `db.sqlite3` once all is well.

The service refuses to start on a folder that has a `db.sqlite3` but no `store/`, so the
old data is never shadowed by an empty store. Running the script again needs `--force`; it
then refuses if the Java service has created screenshots since (it lists them; add
`--discard-new-screenshots` to drop their records anyway), and removes
`store/format.json` first, so an interrupted re-run leaves a folder the service refuses
rather than a half-written store. Old originals that today's limits would refuse (see
`CONTRACT.md`) are still served; if one cannot be turned into variants at all, it is
skipped with a log line and its original is served as is.

### BlueMap

With [BlueMap](https://bluemap.bluecolored.de/) 5.x for NeoForge in the same `mods/` folder,
every public screenshot with a position becomes a marker on the map of its dimension, in a
marker set called "Scrapbook" (switchable in the map menu). Clicking a marker shows the
thumbnail, caption, author and date, with links to the full image and the gallery.
Nothing to install besides BlueMap itself; there is no other dependency, and Scrapbook
works the same without it.

- Set `publicUrl` to the gallery's external address: the popups load their pictures from
  there. Without it the markers still appear, but as text only (one warning at startup).
- Set `blueMapUrl` to BlueMap's external address to get a "Show on map" link in the
  gallery's large view of screenshots with a position.
- The markers are in BlueMap's live data, so they do not need the map to be rendered, and
  they follow publishing, unpublishing, deleting and caption changes within about 10
  seconds (BlueMap caches its live data). `/bluemap reload` and starting the two mods in
  either order are handled.
- The map page loads thumbnails from the gallery's address; the service allows this for
  public media only (`Cross-Origin-Resource-Policy: cross-origin`), private media stays
  protected.
- `blueMapMarkers = false` turns the integration off.

For development the API is a compile-only dependency (`de.bluecolored:bluemap-api:2.7.8`
from `https://repo.bluecolored.de/releases`); BlueMap supplies the classes at runtime.

### Integrations

Server-side code (for example a BlueMap add-on) can use
`ScrapbookServerMod.service()` to get the running `ScrapbookServer`, then
`addListener(ScreenshotListener)` (published, unpublished, deleted, caption changed,
called on a service thread, never the server thread) and `publicScreenshotsWithWorld()`.
The BlueMap integration above is built on exactly these.

## Trying it locally

1. Run `./gradlew runServer` once (and accept the EULA in `run/eula.txt`) so that
   `run/config/scrapbook-server.toml` is created,
   set `authInsecure = true` and `bindAddress = "127.0.0.1"`, and start it again: the
   service answers on http://localhost:8102/ and logs a warning about development mode.
2. Run `./gradlew runClient` once so that `run/config/scrapbook-client.toml` is created,
   then set:

   ```toml
   baseUrl = "http://localhost:8102"
   ```

   (`http://` is fine here because the address is loopback.)

3. Start `./gradlew runClient` again. The development client has no Mojang session:
   `joinServer` fails, the mod goes on anyway and the service in development mode accepts
   it with the offline UUID. In single player automatic upload is off: after F2 an
   `[Upload]` link appears in chat, or use "Upload old screenshots" in the gallery.

`./gradlew test` also runs the API client against the real service, started in the test
JVM in development mode (`LiveServiceTest`). To point it at an external service instead
(running with `authInsecure = true`):

```sh
SCRAPBOOK_IT_URL=http://localhost:8102 ./gradlew test --tests '*LiveServiceTest*'
```
