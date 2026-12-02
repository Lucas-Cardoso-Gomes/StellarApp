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
    # 2nd-order SIP forward distortion coefficients (u, v -> du, dv)
    # Terms: [u^2, u*v, v^2]
    a_sip: Optional[np.ndarray] = field(default=None)
    b_sip: Optional[np.ndarray] = field(default=None)

    def __post_init__(self) -> None:
        self.cd = np.asarray(self.cd, dtype=np.float64).reshape(2, 2)
        self.cd_inv = np.linalg.inv(self.cd)

    def _apply_forward_sip(self, u: np.ndarray, v: np.ndarray) -> Tuple[np.ndarray, np.ndarray]:
        if self.a_sip is None or self.b_sip is None:
            return u, v
        u2 = u * u
        uv = u * v
        v2 = v * v
        du = self.a_sip[0] * u2 + self.a_sip[1] * uv + self.a_sip[2] * v2
        dv = self.b_sip[0] * u2 + self.b_sip[1] * uv + self.b_sip[2] * v2
        return u + du, v + dv

    def _invert_sip(self, up: np.ndarray, vp: np.ndarray) -> Tuple[np.ndarray, np.ndarray]:
        if self.a_sip is None or self.b_sip is None:
            return up, vp
        # 3-iteration fixed-point inversion (exact to <1e-5 px for small optical distortion)
        u = up.copy()
        v = vp.copy()
        for _ in range(3):
            u2 = u * u
            uv = u * v
            v2 = v * v
            du = self.a_sip[0] * u2 + self.a_sip[1] * uv + self.a_sip[2] * v2
            dv = self.b_sip[0] * u2 + self.b_sip[1] * uv + self.b_sip[2] * v2
            u = up - du
            v = vp - dv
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

        u, v = self._invert_sip(up, vp)
        return u + self.crpix_x, v + self.crpix_y

    @property
    def pixel_scale_arcsec(self) -> float:
        det = abs(float(np.linalg.det(self.cd)))
        return math.sqrt(det) * 3600.0

    @property
    def fov_deg(self) -> Tuple[float, float]:
        scale = self.pixel_scale_arcsec / 3600.0
        return self.image_width * scale, self.image_height * scale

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
        )


def fit_sip_distortion(
    base_wcs: TanSipWcs,
    img_x: np.ndarray,
    img_y: np.ndarray,
    cat_ra: np.ndarray,
    cat_dec: np.ndarray,
) -> TanSipWcs:
    """Fits 2nd-order SIP polynomial residuals if enough matched stars (>=10) exist."""
    if len(img_x) < 10:
        return base_wcs

    # Ideal distorted-free pixel coordinates from linear TAN WCS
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

    u = img_x[valid] - base_wcs.crpix_x
    v = img_y[valid] - base_wcs.crpix_y
    up_rel = up[valid] - base_wcs.crpix_x
    vp_rel = vp[valid] - base_wcs.crpix_y

    du = up_rel - u
    dv = vp_rel - v

    design = np.column_stack([u * u, u * v, v * v])
    a_coef, _, _, _ = np.linalg.lstsq(design, du, rcond=None)
    b_coef, _, _, _ = np.linalg.lstsq(design, dv, rcond=None)

    # Reject unstable polynomial blowup
    max_corr = max(np.max(np.abs(design @ a_coef)), np.max(np.abs(design @ b_coef)))
    if max_corr > 60.0:
        return base_wcs

    return TanSipWcs(
        crval_ra=base_wcs.crval_ra,
        crval_dec=base_wcs.crval_dec,
        crpix_x=base_wcs.crpix_x,
        crpix_y=base_wcs.crpix_y,
        cd=base_wcs.cd,
        image_width=base_wcs.image_width,
        image_height=base_wcs.image_height,
        a_sip=a_coef,
        b_sip=b_coef,
    )
