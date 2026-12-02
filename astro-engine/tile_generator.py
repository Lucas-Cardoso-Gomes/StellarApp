"""
Incremental DeepZoom (.dzi + pyramid JPEG tiles) generator for OpenSeadragon.
Updates only tiles intersecting dirty mosaic chunks and their ancestor pyramid nodes.
"""

from __future__ import annotations

import math
from pathlib import Path
from typing import Iterable, Set, Tuple

from PIL import Image

import config

DZI_PATH = config.MOSAIC_TILES_DIR / "sky_mosaic.dzi"
FILES_DIR = config.MOSAIC_TILES_DIR / "sky_mosaic_files"
BLANK_TILE_PATH = config.MOSAIC_TILES_DIR / "blank_tile.jpg"

SKY_BG_RGB = (5, 7, 12)


def ensure_dzi_manifest() -> Path:
    FILES_DIR.mkdir(parents=True, exist_ok=True)
    xml = (
        '<?xml version="1.0" encoding="UTF-8"?>\n'
        f'<Image xmlns="http://schemas.microsoft.com/deepzoom/2008" '
        f'Format="jpg" Overlap="0" TileSize="{config.TILE_SIZE}">\n'
        f'  <Size Width="{config.MOSAIC_WIDTH}" Height="{config.MOSAIC_HEIGHT}"/>\n'
        '</Image>\n'
    )
    DZI_PATH.write_text(xml, encoding="utf-8")
    return DZI_PATH


def ensure_blank_tile() -> Path:
    config.MOSAIC_TILES_DIR.mkdir(parents=True, exist_ok=True)
    if not BLANK_TILE_PATH.exists():
        img = Image.new("RGB", (config.TILE_SIZE, config.TILE_SIZE), SKY_BG_RGB)
        img.save(BLANK_TILE_PATH, format="JPEG", quality=85)
    return BLANK_TILE_PATH


def _level_dimensions(level: int) -> Tuple[int, int]:
    scale = 2 ** (config.DZI_MAX_LEVEL - level)
    w = max(1, math.ceil(config.MOSAIC_WIDTH / scale))
    h = max(1, math.ceil(config.MOSAIC_HEIGHT / scale))
    return w, h


def _tile_path(level: int, tx: int, ty: int) -> Path:
    return FILES_DIR / str(level) / f"{tx}_{ty}.jpg"


def _load_tile_or_blank(level: int, tx: int, ty: int, target_w: int, target_h: int) -> Image.Image:
    p = _tile_path(level, tx, ty)
    if p.exists():
        with Image.open(p) as im:
            rgb = im.convert("RGB")
            if rgb.size != (target_w, target_h):
                rgb = rgb.crop((0, 0, target_w, target_h))
            return rgb
    return Image.new("RGB", (target_w, target_h), SKY_BG_RGB)


def update_tiles_for_chunks(dirty_chunks: Iterable[Tuple[int, int]]) -> int:
    """
    Regenerates level-14 tiles from dirty stretched chunks, then propagates
    upward to level 0 updating only parent tiles of modified tiles.
    Returns count of written tile files.
    """
    ensure_dzi_manifest()
    ensure_blank_tile()

    chunks = sorted(set(dirty_chunks))
    if not chunks:
        return 0

    ts = config.TILE_SIZE
    tiles_per_chunk = config.CHUNK_SIZE // ts  # 4
    max_lvl = config.DZI_MAX_LEVEL
    lvl_dir = FILES_DIR / str(max_lvl)
    lvl_dir.mkdir(parents=True, exist_ok=True)

    dirty_tiles: Set[Tuple[int, int]] = set()
    written = 0

    for cx, cy in chunks:
        chunk_png = config.MOSAIC_CHUNKS_DIR / f"stretched_{cx}_{cy}.png"
        if not chunk_png.exists():
            continue
        with Image.open(chunk_png) as chunk_img:
            rgb_chunk = chunk_img.convert("RGB")
            for ly in range(tiles_per_chunk):
                for lx in range(tiles_per_chunk):
                    tx = cx * tiles_per_chunk + lx
                    ty = cy * tiles_per_chunk + ly
                    box = (lx * ts, ly * ts, (lx + 1) * ts, (ly + 1) * ts)
                    tile = rgb_chunk.crop(box)
                    tile.save(_tile_path(max_lvl, tx, ty), format="JPEG", quality=90)
                    dirty_tiles.add((tx, ty))
                    written += 1

    # Propagate bottom-up to level 0
    for level in range(max_lvl - 1, -1, -1):
        parent_dir = FILES_DIR / str(level)
        parent_dir.mkdir(parents=True, exist_ok=True)
        child_w, child_h = _level_dimensions(level + 1)
        par_w, par_h = _level_dimensions(level)

        parent_dirty: Set[Tuple[int, int]] = {(tx // 2, ty // 2) for (tx, ty) in dirty_tiles}
        for ptx, pty in sorted(parent_dirty):
            tile_x0 = ptx * ts
            tile_y0 = pty * ts
            out_w = min(ts, par_w - tile_x0)
            out_h = min(ts, par_h - tile_y0)
            if out_w <= 0 or out_h <= 0:
                continue

            # Composite 2x2 child tiles into a temporary canvas
            child_x0 = ptx * 2 * ts
            child_y0 = pty * 2 * ts
            comp_w = min(ts * 2, child_w - child_x0)
            comp_h = min(ts * 2, child_h - child_y0)
            if comp_w <= 0 or comp_h <= 0:
                continue

            canvas = Image.new("RGB", (comp_w, comp_h), SKY_BG_RGB)
            for dy in (0, 1):
                for dx in (0, 1):
                    ctx = ptx * 2 + dx
                    cty = pty * 2 + dy
                    cx_off = dx * ts
                    cy_off = dy * ts
                    cw = min(ts, comp_w - cx_off)
                    ch = min(ts, comp_h - cy_off)
                    if cw <= 0 or ch <= 0:
                        continue
                    sub_img = _load_tile_or_blank(level + 1, ctx, cty, cw, ch)
                    canvas.paste(sub_img, (cx_off, cy_off))

            down = canvas.resize((out_w, out_h), Image.Resampling.BILINEAR)
            down.save(_tile_path(level, ptx, pty), format="JPEG", quality=90)
            written += 1

        dirty_tiles = parent_dirty

    return written


def reset_tiles() -> None:
    if FILES_DIR.exists():
        import shutil
        shutil.rmtree(FILES_DIR, ignore_errors=True)
    ensure_dzi_manifest()
    ensure_blank_tile()
