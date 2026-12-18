"""Unit & integration tests for the offline Planetary Observatory 3D pipeline."""

from __future__ import annotations

import sys
import tempfile
from pathlib import Path

ENGINE_DIR = Path(__file__).resolve().parent.parent
if str(ENGINE_DIR) not in sys.path:
    sys.path.insert(0, str(ENGINE_DIR))

import cv2
import numpy as np

import config
import main
import planetary_ephemeris
import planetary_mosaic
import planetary_solver


def run_all_tests() -> None:
    # 1. Ephemeris for Moon, Mars, Jupiter, Saturn
    for bid in ("moon", "mars", "jupiter", "saturn"):
        e = planetary_ephemeris.compute_ephemeris(
            bid, "2026-03-03T03:00:00Z", observer_lat=-23.55, observer_lon=-46.63
        )
        print(
            f"[EPH] {bid:7s} P={e.position_angle_deg:6.2f} diam={e.apparent_diameter_arcsec:7.1f} "
            f"phase={e.phase_angle_deg:5.1f} illum={e.illuminated_fraction:.3f} "
            f"sun=({e.subsolar_lat_deg:.1f},{e.subsolar_lon_deg:.1f}) "
            f"obs=({e.subobserver_lat_deg:.1f},{e.subobserver_lon_deg:.1f}) src={e.source}"
        )
        assert 0.0 <= e.illuminated_fraction <= 1.0
        assert e.apparent_diameter_arcsec > 0.0

    # 2. Synthetic lunar disk detection + AKAZE + reprojection + terminator mosaic
    orig_bodies_dir = config.BODIES_DIR
    ref_moon = cv2.imread(str(orig_bodies_dir / "moon" / "reference_albedo.png"))
    assert ref_moon is not None, "reference_albedo.png missing"
    ref_rgb = cv2.cvtColor(ref_moon, cv2.COLOR_BGR2RGB)
    eph_moon = planetary_ephemeris.compute_ephemeris("moon", "2026-03-03T03:00:00Z")

    # Render synthetic telescope image (800x800 with disk centered at (415, 390), r ~ 250)
    disk_rgb = planetary_solver.render_orthographic_reference(
        ref_rgb,
        520,
        eph_moon.subobserver_lat_deg,
        eph_moon.subobserver_lon_deg,
        eph_moon.position_angle_deg,
    )
    canvas = np.zeros((800, 800, 3), dtype=np.float32)
    canvas[130:650, 155:675] = disk_rgb.astype(np.float32) / 255.0

    reproj = planetary_solver.reproject_disk_to_equirectangular(
        canvas, "moon", eph_moon, out_width=1024, out_height=512
    )
    print(
        f"[SOLVER] Moon disk=({reproj.disk.cx:.1f},{reproj.disk.cy:.1f}, r={reproj.disk.radius_px:.1f}) "
        f"method={reproj.disk.method} features={reproj.matched_features} valid_px={int(reproj.valid_mask.sum())}"
    )
    assert abs(reproj.disk.cx - 415.0) < 15.0 and abs(reproj.disk.cy - 390.0) < 15.0
    assert abs(reproj.disk.radius_px - 250.0) < 25.0

    try:
        with tempfile.TemporaryDirectory() as tmp:
            config.BODIES_DIR = Path(tmp)
            meta_m = planetary_mosaic.add_planetary_capture(reproj, capture_id="test-moon-1")
            print(f"[MOSAIC] Moon cov={meta_m['coverage_percent']}% terminator={meta_m['used_terminator_mask']}")
            assert (Path(tmp) / "moon" / "mosaic_albedo.png").exists()
            assert (Path(tmp) / "moon" / "coverage_mask.png").exists()
            assert (Path(tmp) / "moon" / "layers" / "test-moon-1.png").exists()
            assert meta_m["coverage_percent"] > 5.0

            # Gas giant temporal layer test (Jupiter)
            eph_j = planetary_ephemeris.compute_ephemeris("jupiter", "2026-03-03T03:00:00Z")
            reproj_j = planetary_solver.reproject_disk_to_equirectangular(
                canvas, "jupiter", eph_j, out_width=1024, out_height=512
            )
            meta_j = planetary_mosaic.add_planetary_capture(reproj_j, capture_id="test-jup-1")
            print(f"[MOSAIC] Jupiter layer={meta_j['last_layer_url']} cov={meta_j['coverage_percent']}%")
            assert (Path(tmp) / "jupiter" / "layers" / "test-jup-1.png").exists()
            assert not (Path(tmp) / "jupiter" / "mosaic_state.npz").exists()
    finally:
        config.BODIES_DIR = orig_bodies_dir

    # 3. Verify FastAPI routes exist (both legacy & planetary)
    paths = {r.path for r in main.app.routes}
    for req in ("/health", "/process/{capture_id}", "/mosaic/meta", "/api/planetary/process", "/api/planetary/ephemeris"):
        assert req in paths, f"Missing route {req}"
    print("[FASTAPI] All legacy and planetary routes verified OK!")


if __name__ == "__main__":
    run_all_tests()
