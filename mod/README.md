# Scrapbook: mod

**Client-only** mod for NeoForge 21.1.x (Minecraft 1.21.1), mod id `scrapbook`. It uploads
screenshots to a Scrapbook service and adds an in-game gallery to browse and publish them.
The contract with the service is in [`../CONTRACT.md`](../CONTRACT.md); the service lives
in [`../service/`](../service/).

## Build

Java 21 is required; Gradle comes with the wrapper.

```sh
./gradlew build          # compiles, runs the tests, writes build/libs/scrapbook-<version>.jar
./gradlew test           # tests only (API client against a fake service)
./gradlew runClient      # development client (folder run/)
```

The jar goes into the clients' `mods/` folder; the server does not need it.

## Layout

```
src/main/java/tech/serod/scrapbook/
  ScrapbookMod.java         entry point (@Mod, dist = CLIENT)
  api/                      API client without Minecraft classes:
                            HTTP, JSON, handshake, token, upload queue, disk cache
  client/                   configuration, key, commands, screenshot event, notifications
  client/ui/                screens: gallery (tabs and grid) and full screen viewer
src/test/java/...           JUnit tests against a fake service (com.sun.net.httpserver)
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

## Trying it with a local service

1. Start the service in development mode (see `../service/README.md`), for example on
   port 8080 with `SCRAPBOOK_AUTH_INSECURE=1`.
2. Run `./gradlew runClient` once so that `run/config/scrapbook-client.toml` is created,
   then set:

   ```toml
   baseUrl = "http://localhost:8080"
   ```

   (`http://` is fine here because the address is loopback.)

3. Start `./gradlew runClient` again. The development client has no Mojang session:
   `joinServer` fails, the mod goes on anyway and the service in development mode accepts
   it with the offline UUID. In single player automatic upload is off: after F2 an
   `[Upload]` link appears in chat, or use "Upload old screenshots" in the gallery.

Automated test of the API client against the real service (in development mode):

```sh
SCRAPBOOK_IT_URL=http://localhost:8080 ./gradlew test --tests '*LiveServiceTest*'
```
