"""File storage by key (`<id>/<variant>`).

The `Storage` interface has three operations (save, open, delete) so that an S3
backend can be added later without touching the rest. Only the filesystem
implementation exists. Operations are blocking: call them from the threadpool.
"""

from __future__ import annotations

import os
import re
import shutil
import tempfile
from abc import ABC, abstractmethod
from pathlib import Path
from typing import BinaryIO

# Allowed keys: "<id>/<file name>" or "avatars/<uuid hex>.png"; safe characters only, no "..".
_KEY_RE = re.compile(r"^(?:[a-z0-9]{12,64}/[a-z0-9_]{1,32}\.(?:png|webp)|avatars/[0-9a-f]{32}\.png)$")


class StorageKeyError(ValueError):
    pass


def check_key(key: str) -> str:
    if not _KEY_RE.fullmatch(key):
        raise StorageKeyError(f"Invalid storage key: {key!r}")
    return key


class Storage(ABC):
    @abstractmethod
    def save(self, key: str, source: BinaryIO) -> None:
        """Store the content of `source` (read from the start) under `key`."""

    @abstractmethod
    def open(self, key: str) -> BinaryIO:
        """Open for reading; raises FileNotFoundError if missing."""

    @abstractmethod
    def delete(self, key: str) -> None:
        """Delete; no error if already missing."""

    def local_path(self, key: str) -> Path | None:
        """Local path, if the backend has one (enables Range responses)."""
        return None


class FilesystemStorage(Storage):
    def __init__(self, root: Path):
        self.root = root.resolve()
        self.root.mkdir(parents=True, exist_ok=True)

    def _path(self, key: str) -> Path:
        check_key(key)
        path = (self.root / key).resolve()
        if self.root not in path.parents:
            raise StorageKeyError(f"Key outside the storage root: {key!r}")
        return path

    def save(self, key: str, source: BinaryIO) -> None:
        path = self._path(key)
        path.parent.mkdir(parents=True, exist_ok=True)
        source.seek(0)
        fd, tmp = tempfile.mkstemp(dir=path.parent, prefix=".tmp-")
        try:
            with os.fdopen(fd, "wb") as out:
                shutil.copyfileobj(source, out, 1024 * 1024)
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

    def open(self, key: str) -> BinaryIO:
        return open(self._path(key), "rb")

    def delete(self, key: str) -> None:
        path = self._path(key)
        try:
            path.unlink()
        except FileNotFoundError:
            pass
        # Remove the screenshot folder once it is empty.
        try:
            path.parent.rmdir()
        except OSError:
            pass

    def local_path(self, key: str) -> Path | None:
        path = self._path(key)
        return path if path.is_file() else None
