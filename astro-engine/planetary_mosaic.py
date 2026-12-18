"""
Incremental Planetary Mosaic Builder, Terminator Masking, Temporal Layer Storage,
and Offline Procedural Reference Texture Generator (Moon, Mars, Jupiter, Saturn).
"""

from __future__ import annotations

import json
import math
import os
from pathlib import Path
import time
from typing import Any, Dict, Optional, Tuple

import cv2
import numpy as np
from PIL import Image

import config
import planetary_ephemeris as ephem
from planetary_solver import PlanetaryReprojectionResult


def _replace_with_retry(src: Path, dst: Path, retries: int = 8, delay_sec: float = 0.04) -> None:
    for attempt in range(retries):
        try:
            os.replace(src, dst)
            return
        except PermissionError:
            if attempt == retries - 1:
                raise
            time.sleep(delay_sec * (attempt + 1))


def _save_png_atomic(arr_u8: np.ndarray, path: Path, mode: str = "RGB") -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(f".{path.name}.{os.getpid()}.{time.time_ns()}.tmp")
    try:
        Image.fromarray(arr_u8, mode=mode).save(tmp, format="PNG", compress_level=2)
        _replace_with_retry(tmp, path)
    finally:
        if tmp.exists():
            try:
                tmp.unlink(missing_ok=True)
            except OSError:
                pass


def _save_npz_atomic(path: Path, **arrays: np.ndarray) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(f".{path.name}.{os.getpid()}.{time.time_ns()}.tmp")
    try:
        with open(tmp, "wb") as f:
            np.savez(f, **arrays)
        _replace_with_retry(tmp, path)
    finally:
        if tmp.exists():
            try:
                tmp.unlink(missing_ok=True)
            except OSError:
                pass


def _smoothstep(edge0: float, edge1: float, x: np.ndarray) -> np.ndarray:
    t = np.clip((x - edge0) / max(1e-6, edge1 - edge0), 0.0, 1.0)
    return (t * t * (3.0 - 2.0 * t)).astype(np.float32)


def _fbm_equirect(h: int, w: int, seed: int, octaves: int = 5) -> np.ndarray:
    """Fast seamless-in-longitude fractal Brownian motion noise on an equirectangular grid."""
    rng = np.random.default_rng(seed)
    acc = np.zeros((h, w), dtype=np.float32)
    amp = 0.5
    norm = 0.0
    for oct_i in range(octaves):
        gh = max(4, 6 * (2 ** oct_i))
        gw = max(8, 12 * (2 ** oct_i))
        grid = rng.random((gh, gw), dtype=np.float32)
        # Pad horizontally for seamless wrap at +-180 deg
        pad = np.concatenate([grid[:, -2:], grid, grid[:, :2]], axis=1)
        up = cv2.resize(pad, (w + int(round(4 * w / gw)), h), interpolation=cv2.INTER_CUBIC)
        crop_x = int(round(2 * w / gw))
        layer = up[:, crop_x:crop_x + w]
        if layer.shape[1] != w:
            layer = cv2.resize(layer, (w, h), interpolation=cv2.INTER_LINEAR)
        acc += layer * amp
        norm += amp
        amp *= 0.52
    return np.clip(acc / max(norm, 1e-6), 0.0, 1.0)


def _generate_moon_reference(w: int = 2048, h: int = 1024) -> Tuple[np.ndarray, np.ndarray]:
    """
    Generates a scientifically grounded procedural lunar albedo & bump map (2:1 equirectangular)
    with major Maria and ray craters placed at their authentic IAU selenographic coordinates.
    Used as offline fallback until the user provides an LRO WAC map.
    """
    lons = ((np.arange(w, dtype=np.float32) + 0.5) / w) * 360.0 - 180.0
    lats = 90.0 - ((np.arange(h, dtype=np.float32) + 0.5) / h) * 180.0
    lon_r = np.deg2rad(lons)[None, :]
    lat_r = np.deg2rad(lats)[:, None]
    cos_lat = np.cos(lat_r)
    sin_lat = np.sin(lat_r)

    # Base highlands albedo + multi-scale terrain noise
    noise_lo = _fbm_equirect(h, w, seed=101, octaves=5)
    noise_hi = _fbm_equirect(h, w, seed=202, octaves=6)
    albedo = 0.58 + 0.20 * (noise_lo - 0.5) + 0.14 * (noise_hi - 0.5)
    height = 0.55 + 0.25 * (noise_lo - 0.5) + 0.15 * (noise_hi - 0.5)

    def _ang_dist_deg(lat0_d: float, lon0_d: float) -> np.ndarray:
        la0 = math.radians(lat0_d)
        lo0 = math.radians(lon0_d)
        dot = sin_lat * math.sin(la0) + cos_lat * math.cos(la0) * np.cos(lon_r - lo0)
        return np.rad2deg(np.arccos(np.clip(dot, -1.0, 1.0)))

    # Authentic Lunar Maria: (lat, lon, angular_radius_deg, darkness)
    maria = [
        (32.8, -15.6, 17.5, 0.27),   # Mare Imbrium
        (28.0,  17.5, 11.0, 0.24),   # Mare Serenitatis
        ( 8.5,  31.4, 12.5, 0.26),   # Mare Tranquillitatis
        (17.0,  59.1,  8.5, 0.27),   # Mare Crisium
        (-7.8,  51.3, 10.0, 0.22),   # Mare Fecunditatis
        (-15.2, 35.5,  6.8, 0.22),   # Mare Nectaris
        (-21.3,-16.6, 11.5, 0.23),   # Mare Nubium
        (-24.4,-38.6,  7.5, 0.24),   # Mare Humorum
        (18.4, -57.4, 24.0, 0.23),   # Oceanus Procellarum
        (-5.0, -40.0, 14.0, 0.18),   # Procellarum South
        (56.0,   1.4,  9.5, 0.19),   # Mare Frigoris
        (13.3,   3.6,  5.5, 0.18),   # Mare Vaporum
        (-19.4,-92.8, 10.0, 0.22),   # Mare Orientale
        ( 1.0, -20.0,  8.0, 0.19),   # Mare Insularum
        (44.1, -31.5,  5.5, 0.21),   # Sinus Iridum
        (-5.2,  68.5,  6.0, 0.17),   # Mare Smythii
        (26.0,  88.0,  7.5, 0.17),   # Mare Marginis
    ]
    for m_lat, m_lon, m_rad, dark in maria:
        d = _ang_dist_deg(m_lat, m_lon)
        # Perturb basin edge slightly with noise for organic coastline
        d_pert = d + (noise_lo - 0.5) * (m_rad * 0.42)
        basin = 1.0 - _smoothstep(m_rad * 0.55, m_rad * 1.15, d_pert)
        albedo -= basin * dark
        height -= basin * 0.18

    # Procedural crater field (random craters across both hemispheres)
    rng = np.random.default_rng(777)
    for _ in range(180):
        c_lat = float(rng.uniform(-78.0, 78.0))
        c_lon = float(rng.uniform(-180.0, 180.0))
        c_rad = float(rng.uniform(1.0, 4.8))
        d = _ang_dist_deg(c_lat, c_lon)
        bowl = np.exp(-((d / max(0.3, c_rad * 0.65)) ** 2))
        rim = np.exp(-(((d - c_rad) / max(0.2, c_rad * 0.22)) ** 2))
        height = height - bowl * 0.10 + rim * 0.08
        albedo = albedo - bowl * 0.03 + rim * 0.05

    # Major named craters & bright ray systems: (lat, lon, radius_deg, ray_strength)
    hero_craters = [
        (-43.3, -11.2, 2.8, 0.22),  # Tycho
        (  9.6, -20.1, 3.1, 0.20),  # Copernicus
        (  8.1, -38.0, 1.4, 0.16),  # Kepler
        ( 23.7, -47.4, 1.5, 0.24),  # Aristarchus
        ( 51.6,  -9.3, 3.3, -0.14), # Plato (dark floor)
        (-58.4, -14.4, 5.2, 0.05),  # Clavius
        ( -5.2, -68.6, 4.0, -0.18), # Grimaldi (very dark floor)
        ( 29.7,  -4.0, 2.7, 0.04),  # Archimedes
        ( -9.2,  -1.8, 4.2, 0.03),  # Ptolemaeus
        (-11.4,  26.4, 3.3, 0.08),  # Theophilus
        ( -8.9,  60.9, 3.8, 0.10),  # Langrenus
        (-25.3,  60.4, 4.5, 0.08),  # Petavius
        (-20.4, 129.1, 4.6, -0.15), # Tsiolkovskiy (far side dark floor)
    ]
    for c_lat, c_lon, c_rad, ray in hero_craters:
        d = _ang_dist_deg(c_lat, c_lon)
        bowl = np.exp(-((d / max(0.4, c_rad * 0.7)) ** 2))
        rim = np.exp(-(((d - c_rad) / max(0.25, c_rad * 0.22)) ** 2))
        height = height - bowl * 0.22 + rim * 0.18
        if ray > 0:
            # Ejecta halo + radial ray modulation
            ang = np.arctan2(lat_r - math.radians(c_lat), (lon_r - math.radians(c_lon)) * max(0.2, math.cos(math.radians(c_lat))))
            ray_mod = 0.55 + 0.45 * np.cos(ang * 7.0 + c_lon) ** 2
            halo = np.exp(-(d / (c_rad * 4.5))) * ray_mod
            albedo += halo * ray + rim * 0.12
        else:
            albedo += bowl * ray + rim * 0.07

    albedo = np.clip(albedo, 0.10, 0.94)
    height = np.clip(height, 0.0, 1.0)

    # Subtle realistic warm-gray lunar regolith tint
    rgb = np.stack([albedo * 1.02, albedo * 1.00, albedo * 0.96], axis=-1)
    rgb_u8 = np.clip(rgb * 255.0 + 0.5, 0, 255).astype(np.uint8)
    bump_u8 = np.clip(height * 255.0 + 0.5, 0, 255).astype(np.uint8)
    return rgb_u8, bump_u8


def _generate_mars_reference(w: int = 2048, h: int = 1024) -> Tuple[np.ndarray, np.ndarray]:
    lons = ((np.arange(w, dtype=np.float32) + 0.5) / w) * 360.0 - 180.0
    lats = 90.0 - ((np.arange(h, dtype=np.float32) + 0.5) / h) * 180.0
    lon_r = np.deg2rad(lons)[None, :]
    lat_r = np.deg2rad(lats)[:, None]

    n1 = _fbm_equirect(h, w, seed=303, octaves=5)
    n2 = _fbm_equirect(h, w, seed=404, octaves=6)

    # Rusty ochre base
    r = 0.68 + 0.20 * (n1 - 0.5) + 0.10 * (n2 - 0.5)
    g = 0.36 + 0.14 * (n1 - 0.5) + 0.07 * (n2 - 0.5)
    b = 0.22 + 0.09 * (n1 - 0.5) + 0.05 * (n2 - 0.5)
    height = 0.5 + 0.3 * (n1 - 0.5) + 0.15 * (n2 - 0.5)

    # Dark basaltic regions (Syrtis Major, Acidalia, Sinus Meridiani)
    dark_spots = [
        ( 8.4,  69.5, 16.0, 0.28),  # Syrtis Major
        (46.0, -21.0, 22.0, 0.24),  # Acidalia Planitia
        (-5.0,   0.0, 14.0, 0.20),  # Sinus Meridiani
        (-25.0, 120.0, 18.0, 0.18), # Mare Cimmerium
    ]
    cos_lat, sin_lat = np.cos(lat_r), np.sin(lat_r)
    for d_lat, d_lon, d_rad, amt in dark_spots:
        la0, lo0 = math.radians(d_lat), math.radians(d_lon)
        ang = np.rad2deg(np.arccos(np.clip(sin_lat * math.sin(la0) + cos_lat * math.cos(la0) * np.cos(lon_r - lo0), -1.0, 1.0)))
        mask = 1.0 - _smoothstep(d_rad * 0.4, d_rad * 1.2, ang + (n1 - 0.5) * d_rad * 0.5)
        r -= mask * amt * 0.8
        g -= mask * amt * 0.6
        b -= mask * amt * 0.4

    # Polar ice caps
    polar = _smoothstep(74.0, 83.0, np.abs(lats)[:, None] + (n1 - 0.5) * 6.0)
    r = r * (1.0 - polar) + 0.92 * polar
    g = g * (1.0 - polar) + 0.90 * polar
    b = b * (1.0 - polar) + 0.88 * polar

    rgb = np.stack([np.clip(r, 0.08, 0.96), np.clip(g, 0.06, 0.94), np.clip(b, 0.05, 0.92)], axis=-1)
    return (rgb * 255.0 + 0.5).astype(np.uint8), np.clip(height * 255.0 + 0.5, 0, 255).astype(np.uint8)


def _generate_jupiter_reference(w: int = 2048, h: int = 1024) -> Tuple[np.ndarray, np.ndarray]:
    lons = ((np.arange(w, dtype=np.float32) + 0.5) / w) * 360.0 - 180.0
    lats = 90.0 - ((np.arange(h, dtype=np.float32) + 0.5) / h) * 180.0
    turb = _fbm_equirect(h, w, seed=505, octaves=5)
    fine = _fbm_equirect(h, w, seed=506, octaves=4)

    # Perturbed latitude for wavy jet streams
    lat_w = lats[:, None] + (turb - 0.5) * 5.2 + np.sin(np.deg2rad(lons)[None, :] * 6.0) * 1.1

    # Base cream cloud deck
    r = np.full((h, w), 0.84, dtype=np.float32)
    g = np.full((h, w), 0.78, dtype=np.float32)
    b = np.full((h, w), 0.67, dtype=np.float32)

    # Zonal belts: (center_lat, width_deg, dr, dg, db)
    belts = [
        ( 13.0, 7.5, -0.15, -0.28, -0.34),  # North Equatorial Belt (NEB)
        (-14.0, 8.5, -0.12, -0.26, -0.33),  # South Equatorial Belt (SEB)
        ( 28.0, 5.0, -0.14, -0.19, -0.22),  # North Temperate Belt
        (-30.0, 5.5, -0.13, -0.18, -0.21),  # South Temperate Belt
        ( 52.0, 14.0, -0.26, -0.26, -0.22), # North Polar Region
        (-54.0, 14.0, -0.26, -0.26, -0.22), # South Polar Region
        (  0.0, 7.0,  0.06,  0.05,  0.03),  # Equatorial Zone (bright)
    ]
    for c_lat, bw, dr, dg, db in belts:
        w_band = np.exp(-0.5 * ((lat_w - c_lat) / bw) ** 2)
        r += w_band * dr
        g += w_band * dg
        b += w_band * db

    # Great Red Spot at (-22 deg, -25 deg)
    dlat = (lats[:, None] - (-22.0)) / 6.2
    dlon = (((lons[None, :] - (-25.0) + 180.0) % 360.0) - 180.0) / 11.5
    grs = np.exp(-((dlat * dlat + dlon * dlon) ** 1.3))
    r = r * (1.0 - grs) + 0.79 * grs
    g = g * (1.0 - grs) + 0.34 * grs
    b = b * (1.0 - grs) + 0.22 * grs

    r += (fine - 0.5) * 0.06
    g += (fine - 0.5) * 0.05
    b += (fine - 0.5) * 0.04

    rgb = np.stack([np.clip(r, 0.1, 0.96), np.clip(g, 0.1, 0.94), np.clip(b, 0.1, 0.90)], axis=-1)
    bump = np.clip((0.5 + (turb - 0.5) * 0.3) * 255.0, 0, 255).astype(np.uint8)
    return (rgb * 255.0 + 0.5).astype(np.uint8), bump


def _generate_saturn_reference(w: int = 2048, h: int = 1024) -> Tuple[np.ndarray, np.ndarray]:
    lats = 90.0 - ((np.arange(h, dtype=np.float32) + 0.5) / h) * 180.0
    turb = _fbm_equirect(h, w, seed=606, octaves=4)
    lat_w = lats[:, None] + (turb - 0.5) * 2.2

    # Soft golden-ochre atmosphere
    r = np.full((h, w), 0.87, dtype=np.float32)
    g = np.full((h, w), 0.79, dtype=np.float32)
    b = np.full((h, w), 0.60, dtype=np.float32)

    bands = [
        (  0.0, 10.0,  0.06,  0.05,  0.04),
        ( 18.0,  7.0, -0.09, -0.10, -0.12),
        (-19.0,  7.0, -0.09, -0.11, -0.12),
        ( 38.0,  9.0, -0.13, -0.13, -0.11),
        (-40.0,  9.0, -0.13, -0.13, -0.11),
        ( 72.0, 16.0, -0.30, -0.22, -0.08), # Cool teal-slate polar hood
        (-74.0, 16.0, -0.26, -0.21, -0.10),
    ]
    for c_lat, bw, dr, dg, db in bands:
        w_band = np.exp(-0.5 * ((lat_w - c_lat) / bw) ** 2)
        r += w_band * dr
        g += w_band * dg
        b += w_band * db

    rgb = np.stack([np.clip(r, 0.15, 0.96), np.clip(g, 0.15, 0.92), np.clip(b, 0.15, 0.86)], axis=-1)
    bump = np.clip((0.5 + (turb - 0.5) * 0.18) * 255.0, 0, 255).astype(np.uint8)
    return (rgb * 255.0 + 0.5).astype(np.uint8), bump


def ensure_body_reference_textures(body_id: str, force: bool = False) -> Dict[str, Path]:
    """Ensures reference_albedo.png and reference_bump.png exist for a celestial body."""
    bid = body_id.strip().lower()
    body_dir = config.BODIES_DIR / bid
    (body_dir / "raw").mkdir(parents=True, exist_ok=True)
    (body_dir / "layers").mkdir(parents=True, exist_ok=True)

    ref_albedo = body_dir / "reference_albedo.png"
    ref_bump = body_dir / "reference_bump.png"

    if force or not ref_albedo.exists() or not ref_bump.exists():
        if bid == "moon":
            rgb_u8, bump_u8 = _generate_moon_reference(2048, 1024)
        elif bid == "mars":
            rgb_u8, bump_u8 = _generate_mars_reference(2048, 1024)
        elif bid == "jupiter":
            rgb_u8, bump_u8 = _generate_jupiter_reference(2048, 1024)
        elif bid == "saturn":
            rgb_u8, bump_u8 = _generate_saturn_reference(2048, 1024)
        else:
            rgb_u8, bump_u8 = _generate_moon_reference(2048, 1024)

        _save_png_atomic(rgb_u8, ref_albedo, mode="RGB")
        _save_png_atomic(bump_u8, ref_bump, mode="L")

    return {"reference_albedo": ref_albedo, "reference_bump": ref_bump}


def ensure_all_reference_textures(force: bool = False) -> None:
    for bid in ephem.BODY_METADATA:
        ensure_body_reference_textures(bid, force=force)


def _compute_spherical_coverage_pct(weight_map: np.ndarray, threshold: float = 0.05) -> float:
    h, w = weight_map.shape
    lats = np.deg2rad(90.0 - ((np.arange(h, dtype=np.float64) + 0.5) / h) * 180.0)
    row_cos = np.maximum(0.0, np.cos(lats))
    total_w = float(np.sum(row_cos) * w)
    covered_per_row = np.sum(weight_map >= threshold, axis=1)
    covered_w = float(np.sum(covered_per_row * row_cos))
    if total_w <= 0:
        return 0.0
    return round(100.0 * covered_w / total_w, 3)


def _load_reference_resized(body_id: str, w: int, h: int) -> np.ndarray:
    paths = ensure_body_reference_textures(body_id)
    with Image.open(paths["reference_albedo"]) as im:
        ref = np.asarray(im.convert("RGB").resize((w, h), Image.Resampling.BILINEAR), dtype=np.float32) / 255.0
    return ref


def add_planetary_capture(
    reproj: PlanetaryReprojectionResult,
    capture_id: str,
    min_solar_elev_deg: float = 8.0,
) -> Dict[str, Any]:
    """
    Integrates a reprojected planetary capture into the body's disk-backed mosaic or temporal layer:
      - Solid bodies (moon, mars): applies terminator masking (solar elevation >= 8°),
        local brightness/gain normalization, feather blending, updates mosaic_albedo.png
        & coverage_mask.png, and saves a per-capture layer PNG.
      - Gas giants (jupiter, saturn): saves capture as a temporal layer PNG in
        data/bodies/{body}/layers/{capture_id}.png without permanently fusing clouds,
        and updates mosaic_albedo.png with the latest layer view.
    """
    bid = reproj.body_id.strip().lower()
    body_meta = ephem.BODY_METADATA[bid]
    body_type = str(body_meta["type"])  # "Solid" | "GasGiant"

    body_dir = config.BODIES_DIR / bid
    layers_dir = body_dir / "layers"
    layers_dir.mkdir(parents=True, exist_ok=True)
    ensure_body_reference_textures(bid)

    h, w = reproj.equirect_rgb.shape[:2]

    # 1. Terminator masking (discard night side & low solar elevation < 8 deg)
    day_mask = reproj.valid_mask & (reproj.solar_elev_deg >= min_solar_elev_deg)
    valid_count = int(np.sum(reproj.valid_mask))
    day_count = int(np.sum(day_mask))

    # Graceful fallback if timestamp was not exact and terminator mask discarded almost everything
    used_terminator_mask = True
    if valid_count > 500 and day_count < max(200, int(0.03 * valid_count)):
        day_mask = reproj.valid_mask
        w_sun = np.ones((h, w), dtype=np.float32)
        used_terminator_mask = False
    else:
        w_sun = _smoothstep(min_solar_elev_deg, min_solar_elev_deg + 14.0, reproj.solar_elev_deg)

    # 2. Limb foreshortening weight & distance-transform edge feathering
    w_limb = _smoothstep(0.08, 0.36, reproj.observer_cos)
    mask_u8 = day_mask.astype(np.uint8)
    dist = cv2.distanceTransform(mask_u8, cv2.DIST_L2, 5)
    feather_px = max(10.0, min(w, h) * 0.015)
    w_edge = _smoothstep(0.0, feather_px, dist)

    weight = (w_sun * w_limb * w_edge * mask_u8.astype(np.float32)).astype(np.float32)

    # 3. Local brightness / solar incidence normalization
    rgb = reproj.equirect_rgb.copy()
    if used_terminator_mask:
        # Gentle Lommel-Seeliger-like incidence flattening so crescent & full frames match smoothly
        sin_e = np.sin(np.deg2rad(np.clip(reproj.solar_elev_deg, min_solar_elev_deg, 90.0)))
        illum_comp = np.clip(1.0 / np.power(np.maximum(sin_e, 0.14), 0.32), 1.0, 1.55)
        rgb = np.clip(rgb * illum_comp[..., None], 0.0, 1.0)

    # Normalize overall capture median brightness gently into a natural albedo range
    active_px = weight > 0.25
    if int(np.sum(active_px)) >= 200:
        lum = 0.2126 * rgb[..., 0] + 0.7152 * rgb[..., 1] + 0.0722 * rgb[..., 2]
        med_lum = float(np.median(lum[active_px]))
        if 0.04 < med_lum < 0.92:
            target_med = 0.48 if bid == "moon" else 0.52
            gain = float(np.clip(target_med / med_lum, 0.65, 1.65))
            # Soft blend toward target gain (50% strength to preserve real albedo differences)
            gain = 1.0 + 0.5 * (gain - 1.0)
            rgb = np.clip(rgb * gain, 0.0, 1.0)

    # 4. Save individual temporal layer PNG (RGBA with feathered alpha)
    layer_path = layers_dir / f"{capture_id}.png"
    layer_w = min(w, 2048)
    layer_h = layer_w // 2
    layer_rgb_s = cv2.resize(rgb, (layer_w, layer_h), interpolation=cv2.INTER_AREA) if layer_w != w else rgb
    layer_a_s = cv2.resize(weight, (layer_w, layer_h), interpolation=cv2.INTER_AREA) if layer_w != w else weight
    layer_rgba = np.dstack([
        np.clip(layer_rgb_s * 255.0 + 0.5, 0, 255).astype(np.uint8),
        np.clip(layer_a_s * 255.0 + 0.5, 0, 255).astype(np.uint8),
    ])
    _save_png_atomic(layer_rgba, layer_path, mode="RGBA")
    layer_url = f"/bodies_data/{bid}/layers/{capture_id}.png"

    mosaic_path = body_dir / "mosaic_albedo.png"
    cov_path = body_dir / "coverage_mask.png"

    if body_type == "GasGiant":
        # Gas giants: do NOT permanently fuse clouds across different dates.
        # Composite current temporal observation smoothly over procedural base for 3D preview.
        ref_rgb = _load_reference_resized(bid, w, h)
        alpha = np.clip(weight * 1.25, 0.0, 1.0)[..., None]
        comp = np.clip(rgb * alpha + ref_rgb * (1.0 - alpha), 0.0, 1.0)
        _save_png_atomic(np.clip(comp * 255.0 + 0.5, 0, 255).astype(np.uint8), mosaic_path, mode="RGB")

        cov_u8 = np.clip(weight * 255.0 + 0.5, 0, 255).astype(np.uint8)
        _save_png_atomic(cov_u8, cov_path, mode="L")
        cov_pct = _compute_spherical_coverage_pct(weight, threshold=0.08)
    else:
        # Solid bodies (Moon, Mars): incremental disk-backed weighted mosaic
        state_path = body_dir / "mosaic_state.npz"
        if state_path.exists():
            with np.load(state_path) as data:
                acc_rgb = data["acc_rgb"].astype(np.float32)
                acc_w = data["acc_w"].astype(np.float32)
                if acc_rgb.shape[:2] != (h, w):
                    acc_rgb = cv2.resize(acc_rgb, (w, h), interpolation=cv2.INTER_LINEAR)
                    acc_w = cv2.resize(acc_w, (w, h), interpolation=cv2.INTER_LINEAR)
        else:
            acc_rgb = np.zeros((h, w, 3), dtype=np.float32)
            acc_w = np.zeros((h, w), dtype=np.float32)

        # Match brightness to existing mosaic in overlapping regions to prevent seams
        overlap = (acc_w > 0.2) & (weight > 0.25)
        if int(np.sum(overlap)) >= 300:
            existing_rgb = acc_rgb[overlap] / np.maximum(acc_w[overlap, None], 1e-6)
            new_rgb = rgb[overlap]
            for c in range(3):
                med_old = float(np.median(existing_rgb[:, c]))
                med_new = float(np.median(new_rgb[:, c]))
                if med_new > 0.03 and med_old > 0.03:
                    ratio = float(np.clip(med_old / med_new, 0.72, 1.38))
                    rgb[..., c] = np.clip(rgb[..., c] * ratio, 0.0, 1.0)

        acc_rgb += rgb * weight[..., None]
        acc_w += weight

        _save_npz_atomic(state_path, acc_rgb=acc_rgb, acc_w=acc_w)

        # Render final seamless mosaic_albedo.png (photographed pixels over subtle dim reference base)
        ref_rgb = _load_reference_resized(bid, w, h) * 0.28
        has = acc_w > 1e-4
        safe_w = np.where(has, acc_w, 1.0)
        avg_rgb = np.where(has[..., None], acc_rgb / safe_w[..., None], 0.0)
        blend_a = _smoothstep(0.0, 0.18, acc_w)[..., None]
        final_rgb = np.clip(avg_rgb * blend_a + ref_rgb * (1.0 - blend_a), 0.0, 1.0)

        _save_png_atomic(np.clip(final_rgb * 255.0 + 0.5, 0, 255).astype(np.uint8), mosaic_path, mode="RGB")

        cov_norm = np.clip(acc_w / np.maximum(0.35, 1.0), 0.0, 1.0)
        cov_u8 = np.clip(cov_norm * 255.0 + 0.5, 0, 255).astype(np.uint8)
        _save_png_atomic(cov_u8, cov_path, mode="L")
        cov_pct = _compute_spherical_coverage_pct(acc_w, threshold=0.08)

    meta = {
        "body_id": bid,
        "body_type": body_type,
        "width": w,
        "height": h,
        "coverage_percent": cov_pct,
        "mosaic_texture_url": f"/bodies_data/{bid}/mosaic_albedo.png",
        "coverage_mask_url": f"/bodies_data/{bid}/coverage_mask.png",
        "last_capture_id": capture_id,
        "last_layer_url": layer_url,
        "used_terminator_mask": used_terminator_mask,
        "updated_at_ms": int(time.time() * 1000),
    }
    meta_path = body_dir / "mosaic_meta.json"
    meta_path.write_text(json.dumps(meta, indent=2), encoding="utf-8")

    return meta
