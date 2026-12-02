"""
Offline Hybrid Plate Solver (Guided via mobile telemetry + Blind Sky-Sphere Fallback).
Extracts stars using SEP (when available) or robust MAD + connected-component photometry,
then matches scale/rotation-invariant triangle asterisms via cKDTree + RANSAC and refines
a TAN-SIP WCS solution.
"""

from __future__ import annotations

from dataclasses import dataclass
import math
import sqlite3
from typing import Any, Dict, List, Optional, Tuple

import cv2
import numpy as np
from PIL import Image
from scipy.optimize import least_squares
from scipy.spatial import cKDTree
import tifffile

import config
from telemetry_to_radec import altaz_to_radec, estimate_pointing_and_scale
from wcs_utils import TanSipWcs, fit_sip_distortion

try:
    import sep  # type: ignore
    HAS_SEP = True
except Exception:
    HAS_SEP = False


@dataclass
class SolveResult:
    success: bool
    solve_mode: str  # "GUIDED" | "BLIND" | "FAILED"
    wcs: Optional[TanSipWcs] = None
    matched_stars: int = 0
    detected_stars: int = 0
    rms_error_arcsec: float = 0.0
    footprint: Optional[List[List[float]]] = None
    error_message: str = ""


def load_science_image(path: str) -> np.ndarray:
    """Loads 16-bit TIFF or 8/16-bit PNG/JPEG into float32 RGB [0.0, 1.0]."""
    lower = path.lower()
    if lower.endswith((".tif", ".tiff")):
        arr = tifffile.imread(path)
        if arr.ndim == 2:
            arr = np.stack([arr, arr, arr], axis=-1)
        elif arr.shape[-1] == 4:
            arr = arr[..., :3]
        if arr.dtype == np.uint16:
            return (arr.astype(np.float32) / 65535.0).clip(0.0, 1.0)
        if arr.dtype == np.uint8:
            return (arr.astype(np.float32) / 255.0).clip(0.0, 1.0)
        arr_f = arr.astype(np.float32)
        mx = float(np.nanmax(arr_f)) if arr_f.size else 1.0
        if mx > 1.0:
            arr_f = arr_f / mx
        return np.nan_to_num(arr_f, nan=0.0).clip(0.0, 1.0)

    with Image.open(path) as im:
        rgb = im.convert("RGB")
        return np.asarray(rgb, dtype=np.float32) / 255.0


def extract_stars(image_rgb: np.ndarray, max_stars: int = 85) -> np.ndarray:
    """
    Returns array shape (N, 3): [x, y, flux] sorted descending by flux.
    Uses SEP when available, otherwise morphological mesh background + MAD + centroiding.
    """
    gray = (
        0.2126 * image_rgb[..., 0]
        + 0.7152 * image_rgb[..., 1]
        + 0.0722 * image_rgb[..., 2]
    ).astype(np.float32)

    if HAS_SEP:
        data = np.ascontiguousarray(gray, dtype=np.float64)
        bkg = sep.Background(data, bw=64, bh=64, fw=3, fh=3)
        sub = data - bkg.back()
        objs = sep.extract(sub, thresh=3.5, err=bkg.globalrms, minarea=4)
        if len(objs) == 0:
            return np.zeros((0, 3), dtype=np.float64)
        order = np.argsort(-objs["flux"])[:max_stars]
        return np.column_stack([objs["x"][order], objs["y"][order], objs["flux"][order]])

    h, w = gray.shape
    scale = 0.25 if min(h, w) >= 512 else 0.5
    small = cv2.resize(gray, (0, 0), fx=scale, fy=scale, interpolation=cv2.INTER_AREA)
    kernel = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (9, 9))
    opened = cv2.morphologyEx(small, cv2.MORPH_OPEN, kernel)
    opened = cv2.GaussianBlur(opened, (15, 15), 5.0)
    bg = cv2.resize(opened, (w, h), interpolation=cv2.INTER_LINEAR)

    residual = gray - bg
    med = float(np.median(residual[::2, ::2]))
    mad = float(np.median(np.abs(residual[::2, ::2] - med)))
    sigma = max(1.4826 * mad, 1e-5)
    thresh = med + max(4.5 * sigma, 2.0e-4)

    mask = (residual > thresh).astype(np.uint8)
    num_labels, labels, stats, _ = cv2.connectedComponentsWithStats(mask, connectivity=8)

    stars: List[Tuple[float, float, float]] = []
    for lbl in range(1, num_labels):
        x0 = int(stats[lbl, cv2.CC_STAT_LEFT])
        y0 = int(stats[lbl, cv2.CC_STAT_TOP])
        bw = int(stats[lbl, cv2.CC_STAT_WIDTH])
        bh = int(stats[lbl, cv2.CC_STAT_HEIGHT])
        area = int(stats[lbl, cv2.CC_STAT_AREA])
        if area < 4 or area > 900:
            continue
        if x0 <= 1 or y0 <= 1 or x0 + bw >= w - 1 or y0 + bh >= h - 1:
            continue
        aspect = max(bw, bh) / float(max(1, min(bw, bh)))
        if aspect > 2.4:
            continue

        patch_lbl = labels[y0 : y0 + bh, x0 : x0 + bw]
        patch_res = residual[y0 : y0 + bh, x0 : x0 + bw]
        ys_idx, xs_idx = np.where(patch_lbl == lbl)
        vals = np.maximum(0.0, patch_res[ys_idx, xs_idx] - med)
        flux = float(np.sum(vals))
        if flux <= 0.0:
            continue
        cx = x0 + float(np.sum(xs_idx * vals) / flux)
        cy = y0 + float(np.sum(ys_idx * vals) / flux)
        stars.append((cx, cy, flux))

    stars.sort(key=lambda t: t[2], reverse=True)
    if not stars:
        return np.zeros((0, 3), dtype=np.float64)
    return np.array(stars[:max_stars], dtype=np.float64)


def _cone_query_stars(ra0_deg: float, dec0_deg: float, radius_deg: float, limit: int = 80) -> np.ndarray:
    """Queries offline SQLite star catalog around (ra0, dec0) within angular radius_deg."""
    conn = sqlite3.connect(str(config.STAR_CATALOG_DB))
    cur = conn.cursor()
    cur.execute("SELECT ra_deg, dec_deg, vmag FROM stars ORDER BY vmag ASC")
    rows = cur.fetchall()
    conn.close()
    if not rows:
        return np.zeros((0, 3), dtype=np.float64)

    arr = np.array(rows, dtype=np.float64)
    ra = np.deg2rad(arr[:, 0])
    dec = np.deg2rad(arr[:, 1])
    ra0 = math.radians(ra0_deg)
    dec0 = math.radians(dec0_deg)

    cos_dist = np.sin(dec0) * np.sin(dec) + np.cos(dec0) * np.cos(dec) * np.cos(ra - ra0)
    cos_dist = np.clip(cos_dist, -1.0, 1.0)
    dist_deg = np.rad2deg(np.arccos(cos_dist))

    mask = dist_deg <= radius_deg
    filtered = arr[mask]
    return filtered[:limit]


def _gnomonic_project(ra_deg: np.ndarray, dec_deg: np.ndarray, ra0_deg: float, dec0_deg: float) -> Tuple[np.ndarray, np.ndarray]:
    """Projects spherical sky coordinates to tangent-plane degrees (xi, eta) around (ra0, dec0)."""
    ra = np.deg2rad(ra_deg)
    dec = np.deg2rad(dec_deg)
    ra0 = math.radians(ra0_deg)
    dec0 = math.radians(dec0_deg)

    sin_d0, cos_d0 = math.sin(dec0), math.cos(dec0)
    sin_d, cos_d = np.sin(dec), np.cos(dec)
    dra = ra - ra0

    denom = sin_d0 * sin_d + cos_d0 * cos_d * np.cos(dra)
    denom = np.where(denom > 1e-4, denom, 1e-4)
    xi = np.rad2deg((cos_d * np.sin(dra)) / denom)
    eta = np.rad2deg((cos_d0 * sin_d - sin_d0 * cos_d * np.cos(dra)) / denom)
    return xi, eta


def _build_triangle_descriptors(pts: np.ndarray, max_pts: int, min_side: float) -> Tuple[np.ndarray, np.ndarray, np.ndarray]:
    """
    Builds triangle descriptors for points shape (M, 2):
      features: (K, 2) -> [d_mid/d_max, d_min/d_max]
      verts:    (K, 3) -> [v0, v1, v2] canonical vertex indices (v0 opp min, v1 opp mid, v2 opp max)
      meta:     (K, 2) -> [d_max, handedness]
    """
    n = min(len(pts), max_pts)
    if n < 3:
        return np.zeros((0, 2)), np.zeros((0, 3), dtype=np.int32), np.zeros((0, 2))

    feats: List[Tuple[float, float]] = []
    verts: List[Tuple[int, int, int]] = []
    meta: List[Tuple[float, float]] = []

    for a in range(n):
        ax, ay = pts[a, 0], pts[a, 1]
        for b in range(a + 1, n):
            bx, by = pts[b, 0], pts[b, 1]
            dab = math.hypot(bx - ax, by - ay)
            if dab < min_side:
                continue
            for c in range(b + 1, n):
                cx, cy = pts[c, 0], pts[c, 1]
                dbc = math.hypot(cx - bx, cy - by)
                dca = math.hypot(ax - cx, ay - cy)
                if dbc < min_side or dca < min_side:
                    continue

                # Edges with opposite vertex index
                e = sorted([(dbc, a), (dca, b), (dab, c)], key=lambda x: x[0])
                d_min, v0 = e[0]
                d_mid, v1 = e[1]
                d_max, v2 = e[2]

                # Exclude nearly degenerate collinear triangles
                p0, p1, p2 = pts[v0], pts[v1], pts[v2]
                cross = (p1[0] - p0[0]) * (p2[1] - p0[1]) - (p1[1] - p0[1]) * (p2[0] - p0[0])
                if abs(cross) < 0.08 * d_max * d_min:
                    continue

                feats.append((d_mid / d_max, d_min / d_max))
                verts.append((v0, v1, v2))
                meta.append((d_max, 1.0 if cross >= 0 else -1.0))

    if not feats:
        return np.zeros((0, 2)), np.zeros((0, 3), dtype=np.int32), np.zeros((0, 2))

    return (
        np.array(feats, dtype=np.float64),
        np.array(verts, dtype=np.int32),
        np.array(meta, dtype=np.float64),
    )


def _solve_cone_patch(
    img_stars: np.ndarray,
    img_tris: Tuple[np.ndarray, np.ndarray, np.ndarray],
    img_w: int,
    img_h: int,
    cone_ra: float,
    cone_dec: float,
    cone_radius_deg: float,
    expected_scale_arcsec: Optional[float],
) -> Optional[Tuple[TanSipWcs, int, float]]:
    cat_stars = _cone_query_stars(cone_ra, cone_dec, cone_radius_deg, limit=85)
    if len(cat_stars) < 5:
        return None

    xi, eta = _gnomonic_project(cat_stars[:, 0], cat_stars[:, 1], cone_ra, cone_dec)
    cat_xy = np.column_stack([xi, eta])

    cat_feats, cat_verts, cat_meta = _build_triangle_descriptors(cat_xy, max_pts=32, min_side=0.35)
    if len(cat_feats) == 0:
        return None

    img_feats, img_verts, img_meta = img_tris
    if len(img_feats) == 0:
        return None

    tree = cKDTree(cat_feats)
    tol = 0.018
    neighbors = tree.query_ball_point(img_feats, r=tol)

    img_xy = img_stars[:, :2]
    all_cat_ra = cat_stars[:, 0]
    all_cat_dec = cat_stars[:, 1]
    crpix_x = img_w * 0.5
    crpix_y = img_h * 0.5

    # Accumulate vertex-pair votes grouped by log(scale) bin so unrelated scales never pollute votes
    from collections import defaultdict
    scale_votes: Dict[int, np.ndarray] = {}
    scale_pairs: Dict[int, List[Tuple[int, int]]] = defaultdict(list)
    n_img_use = int(np.max(img_verts)) + 1
    n_cat_use = int(np.max(cat_verts)) + 1

    for i_idx, cand_list in enumerate(neighbors):
        if not cand_list:
            continue
        iv0, iv1, iv2 = img_verts[i_idx]
        d_img = img_meta[i_idx, 0]
        for c_idx in cand_list:
            d_cat = cat_meta[c_idx, 0]
            cand_scale = (d_cat * 3600.0) / d_img
            if expected_scale_arcsec is not None:
                if cand_scale < expected_scale_arcsec * 0.60 or cand_scale > expected_scale_arcsec * 1.40:
                    continue
            else:
                if cand_scale < 8.0 or cand_scale > 650.0:
                    continue
            s_bin = int(round(math.log(cand_scale) / 0.18))
            vmat = scale_votes.get(s_bin)
            if vmat is None:
                vmat = np.zeros((n_img_use, n_cat_use), dtype=np.int32)
                scale_votes[s_bin] = vmat
            cv0, cv1, cv2 = cat_verts[c_idx]
            vmat[iv0, cv0] += 1
            vmat[iv1, cv1] += 1
            vmat[iv2, cv2] += 1
            scale_pairs[s_bin].append((i_idx, c_idx))

    if not scale_pairs:
        return None

    # Rank scale bins by peak vertex votes, and evaluate top voted triangles from top bins
    top_bins = sorted(scale_votes.keys(), key=lambda b: int(np.max(scale_votes[b])), reverse=True)[:5]
    ranked: List[Tuple[int, int, int]] = []
    for s_bin in top_bins:
        vmat = scale_votes[s_bin]
        bin_ranked: List[Tuple[int, int, int]] = []
        for i_idx, c_idx in scale_pairs[s_bin]:
            iv0, iv1, iv2 = img_verts[i_idx]
            cv0, cv1, cv2 = cat_verts[c_idx]
            score = int(vmat[iv0, cv0] + vmat[iv1, cv1] + vmat[iv2, cv2])
            if score >= 3:
                bin_ranked.append((score, i_idx, c_idx))
        bin_ranked.sort(key=lambda x: x[0], reverse=True)
        ranked.extend(bin_ranked[:30])
    ranked.sort(key=lambda x: x[0], reverse=True)

    best_inliers = 0
    best_wcs: Optional[TanSipWcs] = None
    best_rms = 9999.0

    for _, i_idx, c_idx in ranked[:120]:
        iv0, iv1, iv2 = img_verts[i_idx]
        cv0, cv1, cv2 = cat_verts[c_idx]
        p_src = img_xy[[iv0, iv1, iv2]]
        q_dst = cat_xy[[cv0, cv1, cv2]]

        A_mat = np.column_stack([p_src - np.array([crpix_x, crpix_y]), np.ones(3)])
        if abs(np.linalg.det(A_mat)) < 1e-3:
            continue
        sol_xi = np.linalg.solve(A_mat, q_dst[:, 0])
        sol_eta = np.linalg.solve(A_mat, q_dst[:, 1])

        cd_cand = np.array([[sol_xi[0], sol_xi[1]], [sol_eta[0], sol_eta[1]]], dtype=np.float64)
        col1 = cd_cand[:, 0]
        col2 = cd_cand[:, 1]
        n1 = np.linalg.norm(col1)
        n2 = np.linalg.norm(col2)
        if n1 < 1e-6 or n2 < 1e-6:
            continue
        aspect = max(n1, n2) / min(n1, n2)
        cos_ang = abs(float(np.dot(col1, col2)) / (n1 * n2))
        if aspect > 1.15 or cos_ang > 0.15:
            continue

        # Keep hypothesis in the patch tangent plane (avoid meridian convergence error before refinement)
        offset_px = np.linalg.solve(cd_cand, np.array([sol_xi[2], sol_eta[2]], dtype=np.float64))
        wcs_cand = TanSipWcs(
            crval_ra=cone_ra,
            crval_dec=cone_dec,
            crpix_x=float(crpix_x - offset_px[0]),
            crpix_y=float(crpix_y - offset_px[1]),
            cd=cd_cand,
            image_width=img_w,
            image_height=img_h,
        )

        pred_x, pred_y = wcs_cand.world_to_pixel(all_cat_ra, all_cat_dec)
        in_bounds = (
            np.isfinite(pred_x)
            & (pred_x >= 0) & (pred_x < img_w)
            & (pred_y >= 0) & (pred_y < img_h)
        )
        if np.sum(in_bounds) < 5:
            continue

        cat_px = np.column_stack([pred_x[in_bounds], pred_y[in_bounds]])
        img_tree = cKDTree(img_xy)
        dists, _ = img_tree.query(cat_px, distance_upper_bound=22.0)
        matched = np.isfinite(dists)
        n_inliers = int(np.sum(matched))
        if n_inliers > best_inliers:
            best_inliers = n_inliers
            best_wcs = wcs_cand
            best_rms = float(np.sqrt(np.mean(dists[matched] ** 2))) * wcs_cand.pixel_scale_arcsec

        if best_inliers >= 16:
            break

    if best_wcs is None or best_inliers < 5:
        return None

    # Recenter CRVAL/CRPIX/CD to the exact optical image center (crpix_x, crpix_y) before LM refinement
    c_ra, c_dec = best_wcs.pixel_to_world(crpix_x, crpix_y)
    c_ra, c_dec = float(c_ra), float(c_dec)
    pts_x = np.array([crpix_x - 1.0, crpix_x + 1.0, crpix_x, crpix_x], dtype=np.float64)
    pts_y = np.array([crpix_y, crpix_y, crpix_y - 1.0, crpix_y + 1.0], dtype=np.float64)
    p_ra, p_dec = best_wcs.pixel_to_world(pts_x, pts_y)
    p_xi, p_eta = _gnomonic_project(p_ra, p_dec, c_ra, c_dec)
    cd_centered = np.array([
        [0.5 * (p_xi[1] - p_xi[0]), 0.5 * (p_xi[3] - p_xi[2])],
        [0.5 * (p_eta[1] - p_eta[0]), 0.5 * (p_eta[3] - p_eta[2])],
    ], dtype=np.float64)
    best_wcs = TanSipWcs(
        crval_ra=c_ra,
        crval_dec=c_dec,
        crpix_x=crpix_x,
        crpix_y=crpix_y,
        cd=cd_centered,
        image_width=img_w,
        image_height=img_h,
    )

    # Non-linear least squares refinement on TAN parameters (CRVAL + CD)
    cat_tree_px: Optional[cKDTree] = None
    for pass_tol in (20.0, 8.0, 4.5):
        px_pred, py_pred = best_wcs.world_to_pixel(all_cat_ra, all_cat_dec)
        valid = np.isfinite(px_pred) & (px_pred >= -20) & (px_pred < img_w + 20) & (py_pred >= -20) & (py_pred < img_h + 20)
        if np.sum(valid) < 5:
            break
        valid_cat_idx = np.where(valid)[0]
        cat_tree_px = cKDTree(np.column_stack([px_pred[valid], py_pred[valid]]))
        dists, nearest_cat = cat_tree_px.query(img_xy, distance_upper_bound=pass_tol)
        m_img = np.isfinite(dists)
        if np.sum(m_img) < 5:
            break

        obs_x = img_xy[m_img, 0]
        obs_y = img_xy[m_img, 1]
        matched_cat = valid_cat_idx[nearest_cat[m_img]]
        ref_ra = all_cat_ra[matched_cat]
        ref_dec = all_cat_dec[matched_cat]

        x0 = np.array([
            best_wcs.crval_ra,
            best_wcs.crval_dec,
            best_wcs.cd[0, 0],
            best_wcs.cd[0, 1],
            best_wcs.cd[1, 0],
            best_wcs.cd[1, 1],
        ], dtype=np.float64)

        def residuals(p: np.ndarray) -> np.ndarray:
            w = TanSipWcs(
                crval_ra=p[0] % 360.0,
                crval_dec=float(np.clip(p[1], -89.999, 89.999)),
                crpix_x=crpix_x,
                crpix_y=crpix_y,
                cd=np.array([[p[2], p[3]], [p[4], p[5]]]),
                image_width=img_w,
                image_height=img_h,
            )
            px, py = w.world_to_pixel(ref_ra, ref_dec)
            rx = np.where(np.isfinite(px), px - obs_x, 500.0)
            ry = np.where(np.isfinite(py), py - obs_y, 500.0)
            return np.concatenate([rx, ry])

        opt = least_squares(residuals, x0, method="lm", max_nfev=80)
        p = opt.x
        best_wcs = TanSipWcs(
            crval_ra=float(p[0] % 360.0),
            crval_dec=float(np.clip(p[1], -89.999, 89.999)),
            crpix_x=crpix_x,
            crpix_y=crpix_y,
            cd=np.array([[p[2], p[3]], [p[4], p[5]]]),
            image_width=img_w,
            image_height=img_h,
        )

    # Final match + optional 2nd-order SIP distortion fit
    px_pred, py_pred = best_wcs.world_to_pixel(all_cat_ra, all_cat_dec)
    valid = np.isfinite(px_pred) & (px_pred >= 0) & (px_pred < img_w) & (py_pred >= 0) & (py_pred < img_h)
    if np.sum(valid) < 5:
        return None
    valid_cat_idx = np.where(valid)[0]
    cat_tree_px = cKDTree(np.column_stack([px_pred[valid], py_pred[valid]]))
    dists, nearest_cat = cat_tree_px.query(img_xy, distance_upper_bound=5.0)
    m_img = np.isfinite(dists)
    n_final = int(np.sum(m_img))
    if n_final < 5:
        return None

    obs_x = img_xy[m_img, 0]
    obs_y = img_xy[m_img, 1]
    matched_cat = valid_cat_idx[nearest_cat[m_img]]
    ref_ra = all_cat_ra[matched_cat]
    ref_dec = all_cat_dec[matched_cat]

    best_wcs = fit_sip_distortion(best_wcs, obs_x, obs_y, ref_ra, ref_dec)
    px_sip, py_sip = best_wcs.world_to_pixel(ref_ra, ref_dec)
    err_px = np.hypot(px_sip - obs_x, py_sip - obs_y)
    err_px = err_px[np.isfinite(err_px)]
    if len(err_px) == 0:
        return None

    rms_px = float(np.sqrt(np.mean(err_px ** 2)))
    if rms_px > 2.8 or (n_final < 6 and rms_px > 1.5):
        return None

    rms_arcsec = rms_px * best_wcs.pixel_scale_arcsec
    return best_wcs, n_final, rms_arcsec


def _fibonacci_sky_patches(n_patches: int = 28) -> List[Tuple[float, float]]:
    """Generates quasi-uniform patches covering the entire celestial sphere."""
    golden = (1.0 + math.sqrt(5.0)) / 2.0
    patches: List[Tuple[float, float]] = []
    for i in range(n_patches):
        z = 1.0 - 2.0 * (i + 0.5) / n_patches
        dec = math.degrees(math.asin(max(-1.0, min(1.0, z))))
        ra = ((360.0 * i / golden) % 360.0)
        patches.append((ra, dec))
    return patches


def solve_plate(image_rgb: np.ndarray, telemetry: Optional[Dict[str, Any]] = None) -> SolveResult:
    """
    Solves astrometry for an RGB image:
      1. Guided search around telemetry Alt-Az->(RA,Dec) if telemetry is available.
      2. Blind fallback over visible hemisphere / all-sky Fibonacci patches if guided fails or telemetry absent.
    """
    h, w = image_rgb.shape[:2]
    stars = extract_stars(image_rgb, max_stars=85)
    n_det = len(stars)
    if n_det < 5:
        return SolveResult(
            success=False,
            solve_mode="FAILED",
            detected_stars=n_det,
            error_message=f"Poucas estrelas detectadas ({n_det} < 5) para plate solving.",
        )

    img_tris = _build_triangle_descriptors(stars[:, :2], max_pts=35, min_side=max(12.0, 0.015 * min(w, h)))
    if len(img_tris[0]) == 0:
        return SolveResult(
            success=False,
            solve_mode="FAILED",
            detected_stars=n_det,
            error_message="Não foi possível formar triângulos estelares válidos.",
        )

    est = estimate_pointing_and_scale(telemetry, w, h) if telemetry else None

    # --- Phase 1: Guided Search ---
    if est is not None:
        ra0 = est["ra_est_deg"]
        dec0 = est["dec_est_deg"]
        scale_est = est["arcsec_per_px"]
        half_fov = 0.5 * math.hypot(est["fov_h_deg"], est["fov_v_deg"])
        cone_r = min(70.0, max(30.0, half_fov + 25.0))

        solved = _solve_cone_patch(stars, img_tris, w, h, ra0, dec0, cone_r, scale_est)
        if solved is not None:
            wcs, n_inliers, rms = solved
            return SolveResult(
                success=True,
                solve_mode="GUIDED",
                wcs=wcs,
                matched_stars=n_inliers,
                detected_stars=n_det,
                rms_error_arcsec=rms,
                footprint=wcs.compute_footprint(),
            )

    # --- Phase 2: Blind Fallback ---
    scale_hint = est["arcsec_per_px"] if est else None
    patches = _fibonacci_sky_patches(42)

    # If we know observer latitude/time, prioritize visible hemisphere patches first
    if telemetry and telemetry.get("timestamp_utc") and telemetry.get("location"):
        try:
            lat = float(telemetry["location"]["latitude"])
            lon = float(telemetry["location"]["longitude"])
            alt_m = float(telemetry["location"].get("altitude_m", 0.0))
            zen_ra, zen_dec = altaz_to_radec(0.0, 90.0, telemetry["timestamp_utc"], lat, lon, alt_m)
            z_rad_ra, z_rad_dec = math.radians(zen_ra), math.radians(zen_dec)

            def ang_to_zenith(p: Tuple[float, float]) -> float:
                r, d = math.radians(p[0]), math.radians(p[1])
                c = math.sin(z_rad_dec) * math.sin(d) + math.cos(z_rad_dec) * math.cos(d) * math.cos(r - z_rad_ra)
                return math.acos(max(-1.0, min(1.0, c)))

            patches.sort(key=ang_to_zenith)
        except Exception:
            pass

    best_blind: Optional[Tuple[TanSipWcs, int, float]] = None
    for p_ra, p_dec in patches:
        solved = _solve_cone_patch(stars, img_tris, w, h, p_ra, p_dec, 42.0, scale_hint)
        if solved is not None:
            if best_blind is None or solved[1] > best_blind[1]:
                best_blind = solved
            if solved[1] >= 10 and solved[2] < 25.0:
                break

    if best_blind is not None:
        wcs, n_inliers, rms = best_blind
        return SolveResult(
            success=True,
            solve_mode="BLIND",
            wcs=wcs,
            matched_stars=n_inliers,
            detected_stars=n_det,
            rms_error_arcsec=rms,
            footprint=wcs.compute_footprint(),
        )

    return SolveResult(
        success=False,
        solve_mode="FAILED",
        detected_stars=n_det,
        error_message="Falha no plate solving guiado e cego: padrão estelar não encontrado no catálogo.",
    )
