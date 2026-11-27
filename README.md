# Scrapbook

A shared screenshot gallery for a Minecraft server and the people who play on it.

Press F2 as usual: the screenshot is uploaded to your group's Scrapbook, private
by default. Publish the ones you like, and everyone can browse them in game or
on a web page, long after the world is gone.

Scrapbook is a single NeoForge mod for Minecraft 1.21.1 ([`mod/`](mod/)) with
two sides:

- **On the players' clients** it uploads screenshots in the background and adds
  an in-game gallery (default key `G`, plus a button in the FTB Library sidebar
  when that mod is installed) with vanilla-style widgets.
- **On the dedicated server** the same jar runs the Scrapbook service inside the
  Minecraft server: the HTTP API, the storage (JSON files and images on disk)
  and a read-only web gallery of the public screenshots. It starts and stops
  with the server and never runs on the server thread. No separate service to
  deploy.

The mod is optional on both sides: players without it can still join, and the
clients work with any Scrapbook service they are pointed at.

Players need no account or password: the mod proves who they are with their
Minecraft session, the same way a server in online mode does. The interface
between the two parts is described in [`CONTRACT.md`](CONTRACT.md).

## Quick start

1. Put the mod jar (from the releases page) in the server's `mods/` folder and
   start the server: the service listens on port 8102. Put an HTTPS reverse
   proxy in front of it (see [`mod/README.md`](mod/README.md#running-the-service-on-the-server)).
2. Give the players the same jar and a
   `config/scrapbook-client.toml` with your address:

   ```toml
   baseUrl = "https://scrapbook.example.com"
   serverAddresses = ["play.example.com"]
   ```

   Until `baseUrl` is set the mod does nothing. `serverAddresses` limits
   automatic uploads to your server; leave it empty for any multiplayer server.

Details on building and configuring the mod, the server side and the migration
from the old Python service are in [`mod/README.md`](mod/README.md).

## Privacy

Every screenshot taken while connected to the configured server is sent to the
service, even when it stays private; players can switch automatic upload off in
the mod's configuration. Private screenshots are visible only to their owner.
Whoever runs the service can read everything stored on it.

## Roadmap

Done items are ticked; the rest, roughly in order:

- [x] **BlueMap markers**: public screenshots as markers on the BlueMap web map,
      at the place where they were taken, with thumbnail, caption, author and
      date; the gallery's large view has a "Show on map" link. Optional
      dependency on the server (BlueMap 5.x).
- [x] **Xaero waypoints**: an "Add waypoint" button in the full-screen viewer
      creates a Xaero's Minimap waypoint at the place of a screenshot, in its
      dimension (only if Xaero already knows that dimension on the server;
      otherwise the position goes to the chat, with a copy button), and only on
      the configured server. Optional dependency, built against Xaero's Minimap
      26.5.0; any installed version is accepted (an incompatible one only
      switches the button off).
- [ ] **"Take me there"**: teleport to the place of a screenshot with a
      configurable command.
- [ ] **Chat announcement** on the Minecraft server (over RCON) when someone
      publishes a screenshot.
- [ ] **Administration from the mod**: administrators can delete any screenshot
      in game (today only through the API), and a ban list on the service.
- [ ] **Captions** editable from the in-game gallery.
- [ ] **Old screenshots upload** that survives a game restart (files not sent
      yet are forgotten today; pressing the button again resumes without
      duplicates).
- [ ] **Oversized uploads behind a reverse proxy**: check that the 413 for a file
      over the limit reaches the mod instead of a proxy 502, which pauses the
      queue instead of dropping the file.
- [ ] **More loaders and versions**: Fabric, and Minecraft versions other than
      1.21.1. The API client (`mod/src/main/java/tech/serod/scrapbook/api/`) has
      no Minecraft classes and can be shared as it is; jars will be named
      `scrapbook-<loader>-<minecraft>-<version>.jar`.
- [x] **Port the service to Java**: the service now runs inside the Minecraft
      dedicated server as part of the mod (version 1.1.0), still implementing
      [`CONTRACT.md`](CONTRACT.md). The web variants are JPEG instead of WebP.
- [ ] **S3-compatible storage** as an alternative to files on disk.
- [ ] Listing on Modrinth and CurseForge.

## License

[GPL-3.0-only](LICENSE). Scrapbook is not an official Minecraft product and is
not approved by or associated with Mojang or Microsoft.
