"""
Pure-NumPy FITS 4.0 Writer & Header Reader with full TAN-SIP WCS support.
De-normalizes internal TanSipWcs SIP coefficients from sip_norm into standard FITS
unnormalized A_p_q / B_p_q polynomials, and fits inverse AP_p_q / BP_p_q polynomials
so exports open accurately in Aladin, DS9, PixInsight, Siril, and Astropy.
"""

from __future__ import annotations

from datetime import datetime, timezone
import math
import os
from pathlib import Path
import time
from typing import Any, Dict, List, Optional, Tuple

import numpy as np

from wcs_utils import TanSipWcs

FITS_BLOCK_BYTES = 2880


def _format_card(key: str, value: Any = None, comment: str = "") -> bytes:
    """Formats a single 80-byte FITS header card strictly per FITS 4.0 standard."""
    k = key.upper().strip()[:8]
    if k == "END":
        return b"END".ljust(80, b" ")

    if isinstance(value, bool):
        val_str = f"{'T' if value else 'F':>20s}"
    elif isinstance(value, int):
        val_str = f"{value:>20d}"
    elif isinstance(value, float):
        if not math.isfinite(value):
            value = 0.0
        val_str = f"{value:>20.12E}" if (abs(value) < 1e-4 or abs(value) >= 1e7) and value != 0.0 else f"{value:>20.10f}"
        if len(val_str) > 20:
            val_str = f"{value:>20.11E}"
    elif isinstance(value, str):
        escaped = value.replace("'", "''")
        # Standard FITS string value padded to at least 8 chars inside single quotes
        inner = escaped.ljust(8) if len(escaped) < 8 else escaped
        val_str = f"'{inner}'"
    else:
        val_str = "''"

    card = f"{k:<8s}= {val_str}"
    if comment:
        rem = 80 - len(card) - 3
        if rem > 0:
            card = f"{card} / {comment[:rem]}"
    raw = card.encode("ascii", errors="replace")[:80]
    return raw.ljust(80, b" ")


def _denormalize_sip(a_sip: np.ndarray, b_sip: np.ndarray, sip_norm: float) -> Tuple[int, Dict[str, float], Dict[str, float]]:
    """
    Converts normalized TanSipWcs SIP coefficients into standard FITS unnormalized
    A_{p}_{q} and B_{p}_{q} coefficients where du = sum_{p,q} A_{p}_{q} * u^p * v^q.
    """
    norm = float(sip_norm) if sip_norm and sip_norm > 0.0 else 1.0
    n2 = norm * norm
    n3 = n2 * norm

    a_map: Dict[str, float] = {
        "A_2_0": float(a_sip[0]) / n2,
        "A_1_1": float(a_sip[1]) / n2,
        "A_0_2": float(a_sip[2]) / n2,
    }
    b_map: Dict[str, float] = {
        "B_2_0": float(b_sip[0]) / n2,
        "B_1_1": float(b_sip[1]) / n2,
        "B_0_2": float(b_sip[2]) / n2,
    }
    order = 2
    if len(a_sip) >= 7 and len(b_sip) >= 7:
        order = 3
        a_map.update({
            "A_3_0": float(a_sip[3]) / n3,
            "A_2_1": float(a_sip[4]) / n3,
            "A_1_2": float(a_sip[5]) / n3,
            "A_0_3": float(a_sip[6]) / n3,
        })
        b_map.update({
            "B_3_0": float(b_sip[3]) / n3,
            "B_2_1": float(b_sip[4]) / n3,
            "B_1_2": float(b_sip[5]) / n3,
            "B_0_3": float(b_sip[6]) / n3,
        })
    return order, a_map, b_map


def _fit_inverse_sip_cards(wcs: TanSipWcs, order: int) -> Tuple[Dict[str, float], Dict[str, float]]:
    """Fits FITS inverse SIP polynomials AP_p_q / BP_p_q mapping intermediate (up, vp) -> (u - up, v - vp)."""
    gx_1d = np.linspace(0.0, max(1.0, float(wcs.image_width - 1)), 21)
    gy_1d = np.linspace(0.0, max(1.0, float(wcs.image_height - 1)), 21)
    gx, gy = np.meshgrid(gx_1d, gy_1d)
    u = gx.ravel() - wcs.crpix_x
    v = gy.ravel() - wcs.crpix_y
    up, vp = wcs._apply_forward_sip(u, v)
    du_inv = u - up
    dv_inv = v - vp

    # Normalize during fit for numerical stability, then de-normalize
    norm = max(1.0, float(max(wcs.image_width, wcs.image_height)) * 0.5)
    un = up / norm
    vn = vp / norm

    terms: List[Tuple[int, int]] = [(1, 0), (0, 1), (2, 0), (1, 1), (0, 2)]
    if order >= 3:
        terms.extend([(3, 0), (2, 1), (1, 2), (0, 3)])

    D = np.column_stack([(un ** p) * (vn ** q) for p, q in terms])
    ap_coef, _, _, _ = np.linalg.lstsq(D, du_inv, rcond=None)
    bp_coef, _, _, _ = np.linalg.lstsq(D, dv_inv, rcond=None)

    ap_map: Dict[str, float] = {}
    bp_map: Dict[str, float] = {}
    for idx, (p, q) in enumerate(terms):
        scale = norm ** (p + q)
        ap_map[f"AP_{p}_{q}"] = float(ap_coef[idx]) / scale
        bp_map[f"BP_{p}_{q}"] = float(bp_coef[idx]) / scale
    return ap_map, bp_map


def write_tan_sip_fits(
    out_path: Path,
    image_rgb: np.ndarray,
    wcs: TanSipWcs,
    extra_meta: Optional[Dict[str, Any]] = None,
) -> Path:
    """
    Writes a FITS 4.0 file with float32 planar RGB data (NAXIS1=W, NAXIS2=H, NAXIS3=3)
    and a valid TAN-SIP WCS header with SIP coefficients de-normalized from sip_norm.
    """
    out_path.parent.mkdir(parents=True, exist_ok=True)
    arr = np.asarray(image_rgb, dtype=np.float32)
    if arr.ndim == 2:
        h, w = arr.shape
        planar = arr[None, :, :]
        naxis3 = 1
    else:
        h, w = arr.shape[:2]
        naxis3 = arr.shape[2]
        planar = np.transpose(arr, (2, 0, 1))

    has_sip = wcs.a_sip is not None and wcs.b_sip is not None and len(wcs.a_sip) >= 3
    ctype1 = "RA---TAN-SIP" if has_sip else "RA---TAN"
    ctype2 = "DEC--TAN-SIP" if has_sip else "DEC--TAN"

    cards: List[bytes] = [
        _format_card("SIMPLE", True, "FITS 4.0 standard"),
        _format_card("BITPIX", -32, "IEEE 32-bit floating point"),
        _format_card("NAXIS", 3 if naxis3 > 1 else 2, "Number of data axes"),
        _format_card("NAXIS1", int(w), "Image width in pixels"),
        _format_card("NAXIS2", int(h), "Image height in pixels"),
    ]
    if naxis3 > 1:
        cards.append(_format_card("NAXIS3", int(naxis3), "RGB color planes (R, G, B)"))

    cards.extend([
        _format_card("EXTEND", True, "FITS dataset may contain extensions"),
        _format_card("ORIGIN", "StellarApp", "AstroObservatory Scientific Engine"),
        _format_card("DATE", datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S"), "UTC export time"),
        _format_card("WCSAXES", 2, "Number of WCS axes"),
        _format_card("RADESYS", "ICRS", "Equatorial coordinate system"),
        _format_card("EQUINOX", 2000.0, "Equinox of coordinates"),
        _format_card("CTYPE1", ctype1, "RA gnomonic projection"),
        _format_card("CTYPE2", ctype2, "Dec gnomonic projection"),
        _format_card("CUNIT1", "deg", "Axis 1 unit"),
        _format_card("CUNIT2", "deg", "Axis 2 unit"),
        _format_card("CRVAL1", float(wcs.crval_ra), "Reference RA (deg)"),
        _format_card("CRVAL2", float(wcs.crval_dec), "Reference Dec (deg)"),
        # FITS pixel coordinates are 1-based; TanSipWcs crpix is 0-based
        _format_card("CRPIX1", float(wcs.crpix_x) + 1.0, "Reference pixel X (1-based)"),
        _format_card("CRPIX2", float(wcs.crpix_y) + 1.0, "Reference pixel Y (1-based)"),
        _format_card("CD1_1", float(wcs.cd[0, 0]), "WCS CD matrix (deg/px)"),
        _format_card("CD1_2", float(wcs.cd[0, 1]), "WCS CD matrix (deg/px)"),
        _format_card("CD2_1", float(wcs.cd[1, 0]), "WCS CD matrix (deg/px)"),
        _format_card("CD2_2", float(wcs.cd[1, 1]), "WCS CD matrix (deg/px)"),
        _format_card("PIXSCALE", round(wcs.pixel_scale_arcsec, 4), "Pixel scale (arcsec/px)"),
    ])

    if has_sip and wcs.a_sip is not None and wcs.b_sip is not None:
        order, a_map, b_map = _denormalize_sip(wcs.a_sip, wcs.b_sip, wcs.sip_norm)
        cards.append(_format_card("A_ORDER", order, "SIP forward X distortion order"))
        for k, v in a_map.items():
            cards.append(_format_card(k, v, "SIP forward X coefficient"))
        cards.append(_format_card("B_ORDER", order, "SIP forward Y distortion order"))
        for k, v in b_map.items():
            cards.append(_format_card(k, v, "SIP forward Y coefficient"))

        ap_map, bp_map = _fit_inverse_sip_cards(wcs, order)
        cards.append(_format_card("AP_ORDER", order, "SIP inverse X distortion order"))
        for k, v in ap_map.items():
            cards.append(_format_card(k, v, "SIP inverse X coefficient"))
        cards.append(_format_card("BP_ORDER", order, "SIP inverse Y distortion order"))
        for k, v in bp_map.items():
            cards.append(_format_card(k, v, "SIP inverse Y coefficient"))

    if isinstance(extra_meta, dict):
        field_map = [
            ("totalIntegrationSec", "EXPTIME", "Total integration time (s)"),
            ("photometricZeroPoint", "ZEROPT", "Photometric zero point (V mag)"),
            ("limitingMag", "LIMMAG", "5-sigma limiting V magnitude"),
            ("skyBrightnessMagArcsec2", "SKYMAG", "Sky brightness (mag/arcsec^2)"),
            ("fwhmArcsec", "FWHM", "Median star FWHM (arcsec)"),
            ("elongation", "ELONG", "Median star elongation (a/b)"),
            ("qualityScore", "QUALSCOR", "Capture quality score (0-100)"),
        ]
        for src_k, fits_k, comm in field_map:
            val = extra_meta.get(src_k)
            if val is not None and isinstance(val, (int, float)) and math.isfinite(float(val)):
                cards.append(_format_card(fits_k, float(val), comm))

    cards.append(_format_card("END"))
    header_bytes = b"".join(cards)
    rem_h = len(header_bytes) % FITS_BLOCK_BYTES
    if rem_h != 0:
        header_bytes += b" " * (FITS_BLOCK_BYTES - rem_h)

    data_be = np.ascontiguousarray(planar, dtype=">f4").tobytes()
    rem_d = len(data_be) % FITS_BLOCK_BYTES
    pad_d = b"\x00" * (FITS_BLOCK_BYTES - rem_d) if rem_d != 0 else b""

    tmp_path = out_path.with_name(f".{out_path.name}.{os.getpid()}.{time.time_ns()}.tmp")
    try:
        with open(tmp_path, "wb") as f:
            f.write(header_bytes)
            f.write(data_be)
            if pad_d:
                f.write(pad_d)
        os.replace(tmp_path, out_path)
    finally:
        if tmp_path.exists():
            try:
                tmp_path.unlink(missing_ok=True)
            except OSError:
                pass
    return out_path


def read_fits_header(fits_path: Path) -> Dict[str, Any]:
    """Pure-Python FITS primary header parser returning keyword -> typed value."""
    hdr: Dict[str, Any] = {}
    with open(fits_path, "rb") as f:
        while True:
            block = f.read(FITS_BLOCK_BYTES)
            if not block:
                break
            for off in range(0, len(block), 80):
                card = block[off : off + 80].decode("ascii", errors="ignore")
                key = card[:8].strip()
                if key == "END":
                    return hdr
                if len(card) < 10 or card[8:10] != "= ":
                    continue
                rhs = card[10:].strip()
                if rhs.startswith("'"):
                    end_q = rhs.find("'", 1)
                    val_s = rhs[1:end_q].strip() if end_q > 0 else rhs.strip("'")
                    hdr[key] = val_s
                else:
                    val_part = rhs.split("/", 1)[0].strip()
                    if val_part == "T":
                        hdr[key] = True
                    elif val_part == "F":
                        hdr[key] = False
                    else:
                        try:
                            if "." in val_part or "E" in val_part.upper():
                                hdr[key] = float(val_part)
                            else:
                                hdr[key] = int(val_part)
                        except ValueError:
                            hdr[key] = val_part
    return hdr


def fits_header_to_wcs(hdr: Dict[str, Any]) -> TanSipWcs:
    """Reconstructs a TanSipWcs from a standard unnormalized FITS TAN-SIP header (sip_norm=1.0)."""
    w = int(hdr["NAXIS1"])
    h = int(hdr["NAXIS2"])
    crval_ra = float(hdr["CRVAL1"])
    crval_dec = float(hdr["CRVAL2"])
    crpix_x = float(hdr["CRPIX1"]) - 1.0
    crpix_y = float(hdr["CRPIX2"]) - 1.0
    cd = np.array([
        [float(hdr["CD1_1"]), float(hdr["CD1_2"])],
        [float(hdr["CD2_1"]), float(hdr["CD2_2"])],
    ], dtype=np.float64)

    a_order = int(hdr.get("A_ORDER") or 0)
    b_order = int(hdr.get("B_ORDER") or 0)
    a_sip = b_sip = None
    if a_order >= 2 and b_order >= 2:
        if a_order >= 3 and b_order >= 3:
            a_sip = np.array([
                float(hdr.get("A_2_0", 0.0)),
                float(hdr.get("A_1_1", 0.0)),
                float(hdr.get("A_0_2", 0.0)),
                float(hdr.get("A_3_0", 0.0)),
                float(hdr.get("A_2_1", 0.0)),
                float(hdr.get("A_1_2", 0.0)),
                float(hdr.get("A_0_3", 0.0)),
            ], dtype=np.float64)
            b_sip = np.array([
                float(hdr.get("B_2_0", 0.0)),
                float(hdr.get("B_1_1", 0.0)),
                float(hdr.get("B_0_2", 0.0)),
                float(hdr.get("B_3_0", 0.0)),
                float(hdr.get("B_2_1", 0.0)),
                float(hdr.get("B_1_2", 0.0)),
                float(hdr.get("B_0_3", 0.0)),
            ], dtype=np.float64)
        else:
            a_sip = np.array([
                float(hdr.get("A_2_0", 0.0)),
                float(hdr.get("A_1_1", 0.0)),
                float(hdr.get("A_0_2", 0.0)),
            ], dtype=np.float64)
            b_sip = np.array([
                float(hdr.get("B_2_0", 0.0)),
                float(hdr.get("B_1_1", 0.0)),
                float(hdr.get("B_0_2", 0.0)),
            ], dtype=np.float64)

    return TanSipWcs(
        crval_ra=crval_ra,
        crval_dec=crval_dec,
        crpix_x=crpix_x,
        crpix_y=crpix_y,
        cd=cd,
        image_width=w,
        image_height=h,
        a_sip=a_sip,
        b_sip=b_sip,
        sip_norm=1.0,
    )
