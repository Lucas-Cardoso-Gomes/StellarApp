"""
Incremental Disk-Backed Celestial Mosaic Builder.
Maintains a 16384 x 8192 equirectangular sky canvas stored lazily as compressed 1024 x 1024 chunks
(float16 calibrated linear RGB + float32 coverage & SNR/integration weight) in /data/mosaic_state/chunks/.
Applies 2D polynomial background subtraction, B-V white balance, photometric zero-point linear calibration,
and a single global asinh stretch when rendering chunks/tiles.
"""

from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
import json
import math
import os
from pathlib import Path
import shutil
import threading
import time
from typing import Any, Dict, List, Optional, Tuple

import cv2
import numpy as np
from PIL import Image

import config
import hw_accel
import photometry
from wcs_utils import TanSipWcs

NUM_CHUNKS_X = config.MOSAIC_WIDTH // config.CHUNK_SIZE   # 16
NUM_CHUNKS_Y = config.MOSAIC_HEIGHT // config.CHUNK_SIZE  # 8

# Base unmapped sky color (#05070C in RGB [0..255])
SKY_BG_UINT8 = np.array([5, 7, 12], dtype=np.uint8)
SKY_PEDESTAL = 0.024
GLOBAL_STRETCH_BETA = 8.0

_mosaic_meta_lock = threading.RLock()
_cached_mosaic_meta: Optional[Dict[str, Any]] = None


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


def default_global_stretch() -> Dict[str, Any]:
    return {
        "mode": "asinh",
        "black_point": 0.0,
        "scale": 1.0,
        "beta": GLOBAL_STRETCH_BETA,
        "sky_pedestal": SKY_PEDESTAL,
    }


def _load_stored_global_stretch() -> Dict[str, Any]:
    with _mosaic_meta_lock:
        if _cached_mosaic_meta and isinstance(_cached_mosaic_meta.get("global_stretch"), dict):
            return dict(_cached_mosaic_meta["global_stretch"])
    if config.MOSAIC_META_PATH.exists():
        try:
            data = json.loads(config.MOSAIC_META_PATH.read_text(encoding="utf-8"))
            gs = data.get("global_stretch")
            if isinstance(gs, dict) and float(gs.get("scale", 0.0)) > 0.0:
                return {
                    "mode": str(gs.get("mode", "asinh")),
                    "black_point": float(gs.get("black_point", 0.0)),
                    "scale": float(gs.get("scale", 1.0)),
                    "beta": float(gs.get("beta", GLOBAL_STRETCH_BETA)),
                    "sky_pedestal": float(gs.get("sky_pedestal", SKY_PEDESTAL)),
                }
        except Exception:
            pass
    return default_global_stretch()


def _srgb_display_to_global_flux(disp_srgb: np.ndarray, beta: float = GLOBAL_STRETCH_BETA) -> np.ndarray:
    """
    Maps display-referred sRGB [0, 1] (after linearizing) into the global-stretch linear flux domain
    so that applying the single global asinh stretch reproduces natural sRGB tones while blending
    seamlessly with photometrically calibrated linear 16-bit captures.
    """
    # Convert sRGB -> linear light first (physical light), then map to display-equivalent flux
    lin_srgb = srgb_to_linear(disp_srgb)
    # Invert global asinh(beta * L) / asinh(beta) applied to display sRGB
    disp_clean = linear_to_srgb(lin_srgb)
    u = np.clip((disp_clean - SKY_PEDESTAL) / (1.0 - SKY_PEDESTAL), 0.0, 1.0)
    asinh_b = math.asinh(beta)
    flux = np.sinh(u * asinh_b) / beta
    return flux.astype(np.float32)


def prepare_capture_for_mosaic(
    image_rgb: np.ndarray,
    is_linear: bool = True,
    wb_gains: Optional[List[float]] = None,
    flux_scale: Optional[float] = None,
    for_preview: bool = False,
) -> Tuple[np.ndarray, np.ndarray]:
    """
    Prepares a capture for mosaic blending in calibrated linear flux space (single global stretch
    applied later at tile rendering time):
      - Linear inputs: 2D polynomial sky-gradient subtraction (sigma-clipped), optional B-V white
        balance, noise pedestal removal, and photometric zero-point linear scaling (no per-capture stretch
        unless for_preview=True).
      - Non-linear (sRGB JPEG/PNG) inputs: gentle heavy-haze neutralization, sRGB->linear conversion,
        and mapping into the global-stretch linear flux domain.
    Uses in-place float32 operations to minimize peak memory footprint.
    Returns (linear_flux_rgb_float32, valid_mask_uint8).
    """
    h, w = image_rgb.shape[:2]

    if not is_linear:
        valid_mask = (np.max(image_rgb, axis=-1) > 1e-6).astype(np.uint8)
        med_sky = float(np.median(image_rgb[::8, ::8]))
        if med_sky > 0.14:
            bg_small = photometry.estimate_background_poly2d(image_rgb, grid_cells=10, poly_order=2, target_side=96)
            bg = cv2.resize(bg_small, (w, h), interpolation=cv2.INTER_LINEAR)
            excess = np.maximum(0.0, bg - 0.07)
            disp = np.clip(image_rgb - excess * 0.75, 0.0, 1.0).astype(np.float32)
            del bg, excess
        else:
            disp = np.clip(image_rgb, 0.0, 1.0).astype(np.float32)

        if wb_gains is not None and len(wb_gains) == 3:
            lin_s = srgb_to_linear(disp)
            for c in range(3):
                g = float(wb_gains[c])
                if abs(g - 1.0) > 1e-3:
                    lin_s[..., c] *= g
            np.clip(lin_s, 0.0, 1.0, out=lin_s)
            disp = linear_to_srgb(lin_s)
            del lin_s

        if for_preview:
            lin_rgb = srgb_to_linear(disp)
            lin_rgb[valid_mask == 0] = 0.0
            return lin_rgb, valid_mask

        lin_flux = _srgb_display_to_global_flux(disp, beta=GLOBAL_STRETCH_BETA)
        lin_flux[valid_mask == 0] = 0.0
        return lin_flux, valid_mask

    # Linear 16-bit/float science frame: 2D polynomial sky-background gradient removal
    bg_small = photometry.estimate_background_poly2d(image_rgb, grid_cells=12, poly_order=2, target_side=128)
    valid_mask = (np.max(image_rgb, axis=-1) > 1e-6).astype(np.uint8)

    sub = np.empty((h, w, 3), dtype=np.float32)
    for c in range(3):
        bg_c = cv2.resize(bg_small[..., c], (w, h), interpolation=cv2.INTER_LINEAR)
        np.subtract(image_rgb[..., c], bg_c, out=sub[..., c])
        np.maximum(sub[..., c], 0.0, out=sub[..., c])
        if wb_gains is not None and len(wb_gains) == 3:
            g = float(wb_gains[c])
            if abs(g - 1.0) > 1e-3:
                sub[..., c] *= g

    # Measure robust sky noise pedestal on subsampled luminance
    lum_ds = 0.2126 * sub[::4, ::4, 0] + 0.7152 * sub[::4, ::4, 1] + 0.0722 * sub[::4, ::4, 2]
    med = float(np.median(lum_ds))
    mad = float(np.median(np.abs(lum_ds - med)))
    sigma = max(1.4826 * mad, 1e-5)
    floor_val = med + 1.8 * sigma

    sub -= floor_val
    np.maximum(sub, 0.0, out=sub)

    if for_preview:
        hi = float(np.percentile(sub[::4, ::4], 99.95))
        sub *= (1.0 / max(hi, 0.08))
        np.clip(sub, 0.0, 1.0, out=sub)
        beta = GLOBAL_STRETCH_BETA
        sub = (np.arcsinh(beta * sub) / math.asinh(beta)).astype(np.float32)
        sub *= (1.0 - SKY_PEDESTAL)
        sub += SKY_PEDESTAL
        np.clip(sub, 0.0, 1.0, out=sub)
        lin_prev = srgb_to_linear(sub)
        lin_prev[valid_mask == 0] = 0.0
        return lin_prev, valid_mask

    # Calibrated linear flux accumulation (NO per-capture asinh stretch!)
    if flux_scale is not None and flux_scale > 0.0 and math.isfinite(flux_scale):
        sub *= float(flux_scale)
    else:
        hi = float(np.percentile(sub[::4, ::4], 99.95))
        sub *= (1.0 / max(hi, 0.08))

    np.clip(sub, 0.0, 65000.0, out=sub)
    sub[valid_mask == 0] = 0.0
    return sub, valid_mask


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


def _load_chunk_state(npz_path: Path, cs: int) -> Tuple[np.ndarray, np.ndarray, np.ndarray]:
    """
    Loads (comp_rgb_f32, comp_cov_f32, comp_weight_f32) from disk.
    Backward-compatible with:
      - New compressed float16 comp_rgb + float32 comp_cov + float32 comp_weight chunks
      - Old uncompressed float32 comp_rgb + comp_cov chunks (without comp_weight)
      - Legacy sum_rgb + sum_w weighted-sum chunks
    """
    if not npz_path.exists():
        return (
            np.zeros((cs, cs, 3), dtype=np.float32),
            np.zeros((cs, cs), dtype=np.float32),
            np.zeros((cs, cs), dtype=np.float32),
        )
    with np.load(npz_path) as data:
        if "comp_rgb" in data and "comp_cov" in data:
            rgb = data["comp_rgb"].astype(np.float32)
            cov = np.clip(data["comp_cov"].astype(np.float32), 0.0, 1.0)
            if "comp_weight" in data:
                wt = np.maximum(0.0, data["comp_weight"].astype(np.float32))
            else:
                wt = np.where(cov > 1e-5, 60.0, 0.0).astype(np.float32)
            return rgb, cov, wt
        # Legacy weighted-sum chunk fallback
        sum_rgb = data["sum_rgb"].astype(np.float32)
        sum_w = data["sum_w"].astype(np.float32)
        has = sum_w > 1e-6
        safe_w = np.where(has, sum_w, 1.0)
        comp_rgb = np.where(has[..., None], sum_rgb / safe_w[..., None], 0.0).astype(np.float32)
        max_w = float(np.max(sum_w)) if np.any(has) else 1.0
        comp_cov = np.clip(sum_w / max(max_w, 1.0), 0.0, 1.0).astype(np.float32)
        comp_wt = np.where(has, np.maximum(sum_w, 60.0), 0.0).astype(np.float32)
        return comp_rgb, comp_cov, comp_wt


def _linear_to_chunk_u8(
    comp_rgb: np.ndarray,
    comp_cov: np.ndarray,
    global_stretch: Optional[Dict[str, Any]] = None,
) -> np.ndarray:
    """Converts linear composited mosaic chunk + coverage to globally stretched sRGB uint8."""
    gs = global_stretch if global_stretch is not None else _load_stored_global_stretch()
    return hw_accel.get_accelerator().linear_to_chunk_u8(
        comp_rgb,
        comp_cov,
        stretch_bp=float(gs.get("black_point", 0.0)),
        stretch_scale=float(gs.get("scale", 1.0)),
        stretch_beta=float(gs.get("beta", GLOBAL_STRETCH_BETA)),
        sky_pedestal=float(gs.get("sky_pedestal", SKY_PEDESTAL)),
    )


def compute_global_stretch(chunks_dir: Optional[Path] = None) -> Dict[str, Any]:
    """
    Computes a single global asinh stretch (black_point, scale, beta) across all active
    linear mosaic chunks so adjacent captures share an identical tone curve with zero seams.
    """
    base = chunks_dir or config.MOSAIC_CHUNKS_DIR
    samples: List[np.ndarray] = []
    if base.exists():
        for p in sorted(base.glob("chunk_*_*.npz")):
            try:
                with np.load(p) as data:
                    cov = data["comp_cov"] if "comp_cov" in data else data["sum_w"]
                    rgb = data["comp_rgb"] if "comp_rgb" in data else data["sum_rgb"]
                    sub_cov = cov[::8, ::8]
                    mask = sub_cov > 0.25
                    if not np.any(mask):
                        continue
                    sub_rgb = rgb[::8, ::8].astype(np.float32)
                    lum = 0.2126 * sub_rgb[..., 0] + 0.7152 * sub_rgb[..., 1] + 0.0722 * sub_rgb[..., 2]
                    vals = lum[mask]
                    vals = vals[np.isfinite(vals)]
                    if vals.size:
                        samples.append(vals)
            except Exception:
                continue

    if not samples:
        return default_global_stretch()

    all_v = np.concatenate(samples)
    if all_v.size < 32:
        return default_global_stretch()

    p05 = float(np.percentile(all_v, 5.0))
    p9995 = float(np.percentile(all_v, 99.95))
    # Keep black_point near 0 for clean sky-subtracted flux; keep scale stable around 1.0
    bp = max(0.0, min(p05 * 0.5, 0.05))
    scale = float(np.clip(max(p9995 - bp, 0.5), 0.5, 4.0))
    return {
        "mode": "asinh",
        "black_point": round(bp, 6),
        "scale": round(scale, 5),
        "beta": GLOBAL_STRETCH_BETA,
        "sky_pedestal": SKY_PEDESTAL,
    }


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
            dots = vx * np.cos(dd) * np.cos(rr) + vy * np.cos(dd) * math.cos(0.0) * np.sin(rr) + vz * np.sin(dd)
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


def _save_chunk_npz_atomic(
    npz_path: Path,
    comp_rgb: np.ndarray,
    comp_cov: np.ndarray,
    comp_weight: Optional[np.ndarray] = None,
) -> None:
    """Stores chunk compressed with float16 color planes and float32 coverage/weights."""
    npz_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = npz_path.with_name(f".{npz_path.name}.{os.getpid()}.{time.time_ns()}.tmp")
    rgb_f16 = np.clip(comp_rgb, 0.0, 65000.0).astype(np.float16)
    cov_f32 = np.clip(comp_cov, 0.0, 1.0).astype(np.float32)
    try:
        with open(tmp_path, "wb") as f:
            if comp_weight is not None:
                np.savez_compressed(
                    f,
                    comp_rgb=rgb_f16,
                    comp_cov=cov_f32,
                    comp_weight=comp_weight.astype(np.float32),
                )
            else:
                np.savez_compressed(f, comp_rgb=rgb_f16, comp_cov=cov_f32)
        _replace_with_retry(tmp_path, npz_path)
    finally:
        if tmp_path.exists():
            try:
                tmp_path.unlink(missing_ok=True)
            except OSError:
                pass


def finalize_chunks(
    chunks: List[Tuple[int, int]],
    chunks_dir: Optional[Path] = None,
    global_stretch: Optional[Dict[str, Any]] = None,
) -> Dict[str, Any]:
    """
    Computes (if not supplied) and applies a single global asinh stretch across all
    specified chunks, rendering stretched sRGB PNGs ready for DeepZoom tiling.
    Returns the global_stretch dict used.
    """
    cs = config.CHUNK_SIZE
    unique_chunks = sorted(set(chunks))
    gs = global_stretch if global_stretch is not None else compute_global_stretch(chunks_dir=chunks_dir)
    if not unique_chunks:
        return gs

    def _render_one(coord: Tuple[int, int]) -> None:
        cx, cy = coord
        npz_path = _chunk_npz_path(cx, cy, chunks_dir=chunks_dir)
        if not npz_path.exists():
            return
        comp_rgb, comp_cov, _ = _load_chunk_state(npz_path, cs)
        chunk_u8 = _linear_to_chunk_u8(comp_rgb, comp_cov, global_stretch=gs)
        _save_chunk_png_fast(chunk_u8, _chunk_stretched_path(cx, cy, chunks_dir=chunks_dir))

    max_workers = min(len(unique_chunks), hw_accel.get_accelerator().get_recommended_cpu_workers())
    if max_workers <= 1:
        for coord in unique_chunks:
            _render_one(coord)
    else:
        with ThreadPoolExecutor(max_workers=max_workers) as pool:
            list(pool.map(_render_one, unique_chunks))
    return gs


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
    wb_gains: Optional[List[float]] = None,
    flux_scale: Optional[float] = None,
    snr_weight: float = 1.0,
) -> List[Tuple[int, int]]:
    """
    Prepares, pre-filters (when finer than mosaic scale by >1.5x), feathers, projects (Lanczos4),
    and composites a solved capture in calibrated linear flux space onto mosaic chunks using
    overlap-smart SNR/integration-weighted source-over blending (OpenCL GPU with CPU fallback):
      - Honors opacity, feather_pct, is_visible, and LayerOrder strictly.
      - Uses a single global asinh stretch when rendering chunk PNGs.
    Returns list of modified (cx, cy) chunks.
    """
    if not is_visible:
        return []

    op = float(np.clip(opacity, 0.0, 1.0))
    fp = float(np.clip(feather_pct, 0.0, 30.0))
    layer_weight = max(1.0, float(integration_sec or 60.0)) * max(0.25, float(snr_weight or 1.0))
    accel = hw_accel.get_accelerator()

    lin_rgb, valid_mask = prepare_capture_for_mosaic(
        image_rgb,
        is_linear=is_linear,
        wb_gains=wb_gains,
        flux_scale=flux_scale,
        for_preview=False,
    )
    feather = _compute_feather_mask(valid_mask, feather_pct=fp)
    candidates = _find_candidate_chunks(wcs)

    # Anti-aliasing pre-filter ratio: mosaic effective scale vs source capture pixel scale
    mosaic_dec_scale = (180.0 * 3600.0) / float(config.MOSAIC_HEIGHT)
    eff_mosaic_scale = mosaic_dec_scale * max(0.25, math.cos(math.radians(wcs.crval_dec)))
    prefilter_ratio = eff_mosaic_scale / max(wcs.pixel_scale_arcsec, 1e-4)

    gs = _load_stored_global_stretch() if not defer_finalize else default_global_stretch()

    dirty_chunks: List[Tuple[int, int]] = []
    cs = config.CHUNK_SIZE

    with accel.capture_session(lin_rgb, feather, prefilter_ratio=prefilter_ratio) as gpu_cap:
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
            comp_rgb, comp_cov, comp_weight = _load_chunk_state(npz_path, cs)

            # Match residual sky floor gently in linear space where overlap exists with lower mosaic layers
            shifts = [0.0, 0.0, 0.0]
            overlap = (comp_cov > 0.25) & (warped_f > 0.25)
            if op > 0.05 and int(np.sum(overlap)) >= 250:
                existing_vals = comp_rgb[overlap]
                new_vals = warped_rgb[overlap]
                for c in range(3):
                    med_old = float(np.median(existing_vals[:, c]))
                    med_new = float(np.median(new_vals[:, c]))
                    shifts[c] = float(np.clip(med_old - med_new, -0.015, 0.015))

            comp_rgb, comp_cov, chunk_u8 = accel.composite_and_tonemap_chunk(
                comp_rgb,
                comp_cov,
                warped_rgb,
                warped_f,
                opacity=op,
                shifts=(shifts[0], shifts[1], shifts[2]),
                compute_u8=not defer_finalize,
                comp_weight=comp_weight,
                layer_weight=layer_weight,
                stretch_bp=float(gs.get("black_point", 0.0)),
                stretch_scale=float(gs.get("scale", 1.0)),
                stretch_beta=float(gs.get("beta", GLOBAL_STRETCH_BETA)),
                sky_pedestal=float(gs.get("sky_pedestal", SKY_PEDESTAL)),
            )

            _save_chunk_npz_atomic(npz_path, comp_rgb, comp_cov, comp_weight=comp_weight)

            if not defer_finalize and chunk_u8 is not None:
                _save_chunk_png_fast(chunk_u8, _chunk_stretched_path(cx, cy, chunks_dir=chunks_dir))

            dirty_chunks.append((cx, cy))

    if not defer_finalize and chunks_dir is None:
        update_mosaic_metadata(global_stretch=gs)
    return dirty_chunks


def _read_previous_mosaic_version() -> int:
    if not config.MOSAIC_META_PATH.exists():
        return 0
    try:
        data = json.loads(config.MOSAIC_META_PATH.read_text(encoding="utf-8"))
        return int(data.get("mosaic_version") or 0)
    except Exception:
        return 0


def _empty_mosaic_meta() -> Dict[str, Any]:
    return {
        "mosaic_width": config.MOSAIC_WIDTH,
        "mosaic_height": config.MOSAIC_HEIGHT,
        "chunk_size": config.CHUNK_SIZE,
        "active_chunks": 0,
        "active_chunk_coords": [],
        "sky_coverage_pct": 0.0,
        "sky_coverage_sq_deg": 0.0,
        "mosaic_version": 0,
        "global_stretch": default_global_stretch(),
    }


def get_mosaic_metadata(allow_compute: bool = False) -> Dict[str, Any]:
    """
    Thread-safe cached mosaic metadata reader. Never scans chunk files while a worker
    is writing unless allow_compute=True and no cached/disk metadata exists.
    """
    global _cached_mosaic_meta
    with _mosaic_meta_lock:
        if _cached_mosaic_meta is not None:
            return dict(_cached_mosaic_meta)
        if config.MOSAIC_META_PATH.exists():
            try:
                data = json.loads(config.MOSAIC_META_PATH.read_text(encoding="utf-8"))
                _cached_mosaic_meta = data
                return dict(data)
            except Exception:
                pass
        if allow_compute:
            return update_mosaic_metadata()
        return _empty_mosaic_meta()


def update_mosaic_metadata(
    chunks_dir: Optional[Path] = None,
    global_stretch: Optional[Dict[str, Any]] = None,
) -> Dict[str, Any]:
    """Computes spherical cos(dec)-weighted sky coverage across all active chunks and caches meta."""
    global _cached_mosaic_meta
    with _mosaic_meta_lock:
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
        gs = global_stretch if global_stretch is not None else _load_stored_global_stretch()

        meta: Dict[str, Any] = {
            "mosaic_width": config.MOSAIC_WIDTH,
            "mosaic_height": config.MOSAIC_HEIGHT,
            "chunk_size": config.CHUNK_SIZE,
            "active_chunks": active_chunks,
            "active_chunk_coords": active_chunk_coords,
            "sky_coverage_pct": coverage_pct,
            "sky_coverage_sq_deg": coverage_sq_deg,
            "mosaic_version": new_ver,
            "global_stretch": gs,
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
        _cached_mosaic_meta = dict(meta)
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
    """Clears chunk accumulators, stretched PNGs, and cached metadata before a full mosaic reprocess."""
    global _cached_mosaic_meta
    with _mosaic_meta_lock:
        config.MOSAIC_CHUNKS_DIR.mkdir(parents=True, exist_ok=True)
        for p in list(config.MOSAIC_CHUNKS_DIR.glob("*")):
            if p.is_file() and p.name != ".gitkeep":
                _unlink_with_retry(p)
        if config.MOSAIC_META_PATH.exists():
            _unlink_with_retry(config.MOSAIC_META_PATH)
        _cached_mosaic_meta = None
