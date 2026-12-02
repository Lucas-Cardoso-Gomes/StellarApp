"""
Convert mobile Alt-Az pointing + GPS + UTC timestamp into initial J2000 (RA, Dec),
estimated plate scale (arcsec/px), and position angle.
Uses astropy.coordinates when available, with exact IAU spherical trigonometry fallback.
"""

from __future__ import annotations

from datetime import datetime, timezone
import math
from typing import Any, Dict, Optional, Tuple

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


def altaz_to_radec(
    azimuth_deg: float,
    altitude_deg: float,
    timestamp_utc: str,
    latitude_deg: float,
    longitude_deg: float,
    altitude_m: float = 0.0,
) -> Tuple[float, float]:
    """Converts horizontal (Azimuth True N->E, Altitude) to equatorial J2000 (RA, Dec) in degrees."""
    if HAS_ASTROPY:
        loc = EarthLocation(lat=latitude_deg * u.deg, lon=longitude_deg * u.deg, height=altitude_m * u.m)
        t = Time(_parse_utc_iso(timestamp_utc))
        frame = AltAz(obstime=t, location=loc)
        coord = SkyCoord(az=azimuth_deg * u.deg, alt=altitude_deg * u.deg, frame=frame)
        icrs = coord.icrs
        return float(icrs.ra.deg % 360.0), float(icrs.dec.deg)

    dt = _parse_utc_iso(timestamp_utc)
    lst_deg = local_sidereal_time_deg(dt, longitude_deg)

    az = math.radians(azimuth_deg)
    alt = math.radians(altitude_deg)
    lat = math.radians(latitude_deg)

    sin_dec = math.sin(alt) * math.sin(lat) + math.cos(alt) * math.cos(lat) * math.cos(az)
    sin_dec = max(-1.0, min(1.0, sin_dec))
    dec = math.asin(sin_dec)

    cos_dec = math.cos(dec)
    if abs(cos_dec) < 1e-10:
        ha_deg = 0.0
    else:
        y = -math.sin(az) * math.cos(alt) / cos_dec
        x = (math.sin(alt) - math.sin(lat) * sin_dec) / (math.cos(lat) * cos_dec)
        ha_deg = math.degrees(math.atan2(y, x))

    ra_deg = (lst_deg - ha_deg) % 360.0
    return ra_deg, math.degrees(dec)


def estimate_pointing_and_scale(
    telemetry: Dict[str, Any],
    image_width: int,
    image_height: int,
) -> Optional[Dict[str, float]]:
    """
    Extracts initial sky estimate from AstroStacker telemetry.json.
    Returns dict with ra_est_deg, dec_est_deg, arcsec_per_px, fov_h_deg, fov_v_deg, roll_deg.
    """
    try:
        pointing = telemetry.get("pointing", {})
        loc = telemetry.get("location", {})
        optics = telemetry.get("optics", {})
        ts = telemetry.get("timestamp_utc")

        if ts is None or "azimuth_true_deg" not in pointing or "altitude_deg" not in pointing:
            return None

        az = float(pointing["azimuth_true_deg"])
        alt = float(pointing["altitude_deg"])
        roll = float(pointing.get("roll_deg", 0.0))
        lat = float(loc.get("latitude", 0.0))
        lon = float(loc.get("longitude", 0.0))
        elev = float(loc.get("altitude_m", 0.0))

        ra_est, dec_est = altaz_to_radec(az, alt, ts, lat, lon, elev)

        fov_h = float(optics.get("fov_horizontal_deg", 0.0))
        if fov_h <= 0.0 and float(optics.get("focal_length_mm", 0.0)) > 0.0:
            sw = float(optics.get("sensor_width_mm", 0.0))
            fl = float(optics["focal_length_mm"])
            if sw > 0.0:
                fov_h = math.degrees(2.0 * math.atan(sw / (2.0 * fl)))
        if fov_h <= 0.0:
            fov_h = 65.0

        fov_v = float(optics.get("fov_vertical_deg", 0.0))
        if fov_v <= 0.0 and image_width > 0:
            fov_v = fov_h * (image_height / float(image_width))

        arcsec_per_px = (fov_h * 3600.0) / float(max(1, image_width))

        return {
            "ra_est_deg": ra_est,
            "dec_est_deg": dec_est,
            "arcsec_per_px": arcsec_per_px,
            "fov_h_deg": fov_h,
            "fov_v_deg": fov_v,
            "roll_deg": roll,
        }
    except Exception:
        return None
