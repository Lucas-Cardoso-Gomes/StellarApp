"""
Convert mobile Alt-Az pointing + GPS + UTC timestamp into initial J2000 (RA, Dec),
estimated plate scale (arcsec/px), and position angle / rotation prior.
Uses astropy.coordinates when available, with pure-math IAU 1976 precession +
Bennett/Saemundsson atmospheric refraction fallback.
"""

from __future__ import annotations

from datetime import datetime, timezone
import math
from typing import Any, Dict, Optional, Tuple

import numpy as np

try:
    from astropy.coordinates import AltAz, EarthLocation, SkyCoord  # type: ignore
    from astropy.time import Time  # type: ignore
    import astropy.units as u  # type: ignore
    HAS_ASTROPY = True
except Exception:
    HAS_ASTROPY = False


def _parse_utc_iso(ts_utc: str) -> datetime:
    cleaned = ts_utc.strip()
    if cleaned.endswith("Z"):
        cleaned = cleaned[:-1] + "+00:00"
    dt = datetime.fromisoformat(cleaned)
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=timezone.utc)
    return dt.astimezone(timezone.utc)


def _julian_date_utc(dt: datetime) -> float:
    year = dt.year
    month = dt.month
    day = dt.day + (dt.hour + (dt.minute + (dt.second + dt.microsecond / 1e6) / 60.0) / 60.0) / 24.0
    if month <= 2:
        year -= 1
        month += 12
    a = year // 100
    b = 2 - a + (a // 4)
    return math.floor(365.25 * (year + 4716)) + math.floor(30.6001 * (month + 1)) + day + b - 1524.5


def local_sidereal_time_deg(dt: datetime, lon_deg: float) -> float:
    """Greenwich & Local Mean Sidereal Time (IAU 2006 / Meeus formula) in degrees [0, 360)."""
    jd = _julian_date_utc(dt)
    t = (jd - 2451545.0) / 36525.0
    gmst = (
        280.46061837
        + 360.98564736629 * (jd - 2451545.0)
        + 0.000387933 * t * t
        - (t * t * t) / 38710000.0
    )
    return (gmst + lon_deg) % 360.0


def atmospheric_refraction_deg(
    apparent_alt_deg: float,
    altitude_m: float = 0.0,
    temp_c: float = 10.0,
) -> float:
    """
    Bennett (1982) atmospheric refraction correction in degrees:
    true_alt = apparent_alt - refraction_deg.
    Scales standard sea-level pressure (1010 hPa) by barometric altitude.
    """
    if apparent_alt_deg >= 89.9:
        return 0.0
    ha = max(-1.0, float(apparent_alt_deg))
    r_arcmin = 1.0 / math.tan(math.radians(ha + 7.31 / (ha + 4.4)))
    # Pressure/temperature scaling relative to 1010 hPa, 10 C
    p_hpa = 1010.0 * math.exp(-max(0.0, float(altitude_m)) / 8400.0)
    pt_scale = (p_hpa / 1010.0) * (283.0 / (273.0 + float(temp_c)))
    return (r_arcmin * pt_scale) / 60.0


def saemundsson_refraction_deg(
    true_alt_deg: float,
    altitude_m: float = 0.0,
    temp_c: float = 10.0,
) -> float:
    """
    Saemundsson (1986) forward refraction in degrees:
    apparent_alt = true_alt + refraction_deg.
    """
    if true_alt_deg >= 89.9:
        return 0.0
    ht = max(-1.0, float(true_alt_deg))
    r_arcmin = 1.02 / math.tan(math.radians(ht + 10.3 / (ht + 5.11)))
    p_hpa = 1010.0 * math.exp(-max(0.0, float(altitude_m)) / 8400.0)
    pt_scale = (p_hpa / 1010.0) * (283.0 / (273.0 + float(temp_c)))
    return (r_arcmin * pt_scale) / 60.0


def _precession_matrix_iau1976(jd: float) -> np.ndarray:
    """
    IAU 1976 (Lieske) equatorial precession rotation matrix P mapping J2000 -> Epoch of Date.
    Inverse (Date -> J2000) is P.T.
    """
    t = (jd - 2451545.0) / 36525.0
    t2 = t * t
    t3 = t2 * t
    arcsec_to_rad = math.pi / (180.0 * 3600.0)
    zeta = (2306.2181 * t + 0.30188 * t2 + 0.017998 * t3) * arcsec_to_rad
    z = (2306.2181 * t + 1.09468 * t2 + 0.018203 * t3) * arcsec_to_rad
    theta = (2004.3109 * t - 0.42665 * t2 - 0.041833 * t3) * arcsec_to_rad

    cz, sz = math.cos(z), math.sin(z)
    ct, st = math.cos(theta), math.sin(theta)
    czeta, szeta = math.cos(zeta), math.sin(zeta)

    # Astronomical axis-rotation convention (IAU 1976 / Lieske / Meeus):
    # P = R3(-z) @ R2(+theta) @ R3(-zeta)
    # where R3(-a) rotates vectors by +a in RA (increasing RA from J2000 to date).
    rz_neg_z = np.array([[cz, -sz, 0.0], [sz, cz, 0.0], [0.0, 0.0, 1.0]], dtype=np.float64)
    ry_theta = np.array([[ct, 0.0, -st], [0.0, 1.0, 0.0], [st, 0.0, ct]], dtype=np.float64)
    rz_neg_zeta = np.array([[czeta, -szeta, 0.0], [szeta, czeta, 0.0], [0.0, 0.0, 1.0]], dtype=np.float64)
    return rz_neg_z @ ry_theta @ rz_neg_zeta


def precess_j2000_to_date(ra_deg: float, dec_deg: float, jd: float) -> Tuple[float, float]:
    """Precesses equatorial (RA, Dec) from J2000.0 to mean equator/equinox of date (IAU 1976)."""
    ra = math.radians(ra_deg)
    dec = math.radians(dec_deg)
    v = np.array([math.cos(dec) * math.cos(ra), math.cos(dec) * math.sin(ra), math.sin(dec)], dtype=np.float64)
    vp = _precession_matrix_iau1976(jd) @ v
    ra_out = math.degrees(math.atan2(float(vp[1]), float(vp[0]))) % 360.0
    dec_out = math.degrees(math.asin(max(-1.0, min(1.0, float(vp[2])))))
    return ra_out, dec_out


def precess_date_to_j2000(ra_deg: float, dec_deg: float, jd: float) -> Tuple[float, float]:
    """Precesses equatorial (RA, Dec) from mean equator/equinox of date back to J2000.0 (IAU 1976)."""
    ra = math.radians(ra_deg)
    dec = math.radians(dec_deg)
    v = np.array([math.cos(dec) * math.cos(ra), math.cos(dec) * math.sin(ra), math.sin(dec)], dtype=np.float64)
    vp = _precession_matrix_iau1976(jd).T @ v
    ra_out = math.degrees(math.atan2(float(vp[1]), float(vp[0]))) % 360.0
    dec_out = math.degrees(math.asin(max(-1.0, min(1.0, float(vp[2])))))
    return ra_out, dec_out


def altaz_to_radec(
    azimuth_deg: float,
    altitude_deg: float,
    timestamp_utc: str,
    latitude_deg: float,
    longitude_deg: float,
    altitude_m: float = 0.0,
) -> Tuple[float, float]:
    """
    Converts observed horizontal (Azimuth True N->E, Altitude) to equatorial J2000 (RA, Dec) in degrees.
    In no-astropy fallback applies Bennett atmospheric refraction removal and IAU 1976 Date->J2000 precession.
    """
    if HAS_ASTROPY:
        loc = EarthLocation(lat=latitude_deg * u.deg, lon=longitude_deg * u.deg, height=altitude_m * u.m)
        t = Time(_parse_utc_iso(timestamp_utc))
        p_hpa = 1010.0 * math.exp(-max(0.0, float(altitude_m)) / 8400.0)
        frame = AltAz(obstime=t, location=loc, pressure=p_hpa * u.hPa, temperature=10.0 * u.deg_C)
        coord = SkyCoord(az=azimuth_deg * u.deg, alt=altitude_deg * u.deg, frame=frame)
        icrs = coord.icrs
        return float(icrs.ra.deg % 360.0), float(icrs.dec.deg)

    dt = _parse_utc_iso(timestamp_utc)
    jd = _julian_date_utc(dt)
    lst_deg = local_sidereal_time_deg(dt, longitude_deg)

    # Remove atmospheric refraction from observed apparent altitude
    alt_true_deg = float(altitude_deg) - atmospheric_refraction_deg(altitude_deg, altitude_m=altitude_m)
    alt_true_deg = max(-90.0, min(90.0, alt_true_deg))

    az = math.radians(azimuth_deg)
    alt = math.radians(alt_true_deg)
    lat = math.radians(latitude_deg)

    sin_dec = math.sin(alt) * math.sin(lat) + math.cos(alt) * math.cos(lat) * math.cos(az)
    sin_dec = max(-1.0, min(1.0, sin_dec))
    dec = math.asin(sin_dec)

    cos_dec = math.cos(dec)
    if abs(cos_dec) < 1e-10:
        ha_deg = 0.0
    else:
        y = -math.sin(az) * math.cos(alt) / cos_dec
        x = (math.sin(alt) - math.sin(lat) * sin_dec) / (max(1e-10, math.cos(lat)) * cos_dec)
        ha_deg = math.degrees(math.atan2(y, x))

    ra_date_deg = (lst_deg - ha_deg) % 360.0
    dec_date_deg = math.degrees(dec)
    return precess_date_to_j2000(ra_date_deg, dec_date_deg, jd)


def fov_from_focal_35mm_equiv(
    focal_35mm: float,
    image_width: int,
    image_height: int,
) -> Tuple[float, float]:
    """
    Computes (fov_h_deg, fov_v_deg) from 35mm-equivalent focal length preserving image aspect ratio.
    Uses the full-frame 36x24 mm diagonal (43.2666 mm) so 4:3, 16:9, and 3:2 sensors all scale accurately.
    """
    w = float(max(1, image_width))
    h = float(max(1, image_height))
    diag_px = math.hypot(w, h)
    sensor_w_mm = 43.2666153 * (w / diag_px)
    sensor_h_mm = 43.2666153 * (h / diag_px)
    fov_h = math.degrees(2.0 * math.atan(sensor_w_mm / (2.0 * focal_35mm)))
    fov_v = math.degrees(2.0 * math.atan(sensor_h_mm / (2.0 * focal_35mm)))
    return fov_h, fov_v


def _parallactic_angle_deg(
    ra_deg: float,
    dec_deg: float,
    timestamp_utc: str,
    latitude_deg: float,
    longitude_deg: float,
) -> float:
    dt = _parse_utc_iso(timestamp_utc)
    lst_deg = local_sidereal_time_deg(dt, longitude_deg)
    ha = math.radians((lst_deg - ra_deg) % 360.0)
    lat = math.radians(latitude_deg)
    dec = math.radians(dec_deg)
    y = math.sin(ha)
    x = math.tan(lat) * math.cos(dec) - math.sin(dec) * math.cos(ha)
    return math.degrees(math.atan2(y, x))


def estimate_pointing_and_scale(
    telemetry: Optional[Dict[str, Any]],
    image_width: int,
    image_height: int,
    exif_meta: Optional[Dict[str, Any]] = None,
) -> Optional[Dict[str, Any]]:
    """
    Extracts initial sky pointing estimate, scale hint, and rotation prior from telemetry.json
    and/or EXIF metadata (FocalLengthIn35mmFilm).

    Contract §6:
      - If location.gps_fix == False (or lat==lon==0 with no gps_fix=True), skips alt/az->RA/Dec
        (has_pointing=False, ra_est_deg=None, dec_est_deg=None) so the solver goes blind while
        still using the FOV/scale hint.
      - Uses roll_deg + sensor_orientation_deg as rotation prior when available.
      - Uses focal_length_35mm_equiv (telemetry or EXIF) as scale hint when FOV is absent.
    """
    try:
        tel = telemetry if isinstance(telemetry, dict) else {}
        pointing = tel.get("pointing") if isinstance(tel.get("pointing"), dict) else {}
        loc = tel.get("location") if isinstance(tel.get("location"), dict) else {}
        optics = tel.get("optics") if isinstance(tel.get("optics"), dict) else {}
        device = tel.get("device") if isinstance(tel.get("device"), dict) else {}
        ts = tel.get("timestamp_utc")

        # 1. Resolve optics / FOV / scale hint (telemetry first, then EXIF FocalLengthIn35mmFilm)
        fov_h = 0.0
        fov_v = 0.0
        has_scale_hint = False

        raw_fov_h = optics.get("fov_horizontal_deg")
        if raw_fov_h is not None and float(raw_fov_h) > 0.0:
            fov_h = float(raw_fov_h)
            has_scale_hint = True

        if fov_h <= 0.0:
            fl = float(optics.get("focal_length_mm") or 0.0)
            sw = float(optics.get("sensor_width_mm") or 0.0)
            if fl > 0.0 and sw > 0.0:
                fov_h = math.degrees(2.0 * math.atan(sw / (2.0 * fl)))
                has_scale_hint = True

        if fov_h <= 0.0:
            fl35 = optics.get("focal_length_35mm_equiv")
            if fl35 is None and isinstance(exif_meta, dict):
                fl35 = exif_meta.get("focal_length_35mm_equiv")
            if fl35 is not None and float(fl35) > 0.0:
                fov_h, fov_v = fov_from_focal_35mm_equiv(float(fl35), image_width, image_height)
                has_scale_hint = True

        raw_fov_v = optics.get("fov_vertical_deg")
        if raw_fov_v is not None and float(raw_fov_v) > 0.0:
            fov_v = float(raw_fov_v)

        if fov_h <= 0.0 and fov_v > 0.0 and image_height > 0:
            fov_h = fov_v * (image_width / float(image_height))
            has_scale_hint = True

        if fov_h <= 0.0:
            fov_h = 65.0
        if fov_v <= 0.0 and image_width > 0:
            fov_v = fov_h * (image_height / float(image_width))

        arcsec_per_px = (fov_h * 3600.0) / float(max(1, image_width))

        # 2. Check GPS fix & pointing validity
        has_pointing = False
        ra_est: Optional[float] = None
        dec_est: Optional[float] = None
        roll_deg: Optional[float] = float(pointing["roll_deg"]) if "roll_deg" in pointing and pointing["roll_deg"] is not None else None
        sensor_orient = float(device.get("sensor_orientation_deg") or 0.0)
        rotation_prior_deg: Optional[float] = None

        gps_fix = loc.get("gps_fix")
        lat = float(loc.get("latitude") or 0.0)
        lon = float(loc.get("longitude") or 0.0)
        elev = float(loc.get("altitude_m") or 0.0)

        gps_valid = True
        if gps_fix is False:
            gps_valid = False
        elif gps_fix is None and abs(lat) < 1e-6 and abs(lon) < 1e-6:
            gps_valid = False

        if gps_valid and ts is not None and "azimuth_true_deg" in pointing and "altitude_deg" in pointing:
            az = float(pointing["azimuth_true_deg"])
            alt = float(pointing["altitude_deg"])
            ra_est, dec_est = altaz_to_radec(az, alt, str(ts), lat, lon, elev)
            has_pointing = True
            if roll_deg is not None:
                q_deg = _parallactic_angle_deg(ra_est, dec_est, str(ts), lat, lon)
                rot = (q_deg + roll_deg + sensor_orient) % 360.0
                if rot >= 180.0:
                    rot -= 360.0
                rotation_prior_deg = rot

        if not has_pointing and not has_scale_hint:
            return None

        return {
            "has_pointing": has_pointing,
            "has_scale_hint": has_scale_hint,
            "ra_est_deg": ra_est,
            "dec_est_deg": dec_est,
            "arcsec_per_px": arcsec_per_px,
            "fov_h_deg": fov_h,
            "fov_v_deg": fov_v,
            "roll_deg": roll_deg if roll_deg is not None else 0.0,
            "sensor_orientation_deg": sensor_orient,
            "rotation_prior_deg": rotation_prior_deg,
        }
    except Exception:
        return None
