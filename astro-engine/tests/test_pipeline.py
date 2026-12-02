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
from pathlib import Path
import shutil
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

import config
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
    d1 = mosaic_builder.add_capture_to_mosaic(img1, res1.wcs, integration_sec=192.0)
    d3 = mosaic_builder.add_capture_to_mosaic(img3, res3.wcs, integration_sec=120.0)
    assert len(d1) > 0 and len(d3) > 0
    meta = mosaic_builder.update_mosaic_metadata()
    print(f"  Mosaic Blend Check: chunks={meta['active_chunks']}, coverage={meta['sky_coverage_pct']}%")
    assert meta["sky_coverage_pct"] > 1.0

    # Reset before live server test
    mosaic_builder.reset_mosaic_state()
    tile_generator.reset_tiles()
    return orion_tiff, orion_jpg, crux_tiff, crux_jpg, telemetry


def run_live_server_integration(
    orion_tiff: Path,
    orion_jpg: Path,
    crux_tiff: Path,
    crux_jpg: Path,
    telemetry: dict,
) -> None:
    print("\n[2/2] Running Live C# + Python Observatory End-to-End Integration Test...")
    venv_python = str(ENGINE_DIR / ".venv" / "Scripts" / "python.exe")
    backend_dll = str(REPO_ROOT / "backend-web" / "bin" / "Release" / "net8.0" / "AstroObservatory.dll")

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

    py_proc = subprocess.Popen(
        [venv_python, "-m", "uvicorn", "main:app", "--host", "127.0.0.1", "--port", "8001", "--log-level", "warning"],
        cwd=str(ENGINE_DIR),
    )
    cs_proc = subprocess.Popen(
        ["dotnet", backend_dll, "--urls", "http://127.0.0.1:5000"],
        cwd=str(REPO_ROOT / "backend-web"),
    )

    try:
        with httpx.Client(timeout=30.0) as client:
            # Wait for both servers
            for _ in range(40):
                try:
                    r1 = client.get("http://127.0.0.1:8001/health")
                    r2 = client.get("http://127.0.0.1:5000/api/health")
                    if r1.status_code == 200 and r2.status_code == 200 and r2.json().get("pythonEngineOnline"):
                        break
                except Exception:
                    pass
                time.sleep(0.5)
            else:
                raise RuntimeError("Servers did not become healthy in time")

            # Upload 1: Orion with telemetry.json (Guided)
            with orion_tiff.open("rb") as ft, orion_jpg.open("rb") as fj:
                r_up1 = client.post(
                    "http://127.0.0.1:5000/api/captures/upload",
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
                    "http://127.0.0.1:5000/api/captures/upload",
                    files={
                        "image": ("crux_blind.tiff", ft, "image/tiff"),
                        "preview_stretched.jpg": ("preview_stretched.jpg", fj, "image/jpeg"),
                    },
                )
            assert r_up2.status_code == 202, f"Upload 2 failed: {r_up2.text}"
            cid2 = r_up2.json()["capture_id"]

            # Poll until both reach COMPLETED
            deadline = time.time() + 90.0
            caps_map = {}
            while time.time() < deadline:
                caps = client.get("http://127.0.0.1:5000/api/captures").json()
                caps_map = {c["captureId"]: c for c in caps}
                s1 = caps_map.get(cid1, {}).get("status")
                s2 = caps_map.get(cid2, {}).get("status")
                if s1 == "FAILED" or s2 == "FAILED":
                    raise AssertionError(f"Capture failed: s1={caps_map.get(cid1)}, s2={caps_map.get(cid2)}")
                if s1 == "COMPLETED" and s2 == "COMPLETED":
                    break
                time.sleep(0.5)
            else:
                raise TimeoutError(f"Timed out waiting for captures: {caps_map}")

            print(f"  Capture 1 (Guided): RA={caps_map[cid1]['solvedRaDeg']:.2f}°, "
                  f"Dec={caps_map[cid1]['solvedDecDeg']:.2f}°, RMS={caps_map[cid1]['rmsErrorArcsec']}\"")
            print(f"  Capture 2 (Blind):  RA={caps_map[cid2]['solvedRaDeg']:.2f}°, "
                  f"Dec={caps_map[cid2]['solvedDecDeg']:.2f}°, RMS={caps_map[cid2]['rmsErrorArcsec']}\"")

            # Verify observatory stats & overlays
            stats = client.get("http://127.0.0.1:5000/api/observatory/stats").json()
            assert stats["completedCaptures"] == 2
            assert stats["skyCoveragePct"] > 0.5
            assert stats["totalIntegrationSec"] >= 192.0

            overlays = client.get("http://127.0.0.1:5000/api/observatory/overlays").json()
            assert len(overlays["footprints"]) == 2
            assert len(overlays["catalog"]["constellations"]) >= 15
            assert len(overlays["catalog"]["objects"]) >= 30

            # Verify DZI manifest + mapped & unmapped DeepZoom tiles (no 404s!)
            dzi = client.get("http://127.0.0.1:5000/mosaic_tiles/sky_mosaic.dzi")
            assert dzi.status_code == 200 and 'Width="16384"' in dzi.text

            t0 = client.get("http://127.0.0.1:5000/mosaic_tiles/sky_mosaic_files/0/0_0.jpg")
            assert t0.status_code == 200 and len(t0.content) > 500

            t_unmapped = client.get("http://127.0.0.1:5000/mosaic_tiles/sky_mosaic_files/14/63_31.jpg")
            assert t_unmapped.status_code == 200 and len(t_unmapped.content) > 200

            # Verify Mosaic Reprocess endpoint
            r_rep = client.post("http://127.0.0.1:5000/api/mosaic/reprocess")
            assert r_rep.status_code == 202

            print("  All live API, DeepZoom tile, and Observatory UI checks PASSED!")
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
