#!/usr/bin/env python3
"""Migrate the data of the old Python Scrapbook service to the store of the Java service.

Usage:

    python3 tools/migrate_from_python_service.py <data dir>

<data dir> is the folder that holds the old `db.sqlite3` and `media/` (the old
SCRAPBOOK_DATA_DIR). The script reads the database (read-only, it is never
modified or deleted) and writes the JSON store of the Java service next to it:

    store/format.json, store/players.json, store/tokens.json, store/avatars.json,
    store/screenshots/<id>.json

The `media/` folder stays where it is: the Java service uses the same layout.
Its missing JPEG variants are built in the background when the service starts,
and the old WebP files are deleted then.

Players, screenshots (every field), the players who authenticated before and
the avatar fetch times survive. Tokens are kept too (they are stored as hashes
in both services), so players do not even have to sign in again.

Stop the old service before running it. Standard library only (Python 3.8+).

Running it again on a folder that already has a store needs --force, and replaces
the store with what the database holds. If the Java service has created screenshots
since the first migration (records that are not in the database), the script lists
them and refuses: they would be lost. Add --discard-new-screenshots to drop them
anyway (their media folders are left in place). Players and tokens recorded by the
Java service since then are replaced too (those players simply sign in again).
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sqlite3
import sys
import tempfile
import time
from pathlib import Path

FORMAT = 1
ID_RE = re.compile(r"^[a-z0-9]{12,32}$")


def write_atomic(path: Path, data: object) -> None:
    """Write JSON to `path` through a temporary file, fsync and rename."""
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=path.parent, prefix=".tmp-")
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as out:
            json.dump(data, out, ensure_ascii=False, indent=None, separators=(",", ":"))
            out.write("\n")
            out.flush()
            os.fsync(out.fileno())
        os.chmod(tmp, 0o644)
        os.replace(tmp, path)
    except BaseException:
        try:
            os.unlink(tmp)
        except FileNotFoundError:
            pass
        raise


def fsync_dir(path: Path) -> None:
    try:
        fd = os.open(path, os.O_RDONLY)
    except OSError:
        return
    try:
        os.fsync(fd)
    except OSError:
        pass
    finally:
        os.close(fd)


def world_of(raw: str | None) -> dict | None:
    if not raw:
        return None
    w = json.loads(raw)
    out = {
        "dimension": w["dimension"],
        "x": float(w["x"]),
        "y": float(w["y"]),
        "z": float(w["z"]),
        "yaw": float(w.get("yaw", 0.0)),
        "pitch": float(w.get("pitch", 0.0)),
    }
    if w.get("biome") is not None:
        out["biome"] = w["biome"]
    return out


def iso_now() -> str:
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())


def migrate(data_dir: Path, force: bool, discard_new: bool = False) -> int:
    db_path = data_dir / "db.sqlite3"
    store = data_dir / "store"
    if not db_path.is_file():
        print(f"error: {db_path} not found", file=sys.stderr)
        return 2
    if (store / "format.json").exists() and not force:
        print(f"error: {store} already exists (a migrated or new store); use --force to overwrite it",
              file=sys.stderr)
        return 2

    conn = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
    conn.row_factory = sqlite3.Row
    tables = {r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type = 'table'")}

    players = [
        {"uuid": r["uuid"], "name": r["name"], "updatedAt": r["updated_at"]}
        for r in conn.execute("SELECT uuid, name, updated_at FROM players ORDER BY uuid")
    ]
    known = {p["uuid"] for p in players}

    now = iso_now()
    tokens = []
    if "tokens" in tables:
        for r in conn.execute("SELECT token_hash, player_uuid, created_at, expires_at FROM tokens ORDER BY token_hash"):
            if r["expires_at"] > now and r["player_uuid"] in known:
                tokens.append({"hash": r["token_hash"], "player": r["player_uuid"],
                               "createdAt": r["created_at"], "expiresAt": r["expires_at"]})

    avatars = []
    if "avatars" in tables:
        for r in conn.execute("SELECT uuid, fetched_at, attempted_at FROM avatars ORDER BY uuid"):
            avatars.append({"uuid": r["uuid"], "fetchedAt": r["fetched_at"], "attemptedAt": r["attempted_at"]})

    shots = []
    skipped = 0
    for r in conn.execute("SELECT * FROM screenshots ORDER BY id"):
        if not ID_RE.fullmatch(r["id"]):
            print(f"warning: skipping screenshot with an unexpected id {r['id']!r}", file=sys.stderr)
            skipped += 1
            continue
        shots.append({
            "id": r["id"],
            "owner": r["owner_uuid"],
            "public": bool(r["public"]),
            "caption": r["caption"],
            "takenAt": r["taken_at"],
            "uploadedAt": r["uploaded_at"],
            "width": int(r["width"]),
            "height": int(r["height"]),
            "sizeBytes": int(r["size_bytes"]),
            "sha256": r["sha256"],
            "world": world_of(r["world_json"]),
        })
    conn.close()

    shots_dir = store / "screenshots"
    if force and shots_dir.is_dir():
        migrated = {s["id"] for s in shots}
        newer = sorted(p.stem for p in shots_dir.glob("*.json") if p.stem not in migrated)
        if newer and not discard_new:
            print(f"error: {store} holds {len(newer)} screenshots that are not in {db_path.name} "
                  f"(created by the Java service after the first migration); --force would delete "
                  f"their records:", file=sys.stderr)
            for i in newer[:20]:
                print(f"  {i}", file=sys.stderr)
            if len(newer) > 20:
                print(f"  ... and {len(newer) - 20} more", file=sys.stderr)
            print("Add --discard-new-screenshots to drop them anyway.", file=sys.stderr)
            return 2
        if newer:
            print(f"warning: dropping {len(newer)} screenshot records created after the first migration "
                  f"(media left in place)", file=sys.stderr)
    if force and (store / "format.json").exists():
        # Removed first: until it is written again at the very end, the Java service refuses
        # to start, so an interrupted re-run is never mistaken for a complete store.
        (store / "format.json").unlink()
        fsync_dir(store)
    shots_dir.mkdir(parents=True, exist_ok=True)
    if force:
        for old in shots_dir.glob("*.json"):
            old.unlink()
    for s in shots:
        write_atomic(shots_dir / f"{s['id']}.json", s)
    fsync_dir(shots_dir)
    write_atomic(store / "players.json", {"players": players})
    write_atomic(store / "tokens.json", {"tokens": tokens})
    write_atomic(store / "avatars.json", {"avatars": avatars})
    # Written last: the Java service refuses to start on a folder with db.sqlite3 and no
    # format.json, so an interrupted migration is never mistaken for a complete one.
    write_atomic(store / "format.json", {"format": FORMAT})
    fsync_dir(store)

    missing = [s["id"] for s in shots if not (data_dir / "media" / s["id"] / "original.png").is_file()]
    print(f"Migrated {len(players)} players, {len(shots)} screenshots, {len(tokens)} valid tokens, "
          f"{len(avatars)} avatar records into {store}")
    if skipped:
        print(f"warning: {skipped} screenshots skipped", file=sys.stderr)
    if missing:
        print(f"warning: {len(missing)} screenshots have no media/<id>/original.png "
              f"(first: {', '.join(missing[:5])})", file=sys.stderr)
    print(f"{db_path} was left untouched; delete it once the Java service works.")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("data_dir", type=Path, help="folder with db.sqlite3 and media/")
    parser.add_argument("--force", action="store_true", help="overwrite an existing store/")
    parser.add_argument("--discard-new-screenshots", action="store_true",
                        help="with --force: also drop screenshots created by the Java service since the "
                             "first migration (refused otherwise)")
    args = parser.parse_args()
    if args.discard_new_screenshots and not args.force:
        parser.error("--discard-new-screenshots only makes sense with --force")
    return migrate(args.data_dir, args.force, args.discard_new_screenshots)


if __name__ == "__main__":
    sys.exit(main())
