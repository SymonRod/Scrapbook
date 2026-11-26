# Scrapbook

A shared screenshot gallery for a Minecraft server and the people who play on it.

Press F2 as usual: the screenshot is uploaded to your group's Scrapbook, private
by default. Publish the ones you like, and everyone can browse them in game or
on a web page, long after the world is gone.

Scrapbook has two parts:

- **[`mod/`](mod/)**: a client-only NeoForge mod for Minecraft 1.21.1. It uploads
  screenshots in the background and adds an in-game gallery (default key `G`,
  plus a button in the FTB Library sidebar when that mod is installed) with
  vanilla-style widgets. Nothing is installed on the Minecraft server.
- **[`service/`](service/)**: a small self-hosted web service (Python, FastAPI,
  SQLite, files on disk) with the API and a read-only web gallery of the public
  screenshots. It ships with a Dockerfile and an example compose file.

Players need no account or password: the mod proves who they are with their
Minecraft session, the same way a server in online mode does. The interface
between the two parts is described in [`CONTRACT.md`](CONTRACT.md).

## Quick start

1. Run the service somewhere reachable over HTTPS: see
   [`service/README.md`](service/README.md).
2. Give the players the mod jar (from the releases page) and a
   `config/scrapbook-client.toml` with your address:

   ```toml
   baseUrl = "https://scrapbook.example.com"
   serverAddresses = ["play.example.com"]
   ```

   Until `baseUrl` is set the mod does nothing. `serverAddresses` limits
   automatic uploads to your server; leave it empty for any multiplayer server.

Details on building and configuring the mod are in [`mod/README.md`](mod/README.md).

## Privacy

Every screenshot taken while connected to the configured server is sent to the
service, even when it stays private; players can switch automatic upload off in
the mod's configuration. Private screenshots are visible only to their owner.
Whoever runs the service can read everything stored on it.

## License

[GPL-3.0-only](LICENSE). Scrapbook is not an official Minecraft product and is
not approved by or associated with Mojang or Microsoft.
