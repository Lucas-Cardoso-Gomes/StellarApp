"""
TAN + SIP World Coordinate System (WCS) projection & distortion utilities.
Vectorized NumPy implementation compatible with FITS TAN-SIP conventions.
"""

from __future__ import annotations

from dataclasses import dataclass, field
import math
from typing import Any, Dict, List, Optional, Tuple

import numpy as np

try:
    from astropy.wcs import WCS as AstropyWCS  # type: ignore
    HAS_ASTROPY_WCS = True
except Exception:
    HAS_ASTROPY_WCS = False


@dataclass
class TanSipWcs:
    crval_ra: float   # degrees [0, 360)
    crval_dec: float  # degrees [-90, 90]
    crpix_x: float    # 0-based pixel x of reference point
    crpix_y: float    # 0-based pixel y of reference point
    cd: np.ndarray    # 2x2 CD matrix in deg/pixel
    image_width: int
    image_height: int
    # 2nd-order (3 terms: [u^2, uv, v^2]) or 3rd-order (7 terms: [u^2, uv, v^2, u^3, u^2v, uv^2, v^3]) SIP
    a_sip: Optional[np.ndarray] = field(default=None)
    b_sip: Optional[np.ndarray] = field(default=None)
    sip_norm: float = 1.0

    def __post_init__(self) -> None:
        self.cd = np.asarray(self.cd, dtype=np.float64).reshape(2, 2)
        self.cd_inv = np.linalg.inv(self.cd)
        if self.a_sip is not None:
            self.a_sip = np.asarray(self.a_sip, dtype=np.float64)
        if self.b_sip is not None:
            self.b_sip = np.asarray(self.b_sip, dtype=np.float64)
        if self.sip_norm <= 0.0:
            self.sip_norm = 1.0

    def _eval_sip(self, u: np.ndarray, v: np.ndarray) -> Tuple[np.ndarray, np.ndarray]:
        if self.a_sip is None or self.b_sip is None:
            return np.zeros_like(u, dtype=np.float64), np.zeros_like(v, dtype=np.float64)
        norm = self.sip_norm if self.sip_norm > 0.0 else 1.0
        un = u / norm
        vn = v / norm
        u2 = un * un
        uv = un * vn
        v2 = vn * vn
        if len(self.a_sip) >= 7 and len(self.b_sip) >= 7:
            u3 = u2 * un
            u2v = u2 * vn
            uv2 = un * v2
            v3 = v2 * vn
            du = (
                self.a_sip[0] * u2 + self.a_sip[1] * uv + self.a_sip[2] * v2
                + self.a_sip[3] * u3 + self.a_sip[4] * u2v + self.a_sip[5] * uv2 + self.a_sip[6] * v3
            )
            dv = (
                self.b_sip[0] * u2 + self.b_sip[1] * uv + self.b_sip[2] * v2
                + self.b_sip[3] * u3 + self.b_sip[4] * u2v + self.b_sip[5] * uv2 + self.b_sip[6] * v3
            )
        else:
            du = self.a_sip[0] * u2 + self.a_sip[1] * uv + self.a_sip[2] * v2
            dv = self.b_sip[0] * u2 + self.b_sip[1] * uv + self.b_sip[2] * v2
        return du, dv

    def _apply_forward_sip(self, u: np.ndarray, v: np.ndarray) -> Tuple[np.ndarray, np.ndarray]:
        if self.a_sip is None or self.b_sip is None:
            return u, v
        du, dv = self._eval_sip(u, v)
        return u + du, v + dv

    def _invert_sip(self, up: np.ndarray, vp: np.ndarray) -> Tuple[np.ndarray, np.ndarray]:
        if self.a_sip is None or self.b_sip is None:
            return up, vp
        # Up to 6 fixed-point iterations with step clamping and early exit
        u = np.asarray(up, dtype=np.float64).copy()
        v = np.asarray(vp, dtype=np.float64).copy()
        for _ in range(6):
            du, dv = self._eval_sip(u, v)
            new_u = up - np.clip(du, -200.0, 200.0)
            new_v = vp - np.clip(dv, -200.0, 200.0)
            step_u = new_u - u
            step_v = new_v - v
            u = new_u
            v = new_v
            finite_u = step_u[np.isfinite(step_u)]
            finite_v = step_v[np.isfinite(step_v)]
            max_step = max(
                float(np.max(np.abs(finite_u))) if finite_u.size else 0.0,
                float(np.max(np.abs(finite_v))) if finite_v.size else 0.0,
            )
            if max_step < 1e-4:
                break
        return u, v

    def pixel_to_world(self, x: np.ndarray | float, y: np.ndarray | float) -> Tuple[np.ndarray, np.ndarray]:
        x_arr = np.asarray(x, dtype=np.float64)
        y_arr = np.asarray(y, dtype=np.float64)

        u = x_arr - self.crpix_x
        v = y_arr - self.crpix_y
        up, vp = self._apply_forward_sip(u, v)

        # Intermediate world coordinates (xi, eta) in radians
        xi = np.deg2rad(self.cd[0, 0] * up + self.cd[0, 1] * vp)
        eta = np.deg2rad(self.cd[1, 0] * up + self.cd[1, 1] * vp)

        ra0 = math.radians(self.crval_ra)
        dec0 = math.radians(self.crval_dec)
        cos_d0 = math.cos(dec0)
        sin_d0 = math.sin(dec0)

        denom = cos_d0 - eta * sin_d0
        ra = ra0 + np.arctan2(xi, denom)
        dec = np.arctan2(
            sin_d0 + eta * cos_d0,
            np.sqrt(xi * xi + denom * denom),
        )
        return np.mod(np.rad2deg(ra), 360.0), np.rad2deg(dec)

    def world_to_pixel(self, ra_deg: np.ndarray | float, dec_deg: np.ndarray | float) -> Tuple[np.ndarray, np.ndarray]:
        ra = np.deg2rad(np.asarray(ra_deg, dtype=np.float64))
        dec = np.deg2rad(np.asarray(dec_deg, dtype=np.float64))

        ra0 = math.radians(self.crval_ra)
        dec0 = math.radians(self.crval_dec)
        sin_d0 = math.sin(dec0)
        cos_d0 = math.cos(dec0)

        sin_d = np.sin(dec)
        cos_d = np.cos(dec)
        dra = ra - ra0
        cos_dra = np.cos(dra)
        sin_dra = np.sin(dra)

        dot = sin_d0 * sin_d + cos_d0 * cos_d * cos_dra
        valid = dot > 1e-4

        xi = np.full_like(dot, np.nan, dtype=np.float64)
        eta = np.full_like(dot, np.nan, dtype=np.float64)

        safe_dot = np.where(valid, dot, 1.0)
        xi_rad = (cos_d * sin_dra) / safe_dot
        eta_rad = (cos_d0 * sin_d - sin_d0 * cos_d * cos_dra) / safe_dot

        xi = np.where(valid, np.rad2deg(xi_rad), np.nan)
        eta = np.where(valid, np.rad2deg(eta_rad), np.nan)

        up = self.cd_inv[0, 0] * xi + self.cd_inv[0, 1] * eta
        vp = self.cd_inv[1, 0] * xi + self.cd_inv[1, 1] * eta

        if self.a_sip is not None and self.b_sip is not None and up.size > 4096:
            pad = 0.15 * float(max(self.image_width, self.image_height))
            lin_x = up + self.crpix_x
            lin_y = vp + self.crpix_y
            near = (
                valid
                & (lin_x >= -pad) & (lin_x <= self.image_width + pad)
                & (lin_y >= -pad) & (lin_y <= self.image_height + pad)
            )
            out_x = np.full_like(up, np.nan, dtype=np.float64)
            out_y = np.full_like(vp, np.nan, dtype=np.float64)
            if np.any(near):
                u_n, v_n = self._invert_sip(up[near], vp[near])
                out_x[near] = u_n + self.crpix_x
                out_y[near] = v_n + self.crpix_y
            return out_x, out_y

        u, v = self._invert_sip(up, vp)
        return u + self.crpix_x, v + self.crpix_y

    def world_to_pixel_grid(
        self, ra_1d_deg: np.ndarray, dec_1d_deg: np.ndarray
    ) -> Tuple[np.ndarray, np.ndarray]:
        """
        Fast separable grid version of world_to_pixel for equirectangular chunks:
        uses OpenCL GPU acceleration for large grids with automatic NumPy CPU fallback,
        computing sin/cos on 1D axes and masking SIP inversion to pixels near image bounds.
        """
        if len(ra_1d_deg) * len(dec_1d_deg) >= 16384:
            try:
                import hw_accel
                gpu_res = hw_accel.get_accelerator().world_to_pixel_grid(self, ra_1d_deg, dec_1d_deg)
                if gpu_res is not None:
                    return gpu_res
            except Exception:
                pass

        ra_rad = np.deg2rad(np.asarray(ra_1d_deg, dtype=np.float64))
        dec_rad = np.deg2rad(np.asarray(dec_1d_deg, dtype=np.float64))

        ra0 = math.radians(self.crval_ra)
        dec0 = math.radians(self.crval_dec)
        sin_d0 = math.sin(dec0)
        cos_d0 = math.cos(dec0)

        sin_d = np.sin(dec_rad)[:, None]
        cos_d = np.cos(dec_rad)[:, None]
        dra = ra_rad - ra0
        cos_dra = np.cos(dra)[None, :]
        sin_dra = np.sin(dra)[None, :]

        cos_d_cos_dra = cos_d * cos_dra
        dot = sin_d0 * sin_d + cos_d0 * cos_d_cos_dra
        valid = dot > 1e-4

        out_x = np.full(dot.shape, np.nan, dtype=np.float64)
        out_y = np.full(dot.shape, np.nan, dtype=np.float64)
        if not np.any(valid):
            return out_x, out_y

        safe_dot = np.where(valid, dot, 1.0)
        rad2deg = 180.0 / math.pi
        xi = np.where(valid, ((cos_d * sin_dra) / safe_dot) * rad2deg, np.nan)
        eta = np.where(valid, ((cos_d0 * sin_d - sin_d0 * cos_d_cos_dra) / safe_dot) * rad2deg, np.nan)

        up = self.cd_inv[0, 0] * xi + self.cd_inv[0, 1] * eta
        vp = self.cd_inv[1, 0] * xi + self.cd_inv[1, 1] * eta

        if self.a_sip is None or self.b_sip is None:
            return up + self.crpix_x, vp + self.crpix_y

        pad = 0.15 * float(max(self.image_width, self.image_height))
        lin_x = up + self.crpix_x
        lin_y = vp + self.crpix_y
        near = (
            valid
            & (lin_x >= -pad) & (lin_x <= self.image_width + pad)
            & (lin_y >= -pad) & (lin_y <= self.image_height + pad)
        )
        if np.any(near):
            u_n, v_n = self._invert_sip(up[near], vp[near])
            out_x[near] = u_n + self.crpix_x
            out_y[near] = v_n + self.crpix_y
        return out_x, out_y

    @property
    def pixel_scale_arcsec(self) -> float:
        det = abs(float(np.linalg.det(self.cd)))
        return math.sqrt(det) * 3600.0

    @property
    def fov_deg(self) -> Tuple[float, float]:
        """
        Computes accurate horizontal and vertical FOV in degrees by integrating projected
        spherical angular separations along the image centerlines (handles wide fields,
        SIP distortion, rotation, RA 0/360 wrap, and near-pole captures accurately).
        """
        w = max(1, int(self.image_width))
        h = max(1, int(self.image_height))
        if w <= 1 or h <= 1:
            scale = self.pixel_scale_arcsec / 3600.0
            return w * scale, h * scale

        def _arc_span_deg(xs: np.ndarray, ys: np.ndarray) -> float:
            ras, decs = self.pixel_to_world(xs, ys)
            if not (np.all(np.isfinite(ras)) and np.all(np.isfinite(decs))):
                return float("nan")
            r = np.deg2rad(ras)
            d = np.deg2rad(decs)
            vx = np.cos(d) * np.cos(r)
            vy = np.cos(d) * np.sin(r)
            vz = np.sin(d)
            dots = vx[:-1] * vx[1:] + vy[:-1] * vy[1:] + vz[:-1] * vz[1:]
            angs = np.arccos(np.clip(dots, -1.0, 1.0))
            return float(np.rad2deg(np.sum(angs)))

        # Sample across full width [0, w] and height [0, h] centerlines
        cx = (w - 1) * 0.5
        cy = (h - 1) * 0.5
        h_xs = np.linspace(0.0, float(w), 9)
        h_ys = np.full(9, cy, dtype=np.float64)
        v_xs = np.full(9, cx, dtype=np.float64)
        v_ys = np.linspace(0.0, float(h), 9)

        fov_h = _arc_span_deg(h_xs, h_ys)
        fov_v = _arc_span_deg(v_xs, v_ys)
        if not (math.isfinite(fov_h) and math.isfinite(fov_v) and fov_h > 0.0 and fov_v > 0.0):
            scale = self.pixel_scale_arcsec / 3600.0
            return w * scale, h * scale
        return fov_h, fov_v

    @property
    def rotation_deg(self) -> float:
        return math.degrees(math.atan2(self.cd[0, 1], self.cd[1, 1]))

    def compute_footprint(self, steps_per_edge: int = 10) -> List[List[float]]:
        w = float(self.image_width - 1)
        h = float(self.image_height - 1)
        xs: List[float] = []
        ys: List[float] = []

        for t in np.linspace(0.0, 1.0, steps_per_edge, endpoint=False):
            xs.append(t * w)
            ys.append(0.0)
        for t in np.linspace(0.0, 1.0, steps_per_edge, endpoint=False):
            xs.append(w)
            ys.append(t * h)
        for t in np.linspace(1.0, 0.0, steps_per_edge, endpoint=False):
            xs.append(t * w)
            ys.append(h)
        for t in np.linspace(1.0, 0.0, steps_per_edge, endpoint=False):
            xs.append(0.0)
            ys.append(t * h)

        ras, decs = self.pixel_to_world(np.array(xs), np.array(ys))
        return [[round(float(r), 5), round(float(d), 5)] for r, d in zip(ras, decs)]

    def to_dict(self) -> Dict[str, Any]:
        return {
            "ctype": ["RA---TAN-SIP", "DEC--TAN-SIP"],
            "crval_ra": float(self.crval_ra),
            "crval_dec": float(self.crval_dec),
            "crpix_x": float(self.crpix_x),
            "crpix_y": float(self.crpix_y),
            "cd": self.cd.tolist(),
            "image_width": int(self.image_width),
            "image_height": int(self.image_height),
            "a_sip": self.a_sip.tolist() if self.a_sip is not None else None,
            "b_sip": self.b_sip.tolist() if self.b_sip is not None else None,
            "sip_norm": float(self.sip_norm),
            "pixel_scale_arcsec": round(self.pixel_scale_arcsec, 4),
            "fov_horizontal_deg": round(self.fov_deg[0], 4),
            "fov_vertical_deg": round(self.fov_deg[1], 4),
            "rotation_deg": round(self.rotation_deg, 4),
        }

    @classmethod
    def from_dict(cls, data: Dict[str, Any]) -> "TanSipWcs":
        a_sip = np.array(data["a_sip"], dtype=np.float64) if data.get("a_sip") else None
        b_sip = np.array(data["b_sip"], dtype=np.float64) if data.get("b_sip") else None
        return cls(
            crval_ra=float(data["crval_ra"]),
            crval_dec=float(data["crval_dec"]),
            crpix_x=float(data["crpix_x"]),
            crpix_y=float(data["crpix_y"]),
            cd=np.array(data["cd"], dtype=np.float64),
            image_width=int(data["image_width"]),
            image_height=int(data["image_height"]),
            a_sip=a_sip,
            b_sip=b_sip,
            sip_norm=float(data.get("sip_norm", 1.0)),
        )


def _validate_sip_candidate(wcs: TanSipWcs) -> bool:
    """Checks corner displacement and roundtrip invertibility across a 9x9 image grid."""
    w = float(wcs.image_width)
    h = float(wcs.image_height)
    max_dim = max(w, h)
    gx_1d = np.linspace(0.0, max(0.0, w - 1.0), 9)
    gy_1d = np.linspace(0.0, max(0.0, h - 1.0), 9)
    gx, gy = np.meshgrid(gx_1d, gy_1d)
    gx = gx.ravel()
    gy = gy.ravel()

    du, dv = wcs._eval_sip(gx - wcs.crpix_x, gy - wcs.crpix_y)
    max_disp = float(np.max(np.hypot(du, dv)))
    if not math.isfinite(max_disp) or max_disp > 0.08 * max_dim:
        return False

    ra_g, dec_g = wcs.pixel_to_world(gx, gy)
    rx, ry = wcs.world_to_pixel(ra_g, dec_g)
    if not (np.all(np.isfinite(rx)) and np.all(np.isfinite(ry))):
        return False
    rt_err = float(np.max(np.hypot(rx - gx, ry - gy)))
    return rt_err <= 0.5


def fit_sip_distortion(
    base_wcs: TanSipWcs,
    img_x: np.ndarray,
    img_y: np.ndarray,
    cat_ra: np.ndarray,
    cat_dec: np.ndarray,
) -> TanSipWcs:
    """
    Fits sigma-clipped 3rd-order (if >=18 stars) or 2nd-order (if >=10 stars) SIP distortion
    with corner-stability and roundtrip invertibility guards.
    """
    if len(img_x) < 10:
        return base_wcs

    lin_wcs = TanSipWcs(
        crval_ra=base_wcs.crval_ra,
        crval_dec=base_wcs.crval_dec,
        crpix_x=base_wcs.crpix_x,
        crpix_y=base_wcs.crpix_y,
        cd=base_wcs.cd,
        image_width=base_wcs.image_width,
        image_height=base_wcs.image_height,
    )
    up, vp = lin_wcs.world_to_pixel(cat_ra, cat_dec)
    valid = np.isfinite(up) & np.isfinite(vp)
    if np.sum(valid) < 10:
        return base_wcs

    max_dim = float(max(base_wcs.image_width, base_wcs.image_height))
    sip_norm = max(1.0, max_dim * 0.5)
    res_scale = max(1.0, max_dim / 1280.0)

    u_all = (img_x[valid] - base_wcs.crpix_x) / sip_norm
    v_all = (img_y[valid] - base_wcs.crpix_y) / sip_norm
    du_all = up[valid] - img_x[valid]
    dv_all = vp[valid] - img_y[valid]

    def _fit_order(order: int) -> Optional[TanSipWcs]:
        keep = np.ones(len(u_all), dtype=bool)
        min_req = 18 if order == 3 else 10
        if len(u_all) < min_req:
            return None

        def _design(u_arr: np.ndarray, v_arr: np.ndarray) -> np.ndarray:
            if order == 3:
                return np.column_stack([
                    u_arr * u_arr, u_arr * v_arr, v_arr * v_arr,
                    u_arr ** 3, (u_arr * u_arr) * v_arr, u_arr * (v_arr * v_arr), v_arr ** 3,
                ])
            return np.column_stack([u_arr * u_arr, u_arr * v_arr, v_arr * v_arr])

        D_full = _design(u_all, v_all)
        a_coef = b_coef = None
        for _ in range(2):
            uk, vk = u_all[keep], v_all[keep]
            if len(uk) < min_req:
                return None
            Dk = _design(uk, vk)
            a_coef, _, _, _ = np.linalg.lstsq(Dk, du_all[keep], rcond=None)
            b_coef, _, _, _ = np.linalg.lstsq(Dk, dv_all[keep], rcond=None)
            err = np.hypot(du_all - D_full @ a_coef, dv_all - D_full @ b_coef)
            med_e = float(np.median(err[keep]))
            new_keep = err <= max(3.0 * med_e, 0.5 * res_scale)
            if np.sum(new_keep) >= min_req:
                keep = new_keep

        if a_coef is None or b_coef is None:
            return None

        cand = TanSipWcs(
            crval_ra=base_wcs.crval_ra,
            crval_dec=base_wcs.crval_dec,
            crpix_x=base_wcs.crpix_x,
            crpix_y=base_wcs.crpix_y,
            cd=base_wcs.cd,
            image_width=base_wcs.image_width,
            image_height=base_wcs.image_height,
            a_sip=a_coef,
            b_sip=b_coef,
            sip_norm=sip_norm,
        )
        return cand if _validate_sip_candidate(cand) else None

    for order in (3, 2):
        fitted = _fit_order(order)
        if fitted is not None:
            return fitted
    return lin_wcs
