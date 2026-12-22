"""
Transient & Variable Source Detector between two overlapping solved captures (A -> B).
Reprojects capture B into capture A's pixel grid via TAN-SIP WCS, performs PSF matching
and relative photometric flux scaling on shared stars, then flags appeared, disappeared,
and variable sources with verified difference-image SNR.
"""

from __future__ import annotations

import math
from typing import Any, Dict, List, Optional, Tuple

import cv2
import numpy as np
from scipy.spatial import cKDTree

import hw_accel
import photometry
import plate_solver
from wcs_utils import TanSipWcs


def _to_linear_luma(img_rgb: np.ndarray, is_linear: bool) -> np.ndarray:
    lin = img_rgb if is_linear else hw_accel.get_accelerator().srgb_to_linear(img_rgb)
    bg_small = photometry.estimate_background_poly2d(lin, grid_cells=10, poly_order=2, target_side=96)
    h, w = lin.shape[:2]
    bg = cv2.resize(bg_small, (w, h), interpolation=cv2.INTER_LINEAR)
    sub = np.maximum(0.0, lin - bg).astype(np.float32)
    return (0.2126 * sub[..., 0] + 0.7152 * sub[..., 1] + 0.0722 * sub[..., 2]).astype(np.float32)


def _aperture_flux(lum: np.ndarray, cx: float, cy: float, r_ap: float = 4.5) -> Tuple[float, float, bool]:
    """Returns (net_flux, local_sigma, is_saturated) in circular aperture around (cx, cy)."""
    h, w = lum.shape
    r_in = r_ap + 2.0
    r_out = r_ap + 5.0
    hb = int(math.ceil(r_out)) + 1
    ix, iy = int(round(cx)), int(round(cy))
    if ix < hb or ix >= w - hb or iy < hb or iy >= h - hb:
        return 0.0, 1.0, False
    patch = lum[iy - hb : iy + hb + 1, ix - hb : ix + hb + 1].astype(np.float64)
    yy, xx = np.mgrid[-hb : hb + 1, -hb : hb + 1].astype(np.float64)
    rr = np.hypot(xx - (cx - ix), yy - (cy - iy))
    ap = rr <= r_ap
    ann = (rr >= r_in) & (rr <= r_out)
    sky = float(np.median(patch[ann]))
    mad = float(np.median(np.abs(patch[ann] - sky)))
    sig = max(1.4826 * mad, 1e-5)
    peak = float(np.max(patch[ap]))
    flux = float(np.sum(patch[ap] - sky))
    return flux, sig, (peak >= 0.92)


def detect_transients(
    id_a: str,
    img_a: np.ndarray,
    is_lin_a: bool,
    wcs_a: TanSipWcs,
    id_b: str,
    img_b: np.ndarray,
    is_lin_b: bool,
    wcs_b: TanSipWcs,
    max_candidates: int = 50,
    min_snr: float = 6.0,
    min_delta_mag: float = 0.5,
) -> Dict[str, Any]:
    """
    Detects appeared, disappeared, and varied sources between capture A and capture B.
    Matches Contract §4 schema:
      { "a", "b", "overlapPct", "candidates": [
          { "ra", "dec", "kind", "deltaMag", "snr", "xA", "yA", "xB", "yB" }
      ] }
    """
    ha, wa = img_a.shape[:2]
    hb, wb = img_b.shape[:2]

    # Work at capped resolution (<= 1600 px) for fast WCS reprojection & PSF matching,
    # while mapping coordinates back to full-res image pixels.
    max_work = 1600
    ds_a = min(1.0, float(max_work) / float(max(ha, wa, 1)))
    ww_a = max(32, int(round(wa * ds_a)))
    wh_a = max(32, int(round(ha * ds_a)))

    # Compute overlap percentage on a 32x32 sample grid in A
    gx_s = np.linspace(0.0, float(wa - 1), 32)
    gy_s = np.linspace(0.0, float(ha - 1), 32)
    mx_s, my_s = np.meshgrid(gx_s, gy_s)
    ras_s, decs_s = wcs_a.pixel_to_world(mx_s.ravel(), my_s.ravel())
    xb_s, yb_s = wcs_b.world_to_pixel(ras_s, decs_s)
    in_b_s = np.isfinite(xb_s) & np.isfinite(yb_s) & (xb_s >= 0.0) & (xb_s <= wb - 1.0) & (yb_s >= 0.0) & (yb_s <= hb - 1.0)
    overlap_pct = round(100.0 * float(np.sum(in_b_s)) / max(1, len(in_b_s)), 1)

    if overlap_pct < 1.0:
        return {"a": id_a, "b": id_b, "overlapPct": overlap_pct, "candidates": []}

    # Linear background-subtracted luminance of A and B
    lum_a_full = _to_linear_luma(img_a, is_lin_a)
    lum_b_full = _to_linear_luma(img_b, is_lin_b)

    lum_a = cv2.resize(lum_a_full, (ww_a, wh_a), interpolation=cv2.INTER_AREA) if ds_a < 1.0 else lum_a_full

    # Pre-filter B if B is finer than working A by > 1.5x
    scale_a_work = wcs_a.pixel_scale_arcsec / ds_a
    scale_ratio = scale_a_work / max(wcs_b.pixel_scale_arcsec, 1e-4)
    if scale_ratio > 1.5:
        ds_b = min(1.0, 1.2 / scale_ratio)
        ww_b = max(32, int(round(wb * ds_b)))
        wh_b = max(32, int(round(hb * ds_b)))
        lum_b_src = cv2.resize(lum_b_full, (ww_b, wh_b), interpolation=cv2.INTER_AREA)
        sb_x = float(ww_b) / float(wb)
        sb_y = float(wh_b) / float(hb)
    else:
        lum_b_src = lum_b_full
        sb_x = sb_y = 1.0

    # Reproject B into working A pixel grid using a 65x65 WCS mesh + smooth bilinear map upsample
    # (avoids evaluating SIP on 2M pixels individually while staying sub-pixel accurate)
    mesh_n = 65
    mx_1d = np.linspace(0.0, float(wa - 1), mesh_n)
    my_1d = np.linspace(0.0, float(ha - 1), mesh_n)
    mxx, myy = np.meshgrid(mx_1d, my_1d)
    m_ras, m_decs = wcs_a.pixel_to_world(mxx.ravel(), myy.ravel())
    m_xb, m_yb = wcs_b.world_to_pixel(m_ras, m_decs)
    m_valid = (
        np.isfinite(m_xb) & np.isfinite(m_yb)
        & (m_xb >= 0.0) & (m_xb <= wb - 1.0)
        & (m_yb >= 0.0) & (m_yb <= hb - 1.0)
    ).reshape((mesh_n, mesh_n))

    # Build full pixel remap grid via exact pixel_to_world/world_to_pixel on working resolution
    # (fast vectorized NumPy: 1600x1200 takes ~0.12s)
    xs_w = (np.arange(ww_a, dtype=np.float64) + 0.5) / ds_a - 0.5
    ys_w = (np.arange(wh_a, dtype=np.float64) + 0.5) / ds_a - 0.5
    gx_w, gy_w = np.meshgrid(xs_w, ys_w)
    ras_w, decs_w = wcs_a.pixel_to_world(gx_w, gy_w)
    xb_w, yb_w = wcs_b.world_to_pixel(ras_w, decs_w)

    valid_b = (
        np.isfinite(xb_w) & np.isfinite(yb_w)
        & (xb_w >= 8.0) & (xb_w <= wb - 9.0)
        & (yb_w >= 8.0) & (yb_w <= hb - 9.0)
    )
    if int(np.sum(valid_b)) < 100:
        return {"a": id_a, "b": id_b, "overlapPct": overlap_pct, "candidates": []}

    map_x = np.where(valid_b, (xb_w + 0.5) * sb_x - 0.5, -10.0).astype(np.float32)
    map_y = np.where(valid_b, (yb_w + 0.5) * sb_y - 0.5, -10.0).astype(np.float32)
    lum_b_warp = cv2.remap(
        lum_b_src,
        map_x,
        map_y,
        interpolation=cv2.INTER_LANCZOS4,
        borderMode=cv2.BORDER_CONSTANT,
        borderValue=0.0,
    )
    lum_b_warp = np.maximum(0.0, lum_b_warp).astype(np.float32)

    # Erode valid overlap mask to ignore frame-edge interpolation artifacts
    margin = max(10, int(round(12 * ds_a)))
    ov_u8 = valid_b.astype(np.uint8)
    ov_u8[:margin, :] = 0
    ov_u8[-margin:, :] = 0
    ov_u8[:, :margin] = 0
    ov_u8[:, -margin:] = 0
    k_erode = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (9, 9))
    ov_mask = cv2.erode(ov_u8, k_erode) > 0
    if int(np.sum(ov_mask)) < 100:
        return {"a": id_a, "b": id_b, "overlapPct": overlap_pct, "candidates": []}

    # Extract stars on A and on warped B (already aligned in A's working pixel frame!)
    stars_a = plate_solver.extract_stars(np.stack([lum_a, lum_a, lum_a], axis=-1), max_stars=300, grad_filter=False)
    stars_b = plate_solver.extract_stars(np.stack([lum_b_warp, lum_b_warp, lum_b_warp], axis=-1), max_stars=300, grad_filter=False)

    # Filter star lists to valid overlap interior
    def _in_ov(st: np.ndarray) -> np.ndarray:
        if len(st) == 0:
            return st
        ix = np.clip(np.round(st[:, 0]).astype(int), 0, ww_a - 1)
        iy = np.clip(np.round(st[:, 1]).astype(int), 0, wh_a - 1)
        return st[ov_mask[iy, ix]]

    stars_a = _in_ov(stars_a)
    stars_b = _in_ov(stars_b)

    # Measure PSF FWHM in A and warped B for PSF matching
    fwhm_a, _ = photometry._measure_star_psf(lum_a, stars_a) if len(stars_a) else (None, None)
    fwhm_b, _ = photometry._measure_star_psf(lum_b_warp, stars_b) if len(stars_b) else (None, None)
    sig_a = (fwhm_a / 2.35482) if fwhm_a else 1.5
    sig_b = (fwhm_b / 2.35482) if fwhm_b else 1.5

    lum_a_m = lum_a
    lum_b_m = lum_b_warp
    if sig_b > sig_a + 0.25:
        ds_kern = math.sqrt(max(0.0, sig_b * sig_b - sig_a * sig_a))
        lum_a_m = cv2.GaussianBlur(lum_a, (0, 0), min(ds_kern, 4.0))
    elif sig_a > sig_b + 0.25:
        ds_kern = math.sqrt(max(0.0, sig_a * sig_a - sig_b * sig_b))
        lum_b_m = cv2.GaussianBlur(lum_b_warp, (0, 0), min(ds_kern, 4.0))

    r_ap = float(np.clip(1.6 * max(fwhm_a or 3.0, fwhm_b or 3.0), 3.5, 8.0))
    match_tol = max(4.5, 1.8 * max(fwhm_a or 3.0, fwhm_b or 3.0))

    # Cross-match A <-> B to compute robust photometric flux ratio (B -> A)
    ratios: List[float] = []
    matched_b_for_a: Dict[int, int] = {}
    matched_a_for_b: Dict[int, int] = {}

    if len(stars_a) > 0 and len(stars_b) > 0:
        tb = cKDTree(stars_b[:, :2])
        dists, idxs = tb.query(stars_a[:, :2], distance_upper_bound=match_tol)
        for ia, (d, ib) in enumerate(zip(dists, idxs)):
            if not np.isfinite(d):
                continue
            ib_i = int(ib)
            if ib_i in matched_a_for_b:
                continue
            matched_b_for_a[ia] = ib_i
            matched_a_for_b[ib_i] = ia
            fa, _, sat_a = _aperture_flux(lum_a_m, stars_a[ia, 0], stars_a[ia, 1], r_ap=r_ap)
            fb, _, sat_b = _aperture_flux(lum_b_m, stars_b[ib_i, 0], stars_b[ib_i, 1], r_ap=r_ap)
            if not sat_a and not sat_b and fa > 0.01 and fb > 0.01:
                ratios.append(fa / fb)

    flux_scale_b_to_a = float(np.median(ratios)) if len(ratios) >= 3 else 1.0
    flux_scale_b_to_a = float(np.clip(flux_scale_b_to_a, 0.1, 10.0))
    lum_b_cal = (lum_b_m * flux_scale_b_to_a).astype(np.float32)

    # Difference image noise estimate inside overlap
    diff = (lum_b_cal - lum_a_m)
    diff_ov = diff[ov_mask]
    diff_med = float(np.median(diff_ov))
    diff_mad = float(np.median(np.abs(diff_ov - diff_med)))
    diff_sig = max(1.4826 * diff_mad, 1e-5)
    n_ap_pix = math.pi * r_ap * r_ap
    ap_noise = diff_sig * math.sqrt(n_ap_pix)

    candidates: List[Dict[str, Any]] = []

    def _emit_candidate(
        wx_a: float,
        wy_a: float,
        kind: str,
        delta_mag: Optional[float],
        snr: float,
    ) -> None:
        xa_full = (wx_a + 0.5) / ds_a - 0.5
        ya_full = (wy_a + 0.5) / ds_a - 0.5
        ra_v, dec_v = wcs_a.pixel_to_world(xa_full, ya_full)
        ra_f, dec_f = float(ra_v), float(dec_v)
        xb_f, yb_f = wcs_b.world_to_pixel(ra_f, dec_f)
        if not (np.isfinite(xb_f) and np.isfinite(yb_f)):
            return
        candidates.append({
            "ra": round(ra_f, 5),
            "dec": round(dec_f, 5),
            "kind": kind,
            "deltaMag": round(float(delta_mag), 3) if delta_mag is not None else None,
            "snr": round(float(snr), 2),
            "xA": round(float(xa_full), 2),
            "yA": round(float(ya_full), 2),
            "xB": round(float(xb_f), 2),
            "yB": round(float(yb_f), 2),
        })

    # 1. Appeared: detected in B, not matched in A
    for ib in range(len(stars_b)):
        if ib in matched_a_for_b:
            continue
        x, y = float(stars_b[ib, 0]), float(stars_b[ib, 1])
        fa, sig_loc_a, _ = _aperture_flux(lum_a_m, x, y, r_ap=r_ap)
        fb, sig_loc_b, _ = _aperture_flux(lum_b_cal, x, y, r_ap=r_ap)
        loc_noise = max(ap_noise, math.hypot(sig_loc_a, sig_loc_b) * math.sqrt(n_ap_pix))
        snr = (fb - max(0.0, fa)) / max(loc_noise, 1e-6)
        # Confirm truly absent or much fainter in A
        if snr >= min_snr and fb > max(3.0 * max(fa, 0.0), 5.0 * loc_noise):
            _emit_candidate(x, y, "appeared", None, snr)

    # 2. Disappeared: detected in A, not matched in B
    for ia in range(len(stars_a)):
        if ia in matched_b_for_a:
            continue
        x, y = float(stars_a[ia, 0]), float(stars_a[ia, 1])
        fa, sig_loc_a, _ = _aperture_flux(lum_a_m, x, y, r_ap=r_ap)
        fb, sig_loc_b, _ = _aperture_flux(lum_b_cal, x, y, r_ap=r_ap)
        loc_noise = max(ap_noise, math.hypot(sig_loc_a, sig_loc_b) * math.sqrt(n_ap_pix))
        snr = (fa - max(0.0, fb)) / max(loc_noise, 1e-6)
        if snr >= min_snr and fa > max(3.0 * max(fb, 0.0), 5.0 * loc_noise):
            _emit_candidate(x, y, "disappeared", None, snr)

    # 3. Varied: matched in both A and B, unsaturated, significant magnitude change
    for ia, ib in matched_b_for_a.items():
        x, y = float(stars_a[ia, 0]), float(stars_a[ia, 1])
        fa, sig_loc_a, sat_a = _aperture_flux(lum_a_m, x, y, r_ap=r_ap)
        fb, sig_loc_b, sat_b = _aperture_flux(lum_b_cal, x, y, r_ap=r_ap)
        if sat_a or sat_b or fa <= 1e-4 or fb <= 1e-4:
            continue
        loc_noise = max(ap_noise, math.hypot(sig_loc_a, sig_loc_b) * math.sqrt(n_ap_pix))
        snr = abs(fb - fa) / max(loc_noise, 1e-6)
        delta_mag = -2.5 * math.log10(fb / fa)
        if snr >= min_snr and abs(delta_mag) >= min_delta_mag:
            _emit_candidate(x, y, "varied", delta_mag, snr)

    candidates.sort(key=lambda c: c["snr"], reverse=True)
    return {
        "a": id_a,
        "b": id_b,
        "overlapPct": overlap_pct,
        "candidates": candidates[:max_candidates],
    }
