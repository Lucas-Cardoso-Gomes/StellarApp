"""
Incremental DeepZoom (.dzi + pyramid JPEG tiles) generator for OpenSeadragon.
Updates only tiles intersecting dirty mosaic chunks and their ancestor pyramid nodes.
"""

from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
import math
import os
from pathlib import Path
import shutil
import time
from typing import Iterable, List, Optional, Set, Tuple

from PIL import Image

import config
import hw_accel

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


def _replace_with_retry(src: Path, dst: Path, retries: int = 8, delay_sec: float = 0.04) -> None:
    for attempt in range(retries):
        try:
            os.replace(src, dst)
            return
        except PermissionError:
            if attempt == retries - 1:
                raise
            time.sleep(delay_sec * (attempt + 1))


def _unlink_with_retry(path: Path, retries: int = 8, delay_sec: float = 0.04) -> None:
    for attempt in range(retries):
        try:
            path.unlink(missing_ok=True)
            return
        except PermissionError:
            if attempt == retries - 1:
                raise
            time.sleep(delay_sec * (attempt + 1))


def _save_jpeg_atomic(img: Image.Image, path: Path, quality: int = 95, subsampling: int = 0) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = path.with_name(f".{path.name}.{os.getpid()}.{time.time_ns()}.tmp")
    try:
        img.save(tmp_path, format="JPEG", quality=quality, subsampling=subsampling)
        _replace_with_retry(tmp_path, path)
    finally:
        if tmp_path.exists():
            try:
                tmp_path.unlink(missing_ok=True)
            except OSError:
                pass


def _tile_path(level: int, tx: int, ty: int, files_dir: Optional[Path] = None) -> Path:
    base = files_dir or FILES_DIR
    return base / str(level) / f"{tx}_{ty}.jpg"


def _load_tile_or_blank(
    level: int,
    tx: int,
    ty: int,
    target_w: int,
    target_h: int,
    files_dir: Optional[Path] = None,
) -> Image.Image:
    p = _tile_path(level, tx, ty, files_dir=files_dir)
    if p.exists():
        with Image.open(p) as im:
            rgb = im.convert("RGB")
            if rgb.size != (target_w, target_h):
                rgb = rgb.crop((0, 0, target_w, target_h))
            return rgb
    return Image.new("RGB", (target_w, target_h), SKY_BG_RGB)


def update_tiles_for_chunks(
    dirty_chunks: Iterable[Tuple[int, int]],
    chunks_dir: Optional[Path] = None,
    files_dir: Optional[Path] = None,
) -> int:
    """
    Regenerates level-14 tiles from dirty stretched chunks, then propagates
    upward to level 0 updating only parent tiles of modified tiles.
    Returns count of written tile files.
    """
    if files_dir is None:
        ensure_dzi_manifest()
        ensure_blank_tile()
    else:
        files_dir.mkdir(parents=True, exist_ok=True)

    chunks = sorted(set(dirty_chunks))
    if not chunks:
        return 0

    src_chunks_dir = chunks_dir or config.MOSAIC_CHUNKS_DIR
    out_files_dir = files_dir or FILES_DIR

    ts = config.TILE_SIZE
    tiles_per_chunk = config.CHUNK_SIZE // ts  # 4
    max_lvl = config.DZI_MAX_LEVEL
    lvl_dir = out_files_dir / str(max_lvl)
    lvl_dir.mkdir(parents=True, exist_ok=True)

    dirty_tiles: Set[Tuple[int, int]] = set()
    written = 0
    max_workers = hw_accel.get_accelerator().get_recommended_cpu_workers()

    def _slice_chunk(coord: Tuple[int, int]) -> List[Tuple[int, int]]:
        cx, cy = coord
        chunk_png = src_chunks_dir / f"stretched_{cx}_{cy}.png"
        if not chunk_png.exists():
            return []
        local_tiles: List[Tuple[int, int]] = []
        with Image.open(chunk_png) as chunk_img:
            rgb_chunk = chunk_img.convert("RGB")
            for ly in range(tiles_per_chunk):
                for lx in range(tiles_per_chunk):
                    tx = cx * tiles_per_chunk + lx
                    ty = cy * tiles_per_chunk + ly
                    box = (lx * ts, ly * ts, (lx + 1) * ts, (ly + 1) * ts)
                    tile = rgb_chunk.crop(box)
                    _save_jpeg_atomic(tile, _tile_path(max_lvl, tx, ty, files_dir=out_files_dir), quality=95, subsampling=0)
                    local_tiles.append((tx, ty))
        return local_tiles

    with ThreadPoolExecutor(max_workers=max_workers) as pool:
        if len(chunks) <= 1:
            for coord in chunks:
                tlist = _slice_chunk(coord)
                dirty_tiles.update(tlist)
                written += len(tlist)
        else:
            for tlist in pool.map(_slice_chunk, chunks):
                dirty_tiles.update(tlist)
                written += len(tlist)

        # Propagate bottom-up to level 0 (parallel within each level)
        for level in range(max_lvl - 1, -1, -1):
            parent_dir = out_files_dir / str(level)
            parent_dir.mkdir(parents=True, exist_ok=True)
            child_w, child_h = _level_dimensions(level + 1)
            par_w, par_h = _level_dimensions(level)

            parent_dirty: Set[Tuple[int, int]] = {(tx // 2, ty // 2) for (tx, ty) in dirty_tiles}
            sorted_parents = sorted(parent_dirty)

            def _build_parent(coord: Tuple[int, int], _lvl: int = level, _cw: int = child_w, _ch: int = child_h, _pw: int = par_w, _ph: int = par_h) -> int:
                ptx, pty = coord
                tile_x0 = ptx * ts
                tile_y0 = pty * ts
                out_w = min(ts, _pw - tile_x0)
                out_h = min(ts, _ph - tile_y0)
                if out_w <= 0 or out_h <= 0:
                    return 0

                child_x0 = ptx * 2 * ts
                child_y0 = pty * 2 * ts
                comp_w = min(ts * 2, _cw - child_x0)
                comp_h = min(ts * 2, _ch - child_y0)
                if comp_w <= 0 or comp_h <= 0:
                    return 0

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
                        sub_img = _load_tile_or_blank(_lvl + 1, ctx, cty, cw, ch, files_dir=out_files_dir)
                        canvas.paste(sub_img, (cx_off, cy_off))

                down = canvas.resize((out_w, out_h), Image.Resampling.LANCZOS)
                _save_jpeg_atomic(down, _tile_path(_lvl, ptx, pty, files_dir=out_files_dir), quality=95, subsampling=0)
                return 1

            if len(sorted_parents) <= 2:
                for coord in sorted_parents:
                    written += _build_parent(coord)
            else:
                written += sum(pool.map(_build_parent, sorted_parents))

            dirty_tiles = parent_dirty

    return written


def publish_staged_tiles(staging_files_dir: Path) -> None:
    """
    Publishes a freshly built DeepZoom pyramid from staging_files_dir into FILES_DIR,
    atomically replacing updated tiles and deleting obsolete tiles without wiping live
    tiles before the rebuild completes.
    """
    ensure_dzi_manifest()
    ensure_blank_tile()

    staged_rel: Set[Tuple[str, str]] = set()
    if staging_files_dir.exists():
        for lvl_dir in staging_files_dir.iterdir():
            if not lvl_dir.is_dir():
                continue
            dst_lvl_dir = FILES_DIR / lvl_dir.name
            dst_lvl_dir.mkdir(parents=True, exist_ok=True)
            for tile_file in lvl_dir.iterdir():
                if not tile_file.is_file():
                    continue
                staged_rel.add((lvl_dir.name, tile_file.name))
                _replace_with_retry(tile_file, dst_lvl_dir / tile_file.name)

    # Remove obsolete tiles from prior mosaic versions (e.g. deleted captures)
    if FILES_DIR.exists():
        for lvl_dir in list(FILES_DIR.iterdir()):
            if not lvl_dir.is_dir():
                continue
            for existing_tile in list(lvl_dir.iterdir()):
                if not existing_tile.is_file():
                    continue
                if (lvl_dir.name, existing_tile.name) not in staged_rel:
                    _unlink_with_retry(existing_tile)

    if staging_files_dir.exists():
        shutil.rmtree(staging_files_dir, ignore_errors=True)


def reset_tiles() -> None:
    if FILES_DIR.exists():
        for lvl_dir in list(FILES_DIR.iterdir()):
            if lvl_dir.is_dir():
                for tile_file in list(lvl_dir.iterdir()):
                    if tile_file.is_file():
                        _unlink_with_retry(tile_file)
            elif lvl_dir.is_file():
                _unlink_with_retry(lvl_dir)
    ensure_dzi_manifest()
    ensure_blank_tile()
