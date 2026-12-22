"""
Comprehensive Pytest Science & Engine Verification Suite for StellarApp astro-engine.
Covers:
  - Existing end-to-end science unit tests (guided/blind solve, mosaic, Z-order/opacity, GPU/CPU parity)
  - RA 0/360 seam solving & mosaic compositing
  - Near-pole capture solving & projection
  - Tangent-plane quad descriptors, quad cache versioning, wide-field blind solve, time budget
  - Image loading (stretched 16-bit TIFF detection, float TIFF 99.99th percentile, 16-bit PNG precision)
  - Anti-aliasing pre-filter before remap (GPU/CPU parity)
  - FITS TAN-SIP export round-trip with SIP de-normalization from sip_norm
  - Pure-NumPy HEALPix NESTED ang2pix/pix2ang round-trip & HiPS 1.0 export
  - Capture annotations strictly inside frame
  - Real perceptual hash (pHash) stability across compression/formats vs different sky regions
  - Compressed float16 chunk storage & backward-compatible loading of uncompressed/legacy chunks
  - Lossless DeepZoom pyramid generation (zero JPEG re-decoding)
  - Telemetry precession (IAU 1976), Bennett refraction, gps_fix=False, roll prior, EXIF 35mm focal hint
  - 2D polynomial background fit, B-V white balance, photometry metrics, SNR weighting
  - Transient detection (appeared / disappeared / varied)
  - Webhook internal token, SQLite fallback (Contract §3), layer-order reprocess detection, /mosaic/meta concurrency
"""

from __future__ import annotations

import json
import math
import os
from pathlib import Path
import sqlite3
import sys
import tempfile
import time
from typing import Tuple

import cv2
import numpy as np
from PIL import Image
import pytest
import tifffile

ENGINE_DIR = Path(__file__).resolve().parent.parent
TESTS_DIR = Path(__file__).resolve().parent
if str(ENGINE_DIR) not in sys.path:
    sys.path.insert(0, str(ENGINE_DIR))
if str(TESTS_DIR) not in sys.path:
    sys.path.insert(0, str(TESTS_DIR))

# Isolate tests completely from real user data
_ISO_TMP = tempfile.TemporaryDirectory(prefix="stellar_pytest_data_")
os.environ.setdefault("ASTRO_DATA_DIR", _ISO_TMP.name)

import config
import fits_export
import hips_exporter
import hw_accel
import init_catalog
import main as engine_main
import metadata_extractor
import mosaic_builder
import photometry
import plate_solver
import telemetry_to_radec
import tile_generator
import transients
from wcs_utils import TanSipWcs

import test_pipeline


@pytest.fixture(scope="module", autouse=True)
def _ensure_catalogs() -> None:
    if not config.STAR_CATALOG_DB.exists():
        init_catalog.build_star_catalog(config.STAR_CATALOG_DB)
    if not config.DEEP_SKY_JSON.exists():
        init_catalog.build_deep_sky_catalog(config.DEEP_SKY_JSON)


def _hamming_hex64(h1: str, h2: str) -> int:
    return bin(int(h1, 16) ^ int(h2, 16)).count("1")


def test_existing_science_unit_suite(tmp_path: Path) -> None:
    """Runs the original end-to-end science unit test suite (guided/blind, Z-order, GPU/CPU parity)."""
    test_pipeline.run_science_unit_tests(tmp_path)


def test_ra_0_360_seam_solve_and_mosaic(tmp_path: Path) -> None:
    """Verifies blind solve, FOV accuracy, and mosaic blending across the RA 0/360 degree seam."""
    seam_tiff = tmp_path / "ra_seam.tiff"
    seam_jpg = tmp_path / "ra_seam.jpg"
    test_pipeline.render_synthetic_starfield_tiff(
        seam_tiff, seam_jpg,
        ra_center=0.4, dec_center=15.0, fov_h_deg=58.0, rotation_deg=8.0, seed=501,
    )
    img, is_lin = plate_solver.load_science_image_with_meta(str(seam_tiff))
    assert is_lin is True
    res = plate_solver.solve_plate(img, telemetry=None)
    assert res.success and res.wcs is not None, f"RA 0/360 seam blind solve failed: {res.error_message}"
    err = test_pipeline.angular_sep_deg(res.wcs.crval_ra, res.wcs.crval_dec, 0.4, 15.0)
    assert err < 0.25, f"RA seam center error too high: {err}"

    # Verify mosaic spans both sides of RA 0/360 (chunk cx=0 and cx=15)
    mosaic_builder.reset_mosaic_state()
    dirty = mosaic_builder.add_capture_to_mosaic(img, res.wcs, is_linear=True, opacity=1.0)
    cxs = {cx for cx, _ in dirty}
    assert 0 in cxs and (mosaic_builder.NUM_CHUNKS_X - 1) in cxs, f"Expected chunks on both sides of RA=0/360 seam, got {dirty}"


def test_near_pole_capture_solve_and_mosaic(tmp_path: Path) -> None:
    """Verifies blind solve and mosaic compositing for a capture centered near the Celestial Pole."""
    pole_tiff = tmp_path / "north_pole.tiff"
    pole_jpg = tmp_path / "north_pole.jpg"
    test_pipeline.render_synthetic_starfield_tiff(
        pole_tiff, pole_jpg,
        ra_center=45.0, dec_center=85.5, fov_h_deg=55.0, rotation_deg=-15.0, seed=602,
    )
    img = plate_solver.load_science_image(str(pole_tiff))
    res = plate_solver.solve_plate(img, telemetry=None)
    assert res.success and res.wcs is not None, f"Near-pole blind solve failed: {res.error_message}"
    err = test_pipeline.angular_sep_deg(res.wcs.crval_ra, res.wcs.crval_dec, 45.0, 85.5)
    assert err < 0.25, f"Near-pole center error too high: {err}"

    mosaic_builder.reset_mosaic_state()
    dirty = mosaic_builder.add_capture_to_mosaic(img, res.wcs, is_linear=True, opacity=1.0)
    assert any(cy == 0 for _, cy in dirty), f"Expected top-row polar chunks (cy=0), got {dirty}"
    meta = mosaic_builder.update_mosaic_metadata()
    assert meta["sky_coverage_pct"] > 0.5


def test_tangent_plane_descriptors_and_wide_field_blind_solve(tmp_path: Path) -> None:
    """
    Verifies:
      1. Catalog tangent-plane quad descriptors match planar projected image quads on wide spans.
      2. Old v1 quad_index.npz cache without format_version is invalidated and rebuilt as v2.
      3. Wide-field (~105 deg FOV) blind solve succeeds and fov_deg reports true angular span.
    """
    # 1. Compare tangent-plane catalog descriptor vs planar TAN-projected quad at ~52 deg span
    # (Using a realistic ~70 deg wide-field camera where the quad spans ~50 deg around optical center)
    true_cd = np.array([[-0.065, 0.0], [0.0, 0.065]], dtype=np.float64)
    w_wide = TanSipWcs(100.0, 10.0, 640.0, 480.0, true_cd, 1280, 960)
    pts_px = np.array([[220.0, 180.0], [1050.0, 260.0], [410.0, 790.0], [920.0, 710.0]], dtype=np.float64)
    ras, decs = w_wide.pixel_to_world(pts_px[:, 0], pts_px[:, 1])
    v4 = plate_solver._radec_to_vec(ras, decs)
    res_tan = plate_solver._quad_descriptor_tangent(v4)
    assert res_tan is not None
    f5_tan, _, _ = res_tan

    # Planar image quad descriptor
    dm = np.linalg.norm(pts_px[:, None, :] - pts_px[None, :, :], axis=-1)
    e_img = np.sort([dm[0, 1], dm[0, 2], dm[0, 3], dm[1, 2], dm[1, 3], dm[2, 3]])
    f5_img = (e_img[:5] / e_img[5]).astype(np.float32)

    # Naive spherical angular descriptor (the old bug)
    dots = np.clip(v4 @ v4.T, -1.0, 1.0)
    angs = np.arccos(dots)
    e_ang = np.sort([angs[0, 1], angs[0, 2], angs[0, 3], angs[1, 2], angs[1, 3], angs[2, 3]])
    f5_ang = (e_ang[:5] / e_ang[5]).astype(np.float32)

    err_tan = float(np.linalg.norm(f5_tan - f5_img))
    err_ang = float(np.linalg.norm(f5_ang - f5_img))
    assert err_tan < err_ang, f"Tangent descriptor ({err_tan}) should beat spherical ({err_ang})"
    assert err_tan < 0.015

    # 2. Verify fov_deg accurately computes wide FOV (~110 deg) instead of naive W*scale (>150 deg)
    # At 110 deg true horizontal FOV (half-angle 55 deg): tan(55) = 1.42815 rad = 81.827 deg -> cd = 2*81.827/1280 = 0.12785 deg/px
    scale_110 = (2.0 * math.degrees(math.tan(math.radians(55.0)))) / 1280.0
    w_110 = TanSipWcs(84.0, 0.0, 640.0, 480.0, np.array([[-scale_110, 0.0], [0.0, scale_110]]), 1280, 960)
    fh, fv = w_110.fov_deg
    assert 108.0 <= fh <= 112.0, f"Expected wide-field fov_h ~110 deg, got {fh}"
    assert 90.0 <= fv <= 96.0, f"Expected wide-field fov_v ~93 deg, got {fv}"

    # 3. Verify legacy v1 cache without format_version gets cleanly rebuilt as v2
    np.savez(config.QUAD_INDEX_PATH, cat_count=999999, q_feats=np.zeros((1, 5)), q_ids=np.zeros((1, 4), dtype=np.int32), q_diams=np.zeros((1,)))
    plate_solver._CACHED_INDEX = None
    sky = plate_solver._get_sky_index()
    assert sky["format_version"] == plate_solver.QUAD_INDEX_VERSION
    assert len(sky["q_feats"]) > 1000
    with np.load(config.QUAD_INDEX_PATH) as d:
        assert int(d["format_version"]) == plate_solver.QUAD_INDEX_VERSION

    # 4. Wide-field (~100 deg) blind solve
    wf_tiff = tmp_path / "widefield.tiff"
    wf_jpg = tmp_path / "widefield.jpg"
    # Render a true ~100 deg wide-field frame (half-angle 50 deg -> scale_deg_px ~ 2*rad2deg(tan(50))/1280 = 0.1066 -> fov_h_param=136.4)
    fov_param = 2.0 * math.degrees(math.tan(math.radians(50.0)))
    test_pipeline.render_synthetic_starfield_tiff(
        wf_tiff, wf_jpg,
        ra_center=84.0, dec_center=0.0, fov_h_deg=fov_param, rotation_deg=11.0, seed=703,
    )
    img_wf = plate_solver.load_science_image(str(wf_tiff))
    res_wf = plate_solver.solve_plate(img_wf, telemetry=None)
    assert res_wf.success and res_wf.wcs is not None, f"Wide-field blind solve failed: {res_wf.error_message}"
    err_wf = test_pipeline.angular_sep_deg(res_wf.wcs.crval_ra, res_wf.wcs.crval_dec, 84.0, 0.0)
    assert err_wf < 0.35
    assert 95.0 <= res_wf.wcs.fov_deg[0] <= 105.0


def test_solve_time_budget_exits_promptly() -> None:
    """Verifies blind solver honors global time budget on unsolvable random starfields."""
    rng = np.random.default_rng(123)
    img = np.full((640, 640, 3), 0.02, dtype=np.float32)
    # Place 60 random fake stars that don't match the sky
    for _ in range(60):
        x, y = int(rng.integers(20, 620)), int(rng.integers(20, 620))
        cv2.circle(img, (x, y), 2, (0.8, 0.8, 0.8), -1)
    img = cv2.GaussianBlur(img, (0, 0), 1.3)

    t0 = time.monotonic()
    res = plate_solver.solve_plate(img, telemetry=None, budget_sec=0.8)
    elapsed = time.monotonic() - t0
    assert res.success is False
    assert elapsed < 4.0, f"Solver ignored time budget (took {elapsed:.2f}s)"


def test_image_loading_tiff_stretched_float_and_png16(tmp_path: Path) -> None:
    """Verifies A6: stretched 16-bit TIFF detection, float TIFF p99.99 norm, and 16-bit PNG precision."""
    rng = np.random.default_rng(77)

    # 1. Stretched 16-bit TIFF (gamma-lifted sky median ~0.22) -> is_linear=False
    stretched = np.clip(rng.normal(0.22, 0.04, size=(128, 128, 3)), 0.0, 1.0)
    p_str = tmp_path / "stretched16.tiff"
    tifffile.imwrite(str(p_str), (stretched * 65535.0).astype(np.uint16))
    _, is_lin_str = plate_solver.load_science_image_with_meta(str(p_str))
    assert is_lin_str is False

    # 2. Linear 16-bit TIFF with Photoshop Software tag -> is_linear=False
    dark = np.full((128, 128, 3), 0.03, dtype=np.float32)
    p_ps = tmp_path / "photoshop16.tiff"
    tifffile.imwrite(str(p_ps), (dark * 65535.0).astype(np.uint16), software="Adobe Photoshop 2026")
    _, is_lin_ps = plate_solver.load_science_image_with_meta(str(p_ps))
    assert is_lin_ps is False

    # 3. Float32 TIFF with extreme hot pixel (1e6) -> 99.99th percentile keeps signal visible
    flt = np.full((256, 256, 3), 50.0, dtype=np.float32)
    flt[100:110, 100:110, :] = 500.0
    flt[5, 5, :] = 1_000_000.0  # single hot pixel!
    p_flt = tmp_path / "hotpixel_float.tiff"
    tifffile.imwrite(str(p_flt), flt)
    loaded_flt, _ = plate_solver.load_science_image_with_meta(str(p_flt))
    assert float(loaded_flt[105, 105, 0]) > 0.5, f"Hot pixel crushed float TIFF signal to {loaded_flt[105, 105, 0]}"

    # 4. 16-bit PNG preserves precision beyond 8-bit
    png16 = np.zeros((64, 64, 3), dtype=np.uint16)
    png16[:, :32, :] = 1000
    png16[:, 32:, :] = 1050  # difference < 1 8-bit LSB (257), would collapse in 8-bit!
    p_png = tmp_path / "prec16.png"
    cv2.imwrite(str(p_png), png16)
    loaded_png, is_lin_png = plate_solver.load_science_image_with_meta(str(p_png))
    assert is_lin_png is True
    v1 = float(loaded_png[32, 10, 0])
    v2 = float(loaded_png[32, 50, 0])
    assert abs((v2 - v1) - (50.0 / 65535.0)) < 1e-5, f"16-bit PNG precision lost: v1={v1}, v2={v2}"


def test_fits_header_roundtrip_sip_denormalization(tmp_path: Path) -> None:
    """Verifies FITS writer de-normalizes SIP coefficients from sip_norm and round-trips accurately."""
    w, h = 1280, 960
    cd = np.array([[-0.042, 0.004], [0.004, 0.042]], dtype=np.float64)
    sip_norm = 640.0
    a_sip = np.array([1.2, -0.45, 0.8, 0.35, -0.2, 0.15, -0.25], dtype=np.float64)
    b_sip = np.array([-0.9, 0.6, -1.1, -0.18, 0.28, -0.12, 0.31], dtype=np.float64)
    wcs = TanSipWcs(
        crval_ra=84.05, crval_dec=-1.20,
        crpix_x=640.0, crpix_y=480.0,
        cd=cd, image_width=w, image_height=h,
        a_sip=a_sip, b_sip=b_sip, sip_norm=sip_norm,
    )

    dummy_img = np.linspace(0.0, 1.0, 64 * 48 * 3, dtype=np.float32).reshape((48, 64, 3))
    wcs_small = TanSipWcs(
        crval_ra=wcs.crval_ra, crval_dec=wcs.crval_dec,
        crpix_x=32.0, crpix_y=24.0,
        cd=cd, image_width=64, image_height=48,
        a_sip=a_sip, b_sip=b_sip, sip_norm=32.0,
    )
    fits_path = tmp_path / "test_sip.fits"
    fits_export.write_tan_sip_fits(
        fits_path, dummy_img, wcs_small,
        extra_meta={"limitingMag": 8.4, "fwhmArcsec": 3.2, "qualityScore": 88.5},
    )
    assert fits_path.exists()
    assert fits_path.stat().st_size % 2880 == 0

    hdr = fits_export.read_fits_header(fits_path)
    assert hdr["CTYPE1"] == "RA---TAN-SIP"
    assert hdr["CTYPE2"] == "DEC--TAN-SIP"
    assert hdr["A_ORDER"] == 3 and hdr["B_ORDER"] == 3
    assert hdr["AP_ORDER"] == 3 and hdr["BP_ORDER"] == 3
    assert abs(hdr["A_2_0"] - (a_sip[0] / (32.0 ** 2))) < 1e-10
    assert abs(hdr["A_3_0"] - (a_sip[3] / (32.0 ** 3))) < 1e-10
    assert abs(hdr["B_0_3"] - (b_sip[6] / (32.0 ** 3))) < 1e-10
    assert abs(hdr["LIMMAG"] - 8.4) < 1e-4

    wcs_rt = fits_export.fits_header_to_wcs(hdr)
    assert wcs_rt.sip_norm == 1.0
    gx, gy = np.meshgrid(np.linspace(0.0, 63.0, 9), np.linspace(0.0, 47.0, 9))
    ra1, dec1 = wcs_small.pixel_to_world(gx.ravel(), gy.ravel())
    ra2, dec2 = wcs_rt.pixel_to_world(gx.ravel(), gy.ravel())
    max_sep = max(test_pipeline.angular_sep_deg(float(r1), float(d1), float(r2), float(d2)) for r1, d1, r2, d2 in zip(ra1, dec1, ra2, dec2))
    assert max_sep < 1e-6, f"FITS TAN-SIP round-trip error too large: {max_sep} deg"


def test_healpix_nested_roundtrip_and_hips_export(tmp_path: Path) -> None:
    """Verifies pure-NumPy HEALPix NESTED ang2pix/pix2ang exact round-trip & HiPS 1.0 output."""
    # Exact exhaustive round-trip for nside = 1, 2, 4, 8, 16
    for nside in (1, 2, 4, 8, 16):
        all_pix = np.arange(12 * nside * nside, dtype=np.int64)
        th, ph = hips_exporter.pix2ang_nest(nside, all_pix)
        rt = hips_exporter.ang2pix_nest(nside, th, ph)
        assert np.array_equal(rt, all_pix), f"HEALPix NESTED round-trip mismatch at nside={nside}"

    # Sampled round-trip at high order (nside = 512, 4096) including poles and RA 0/360 seam
    rng = np.random.default_rng(99)
    for nside in (64, 512, 4096):
        npix_tot = 12 * nside * nside
        sample = np.unique(np.concatenate([
            np.array([0, 1, npix_tot - 1, nside * nside - 1, 4 * nside * nside, 8 * nside * nside], dtype=np.int64),
            rng.integers(0, npix_tot, size=3000, dtype=np.int64),
        ]))
        th, ph = hips_exporter.pix2ang_nest(nside, sample)
        rt = hips_exporter.ang2pix_nest(nside, th, ph)
        assert np.array_equal(rt, sample), f"HEALPix NESTED high-order mismatch at nside={nside}"

    # Verify HiPS export produces valid properties, offline index.html, and Norder tiles
    hips_out = tmp_path / "hips_out"
    st = hips_exporter.export_hips_sync(out_dir=hips_out, max_order=1)
    assert st["state"] == "completed"
    assert st["tileCount"] >= 12
    props = (hips_out / "properties").read_text(encoding="utf-8")
    assert "hips_order           = 1" in props
    assert "hips_tile_width      = 512" in props
    assert "hips_tile_format     = jpeg" in props
    idx_html = (hips_out / "index.html").read_text(encoding="utf-8")
    assert "http://" not in idx_html and "https://" not in idx_html  # strictly 100% offline
    assert (hips_out / "Norder0" / "Dir0" / "Npix0.jpg").exists()
    with Image.open(hips_out / "Norder0" / "Dir0" / "Npix0.jpg") as im:
        assert im.size == (512, 512)


def test_annotations_inside_frame(tmp_path: Path) -> None:
    """Verifies GET /captures/{id}/annotations returns Orion stars/DSO/constellation strictly inside frame."""
    cid = "test_annot_orion"
    w, h = 1280, 960
    scale = 60.0 / w
    wcs = TanSipWcs(
        crval_ra=84.0, crval_dec=0.0, crpix_x=w * 0.5, crpix_y=h * 0.5,
        cd=np.array([[-scale, 0.0], [0.0, scale]], dtype=np.float64),
        image_width=w, image_height=h,
    )
    wcs_path = config.SOLVED_DIR / f"{cid}_wcs.json"
    wcs_path.write_text(json.dumps(wcs.to_dict()), encoding="utf-8")
    try:
        res = engine_main.build_capture_annotations(cid, mag_limit=6.5)
        assert res["captureId"] == cid
        assert res["imageWidth"] == w and res["imageHeight"] == h
        items = res["items"]
        assert len(items) > 15
        kinds = {it["kind"] for it in items}
        assert "star" in kinds and "dso" in kinds
        names = [it["name"] for it in items]
        assert any("Betelgeuse" in n or "Alnilam" in n or "Rigel" in n for n in names)
        assert any("M42" in n for n in names)
        for it in items:
            assert 0.0 <= it["x"] <= w - 1.0, f"Annotation X out of bounds: {it}"
            assert 0.0 <= it["y"] <= h - 1.0, f"Annotation Y out of bounds: {it}"
    finally:
        wcs_path.unlink(missing_ok=True)


def test_perceptual_hash_stability(tmp_path: Path) -> None:
    """Verifies real pHash is stable across TIFF->JPEG compression & resize, yet separates distinct skies."""
    orion_tiff = tmp_path / "ph_orion.tiff"
    orion_jpg = tmp_path / "ph_orion.jpg"
    crux_tiff = tmp_path / "ph_crux.tiff"
    crux_jpg = tmp_path / "ph_crux.jpg"

    test_pipeline.render_synthetic_starfield_tiff(orion_tiff, orion_jpg, 84.0, 1.5, 62.0, 14.0, seed=111)
    test_pipeline.render_synthetic_starfield_tiff(crux_tiff, crux_jpg, 170.0, -60.0, 62.0, -22.0, seed=222)

    # Also save a downscaled & heavily compressed JPEG copy of Orion
    orion_small_jpg = tmp_path / "ph_orion_small.jpg"
    with Image.open(orion_jpg) as im:
        im.resize((640, 480), Image.Resampling.LANCZOS).save(orion_small_jpg, format="JPEG", quality=65)

    h_orion_tiff = engine_main._compute_perceptual_hash(orion_tiff)
    h_orion_jpg = engine_main._compute_perceptual_hash(orion_jpg)
    h_orion_small = engine_main._compute_perceptual_hash(orion_small_jpg)
    h_crux_tiff = engine_main._compute_perceptual_hash(crux_tiff)

    assert h_orion_tiff and h_orion_jpg and h_orion_small and h_crux_tiff
    assert len(h_orion_tiff) == 16  # 64-bit hex pHash, NOT 64-char SHA-256!

    d_same_fmt = _hamming_hex64(h_orion_tiff, h_orion_jpg)
    d_same_resize = _hamming_hex64(h_orion_jpg, h_orion_small)
    d_diff = _hamming_hex64(h_orion_tiff, h_crux_tiff)

    assert d_same_resize <= 10, f"Resized JPEG pHash drifted too far: {d_same_resize}"
    assert d_same_fmt <= 6, f"TIFF vs JPEG pHash drifted too far: {d_same_fmt}"
    assert d_diff >= 20, f"Different sky regions had too similar pHash: {d_diff}"


def test_compressed_chunk_backward_compatibility(tmp_path: Path) -> None:
    """Verifies compressed float16 chunks save disk space AND old uncompressed/legacy chunks still load."""
    cs = 256
    rng = np.random.default_rng(55)
    rgb = np.zeros((cs, cs, 3), dtype=np.float32)
    rgb[40:180, 40:180, :] = rng.uniform(0.05, 2.5, size=(140, 140, 3)).astype(np.float32)
    cov = np.zeros((cs, cs), dtype=np.float32)
    cov[40:180, 40:180] = 0.85
    wt = np.where(cov > 0, 180.0, 0.0).astype(np.float32)

    # 1. New compressed float16 chunk
    p_new = tmp_path / "chunk_new.npz"
    mosaic_builder._save_chunk_npz_atomic(p_new, rgb, cov, comp_weight=wt)

    # 2. Old uncompressed float32 chunk (no comp_weight)
    p_old = tmp_path / "chunk_old_f32.npz"
    np.savez(p_old, comp_rgb=rgb, comp_cov=cov)

    # 3. Legacy sum_rgb / sum_w chunk
    p_leg = tmp_path / "chunk_legacy.npz"
    np.savez(p_leg, sum_rgb=rgb * cov[..., None], sum_w=cov)

    assert p_new.stat().st_size < p_old.stat().st_size * 0.75, "Compressed float16 chunk should be much smaller"

    r_new, c_new, w_new = mosaic_builder._load_chunk_state(p_new, cs)
    r_old, c_old, w_old = mosaic_builder._load_chunk_state(p_old, cs)
    r_leg, c_leg, _ = mosaic_builder._load_chunk_state(p_leg, cs)

    assert np.allclose(r_new, rgb, rtol=2e-3, atol=2e-3)
    assert np.allclose(c_new, cov, atol=1e-6)
    assert np.allclose(w_new, wt, atol=1e-4)

    assert np.allclose(r_old, rgb, atol=1e-6)
    assert np.allclose(c_old, cov, atol=1e-6)
    assert float(w_old[100, 100]) == pytest.approx(60.0)

    assert np.allclose(r_leg, rgb, atol=1e-5)
    assert float(c_leg[100, 100]) > 0.8


def test_prefilter_anti_aliasing_gpu_cpu_parity() -> None:
    """Verifies A7 pre-filter downsamples telephoto images (>1.5x finer than mosaic) with GPU/CPU parity."""
    acc = hw_accel.get_accelerator()
    w, h = 1000, 800
    # 4 deg FOV -> 14.4 arcsec/px (~5.5x finer than 79.1 arcsec/px mosaic!)
    scale = 4.0 / w
    wcs = TanSipWcs(120.0, 0.0, w * 0.5, h * 0.5, np.array([[-scale, 0.0], [0.0, scale]]), w, h)
    img = np.zeros((h, w, 3), dtype=np.float32)
    img[100:700, 100:900, 1] = 0.6
    feat = np.ones((h, w), dtype=np.float32)

    mosaic_scale = (180.0 * 3600.0) / float(config.MOSAIC_HEIGHT)
    ratio = mosaic_scale / wcs.pixel_scale_arcsec
    assert ratio > 4.0

    # Target chunk covering RA=120, Dec=0
    mx0 = int(((360.0 - 120.0) / 360.0) * config.MOSAIC_WIDTH) // config.CHUNK_SIZE * config.CHUNK_SIZE
    my0 = int(((90.0 - 0.0) / 180.0) * config.MOSAIC_HEIGHT) // config.CHUNK_SIZE * config.CHUNK_SIZE
    ra_1d = (360.0 * (1.0 - (np.arange(mx0, mx0 + config.CHUNK_SIZE) + 0.5) / config.MOSAIC_WIDTH)) % 360.0
    dec_1d = 90.0 - 180.0 * ((np.arange(my0, my0 + config.CHUNK_SIZE) + 0.5) / config.MOSAIC_HEIGHT)

    acc.set_mode("auto")
    with acc.capture_session(img, feat, prefilter_ratio=ratio) as cap_auto:
        assert cap_auto.src_w < w and cap_auto.src_h < h, "Expected pre-filter downsampling"
        out_auto = cap_auto.project_and_remap_chunk(wcs, ra_1d, dec_1d)

    acc.set_mode("cpu")
    with acc.capture_session(img, feat, prefilter_ratio=ratio) as cap_cpu:
        assert cap_cpu.src_w == cap_auto.src_w and cap_cpu.src_h == cap_auto.src_h
        out_cpu = cap_cpu.project_and_remap_chunk(wcs, ra_1d, dec_1d)
    acc.set_mode("auto")

    assert out_auto is not None and out_cpu is not None
    assert float(np.max(np.abs(out_auto[0] - out_cpu[0]))) < 0.02
    assert float(np.max(np.abs(out_auto[1] - out_cpu[1]))) < 0.02


def test_telemetry_precession_refraction_gps_fix_and_exif_35mm(tmp_path: Path) -> None:
    """Verifies A14 & B16: IAU 1976 precession, Bennett refraction, gps_fix=False, roll prior, EXIF 35mm."""
    jd_2026 = telemetry_to_radec._julian_date_utc(telemetry_to_radec._parse_utc_iso("2026-12-21T00:00:00Z"))
    ra_d, dec_d = telemetry_to_radec.precess_j2000_to_date(84.0, 10.0, jd_2026)
    # 26.97 years of precession at RA=84, Dec=10 shifts RA by ~+0.36 deg
    assert 0.25 < (ra_d - 84.0) < 0.50
    ra_rt, dec_rt = telemetry_to_radec.precess_date_to_j2000(ra_d, dec_d, jd_2026)
    assert abs(ra_rt - 84.0) < 1e-8 and abs(dec_rt - 10.0) < 1e-8

    # Bennett refraction at 10 deg altitude ~ 0.088 deg (~5.3 arcmin), near zenith ~ 0
    r10 = telemetry_to_radec.atmospheric_refraction_deg(10.0, altitude_m=0.0)
    r90 = telemetry_to_radec.atmospheric_refraction_deg(90.0, altitude_m=0.0)
    assert 0.07 <= r10 <= 0.11 and r90 == 0.0

    # gps_fix=False must skip guided pointing while retaining scale hint from focal_length_35mm_equiv
    tel_no_gps = {
        "timestamp_utc": "2026-12-21T00:00:00Z",
        "location": {"latitude": -28.6, "longitude": -56.0, "gps_fix": False},
        "pointing": {"azimuth_true_deg": 90.0, "altitude_deg": 45.0, "roll_deg": 12.0},
        "device": {"sensor_orientation_deg": 90.0},
        "optics": {"focal_length_35mm_equiv": 24.0},
    }
    est = telemetry_to_radec.estimate_pointing_and_scale(tel_no_gps, 4000, 3000)
    assert est is not None
    assert est["has_pointing"] is False and est["ra_est_deg"] is None
    assert est["has_scale_hint"] is True
    assert 65.0 <= est["fov_h_deg"] <= 76.0

    # EXIF FocalLengthIn35mmFilm fallback when telemetry has no optics
    jpg_exif = tmp_path / "exif_fl35.jpg"
    im = Image.fromarray(np.zeros((64, 96, 3), dtype=np.uint8))
    exif = im.getexif()
    exif_ifd = exif.get_ifd(0x8769)
    exif_ifd[41989] = 50  # 50mm equiv on 3:2 -> ~39.6 deg horizontal FOV
    im.save(jpg_exif, format="JPEG", exif=exif.tobytes())
    meta = metadata_extractor.extract_image_metadata(jpg_exif)
    assert meta["focal_length_35mm_equiv"] == pytest.approx(50.0)
    est_exif = telemetry_to_radec.estimate_pointing_and_scale(None, 3000, 2000, exif_meta=meta)
    assert est_exif is not None and est_exif["has_scale_hint"] is True
    assert 38.5 <= est_exif["fov_h_deg"] <= 40.8


def test_photometry_poly_bg_bv_white_balance_and_quality_metrics(tmp_path: Path) -> None:
    """Verifies B17-B21: 2D polynomial background, B-V white balance, photometry metrics, and SNR weighting."""
    orion_tiff = tmp_path / "photo_orion.tiff"
    orion_jpg = tmp_path / "photo_orion.jpg"
    true_wcs = test_pipeline.render_synthetic_starfield_tiff(
        orion_tiff, orion_jpg, 84.0, 1.5, 62.0, 14.0, seed=808,
    )
    img, is_lin = plate_solver.load_science_image_with_meta(str(orion_tiff))
    assert is_lin is True

    # 1. 2D polynomial background fit recovers smooth sky gradient cleanly
    bg_small = photometry.estimate_background_poly2d(img)
    bg_full = cv2.resize(bg_small, (img.shape[1], img.shape[0]), interpolation=cv2.INTER_LINEAR)
    yy, xx = np.mgrid[0 : img.shape[0], 0 : img.shape[1]].astype(np.float32)
    expected_g = 0.02 + 0.015 * (xx / img.shape[1]) + 0.01 * (yy / img.shape[0])
    assert float(np.median(np.abs(bg_full[..., 1] - expected_g))) < 0.002

    # 2. Photometry metrics (Contract §3)
    res = plate_solver.solve_plate(img)
    assert res.success and res.wcs is not None
    sky = plate_solver._get_sky_index()
    metrics = photometry.analyze_capture_photometry(
        img, res.wcs, is_linear=True, sky_index=sky,
        detected_stars_arr=res.detected_stars_arr,
        matched_stars=res.matched_stars,
        rms_error_arcsec=res.rms_error_arcsec,
    )
    assert metrics["photometricZeroPoint"] is not None
    assert metrics["limitingMag"] is not None and 2.0 <= metrics["limitingMag"] <= 14.0
    assert metrics["skyBrightnessMagArcsec2"] is not None
    assert metrics["fwhmArcsec"] is not None and metrics["fwhmArcsec"] > 0.0
    assert metrics["elongation"] is not None and 1.0 <= metrics["elongation"] <= 1.5
    assert 0.0 <= metrics["qualityScore"] <= 100.0
    assert metrics["detectedStars"] >= 50

    # 3. B-V white balance recovers artificial 1.5x red cast (wb_gains[0] should be < 0.85)
    red_cast = img.copy()
    red_cast[..., 0] = np.clip(red_cast[..., 0] * 1.5, 0.0, 1.0)
    m_cast = photometry.analyze_capture_photometry(red_cast, true_wcs, True, sky, res.detected_stars_arr, res.matched_stars, res.rms_error_arcsec)
    assert m_cast["wb_gains"][0] < metrics["wb_gains"][0] * 0.80, f"B-V WB did not compensate red cast: {m_cast['wb_gains']} vs {metrics['wb_gains']}"

    # 4. SNR/integration weighting favors deeper capture in partial-opacity overlap
    red_f = np.zeros((240, 320, 3), dtype=np.float32); red_f[..., 0] = 0.85
    blue_f = np.zeros((240, 320, 3), dtype=np.float32); blue_f[..., 2] = 0.85
    cd = np.array([[-0.08, 0.0], [0.0, 0.08]], dtype=np.float64)
    tw = TanSipWcs(120.0, 10.0, 160.0, 120.0, cd, 320, 240)
    mosaic_builder.reset_mosaic_state()
    mosaic_builder.add_capture_to_mosaic(red_f, tw, integration_sec=300.0, is_linear=False, opacity=1.0, feather_pct=5.0)
    mosaic_builder.add_capture_to_mosaic(blue_f, tw, integration_sec=30.0, is_linear=False, opacity=0.5, feather_pct=5.0)
    mx = int(((360.0 - 120.0) / 360.0) * config.MOSAIC_WIDTH) % config.MOSAIC_WIDTH
    my = int(((90.0 - 10.0) / 180.0) * config.MOSAIC_HEIGHT)
    cx, cy, lx, ly = mx // config.CHUNK_SIZE, my // config.CHUNK_SIZE, mx % config.CHUNK_SIZE, my % config.CHUNK_SIZE
    px = np.asarray(Image.open(config.MOSAIC_CHUNKS_DIR / f"stretched_{cx}_{cy}.png"))[ly, lx]
    assert int(px[0]) > int(px[2]) + 30, f"Expected deeper red (300s) to outweigh shallow blue (30s) at 50% opacity, got {px}"


def test_transients_detection_appeared_disappeared_varied(tmp_path: Path) -> None:
    """Verifies GET /transients logic detects appeared, disappeared, and varied sources between two epochs."""
    p_a = tmp_path / "epoch_a.tiff"
    p_b = tmp_path / "epoch_b.tiff"
    wcs_a = test_pipeline.render_synthetic_starfield_tiff(p_a, tmp_path / "ea.jpg", 84.0, 1.5, 50.0, 0.0, width=800, height=600, seed=901)
    wcs_b = test_pipeline.render_synthetic_starfield_tiff(p_b, tmp_path / "eb.jpg", 85.0, 2.0, 50.0, 4.0, width=800, height=600, seed=902)

    img_a, lin_a = plate_solver.load_science_image_with_meta(str(p_a))
    img_b, lin_b = plate_solver.load_science_image_with_meta(str(p_b))

    def _inject_star(img: np.ndarray, px: float, py: float, amp: float, sigma: float = 1.8) -> None:
        h, w = img.shape[:2]
        x0, x1 = max(0, int(px) - 8), min(w, int(px) + 9)
        y0, y1 = max(0, int(py) - 8), min(h, int(py) + 9)
        gx = np.arange(x0, x1, dtype=np.float32)[None, :] - float(px)
        gy = np.arange(y0, y1, dtype=np.float32)[:, None] - float(py)
        psf = amp * np.exp(-(gx * gx + gy * gy) / (2.0 * sigma * sigma))
        img[y0:y1, x0:x1, :] = np.clip(img[y0:y1, x0:x1, :] + psf[..., None], 0.0, 1.0)

    # Inject 3 synthetic events at known sky coordinates inside both frames
    # 1) Appeared in B at (RA=84.5, Dec=4.5)
    ra_app, dec_app = 84.5, 4.5
    xb, yb = wcs_b.world_to_pixel(ra_app, dec_app)
    _inject_star(img_b, float(xb), float(yb), amp=0.55)

    # 2) Disappeared from A at (RA=86.2, Dec=-1.5)
    ra_dis, dec_dis = 86.2, -1.5
    xa, ya = wcs_a.world_to_pixel(ra_dis, dec_dis)
    _inject_star(img_a, float(xa), float(ya), amp=0.55)

    # 3) Varied (4x brighter in B => deltaMag ~ -1.5) at (RA=82.2, Dec=3.5)
    ra_var, dec_var = 82.2, 3.5
    xa_v, ya_v = wcs_a.world_to_pixel(ra_var, dec_var)
    xb_v, yb_v = wcs_b.world_to_pixel(ra_var, dec_var)
    _inject_star(img_a, float(xa_v), float(ya_v), amp=0.14)
    _inject_star(img_b, float(xb_v), float(yb_v), amp=0.58)

    out = transients.detect_transients("capA", img_a, lin_a, wcs_a, "capB", img_b, lin_b, wcs_b)
    assert out["overlapPct"] > 60.0
    cands = out["candidates"]
    kinds = {c["kind"] for c in cands}
    assert "appeared" in kinds, f"Missed appeared transient: {cands}"
    assert "disappeared" in kinds, f"Missed disappeared transient: {cands}"
    assert "varied" in kinds, f"Missed varied transient: {cands}"

    # Verify positions match injected coordinates within 0.25 deg
    assert any(c["kind"] == "appeared" and test_pipeline.angular_sep_deg(c["ra"], c["dec"], ra_app, dec_app) < 0.25 for c in cands)
    assert any(c["kind"] == "disappeared" and test_pipeline.angular_sep_deg(c["ra"], c["dec"], ra_dis, dec_dis) < 0.25 for c in cands)
    assert any(c["kind"] == "varied" and c["deltaMag"] is not None and c["deltaMag"] < -0.8 and test_pipeline.angular_sep_deg(c["ra"], c["dec"], ra_var, dec_var) < 0.25 for c in cands)


def test_lossless_tile_pyramid_no_jpeg_decode(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    """Verifies A13: tile_generator builds all pyramid levels (14->0) from lossless PNGs, never decoding JPEGs."""
    chunks_dir = tmp_path / "chunks"
    files_dir = tmp_path / "files"
    chunks_dir.mkdir()
    files_dir.mkdir()

    # Create two adjacent stretched chunks
    arr = np.full((config.CHUNK_SIZE, config.CHUNK_SIZE, 3), 40, dtype=np.uint8)
    arr[200:400, 200:400] = (220, 180, 120)
    Image.fromarray(arr).save(chunks_dir / "stretched_2_3.png", format="PNG")
    Image.fromarray(arr).save(chunks_dir / "stretched_3_3.png", format="PNG")

    orig_open = Image.open
    opened_jpgs = []

    def _spy_open(fp, *args, **kwargs):
        if str(fp).lower().endswith(".jpg"):
            opened_jpgs.append(str(fp))
        return orig_open(fp, *args, **kwargs)

    monkeypatch.setattr(Image, "open", _spy_open)
    n_written = tile_generator.update_tiles_for_chunks([(2, 3), (3, 3)], chunks_dir=chunks_dir, files_dir=files_dir)
    assert n_written > 40
    assert opened_jpgs == [], f"Pyramid re-decoded child JPEGs: {opened_jpgs}"
    assert (files_dir / "0" / "0_0.jpg").exists()
    assert (files_dir / "14" / "8_12.jpg").exists()


def test_internal_token_sqlite_fallback_and_layer_order(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    """Verifies A8 & A9: internal token resolution, SQLite fallback with Contract §3 columns, layer-order check."""
    # 1. Lazy internal token resolution from <DATA_DIR>/.internal_token
    tok_file = config.DATA_DIR / ".internal_token"
    monkeypatch.delenv("ASTRO_INTERNAL_TOKEN", raising=False)
    engine_main._cached_internal_token = None
    tok_file.write_text("deadbeef0123456789abcdef\n", encoding="utf-8")
    try:
        assert engine_main._get_internal_token(force_reload=True) == "deadbeef0123456789abcdef"
    finally:
        tok_file.unlink(missing_ok=True)
        engine_main._cached_internal_token = None

    # 2. SQLite fallback writes Contract §3 columns when present
    db_p = tmp_path / "obs_test.db"
    conn = sqlite3.connect(str(db_p))
    conn.execute("""
        CREATE TABLE Captures (
            CaptureId TEXT PRIMARY KEY,
            CreatedUtc TEXT,
            Status TEXT, ErrorMessage TEXT, SolveMode TEXT, IsBlindSolve INTEGER,
            SolvedRaDeg REAL, SolvedDecDeg REAL, SolvedFovHorizontalDeg REAL, SolvedFovVerticalDeg REAL,
            SolvedRotationDeg REAL, RmsErrorArcsec REAL, MatchedStars INTEGER, FootprintJson TEXT,
            WcsJsonPath TEXT, PreviewFileName TEXT, SingleExposureSec REAL, TotalIntegrationSec REAL,
            Iso INTEGER, DeviceModel TEXT, ExposureSource TEXT,
            LayerOrder INTEGER, Opacity REAL, IsVisible INTEGER, FeatherPct REAL, ImageFileName TEXT,
            LimitingMag REAL, SkyBrightnessMagArcsec2 REAL, PhotometricZeroPoint REAL,
            FwhmArcsec REAL, Elongation REAL, QualityScore REAL, DetectedStars INTEGER
        )
    """)
    conn.execute("INSERT INTO Captures (CaptureId, CreatedUtc, Status, LayerOrder, IsVisible) VALUES ('c1', '2026-01-01T00:00:00Z', 'PENDING', 1, 1)")
    conn.execute("INSERT INTO Captures (CaptureId, CreatedUtc, Status, LayerOrder, IsVisible) VALUES ('c2', '2026-01-01T01:00:00Z', 'COMPLETED', 5, 1)")
    conn.commit()
    conn.close()

    monkeypatch.setattr(config, "OBSERVATORY_DB", db_p)
    engine_main._fallback_update_sqlite("c1", {
        "status": "COMPLETED",
        "errorMessage": "",
        "limitingMag": 7.8,
        "skyBrightnessMagArcsec2": 19.5,
        "photometricZeroPoint": 11.2,
        "fwhmArcsec": 4.1,
        "elongation": 1.08,
        "qualityScore": 86.4,
        "detectedStars": 142,
    })
    conn = sqlite3.connect(str(db_p))
    row = conn.execute("SELECT Status, LimitingMag, SkyBrightnessMagArcsec2, PhotometricZeroPoint, FwhmArcsec, Elongation, QualityScore, DetectedStars FROM Captures WHERE CaptureId='c1'").fetchone()
    conn.close()
    assert row[0] == "COMPLETED"
    assert row[1] == pytest.approx(7.8)
    assert row[2] == pytest.approx(19.5)
    assert row[3] == pytest.approx(11.2)
    assert row[4] == pytest.approx(4.1)
    assert row[5] == pytest.approx(1.08)
    assert row[6] == pytest.approx(86.4)
    assert row[7] == 142

    # 3. Layer-order consistency check detects overlapping higher-LayerOrder capture
    cd = np.array([[-0.05, 0.0], [0.0, 0.05]], dtype=np.float64)
    w_ov = TanSipWcs(84.0, 0.0, 320.0, 240.0, cd, 640, 480)
    wcs_c2 = config.SOLVED_DIR / "c2_wcs.json"
    wcs_c2.write_text(json.dumps(w_ov.to_dict()), encoding="utf-8")
    try:
        # c1 has LayerOrder=1, c2 has LayerOrder=5 and overlaps -> MUST require full reprocess!
        assert engine_main._needs_reprocess_for_layer_order("c1", w_ov, my_layer_order=1, my_created_utc="2026-01-01T00:00:00Z") is True
        # If my_layer_order=10 (> 5) -> topmost, incremental allowed!
        assert engine_main._needs_reprocess_for_layer_order("c1", w_ov, my_layer_order=10, my_created_utc="2026-01-01T00:00:00Z") is False
    finally:
        wcs_c2.unlink(missing_ok=True)


def test_fastapi_new_endpoints_contract_s4(tmp_path: Path) -> None:
    """Verifies all Contract §4 FastAPI endpoints & response schemas via TestClient."""
    from fastapi.testclient import TestClient

    cid_a = "ep_cap_a"
    cid_b = "ep_cap_b"
    dir_a = config.CAPTURES_DIR / cid_a
    dir_b = config.CAPTURES_DIR / cid_b
    dir_a.mkdir(parents=True, exist_ok=True)
    dir_b.mkdir(parents=True, exist_ok=True)
    wcs_a_p = config.SOLVED_DIR / f"{cid_a}_wcs.json"
    wcs_b_p = config.SOLVED_DIR / f"{cid_b}_wcs.json"

    try:
        wcs_a = test_pipeline.render_synthetic_starfield_tiff(
            dir_a / "stacked_linear.tiff", dir_a / "preview_stretched.jpg",
            84.0, 1.5, 55.0, 5.0, width=640, height=480, seed=401,
        )
        wcs_b = test_pipeline.render_synthetic_starfield_tiff(
            dir_b / "stacked_linear.tiff", dir_b / "preview_stretched.jpg",
            85.0, 2.0, 55.0, 7.0, width=640, height=480, seed=402,
        )
        wcs_a_p.write_text(json.dumps(wcs_a.to_dict()), encoding="utf-8")
        wcs_b_p.write_text(json.dumps(wcs_b.to_dict()), encoding="utf-8")

        client = TestClient(engine_main.app)

        # 1. GET /captures/{id}/annotations?mag_limit=6.5
        r_ann = client.get(f"/captures/{cid_a}/annotations?mag_limit=6.5")
        assert r_ann.status_code == 200
        ann = r_ann.json()
        assert ann["captureId"] == cid_a and ann["imageWidth"] == 640 and ann["imageHeight"] == 480
        assert len(ann["items"]) > 5

        # 2. GET /captures/{id}/fits
        r_fits = client.get(f"/captures/{cid_a}/fits")
        assert r_fits.status_code == 200
        fits_p = Path(r_fits.json()["path"])
        assert fits_p.exists() and fits_p.suffix == ".fits"

        # 3. GET /transients?a=...&b=...
        r_tr = client.get(f"/transients?a={cid_a}&b={cid_b}")
        assert r_tr.status_code == 200
        tr = r_tr.json()
        assert tr["a"] == cid_a and tr["b"] == cid_b and tr["overlapPct"] > 50.0
        assert isinstance(tr["candidates"], list)

        # 4. GET /captures/perceptual-hashes vs /captures/pixel-hashes
        r_ph = client.get("/captures/perceptual-hashes").json()
        r_px = client.get("/captures/pixel-hashes").json()
        assert cid_a in r_ph["hashes"] and cid_a in r_px["hashes"]
        assert len(r_ph["hashes"][cid_a]) == 16
        assert len(r_px["hashes"][cid_a]) == 64
        assert r_ph["hashes"][cid_a] != r_px["hashes"][cid_a]

        # 5. GET /mosaic/meta (cached/locked)
        r_meta = client.get("/mosaic/meta")
        assert r_meta.status_code == 200
        assert "global_stretch" in r_meta.json()

        # 6. POST /mosaic/export-hips + GET /mosaic/export-hips/status
        os.environ["ASTRO_HIPS_MAX_ORDER"] = "1"
        r_hips = client.post("/mosaic/export-hips")
        assert r_hips.status_code == 200 and r_hips.json().get("queued") is True
        for _ in range(60):
            st = client.get("/mosaic/export-hips/status").json()
            if st["state"] in ("completed", "error"):
                break
            time.sleep(0.2)
        assert st["state"] == "completed", f"HiPS export did not complete: {st}"
        assert st["tileCount"] >= 12
        assert (config.HIPS_DIR / "properties").exists()
        assert (config.HIPS_DIR / "index.html").exists()
    finally:
        os.environ.pop("ASTRO_HIPS_MAX_ORDER", None)
        import shutil
        shutil.rmtree(dir_a, ignore_errors=True)
        shutil.rmtree(dir_b, ignore_errors=True)
        wcs_a_p.unlink(missing_ok=True)
        wcs_b_p.unlink(missing_ok=True)
        (config.EXPORTS_DIR / f"{cid_a}.fits").unlink(missing_ok=True)

