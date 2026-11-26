"""Incoming JSON body models and screenshot serialization."""

from __future__ import annotations

import base64
import json
import re
import sqlite3
import unicodedata
from datetime import datetime, timezone
from typing import Annotated, Any

from pydantic import BaseModel, ConfigDict, Field, StrictBool, field_validator

from .auth import iso

CAPTION_MAX = 200
ID_RE = re.compile(r"^[a-z0-9]{12,32}$")
ISO_RE = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$")
RESOURCE_RE = re.compile(r"^[a-z0-9_.-]{1,64}:[a-z0-9_./-]{1,128}$")

FiniteFloat = Annotated[float, Field(allow_inf_nan=False, ge=-1e9, le=1e9)]


def clean_caption(value: Any) -> str | None:
    if value is None:
        return None
    if not isinstance(value, str):
        raise ValueError("caption must be a string")
    # "§" starts Minecraft formatting codes: never store it.
    value = unicodedata.normalize("NFC", value).replace("\u00a7", "").strip()
    if any(unicodedata.category(ch) in ("Cc", "Cf", "Cs", "Co") for ch in value):
        raise ValueError("caption contains characters that are not allowed")
    if len(value) > CAPTION_MAX:
        raise ValueError(f"caption is longer than {CAPTION_MAX} characters")
    return value or None


class _Body(BaseModel):
    model_config = ConfigDict(extra="ignore")


class ChallengeIn(_Body):
    username: str


class VerifyIn(_Body):
    username: str
    serverId: str


class World(_Body):
    dimension: str
    x: FiniteFloat
    y: FiniteFloat
    z: FiniteFloat
    yaw: FiniteFloat = 0.0
    pitch: FiniteFloat = 0.0
    biome: str | None = None

    @field_validator("dimension")
    @classmethod
    def _dimension(cls, v: str) -> str:
        if not RESOURCE_RE.fullmatch(v):
            raise ValueError("invalid dimension")
        return v

    @field_validator("biome")
    @classmethod
    def _biome(cls, v: str | None) -> str | None:
        if v is not None and not RESOURCE_RE.fullmatch(v):
            raise ValueError("invalid biome")
        return v


class UploadMeta(_Body):
    takenAt: datetime
    public: StrictBool = False
    caption: str | None = None
    world: World | None = None

    @field_validator("takenAt")
    @classmethod
    def _taken_at(cls, v: datetime) -> datetime:
        if v.tzinfo is None:
            v = v.replace(tzinfo=timezone.utc)
        v = v.astimezone(timezone.utc)
        if not (2009 <= v.year <= 2100):
            raise ValueError("date out of range")
        return v

    @field_validator("caption", mode="before")
    @classmethod
    def _caption(cls, v: Any) -> str | None:
        return clean_caption(v)


class PatchIn(_Body):
    public: StrictBool | None = None
    caption: str | None = None

    @field_validator("public", mode="before")
    @classmethod
    def _public(cls, v: Any) -> Any:
        if v is None:
            raise ValueError("public cannot be null")
        return v

    @field_validator("caption", mode="before")
    @classmethod
    def _caption(cls, v: Any) -> str | None:
        return clean_caption(v)


def screenshot_json(row: sqlite3.Row) -> dict[str, Any]:
    sid = row["id"]
    world = json.loads(row["world_json"]) if row["world_json"] else None
    if world is not None and world.get("biome") is None:
        world.pop("biome", None)
    return {
        "id": sid,
        "owner": {"uuid": row["owner_uuid"], "name": row["owner_name"]},
        "public": bool(row["public"]),
        "caption": row["caption"],
        "takenAt": row["taken_at"],
        "uploadedAt": row["uploaded_at"],
        "width": row["width"],
        "height": row["height"],
        "sizeBytes": row["size_bytes"],
        "world": world,
        "urls": {
            "thumbPng": f"/media/{sid}/thumb.png",
            "thumbWebp": f"/media/{sid}/thumb.webp",
            "viewWebp": f"/media/{sid}/view.webp",
            "original": f"/media/{sid}/original.png",
        },
    }


def world_to_json(world: World | None) -> str | None:
    if world is None:
        return None
    return json.dumps(world.model_dump(exclude_none=True), separators=(",", ":"))


def taken_at_str(dt: datetime) -> str:
    return iso(dt)


def encode_cursor(taken_at: str, sid: str) -> str:
    raw = json.dumps([taken_at, sid], separators=(",", ":")).encode()
    return base64.urlsafe_b64encode(raw).decode().rstrip("=")


def decode_cursor(cursor: str) -> tuple[str, str]:
    """Raises ValueError if the cursor is invalid."""
    if len(cursor) > 200:
        raise ValueError("cursor too long")
    padded = cursor + "=" * (-len(cursor) % 4)
    data = json.loads(base64.urlsafe_b64decode(padded.encode("ascii")))
    if (
        not isinstance(data, list)
        or len(data) != 2
        or not all(isinstance(x, str) for x in data)
        or not ISO_RE.fullmatch(data[0])
        or not ID_RE.fullmatch(data[1])
    ):
        raise ValueError("invalid cursor")
    return data[0], data[1]
