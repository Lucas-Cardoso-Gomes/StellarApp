"""
Offline Hybrid Plate Solver (Guided via mobile telemetry + Blind All-Sky 5D Quad Hashing).
Extracts stars via multi-scale Difference-of-Gaussians + local MAD + foreground gradient filtering,
matches 5D rotation/scale-invariant 4-star asterisms against a cached BSC5/HYG sky-sphere index,
refines TAN WCS via Levenberg-Marquardt, and fits validated 3rd/2nd-order SIP optical distortion.
"""

from __future__ import annotations

from collections import defaultdict
from dataclasses import dataclass
import math
import sqlite3
import threading
from typing import Any, Dict, List, Optional, Tuple

import cv2
import numpy as np
from PIL import Image, ImageOps
from scipy.optimize import least_squares
from scipy.spatial import cKDTree
from scipy.stats import binom
import tifffile

import config
import hw_accel
from telemetry_to_radec import estimate_pointing_and_scale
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


_INDEX_LOCK = threading.Lock()
_CACHED_INDEX: Optional[Dict[str, Any]] = None


def _normalize_loaded_tiff(arr: np.ndarray) -> Tuple[np.ndarray, bool]:
    if arr.ndim == 2:
        arr = np.stack([arr, arr, arr], axis=-1)
    elif arr.ndim == 3 and arr.shape[-1] == 4:
        arr = arr[..., :3]
    if arr.dtype == np.uint16:
        return (arr.astype(np.float32) / 65535.0).clip(0.0, 1.0), True
    if arr.dtype == np.uint8:
        return (arr.astype(np.float32) / 255.0).clip(0.0, 1.0), False
    arr_f = arr.astype(np.float32)
    mx = float(np.nanmax(arr_f)) if arr_f.size else 1.0
    if mx > 1.0:
        arr_f = arr_f / mx
    return np.nan_to_num(arr_f, nan=0.0).clip(0.0, 1.0), True


def load_science_image_with_meta(path: str) -> Tuple[np.ndarray, bool]:
    """
    Loads 16-bit/float linear TIFF or 8-bit sRGB JPEG/PNG/WebP/TIFF into float32 RGB [0.0, 1.0].
    Falls back to OpenCV/Pillow for compressed TIFFs (LZW/Deflate/etc.) when imagecodecs is absent.
    Returns (image_rgb, is_linear).
    """
    lower = path.lower()
    if lower.endswith((".tif", ".tiff")):
        try:
            arr = tifffile.imread(path)
            return _normalize_loaded_tiff(arr)
        except Exception:
            buf = np.fromfile(path, dtype=np.uint8)
            cv_arr = cv2.imdecode(buf, cv2.IMREAD_UNCHANGED)
            if cv_arr is not None:
                if cv_arr.ndim == 3 and cv_arr.shape[-1] == 3:
                    cv_arr = cv2.cvtColor(cv_arr, cv2.COLOR_BGR2RGB)
                elif cv_arr.ndim == 3 and cv_arr.shape[-1] == 4:
                    cv_arr = cv2.cvtColor(cv_arr, cv2.COLOR_BGRA2RGB)
                return _normalize_loaded_tiff(cv_arr)

    with Image.open(path) as im:
        im = ImageOps.exif_transpose(im)
        rgb = im.convert("RGB")
        return np.asarray(rgb, dtype=np.float32) / 255.0, False


def load_science_image(path: str) -> np.ndarray:
    """Loads 16-bit TIFF or 8/16-bit PNG/JPEG/WebP into float32 RGB [0.0, 1.0]."""
    img, _ = load_science_image_with_meta(path)
    return img


def extract_stars(image_rgb: np.ndarray, max_stars: int = 260, grad_filter: bool = True) -> np.ndarray:
    """
    Returns array shape (N, 3): [x, y, flux] sorted descending by flux.
    Uses Difference-of-Gaussians + 8x8 local MAD thresholding + optional foreground gradient masking
    (OpenCL GPU front-end with automatic CPU fallback).
    """
    gpu_front = hw_accel.get_accelerator().compute_star_dog_and_grad(
        image_rgb, max_side=2048, grad_filter=grad_filter
    )
    if gpu_front is not None:
        dog, grad_mag, ds = gpu_front
        wh, ww = dog.shape
        if grad_mag is not None:
            med_grad = float(np.median(grad_mag))
            grad_lim = max(med_grad * 4.5, 0.03)
        else:
            grad_lim = 999.0
    else:
        gray = (
            0.2126 * image_rgb[..., 0]
            + 0.7152 * image_rgb[..., 1]
            + 0.0722 * image_rgb[..., 2]
        ).astype(np.float32)

        h, w = gray.shape
        ds = 1.0
        if max(h, w) > 2048:
            ds = 2048.0 / float(max(h, w))
            work = cv2.resize(gray, (int(round(w * ds)), int(round(h * ds))), interpolation=cv2.INTER_AREA)
        else:
            work = gray
        wh, ww = work.shape

        blur_s = cv2.GaussianBlur(work, (0, 0), 1.2)
        blur_b = cv2.GaussianBlur(work, (0, 0), 10.0)
        dog = blur_s - blur_b

        if grad_filter:
            smooth_grad = cv2.GaussianBlur(work, (0, 0), 6.0)
            gx = cv2.Sobel(smooth_grad, cv2.CV_32F, 1, 0, ksize=3)
            gy = cv2.Sobel(smooth_grad, cv2.CV_32F, 0, 1, ksize=3)
            grad_mag = cv2.GaussianBlur(np.hypot(gx, gy), (0, 0), 18.0)
            med_grad = float(np.median(grad_mag))
            grad_lim = max(med_grad * 4.5, 0.03)
        else:
            grad_mag = None
            grad_lim = 999.0

    grid_n = 8
    ch, cw = max(1, wh // grid_n), max(1, ww // grid_n)

    # Adapt floor thresholds cleanly for low-noise 16-bit synthetic/linear frames vs noisy JPEGs
    global_med = float(np.median(dog[::4, ::4]))
    global_mad = float(np.median(np.abs(dog[::4, ::4] - global_med)))
    low_noise = global_mad < 0.0025
    min_thresh = 0.001 if low_noise else 0.004
    min_peak = 0.0025 if low_noise else 0.008

    thresh_map = np.empty((wh, ww), dtype=np.float32)
    for r_i in range(grid_n):
        y0 = r_i * ch
        y1 = wh if r_i == grid_n - 1 else (r_i + 1) * ch
        for c_i in range(grid_n):
            x0 = c_i * cw
            x1 = ww if c_i == grid_n - 1 else (c_i + 1) * cw
            cell = dog[y0:y1, x0:x1]
            m = float(np.median(cell[::2, ::2]))
            mad = float(np.median(np.abs(cell[::2, ::2] - m)))
            sig = max(1.4826 * mad, 1e-5)
            thresh_map[y0:y1, x0:x1] = m + max(4.0 * sig, min_thresh)

    mask = (dog > thresh_map).astype(np.uint8)
    n_lbl, labels, stats, _ = cv2.connectedComponentsWithStats(mask, connectivity=8)

    cell_buckets: Dict[Tuple[int, int], List[Tuple[float, float, float]]] = defaultdict(list)
    for lbl in range(1, n_lbl):
        x0 = int(stats[lbl, cv2.CC_STAT_LEFT])
        y0 = int(stats[lbl, cv2.CC_STAT_TOP])
        bw = int(stats[lbl, cv2.CC_STAT_WIDTH])
        bh = int(stats[lbl, cv2.CC_STAT_HEIGHT])
        area = int(stats[lbl, cv2.CC_STAT_AREA])
        if area < 3 or area > 280:
            continue
        if x0 <= 2 or y0 <= 2 or x0 + bw >= ww - 2 or y0 + bh >= wh - 2:
            continue
        if max(bw, bh) / float(max(1, min(bw, bh))) > 3.2:
            continue

        cy_i = min(wh - 1, y0 + bh // 2)
        cx_i = min(ww - 1, x0 + bw // 2)
        if grad_mag is not None and grad_mag[cy_i, cx_i] > grad_lim:
            continue

        patch_lbl = labels[y0 : y0 + bh, x0 : x0 + bw]
        patch_dog = dog[y0 : y0 + bh, x0 : x0 + bw]
        ys_i, xs_i = np.where(patch_lbl == lbl)
        vals = np.maximum(0.0, patch_dog[ys_i, xs_i])
        flux = float(np.sum(vals))
        peak = float(np.max(vals))
        if flux <= 0.0 or peak < min_peak:
            continue
        if area > 40 and peak / max(flux / float(area), 1e-6) < 1.65:
            continue

        cx = (x0 + float(np.sum(xs_i * vals) / flux)) / ds
        cy = (y0 + float(np.sum(ys_i * vals) / flux)) / ds
        gx_cell = min(grid_n - 1, int(cx_i / cw))
        gy_cell = min(grid_n - 1, int(cy_i / ch))
        cell_buckets[(gx_cell, gy_cell)].append((cx, cy, flux))

    stars: List[Tuple[float, float, float]] = []
    for lst in cell_buckets.values():
        lst.sort(key=lambda t: t[2], reverse=True)
        stars.extend(lst[:8])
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
    return arr[mask][:limit]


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


def _radec_to_vec(ra_deg: np.ndarray, dec_deg: np.ndarray) -> np.ndarray:
    ra = np.deg2rad(ra_deg)
    dec = np.deg2rad(dec_deg)
    cd = np.cos(dec)
    return np.column_stack([cd * np.cos(ra), cd * np.sin(ra), np.sin(dec)])


def _select_distributed_stars(cat_vecs: np.ndarray, max_per_cell: int, n_cells: int) -> np.ndarray:
    """Selects brightest stars uniformly distributed across Fibonacci sphere cells."""
    golden = (1.0 + math.sqrt(5.0)) / 2.0
    centers = []
    for i in range(n_cells):
        z = 1.0 - 2.0 * (i + 0.5) / n_cells
        dec = math.asin(max(-1.0, min(1.0, z)))
        ra = (2.0 * math.pi * i / golden) % (2.0 * math.pi)
        centers.append([math.cos(dec) * math.cos(ra), math.cos(dec) * math.sin(ra), math.sin(dec)])
    _, cell_ids = cKDTree(np.array(centers)).query(cat_vecs)
    counts: Dict[int, int] = defaultdict(int)
    chosen: List[int] = []
    for idx, cid in enumerate(cell_ids):
        cid_i = int(cid)
        if counts[cid_i] < max_per_cell:
            counts[cid_i] += 1
            chosen.append(idx)
    return np.array(chosen, dtype=np.int32)


def _quad_descriptor_3d(v4: np.ndarray) -> Optional[Tuple[np.ndarray, float]]:
    dots = np.clip(v4 @ v4.T, -1.0, 1.0)
    angs = np.arccos(dots)
    e = np.array([angs[0, 1], angs[0, 2], angs[0, 3], angs[1, 2], angs[1, 3], angs[2, 3]], dtype=np.float64)
    e.sort()
    if e[5] < 1e-6 or e[0] < 0.08 * e[5]:
        return None
    return (e[:5] / e[5]).astype(np.float32), float(np.rad2deg(e[5]))


def _build_sky_quad_index(cat_vecs: np.ndarray) -> Tuple[np.ndarray, np.ndarray, np.ndarray]:
    feats: List[np.ndarray] = []
    quads: List[Tuple[int, int, int, int]] = []
    diams: List[float] = []
    seen: set[Tuple[int, int, int, int]] = set()

    bands = [
        (32, 9, 10.0, 58.0, 10),
        (100, 9, 5.0, 30.0, 10),
        (260, 8, 2.0, 16.0, 9),
    ]
    n_total = len(cat_vecs)
    for n_cells, mpc, dmin, dmax, kn in bands:
        sel = _select_distributed_stars(cat_vecs, mpc, n_cells) if n_total > 400 else np.arange(n_total, dtype=np.int32)
        if len(sel) < 4:
            continue
        sub_v = cat_vecs[sel]
        st = cKDTree(sub_v)
        max_chord = 2.0 * math.sin(math.radians(dmax * 0.5))
        for i in range(len(sel)):
            dists, nbs = st.query(sub_v[i], k=min(kn, len(sel)), distance_upper_bound=max_chord)
            valid_nbs = [int(n) for d, n in zip(np.atleast_1d(dists), np.atleast_1d(nbs)) if np.isfinite(d) and int(n) != i]
            m = min(len(valid_nbs), 7)
            if m < 3:
                continue
            for a in range(m):
                for b in range(a + 1, m):
                    for c in range(b + 1, m):
                        q = tuple(sorted((int(sel[i]), int(sel[valid_nbs[a]]), int(sel[valid_nbs[b]]), int(sel[valid_nbs[c]]))))
                        if q in seen:
                            continue
                        seen.add(q)
                        res = _quad_descriptor_3d(cat_vecs[list(q)])
                        if res is None:
                            continue
                        f5, diam = res
                        if diam < dmin or diam > dmax:
                            continue
                        feats.append(f5)
                        quads.append(q)
                        diams.append(diam)

    if not feats:
        return np.zeros((0, 5), dtype=np.float32), np.zeros((0, 4), dtype=np.int32), np.zeros((0,), dtype=np.float32)
    return (
        np.array(feats, dtype=np.float32),
        np.array(quads, dtype=np.int32),
        np.array(diams, dtype=np.float32),
    )


def _get_sky_index() -> Dict[str, Any]:
    """Loads or builds the all-sky star catalog & 5D quad index with disk + memory caching."""
    global _CACHED_INDEX
    db_path = config.STAR_CATALOG_DB
    db_mtime = db_path.stat().st_mtime if db_path.exists() else 0.0

    with _INDEX_LOCK:
        if _CACHED_INDEX is not None and _CACHED_INDEX.get("db_mtime") == db_mtime:
            return _CACHED_INDEX

        conn = sqlite3.connect(str(db_path))
        cur = conn.cursor()
        cur.execute("SELECT ra_deg, dec_deg, vmag FROM stars ORDER BY vmag ASC")
        rows = cur.fetchall()
        conn.close()

        cat_arr = np.array(rows, dtype=np.float64) if rows else np.zeros((0, 3), dtype=np.float64)
        cat_count = len(cat_arr)
        cat_vecs = _radec_to_vec(cat_arr[:, 0], cat_arr[:, 1]) if cat_count else np.zeros((0, 3), dtype=np.float64)
        cat_vec_tree = cKDTree(cat_vecs) if cat_count else None

        q_feats = q_ids = q_diams = None
        cache_path = config.QUAD_INDEX_PATH
        if cache_path.exists():
            try:
                with np.load(cache_path) as data:
                    if int(data["cat_count"]) == cat_count:
                        q_feats = data["q_feats"].astype(np.float32)
                        q_ids = data["q_ids"].astype(np.int32)
                        q_diams = data["q_diams"].astype(np.float32)
            except Exception:
                q_feats = None

        if q_feats is None:
            q_feats, q_ids, q_diams = _build_sky_quad_index(cat_vecs)
            if cat_count > 0:
                try:
                    np.savez(cache_path, cat_count=cat_count, q_feats=q_feats, q_ids=q_ids, q_diams=q_diams)
                except Exception:
                    pass

        q_centers = np.mean(cat_vecs[q_ids], axis=1) if len(q_ids) else np.zeros((0, 3), dtype=np.float64)
        if len(q_centers):
            norms = np.linalg.norm(q_centers, axis=1, keepdims=True)
            q_centers = q_centers / np.maximum(norms, 1e-8)

        _CACHED_INDEX = {
            "db_mtime": db_mtime,
            "cat_arr": cat_arr,
            "cat_vecs": cat_vecs,
            "cat_vec_tree": cat_vec_tree,
            "q_feats": q_feats,
            "q_ids": q_ids,
            "q_diams": q_diams,
            "q_centers": q_centers,
            "q_tree": cKDTree(q_feats) if len(q_feats) else None,
        }
        return _CACHED_INDEX


def _quad_orientations(pts: np.ndarray) -> List[List[int]]:
    """Returns the 4 canonical vertex orderings anchored by the longest pair."""
    dmat = np.linalg.norm(pts[:, None, :] - pts[None, :, :], axis=-1)
    i_max, j_max = np.unravel_index(np.argmax(dmat), (4, 4))
    others = [k for k in range(4) if k != i_max and k != j_max]
    o1, o2 = others[0], others[1]
    return [
        [int(i_max), int(j_max), o1, o2],
        [int(i_max), int(j_max), o2, o1],
        [int(j_max), int(i_max), o1, o2],
        [int(j_max), int(i_max), o2, o1],
    ]


def _build_image_quads(stars: np.ndarray, img_w: int, img_h: int) -> List[Tuple[int, Tuple[int, int, int, int], np.ndarray, float]]:
    img_xy = stars[:, :2]
    img_quads: List[Tuple[int, Tuple[int, int, int, int], np.ndarray, float]] = []
    seen_iq: set[Tuple[int, int, int, int]] = set()
    min_side = max(12.0, 0.020 * min(img_w, img_h))

    for n_tier, k_nb in ((20, 11), (48, 9), (90, 8)):
        n_t = min(len(stars), n_tier)
        if n_t < 4:
            continue
        pts_t = img_xy[:n_t]
        st = cKDTree(pts_t)
        for i in range(n_t):
            _, nbs = st.query(pts_t[i], k=min(k_nb, n_t))
            nb_list = [int(n) for n in np.atleast_1d(nbs) if int(n) != i][:7]
            m = len(nb_list)
            for a in range(m):
                for b in range(a + 1, m):
                    for c in range(b + 1, m):
                        q = tuple(sorted((i, nb_list[a], nb_list[b], nb_list[c])))
                        if q in seen_iq:
                            continue
                        seen_iq.add(q)
                        p4 = img_xy[list(q)]
                        dm = np.linalg.norm(p4[:, None, :] - p4[None, :, :], axis=-1)
                        e = np.sort([dm[0, 1], dm[0, 2], dm[0, 3], dm[1, 2], dm[1, 3], dm[2, 3]])
                        if e[5] < 1e-6 or e[0] < max(min_side, 0.08 * e[5]):
                            continue
                        f5 = (e[:5] / e[5]).astype(np.float32)
                        img_quads.append((sum(q), q, f5, float(e[5])))

    img_quads.sort(key=lambda x: x[0])
    return img_quads[:5500]


def _solve_with_quads(
    stars: np.ndarray,
    img_w: int,
    img_h: int,
    sky: Dict[str, Any],
    cone_center_vec: Optional[np.ndarray] = None,
    cone_cos_min: float = -1.0,
    scale_hint_arcsec: Optional[float] = None,
) -> Optional[Tuple[TanSipWcs, int, float]]:
    q_tree = sky["q_tree"]
    if q_tree is None or sky["cat_vec_tree"] is None:
        return None

    img_quads = _build_image_quads(stars, img_w, img_h)
    if not img_quads:
        return None

    cat_arr = sky["cat_arr"]
    cat_vecs = sky["cat_vecs"]
    cat_vec_tree = sky["cat_vec_tree"]
    q_ids = sky["q_ids"]
    q_diams = sky["q_diams"]
    q_centers = sky["q_centers"]

    img_xy = stars[:, :2]
    img_tree = cKDTree(img_xy)
    crpix_x, crpix_y = img_w * 0.5, img_h * 0.5
    max_dim = float(max(img_w, img_h))
    res_scale = max(1.0, max_dim / 1280.0)

    feats_arr = np.array([x[2] for x in img_quads], dtype=np.float32)
    all_cands = q_tree.query_ball_point(feats_arr, r=0.019)

    best_verified: Optional[Tuple[float, TanSipWcs, int, float]] = None

    for idx_q, cands in enumerate(all_cands):
        if not cands:
            continue
        _, q_img, _, d_img_px = img_quads[idx_q]

        filtered_cands: List[int] = []
        for cid in cands:
            if cone_center_vec is not None:
                if float(np.dot(q_centers[cid], cone_center_vec)) < cone_cos_min:
                    continue
            if scale_hint_arcsec is not None:
                cand_scale = (float(q_diams[cid]) * 3600.0) / d_img_px
                if cand_scale < scale_hint_arcsec * 0.55 or cand_scale > scale_hint_arcsec * 1.45:
                    continue
            filtered_cands.append(int(cid))
            if len(filtered_cands) >= 8:
                break

        if not filtered_cands:
            continue

        p4 = img_xy[list(q_img)]
        p4_ord0 = p4[_quad_orientations(p4)[0]]
        A = np.column_stack([p4_ord0 - np.array([crpix_x, crpix_y]), np.ones(4)])
        A_pinv = np.linalg.pinv(A)

        for cid in filtered_cands:
            c4_ids = q_ids[cid]
            v4 = cat_vecs[c4_ids]
            mean_v = np.mean(v4, axis=0)
            mean_v /= max(float(np.linalg.norm(mean_v)), 1e-8)
            c_dec = math.degrees(math.asin(max(-1.0, min(1.0, float(mean_v[2])))))
            c_ra = math.degrees(math.atan2(float(mean_v[1]), float(mean_v[0]))) % 360.0
            xi, eta = _gnomonic_project(cat_arr[c4_ids, 0], cat_arr[c4_ids, 1], c_ra, c_dec)
            q4 = np.column_stack([xi, eta])

            matched_wc: Optional[TanSipWcs] = None
            for perm in _quad_orientations(q4):
                q4_o = q4[perm]
                sol_xi = A_pinv @ q4_o[:, 0]
                sol_eta = A_pinv @ q4_o[:, 1]
                cd = np.array([[sol_xi[0], sol_xi[1]], [sol_eta[0], sol_eta[1]]], dtype=np.float64)
                n1 = float(np.linalg.norm(cd[:, 0]))
                n2 = float(np.linalg.norm(cd[:, 1]))
                if n1 < 1e-6 or n2 < 1e-6:
                    continue
                if max(n1, n2) / min(n1, n2) > 1.15 or abs(float(np.dot(cd[:, 0], cd[:, 1])) / (n1 * n2)) > 0.15:
                    continue
                err4 = np.hypot(A @ sol_xi - q4_o[:, 0], A @ sol_eta - q4_o[:, 1]) / max(n1, n2)
                if float(np.max(err4)) > 10.0 * res_scale:
                    continue
                off = np.linalg.solve(cd, np.array([sol_xi[2], sol_eta[2]]))
                wc = TanSipWcs(c_ra, c_dec, float(crpix_x - off[0]), float(crpix_y - off[1]), cd, img_w, img_h)
                fov_h, fov_v = wc.fov_deg
                if 3.0 <= fov_h <= 145.0 and 3.0 <= fov_v <= 145.0:
                    matched_wc = wc
                    break

            if matched_wc is None:
                continue

            wc = matched_wc
            fov_h, fov_v = wc.fov_deg
            rc_ra, rc_dec = wc.pixel_to_world(crpix_x, crpix_y)
            rc_ra_f, rc_dec_f = float(rc_ra), float(rc_dec)
            rc_vec = _radec_to_vec(np.array([rc_ra_f]), np.array([rc_dec_f]))[0]
            rad_deg = min(82.0, 0.55 * math.hypot(fov_h, fov_v) + 4.0)
            chord = 2.0 * math.sin(math.radians(rad_deg * 0.5))
            near_idx = cat_vec_tree.query_ball_point(rc_vec, r=chord)
            if len(near_idx) < 6:
                continue
            near_idx.sort()
            near_fast = near_idx[:140]
            px, py = wc.world_to_pixel(cat_arr[near_fast, 0], cat_arr[near_fast, 1])
            ib = np.isfinite(px) & (px >= 0) & (px < img_w) & (py >= 0) & (py < img_h)
            n_cat_in = int(np.sum(ib))
            if n_cat_in < 6:
                continue

            ver_tol = 18.0 * res_scale
            dists, _ = img_tree.query(np.column_stack([px[ib], py[ib]]), distance_upper_bound=ver_tol)
            n_in = int(np.sum(np.isfinite(dists)))
            min_fast = 6 if n_cat_in < 20 else 8
            p_hit = min(0.5, len(img_xy) * math.pi * (ver_tol ** 2) / float(img_w * img_h))
            p_false = float(binom.sf(n_in - 1, n_cat_in, p_hit))
            if p_false > 1e-4 or n_in < min_fast:
                continue

            # Recenter WCS to exact optical center (crpix_x, crpix_y)
            pts_x = np.array([crpix_x - 1.0, crpix_x + 1.0, crpix_x, crpix_x], dtype=np.float64)
            pts_y = np.array([crpix_y, crpix_y, crpix_y - 1.0, crpix_y + 1.0], dtype=np.float64)
            p_ra, p_dec = wc.pixel_to_world(pts_x, pts_y)
            p_xi, p_eta = _gnomonic_project(p_ra, p_dec, rc_ra_f, rc_dec_f)
            cd_c = np.array([
                [0.5 * (p_xi[1] - p_xi[0]), 0.5 * (p_xi[3] - p_xi[2])],
                [0.5 * (p_eta[1] - p_eta[0]), 0.5 * (p_eta[3] - p_eta[2])],
            ], dtype=np.float64)
            best_wcs = TanSipWcs(rc_ra_f, rc_dec_f, crpix_x, crpix_y, cd_c, img_w, img_h)

            near_all = near_idx[:450]
            r_ra_all, r_dec_all = cat_arr[near_all, 0], cat_arr[near_all, 1]
            for ptol in (28.0 * res_scale, 14.0 * res_scale, 7.0 * res_scale):
                pxp, pyp = best_wcs.world_to_pixel(r_ra_all, r_dec_all)
                v = np.isfinite(pxp) & (pxp >= -20) & (pxp < img_w + 20) & (pyp >= -20) & (pyp < img_h + 20)
                if np.sum(v) < 6:
                    break
                v_i = np.where(v)[0]
                ct = cKDTree(np.column_stack([pxp[v], pyp[v]]))
                ds_, nc_ = ct.query(img_xy, distance_upper_bound=ptol)
                mi = np.isfinite(ds_)
                if np.sum(mi) < 6:
                    break
                ox, oy = img_xy[mi, 0], img_xy[mi, 1]
                mc = v_i[nc_[mi]]
                rra, rdec = r_ra_all[mc], r_dec_all[mc]
                x0 = np.array([
                    best_wcs.crval_ra, best_wcs.crval_dec,
                    best_wcs.cd[0, 0], best_wcs.cd[0, 1],
                    best_wcs.cd[1, 0], best_wcs.cd[1, 1],
                ], dtype=np.float64)

                def resid(p: np.ndarray) -> np.ndarray:
                    w_ = TanSipWcs(
                        float(p[0] % 360.0),
                        float(np.clip(p[1], -89.999, 89.999)),
                        crpix_x, crpix_y,
                        np.array([[p[2], p[3]], [p[4], p[5]]], dtype=np.float64),
                        img_w, img_h,
                    )
                    px_, py_ = w_.world_to_pixel(rra, rdec)
                    return np.concatenate([
                        np.where(np.isfinite(px_), px_ - ox, 500.0),
                        np.where(np.isfinite(py_), py_ - oy, 500.0),
                    ])

                opt = least_squares(resid, x0, method="lm", max_nfev=60)
                p = opt.x
                best_wcs = TanSipWcs(
                    float(p[0] % 360.0),
                    float(np.clip(p[1], -89.999, 89.999)),
                    crpix_x, crpix_y,
                    np.array([[p[2], p[3]], [p[4], p[5]]], dtype=np.float64),
                    img_w, img_h,
                )

            # Final 1-to-1 match + validated 3rd/2nd-order SIP distortion fit
            pxp, pyp = best_wcs.world_to_pixel(r_ra_all, r_dec_all)
            v = np.isfinite(pxp) & (pxp >= 0) & (pxp < img_w) & (pyp >= 0) & (pyp < img_h)
            n_cat_fin = int(np.sum(v))
            if n_cat_fin < 6:
                continue
            v_i = np.where(v)[0]
            ct = cKDTree(np.column_stack([pxp[v], pyp[v]]))
            fin_tol = 10.0 * res_scale
            ds_, nc_ = ct.query(img_xy, distance_upper_bound=fin_tol)
            mi = np.isfinite(ds_)

            best_for_cat: Dict[int, Tuple[float, int]] = {}
            for ii in np.where(mi)[0]:
                ci = int(v_i[nc_[ii]])
                if ci not in best_for_cat or float(ds_[ii]) < best_for_cat[ci][0]:
                    best_for_cat[ci] = (float(ds_[ii]), int(ii))

            min_fin = 6 if n_cat_fin < 20 else 8
            if len(best_for_cat) < min_fin:
                continue

            cis = np.array(list(best_for_cat.keys()), dtype=np.int32)
            iis = np.array([best_for_cat[int(k)][1] for k in cis], dtype=np.int32)
            ox, oy = img_xy[iis, 0], img_xy[iis, 1]
            rra, rdec = r_ra_all[cis], r_dec_all[cis]

            sip_wcs = fit_sip_distortion(best_wcs, ox, oy, rra, rdec)
            px_sip, py_sip = sip_wcs.world_to_pixel(rra, rdec)
            err_px = np.hypot(px_sip - ox, py_sip - oy)
            finite_err = np.isfinite(err_px)
            if int(np.sum(finite_err)) < min_fin:
                continue
            err_px = err_px[finite_err]

            med_err = float(np.median(err_px))
            clean = err_px <= max(2.5 * med_err, 0.35 * res_scale)
            if int(np.sum(clean)) >= min_fin:
                err_clean = err_px[clean]
            else:
                err_clean = err_px
            n_clean = len(err_clean)
            rms_px = float(np.sqrt(np.mean(err_clean ** 2)))
            rms_arcsec = rms_px * sip_wcs.pixel_scale_arcsec

            p_hit_fin = min(0.5, len(img_xy) * math.pi * (max(rms_px * 2.5, 2.0) ** 2) / float(img_w * img_h))
            log_pf = float(binom.logsf(n_clean - 1, n_cat_fin, p_hit_fin))

            if log_pf < -30.0 and rms_px < 2.2 * res_scale:
                return sip_wcs, n_clean, rms_arcsec
            if log_pf < -14.0 and rms_px < 2.5 * res_scale:
                if best_verified is None or log_pf < best_verified[0]:
                    best_verified = (log_pf, sip_wcs, n_clean, rms_arcsec)

    if best_verified is not None:
        return best_verified[1], best_verified[2], best_verified[3]
    return None


def solve_plate(image_rgb: np.ndarray, telemetry: Optional[Dict[str, Any]] = None) -> SolveResult:
    """
    Solves astrometry for an RGB image:
      1. Guided search around telemetry Alt-Az->(RA,Dec) if telemetry is available.
      2. All-sky 5D quad blind fallback (automatically retrying without gradient mask if needed).
    """
    h, w = image_rgb.shape[:2]
    sky = _get_sky_index()
    est = estimate_pointing_and_scale(telemetry, w, h) if telemetry else None

    last_n_det = 0
    for grad_filter in (True, False):
        stars = extract_stars(image_rgb, max_stars=260, grad_filter=grad_filter)
        n_det = len(stars)
        if grad_filter:
            last_n_det = n_det
        if n_det < 6:
            continue

        # --- Phase 1: Guided Search ---
        if est is not None:
            ra0 = est["ra_est_deg"]
            dec0 = est["dec_est_deg"]
            scale_est = est["arcsec_per_px"]
            half_fov = 0.5 * math.hypot(est["fov_h_deg"], est["fov_v_deg"])
            cone_r = min(85.0, max(35.0, half_fov + 25.0))
            cone_vec = _radec_to_vec(np.array([ra0]), np.array([dec0]))[0]
            cone_cos = math.cos(math.radians(cone_r + 15.0))

            solved = _solve_with_quads(
                stars, w, h, sky,
                cone_center_vec=cone_vec,
                cone_cos_min=cone_cos,
                scale_hint_arcsec=scale_est,
            )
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

        # --- Phase 2: Blind All-Sky 5D Quad Fallback ---
        solved = _solve_with_quads(stars, w, h, sky)
        if solved is not None:
            wcs, n_inliers, rms = solved
            return SolveResult(
                success=True,
                solve_mode="BLIND",
                wcs=wcs,
                matched_stars=n_inliers,
                detected_stars=n_det,
                rms_error_arcsec=rms,
                footprint=wcs.compute_footprint(),
            )

    if last_n_det < 6:
        return SolveResult(
            success=False,
            solve_mode="FAILED",
            detected_stars=last_n_det,
            error_message=f"Poucas estrelas detectadas ({last_n_det} < 6) para plate solving.",
        )

    return SolveResult(
        success=False,
        solve_mode="FAILED",
        detected_stars=last_n_det,
        error_message="Falha no plate solving guiado e cego: padrão estelar não encontrado no catálogo.",
    )
