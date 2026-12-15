"""
Incremental Disk-Backed Celestial Mosaic Builder.
Maintains a 16384 x 8192 equirectangular sky canvas stored lazily as 1024 x 1024 chunks
in /data/mosaic_state/chunks/ to bound RAM usage while accumulating depth across captures.
"""

from __future__ import annotations

import base64
from concurrent.futures import ThreadPoolExecutor
import json
import math
import os
from pathlib import Path
import shutil
import time
from typing import Any, Dict, List, Optional, Tuple
import zlib

import cv2
import numpy as np
from PIL import Image

import config
import hw_accel
from wcs_utils import TanSipWcs

NUM_CHUNKS_X = config.MOSAIC_WIDTH // config.CHUNK_SIZE   # 16
NUM_CHUNKS_Y = config.MOSAIC_HEIGHT // config.CHUNK_SIZE  # 8

# Base unmapped sky color (#05070C in RGB [0..255])
SKY_BG_UINT8 = np.array([5, 7, 12], dtype=np.uint8)
SKY_PEDESTAL = 0.024


def srgb_to_linear(arr: np.ndarray) -> np.ndarray:
    """Converts sRGB [0, 1] to linear light [0, 1] using IEC 61966-2-1 (GPU with CPU fallback)."""
    return hw_accel.get_accelerator().srgb_to_linear(arr)


def linear_to_srgb(arr: np.ndarray) -> np.ndarray:
    """Converts linear light [0, 1] to sRGB [0, 1] using IEC 61966-2-1 (GPU with CPU fallback)."""
    return hw_accel.get_accelerator().linear_to_srgb(arr)


def _replace_with_retry(src: Path, dst: Path, retries: int = 8, delay_sec: float = 0.04) -> None:
    """Windows-safe atomic file replace with brief retry for transient antivirus/reader locks."""
    for attempt in range(retries):
        try:
            os.replace(src, dst)
            return
        except PermissionError:
            if attempt == retries - 1:
                raise
            time.sleep(delay_sec * (attempt + 1))


def _unlink_with_retry(path: Path, retries: int = 8, delay_sec: float = 0.04) -> None:
    """Windows-safe unlink with brief retry."""
    for attempt in range(retries):
        try:
            path.unlink(missing_ok=True)
            return
        except PermissionError:
            if attempt == retries - 1:
                raise
            time.sleep(delay_sec * (attempt + 1))


def _chunk_npz_path(cx: int, cy: int, chunks_dir: Optional[Path] = None) -> Path:
    base = chunks_dir or config.MOSAIC_CHUNKS_DIR
    return base / f"chunk_{cx}_{cy}.npz"


def _chunk_stretched_path(cx: int, cy: int, chunks_dir: Optional[Path] = None) -> Path:
    base = chunks_dir or config.MOSAIC_CHUNKS_DIR
    return base / f"stretched_{cx}_{cy}.png"


def prepare_capture_for_mosaic(
    image_rgb: np.ndarray,
    is_linear: bool = True,
) -> Tuple[np.ndarray, np.ndarray]:
    """
    Prepares a capture for mosaic blending in linear-light space without destroying
    already-stretched smartphone JPEGs/PNGs. Uses OpenCL GPU when available with
    automatic CPU fallback.
    Returns (linear_rgb_float32, valid_mask_uint8).
    """
    h, w = image_rgb.shape[:2]
    accel = hw_accel.get_accelerator()

    if not is_linear:
        # Already-stretched 8-bit sRGB image: preserve crisp stars & natural Milky Way.
        # Gently neutralize only heavy light-pollution haze (high sky floor) without amplifying noise.
        med_sky = float(np.median(image_rgb[::8, ::8]))
        bg_small = None
        if med_sky > 0.14:
            scale = min(0.25, 96.0 / float(max(h, w, 1)))
            sw = max(8, int(round(w * scale)))
            sh = max(8, int(round(h * scale)))
            small = cv2.resize(image_rgb, (sw, sh), interpolation=cv2.INTER_AREA)
            bg_small = cv2.GaussianBlur(small, (0, 0), 12.0).astype(np.float32)

        gpu_res = accel.prepare_srgb_capture(image_rgb, bg_small)
        if gpu_res is not None:
            return gpu_res

        valid_mask = (np.max(image_rgb, axis=-1) > 1e-6).astype(np.uint8)
        if bg_small is not None:
            bg = cv2.resize(bg_small, (w, h), interpolation=cv2.INTER_LINEAR)
            excess = np.maximum(0.0, bg - 0.07)
            disp = np.clip(image_rgb - excess * 0.75, 0.0, 1.0)
        else:
            disp = np.clip(image_rgb, 0.0, 1.0)

        lin_rgb = srgb_to_linear(disp)
        lin_rgb[valid_mask == 0] = 0.0
        return lin_rgb, valid_mask

    # Linear 16-bit/float science stack: subtract smooth sky-glow gradient, anchor dark sky, soft Asinh stretch
    scale = min(0.25, 128.0 / float(max(h, w, 1)))
    sw = max(8, int(round(w * scale)))
    sh = max(8, int(round(h * scale)))
    small = cv2.resize(image_rgb, (sw, sh), interpolation=cv2.INTER_AREA)
    kernel = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (7, 7))

    bg_small = np.empty_like(small, dtype=np.float32)
    for c in range(3):
        ch_small = small[..., c]
        opened = cv2.morphologyEx(ch_small, cv2.MORPH_OPEN, kernel)
        bg_small[..., c] = cv2.GaussianBlur(opened, (0, 0), 12.0)

    gpu_res = accel.prepare_linear_capture(image_rgb, bg_small, sky_pedestal=SKY_PEDESTAL, beta=10.0)
    if gpu_res is not None:
        return gpu_res

    valid_mask = (np.max(image_rgb, axis=-1) > 1e-6).astype(np.uint8)
    sub = np.empty_like(image_rgb, dtype=np.float32)
    for c in range(3):
        bg = cv2.resize(bg_small[..., c], (w, h), interpolation=cv2.INTER_LINEAR)
        sub[..., c] = np.maximum(0.0, image_rgb[..., c] - bg)

    # Robust noise pedestal + high-percentile star peak normalization
    lum = 0.2126 * sub[..., 0] + 0.7152 * sub[..., 1] + 0.0722 * sub[..., 2]
    sample = lum[::4, ::4]
    med = float(np.median(sample))
    mad = float(np.median(np.abs(sample - med)))
    sigma = max(1.4826 * mad, 1e-5)

    clean = np.maximum(0.0, sub - (med + 2.0 * sigma))
    hi = float(np.percentile(clean[::4, ::4], 99.95))
    norm = np.clip(clean / max(hi, 0.08), 0.0, 1.0)

    beta = 10.0
    disp = np.arcsinh(beta * norm) / math.asinh(beta)
    disp = np.clip(disp * (1.0 - SKY_PEDESTAL) + SKY_PEDESTAL, 0.0, 1.0)

    lin_rgb = srgb_to_linear(disp)
    lin_rgb[valid_mask == 0] = 0.0
    return lin_rgb, valid_mask


def _compute_feather_mask(valid_mask: np.ndarray, feather_pct: float = 8.0) -> np.ndarray:
    """
    Computes a smooth [0, 1] distance-transform edge feather mask so seams blend
    gradually into lower layers or dark sky without harsh borders.
    """
    fp = float(np.clip(feather_pct, 0.0, 30.0))
    if fp <= 0.1:
        return (valid_mask > 0).astype(np.float32)

    h, w = valid_mask.shape
    dist = cv2.distanceTransform(valid_mask, cv2.DIST_L2, 5)
    feather_px = max(4.0, (fp / 100.0) * float(min(h, w)))
    t = np.clip(dist / feather_px, 0.0, 1.0)
    smooth = t * t * (3.0 - 2.0 * t)
    return smooth.astype(np.float32)


def _load_chunk_state(npz_path: Path, cs: int) -> Tuple[np.ndarray, np.ndarray]:
    """Loads (comp_rgb, comp_cov) from disk, gracefully upgrading legacy (sum_rgb, sum_w) chunks."""
    if not npz_path.exists():
        return (
            np.zeros((cs, cs, 3), dtype=np.float32),
            np.zeros((cs, cs), dtype=np.float32),
        )
    with np.load(npz_path) as data:
        if "comp_rgb" in data and "comp_cov" in data:
            return data["comp_rgb"].astype(np.float32), np.clip(data["comp_cov"].astype(np.float32), 0.0, 1.0)
        # Legacy weighted-sum chunk fallback
        sum_rgb = data["sum_rgb"].astype(np.float32)
        sum_w = data["sum_w"].astype(np.float32)
        has = sum_w > 1e-6
        safe_w = np.where(has, sum_w, 1.0)
        comp_rgb = np.where(has[..., None], sum_rgb / safe_w[..., None], 0.0).astype(np.float32)
        max_w = float(np.max(sum_w)) if np.any(has) else 1.0
        comp_cov = np.clip(sum_w / max(max_w, 1.0), 0.0, 1.0).astype(np.float32)
        return comp_rgb, comp_cov


def _linear_to_chunk_u8(comp_rgb: np.ndarray, comp_cov: np.ndarray) -> np.ndarray:
    """Converts linear composited mosaic chunk + coverage to calibrated sRGB uint8 PNG (GPU with CPU fallback)."""
    return hw_accel.get_accelerator().linear_to_chunk_u8(comp_rgb, comp_cov)


def _find_candidate_chunks(wcs: TanSipWcs) -> List[Tuple[int, int]]:
    """Finds all 1024x1024 chunks that could intersect the capture footprint."""
    w, h = wcs.image_width, wcs.image_height
    sample_x = np.array([w * 0.5, 0, w - 1, 0, w - 1, w * 0.5, w * 0.5, 0, w - 1], dtype=np.float64)
    sample_y = np.array([h * 0.5, 0, 0, h - 1, h - 1, 0, h - 1, h * 0.5, h * 0.5], dtype=np.float64)
    ras, decs = wcs.pixel_to_world(sample_x, sample_y)

    c_ra, c_dec = math.radians(ras[0]), math.radians(decs[0])
    vx = math.cos(c_dec) * math.cos(c_ra)
    vy = math.cos(c_dec) * math.sin(c_ra)
    vz = math.sin(c_dec)

    max_ang = 0.0
    for r, d in zip(ras[1:], decs[1:]):
        rr, dd = math.radians(r), math.radians(d)
        dot = vx * math.cos(dd) * math.cos(rr) + vy * math.cos(dd) * math.sin(rr) + vz * math.sin(dd)
        ang = math.acos(max(-1.0, min(1.0, dot)))
        if ang > max_ang:
            max_ang = ang

    search_ang = max_ang + math.radians(24.0)
    candidates: List[Tuple[int, int]] = []

    for cy in range(NUM_CHUNKS_Y):
        y0 = cy * config.CHUNK_SIZE
        y1 = (cy + 1) * config.CHUNK_SIZE - 1
        decs_chunk = np.deg2rad(90.0 - 180.0 * (np.linspace(y0, y1, 5) + 0.5) / config.MOSAIC_HEIGHT)
        for cx in range(NUM_CHUNKS_X):
            x0 = cx * config.CHUNK_SIZE
            x1 = (cx + 1) * config.CHUNK_SIZE - 1
            ras_chunk = np.deg2rad(360.0 * (1.0 - (np.linspace(x0, x1, 5) + 0.5) / config.MOSAIC_WIDTH))
            rr, dd = np.meshgrid(ras_chunk, decs_chunk)
            dots = vx * np.cos(dd) * np.cos(rr) + vy * np.cos(dd) * np.sin(rr) + vz * np.sin(dd)
            min_ang = float(np.arccos(np.clip(np.max(dots), -1.0, 1.0)))
            if min_ang <= search_ang:
                candidates.append((cx, cy))

    return candidates


def _save_chunk_png_fast(chunk_u8: np.ndarray, path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = path.with_name(f".{path.name}.{os.getpid()}.{time.time_ns()}.tmp")
    try:
        Image.fromarray(chunk_u8, mode="RGB").save(tmp_path, format="PNG", compress_level=1)
        _replace_with_retry(tmp_path, path)
    finally:
        if tmp_path.exists():
            try:
                tmp_path.unlink(missing_ok=True)
            except OSError:
                pass


def _save_chunk_npz_atomic(npz_path: Path, comp_rgb: np.ndarray, comp_cov: np.ndarray) -> None:
    npz_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = npz_path.with_name(f".{npz_path.name}.{os.getpid()}.{time.time_ns()}.tmp")
    try:
        with open(tmp_path, "wb") as f:
            np.savez(f, comp_rgb=comp_rgb, comp_cov=comp_cov)
        _replace_with_retry(tmp_path, npz_path)
    finally:
        if tmp_path.exists():
            try:
                tmp_path.unlink(missing_ok=True)
            except OSError:
                pass


def finalize_chunks(chunks: List[Tuple[int, int]], chunks_dir: Optional[Path] = None) -> None:
    """Renders stretched sRGB PNGs for the specified chunks (caller updates metadata after tiles)."""
    cs = config.CHUNK_SIZE
    unique_chunks = sorted(set(chunks))
    if not unique_chunks:
        return

    def _render_one(coord: Tuple[int, int]) -> None:
        cx, cy = coord
        npz_path = _chunk_npz_path(cx, cy, chunks_dir=chunks_dir)
        if not npz_path.exists():
            return
        comp_rgb, comp_cov = _load_chunk_state(npz_path, cs)
        chunk_u8 = _linear_to_chunk_u8(comp_rgb, comp_cov)
        _save_chunk_png_fast(chunk_u8, _chunk_stretched_path(cx, cy, chunks_dir=chunks_dir))

    max_workers = min(len(unique_chunks), hw_accel.get_accelerator().get_recommended_cpu_workers())
    if max_workers <= 1:
        for coord in unique_chunks:
            _render_one(coord)
    else:
        with ThreadPoolExecutor(max_workers=max_workers) as pool:
            list(pool.map(_render_one, unique_chunks))


def add_capture_to_mosaic(
    image_rgb: np.ndarray,
    wcs: TanSipWcs,
    integration_sec: float = 60.0,
    is_linear: bool = True,
    opacity: float = 1.0,
    feather_pct: float = 8.0,
    is_visible: bool = True,
    defer_finalize: bool = False,
    chunks_dir: Optional[Path] = None,
) -> List[Tuple[int, int]]:
    """
    Prepares, feathers, projects (Lanczos4), and composites a solved capture ON TOP of
    existing mosaic layers using overlap-smart source-over blending (OpenCL GPU with CPU fallback):
      - In overlapping regions: result = opacity * new + (1 - opacity) * below (feathered smoothly at edges).
      - Over unmapped sky: new capture renders at full natural brightness without dimming.
      - When is_visible=False: capture is skipped completely.
    Returns list of modified (cx, cy) chunks.
    """
    _ = integration_sec  # preserved for API compatibility
    if not is_visible:
        return []

    op = float(np.clip(opacity, 0.0, 1.0))
    fp = float(np.clip(feather_pct, 0.0, 30.0))
    accel = hw_accel.get_accelerator()

    lin_rgb, valid_mask = prepare_capture_for_mosaic(image_rgb, is_linear=is_linear)
    feather = _compute_feather_mask(valid_mask, feather_pct=fp)
    candidates = _find_candidate_chunks(wcs)

    dirty_chunks: List[Tuple[int, int]] = []
    cs = config.CHUNK_SIZE

    with accel.capture_session(lin_rgb, feather) as gpu_cap:
        for cx, cy in candidates:
            x_start = cx * cs
            y_start = cy * cs
            mx = np.arange(x_start, x_start + cs, dtype=np.float64)
            my = np.arange(y_start, y_start + cs, dtype=np.float64)

            ra_1d = (360.0 * (1.0 - (mx + 0.5) / config.MOSAIC_WIDTH)) % 360.0
            dec_1d = 90.0 - 180.0 * ((my + 0.5) / config.MOSAIC_HEIGHT)

            # Fast 17x17 coarse intersection check to skip empty candidate chunks in <0.1ms
            coarse_idx = np.linspace(0, cs - 1, 17, dtype=np.int32)
            c_sx, c_sy = wcs.world_to_pixel_grid(ra_1d[coarse_idx], dec_1d[coarse_idx])
            c_pad = 0.25 * float(max(wcs.image_width, wcs.image_height))
            c_near = (
                np.isfinite(c_sx) & np.isfinite(c_sy)
                & (c_sx >= -c_pad) & (c_sx <= wcs.image_width - 1.0 + c_pad)
                & (c_sy >= -c_pad) & (c_sy <= wcs.image_height - 1.0 + c_pad)
            )
            if not np.any(c_near):
                continue

            warped = gpu_cap.project_and_remap_chunk(wcs, ra_1d, dec_1d)
            if warped is None:
                continue
            warped_rgb, warped_f = warped

            npz_path = _chunk_npz_path(cx, cy, chunks_dir=chunks_dir)
            comp_rgb, comp_cov = _load_chunk_state(npz_path, cs)

            # Match sky floor gently in linear space where overlap exists with lower mosaic layers
            shifts = [0.0, 0.0, 0.0]
            overlap = (comp_cov > 0.25) & (warped_f > 0.25)
            if op > 0.05 and int(np.sum(overlap)) >= 250:
                existing_vals = comp_rgb[overlap]
                new_vals = warped_rgb[overlap]
                for c in range(3):
                    med_old = float(np.median(existing_vals[:, c]))
                    med_new = float(np.median(new_vals[:, c]))
                    shifts[c] = float(np.clip(med_old - med_new, -0.012, 0.012))

            comp_rgb, comp_cov, chunk_u8 = accel.composite_and_tonemap_chunk(
                comp_rgb,
                comp_cov,
                warped_rgb,
                warped_f,
                opacity=op,
                shifts=(shifts[0], shifts[1], shifts[2]),
                compute_u8=not defer_finalize,
            )

            _save_chunk_npz_atomic(npz_path, comp_rgb, comp_cov)

            if not defer_finalize and chunk_u8 is not None:
                _save_chunk_png_fast(chunk_u8, _chunk_stretched_path(cx, cy, chunks_dir=chunks_dir))

            dirty_chunks.append((cx, cy))

    if not defer_finalize and chunks_dir is None:
        update_mosaic_metadata()
    return dirty_chunks


def _read_previous_mosaic_version() -> int:
    if not config.MOSAIC_META_PATH.exists():
        return 0
    try:
        data = json.loads(config.MOSAIC_META_PATH.read_text(encoding="utf-8"))
        return int(data.get("mosaic_version") or 0)
    except Exception:
        return 0


def update_mosaic_metadata(chunks_dir: Optional[Path] = None) -> Dict[str, object]:
    """Computes spherical cos(dec)-weighted sky coverage across all active chunks."""
    total_solid_weight = 0.0
    covered_solid_weight = 0.0
    active_chunks = 0
    active_chunk_coords: List[List[int]] = []

    cs = config.CHUNK_SIZE
    for cy in range(NUM_CHUNKS_Y):
        y_indices = np.arange(cy * cs, (cy + 1) * cs, dtype=np.float64)
        decs = np.deg2rad(90.0 - 180.0 * ((y_indices + 0.5) / config.MOSAIC_HEIGHT))
        row_cos = np.maximum(0.0, np.cos(decs))
        chunk_total_cos = float(np.sum(row_cos) * cs)
        total_solid_weight += chunk_total_cos * NUM_CHUNKS_X

        for cx in range(NUM_CHUNKS_X):
            npz_path = _chunk_npz_path(cx, cy, chunks_dir=chunks_dir)
            if not npz_path.exists():
                continue
            active_chunks += 1
            active_chunk_coords.append([cx, cy])
            with np.load(npz_path) as data:
                cov = data["comp_cov"] if "comp_cov" in data else data["sum_w"]
                covered_per_row = np.sum(cov > 1e-5, axis=1)
                covered_solid_weight += float(np.sum(covered_per_row * row_cos))

    coverage_frac = (covered_solid_weight / total_solid_weight) if total_solid_weight > 0 else 0.0
    coverage_pct = round(coverage_frac * 100.0, 4)
    full_sphere_sq_deg = 41252.96125
    coverage_sq_deg = round(coverage_frac * full_sphere_sq_deg, 2)

    prev_ver = _read_previous_mosaic_version()
    new_ver = max(int(time.time() * 1000), prev_ver + 1)

    meta = {
        "mosaic_width": config.MOSAIC_WIDTH,
        "mosaic_height": config.MOSAIC_HEIGHT,
        "chunk_size": config.CHUNK_SIZE,
        "active_chunks": active_chunks,
        "active_chunk_coords": active_chunk_coords,
        "sky_coverage_pct": coverage_pct,
        "sky_coverage_sq_deg": coverage_sq_deg,
        "mosaic_version": new_ver,
    }
    config.MOSAIC_META_PATH.parent.mkdir(parents=True, exist_ok=True)
    tmp_meta = config.MOSAIC_META_PATH.with_name(f".mosaic_meta.{os.getpid()}.{time.time_ns()}.tmp")
    try:
        tmp_meta.write_text(json.dumps(meta, indent=2), encoding="utf-8")
        _replace_with_retry(tmp_meta, config.MOSAIC_META_PATH)
    finally:
        if tmp_meta.exists():
            try:
                tmp_meta.unlink(missing_ok=True)
            except OSError:
                pass
    return meta


def publish_staged_chunks(staging_chunks_dir: Path) -> None:
    """
    Publishes staged chunk files into config.MOSAIC_CHUNKS_DIR atomically per file,
    removing obsolete chunks from deleted/hidden captures without wiping live chunks mid-rebuild.
    """
    config.MOSAIC_CHUNKS_DIR.mkdir(parents=True, exist_ok=True)
    staged_names: set[str] = set()
    if staging_chunks_dir.exists():
        for p in staging_chunks_dir.iterdir():
            if not p.is_file():
                continue
            staged_names.add(p.name)
            _replace_with_retry(p, config.MOSAIC_CHUNKS_DIR / p.name)

    for existing in list(config.MOSAIC_CHUNKS_DIR.iterdir()):
        if not existing.is_file() or existing.name == ".gitkeep":
            continue
        if existing.name not in staged_names:
            _unlink_with_retry(existing)

    if staging_chunks_dir.exists():
        shutil.rmtree(staging_chunks_dir, ignore_errors=True)


def reset_mosaic_state() -> None:
    """Clears chunk accumulators and stretched PNGs before a full mosaic reprocess."""
    config.MOSAIC_CHUNKS_DIR.mkdir(parents=True, exist_ok=True)
    for p in list(config.MOSAIC_CHUNKS_DIR.glob("*")):
        if p.is_file() and p.name != ".gitkeep":
            _unlink_with_retry(p)
    if config.MOSAIC_META_PATH.exists():
        _unlink_with_retry(config.MOSAIC_META_PATH)
