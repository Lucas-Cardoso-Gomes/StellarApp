"""
Photometric calibration, B-V star color calibration (G2V white balance),
2D polynomial sky-background modeling, and capture image quality metrics
(FWHM, elongation, photometric zero point, limiting magnitude, sky brightness, quality score).
"""

from __future__ import annotations

import math
from typing import Any, Dict, List, Optional, Tuple

import cv2
import numpy as np

import hw_accel
from wcs_utils import TanSipWcs

# Canonical reference zero point so calibrated linear captures share a common physical flux scale
# At ZP_REF = 12.0, a V=2.0 star has integrated flux ~1e4 (or peak ~250 in normalized units);
# we choose ZP_REF = 6.0 so bright V=1..3 stars have integrated linear flux ~15..100 and peak ~0.5..2.0
# fitting comfortably inside float16 with high precision for faint sky & nebulae.
CANONICAL_ZP_REF = 5.5


def estimate_background_poly2d(
    image_rgb: np.ndarray,
    grid_cells: int = 12,
    poly_order: int = 2,
    target_side: int = 128,
) -> np.ndarray:
    """
    Estimates a smooth per-channel sky background using a low-order 2D polynomial fit
    to sigma-clipped sky cell medians (rejecting stars and compact nebulae).
    Returns a float32 background map at reduced resolution (sh, sw, 3) ready for
    bilinear upsampling on CPU or GPU.
    """
    h, w = image_rgb.shape[:2]
    scale = min(0.25, float(target_side) / float(max(h, w, 1)))
    sw = max(8, int(round(w * scale)))
    sh = max(8, int(round(h * scale)))
    small = cv2.resize(image_rgb, (sw, sh), interpolation=cv2.INTER_AREA).astype(np.float32)

    gx = max(4, min(grid_cells, sw // 2))
    gy = max(4, min(grid_cells, sh // 2))
    cw = max(1, sw // gx)
    ch = max(1, sh // gy)

    # Normalized cell center coordinates in [-1, 1]
    xs_c: List[float] = []
    ys_c: List[float] = []
    cell_meds: List[List[float]] = [[], [], []]

    for r_i in range(gy):
        y0 = r_i * ch
        y1 = sh if r_i == gy - 1 else (r_i + 1) * ch
        yc = (0.5 * (y0 + y1) / max(1.0, float(sh))) * 2.0 - 1.0
        for c_i in range(gx):
            x0 = c_i * cw
            x1 = sw if c_i == gx - 1 else (c_i + 1) * cw
            xc = (0.5 * (x0 + x1) / max(1.0, float(sw))) * 2.0 - 1.0

            patch = small[y0:y1, x0:x1]
            # Ignore pure-zero padding borders
            valid = np.max(patch, axis=-1) > 1e-6
            if int(np.sum(valid)) < max(4, patch.shape[0] * patch.shape[1] // 4):
                continue

            xs_c.append(xc)
            ys_c.append(yc)
            for ch_i in range(3):
                vals = patch[..., ch_i][valid]
                # 2-pass upper sigma clipping to exclude stars inside the sky cell
                for _ in range(2):
                    med = float(np.median(vals))
                    mad = float(np.median(np.abs(vals - med)))
                    sig = max(1.4826 * mad, 1e-6)
                    keep = vals <= (med + 2.2 * sig)
                    if int(np.sum(keep)) >= 3:
                        vals = vals[keep]
                cell_meds[ch_i].append(float(np.median(vals)))

    def _design(xv: np.ndarray, yv: np.ndarray, order: int) -> np.ndarray:
        if order >= 3:
            return np.column_stack([
                np.ones_like(xv), xv, yv,
                xv * xv, xv * yv, yv * yv,
                xv ** 3, (xv * xv) * yv, xv * (yv * yv), yv ** 3,
            ])
        return np.column_stack([np.ones_like(xv), xv, yv, xv * xv, xv * yv, yv * yv])

    bg_small = np.empty((sh, sw, 3), dtype=np.float32)
    min_terms = 10 if poly_order >= 3 else 6

    if len(xs_c) < min_terms + 2:
        # Fallback for tiny / heavily masked frames: smooth morph-open
        kernel = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (7, 7))
        for ch_i in range(3):
            opened = cv2.morphologyEx(small[..., ch_i], cv2.MORPH_OPEN, kernel)
            bg_small[..., ch_i] = cv2.GaussianBlur(opened, (0, 0), 10.0)
        return bg_small

    x_arr = np.array(xs_c, dtype=np.float64)
    y_arr = np.array(ys_c, dtype=np.float64)
    D = _design(x_arr, y_arr, poly_order)

    grid_y, grid_x = np.mgrid[0:sh, 0:sw]
    gx_norm = ((grid_x.astype(np.float64) + 0.5) / float(sw)) * 2.0 - 1.0
    gy_norm = ((grid_y.astype(np.float64) + 0.5) / float(sh)) * 2.0 - 1.0
    D_eval = _design(gx_norm.ravel(), gy_norm.ravel(), poly_order)

    for ch_i in range(3):
        z = np.array(cell_meds[ch_i], dtype=np.float64)
        keep = np.ones(len(z), dtype=bool)
        coef = None
        for _ in range(3):
            if int(np.sum(keep)) < min_terms:
                break
            coef, _, _, _ = np.linalg.lstsq(D[keep], z[keep], rcond=None)
            res = z - (D @ coef)
            med_r = float(np.median(res[keep]))
            mad_r = float(np.median(np.abs(res[keep] - med_r)))
            sig_r = max(1.4826 * mad_r, 1e-6)
            # Clip bright outlier cells (nebulae / Milky Way / bright stars) asymmetrically
            new_keep = (res >= med_r - 3.0 * sig_r) & (res <= med_r + 2.2 * sig_r)
            if int(np.sum(new_keep)) >= min_terms:
                keep = new_keep

        if coef is None:
            bg_small[..., ch_i] = float(np.median(z))
        else:
            surf = (D_eval @ coef).reshape((sh, sw))
            max_z = float(np.percentile(z, 95))
            bg_small[..., ch_i] = np.clip(surf, 0.0, max(max_z, 1e-6)).astype(np.float32)

    return bg_small


def _bv_to_expected_rg_bg(bv: float) -> Tuple[float, float]:
    """
    Maps Johnson B-V color index to expected linear (R/G, B/G) ratios normalized so that
    a G2V solar-type star (B-V = 0.65, T ≈ 5780 K) has exact neutral RGB = (1.0, 1.0, 1.0).
    Uses Ballesteros (2012) T_eff(B-V) and Planck spectral radiance at effective sRGB
    band wavelengths (R=610nm, G=540nm, B=460nm).
    """
    bv_c = max(-0.4, min(2.2, float(bv)))

    def _planck(lam_nm: float, temp_k: float) -> float:
        lam_m = lam_nm * 1e-9
        # hc / (k * lam * T)
        x = 1.4387769e-2 / (lam_m * max(1500.0, temp_k))
        x = min(x, 80.0)
        return (1.0 / (lam_m ** 5)) / max(1e-12, math.expm1(x))

    def _teff(bv_val: float) -> float:
        return 4600.0 * (1.0 / (0.92 * bv_val + 1.7) + 1.0 / (0.92 * bv_val + 0.62))

    t_star = _teff(bv_c)
    t_sun = _teff(0.65)

    r_s, g_s, b_s = _planck(610.0, t_star), _planck(540.0, t_star), _planck(460.0, t_star)
    r_0, g_0, b_0 = _planck(610.0, t_sun), _planck(540.0, t_sun), _planck(460.0, t_sun)

    rg = (r_s / max(g_s, 1e-30)) / (r_0 / max(g_0, 1e-30))
    bg = (b_s / max(g_s, 1e-30)) / (b_0 / max(g_0, 1e-30))
    return float(rg), float(bg)


def _measure_star_psf(
    lum: np.ndarray,
    stars_xy: np.ndarray,
    max_samples: int = 45,
) -> Tuple[Optional[float], Optional[float]]:
    """
    Measures median star FWHM (in pixels) and elongation (a/b >= 1.0) on unsaturated stars
    using background-subtracted 2nd central moments inside a circular aperture.
    """
    h, w = lum.shape
    fwhms: List[float] = []
    elongs: List[float] = []
    half = 7
    yy_g, xx_g = np.mgrid[-half : half + 1, -half : half + 1].astype(np.float64)
    r2_g = xx_g * xx_g + yy_g * yy_g
    ap_mask = r2_g <= (4.5 ** 2)
    ann_mask = (r2_g >= (5.0 ** 2)) & (r2_g <= (7.2 ** 2))

    for row in stars_xy[:max_samples]:
        cx = int(round(float(row[0])))
        cy = int(round(float(row[1])))
        if cx < half + 1 or cx >= w - half - 1 or cy < half + 1 or cy >= h - half - 1:
            continue
        patch = lum[cy - half : cy + half + 1, cx - half : cx + half + 1].astype(np.float64)
        peak_raw = float(np.max(patch[ap_mask]))
        if peak_raw >= 0.96:
            # Skip saturated cores
            continue
        sky_loc = float(np.median(patch[ann_mask]))
        sky_mad = float(np.median(np.abs(patch[ann_mask] - sky_loc)))
        sig_loc = max(1.4826 * sky_mad, 1e-6)
        sub = patch - sky_loc
        peak = float(np.max(sub[ap_mask]))
        if peak < max(5.0 * sig_loc, 0.005):
            continue

        # Keep pixels above 15% of peak (or 2*sigma) to prevent background noise from biasing 2nd moments
        thr = max(0.15 * peak, 2.0 * sig_loc)
        w_mask = ap_mask & (sub > thr)
        if int(np.sum(w_mask)) < 4:
            continue

        weights = sub[w_mask]
        wsum = float(np.sum(weights))
        if wsum <= 1e-9:
            continue

        mx = float(np.sum(xx_g[w_mask] * weights) / wsum)
        my = float(np.sum(yy_g[w_mask] * weights) / wsum)
        dx = xx_g[w_mask] - mx
        dy = yy_g[w_mask] - my
        mxx = float(np.sum(dx * dx * weights) / wsum)
        myy = float(np.sum(dy * dy * weights) / wsum)
        mxy = float(np.sum(dx * dy * weights) / wsum)

        tr = mxx + myy
        disc = math.sqrt(max(0.0, (mxx - myy) ** 2 + 4.0 * mxy * mxy))
        lam1 = max(0.16, 0.5 * (tr + disc))
        lam2 = max(0.16, 0.5 * (tr - disc))

        a = math.sqrt(lam1)
        b = math.sqrt(lam2)
        # Compensate slightly for 15%-peak threshold truncation (~1.16x for 2D Gaussian)
        fwhm_px = 2.35482 * math.sqrt(0.5 * (lam1 + lam2)) * 1.15
        elong = max(1.0, a / max(b, 1e-4))
        if 1.0 <= fwhm_px <= 20.0 and elong <= 5.0:
            fwhms.append(fwhm_px)
            elongs.append(elong)

    if not fwhms:
        return None, None
    return float(np.median(fwhms)), float(np.median(elongs))


def analyze_capture_photometry(
    image_rgb: np.ndarray,
    wcs: TanSipWcs,
    is_linear: bool,
    sky_index: Dict[str, Any],
    detected_stars_arr: Optional[np.ndarray] = None,
    matched_stars: int = 0,
    rms_error_arcsec: float = 0.0,
) -> Dict[str, Any]:
    """
    Performs aperture photometry against matched catalog stars, computes B-V white balance
    gains (G2V neutral), PSF FWHM & elongation, photometric zero point, limiting magnitude,
    sky brightness (mag/arcsec^2), and overall 0..100 quality score.

    Returns dict containing:
      - Contract §3 camelCase metrics: limitingMag, skyBrightnessMagArcsec2,
        photometricZeroPoint, fwhmArcsec, elongation, qualityScore, detectedStars
      - Calibration outputs: wb_gains ([gr, 1.0, gb]), flux_scale, snr_weight
    """
    h, w = image_rgb.shape[:2]
    lin = image_rgb if is_linear else hw_accel.get_accelerator().srgb_to_linear(image_rgb)
    lum = (0.2126 * lin[..., 0] + 0.7152 * lin[..., 1] + 0.0722 * lin[..., 2]).astype(np.float32)

    # Background model for sky brightness & noise estimation
    bg_small = estimate_background_poly2d(lin, grid_cells=12, poly_order=2, target_side=128)
    bg_lum_small = 0.2126 * bg_small[..., 0] + 0.7152 * bg_small[..., 1] + 0.0722 * bg_small[..., 2]
    sky_med_px = float(np.median(bg_lum_small))

    # Measure pixel-level sky noise (MAD on background-subtracted subsampled luminance)
    bg_lum_full_ds = cv2.resize(bg_lum_small, (max(1, w // 4), max(1, h // 4)), interpolation=cv2.INTER_LINEAR)
    lum_ds = lum[::4, ::4]
    sh_d = min(lum_ds.shape[0], bg_lum_full_ds.shape[0])
    sw_d = min(lum_ds.shape[1], bg_lum_full_ds.shape[1])
    resid_ds = lum_ds[:sh_d, :sw_d] - bg_lum_full_ds[:sh_d, :sw_d]
    med_res = float(np.median(resid_ds))
    mad_res = float(np.median(np.abs(resid_ds - med_res)))
    sigma_sky = max(1.4826 * mad_res, 1e-5)

    # PSF FWHM and elongation
    fwhm_px: Optional[float] = None
    elongation: Optional[float] = None
    n_detected = int(len(detected_stars_arr)) if detected_stars_arr is not None else 0
    if detected_stars_arr is not None and len(detected_stars_arr) > 0:
        fwhm_px, elongation = _measure_star_psf(lum, detected_stars_arr)

    pixel_scale = wcs.pixel_scale_arcsec
    fwhm_arcsec = (fwhm_px * pixel_scale) if fwhm_px is not None else None

    # Aperture photometry on catalog stars inside the frame
    r_ap = float(np.clip(1.6 * (fwhm_px if fwhm_px is not None else 3.0), 3.0, 9.0))
    r_in = r_ap + 2.0
    r_out = r_ap + 5.0
    half_box = int(math.ceil(r_out)) + 1

    yy_b, xx_b = np.mgrid[-half_box : half_box + 1, -half_box : half_box + 1].astype(np.float64)
    rr_b = np.hypot(xx_b, yy_b)
    ap_m = rr_b <= r_ap
    ann_m = (rr_b >= r_in) & (rr_b <= r_out)
    n_ap_pix = max(1.0, float(np.sum(ap_m)))

    cat_arr = sky_index.get("cat_arr")
    cat_bv = sky_index.get("cat_bv")
    zp_samples: List[float] = []
    gr_samples: List[float] = []
    gb_samples: List[float] = []
    star_snrs: List[float] = []

    if cat_arr is not None and len(cat_arr) > 0:
        pxs, pys = wcs.world_to_pixel(cat_arr[:, 0], cat_arr[:, 1])
        inside = (
            np.isfinite(pxs) & np.isfinite(pys)
            & (pxs >= half_box + 2) & (pxs < w - half_box - 2)
            & (pys >= half_box + 2) & (pys < h - half_box - 2)
        )
        idxs = np.where(inside)[0]
        # Prefer brighter unsaturated stars (sorted by vmag ascending in cat_arr)
        for idx in idxs[:220]:
            px = int(round(float(pxs[idx])))
            py = int(round(float(pys[idx])))
            vmag = float(cat_arr[idx, 2])
            bv = float(cat_bv[idx]) if cat_bv is not None and idx < len(cat_bv) else 0.0

            patch_rgb = lin[py - half_box : py + half_box + 1, px - half_box : px + half_box + 1]
            # Reject saturated stars
            if float(np.max(patch_rgb[ap_m])) >= 0.95:
                continue

            flux_rgb = np.zeros(3, dtype=np.float64)
            sky_rgb = np.zeros(3, dtype=np.float64)
            for c in range(3):
                ch_p = patch_rgb[..., c].astype(np.float64)
                s_med = float(np.median(ch_p[ann_mask])) if "ann_mask" in locals() else float(np.median(ch_p[ann_m]))
                sky_rgb[c] = s_med
                flux_rgb[c] = float(np.sum(ch_p[ap_m] - s_med))

            flux_v = 0.2126 * flux_rgb[0] + 0.7152 * flux_rgb[1] + 0.0722 * flux_rgb[2]
            noise_ap = sigma_sky * math.sqrt(n_ap_pix)
            snr = flux_v / max(noise_ap, 1e-8)
            if flux_v <= 0.0 or snr < 6.0:
                continue

            star_snrs.append(snr)
            zp_i = vmag + 2.5 * math.log10(flux_v)
            if math.isfinite(zp_i):
                zp_samples.append(zp_i)

            # B-V color calibration on high-SNR unsaturated stars
            if snr >= 10.0 and flux_rgb[0] > 0.0 and flux_rgb[1] > 0.0 and flux_rgb[2] > 0.0:
                exp_rg, exp_bg = _bv_to_expected_rg_bg(bv)
                obs_rg = flux_rgb[0] / flux_rgb[1]
                obs_bg = flux_rgb[2] / flux_rgb[1]
                if 0.15 < obs_rg < 6.0 and 0.15 < obs_bg < 6.0:
                    gr_samples.append(exp_rg / obs_rg)
                    gb_samples.append(exp_bg / obs_bg)

    # Sigma-clipped robust Zero Point
    zp: Optional[float] = None
    if len(zp_samples) >= 3:
        z_arr = np.array(zp_samples, dtype=np.float64)
        for _ in range(2):
            zm = float(np.median(z_arr))
            zmad = float(np.median(np.abs(z_arr - zm)))
            zsig = max(1.4826 * zmad, 0.05)
            keep = np.abs(z_arr - zm) <= 2.5 * zsig
            if int(np.sum(keep)) >= 3:
                z_arr = z_arr[keep]
        zp = float(np.median(z_arr))
    elif len(zp_samples) > 0:
        zp = float(np.median(zp_samples))

    # B-V White Balance Gains (G2V neutral)
    wb_gains = [1.0, 1.0, 1.0]
    if len(gr_samples) >= 3 and len(gb_samples) >= 3:
        gr_med = float(np.median(gr_samples))
        gb_med = float(np.median(gb_samples))
        wb_gains = [
            round(float(np.clip(gr_med, 0.55, 1.85)), 4),
            1.0,
            round(float(np.clip(gb_med, 0.55, 1.85)), 4),
        ]

    # Limiting magnitude (5-sigma point source) & Sky Brightness (mag / arcsec^2)
    limiting_mag: Optional[float] = None
    sky_mag_arcsec2: Optional[float] = None
    if zp is not None and math.isfinite(zp):
        f_lim = 5.0 * sigma_sky * math.sqrt(n_ap_pix)
        if f_lim > 1e-12:
            lm = zp - 2.5 * math.log10(f_lim)
            if -5.0 <= lm <= 25.0:
                limiting_mag = float(lm)

        pix_area_arcsec2 = max(1e-6, pixel_scale * pixel_scale)
        if sky_med_px > 1e-7:
            sm = zp - 2.5 * math.log10(sky_med_px / pix_area_arcsec2)
            if 5.0 <= sm <= 28.0:
                sky_mag_arcsec2 = float(sm)

    # Calibrated flux scale so all linear captures sit on CANONICAL_ZP_REF
    flux_scale = 1.0
    if is_linear and zp is not None and math.isfinite(zp):
        raw_scale = 10.0 ** (0.4 * (CANONICAL_ZP_REF - zp))
        # Clamp to sensible physical bounds to avoid extreme gain amplification on bad frames
        flux_scale = float(np.clip(raw_scale, 0.05, 25.0))

    # SNR weight factor for overlap blending (higher median star SNR -> higher weight)
    snr_weight = 1.0
    if star_snrs:
        med_snr = float(np.median(star_snrs))
        snr_weight = float(np.clip(med_snr / 25.0, 0.35, 3.0))

    # Composite Quality Score (0..100)
    # 1. Astrometry score (0..30)
    rms_px = (rms_error_arcsec / max(pixel_scale, 1e-3)) if rms_error_arcsec > 0 else 1.0
    astrom_score = min(18.0, float(matched_stars) * 0.9) + max(0.0, 12.0 - rms_px * 5.0)
    # 2. PSF Sharpness & Roundness score (0..30)
    if fwhm_px is not None and elongation is not None:
        fwhm_s = max(0.0, min(18.0, 18.0 * (1.0 - max(0.0, fwhm_px - 2.5) / 8.0)))
        elong_s = max(0.0, min(12.0, 12.0 * (1.0 - max(0.0, elongation - 1.15) / 1.0)))
        psf_score = fwhm_s + elong_s
    else:
        psf_score = 15.0
    # 3. Depth / Star Count score (0..25)
    depth_score = min(15.0, n_detected * 0.25)
    if limiting_mag is not None:
        depth_score += max(0.0, min(10.0, (limiting_mag - 3.0) * 1.6))
    else:
        depth_score += 5.0
    # 4. Sky darkness / low background noise score (0..15)
    if sky_mag_arcsec2 is not None:
        sky_score = max(0.0, min(15.0, (sky_mag_arcsec2 - 14.0) * 2.0))
    else:
        sky_score = max(0.0, min(15.0, 15.0 * (1.0 - min(1.0, sky_med_px / 0.25))))

    quality_score = round(float(np.clip(astrom_score + psf_score + depth_score + sky_score, 0.0, 100.0)), 1)

    return {
        "limitingMag": round(limiting_mag, 3) if limiting_mag is not None else None,
        "skyBrightnessMagArcsec2": round(sky_mag_arcsec2, 3) if sky_mag_arcsec2 is not None else None,
        "photometricZeroPoint": round(zp, 3) if zp is not None else None,
        "fwhmArcsec": round(fwhm_arcsec, 3) if fwhm_arcsec is not None else None,
        "elongation": round(elongation, 3) if elongation is not None else None,
        "qualityScore": quality_score,
        "detectedStars": n_detected,
        "wb_gains": wb_gains,
        "flux_scale": round(flux_scale, 6),
        "snr_weight": round(snr_weight, 4),
    }
