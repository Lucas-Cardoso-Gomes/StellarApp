"""
Offline Planetary & Lunar Ephemeris Engine.

Supports local JPL SPICE kernels (.bsp in data/ephemeris/) via Skyfield when
installed and available offline, with a self-contained high-accuracy analytical
fallback based on Jean Meeus ("Astronomical Algorithms", 2nd ed.) and IAU 2015
rotational elements for the Moon, Mars, Jupiter, and Saturn.
"""

from __future__ import annotations

from dataclasses import asdict, dataclass
from datetime import datetime, timezone
import math
from pathlib import Path
from typing import Any, Dict, Optional, Tuple

import config

try:
    from skyfield.api import Loader as _SkyfieldLoader  # type: ignore
    HAS_SKYFIELD = True
except Exception:
    _SkyfieldLoader = None  # type: ignore
    HAS_SKYFIELD = False

try:
    import astropy  # type: ignore
    HAS_ASTROPY = True
except Exception:
    HAS_ASTROPY = False


BODY_METADATA: Dict[str, Dict[str, Any]] = {
    "moon": {
        "name": "Lua",
        "type": "Solid",
        "radius_km": 1737.4,
        "flattening": 0.0012,
    },
    "mars": {
        "name": "Marte",
        "type": "Solid",
        "radius_km": 3389.5,
        "flattening": 0.0059,
    },
    "jupiter": {
        "name": "Júpiter",
        "type": "GasGiant",
        "radius_km": 69911.0,
        "flattening": 0.0649,
    },
    "saturn": {
        "name": "Saturno",
        "type": "GasGiant",
        "radius_km": 58232.0,
        "flattening": 0.0980,
    },
}


@dataclass
class PlanetaryEphemeris:
    body_id: str
    timestamp_utc: str
    julian_day: float
    position_angle_deg: float
    apparent_diameter_arcsec: float
    phase_angle_deg: float
    illuminated_fraction: float
    subsolar_lat_deg: float
    subsolar_lon_deg: float
    subobserver_lat_deg: float
    subobserver_lon_deg: float
    libration_lat_deg: float
    libration_lon_deg: float
    source: str

    def to_dict(self) -> Dict[str, Any]:
        return asdict(self)


def _wrap180(deg: float) -> float:
    return ((deg + 180.0) % 360.0) - 180.0


def _wrap360(deg: float) -> float:
    return deg % 360.0


def parse_utc_timestamp(ts: Optional[str]) -> datetime:
    """Parses ISO-8601 or EXIF ('YYYY:MM:DD HH:MM:SS') UTC timestamps; defaults to now UTC."""
    if not ts or not str(ts).strip():
        return datetime.now(timezone.utc)
    s = str(ts).strip()
    if s.endswith("Z"):
        s = s[:-1] + "+00:00"
    # EXIF style YYYY:MM:DD HH:MM:SS
    if len(s) >= 10 and s[4] == ":" and s[7] == ":":
        s = s[:4] + "-" + s[5:7] + "-" + s[8:]
    for fmt in (
        None,
        "%Y-%m-%d %H:%M:%S",
        "%Y-%m-%d %H:%M",
        "%Y-%m-%dT%H:%M:%S",
        "%Y-%m-%d",
    ):
        try:
            dt = datetime.fromisoformat(s) if fmt is None else datetime.strptime(s, fmt)
            if dt.tzinfo is None:
                return dt.replace(tzinfo=timezone.utc)
            return dt.astimezone(timezone.utc)
        except Exception:
            continue
    return datetime.now(timezone.utc)


def datetime_to_jd(dt: datetime) -> float:
    """Converts a UTC datetime to Julian Day (TT/UTC approximation)."""
    dt_utc = dt.astimezone(timezone.utc)
    y = dt_utc.year
    m = dt_utc.month
    d = (
        dt_utc.day
        + (dt_utc.hour + (dt_utc.minute + (dt_utc.second + dt_utc.microsecond / 1e6) / 60.0) / 60.0) / 24.0
    )
    if m <= 2:
        y -= 1
        m += 12
    a = y // 100
    b = 2 - a + (a // 4)
    return int(365.25 * (y + 4716)) + int(30.6001 * (m + 1)) + d + b - 1524.5


def _solar_ecliptic_lon_and_r(T: float) -> Tuple[float, float, float]:
    """Low-precision Solar apparent ecliptic longitude (deg), distance (AU), and obliquity (deg)."""
    L0 = _wrap360(280.46646 + 36000.76983 * T + 0.0003032 * T * T)
    M = _wrap360(357.52911 + 35999.05029 * T - 0.0001537 * T * T)
    Mr = math.radians(M)
    e = 0.016708634 - 0.000042037 * T
    C = (
        (1.914602 - 0.004817 * T - 0.000014 * T * T) * math.sin(Mr)
        + (0.019993 - 0.000101 * T) * math.sin(2.0 * Mr)
        + 0.000289 * math.sin(3.0 * Mr)
    )
    true_lon = _wrap360(L0 + C)
    omega = math.radians(125.04 - 1934.136 * T)
    app_lon = _wrap360(true_lon - 0.00569 - 0.00478 * math.sin(omega))
    nu = Mr + math.radians(C)
    R = (1.000001018 * (1.0 - e * e)) / (1.0 + e * math.cos(nu))
    eps0 = 23.4392911 - 0.0130042 * T
    eps = eps0 + 0.00256 * math.cos(omega)
    return app_lon, R, eps


def _ecliptic_to_equatorial(lon_deg: float, lat_deg: float, eps_deg: float) -> Tuple[float, float]:
    l_r = math.radians(lon_deg)
    b_r = math.radians(lat_deg)
    e_r = math.radians(eps_deg)
    ra = math.atan2(math.sin(l_r) * math.cos(e_r) - math.tan(b_r) * math.sin(e_r), math.cos(l_r))
    dec = math.asin(max(-1.0, min(1.0, math.sin(b_r) * math.cos(e_r) + math.cos(b_r) * math.sin(e_r) * math.sin(l_r))))
    return _wrap360(math.degrees(ra)), math.degrees(dec)


def _compute_lunar_ephemeris_analytical(
    dt: datetime,
    jd: float,
    observer_lat: Optional[float] = None,
    observer_lon: Optional[float] = None,
) -> PlanetaryEphemeris:
    """
    Meeus Ch. 47, 48 & 53 lunar position, optical libration, subsolar point,
    phase angle, apparent diameter, and North Pole position angle P.
    """
    T = (jd - 2451545.0) / 36525.0
    T2 = T * T
    T3 = T2 * T
    T4 = T3 * T

    # Fundamental lunar arguments (degrees)
    Lp = _wrap360(218.3164477 + 481267.88123421 * T - 0.0015786 * T2 + T3 / 538841.0 - T4 / 65194000.0)
    D = _wrap360(297.8501921 + 445267.1114034 * T - 0.0018819 * T2 + T3 / 545868.0 - T4 / 113065000.0)
    M = _wrap360(357.5291092 + 35999.0502909 * T - 0.0001536 * T2 + T3 / 24490000.0)
    Mp = _wrap360(134.9633964 + 477198.8675055 * T + 0.0087414 * T2 + T3 / 69699.0 - T4 / 14712000.0)
    F = _wrap360(93.2720950 + 483202.0175233 * T - 0.0036539 * T2 - T3 / 3526000.0 + T4 / 863310000.0)
    Omega = _wrap360(125.0445479 - 1934.1362891 * T + 0.0020754 * T2 + T3 / 467441.0)

    Dr, Mr, Mpr, Fr = map(math.radians, (D, M, Mp, F))
    E = 1.0 - 0.002516 * T - 0.0000074 * T2

    # Leading periodic terms for longitude (deg), latitude (deg), and distance (km)
    sum_l = (
        6.288774 * math.sin(Mpr)
        + 1.274027 * math.sin(2 * Dr - Mpr)
        + 0.658314 * math.sin(2 * Dr)
        + 0.213618 * math.sin(2 * Mpr)
        - 0.185116 * E * math.sin(Mr)
        - 0.114332 * math.sin(2 * Fr)
        + 0.058793 * math.sin(2 * Dr - 2 * Mpr)
        + 0.057066 * E * math.sin(2 * Dr - Mr - Mpr)
        + 0.053322 * math.sin(2 * Dr + Mpr)
        + 0.045758 * E * math.sin(2 * Dr - Mr)
        - 0.040923 * E * math.sin(Mr - Mpr)
        - 0.034720 * math.sin(Dr)
        - 0.030383 * E * math.sin(Mr + Mpr)
        + 0.015327 * math.sin(2 * Dr - 2 * Fr)
    )
    sum_b = (
        5.128122 * math.sin(Fr)
        + 0.280602 * math.sin(Mpr + Fr)
        + 0.277693 * math.sin(Mpr - Fr)
        + 0.173237 * math.sin(2 * Dr - Fr)
        + 0.055413 * math.sin(2 * Dr - Mpr + Fr)
        + 0.046271 * math.sin(2 * Dr - Mpr - Fr)
        + 0.032573 * math.sin(2 * Dr + Fr)
        + 0.017198 * math.sin(2 * Mpr + Fr)
    )
    sum_r = (
        -20905.355 * math.cos(Mpr)
        - 3699.111 * math.cos(2 * Dr - Mpr)
        - 2955.968 * math.cos(2 * Dr)
        - 569.925 * math.cos(2 * Mpr)
        + 48.888 * E * math.cos(Mr)
        - 3.149 * math.cos(2 * Fr)
        + 246.158 * math.cos(2 * Dr - 2 * Mpr)
        - 152.138 * E * math.cos(2 * Dr - Mr - Mpr)
        - 170.733 * math.cos(2 * Dr + Mpr)
    )

    moon_lon = _wrap360(Lp + sum_l)
    moon_lat = sum_b
    dist_km = 385000.56 + sum_r

    sun_lon, sun_r_au, eps = _solar_ecliptic_lon_and_r(T)
    sun_r_km = sun_r_au * 149597870.7

    # Optical libration (Meeus Ch. 53)
    I_rad = math.radians(1.54242)
    W = math.radians(_wrap360(moon_lon - Omega))
    b_r = math.radians(moon_lat)
    A = math.atan2(
        math.sin(W) * math.cos(b_r) * math.cos(I_rad) - math.sin(b_r) * math.sin(I_rad),
        math.cos(W) * math.cos(b_r),
    )
    lib_lon = _wrap180(math.degrees(A) - F)
    lib_lat = math.degrees(
        math.asin(max(-1.0, min(1.0, -math.sin(W) * math.cos(b_r) * math.sin(I_rad) - math.sin(b_r) * math.cos(I_rad))))
    )

    # Small topocentric parallax libration adjustment if observer coordinates supplied
    if observer_lat is not None and observer_lon is not None:
        gmst_deg = _wrap360(280.46061837 + 360.98564736629 * (jd - 2451545.0))
        lst_deg = _wrap360(gmst_deg + observer_lon)
        ra_m, dec_m = _ecliptic_to_equatorial(moon_lon, moon_lat, eps)
        ha_r = math.radians(_wrap180(lst_deg - ra_m))
        lat_r = math.radians(observer_lat)
        dec_r = math.radians(dec_m)
        horiz_par_deg = math.degrees(math.asin(min(1.0, 6378.137 / max(dist_km, 300000.0))))
        # Approximate diurnal libration (up to ~1 deg)
        lib_lon = _wrap180(lib_lon - horiz_par_deg * math.cos(lat_r) * math.sin(ha_r))
        lib_lat = max(-10.0, min(10.0, lib_lat + horiz_par_deg * (math.sin(lat_r) * math.cos(dec_r) - math.cos(lat_r) * math.sin(dec_r) * math.cos(ha_r))))

    # Subsolar selenographic coordinates (Meeus Ch. 53)
    ratio = dist_km / max(sun_r_km, 1e6)
    lon_h = _wrap360(sun_lon + 180.0 + math.degrees(ratio * math.cos(b_r) * math.sin(math.radians(sun_lon - moon_lon))))
    lat_h = -math.degrees(ratio * math.sin(b_r))
    Wh = math.radians(_wrap360(lon_h - Omega))
    bh_r = math.radians(lat_h)
    Ah = math.atan2(
        math.sin(Wh) * math.cos(bh_r) * math.cos(I_rad) - math.sin(bh_r) * math.sin(I_rad),
        math.cos(Wh) * math.cos(bh_r),
    )
    subsolar_lon = _wrap180(math.degrees(Ah) - F)
    subsolar_lat = math.degrees(
        math.asin(max(-1.0, min(1.0, -math.sin(Wh) * math.cos(bh_r) * math.sin(I_rad) - math.sin(bh_r) * math.cos(I_rad))))
    )

    # Phase angle and illuminated fraction (Meeus Ch. 48)
    psi = math.acos(max(-1.0, min(1.0, math.cos(b_r) * math.cos(math.radians(moon_lon - sun_lon)))))
    phase_rad = math.atan2(sun_r_km * math.sin(psi), dist_km - sun_r_km * math.cos(psi))
    phase_deg = math.degrees(phase_rad)
    illum_frac = 0.5 * (1.0 + math.cos(phase_rad))

    # Position angle P of the Moon's North Pole (Meeus Ch. 53)
    ra_m, dec_m = _ecliptic_to_equatorial(moon_lon, moon_lat, eps)
    V = math.radians(Omega)
    eps_r = math.radians(eps)
    X = math.sin(I_rad) * math.sin(V)
    Y = math.sin(I_rad) * math.cos(V) * math.cos(eps_r) - math.cos(I_rad) * math.sin(eps_r)
    omega_p = math.atan2(X, Y)
    ra_r = math.radians(ra_m)
    P_rad = math.asin(max(-1.0, min(1.0, math.hypot(X, Y) * math.cos(ra_r - omega_p) / max(1e-6, math.cos(math.radians(lib_lat))))))
    pos_angle_deg = math.degrees(P_rad)

    # Apparent angular diameter (arcsec)
    app_diam_arcsec = 2.0 * math.degrees(math.asin(min(1.0, 1737.4 / max(dist_km, 300000.0)))) * 3600.0

    return PlanetaryEphemeris(
        body_id="moon",
        timestamp_utc=dt.astimezone(timezone.utc).isoformat().replace("+00:00", "Z"),
        julian_day=round(jd, 6),
        position_angle_deg=round(pos_angle_deg, 3),
        apparent_diameter_arcsec=round(app_diam_arcsec, 2),
        phase_angle_deg=round(phase_deg, 2),
        illuminated_fraction=round(illum_frac, 4),
        subsolar_lat_deg=round(subsolar_lat, 3),
        subsolar_lon_deg=round(subsolar_lon, 3),
        subobserver_lat_deg=round(lib_lat, 3),
        subobserver_lon_deg=round(lib_lon, 3),
        libration_lat_deg=round(lib_lat, 3),
        libration_lon_deg=round(lib_lon, 3),
        source="analytical_meeus",
    )


# Simplified J2000 orbital elements (a [AU], e, i [deg], Omega [deg], varpi [deg], L0 [deg], n [deg/day])
_ORBITAL_ELEMENTS: Dict[str, Tuple[float, float, float, float, float, float, float]] = {
    "earth":   (1.000000, 0.016709, 0.0000,   0.000, 102.9373, 100.4664, 0.98560911),
    "mars":    (1.523679, 0.093405, 1.8497,  49.558, 336.0602, 355.4330, 0.52403295),
    "jupiter": (5.203363, 0.048393, 1.3053, 100.556,  14.7539,  34.4044, 0.08309121),
    "saturn":  (9.537070, 0.054151, 2.4845, 113.715,  92.4319,  49.9443, 0.03345965),
}

# IAU 2015 rotational elements: (alpha0_deg, delta0_deg, W0_deg, Wdot_deg_per_day, radius_km)
_IAU_ROTATION: Dict[str, Tuple[float, float, float, float, float]] = {
    "mars":    (317.68143, 52.88650, 176.630, 350.89198226, 3389.5),
    "jupiter": (268.05659, 64.49530,  43.300, 870.27000000, 69911.0),  # System II
    "saturn":  ( 40.58900, 83.53700,  38.900, 810.79390240, 58232.0),  # System III
}


def _heliocentric_xyz_ecliptic(planet: str, d_j2000: float) -> Tuple[float, float, float]:
    a, e, inc_d, om_d, varpi_d, L0_d, n_d = _ORBITAL_ELEMENTS[planet]
    L = _wrap360(L0_d + n_d * d_j2000)
    M = math.radians(_wrap360(L - varpi_d))
    # Solve Kepler's equation E - e*sin(E) = M
    E = M
    for _ in range(6):
        E = E - (E - e * math.sin(E) - M) / (1.0 - e * math.cos(E))
    xv = a * (math.cos(E) - e)
    yv = a * math.sqrt(max(0.0, 1.0 - e * e)) * math.sin(E)
    v = math.atan2(yv, xv)
    r = math.hypot(xv, yv)

    w = math.radians(varpi_d - om_d)
    om = math.radians(om_d)
    inc = math.radians(inc_d)
    u = v + w

    x = r * (math.cos(om) * math.cos(u) - math.sin(om) * math.sin(u) * math.cos(inc))
    y = r * (math.sin(om) * math.cos(u) + math.cos(om) * math.sin(u) * math.cos(inc))
    z = r * (math.sin(u) * math.sin(inc))
    return x, y, z


def _compute_planet_ephemeris_analytical(body_id: str, dt: datetime, jd: float) -> PlanetaryEphemeris:
    d = jd - 2451545.0
    xe, ye, ze = _heliocentric_xyz_ecliptic("earth", d)
    xp, yp, zp = _heliocentric_xyz_ecliptic(body_id, d)

    # Geocentric vector from Earth to planet (AU)
    dx, dy, dz = xp - xe, yp - ye, zp - ze
    dist_au = math.sqrt(dx * dx + dy * dy + dz * dz)
    r_sun_au = math.sqrt(xp * xp + yp * yp + zp * zp)

    # Light-time correction (days)
    lt_days = dist_au * 0.0057755183
    d_corr = d - lt_days

    # Ecliptic -> Equatorial (J2000 obliquity 23.4392911 deg)
    eps = math.radians(23.4392911)
    def _ecl_to_eq_vec(x: float, y: float, z: float) -> Tuple[float, float, float]:
        return (
            x,
            y * math.cos(eps) - z * math.sin(eps),
            y * math.sin(eps) + z * math.cos(eps),
        )

    ex, ey, ez = _ecl_to_eq_vec(dx, dy, dz)
    ra_p = math.atan2(ey, ex)
    dec_p = math.asin(max(-1.0, min(1.0, ez / max(1e-9, math.sqrt(ex * ex + ey * ey + ez * ez)))))

    # Sub-Earth vector points from planet toward Earth: (-ex, -ey, -ez)
    obs_vec = (-ex / dist_au, -ey / dist_au, -ez / dist_au)
    # Sub-solar vector points from planet toward Sun: (-xp, -yp, -zp) in equatorial
    sx_eq, sy_eq, sz_eq = _ecl_to_eq_vec(-xp, -yp, -zp)
    s_norm = max(1e-9, math.sqrt(sx_eq * sx_eq + sy_eq * sy_eq + sz_eq * sz_eq))
    sun_vec = (sx_eq / s_norm, sy_eq / s_norm, sz_eq / s_norm)

    # Phase angle
    cos_phase = max(-1.0, min(1.0, obs_vec[0] * sun_vec[0] + obs_vec[1] * sun_vec[1] + obs_vec[2] * sun_vec[2]))
    phase_deg = math.degrees(math.acos(cos_phase))
    illum_frac = 0.5 * (1.0 + cos_phase)

    # IAU planetocentric body-fixed basis
    a0_d, d0_d, W0_d, Wdot, radius_km = _IAU_ROTATION[body_id]
    a0 = math.radians(a0_d)
    d0 = math.radians(d0_d)
    W = math.radians(_wrap360(W0_d + Wdot * d_corr))

    # Planet north pole unit vector N, ascending node Q = Z x N / |Z x N|, and prime meridian axis
    nx, ny, nz = math.cos(d0) * math.cos(a0), math.cos(d0) * math.sin(a0), math.sin(d0)
    qx, qy, qz = -math.sin(a0), math.cos(a0), 0.0
    # R = N x Q
    rx = ny * qz - nz * qy
    ry = nz * qx - nx * qz
    rz = nx * qy - ny * qx

    # Prime meridian axis U = cos(W)*Q + sin(W)*R; East 90 deg axis V = -sin(W)*Q + cos(W)*R
    ux, uy, uz = math.cos(W) * qx + math.sin(W) * rx, math.cos(W) * qy + math.sin(W) * ry, math.cos(W) * qz + math.sin(W) * rz
    vx, vy, vz = -math.sin(W) * qx + math.cos(W) * rx, -math.sin(W) * qy + math.cos(W) * ry, -math.sin(W) * qz + math.cos(W) * rz

    def _vec_to_latlon(vec: Tuple[float, float, float]) -> Tuple[float, float]:
        bx = vec[0] * ux + vec[1] * uy + vec[2] * uz
        by = vec[0] * vx + vec[1] * vy + vec[2] * vz
        bz = vec[0] * nx + vec[1] * ny + vec[2] * nz
        lat = math.degrees(math.asin(max(-1.0, min(1.0, bz))))
        lon = _wrap180(math.degrees(math.atan2(by, bx)))
        return lat, lon

    sub_obs_lat, sub_obs_lon = _vec_to_latlon(obs_vec)
    sub_sun_lat, sub_sun_lon = _vec_to_latlon(sun_vec)

    # Position angle P of the planet's North Pole on the sky plane
    # Sky plane East and North vectors at (ra_p, dec_p)
    east = (-math.sin(ra_p), math.cos(ra_p), 0.0)
    north = (-math.sin(dec_p) * math.cos(ra_p), -math.sin(dec_p) * math.sin(ra_p), math.cos(dec_p))
    p_east = nx * east[0] + ny * east[1] + nz * east[2]
    p_north = nx * north[0] + ny * north[1] + nz * north[2]
    pos_angle_deg = math.degrees(math.atan2(p_east, p_north))

    dist_km = dist_au * 149597870.7
    app_diam_arcsec = 2.0 * math.degrees(math.asin(min(1.0, radius_km / max(dist_km, 1e6)))) * 3600.0

    return PlanetaryEphemeris(
        body_id=body_id,
        timestamp_utc=dt.astimezone(timezone.utc).isoformat().replace("+00:00", "Z"),
        julian_day=round(jd, 6),
        position_angle_deg=round(pos_angle_deg, 3),
        apparent_diameter_arcsec=round(app_diam_arcsec, 2),
        phase_angle_deg=round(phase_deg, 2),
        illuminated_fraction=round(illum_frac, 4),
        subsolar_lat_deg=round(sub_sun_lat, 3),
        subsolar_lon_deg=round(sub_sun_lon, 3),
        subobserver_lat_deg=round(sub_obs_lat, 3),
        subobserver_lon_deg=round(sub_obs_lon, 3),
        libration_lat_deg=0.0,
        libration_lon_deg=0.0,
        source="analytical_iau",
    )


def _find_local_bsp() -> Optional[Path]:
    if not config.EPHEMERIS_DIR.exists():
        return None
    for name in ("de440s.bsp", "de421.bsp", "de430t.bsp"):
        p = config.EPHEMERIS_DIR / name
        if p.exists() and p.is_file():
            return p
    for p in sorted(config.EPHEMERIS_DIR.glob("*.bsp")):
        if p.is_file():
            return p
    return None


def compute_ephemeris(
    body_id: str,
    captured_at_utc: Optional[str] = None,
    observer_lat: Optional[float] = None,
    observer_lon: Optional[float] = None,
) -> PlanetaryEphemeris:
    """
    Computes offline ephemeris for `moon`, `mars`, `jupiter`, or `saturn`.
    Uses local Skyfield SPICE kernel in `data/ephemeris/` if available offline,
    otherwise falls back seamlessly to the analytical Meeus/IAU solver.
    """
    bid = (body_id or "moon").strip().lower()
    if bid not in BODY_METADATA:
        raise ValueError(f"Corpo planetário não suportado: '{body_id}'. Use: {', '.join(BODY_METADATA)}")

    dt = parse_utc_timestamp(captured_at_utc)
    jd = datetime_to_jd(dt)

    # Optional offline Skyfield SPICE enhancement (never downloads over network)
    if HAS_SKYFIELD and _SkyfieldLoader is not None:
        bsp = _find_local_bsp()
        if bsp is not None:
            try:
                loader = _SkyfieldLoader(str(config.EPHEMERIS_DIR), verbose=False)
                ts = loader.timescale(builtin=True)
                eph = loader(bsp.name)
                t = ts.from_datetime(dt)
                earth = eph["earth"]
                target_key = {
                    "moon": "moon",
                    "mars": "mars barycenter",
                    "jupiter": "jupiter barycenter",
                    "saturn": "saturn barycenter",
                }[bid]
                target = eph[target_key]
                sun = eph["sun"]

                astrometric = earth.at(t).observe(target)
                apparent = astrometric.apparent()
                _, _, dist = apparent.radec()
                dist_km = float(dist.km)

                # Use analytical rotational frame + Skyfield precise distance & phase
                base = (
                    _compute_lunar_ephemeris_analytical(dt, jd, observer_lat, observer_lon)
                    if bid == "moon"
                    else _compute_planet_ephemeris_analytical(bid, dt, jd)
                )
                phase_rad = float(astrometric.phase_angle(sun).radians)
                radius_km = float(BODY_METADATA[bid]["radius_km"])
                app_diam = 2.0 * math.degrees(math.asin(min(1.0, radius_km / max(dist_km, 1e5)))) * 3600.0
                base.apparent_diameter_arcsec = round(app_diam, 2)
                base.phase_angle_deg = round(math.degrees(phase_rad), 2)
                base.illuminated_fraction = round(0.5 * (1.0 + math.cos(phase_rad)), 4)
                base.source = f"skyfield:{bsp.name}"
                return base
            except Exception:
                pass

    if bid == "moon":
        return _compute_lunar_ephemeris_analytical(dt, jd, observer_lat, observer_lon)
    return _compute_planet_ephemeris_analytical(bid, dt, jd)
