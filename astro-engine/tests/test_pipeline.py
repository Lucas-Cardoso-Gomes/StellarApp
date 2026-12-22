"""
End-to-End Science & Live Server Integration Test Suite for StellarApp Observatory.
Generates realistic 16-bit linear RGB TIFF synthetic starfields directly from
/data/star_catalog.db (Orion + Crux/Carina), verifies Guided & Blind plate solving,
incremental background-matched mosaic blending, DeepZoom tile serving, and live
C# ASP.NET Core + Python FastAPI pipeline.
"""

from __future__ import annotations

import json
import math
import os
from pathlib import Path
import shutil
import socket
import sqlite3
import subprocess
import sys
import tempfile
import time
import uuid

import cv2
import httpx
import numpy as np
from PIL import Image
import tifffile

ENGINE_DIR = Path(__file__).resolve().parent.parent
REPO_ROOT = ENGINE_DIR.parent
sys.path.insert(0, str(ENGINE_DIR))

# Isolate tests from user's real /data/ directory unless explicitly overridden
_TEST_TMP_ROOT = tempfile.TemporaryDirectory(prefix="stellar_test_data_")
_TEST_DATA_DIR = Path(os.environ.setdefault("ASTRO_DATA_DIR", _TEST_TMP_ROOT.name)).resolve()

import config
import hw_accel
import init_catalog
import mosaic_builder
import plate_solver
import telemetry_to_radec
import tile_generator
from wcs_utils import TanSipWcs


def angular_sep_deg(ra1: float, dec1: float, ra2: float, dec2: float) -> float:
    r1, d1, r2, d2 = map(math.radians, (ra1, dec1, ra2, dec2))
    c = math.sin(d1) * math.sin(d2) + math.cos(d1) * math.cos(d2) * math.cos(r1 - r2)
    return math.degrees(math.acos(max(-1.0, min(1.0, c))))


def render_synthetic_starfield_tiff(
    out_tiff: Path,
    out_jpg: Path,
    ra_center: float,
    dec_center: float,
    fov_h_deg: float,
    rotation_deg: float,
    width: int = 1280,
    height: int = 960,
    seed: int = 42,
) -> TanSipWcs:
    """Renders a realistic 16-bit linear RGB TIFF starfield with sky gradient & noise."""
    rng = np.random.default_rng(seed)
    scale_deg_px = fov_h_deg / float(width)
    theta = math.radians(rotation_deg)
    cd = np.array([
        [-scale_deg_px * math.cos(theta), scale_deg_px * math.sin(theta)],
        [scale_deg_px * math.sin(theta), scale_deg_px * math.cos(theta)],
    ], dtype=np.float64)

    true_wcs = TanSipWcs(
        crval_ra=ra_center,
        crval_dec=dec_center,
        crpix_x=width * 0.5,
        crpix_y=height * 0.5,
        cd=cd,
        image_width=width,
        image_height=height,
    )

    conn = sqlite3.connect(str(config.STAR_CATALOG_DB))
    cur = conn.cursor()
    cur.execute("SELECT ra_deg, dec_deg, vmag, bv FROM stars ORDER BY vmag ASC")
    stars = cur.fetchall()
    conn.close()

    # Smooth light-pollution gradient + subtle read noise
    yy, xx = np.mgrid[0:height, 0:width].astype(np.float32)
    bg_grad = 0.02 + 0.015 * (xx / width) + 0.01 * (yy / height)
    img = np.stack([bg_grad * 0.9, bg_grad * 1.0, bg_grad * 1.15], axis=-1)
    img += rng.normal(0.0, 0.0025, size=img.shape).astype(np.float32)

    ras = np.array([s[0] for s in stars], dtype=np.float64)
    decs = np.array([s[1] for s in stars], dtype=np.float64)
    pxs, pys = true_wcs.world_to_pixel(ras, decs)

    rendered = 0
    for idx, (px, py) in enumerate(zip(pxs, pys)):
        if not (np.isfinite(px) and np.isfinite(py)):
            continue
        if px < 10 or px >= width - 10 or py < 10 or py >= height - 10:
            continue
        vmag = stars[idx][2]
        bv = stars[idx][3] or 0.0
        amp = min(0.95, 0.85 * (10.0 ** (-0.32 * max(-0.5, vmag))))
        sigma = 2.0 if vmag < 2.0 else 1.5
        # Subtle B-V star color tint
        color = np.array([
            1.0 + 0.25 * max(0.0, bv),
            1.0,
            1.0 + 0.25 * max(0.0, -bv),
        ], dtype=np.float32)
        color /= np.max(color)

        x0 = max(0, int(px) - 8)
        x1 = min(width, int(px) + 9)
        y0 = max(0, int(py) - 8)
        y1 = min(height, int(py) + 9)
        gx = np.arange(x0, x1, dtype=np.float32)[None, :] - float(px)
        gy = np.arange(y0, y1, dtype=np.float32)[:, None] - float(py)
        psf = amp * np.exp(-(gx * gx + gy * gy) / (2.0 * sigma * sigma))
        img[y0:y1, x0:x1, :] += psf[..., None] * color[None, None, :]
        rendered += 1

    img = np.clip(img, 0.0, 1.0)
    u16 = (img * 65535.0).astype(np.uint16)
    tifffile.imwrite(str(out_tiff), u16)

    preview_u8 = (np.power(img, 1.0 / 2.2) * 255.0).astype(np.uint8)
    Image.fromarray(preview_u8, mode="RGB").save(out_jpg, format="JPEG", quality=90)
    print(f"  Rendered {out_tiff.name} ({width}x{height}, {rendered} catalog stars in frame)")
    return true_wcs


def radec_to_altaz_approx(ra_deg: float, dec_deg: float, ts_utc: str, lat_deg: float, lon_deg: float) -> tuple[float, float]:
    """Inverse helper for generating realistic telemetry.json with true Alt/Az."""
    dt = telemetry_to_radec._parse_utc_iso(ts_utc)
    lst = telemetry_to_radec.local_sidereal_time_deg(dt, lon_deg)
    ha = math.radians((lst - ra_deg) % 360.0)
    dec = math.radians(dec_deg)
    lat = math.radians(lat_deg)

    sin_alt = math.sin(dec) * math.sin(lat) + math.cos(dec) * math.cos(lat) * math.cos(ha)
    alt = math.asin(max(-1.0, min(1.0, sin_alt)))
    cos_alt = max(1e-8, math.cos(alt))
    sin_az = -math.sin(ha) * math.cos(dec) / cos_alt
    cos_az = (math.sin(dec) - math.sin(lat) * sin_alt) / (math.cos(lat) * cos_alt)
    az = (math.degrees(math.atan2(sin_az, cos_az)) + 360.0) % 360.0
    return az, math.degrees(alt)


def run_science_unit_tests(tmp_dir: Path) -> tuple[Path, Path, Path, Path, dict]:
    print("\n[1/2] Running Science & Plate-Solving Unit Tests...")
    init_catalog.build_star_catalog(config.STAR_CATALOG_DB)
    init_catalog.build_deep_sky_catalog(config.DEEP_SKY_JSON)

    # 1. Guided solve test: Orion (RA=84.0, Dec=1.5, FOV=62°) with 12° compass offset
    orion_tiff = tmp_dir / "orion_stacked.tiff"
    orion_jpg = tmp_dir / "orion_preview.jpg"
    render_synthetic_starfield_tiff(
        orion_tiff, orion_jpg,
        ra_center=84.0, dec_center=1.5, fov_h_deg=62.0, rotation_deg=14.0, seed=101,
    )

    ts = "2026-12-01T23:55:00Z"
    lat, lon = -28.6605, -56.0044
    true_az, true_alt = radec_to_altaz_approx(84.0, 1.5, ts, lat, lon)
    telemetry = {
        "capture_id": str(uuid.uuid4()),
        "timestamp_utc": ts,
        "device": {"manufacturer": "Samsung", "model": "SM-S938B"},
        "location": {"latitude": lat, "longitude": lon, "altitude_m": 96.0},
        "pointing": {
            "azimuth_true_deg": (true_az + 12.0) % 360.0,  # simulated 12° compass drift
            "altitude_deg": max(-89.0, min(89.0, true_alt - 4.0)),
            "roll_deg": -1.15,
            "sensor_accuracy": 3,
        },
        "optics": {
            "focal_length_mm": 6.3,
            "sensor_width_mm": 7.56,
            "sensor_height_mm": 5.67,
            "fov_horizontal_deg": 62.0,
            "fov_vertical_deg": 46.5,
            "aperture": 1.7,
        },
        "stack_info": {
            "frame_count": 24,
            "single_exposure_sec": 8.0,
            "total_integration_sec": 192.0,
            "iso": 1600,
            "sigma_kappa": 2.5,
        },
    }

    img1 = plate_solver.load_science_image(str(orion_tiff))
    res1 = plate_solver.solve_plate(img1, telemetry=telemetry)
    assert res1.success and res1.wcs is not None, f"Guided solve failed: {res1.error_message}"
    assert res1.solve_mode == "GUIDED", f"Expected GUIDED, got {res1.solve_mode}"
    err1 = angular_sep_deg(res1.wcs.crval_ra, res1.wcs.crval_dec, 84.0, 1.5)
    print(f"  Guided Orion Solve: mode={res1.solve_mode}, matched={res1.matched_stars}, "
          f"RMS={res1.rms_error_arcsec:.2f}\", center_err={err1:.4f}°")
    assert err1 < 0.25, f"Center error too high: {err1}"
    assert res1.rms_error_arcsec < 25.0, f"RMS too high: {res1.rms_error_arcsec}"

    # 2. Blind solve test: Crux / Carina (RA=170.0, Dec=-60.0, FOV=62°) WITHOUT telemetry
    crux_tiff = tmp_dir / "crux_blind.tiff"
    crux_jpg = tmp_dir / "crux_preview.jpg"
    render_synthetic_starfield_tiff(
        crux_tiff, crux_jpg,
        ra_center=170.0, dec_center=-60.0, fov_h_deg=62.0, rotation_deg=-22.0, seed=202,
    )
    img2 = plate_solver.load_science_image(str(crux_tiff))
    res2 = plate_solver.solve_plate(img2, telemetry=None)
    assert res2.success and res2.wcs is not None, f"Blind solve failed: {res2.error_message}"
    assert res2.solve_mode == "BLIND", f"Expected BLIND, got {res2.solve_mode}"
    err2 = angular_sep_deg(res2.wcs.crval_ra, res2.wcs.crval_dec, 170.0, -60.0)
    print(f"  Blind Crux/Carina Solve: mode={res2.solve_mode}, matched={res2.matched_stars}, "
          f"RMS={res2.rms_error_arcsec:.2f}\", center_err={err2:.4f}°")
    assert err2 < 0.25, f"Blind center error too high: {err2}"
    assert res2.rms_error_arcsec < 25.0, f"Blind RMS too high: {res2.rms_error_arcsec}"

    # 3. Overlapping Orion/Taurus offset frame for mosaic seam/blending check
    overlap_tiff = tmp_dir / "orion_overlap.tiff"
    overlap_jpg = tmp_dir / "orion_overlap_preview.jpg"
    render_synthetic_starfield_tiff(
        overlap_tiff, overlap_jpg,
        ra_center=92.0, dec_center=12.0, fov_h_deg=60.0, rotation_deg=6.0, seed=303,
    )
    img3 = plate_solver.load_science_image(str(overlap_tiff))
    res3 = plate_solver.solve_plate(img3, telemetry=None)
    assert res3.success and res3.wcs is not None, f"Overlap solve failed: {res3.error_message}"

    mosaic_builder.reset_mosaic_state()
    tile_generator.reset_tiles()
    d1 = mosaic_builder.add_capture_to_mosaic(img1, res1.wcs, integration_sec=192.0, opacity=1.0)
    d3 = mosaic_builder.add_capture_to_mosaic(img3, res3.wcs, integration_sec=120.0, opacity=0.65)
    assert len(d1) > 0 and len(d3) > 0
    meta = mosaic_builder.update_mosaic_metadata()
    print(f"  Mosaic Blend Check: chunks={meta['active_chunks']}, coverage={meta['sky_coverage_pct']}%")
    assert meta["sky_coverage_pct"] > 1.0
    assert len(meta.get("active_chunk_coords", [])) == meta["active_chunks"]

    # 4. Deterministic Z-order, opacity, and visibility compositing check
    def _sample_center_rgb(wcs: TanSipWcs) -> np.ndarray:
        mx = int(((360.0 - (wcs.crval_ra % 360.0)) / 360.0) * config.MOSAIC_WIDTH) % config.MOSAIC_WIDTH
        my = int(np.clip(((90.0 - wcs.crval_dec) / 180.0) * config.MOSAIC_HEIGHT, 0, config.MOSAIC_HEIGHT - 1))
        cx, cy = mx // config.CHUNK_SIZE, my // config.CHUNK_SIZE
        lx, ly = mx % config.CHUNK_SIZE, my % config.CHUNK_SIZE
        png = np.asarray(Image.open(config.MOSAIC_CHUNKS_DIR / f"stretched_{cx}_{cy}.png"))
        return png[ly, lx].astype(np.float32)

    red_frame = np.zeros((240, 320, 3), dtype=np.float32)
    red_frame[..., 0] = 0.85
    blue_frame = np.zeros((240, 320, 3), dtype=np.float32)
    blue_frame[..., 2] = 0.85
    small_cd = np.array([[-0.08, 0.0], [0.0, 0.08]], dtype=np.float64)
    test_wcs = TanSipWcs(crval_ra=120.0, crval_dec=10.0, crpix_x=160.0, crpix_y=120.0, cd=small_cd, image_width=320, image_height=240)

    # Case A: Blue on top of Red at 100% opacity -> strongly Blue
    mosaic_builder.reset_mosaic_state()
    mosaic_builder.add_capture_to_mosaic(red_frame, test_wcs, is_linear=False, opacity=1.0, feather_pct=5.0)
    mosaic_builder.add_capture_to_mosaic(blue_frame, test_wcs, is_linear=False, opacity=1.0, feather_pct=5.0)
    px_blue_top = _sample_center_rgb(test_wcs)
    assert px_blue_top[2] > 180 and px_blue_top[0] < 35, f"Expected blue on top, got {px_blue_top}"

    # Case B: Blue on top of Red at 50% opacity -> balanced purple (R ~= B)
    mosaic_builder.reset_mosaic_state()
    mosaic_builder.add_capture_to_mosaic(red_frame, test_wcs, is_linear=False, opacity=1.0, feather_pct=5.0)
    mosaic_builder.add_capture_to_mosaic(blue_frame, test_wcs, is_linear=False, opacity=0.5, feather_pct=5.0)
    px_half = _sample_center_rgb(test_wcs)
    assert px_half[0] > 110 and px_half[2] > 110 and abs(px_half[0] - px_half[2]) < 35, f"Expected 50/50 blend, got {px_half}"

    # Case C: Red on top of Blue (swapped order!) at 100% opacity -> strongly Red
    mosaic_builder.reset_mosaic_state()
    mosaic_builder.add_capture_to_mosaic(blue_frame, test_wcs, is_linear=False, opacity=1.0, feather_pct=5.0)
    mosaic_builder.add_capture_to_mosaic(red_frame, test_wcs, is_linear=False, opacity=1.0, feather_pct=5.0)
    px_red_top = _sample_center_rgb(test_wcs)
    assert px_red_top[0] > 180 and px_red_top[2] < 35, f"Expected red on top, got {px_red_top}"

    # Case D: Hidden top layer (is_visible=False) -> Red remains untouched
    mosaic_builder.add_capture_to_mosaic(blue_frame, test_wcs, is_linear=False, opacity=1.0, is_visible=False)
    px_hidden = _sample_center_rgb(test_wcs)
    assert px_hidden[0] > 180 and px_hidden[2] < 35, f"Hidden layer modified mosaic: {px_hidden}"
    print(f"  Layer Z-Order & Opacity Check PASSED: blueTop={px_blue_top.astype(int).tolist()}, half={px_half.astype(int).tolist()}, redTop={px_red_top.astype(int).tolist()}")

    # 5. Hardware acceleration GPU <-> CPU parity & runtime automatic fallback check
    acc = hw_accel.get_accelerator()
    st_auto = acc.set_mode("auto")
    print(f"  Hardware Accel Status: backend={st_auto['active_backend']}, using_gpu={st_auto['using_gpu']}, device={st_auto['device_name']}")

    # Compare full mosaic build in auto (GPU if available) vs forced CPU
    mosaic_builder.reset_mosaic_state()
    d_auto = mosaic_builder.add_capture_to_mosaic(img1, res1.wcs, integration_sec=192.0, opacity=1.0)
    sample_auto = _sample_center_rgb(res1.wcs)

    st_cpu = acc.set_mode("cpu")
    assert st_cpu["using_gpu"] is False and st_cpu["active_backend"] == "cpu"
    mosaic_builder.reset_mosaic_state()
    d_cpu = mosaic_builder.add_capture_to_mosaic(img1, res1.wcs, integration_sec=192.0, opacity=1.0)
    sample_cpu = _sample_center_rgb(res1.wcs)
    assert sorted(d_auto) == sorted(d_cpu), f"Chunk mismatch GPU vs CPU: {d_auto} vs {d_cpu}"
    assert float(np.max(np.abs(sample_auto - sample_cpu))) <= 4.0, f"GPU vs CPU color drift: {sample_auto} vs {sample_cpu}"

    # Verify simulated runtime GPU failure falls back seamlessly to CPU without raising
    st_back = acc.set_mode("auto")
    if st_back["using_gpu"] and acc._cl is not None:
        orig_enq = acc._cl.enqueue_1d
        prev_fb = acc.cpu_fallback_ops_count
        try:
            def _boom(*_a, **_kw):
                raise hw_accel.OpenCLRuntimeError("Simulated GPU driver reset")
            acc._cl.enqueue_1d = _boom  # type: ignore[method-assign]
            arr_test = np.full((300, 300, 3), 0.5, dtype=np.float32)
            out_fb = acc.srgb_to_linear(arr_test)
            expected_fb = hw_accel._cpu_srgb_to_linear(arr_test)
            assert np.allclose(out_fb, expected_fb, atol=1e-5)
            assert acc.cpu_fallback_ops_count == prev_fb + 1
            assert acc.last_fallback_reason and "Simulated GPU driver reset" in acc.last_fallback_reason
            # Trigger two more failures to confirm auto-disable after 3 consecutive GPU errors
            _ = acc.srgb_to_linear(arr_test)
            _ = acc.srgb_to_linear(arr_test)
            st_disabled = acc.get_status()
            assert st_disabled["using_gpu"] is False and st_disabled["fallback_active"] is True
        finally:
            acc._cl.enqueue_1d = orig_enq  # type: ignore[method-assign]
        st_recovered = acc.set_mode("auto")
        assert st_recovered["using_gpu"] is True and st_recovered["fallback_active"] is False
        print("  Hardware Accel GPU/CPU Parity & Automatic Fallback Recovery PASSED!")
    else:
        print("  Hardware Accel CPU Fallback Mode Check PASSED (no OpenCL GPU present on host).")

    # 5b. Hardware profile classification (Intel HD 4400 / 4200U + software renderer rejection)
    assert hw_accel._is_software_renderer("Microsoft Basic Render Driver", "Microsoft", "OpenCLOn12") is True
    assert hw_accel._is_software_renderer("llvmpipe (LLVM 15.0.7, 256 bits)", "Mesa", "Clover") is True
    assert hw_accel._is_software_renderer("WARP", "Microsoft", "") is True
    assert hw_accel._is_software_renderer("Intel(R) HD Graphics 4400", "Intel(R) Corporation", "Intel(R) OpenCL") is False

    hd4400_info = {
        "name": "Intel(R) HD Graphics 4400",
        "vendor": "Intel(R) Corporation",
        "platform_name": "Intel(R) OpenCL",
        "opencl_version": "OpenCL 1.2 ",
        "compute_units": 20,
        "global_mem_mb": 1536,
        "max_alloc_mb": 384,
        "host_unified_memory": True,
    }
    hd4400_prof = hw_accel._classify_hardware_profile(hd4400_info, override="auto")
    assert hd4400_prof["profile"] == "integrated_legacy", f"Unexpected HD 4400 profile: {hd4400_prof}"
    assert hd4400_prof["strip_rows"] == 256 and hd4400_prof["flush_between_strips"] is True
    assert hd4400_prof["vram_budget_ratio"] <= 0.6

    # 5c. Forced integrated_legacy strip-dispatch & hybrid-downscale parity check
    if acc.using_gpu and acc._cl is not None:
        orig_prof = dict(acc._cl.profile_cfg)
        orig_max_alloc = acc._cl.device_info["max_alloc_bytes"]
        try:
            acc._cl.refresh_profile(override="integrated_legacy")
            assert acc._cl.profile_cfg["strip_rows"] == 256

            # Prepare linear capture under 256-row strip dispatch vs CPU
            small_bg = np.full((32, 32, 3), 0.02, dtype=np.float32)
            gpu_prep = acc.prepare_linear_capture(img1, small_bg)
            assert gpu_prep is not None
            acc.set_mode("cpu")
            cpu_lin, cpu_val = mosaic_builder.prepare_capture_for_mosaic(img1, is_linear=True)
            acc.set_mode("auto")
            assert gpu_prep[0].shape == cpu_lin.shape and np.array_equal(gpu_prep[1], cpu_val)

            # Star DoG + Grad under 256-row strip dispatch vs CPU
            gpu_dog, gpu_grad, gpu_ds = acc.compute_star_dog_and_grad(img1, max_side=2048, grad_filter=True)  # type: ignore[misc]
            assert gpu_dog is not None and gpu_grad is not None and gpu_ds == 1.0
            gray_cpu = (0.2126 * img1[..., 0] + 0.7152 * img1[..., 1] + 0.0722 * img1[..., 2]).astype(np.float32)
            cpu_dog = cv2.GaussianBlur(gray_cpu, (0, 0), 1.2) - cv2.GaussianBlur(gray_cpu, (0, 0), 10.0)
            assert float(np.max(np.abs(gpu_dog - cpu_dog))) < 1e-3, "Stripped GPU DoG drifted from CPU"

            # Composite & tonemap under 1D strip dispatch vs CPU
            c_rgb = np.zeros((1024, 1024, 3), dtype=np.float32)
            c_cov = np.zeros((1024, 1024), dtype=np.float32)
            w_rgb = np.full((1024, 1024, 3), 0.35, dtype=np.float32)
            w_f = np.full((1024, 1024), 0.8, dtype=np.float32)
            g_rgb, g_cov, g_u8 = acc.composite_and_tonemap_chunk(c_rgb, c_cov, w_rgb, w_f, opacity=0.75)
            acc.set_mode("cpu")
            k_rgb, k_cov, k_u8 = acc.composite_and_tonemap_chunk(c_rgb, c_cov, w_rgb, w_f, opacity=0.75)
            acc.set_mode("auto")
            assert np.allclose(g_rgb, k_rgb, atol=1e-4) and np.allclose(g_cov, k_cov, atol=1e-4)
            assert g_u8 is not None and k_u8 is not None and int(np.max(np.abs(g_u8.astype(int) - k_u8.astype(int)))) <= 1

            # WCS Lanczos4 chunk projection under 256-row strip dispatch vs CPU
            mosaic_builder.reset_mosaic_state()
            d_leg = mosaic_builder.add_capture_to_mosaic(img1, res1.wcs, integration_sec=192.0, opacity=1.0)
            sample_leg = _sample_center_rgb(res1.wcs)
            assert sorted(d_leg) == sorted(d_cpu)
            assert float(np.max(np.abs(sample_leg - sample_cpu))) <= 4.0

            # Hybrid CPU-downscale + GPU-DoG path when raw image exceeds max_alloc_bytes
            acc._cl.device_info["max_alloc_bytes"] = 8 * 1024 * 1024  # 8 MB limit (< img1 14.7 MB raw float32)
            hyb_res = acc.compute_star_dog_and_grad(img1, max_side=640, grad_filter=False)
            assert hyb_res is not None and hyb_res[0].shape[0] <= 640
            print("  Intel HD 4400 (4200U) Profile, Strip-Dispatch & Hybrid DoG Parity PASSED!")
        finally:
            acc._cl.device_info["max_alloc_bytes"] = orig_max_alloc
            acc._cl.profile_cfg = orig_prof

    # Reset before live server test
    mosaic_builder.reset_mosaic_state()
    tile_generator.reset_tiles()
    return orion_tiff, orion_jpg, crux_tiff, crux_jpg, telemetry


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


def run_live_server_integration(
    orion_tiff: Path,
    orion_jpg: Path,
    crux_tiff: Path,
    crux_jpg: Path,
    telemetry: dict,
) -> None:
    print("\n[2/2] Running Live C# + Python Observatory End-to-End Integration Test...")
    venv_python = str(ENGINE_DIR / ".venv" / "Scripts" / "python.exe")
    backend_dll = os.environ.get(
        "ASTRO_BACKEND_DLL",
        str(REPO_ROOT / "backend-web" / "bin" / "Release" / "net8.0" / "AstroObservatory.dll"),
    )

    py_port = _free_port()
    cs_port = _free_port()
    py_url = f"http://127.0.0.1:{py_port}"
    cs_url = f"http://127.0.0.1:{cs_port}"

    # Ensure clean DB / captures before live test
    if config.OBSERVATORY_DB.exists():
        config.OBSERVATORY_DB.unlink()
    for p in config.CAPTURES_DIR.iterdir():
        if p.name != ".gitkeep":
            shutil.rmtree(p, ignore_errors=True)
    for p in config.SOLVED_DIR.iterdir():
        if p.name != ".gitkeep":
            p.unlink(missing_ok=True)
    mosaic_builder.reset_mosaic_state()
    tile_generator.reset_tiles()

    sub_env = {
        **os.environ,
        "ASTRO_DATA_DIR": str(config.DATA_DIR),
        "ASTRO_PYTHON_URL": py_url,
        "ASTRO_BACKEND_URL": cs_url,
    }
    py_proc = subprocess.Popen(
        [venv_python, "-m", "uvicorn", "main:app", "--host", "127.0.0.1", "--port", str(py_port), "--log-level", "warning"],
        cwd=str(ENGINE_DIR),
        env=sub_env,
    )
    cs_proc = subprocess.Popen(
        ["dotnet", backend_dll, "--urls", cs_url],
        cwd=str(REPO_ROOT / "backend-web"),
        env=sub_env,
    )

    try:
        with httpx.Client(timeout=30.0) as client:
            # Wait for both servers to start listening
            for _ in range(40):
                try:
                    r1 = client.get(f"{py_url}/health")
                    r2 = client.get(f"{cs_url}/api/health")
                    if (
                        r1.status_code == 200
                        and r1.json().get("service") == "astro-observatory-engine"
                        and r2.status_code == 200
                    ):
                        break
                except Exception:
                    pass
                time.sleep(0.5)
            else:
                raise RuntimeError("Servers did not start in time")

            # Contract §2: setup admin password on loopback (>= 10 chars) to acquire admin session cookie
            r_setup = client.post(
                f"{cs_url}/api/auth/setup",
                json={"password": "StellarTestPassword2026!"},
            )
            assert r_setup.status_code in (200, 201, 204), f"Admin setup failed: {r_setup.status_code} {r_setup.text}"

            # Now poll /api/health with admin session cookie until pythonEngineOnline is True
            for _ in range(30):
                try:
                    r2 = client.get(f"{cs_url}/api/health")
                    if r2.status_code == 200 and r2.json().get("pythonEngineOnline"):
                        break
                except Exception:
                    pass
                time.sleep(0.5)
            else:
                raise RuntimeError("C# backend did not report pythonEngineOnline=True in time")

            # Upload 1: Orion with telemetry.json (Guided)
            with orion_tiff.open("rb") as ft, orion_jpg.open("rb") as fj:
                r_up1 = client.post(
                    f"{cs_url}/api/captures/upload",
                    files={
                        "stacked_linear.tiff": ("stacked_linear.tiff", ft, "image/tiff"),
                        "preview_stretched.jpg": ("preview_stretched.jpg", fj, "image/jpeg"),
                        "telemetry.json": ("telemetry.json", json.dumps(telemetry).encode("utf-8"), "application/json"),
                    },
                )
            assert r_up1.status_code == 202, f"Upload 1 failed: {r_up1.text}"
            cid1 = r_up1.json()["capture_id"]

            # Upload 2: Crux without telemetry (Blind)
            with crux_tiff.open("rb") as ft, crux_jpg.open("rb") as fj:
                r_up2 = client.post(
                    f"{cs_url}/api/captures/upload",
                    files={
                        "image": ("crux_blind.tiff", ft, "image/tiff"),
                        "preview_stretched.jpg": ("preview_stretched.jpg", fj, "image/jpeg"),
                    },
                )
            assert r_up2.status_code == 202, f"Upload 2 failed: {r_up2.text}"
            cid2 = r_up2.json()["capture_id"]

            # Upload 3: Batch upload with sRGB JPEG (Orion) + telemetry JSON & Blind JPEG (Crux)
            with orion_jpg.open("rb") as fj1, crux_jpg.open("rb") as fj2:
                r_batch = client.post(
                    f"{cs_url}/api/captures/upload-batch",
                    files=[
                        ("files", ("orion_batch.jpg", fj1, "image/jpeg")),
                        ("files", ("orion_batch.json", json.dumps(telemetry).encode("utf-8"), "application/json")),
                        ("files", ("crux_batch.jpg", fj2, "image/jpeg")),
                    ],
                )
            assert r_batch.status_code == 202, f"Batch upload failed: {r_batch.text}"
            batch_json = r_batch.json()
            assert batch_json["accepted"] == 2, f"Expected 2 batch accepted, got: {batch_json}"
            batch_cids = [it["capture_id"] for it in batch_json["items"]]
            all_cids = [cid1, cid2] + batch_cids

            # Poll until all 4 reach COMPLETED
            deadline = time.time() + 180.0
            caps_map = {}
            while time.time() < deadline:
                caps = client.get(f"{cs_url}/api/captures").json()
                caps_map = {c["captureId"]: c for c in caps}
                statuses = [caps_map.get(cid, {}).get("status") for cid in all_cids]
                if any(s == "FAILED" for s in statuses):
                    raise AssertionError(f"Capture failed: {[caps_map.get(cid) for cid in all_cids]}")
                if all(s == "COMPLETED" for s in statuses):
                    break
                time.sleep(0.5)
            else:
                raise TimeoutError(f"Timed out waiting for captures: {caps_map}")

            print(f"  Capture 1 (Guided): RA={caps_map[cid1]['solvedRaDeg']:.2f}°, "
                  f"Dec={caps_map[cid1]['solvedDecDeg']:.2f}°, RMS={caps_map[cid1]['rmsErrorArcsec']}\"")
            print(f"  Capture 2 (Blind):  RA={caps_map[cid2]['solvedRaDeg']:.2f}°, "
                  f"Dec={caps_map[cid2]['solvedDecDeg']:.2f}°, RMS={caps_map[cid2]['rmsErrorArcsec']}\"")
            print(f"  Batch sRGB JPEGs:   modes={[caps_map[c]['solveMode'] for c in batch_cids]}")

            # Verify observatory stats, hardware status/mode switching, & overlays
            stats = client.get(f"{cs_url}/api/observatory/stats").json()
            assert stats["completedCaptures"] == 4
            assert stats.get("pythonEngineOnline") is True
            assert stats["skyCoveragePct"] > 0.5
            assert stats["totalIntegrationSec"] >= 192.0
            assert stats["mosaicVersion"] > 0
            assert isinstance(stats.get("hardware"), dict) and stats["hardware"].get("activeBackend") in ("opencl", "cpu")

            hw_st = client.get(f"{cs_url}/api/hardware/status")
            assert hw_st.status_code == 200 and hw_st.json().get("requestedMode") in ("auto", "gpu", "cpu")
            r_cpu = client.put(f"{cs_url}/api/hardware/mode", json={"mode": "cpu"})
            assert r_cpu.status_code == 200 and r_cpu.json().get("usingGpu") is False and r_cpu.json().get("activeBackend") == "cpu"
            r_bad = client.put(f"{cs_url}/api/hardware/mode", json={"mode": "quantum"})
            assert r_bad.status_code == 400
            r_auto = client.put(f"{cs_url}/api/hardware/mode", json={"mode": "auto"})
            assert r_auto.status_code == 200 and r_auto.json().get("requestedMode") == "auto"

            overlays = client.get(f"{cs_url}/api/observatory/overlays").json()
            assert len(overlays["footprints"]) == 4
            assert len(overlays["catalog"]["constellations"]) >= 15
            assert len(overlays["catalog"]["objects"]) >= 30
            assert len(overlays["activeChunks"]) >= 1

            # Verify overlap detection endpoint & treated-overlap hiding/persistence
            overlaps = client.get(f"{cs_url}/api/captures/overlaps").json()
            assert overlaps.get("source") == "wcs_exact", f"Unexpected overlap source: {overlaps}"
            assert len(overlaps.get("pairs", [])) >= 2, f"Expected >=2 overlapping pairs, got {overlaps}"
            assert len(overlaps.get("groups", [])) >= 2, f"Expected >=2 overlap groups, got {overlaps}"
            total_ov_pairs = len(overlaps["pairs"])
            assert overlaps.get("pendingCount") == total_ov_pairs and overlaps.get("resolvedCount") == 0
            print(f"  Overlaps detected: {total_ov_pairs} pair(s), {len(overlaps['groups'])} group(s)")

            # Mark one pair directly via /resolve, verify pendingCount drops, then reopen via /unresolve
            p0 = overlaps["pairs"][0]
            p0_key = f"{min(p0['captureIdA'], p0['captureIdB'])}|{max(p0['captureIdA'], p0['captureIdB'])}"
            r_res = client.post(f"{cs_url}/api/captures/overlaps/resolve", json={"pairKeys": [p0_key]})
            assert r_res.status_code == 200 and r_res.json().get("resolved") == 1
            ov_res = client.get(f"{cs_url}/api/captures/overlaps").json()
            assert ov_res.get("resolvedCount") == 1 and ov_res.get("pendingCount") == total_ov_pairs - 1
            assert p0_key in (ov_res.get("resolvedPairKeys") or [])

            r_unres = client.post(f"{cs_url}/api/captures/overlaps/unresolve", json={"pairKeys": [p0_key]})
            assert r_unres.status_code == 200 and r_unres.json().get("unresolved") == 1
            ov_unres = client.get(f"{cs_url}/api/captures/overlaps").json()
            assert ov_unres.get("resolvedCount") == 0 and ov_unres.get("pendingCount") == total_ov_pairs

            # Verify layer configuration update + auto-resolve pair + reprocess
            prev_ver = stats["mosaicVersion"]
            r_layers = client.put(
                f"{cs_url}/api/captures/layers",
                json={
                    "layers": [
                        {"captureId": cid1, "layerOrder": 10, "opacity": 0.45, "isVisible": True, "featherPct": 12.0},
                        {"captureId": cid2, "layerOrder": 2, "opacity": 0.80, "isVisible": True, "featherPct": 6.0},
                    ],
                    "reprocess": True,
                    "resolvePairKeys": [p0_key],
                },
            )
            assert r_layers.status_code == 200, f"Layer update failed: {r_layers.text}"
            lyr_resp = r_layers.json()
            assert lyr_resp["updated"] == 2 and lyr_resp["reprocessing"] is True
            assert lyr_resp.get("resolvedOverlaps") == 1
            ov_after_apply = client.get(f"{cs_url}/api/captures/overlaps").json()
            assert ov_after_apply.get("resolvedCount") == 1 and ov_after_apply.get("pendingCount") == total_ov_pairs - 1

            updated_caps = {c["captureId"]: c for c in client.get(f"{cs_url}/api/captures").json()}
            assert updated_caps[cid1]["layerOrder"] == 10
            assert abs(updated_caps[cid1]["opacity"] - 0.45) < 1e-4
            assert abs(updated_caps[cid1]["featherPct"] - 12.0) < 1e-4

            # Wait for mosaic reprocess to finish and bump version
            re_deadline = time.time() + 120.0
            while time.time() < re_deadline:
                st_now = client.get(f"{cs_url}/api/observatory/stats").json()
                if st_now["mosaicVersion"] != prev_ver and not st_now.get("engineBusy"):
                    break
                time.sleep(0.4)
            else:
                raise TimeoutError("Timed out waiting for layer-config mosaic reprocess")

            # Verify UI assets (2D + Spherical + Photo Config modules) are served cleanly
            for asset in ("/", "/css/observatory.css", "/js/sphere-viewer.js", "/js/photo-config.js", "/js/observatory.js"):
                r_a = client.get(f"{cs_url}{asset}")
                assert r_a.status_code == 200 and len(r_a.content) > 200, f"Failed to serve {asset}: {r_a.status_code}"
            html_txt = client.get(f"{cs_url}/").text
            assert "btnModeSphere" in html_txt and "btnPhotoConfig" in html_txt and "photoConfigModal" in html_txt
            assert "hwAccelBox" in html_txt and "hwBackendBadge" in html_txt and "btnHwAuto" in html_txt and "btnHwCpu" in html_txt

            # Verify DZI manifest + mapped & unmapped DeepZoom tiles (no 404s!)
            dzi = client.get(f"{cs_url}/mosaic_tiles/sky_mosaic.dzi")
            assert dzi.status_code == 200 and 'Width="16384"' in dzi.text

            t0 = client.get(f"{cs_url}/mosaic_tiles/sky_mosaic_files/0/0_0.jpg")
            assert t0.status_code == 200 and len(t0.content) > 500

            t_unmapped = client.get(f"{cs_url}/mosaic_tiles/sky_mosaic_files/14/63_31.jpg")
            assert t_unmapped.status_code == 200 and len(t_unmapped.content) > 200

            # Verify Mosaic Reprocess endpoint returns job tracking metadata
            r_rep = client.post(f"{cs_url}/api/mosaic/reprocess")
            assert r_rep.status_code == 202
            rep_body = r_rep.json()
            assert rep_body.get("queued") is True and rep_body.get("jobId", 0) >= 1
            rep_job_id = rep_body["jobId"]

            rep_deadline = time.time() + 120.0
            while time.time() < rep_deadline:
                st_rep = client.get(f"{cs_url}/api/observatory/stats").json()
                rs = st_rep.get("reprocessStatus") or {}
                if rs.get("jobId", 0) >= rep_job_id and rs.get("state") == "completed" and not st_rep.get("engineBusy"):
                    assert rs.get("processedCaptures") == 4, f"Expected 4 processed captures, got {rs}"
                    assert st_rep["skyCoveragePct"] > 0.5
                    break
                if rs.get("jobId", 0) >= rep_job_id and rs.get("state") == "error":
                    raise AssertionError(f"Reprocess failed: {rs}")
                time.sleep(0.4)
            else:
                raise TimeoutError("Timed out waiting for manual mosaic reprocess")

            # Verify DELETE capture + reprocess preserves all remaining captures visually (non-blank tiles!)
            prev_ver_del = client.get(f"{cs_url}/api/observatory/stats").json()["mosaicVersion"]
            r_del = client.delete(f"{cs_url}/api/captures/{cid2}")
            assert r_del.status_code == 200, f"Delete failed: {r_del.text}"
            r_rep_del = client.post(f"{cs_url}/api/mosaic/reprocess")
            assert r_rep_del.status_code == 202
            del_job_id = r_rep_del.json()["jobId"]

            del_deadline = time.time() + 120.0
            while time.time() < del_deadline:
                st_del = client.get(f"{cs_url}/api/observatory/stats").json()
                rs_del = st_del.get("reprocessStatus") or {}
                if rs_del.get("jobId", 0) >= del_job_id and rs_del.get("state") == "completed" and not st_del.get("engineBusy"):
                    assert st_del["completedCaptures"] == 3, f"Expected 3 remaining captures, got {st_del}"
                    assert rs_del.get("processedCaptures") == 3, f"Expected 3 processed captures after delete, got {rs_del}"
                    assert st_del["mosaicVersion"] > prev_ver_del, "Mosaic version did not advance after delete+reprocess"
                    assert st_del["activeChunks"] >= 1 and st_del["skyCoveragePct"] > 0.5
                    break
                if rs_del.get("jobId", 0) >= del_job_id and rs_del.get("state") == "error":
                    raise AssertionError(f"Post-delete reprocess failed: {rs_del}")
                time.sleep(0.4)
            else:
                raise TimeoutError("Timed out waiting for post-delete mosaic reprocess")

            # Verify level-10 tiles for remaining active chunks actually contain star signal (not blank!)
            ov_after_del = client.get(f"{cs_url}/api/observatory/overlays").json()
            assert len(ov_after_del["activeChunks"]) >= 1
            sample_cx, sample_cy = ov_after_del["activeChunks"][0]
            tile_l10 = client.get(f"{cs_url}/mosaic_tiles/sky_mosaic_files/10/{sample_cx // 4}_{sample_cy // 4}.jpg")
            assert tile_l10.status_code == 200
            from io import BytesIO
            tile_arr = np.asarray(Image.open(BytesIO(tile_l10.content)))
            assert int(np.max(tile_arr)) > 40, f"Remaining capture tile appears blank after delete+reprocess (max={np.max(tile_arr)})"
            print("  Delete + Atomic Reprocess + Non-Blank Tile Retention PASSED!")

            # Verify stuck PENDING capture recovery & clearing stale ErrorMessage
            stuck_id = str(uuid.uuid4())
            stuck_dir = config.CAPTURES_DIR / stuck_id
            stuck_dir.mkdir(parents=True, exist_ok=True)
            shutil.copy2(orion_jpg, stuck_dir / "stuck_orion.jpg")
            conn_db = sqlite3.connect(str(config.OBSERVATORY_DB), timeout=10.0)
            conn_db.execute(
                """
                INSERT INTO Captures (
                    CaptureId, CreatedUtc, Status, ErrorMessage, IsBlindSolve, ImageFileName,
                    PreviewFileName, HasTelemetry, TotalIntegrationSec, LayerOrder, Opacity, IsVisible, FeatherPct
                ) VALUES (?, datetime('now'), 'PENDING', 'Aguardando motor científico Python.', 1, 'stuck_orion.jpg',
                          'preview_stretched.jpg', 0, 60.0, 99, 1.0, 1, 8.0)
                """,
                (stuck_id,),
            )
            conn_db.commit()
            conn_db.close()

            r_pend = client.post(f"{cs_url}/api/captures/process-pending")
            assert r_pend.status_code == 202
            p_deadline = time.time() + 120.0
            while time.time() < p_deadline:
                rec = client.get(f"{cs_url}/api/captures/{stuck_id}").json()
                if rec.get("status") == "COMPLETED":
                    assert not rec.get("errorMessage"), f"Expected cleared errorMessage, got {rec.get('errorMessage')}"
                    break
                if rec.get("status") == "FAILED":
                    raise AssertionError(f"Recovered pending capture failed: {rec}")
                time.sleep(0.5)
            else:
                raise TimeoutError("Timed out waiting for stuck PENDING capture recovery")

            print("  All live API, Overlaps, Layer Config, Pending Recovery, Spherical/2D UI, and DeepZoom checks PASSED!")
    finally:
        cs_proc.terminate()
        py_proc.terminate()
        cs_proc.wait(timeout=10)
        py_proc.wait(timeout=10)

        # Clean test artifacts from /data/ so repo remains pristine for first user run
        for db_f in (config.OBSERVATORY_DB, Path(str(config.OBSERVATORY_DB) + "-wal"), Path(str(config.OBSERVATORY_DB) + "-shm")):
            db_f.unlink(missing_ok=True)
        for p in config.CAPTURES_DIR.iterdir():
            if p.name != ".gitkeep":
                shutil.rmtree(p, ignore_errors=True)
        for p in config.SOLVED_DIR.iterdir():
            if p.name != ".gitkeep":
                p.unlink(missing_ok=True)
        mosaic_builder.reset_mosaic_state()
        tile_generator.reset_tiles()


def main() -> None:
    with tempfile.TemporaryDirectory() as td:
        tmp_dir = Path(td)
        orion_tiff, orion_jpg, crux_tiff, crux_jpg, telemetry = run_science_unit_tests(tmp_dir)
        run_live_server_integration(orion_tiff, orion_jpg, crux_tiff, crux_jpg, telemetry)
    print("\nALL END-TO-END TESTS PASSED!")


if __name__ == "__main__":
    main()
