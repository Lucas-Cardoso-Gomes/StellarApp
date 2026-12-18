"""
Planetary & Lunar Disk Detection, Feature Registration (AKAZE/ORB + RANSAC),
and Orthographic-to-Equirectangular UV Reprojection.
"""

from __future__ import annotations

from dataclasses import dataclass
import math
from pathlib import Path
from typing import Any, Dict, Optional, Tuple

import cv2
import numpy as np
from PIL import Image

import config
import planetary_ephemeris as ephem

try:
    import tifffile  # type: ignore
    HAS_TIFFFILE = True
except Exception:
    tifffile = None  # type: ignore
    HAS_TIFFFILE = False


@dataclass
class DiskDetectionResult:
    cx: float
    cy: float
    radius_px: float
    confidence: float
    method: str


@dataclass
class PlanetaryReprojectionResult:
    body_id: str
    equirect_rgb: np.ndarray        # (H, W, 3) float32 in [0, 1]
    valid_mask: np.ndarray          # (H, W) bool
    solar_elev_deg: np.ndarray      # (H, W) float32
    observer_cos: np.ndarray        # (H, W) float32
    disk: DiskDetectionResult
    refined_rotation_deg: float
    matched_features: int
    ephemeris: ephem.PlanetaryEphemeris


def _load_fits_basic(path: Path) -> np.ndarray:
    """Minimal offline FITS image reader fallback when astropy.io.fits is unavailable."""
    try:
        from astropy.io import fits  # type: ignore
        with fits.open(str(path)) as hdul:
            for hdu in hdul:
                if hdu.data is not None and hdu.data.ndim >= 2:
                    data = np.asarray(hdu.data, dtype=np.float32)
                    break
            else:
                raise ValueError("Nenhuma imagem encontrada no arquivo FITS.")
    except ImportError:
        raw = path.read_bytes()
        header_end = 0
        cards: Dict[str, str] = {}
        for off in range(0, len(raw), 2880):
            block = raw[off:off + 2880].decode("ascii", errors="ignore")
            for i in range(0, len(block), 80):
                card = block[i:i + 80]
                key = card[:8].strip()
                if key == "END":
                    header_end = off + 2880
                    break
                if "=" in card:
                    val = card.split("=", 1)[1].split("/", 1)[0].strip()
                    cards[key] = val
            if header_end:
                break
        if not header_end:
            raise ValueError("Cabeçalho FITS inválido.")
        bitpix = int(cards.get("BITPIX", "16"))
        naxis = int(cards.get("NAXIS", "2"))
        naxis1 = int(cards.get("NAXIS1", "0"))
        naxis2 = int(cards.get("NAXIS2", "0"))
        naxis3 = int(cards.get("NAXIS3", "1")) if naxis >= 3 else 1
        dtype_map = {8: ">u1", 16: ">i2", 32: ">i4", -32: ">f4", -64: ">f8"}
        if bitpix not in dtype_map or naxis1 <= 0 or naxis2 <= 0:
            raise ValueError(f"Formato FITS não suportado (BITPIX={bitpix}, {naxis1}x{naxis2}).")
        dt = np.dtype(dtype_map[bitpix])
        count = naxis1 * naxis2 * naxis3
        arr = np.frombuffer(raw, dtype=dt, count=count, offset=header_end)
        bzero = float(cards.get("BZERO", "0"))
        bscale = float(cards.get("BSCALE", "1"))
        data = arr.astype(np.float32) * bscale + bzero
        if naxis3 == 3:
            data = data.reshape((3, naxis2, naxis1)).transpose(1, 2, 0)
        else:
            data = data.reshape((naxis2, naxis1))

    if data.ndim == 3 and data.shape[0] == 3 and data.shape[2] != 3:
        data = np.transpose(data, (1, 2, 0))
    if data.ndim == 2:
        data = np.stack([data, data, data], axis=-1)
    elif data.shape[2] > 3:
        data = data[..., :3]
    lo = float(np.percentile(data, 0.5))
    hi = float(np.percentile(data, 99.8))
    if hi <= lo:
        hi = lo + 1.0
    return np.clip((data - lo) / (hi - lo), 0.0, 1.0).astype(np.float32)


def load_planetary_image(path: Path) -> np.ndarray:
    """Loads TIFF, PNG, JPEG, WebP, or FITS planetary capture as RGB float32 in [0, 1]."""
    ext = path.suffix.lower()
    if ext in (".fit", ".fits", ".fts"):
        return _load_fits_basic(path)

    if ext in (".tif", ".tiff") and HAS_TIFFFILE and tifffile is not None:
        arr = tifffile.imread(str(path))
        if arr.ndim == 2:
            arr = np.stack([arr, arr, arr], axis=-1)
        elif arr.ndim == 3 and arr.shape[0] in (3, 4) and arr.shape[2] not in (3, 4):
            arr = np.transpose(arr, (1, 2, 0))
        if arr.shape[-1] > 3:
            arr = arr[..., :3]
        if arr.dtype == np.uint8:
            return arr.astype(np.float32) / 255.0
        if arr.dtype == np.uint16:
            return arr.astype(np.float32) / 65535.0
        arr_f = arr.astype(np.float32)
        mx = float(np.max(arr_f)) if arr_f.size else 1.0
        return np.clip(arr_f / (mx if mx > 1.0 else 1.0), 0.0, 1.0)

    with Image.open(path) as im:
        rgb = im.convert("RGB")
        return np.asarray(rgb, dtype=np.float32) / 255.0


def _fit_circle_kasa(pts: np.ndarray) -> Optional[Tuple[float, float, float]]:
    """Algebraic least-squares circle fit (Kåsa method) for Nx2 points."""
    if pts.shape[0] < 3:
        return None
    x = pts[:, 0].astype(np.float64)
    y = pts[:, 1].astype(np.float64)
    A = np.column_stack([2.0 * x, 2.0 * y, np.ones_like(x)])
    b = x * x + y * y
    try:
        sol, _, _, _ = np.linalg.lstsq(A, b, rcond=None)
    except np.linalg.LinAlgError:
        return None
    cx, cy, c = float(sol[0]), float(sol[1]), float(sol[2])
    r2 = c + cx * cx + cy * cy
    if r2 <= 4.0 or not math.isfinite(r2):
        return None
    return cx, cy, math.sqrt(r2)


def _ransac_circle_fit(
    pts: np.ndarray,
    img_w: int,
    img_h: int,
    n_iter: int = 320,
    seed: int = 42,
) -> Optional[Tuple[float, float, float, int]]:
    """
    RANSAC circle fit tailored for illuminated planetary/lunar limbs.
    Naturally ignores straight/curved terminator points and locks onto the true circular limb!
    """
    n = pts.shape[0]
    if n < 12:
        res = _fit_circle_kasa(pts)
        return (res[0], res[1], res[2], n) if res else None

    rng = np.random.default_rng(seed)
    min_r = max(12.0, min(img_w, img_h) * 0.03)
    max_r = max(img_w, img_h) * 0.85
    inlier_tol = max(2.0, min(img_w, img_h) * 0.008)

    best_inliers = -1
    best_mask: Optional[np.ndarray] = None
    best_circle: Optional[Tuple[float, float, float]] = None

    x_all = pts[:, 0].astype(np.float64)
    y_all = pts[:, 1].astype(np.float64)

    for _ in range(n_iter):
        idx = rng.choice(n, size=3, replace=False)
        p1, p2, p3 = pts[idx[0]], pts[idx[1]], pts[idx[2]]
        # Circumcircle from 3 points
        ax, ay = float(p1[0]), float(p1[1])
        bx, by = float(p2[0]), float(p2[1])
        cx_, cy_ = float(p3[0]), float(p3[1])
        d = 2.0 * (ax * (by - cy_) + bx * (cy_ - ay) + cx_ * (ay - by))
        if abs(d) < 1e-3:
            continue
        a2 = ax * ax + ay * ay
        b2 = bx * bx + by * by
        c2 = cx_ * cx_ + cy_ * cy_
        ux = (a2 * (by - cy_) + b2 * (cy_ - ay) + c2 * (ay - by)) / d
        uy = (a2 * (cx_ - bx) + b2 * (ax - cx_) + c2 * (bx - ax)) / d
        r = math.hypot(ax - ux, ay - uy)
        if r < min_r or r > max_r:
            continue
        if ux < -0.5 * img_w or ux > 1.5 * img_w or uy < -0.5 * img_h or uy > 1.5 * img_h:
            continue

        dists = np.abs(np.hypot(x_all - ux, y_all - uy) - r)
        mask = dists <= inlier_tol
        cnt = int(np.sum(mask))
        if cnt > best_inliers:
            best_inliers = cnt
            best_mask = mask
            best_circle = (ux, uy, r)

    if best_circle is None or best_mask is None or best_inliers < 6:
        return None

    refined = _fit_circle_kasa(pts[best_mask])
    if refined is not None:
        return refined[0], refined[1], refined[2], best_inliers
    return best_circle[0], best_circle[1], best_circle[2], best_inliers


def detect_planetary_disk(image_rgb: np.ndarray) -> DiskDetectionResult:
    """
    Detects the illuminated lunar/planetary disk center (cx, cy) and apparent radius (px)
    using robust sky-background thresholding, contour extraction, and RANSAC limb circle fitting.
    """
    h, w = image_rgb.shape[:2]
    gray = (0.2126 * image_rgb[..., 0] + 0.7152 * image_rgb[..., 1] + 0.0722 * image_rgb[..., 2]).astype(np.float32)

    # Downsample for fast, noise-resistant detection on large frames
    max_side = max(h, w)
    scale = 1.0
    if max_side > 1200:
        scale = 1200.0 / float(max_side)
        gray_s = cv2.resize(gray, (max(16, int(round(w * scale))), max(16, int(round(h * scale)))), interpolation=cv2.INTER_AREA)
    else:
        gray_s = gray

    sh, sw = gray_s.shape
    blur = cv2.GaussianBlur(gray_s, (5, 5), 1.2)
    u8 = np.clip(blur * 255.0, 0, 255).astype(np.uint8)

    # Estimate sky floor from border pixels
    border = np.concatenate([blur[0, :], blur[-1, :], blur[:, 0], blur[:, -1]])
    sky_med = float(np.median(border))
    sky_mad = float(np.median(np.abs(border - sky_med)))
    sigma = max(1.4826 * sky_mad, 0.004)

    otsu_val, _ = cv2.threshold(u8, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)
    thr_float = max(sky_med + 5.0 * sigma, min(0.25, (otsu_val / 255.0) * 0.55))
    mask = (blur > thr_float).astype(np.uint8) * 255

    kernel = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (5, 5))
    mask = cv2.morphologyEx(mask, cv2.MORPH_CLOSE, kernel)
    mask = cv2.morphologyEx(mask, cv2.MORPH_OPEN, kernel)

    contours, _ = cv2.findContours(mask, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_NONE)
    if not contours:
        # Fallback: assume centered disk covering 80% of min dimension
        return DiskDetectionResult(w * 0.5, h * 0.5, min(w, h) * 0.42, 0.25, "fallback_centered")

    largest = max(contours, key=cv2.contourArea)
    area = float(cv2.contourArea(largest))
    if area < 40.0:
        return DiskDetectionResult(w * 0.5, h * 0.5, min(w, h) * 0.42, 0.25, "fallback_centered")

    pts = largest.reshape(-1, 2).astype(np.float64)
    # Exclude points touching the image frame border (cropped limb)
    interior = (
        (pts[:, 0] > 2) & (pts[:, 0] < sw - 3)
        & (pts[:, 1] > 2) & (pts[:, 1] < sh - 3)
    )
    pts_fit = pts[interior] if int(np.sum(interior)) >= 18 else pts

    # Subsample contour evenly if huge
    if pts_fit.shape[0] > 600:
        step = max(1, pts_fit.shape[0] // 600)
        pts_fit = pts_fit[::step]

    ransac = _ransac_circle_fit(pts_fit, sw, sh)
    if ransac is not None:
        cx_s, cy_s, r_s, inliers = ransac
        conf = float(np.clip(inliers / max(1.0, float(pts_fit.shape[0])), 0.2, 1.0))
        return DiskDetectionResult(
            cx=cx_s / scale,
            cy=cy_s / scale,
            radius_px=r_s / scale,
            confidence=round(conf, 3),
            method="ransac_limb",
        )

    (cx_s, cy_s), r_s = cv2.minEnclosingCircle(largest)
    return DiskDetectionResult(
        cx=float(cx_s) / scale,
        cy=float(cy_s) / scale,
        radius_px=max(10.0, float(r_s) / scale),
        confidence=0.5,
        method="min_enclosing_circle",
    )


def render_orthographic_reference(
    ref_equirect: np.ndarray,
    size_px: int,
    sub_obs_lat_deg: float,
    sub_obs_lon_deg: float,
    pos_angle_deg: float,
) -> np.ndarray:
    """Renders an equirectangular reference map as an orthographic disk viewed from outside."""
    rh, rw = ref_equirect.shape[:2]
    half = size_px * 0.5
    yy, xx = np.mgrid[0:size_px, 0:size_px].astype(np.float32)
    xn = (xx - half) / max(1.0, half * 0.96)
    yn = (half - yy) / max(1.0, half * 0.96)

    # Undo position angle rotation
    pa = math.radians(pos_angle_deg)
    ca, sa = math.cos(pa), math.sin(pa)
    xr = xn * ca + yn * sa
    yr = -xn * sa + yn * ca

    rho2 = xr * xr + yr * yr
    inside = rho2 <= 1.0
    z = np.sqrt(np.maximum(0.0, 1.0 - rho2))

    lat0 = math.radians(sub_obs_lat_deg)
    lon0 = math.radians(sub_obs_lon_deg)
    sin_l0, cos_l0 = math.sin(lat0), math.cos(lat0)

    lat = np.arcsin(np.clip(yr * cos_l0 + z * sin_l0, -1.0, 1.0))
    lon = lon0 + np.arctan2(xr, z * cos_l0 - yr * sin_l0)
    lon_deg = ((np.rad2deg(lon) + 180.0) % 360.0) - 180.0
    lat_deg = np.rad2deg(lat)

    map_x = ((lon_deg + 180.0) / 360.0 * (rw - 1)).astype(np.float32)
    map_y = ((90.0 - lat_deg) / 180.0 * (rh - 1)).astype(np.float32)

    rendered = cv2.remap(ref_equirect, map_x, map_y, interpolation=cv2.INTER_LINEAR, borderMode=cv2.BORDER_WRAP)
    rendered[~inside] = 0
    return rendered


def refine_lunar_alignment(
    image_rgb: np.ndarray,
    disk: DiskDetectionResult,
    eph: ephem.PlanetaryEphemeris,
) -> Tuple[DiskDetectionResult, float, int]:
    """
    Refines lunar disk alignment (cx, cy, radius, rotation) using AKAZE (or ORB fallback)
    + RANSAC partial affine registration against data/bodies/moon/reference_albedo.png.
    """
    ref_path = config.BODIES_DIR / "moon" / "reference_albedo.png"
    if not ref_path.exists():
        return disk, 0.0, 0

    try:
        ref_bgr = cv2.imread(str(ref_path), cv2.IMREAD_GRAYSCALE)
        if ref_bgr is None or ref_bgr.size == 0:
            return disk, 0.0, 0

        work_size = 512
        # Crop capture around detected disk into a work_size x work_size square
        pad = disk.radius_px / 0.96
        x0 = disk.cx - pad
        y0 = disk.cy - pad
        src_pts = np.float32([[x0, y0], [x0 + 2 * pad, y0], [x0, y0 + 2 * pad]])
        dst_pts = np.float32([[0, 0], [work_size, 0], [0, work_size]])
        M_crop = cv2.getAffineTransform(src_pts, dst_pts)

        gray_cap = (0.2126 * image_rgb[..., 0] + 0.7152 * image_rgb[..., 1] + 0.0722 * image_rgb[..., 2])
        cap_u8 = np.clip(gray_cap * 255.0, 0, 255).astype(np.uint8)
        cap_disk = cv2.warpAffine(cap_u8, M_crop, (work_size, work_size), flags=cv2.INTER_LINEAR)

        # Contrast-enhance both disks with CLAHE so craters match across varying illumination
        clahe = cv2.createCLAHE(clipLimit=2.5, tileGridSize=(8, 8))
        cap_eq = clahe.apply(cap_disk)
        ref_disk = render_orthographic_reference(
            ref_bgr,
            size_px=work_size,
            sub_obs_lat_deg=eph.subobserver_lat_deg,
            sub_obs_lon_deg=eph.subobserver_lon_deg,
            pos_angle_deg=eph.position_angle_deg,
        )
        ref_eq = clahe.apply(ref_disk)

        detector = cv2.AKAZE_create()
        kp1, des1 = detector.detectAndCompute(cap_eq, None)
        kp2, des2 = detector.detectAndCompute(ref_eq, None)

        if des1 is None or des2 is None or len(kp1) < 10 or len(kp2) < 10:
            detector = cv2.ORB_create(nfeatures=1500)
            kp1, des1 = detector.detectAndCompute(cap_eq, None)
            kp2, des2 = detector.detectAndCompute(ref_eq, None)

        if des1 is None or des2 is None or len(kp1) < 10 or len(kp2) < 10:
            return disk, 0.0, 0

        matcher = cv2.BFMatcher(cv2.NORM_HAMMING, crossCheck=False)
        raw_matches = matcher.knnMatch(des1, des2, k=2)
        good = []
        for pair in raw_matches:
            if len(pair) == 2 and pair[0].distance < 0.76 * pair[1].distance:
                good.append(pair[0])

        if len(good) < 8:
            return disk, 0.0, len(good)

        pts_cap = np.float32([kp1[m.queryIdx].pt for m in good]).reshape(-1, 1, 2)
        pts_ref = np.float32([kp2[m.trainIdx].pt for m in good]).reshape(-1, 1, 2)

        M_aff, inliers = cv2.estimateAffinePartial2D(
            pts_cap,
            pts_ref,
            method=cv2.RANSAC,
            ransacReprojThreshold=4.0,
            maxIters=2000,
        )
        if M_aff is None or inliers is None:
            return disk, 0.0, 0

        n_inliers = int(np.sum(inliers))
        if n_inliers < 8:
            return disk, 0.0, n_inliers

        # Extract scale, rotation, and translation in work_size coordinates
        a, b, tx = float(M_aff[0, 0]), float(M_aff[0, 1]), float(M_aff[0, 2])
        c, d, ty = float(M_aff[1, 0]), float(M_aff[1, 1]), float(M_aff[1, 2])
        scale_corr = math.hypot(a, c)
        rot_rad = math.atan2(c, a)
        rot_deg = math.degrees(rot_rad)

        # Sanity bounds: don't accept wild warps
        if not (0.88 <= scale_corr <= 1.12) or abs(rot_deg) > 180.0:
            return disk, 0.0, 0

        # Where does the reference center (half, half) map back in cap_disk?
        half = work_size * 0.5
        M_inv = cv2.invertAffineTransform(M_aff)
        cap_center_x = M_inv[0, 0] * half + M_inv[0, 1] * half + M_inv[0, 2]
        cap_center_y = M_inv[1, 0] * half + M_inv[1, 1] * half + M_inv[1, 2]
        shift_px = math.hypot(cap_center_x - half, cap_center_y - half)
        if shift_px > work_size * 0.14:
            return disk, 0.0, 0

        # Map refined center & radius back to original image pixels
        px_per_work = (2.0 * pad) / float(work_size)
        new_cx = x0 + cap_center_x * px_per_work
        new_cy = y0 + cap_center_y * px_per_work
        new_r = disk.radius_px / scale_corr

        refined_disk = DiskDetectionResult(
            cx=float(new_cx),
            cy=float(new_cy),
            radius_px=float(new_r),
            confidence=min(1.0, round(disk.confidence + 0.15, 3)),
            method=f"{disk.method}+akaze_ransac",
        )
        return refined_disk, round(rot_deg, 3), n_inliers
    except Exception:
        return disk, 0.0, 0


def reproject_disk_to_equirectangular(
    image_rgb: np.ndarray,
    body_id: str,
    eph: ephem.PlanetaryEphemeris,
    out_width: int = config.PLANETARY_MOSAIC_WIDTH,
    out_height: int = config.PLANETARY_MOSAIC_HEIGHT,
    min_observer_cos: float = 0.08,
) -> PlanetaryReprojectionResult:
    """
    Detects the illuminated planetary disk, optionally refines lunar crater alignment,
    and reprojects the orthographic exterior view onto a 2:1 equirectangular UV grid
    covering longitude [-180°, +180°] and latitude [-90°, +90°].
    """
    disk = detect_planetary_disk(image_rgb)
    delta_rot_deg = 0.0
    matched_features = 0

    if body_id == "moon":
        disk, delta_rot_deg, matched_features = refine_lunar_alignment(image_rgb, disk, eph)

    h_src, w_src = image_rgb.shape[:2]

    # Build 1D lat/lon vectors for the 2:1 equirectangular grid
    lons_deg = ((np.arange(out_width, dtype=np.float32) + 0.5) / float(out_width)) * 360.0 - 180.0
    lats_deg = 90.0 - ((np.arange(out_height, dtype=np.float32) + 0.5) / float(out_height)) * 180.0

    lon_rad = np.deg2rad(lons_deg)[None, :]   # (1, W)
    lat_rad = np.deg2rad(lats_deg)[:, None]   # (H, 1)

    cos_lat = np.cos(lat_rad)
    sin_lat = np.sin(lat_rad)

    # Sub-observer unit vector & orthographic projection
    lat0 = math.radians(eph.subobserver_lat_deg)
    lon0 = math.radians(eph.subobserver_lon_deg)
    cos_l0, sin_l0 = math.cos(lat0), math.sin(lat0)

    dlon = lon_rad - lon0
    cos_dlon = np.cos(dlon)
    sin_dlon = np.sin(dlon)

    # Orthographic coordinates (x_o right/East, y_o up/North, z_o toward observer)
    x_o = cos_lat * sin_dlon
    y_o = cos_l0 * sin_lat - sin_l0 * cos_lat * cos_dlon
    z_o = sin_l0 * sin_lat + cos_l0 * cos_lat * cos_dlon  # observer_cos

    # Apply total North Pole position angle rotation
    total_pa_rad = math.radians(eph.position_angle_deg + delta_rot_deg)
    ca, sa = math.cos(total_pa_rad), math.sin(total_pa_rad)
    x_rot = x_o * ca - y_o * sa
    y_rot = x_o * sa + y_o * ca

    # Account for oblateness on gas giants (flattening along polar axis)
    flattening = float(ephem.BODY_METADATA.get(body_id, {}).get("flattening", 0.0))
    polar_scale = 1.0 - flattening

    map_x = (disk.cx + disk.radius_px * x_rot).astype(np.float32)
    map_y = (disk.cy - disk.radius_px * polar_scale * y_rot).astype(np.float32)

    # Remap source image to equirectangular using Lanczos4
    equirect_rgb = cv2.remap(
        image_rgb.astype(np.float32),
        map_x,
        map_y,
        interpolation=cv2.INTER_LANCZOS4,
        borderMode=cv2.BORDER_CONSTANT,
        borderValue=(0.0, 0.0, 0.0),
    )
    equirect_rgb = np.clip(equirect_rgb, 0.0, 1.0)

    # Valid pixels: visible hemisphere above grazing limb cutoff & inside source image bounds
    in_bounds = (
        (z_o >= min_observer_cos)
        & (map_x >= 1.0)
        & (map_x <= w_src - 2.0)
        & (map_y >= 1.0)
        & (map_y <= h_src - 2.0)
    )
    # Exclude pure black sky background
    bright_enough = np.max(equirect_rgb, axis=-1) > 0.015
    valid_mask = in_bounds & bright_enough

    # Solar elevation angle at every equirectangular pixel (degrees)
    slat = math.radians(eph.subsolar_lat_deg)
    slon = math.radians(eph.subsolar_lon_deg)
    sin_solar = (
        math.sin(slat) * sin_lat
        + math.cos(slat) * cos_lat * np.cos(lon_rad - slon)
    )
    solar_elev_deg = np.rad2deg(np.arcsin(np.clip(sin_solar, -1.0, 1.0))).astype(np.float32)

    equirect_rgb[~valid_mask] = 0.0

    return PlanetaryReprojectionResult(
        body_id=body_id,
        equirect_rgb=equirect_rgb,
        valid_mask=valid_mask,
        solar_elev_deg=solar_elev_deg,
        observer_cos=z_o.astype(np.float32),
        disk=disk,
        refined_rotation_deg=round(eph.position_angle_deg + delta_rot_deg, 3),
        matched_features=matched_features,
        ephemeris=eph,
    )
