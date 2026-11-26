"""PNG validation and variant generation (blocking functions)."""

from __future__ import annotations

import io
import warnings
from dataclasses import dataclass
from typing import BinaryIO

from PIL import Image, ImageFile, PngImagePlugin

# Never accept truncated images.
ImageFile.LOAD_TRUNCATED_IMAGES = False
# Bound PNG text chunks (Pillow's default is already cautious; made explicit here).
PngImagePlugin.MAX_TEXT_CHUNK = 1024 * 1024
PngImagePlugin.MAX_TEXT_MEMORY = 4 * 1024 * 1024

THUMB_BOX = (384, 216)
VIEW_BOX = (1920, 1080)

# Variant name -> (Pillow format, Content-Type)
VARIANTS = {
    "original.png": ("PNG", "image/png"),
    "thumb.png": ("PNG", "image/png"),
    "thumb.webp": ("WEBP", "image/webp"),
    "view.webp": ("WEBP", "image/webp"),
}


class InvalidImage(Exception):
    pass


@dataclass
class ProcessedImage:
    width: int
    height: int
    variants: dict[str, bytes]  # all except original.png


def contain_size(width: int, height: int, box: tuple[int, int]) -> tuple[int, int]:
    """Size fitted in `box`, aspect ratio kept, never enlarged."""
    scale = min(box[0] / width, box[1] / height, 1.0)
    return max(1, round(width * scale)), max(1, round(height * scale))


def process_png(source: BinaryIO, max_pixels: int) -> ProcessedImage:
    """Check that `source` is a decodable PNG and build the variants.

    Raises InvalidImage otherwise. The pixel count is checked from the header
    alone, before decoding.
    """
    source.seek(0)
    if source.read(8) != b"\x89PNG\r\n\x1a\n":
        raise InvalidImage("the file is not a PNG")
    source.seek(0)
    try:
        with warnings.catch_warnings():
            warnings.simplefilter("error", Image.DecompressionBombWarning)
            with Image.open(source, formats=["PNG"]) as img:
                width, height = img.size
                if width <= 0 or height <= 0 or width * height > max_pixels:
                    raise InvalidImage("image dimensions not accepted")
                img.verify()  # checks structure and chunk CRCs
            source.seek(0)
            with Image.open(source, formats=["PNG"]) as img:
                img.load()  # full decode: catches corrupt compressed data
                frame = _normalize_mode(img)
    except InvalidImage:
        raise
    except (Image.DecompressionBombError, Image.DecompressionBombWarning) as exc:
        raise InvalidImage("image too large to decode") from exc
    except Exception as exc:  # Pillow raises various types for broken files
        raise InvalidImage("the PNG cannot be decoded") from exc

    variants: dict[str, bytes] = {}
    thumb = _resized(frame, THUMB_BOX)
    variants["thumb.png"] = _encode(thumb, "PNG", optimize=True)
    variants["thumb.webp"] = _encode(thumb, "WEBP", quality=80, method=4)
    view = _resized(frame, VIEW_BOX)
    variants["view.webp"] = _encode(view, "WEBP", quality=85, method=4)
    return ProcessedImage(width=width, height=height, variants=variants)


def _normalize_mode(img: Image.Image) -> Image.Image:
    has_alpha = img.mode in ("RGBA", "LA", "PA") or (img.mode == "P" and "transparency" in img.info)
    return img.convert("RGBA" if has_alpha else "RGB")


def _resized(img: Image.Image, box: tuple[int, int]) -> Image.Image:
    size = contain_size(img.width, img.height, box)
    if size == img.size:
        return img
    return img.resize(size, Image.Resampling.LANCZOS, reducing_gap=3.0)


def _encode(img: Image.Image, fmt: str, **kwargs) -> bytes:
    buf = io.BytesIO()
    img.save(buf, fmt, **kwargs)
    return buf.getvalue()
