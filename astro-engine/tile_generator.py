"""
Incremental DeepZoom (.dzi + pyramid JPEG tiles) generator for OpenSeadragon.
Builds ALL pyramid levels (14 down to 0) directly from lossless raw uint8 chunk buffers
(never re-decoding child JPEGs, eliminating generational compression artifacts).
"""

from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
import math
import os
from pathlib import Path
import shutil
import time
from typing import Dict, Iterable, List, Optional, Set, Tuple

import cv2
import numpy as np
from PIL import Image

import config
import hw_accel

DZI_PATH = config.MOSAIC_TILES_DIR / "sky_mosaic.dzi"
FILES_DIR = config.MOSAIC_TILES_DIR / "sky_mosaic_files"
BLANK_TILE_PATH = config.MOSAIC_TILES_DIR / "blank_tile.jpg"

SKY_BG_RGB = (5, 7, 12)
SKY_BG_ARR = np.array(SKY_BG_RGB, dtype=np.uint8)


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


def _save_arr_jpeg_atomic(arr_rgb: np.ndarray, path: Path, quality: int = 95, subsampling: int = 0) -> None:
    _save_jpeg_atomic(Image.fromarray(arr_rgb, mode="RGB"), path, quality=quality, subsampling=subsampling)


def _tile_path(level: int, tx: int, ty: int, files_dir: Optional[Path] = None) -> Path:
    base = files_dir or FILES_DIR
    return base / str(level) / f"{tx}_{ty}.jpg"


def _load_lossless_chunk_rgb(chunk_png: Path) -> Optional[np.ndarray]:
    if not chunk_png.exists():
        return None
    with Image.open(chunk_png) as im:
        return np.asarray(im.convert("RGB"), dtype=np.uint8)


def _downsample_rgb(arr_rgb: np.ndarray, out_w: int, out_h: int) -> np.ndarray:
    if arr_rgb.shape[1] == out_w and arr_rgb.shape[0] == out_h:
        return arr_rgb
    return cv2.resize(arr_rgb, (out_w, out_h), interpolation=cv2.INTER_AREA)


def update_tiles_for_chunks(
    dirty_chunks: Iterable[Tuple[int, int]],
    chunks_dir: Optional[Path] = None,
    files_dir: Optional[Path] = None,
) -> int:
    """
    Regenerates DeepZoom pyramid levels 14 -> 0 from lossless stretched chunk PNGs:
      - Levels 14, 13, 12 map strictly inside single chunks (4x4, 2x2, 1x1 tiles per chunk),
        so all three levels are built directly from each chunk's raw lossless uint8 buffer.
      - Levels 11 -> 0 are built bottom-up strictly from in-memory raw uint8 buffers
        (reading any non-dirty sibling chunk from its lossless stretched PNG, never decoding JPEGs).
    Returns count of written JPEG tile files.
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
    max_lvl = config.DZI_MAX_LEVEL  # 14
    # Number of pyramid levels per chunk before 1 tile == 1 chunk: log2(1024/256) = 2 -> lvl 14, 13, 12
    chunk_tile_levels = int(round(math.log2(config.CHUNK_SIZE // ts)))
    l_chunk_root = max_lvl - chunk_tile_levels  # 12

    for lvl in range(l_chunk_root, max_lvl + 1):
        (out_files_dir / str(lvl)).mkdir(parents=True, exist_ok=True)

    max_workers = hw_accel.get_accelerator().get_recommended_cpu_workers()
    l_root_buffers: Dict[Tuple[int, int], np.ndarray] = {}
    written = 0

    def _process_chunk_pyramid(coord: Tuple[int, int]) -> Tuple[Tuple[int, int], Optional[np.ndarray], int]:
        cx, cy = coord
        chunk_arr = _load_lossless_chunk_rgb(src_chunks_dir / f"stretched_{cx}_{cy}.png")
        if chunk_arr is None:
            return coord, None, 0

        local_written = 0
        cur = chunk_arr  # 1024x1024x3 at max_lvl (14)
        for step in range(chunk_tile_levels + 1):
            lvl = max_lvl - step
            tiles_per_side = (config.CHUNK_SIZE // ts) >> step  # 4, 2, 1
            if step > 0:
                target_side = tiles_per_side * ts
                cur = _downsample_rgb(cur, target_side, target_side)

            for ly in range(tiles_per_side):
                for lx in range(tiles_per_side):
                    tx = cx * tiles_per_side + lx
                    ty = cy * tiles_per_side + ly
                    tile_arr = cur[ly * ts : (ly + 1) * ts, lx * ts : (lx + 1) * ts]
                    _save_arr_jpeg_atomic(tile_arr, _tile_path(lvl, tx, ty, files_dir=out_files_dir), quality=95, subsampling=0)
                    local_written += 1

        # cur is now the lossless 256x256 raw buffer for level l_chunk_root (12)
        return coord, cur, local_written

    with ThreadPoolExecutor(max_workers=max_workers) as pool:
        if len(chunks) <= 1:
            results = [_process_chunk_pyramid(c) for c in chunks]
        else:
            results = list(pool.map(_process_chunk_pyramid, chunks))

        for coord, root_buf, cnt in results:
            written += cnt
            if root_buf is not None:
                l_root_buffers[coord] = root_buf

        if not l_root_buffers:
            return written

        # Build levels (l_chunk_root - 1) down to 0 strictly from lossless raw uint8 buffers
        # For any non-dirty sibling at l_chunk_root, read its lossless stretched PNG directly (never a JPEG!).
        child_buffers: Dict[Tuple[int, int], np.ndarray] = l_root_buffers
        dirty_tiles: Set[Tuple[int, int]] = set(l_root_buffers.keys())

        def _get_lossless_child(
            child_lvl: int,
            ctx: int,
            cty: int,
            cw: int,
            ch: int,
            buf_map: Dict[Tuple[int, int], np.ndarray],
        ) -> np.ndarray:
            existing = buf_map.get((ctx, cty))
            if existing is not None:
                return existing[:ch, :cw]
            # For siblings at l_chunk_root (level 12), load lossless chunk PNG directly if present
            if child_lvl == l_chunk_root:
                sib_arr = _load_lossless_chunk_rgb(src_chunks_dir / f"stretched_{ctx}_{cty}.png")
                if sib_arr is not None:
                    sib_256 = _downsample_rgb(sib_arr, ts, ts)
                    return sib_256[:ch, :cw]
            else:
                # Reconstruct non-dirty sibling above l_chunk_root directly from its underlying lossless chunks
                factor = 1 << (l_chunk_root - child_lvl)
                cx0, cy0 = ctx * factor, cty * factor
                any_chunk = False
                for scy in range(cy0, cy0 + factor):
                    for scx in range(cx0, cx0 + factor):
                        if (src_chunks_dir / f"stretched_{scx}_{scy}.png").exists():
                            any_chunk = True
                            break
                    if any_chunk:
                        break
                if any_chunk:
                    sub_sz = max(1, ts // factor)
                    comp = np.empty((factor * sub_sz, factor * sub_sz, 3), dtype=np.uint8)
                    comp[...] = SKY_BG_ARR
                    for dy_c in range(factor):
                        for dx_c in range(factor):
                            scx, scy = cx0 + dx_c, cy0 + dy_c
                            s_arr = _load_lossless_chunk_rgb(src_chunks_dir / f"stretched_{scx}_{scy}.png")
                            if s_arr is not None:
                                comp[
                                    dy_c * sub_sz : (dy_c + 1) * sub_sz,
                                    dx_c * sub_sz : (dx_c + 1) * sub_sz,
                                ] = _downsample_rgb(s_arr, sub_sz, sub_sz)
                    if comp.shape[1] != cw or comp.shape[0] != ch:
                        comp = _downsample_rgb(comp, cw, ch)
                    return comp[:ch, :cw]

            blank = np.empty((ch, cw, 3), dtype=np.uint8)
            blank[...] = SKY_BG_ARR
            return blank

        for level in range(l_chunk_root - 1, -1, -1):
            parent_dir = out_files_dir / str(level)
            parent_dir.mkdir(parents=True, exist_ok=True)
            child_w, child_h = _level_dimensions(level + 1)
            par_w, par_h = _level_dimensions(level)

            parent_dirty: Set[Tuple[int, int]] = {(tx // 2, ty // 2) for (tx, ty) in dirty_tiles}
            sorted_parents = sorted(parent_dirty)
            next_buffers: Dict[Tuple[int, int], np.ndarray] = {}

            def _build_parent(
                coord: Tuple[int, int],
                _lvl: int = level,
                _cw: int = child_w,
                _ch: int = child_h,
                _pw: int = par_w,
                _ph: int = par_h,
                _cbufs: Dict[Tuple[int, int], np.ndarray] = child_buffers,
            ) -> Tuple[Tuple[int, int], Optional[np.ndarray], int]:
                ptx, pty = coord
                tile_x0 = ptx * ts
                tile_y0 = pty * ts
                out_w = min(ts, _pw - tile_x0)
                out_h = min(ts, _ph - tile_y0)
                if out_w <= 0 or out_h <= 0:
                    return coord, None, 0

                child_x0 = ptx * 2 * ts
                child_y0 = pty * 2 * ts
                comp_w = min(ts * 2, _cw - child_x0)
                comp_h = min(ts * 2, _ch - child_y0)
                if comp_w <= 0 or comp_h <= 0:
                    return coord, None, 0

                canvas = np.empty((comp_h, comp_w, 3), dtype=np.uint8)
                canvas[...] = SKY_BG_ARR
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
                        sub_arr = _get_lossless_child(_lvl + 1, ctx, cty, cw, ch, _cbufs)
                        canvas[cy_off : cy_off + ch, cx_off : cx_off + cw] = sub_arr

                down = _downsample_rgb(canvas, out_w, out_h)
                _save_arr_jpeg_atomic(down, _tile_path(_lvl, ptx, pty, files_dir=out_files_dir), quality=95, subsampling=0)
                return coord, down, 1

            if len(sorted_parents) <= 2:
                par_res = [_build_parent(c) for c in sorted_parents]
            else:
                par_res = list(pool.map(_build_parent, sorted_parents))

            for coord, buf, cnt in par_res:
                written += cnt
                if buf is not None:
                    next_buffers[coord] = buf

            child_buffers = next_buffers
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
