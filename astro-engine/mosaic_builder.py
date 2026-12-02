"""
Incremental Disk-Backed Celestial Mosaic Builder.
Maintains a 16384 x 8192 equirectangular sky canvas stored lazily as 1024 x 1024 chunks
in /data/mosaic_state/chunks/ to bound RAM usage while accumulating depth across captures.
"""

from __future__ import annotations

import json
import math
from pathlib import Path
from typing import Dict, List, Set, Tuple

import cv2
import numpy as np
from PIL import Image

import config
from wcs_utils import TanSipWcs

NUM_CHUNKS_X = config.MOSAIC_WIDTH // config.CHUNK_SIZE   # 16
NUM_CHUNKS_Y = config.MOSAIC_HEIGHT // config.CHUNK_SIZE  # 8

# Base unmapped sky color (#05070C in RGB [0..255])
SKY_BG_UINT8 = np.array([5, 7, 12], dtype=np.uint8)
SKY_PEDESTAL = 0.004


def _chunk_npz_path(cx: int, cy: int) -> Path:
    return config.MOSAIC_CHUNKS_DIR / f"chunk_{cx}_{cy}.npz"


def _chunk_stretched_path(cx: int, cy: int) -> Path:
    return config.MOSAIC_CHUNKS_DIR / f"stretched_{cx}_{cy}.png"


def _equalize_background(image_rgb: np.ndarray) -> Tuple[np.ndarray, np.ndarray]:
    """
    Models and subtracts smooth sky-glow / light-pollution gradient per RGB channel,
    preserving stars and nebulae above a calibrated dark-sky pedestal.
    Returns (equalized_rgb_float32, valid_mask_uint8).
    """
    h, w = image_rgb.shape[:2]
    valid_mask = (np.max(image_rgb, axis=-1) > 1e-6).astype(np.uint8)

    scale = 0.125 if min(h, w) >= 512 else 0.25
    small = cv2.resize(image_rgb, (0, 0), fx=scale, fy=scale, interpolation=cv2.INTER_AREA)
    kernel = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (11, 11))

    eq = np.empty_like(image_rgb, dtype=np.float32)
    for c in range(3):
        ch_small = small[..., c]
        opened = cv2.morphologyEx(ch_small, cv2.MORPH_OPEN, kernel)
        blurred = cv2.GaussianBlur(opened, (21, 21), 7.0)
        bg = cv2.resize(blurred, (w, h), interpolation=cv2.INTER_LINEAR)
        sub = np.maximum(0.0, image_rgb[..., c] - bg)
        # Normalize dynamic scale robustly against bright 99.7th percentile
        hi = float(np.percentile(sub[::4, ::4], 99.7))
        gain = 0.45 / max(hi, 0.08)
        eq[..., c] = np.clip(sub * gain + SKY_PEDESTAL, 0.0, 1.0)

    eq[valid_mask == 0] = 0.0
    return eq, valid_mask


def _compute_feather_weights(valid_mask: np.ndarray, integration_sec: float) -> np.ndarray:
    """
    Computes smooth distance-transform feather mask scaled by total integration time
    so deeper stacks carry higher weight in overlapping regions without visible seams.
    """
    h, w = valid_mask.shape
    dist = cv2.distanceTransform(valid_mask, cv2.DIST_L2, 5)
    feather_px = max(16.0, 0.08 * min(h, w))
    t = np.clip(dist / feather_px, 0.0, 1.0)
    # Smoothstep Hermite ramp
    smooth = t * t * (3.0 - 2.0 * t)
    snr_weight = max(1.0, float(integration_sec))
    return (smooth * snr_weight).astype(np.float32)


def _asinh_stretch_chunk(mean_rgb: np.ndarray, sum_weight: np.ndarray) -> np.ndarray:
    """Applies calibrated global Asinh stretch to an accumulated linear mosaic chunk."""
    has_data = sum_weight > 1e-6
    out = np.empty((mean_rgb.shape[0], mean_rgb.shape[1], 3), dtype=np.uint8)
    out[...] = SKY_BG_UINT8

    if not np.any(has_data):
        return out

    beta = 14.0
    inv_asinh = 1.0 / math.asinh(beta)
    sub = np.maximum(0.0, mean_rgb - SKY_PEDESTAL)
    stretched = np.clip(np.arcsinh(beta * (sub / 0.25)) * inv_asinh, 0.0, 1.0)
    # Mild sRGB gamma boost
    srgb = np.where(
        stretched <= 0.0031308,
        12.92 * stretched,
        1.055 * np.power(np.maximum(stretched, 1e-7), 1.0 / 2.4) - 0.055,
    )
    rgb_u8 = np.clip(srgb * 255.0 + 0.5, 0, 255).astype(np.uint8)
    # Blend dark sky pedestal smoothly on faint borders
    out[has_data] = np.maximum(rgb_u8[has_data], SKY_BG_UINT8)
    return out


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


def add_capture_to_mosaic(
    image_rgb: np.ndarray,
    wcs: TanSipWcs,
    integration_sec: float = 60.0,
) -> List[Tuple[int, int]]:
    """
    Background-equalizes, feathers, projects, and blends a solved capture into
    the incremental master mosaic on disk. Returns list of modified (cx, cy) chunks.
    """
    eq_rgb, valid_mask = _equalize_background(image_rgb)
    weights = _compute_feather_weights(valid_mask, integration_sec)
    candidates = _find_candidate_chunks(wcs)

    dirty_chunks: List[Tuple[int, int]] = []
    cs = config.CHUNK_SIZE

    for cx, cy in candidates:
        x_start = cx * cs
        y_start = cy * cs
        mx = np.arange(x_start, x_start + cs, dtype=np.float64)
        my = np.arange(y_start, y_start + cs, dtype=np.float64)

        ra_1d = (360.0 * (1.0 - (mx + 0.5) / config.MOSAIC_WIDTH)) % 360.0
        dec_1d = 90.0 - 180.0 * ((my + 0.5) / config.MOSAIC_HEIGHT)
        ra_grid, dec_grid = np.meshgrid(ra_1d, dec_1d)

        src_x, src_y = wcs.world_to_pixel(ra_grid, dec_grid)
        inside = (
            np.isfinite(src_x)
            & np.isfinite(src_y)
            & (src_x >= 0.0) & (src_x <= wcs.image_width - 1.0)
            & (src_y >= 0.0) & (src_y <= wcs.image_height - 1.0)
        )
        if not np.any(inside):
            continue

        map_x = np.where(inside, src_x, -10.0).astype(np.float32)
        map_y = np.where(inside, src_y, -10.0).astype(np.float32)

        warped_rgb = cv2.remap(
            eq_rgb, map_x, map_y,
            interpolation=cv2.INTER_LINEAR,
            borderMode=cv2.BORDER_CONSTANT,
            borderValue=(0.0, 0.0, 0.0),
        )
        warped_w = cv2.remap(
            weights, map_x, map_y,
            interpolation=cv2.INTER_LINEAR,
            borderMode=cv2.BORDER_CONSTANT,
            borderValue=0.0,
        )
        warped_w = np.where(inside, warped_w, 0.0).astype(np.float32)
        if float(np.max(warped_w)) <= 1e-6:
            continue

        npz_path = _chunk_npz_path(cx, cy)
        if npz_path.exists():
            with np.load(npz_path) as data:
                sum_rgb = data["sum_rgb"].astype(np.float32)
                sum_w = data["sum_w"].astype(np.float32)
        else:
            sum_rgb = np.zeros((cs, cs, 3), dtype=np.float32)
            sum_w = np.zeros((cs, cs), dtype=np.float32)

        # Match sky pedestal seamlessly where overlap exists with prior mosaic frames
        overlap = (sum_w > 1e-4) & (warped_w > 1e-4)
        if np.sum(overlap) >= 250:
            existing_mean = sum_rgb[overlap] / sum_w[overlap, None]
            new_vals = warped_rgb[overlap]
            for c in range(3):
                med_old = float(np.median(existing_mean[:, c]))
                med_new = float(np.median(new_vals[:, c]))
                shift = np.clip(med_old - med_new, -0.05, 0.05)
                warped_rgb[..., c] = np.clip(warped_rgb[..., c] + shift, 0.0, 1.0)

        sum_rgb += warped_rgb * warped_w[..., None]
        sum_w += warped_w

        np.savez(npz_path, sum_rgb=sum_rgb, sum_w=sum_w)

        safe_w = np.where(sum_w > 1e-6, sum_w, 1.0)
        mean_rgb = sum_rgb / safe_w[..., None]
        stretched_u8 = _asinh_stretch_chunk(mean_rgb, sum_w)
        Image.fromarray(stretched_u8, mode="RGB").save(_chunk_stretched_path(cx, cy))

        dirty_chunks.append((cx, cy))

    update_mosaic_metadata()
    return dirty_chunks


def update_mosaic_metadata() -> Dict[str, object]:
    """Computes spherical cos(dec)-weighted sky coverage across all active chunks."""
    total_solid_weight = 0.0
    covered_solid_weight = 0.0
    active_chunks = 0

    # Precompute cos(dec) per row of a chunk
    cs = config.CHUNK_SIZE
    for cy in range(NUM_CHUNKS_Y):
        y_indices = np.arange(cy * cs, (cy + 1) * cs, dtype=np.float64)
        decs = np.deg2rad(90.0 - 180.0 * ((y_indices + 0.5) / config.MOSAIC_HEIGHT))
        row_cos = np.maximum(0.0, np.cos(decs))
        chunk_total_cos = float(np.sum(row_cos) * cs)
        total_solid_weight += chunk_total_cos * NUM_CHUNKS_X

        for cx in range(NUM_CHUNKS_X):
            npz_path = _chunk_npz_path(cx, cy)
            if not npz_path.exists():
                continue
            active_chunks += 1
            with np.load(npz_path) as data:
                sum_w = data["sum_w"]
                covered_per_row = np.sum(sum_w > 1e-5, axis=1)
                covered_solid_weight += float(np.sum(covered_per_row * row_cos))

    coverage_frac = (covered_solid_weight / total_solid_weight) if total_solid_weight > 0 else 0.0
    coverage_pct = round(coverage_frac * 100.0, 4)
    full_sphere_sq_deg = 41252.96125
    coverage_sq_deg = round(coverage_frac * full_sphere_sq_deg, 2)

    meta = {
        "mosaic_width": config.MOSAIC_WIDTH,
        "mosaic_height": config.MOSAIC_HEIGHT,
        "chunk_size": config.CHUNK_SIZE,
        "active_chunks": active_chunks,
        "sky_coverage_pct": coverage_pct,
        "sky_coverage_sq_deg": coverage_sq_deg,
    }
    config.MOSAIC_META_PATH.write_text(json.dumps(meta, indent=2), encoding="utf-8")
    return meta


def reset_mosaic_state() -> None:
    """Clears chunk accumulators and stretched PNGs before a full mosaic reprocess."""
    for p in config.MOSAIC_CHUNKS_DIR.glob("*"):
        if p.is_file():
            p.unlink()
    if config.MOSAIC_META_PATH.exists():
        config.MOSAIC_META_PATH.unlink()
