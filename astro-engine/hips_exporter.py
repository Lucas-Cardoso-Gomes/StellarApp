"""
Pure-NumPy HEALPix NESTED implementation & IVOA HiPS 1.0 Exporter.
Generates Aladin-compatible HiPS tiles (512x512 JPEG, Norder0..max_order),
Norder3/Allsky.jpg, HiPS 1.0 `properties` file, and a 100% offline local `index.html`
at <DATA_DIR>/hips/ in a background thread with live progress status.
"""

from __future__ import annotations

from datetime import datetime, timezone
import math
import os
from pathlib import Path
import shutil
import threading
import time
from typing import Any, Dict, List, Optional, Tuple

import numpy as np
from PIL import Image

import config
import mosaic_builder

SKY_BG_RGB = (5, 7, 12)
HIPS_TILE_WIDTH = 512  # 2^9

# Face layout constants (Gorski et al. 2005, ApJ 622, 759)
_JRLL = np.array([2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4], dtype=np.int64)
_JPLL = np.array([1, 3, 5, 7, 0, 2, 4, 6, 1, 3, 5, 7], dtype=np.int64)

# Bit-interleaving lookup tables for fast vectorized Morton <-> (ix, iy) conversion
_COMPRESS_BITS = np.zeros(256, dtype=np.int64)
_EXPAND_BITS = np.zeros(256, dtype=np.int64)
for _i in range(256):
    _c = 0
    _e = 0
    for _b in range(8):
        if _b < 4 and (_i & (1 << (2 * _b))):
            _c |= (1 << _b)
        if _i & (1 << _b):
            _e |= (1 << (2 * _b))
    _COMPRESS_BITS[_i] = _c
    _EXPAND_BITS[_i] = _e


def xy2pix_nest(ix: np.ndarray, iy: np.ndarray) -> np.ndarray:
    """Interleaves bits of (ix, iy) into HEALPix NESTED within-face index (up to 16-bit coords)."""
    ix_i = np.asarray(ix, dtype=np.int64)
    iy_i = np.asarray(iy, dtype=np.int64)
    x_exp = _EXPAND_BITS[ix_i & 0xFF] | (_EXPAND_BITS[(ix_i >> 8) & 0xFF] << 16)
    y_exp = _EXPAND_BITS[iy_i & 0xFF] | (_EXPAND_BITS[(iy_i >> 8) & 0xFF] << 16)
    return x_exp | (y_exp << 1)


def pix2xy_nest(ipf: np.ndarray) -> Tuple[np.ndarray, np.ndarray]:
    """Extracts (ix, iy) from HEALPix NESTED within-face index (up to 32-bit ipf -> nside <= 65536)."""
    p = np.asarray(ipf, dtype=np.int64)
    px = p
    py = p >> 1
    ix = (
        _COMPRESS_BITS[px & 0xFF]
        | (_COMPRESS_BITS[(px >> 8) & 0xFF] << 4)
        | (_COMPRESS_BITS[(px >> 16) & 0xFF] << 8)
        | (_COMPRESS_BITS[(px >> 24) & 0xFF] << 12)
    )
    iy = (
        _COMPRESS_BITS[py & 0xFF]
        | (_COMPRESS_BITS[(py >> 8) & 0xFF] << 4)
        | (_COMPRESS_BITS[(py >> 16) & 0xFF] << 8)
        | (_COMPRESS_BITS[(py >> 24) & 0xFF] << 12)
    )
    return ix, iy


def pix2ang_nest(nside: int, ipix: np.ndarray | int) -> Tuple[np.ndarray, np.ndarray]:
    """
    Converts HEALPix NESTED pixel index(es) to spherical angles (theta, phi) in radians:
      theta in [0, pi] (colatitude: 0 = North pole, pi = South pole)
      phi   in [0, 2*pi) (RA in radians)
    Exact Gorski et al. (2005) implementation.
    """
    if nside <= 0 or (nside & (nside - 1)) != 0:
        raise ValueError(f"nside must be a power of 2, got {nside}")
    ip = np.asarray(ipix, dtype=np.int64)
    scalar = ip.ndim == 0
    ip_1d = np.atleast_1d(ip)

    npface = np.int64(nside) * np.int64(nside)
    face_num = ip_1d // npface
    ipf = ip_1d - face_num * npface
    ix, iy = pix2xy_nest(ipf)

    jr = _JRLL[face_num] * nside - ix - iy - 1

    z = np.empty(ip_1d.shape, dtype=np.float64)
    nr = np.empty(ip_1d.shape, dtype=np.int64)
    kshift = np.zeros(ip_1d.shape, dtype=np.int64)

    north = jr < nside
    south = jr > 3 * nside
    equat = (~north) & (~south)

    if np.any(north):
        nr_n = jr[north]
        nr[north] = nr_n
        z[north] = 1.0 - (nr_n.astype(np.float64) ** 2) / (3.0 * float(npface))

    if np.any(south):
        nr_s = 4 * nside - jr[south]
        nr[south] = nr_s
        z[south] = (nr_s.astype(np.float64) ** 2) / (3.0 * float(npface)) - 1.0

    if np.any(equat):
        jr_e = jr[equat]
        nr[equat] = nside
        z[equat] = (2 * nside - jr_e).astype(np.float64) * (2.0 / (3.0 * float(nside)))
        kshift[equat] = (jr_e - nside) & 1

    jp = (_JPLL[face_num] * nr + ix - iy + 1 + kshift) // 2
    four_nr = 4 * nr
    jp = np.where(jp > four_nr, jp - four_nr, jp)
    jp = np.where(jp < 1, jp + four_nr, jp)

    phi = (jp.astype(np.float64) - 0.5 * (kshift.astype(np.float64) + 1.0)) * (math.pi / (2.0 * nr.astype(np.float64)))
    phi = np.mod(phi, 2.0 * math.pi)
    theta = np.arccos(np.clip(z, -1.0, 1.0))

    if scalar:
        return np.asarray(float(theta[0])), np.asarray(float(phi[0]))
    return theta.reshape(ip.shape), phi.reshape(ip.shape)


def ang2pix_nest(nside: int, theta: np.ndarray | float, phi: np.ndarray | float) -> np.ndarray:
    """
    Converts spherical angles (theta in [0, pi], phi in radians) to HEALPix NESTED pixel index.
    Exact Gorski et al. (2005) implementation.
    """
    if nside <= 0 or (nside & (nside - 1)) != 0:
        raise ValueError(f"nside must be a power of 2, got {nside}")
    th = np.asarray(theta, dtype=np.float64)
    ph = np.asarray(phi, dtype=np.float64)
    th_b, ph_b = np.broadcast_arrays(th, ph)
    scalar = th_b.ndim == 0
    th_1d = np.atleast_1d(th_b).ravel()
    ph_1d = np.atleast_1d(ph_b).ravel()

    z = np.cos(th_1d)
    za = np.abs(z)
    tt = np.mod(ph_1d, 2.0 * math.pi) / (0.5 * math.pi)  # in [0, 4)

    face_num = np.empty(th_1d.shape, dtype=np.int64)
    ix = np.empty(th_1d.shape, dtype=np.int64)
    iy = np.empty(th_1d.shape, dtype=np.int64)

    equat = za <= (2.0 / 3.0)
    polar = ~equat

    if np.any(equat):
        tt_e = tt[equat]
        z_e = z[equat]
        temp1 = nside * (0.5 + tt_e)
        temp2 = nside * (z_e * 0.75)
        jp = np.floor(temp1 - temp2).astype(np.int64)
        jm = np.floor(temp1 + temp2).astype(np.int64)
        ifp = jp // nside
        ifm = jm // nside

        fn = np.where(
            ifp == ifm,
            (ifp & 3) + 4,
            np.where(ifp < ifm, ifp & 3, (ifm & 3) + 8),
        )
        face_num[equat] = fn
        ix[equat] = jm & (nside - 1)
        iy[equat] = nside - (jp & (nside - 1)) - 1

    if np.any(polar):
        tt_p = tt[polar]
        z_p = z[polar]
        za_p = za[polar]
        ntt = np.minimum(3, np.floor(tt_p).astype(np.int64))
        tp = tt_p - ntt
        tmp = nside * np.sqrt(np.maximum(0.0, 3.0 * (1.0 - za_p)))
        jp = np.minimum(nside - 1, np.floor(tp * tmp).astype(np.int64))
        jm = np.minimum(nside - 1, np.floor((1.0 - tp) * tmp).astype(np.int64))

        north_p = z_p >= 0.0
        face_num[polar] = np.where(north_p, ntt, ntt + 8)
        ix[polar] = np.where(north_p, nside - jm - 1, jp)
        iy[polar] = np.where(north_p, nside - jp - 1, jm)

    npface = np.int64(nside) * np.int64(nside)
    ipix = face_num * npface + xy2pix_nest(ix, iy)
    if scalar:
        return np.asarray(int(ipix[0]), dtype=np.int64)
    return ipix.reshape(th_b.shape)


def radec_to_pix_nest(nside: int, ra_deg: np.ndarray | float, dec_deg: np.ndarray | float) -> np.ndarray:
    theta = np.deg2rad(90.0 - np.asarray(dec_deg, dtype=np.float64))
    phi = np.deg2rad(np.mod(np.asarray(ra_deg, dtype=np.float64), 360.0))
    return ang2pix_nest(nside, theta, phi)


def pix_to_radec_nest(nside: int, ipix: np.ndarray | int) -> Tuple[np.ndarray, np.ndarray]:
    theta, phi = pix2ang_nest(nside, ipix)
    ra_deg = np.mod(np.rad2deg(phi), 360.0)
    dec_deg = 90.0 - np.rad2deg(theta)
    return ra_deg, dec_deg


# ---------------------------------------------------------------------------
# HiPS Export State & Background Worker
# ---------------------------------------------------------------------------

_hips_lock = threading.Lock()
_hips_status: Dict[str, Any] = {
    "state": "idle",  # idle | running | completed | error
    "phase": "",
    "progressPct": 0.0,
    "maxOrder": 3,
    "tileCount": 0,
    "errorMessage": None,
    "finishedAtMs": None,
}


def get_hips_status() -> Dict[str, Any]:
    with _hips_lock:
        return dict(_hips_status)


def _update_hips_status(**kwargs: Any) -> None:
    with _hips_lock:
        _hips_status.update(kwargs)


def _active_mosaic_chunk_set(chunks_dir: Path) -> set[Tuple[int, int]]:
    active: set[Tuple[int, int]] = set()
    if not chunks_dir.exists():
        return active
    for p in chunks_dir.glob("stretched_*_*.png"):
        parts = p.stem.split("_")
        if len(parts) == 3:
            try:
                active.add((int(parts[1]), int(parts[2])))
            except ValueError:
                pass
    return active


class _ChunkSampler:
    """Samples RGB values bilinearly from stretched equirectangular mosaic chunks."""

    def __init__(self, chunks_dir: Path, max_cache: int = 24) -> None:
        self.chunks_dir = chunks_dir
        self.max_cache = max_cache
        self.active = _active_mosaic_chunk_set(chunks_dir)
        self._cache: Dict[Tuple[int, int], np.ndarray] = {}
        self._order: List[Tuple[int, int]] = []

    def _get_chunk(self, cx: int, cy: int) -> Optional[np.ndarray]:
        key = (cx, cy)
        if key not in self.active:
            return None
        arr = self._cache.get(key)
        if arr is not None:
            return arr
        p = self.chunks_dir / f"stretched_{cx}_{cy}.png"
        if not p.exists():
            return None
        with Image.open(p) as im:
            arr = np.asarray(im.convert("RGB"), dtype=np.uint8)
        self._cache[key] = arr
        self._order.append(key)
        if len(self._order) > self.max_cache:
            old = self._order.pop(0)
            self._cache.pop(old, None)
        return arr

    def sample_radec(self, ra_deg: np.ndarray, dec_deg: np.ndarray) -> Tuple[np.ndarray, bool]:
        """
        Samples mosaic at arrays (ra_deg, dec_deg) of shape (H, W).
        Returns (rgb_u8, has_any_active_data).
        """
        h, w = ra_deg.shape
        out = np.empty((h, w, 3), dtype=np.uint8)
        out[...] = SKY_BG_RGB
        if not self.active:
            return out, False

        mx = np.mod((360.0 - np.mod(ra_deg, 360.0)) / 360.0 * config.MOSAIC_WIDTH - 0.5, config.MOSAIC_WIDTH)
        my = np.clip((90.0 - dec_deg) / 180.0 * config.MOSAIC_HEIGHT - 0.5, 0.0, config.MOSAIC_HEIGHT - 1.0)

        ix = np.floor(mx).astype(np.int32)
        iy = np.floor(my).astype(np.int32)
        cx_map = ix // config.CHUNK_SIZE
        cy_map = iy // config.CHUNK_SIZE

        # Fast unique chunk lookup
        unique_keys = np.unique(cy_map * 32 + cx_map)
        any_data = False
        for k in unique_keys:
            cy = int(k // 32)
            cx = int(k % 32)
            chunk = self._get_chunk(cx, cy)
            if chunk is None:
                continue
            mask = (cx_map == cx) & (cy_map == cy)
            if not np.any(mask):
                continue
            any_data = True
            lx = mx[mask] - cx * config.CHUNK_SIZE
            ly = my[mask] - cy * config.CHUNK_SIZE
            x0 = np.clip(np.floor(lx).astype(np.int32), 0, config.CHUNK_SIZE - 1)
            y0 = np.clip(np.floor(ly).astype(np.int32), 0, config.CHUNK_SIZE - 1)
            x1 = np.minimum(x0 + 1, config.CHUNK_SIZE - 1)
            y1 = np.minimum(y0 + 1, config.CHUNK_SIZE - 1)
            fx = (lx - x0).astype(np.float32)[:, None]
            fy = (ly - y0).astype(np.float32)[:, None]

            c00 = chunk[y0, x0].astype(np.float32)
            c10 = chunk[y0, x1].astype(np.float32)
            c01 = chunk[y1, x0].astype(np.float32)
            c11 = chunk[y1, x1].astype(np.float32)
            val = (1.0 - fy) * ((1.0 - fx) * c00 + fx * c10) + fy * ((1.0 - fx) * c01 + fx * c11)
            out[mask] = np.clip(val + 0.5, 0, 255).astype(np.uint8)

        return out, any_data


def _tile_subpixel_offsets(tile_width: int = HIPS_TILE_WIDTH) -> np.ndarray:
    """
    Precomputes nested sub-pixel offset matrix (tile_width x tile_width) matching HiPS 1.0 JPEG layout:
    row = tile_width - 1 - iy_sub, col = ix_sub.
    """
    cols = np.arange(tile_width, dtype=np.int64)
    rows = np.arange(tile_width, dtype=np.int64)
    ix_g, row_g = np.meshgrid(cols, rows)
    iy_g = (tile_width - 1) - row_g
    return xy2pix_nest(ix_g, iy_g)


def _write_hips_properties(out_dir: Path, max_order: int, sky_fraction: float) -> None:
    now_iso = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    props = "\n".join([
        "creator_did          = ivo://stellarapp/local/sky_mosaic",
        "obs_title            = StellarApp Sky Mosaic",
        "obs_description      = Offline astrophotography mosaic generated by StellarApp",
        "obs_regime           = Optical",
        "hips_version         = 1.4",
        "hips_builder         = StellarApp Scientific Engine",
        f"hips_release_date    = {now_iso}",
        "hips_status          = public master clonableOnce",
        "hips_tile_format     = jpeg",
        f"hips_tile_width      = {HIPS_TILE_WIDTH}",
        f"hips_order           = {max_order}",
        "hips_order_min       = 0",
        "hips_frame           = equatorial",
        "dataproduct_type     = image",
        "dataproduct_subtype  = color",
        "hips_pixel_bitpix    = 8",
        f"hips_sky_fraction    = {sky_fraction:.4f}",
        "hips_initial_ra      = 84.0",
        "hips_initial_dec     = 0.0",
        "hips_initial_fov     = 60.0",
        "",
    ])
    (out_dir / "properties").write_text(props, encoding="utf-8")


def _write_hips_index_html(out_dir: Path, max_order: int, tile_count: int, sky_fraction: float) -> None:
    """Writes a tiny 100% offline local index.html (no CDN, no external URLs)."""
    html = f"""<!doctype html>
<html lang="pt-BR">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width,initial-scale=1">
  <title>StellarApp HiPS Export</title>
  <style>
    body {{ margin: 0; padding: 24px; background: #05070c; color: #e2e8f0; font-family: system-ui, sans-serif; }}
    .wrap {{ max-width: 960px; margin: 0 auto; }}
    h1 {{ font-size: 1.4rem; margin: 0 0 8px; }}
    p, li {{ color: #94a3b8; line-height: 1.5; }}
    .meta {{ display: flex; gap: 16px; flex-wrap: wrap; margin: 16px 0; }}
    .card {{ background: #0f172a; border: 1px solid #1e293b; border-radius: 8px; padding: 12px 16px; }}
    .grid {{ display: grid; grid-template-columns: repeat(4, 1fr); gap: 8px; margin-top: 16px; }}
    .grid img {{ width: 100%; border-radius: 6px; border: 1px solid #1e293b; display: block; }}
    a {{ color: #38bdf8; }}
  </style>
</head>
<body>
  <div class="wrap">
    <h1>StellarApp — Mosaico HiPS 1.0 (HEALPix NESTED)</h1>
    <p>Conjunto HiPS local compatível com Aladin Desktop e clientes IVOA HiPS (100% offline).</p>
    <div class="meta">
      <div class="card"><strong>Ordem máx.:</strong> Norder{max_order}</div>
      <div class="card"><strong>Tiles:</strong> {tile_count}</div>
      <div class="card"><strong>Cobertura:</strong> {sky_fraction * 100.0:.2f}%</div>
      <div class="card"><a href="properties">properties</a></div>
    </div>
    <h2>Tiles Base (Norder0 — 12 faces HEALPix)</h2>
    <div class="grid">
      {"".join(f'<img src="Norder0/Dir0/Npix{i}.jpg" alt="Face {i}" loading="lazy">' for i in range(12))}
    </div>
  </div>
</body>
</html>
"""
    (out_dir / "index.html").write_text(html, encoding="utf-8")


def export_hips_sync(
    out_dir: Optional[Path] = None,
    chunks_dir: Optional[Path] = None,
    max_order: Optional[int] = None,
) -> Dict[str, Any]:
    """
    Synchronously exports the current mosaic to a HiPS 1.0 directory tree using
    HEALPix NESTED projection (512x512 JPEG tiles).
    """
    target_dir = out_dir or config.HIPS_DIR
    src_chunks = chunks_dir or config.MOSAIC_CHUNKS_DIR
    if max_order is None:
        env_o = os.environ.get("ASTRO_HIPS_MAX_ORDER", "3").strip()
        max_order = int(env_o) if env_o.isdigit() else 3
    max_order = max(0, min(4, int(max_order)))

    _update_hips_status(
        state="running",
        phase="Preparando exportação HiPS...",
        progressPct=0.0,
        maxOrder=max_order,
        tileCount=0,
        errorMessage=None,
        finishedAtMs=None,
    )

    staging_dir = target_dir.parent / f".staging_hips_{os.getpid()}_{time.time_ns()}"
    staging_dir.mkdir(parents=True, exist_ok=True)

    try:
        sampler = _ChunkSampler(src_chunks)
        sub_offsets = _tile_subpixel_offsets(HIPS_TILE_WIDTH)
        tile_sub_npix = np.int64(HIPS_TILE_WIDTH) * np.int64(HIPS_TILE_WIDTH)

        # Determine active tiles at max_order by projecting active chunk corners & centers
        # into HEALPix NESTED indices (plus always all 12 faces at Norder0).
        active_tiles_by_order: Dict[int, set[int]] = {k: set() for k in range(max_order + 1)}
        active_tiles_by_order[0].update(range(12))

        if sampler.active:
            nside_max = 1 << max_order
            # Sample a dense grid inside every active chunk to find all intersecting max_order tiles
            for cx, cy in sampler.active:
                x0 = cx * config.CHUNK_SIZE
                y0 = cy * config.CHUNK_SIZE
                xs = np.linspace(x0, x0 + config.CHUNK_SIZE - 1, 33)
                ys = np.linspace(y0, y0 + config.CHUNK_SIZE - 1, 33)
                gx, gy = np.meshgrid(xs, ys)
                ras = (360.0 * (1.0 - (gx.ravel() + 0.5) / config.MOSAIC_WIDTH)) % 360.0
                decs = 90.0 - 180.0 * ((gy.ravel() + 0.5) / config.MOSAIC_HEIGHT)
                pix_max = radec_to_pix_nest(nside_max, ras, decs)
                for p in np.unique(pix_max):
                    pi = int(p)
                    for ord_k in range(max_order, -1, -1):
                        active_tiles_by_order[ord_k].add(pi >> (2 * (max_order - ord_k)))

        total_tasks = sum(len(s) for s in active_tiles_by_order.values())
        done_tasks = 0
        written_tiles = 0

        for order in range(0, max_order + 1):
            nside_sub = (1 << order) * HIPS_TILE_WIDTH
            tiles_sorted = sorted(active_tiles_by_order[order])
            _update_hips_status(
                phase=f"Gerando HiPS Norder{order} ({len(tiles_sorted)} tiles)...",
                progressPct=round(100.0 * done_tasks / max(1, total_tasks), 1),
            )
            for npix in tiles_sorted:
                dir_idx = (npix // 10000) * 10000
                tile_dir = staging_dir / f"Norder{order}" / f"Dir{dir_idx}"
                tile_dir.mkdir(parents=True, exist_ok=True)
                tile_path = tile_dir / f"Npix{npix}.jpg"

                base_ipix = np.int64(npix) * tile_sub_npix + sub_offsets
                ra_g, dec_g = pix_to_radec_nest(nside_sub, base_ipix)
                rgb_tile, has_data = sampler.sample_radec(ra_g, dec_g)
                if has_data or order == 0:
                    Image.fromarray(rgb_tile, mode="RGB").save(tile_path, format="JPEG", quality=92, subsampling=0)
                    written_tiles += 1

                done_tasks += 1
                if (done_tasks & 7) == 0 or done_tasks == total_tasks:
                    _update_hips_status(
                        progressPct=round(95.0 * done_tasks / max(1, total_tasks), 1),
                        tileCount=written_tiles,
                    )

        # Build Norder3/Allsky.jpg (27 x 29 grid of 64x64 thumbnails for order 3) when max_order >= 3
        if max_order >= 3:
            _update_hips_status(phase="Gerando Allsky.jpg...", progressPct=96.0)
            allsky_dir = staging_dir / "Norder3"
            allsky_dir.mkdir(parents=True, exist_ok=True)
            thumb = 64
            cols_a, rows_a = 27, 29
            allsky = Image.new("RGB", (cols_a * thumb, rows_a * thumb), SKY_BG_RGB)
            for p_idx in sorted(active_tiles_by_order[3]):
                d_idx = (p_idx // 10000) * 10000
                tp = staging_dir / "Norder3" / f"Dir{d_idx}" / f"Npix{p_idx}.jpg"
                if tp.exists():
                    with Image.open(tp) as tim:
                        small = tim.resize((thumb, thumb), Image.Resampling.LANCZOS)
                        allsky.paste(small, ((p_idx % cols_a) * thumb, (p_idx // cols_a) * thumb))
            allsky.save(allsky_dir / "Allsky.jpg", format="JPEG", quality=88)

        meta = mosaic_builder.get_mosaic_metadata(allow_compute=False)
        sky_frac = float(meta.get("sky_coverage_pct", 0.0)) / 100.0
        _write_hips_properties(staging_dir, max_order=max_order, sky_fraction=sky_frac)
        _write_hips_index_html(staging_dir, max_order=max_order, tile_count=written_tiles, sky_fraction=sky_frac)

        # Publish staging_dir -> target_dir cleanly
        _update_hips_status(phase="Publicando HiPS...", progressPct=98.0)
        target_dir.mkdir(parents=True, exist_ok=True)
        for existing in list(target_dir.iterdir()):
            if existing.name == ".gitkeep":
                continue
            if existing.is_dir():
                shutil.rmtree(existing, ignore_errors=True)
            else:
                existing.unlink(missing_ok=True)
        for item in staging_dir.iterdir():
            shutil.move(str(item), str(target_dir / item.name))

        finished_ms = int(time.time() * 1000)
        _update_hips_status(
            state="completed",
            phase="Concluído",
            progressPct=100.0,
            maxOrder=max_order,
            tileCount=written_tiles,
            errorMessage=None,
            finishedAtMs=finished_ms,
        )
        return get_hips_status()
    except Exception as exc:
        _update_hips_status(
            state="error",
            phase="Falha ao exportar HiPS",
            errorMessage=str(exc),
            finishedAtMs=int(time.time() * 1000),
        )
        raise
    finally:
        shutil.rmtree(staging_dir, ignore_errors=True)


def start_hips_export_async(max_order: Optional[int] = None) -> bool:
    """Starts HiPS export in a background daemon thread if not already running. Returns True if queued."""
    with _hips_lock:
        if _hips_status.get("state") == "running":
            return True
        _hips_status.update({
            "state": "running",
            "phase": "Iniciando exportação HiPS...",
            "progressPct": 0.0,
            "errorMessage": None,
            "finishedAtMs": None,
        })

    def _runner() -> None:
        try:
            export_hips_sync(max_order=max_order)
        except Exception as exc:
            print(f"[AstroEngine] HiPS export falhou: {exc}")

    t = threading.Thread(target=_runner, daemon=True, name="HipsExporter")
    t.start()
    return True
