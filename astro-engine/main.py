"""
Python Scientific Engine Service (FastAPI on 127.0.0.1:8011 by default).
Processes queued captures sequentially in a background worker thread:
  SOLVING_WCS -> BLENDING_MOSAIC -> GENERATING_TILES -> COMPLETED / FAILED
Notifies C# ASP.NET Core backend via internal webhook & updates mosaic/tile artifacts.
"""

from __future__ import annotations

import base64
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import hashlib
import json
import math
import os
from pathlib import Path
import queue
import shutil
import sqlite3
import threading
import time
import traceback
from typing import Any, Dict, List, Optional, Set
import uuid
import zlib

from fastapi import FastAPI, HTTPException
import httpx
import numpy as np
from PIL import Image
from pydantic import BaseModel
import uvicorn

import config
import fits_export
import hips_exporter
import hw_accel
import metadata_extractor
import mosaic_builder
import photometry
import plate_solver
import telemetry_to_radec
import tile_generator
import transients
from wcs_utils import TanSipWcs

ENGINE_SERVICE_ID = "astro-observatory-engine"

app = FastAPI(title="AstroObservatory Scientific Engine", version="1.0.0")

_job_queue: queue.Queue[Dict[str, Any]] = queue.Queue()
_queue_lock = threading.Lock()
_active_job: Optional[str] = None
_queued_ids: Set[str] = set()
_force_reprocess_ids: Set[str] = set()
_token_lock = threading.Lock()
_cached_internal_token: Optional[str] = None
_reprocess_job_seq: int = 0
_reprocess_pending_job_id: Optional[int] = None
_reprocess_status: Dict[str, Any] = {
    "state": "idle",  # idle | queued | running | completed | error
    "job_id": 0,
    "phase": "",
    "total_captures": 0,
    "processed_captures": 0,
    "skipped_captures": 0,
    "active_chunks": 0,
    "sky_coverage_pct": 0.0,
    "mosaic_version": 0,
    "error_message": None,
    "started_at_ms": None,
    "finished_at_ms": None,
}


def _get_reprocess_status() -> Dict[str, Any]:
    with _queue_lock:
        return dict(_reprocess_status)


def _update_reprocess_status(**updates: Any) -> None:
    with _queue_lock:
        _reprocess_status.update(updates)


def _open_sqlite(db_path: Path, timeout: float = 10.0) -> sqlite3.Connection:
    conn = sqlite3.connect(str(db_path), timeout=timeout)
    conn.execute("PRAGMA busy_timeout=10000")
    return conn


def _get_internal_token(force_reload: bool = False) -> Optional[str]:
    """
    Resolves X-Astro-Internal-Token per Contract §1:
      1. Environment variable ASTRO_INTERNAL_TOKEN (if set and non-empty).
      2. Lazily read from <DATA_DIR>/.internal_token (re-read if missing or force_reload=True).
    """
    global _cached_internal_token
    env_tok = os.environ.get("ASTRO_INTERNAL_TOKEN", "").strip()
    if env_tok:
        return env_tok
    with _token_lock:
        if not force_reload and _cached_internal_token:
            return _cached_internal_token
        tok_path = config.DATA_DIR / ".internal_token"
        if tok_path.exists():
            try:
                tok = tok_path.read_text(encoding="utf-8").strip()
                if tok:
                    _cached_internal_token = tok
                    return tok
            except OSError as exc:
                print(f"[AstroEngine] Aviso ao ler {tok_path}: {exc}")
        return _cached_internal_token


def _ensure_preview_jpg(
    image_rgb: np.ndarray,
    capture_dir: Path,
    is_linear: bool = True,
    force: bool = False,
    wb_gains: Optional[List[float]] = None,
) -> str:
    """Generates a clean sRGB JPEG preview (resizing cleanly for already-stretched photos)."""
    preview_path = capture_dir / "preview_stretched.jpg"
    if not force and preview_path.exists() and preview_path.stat().st_size > 0:
        return preview_path.name

    if not is_linear:
        rgb_u8 = np.clip(image_rgb * 255.0 + 0.5, 0, 255).astype(np.uint8)
        im = Image.fromarray(rgb_u8, mode="RGB")
    else:
        lin_rgb, _ = mosaic_builder.prepare_capture_for_mosaic(
            image_rgb, is_linear=True, wb_gains=wb_gains, for_preview=True
        )
        disp = mosaic_builder.linear_to_srgb(lin_rgb)
        rgb_u8 = np.clip(disp * 255.0 + 0.5, 0, 255).astype(np.uint8)
        im = Image.fromarray(rgb_u8, mode="RGB")

    max_side = max(im.size)
    if max_side > 1600:
        scale = 1600.0 / float(max_side)
        new_size = (max(1, int(round(im.size[0] * scale))), max(1, int(round(im.size[1] * scale))))
        im = im.resize(new_size, Image.Resampling.LANCZOS)

    im.save(preview_path, format="JPEG", quality=92, subsampling=0)
    return preview_path.name


def _post_status(capture_id: str, payload: Dict[str, Any]) -> None:
    base = config.BACKEND_WEBHOOK_BASE
    url = f"{base}/api/internal/captures/{capture_id}/status"
    verify_tls = not base.lower().startswith(("https://127.0.0.1", "https://localhost", "https://[::1]"))
    try:
        with httpx.Client(timeout=10.0, verify=verify_tls) as client:
            tok = _get_internal_token(force_reload=False)
            headers = {"X-Astro-Internal-Token": tok} if tok else {}
            resp = client.post(url, json=payload, headers=headers)
            if resp.status_code in (401, 403):
                # Re-read .internal_token lazily in case C# created/rotated it after Python started
                tok2 = _get_internal_token(force_reload=True)
                if tok2 and tok2 != tok:
                    resp = client.post(url, json=payload, headers={"X-Astro-Internal-Token": tok2})
            resp.raise_for_status()
    except Exception as exc:
        print(f"[AstroEngine] Webhook falhou para {capture_id} ({url}): {exc}; usando fallback SQLite.")
        _fallback_update_sqlite(capture_id, payload)


def _fallback_update_sqlite(capture_id: str, payload: Dict[str, Any]) -> None:
    if not config.OBSERVATORY_DB.exists():
        return
    conn: Optional[sqlite3.Connection] = None
    try:
        conn = _open_sqlite(config.OBSERVATORY_DB, timeout=10.0)
        cur = conn.cursor()
        has_err_key = "errorMessage" in payload
        err_val = payload.get("errorMessage")
        if err_val == "":
            err_val = None
        cols = _table_columns(conn, "Captures")
        has_exp_src = "ExposureSource" in cols
        extra_sets: List[str] = []
        params: list[Any] = [
            payload.get("status"),
            1 if has_err_key else 0,
            err_val,
            payload.get("solveMode"),
            1 if payload.get("isBlindSolve") else (0 if payload.get("isBlindSolve") is False else None),
            payload.get("solvedRaDeg"),
            payload.get("solvedDecDeg"),
            payload.get("solvedFovHorizontalDeg"),
            payload.get("solvedFovVerticalDeg"),
            payload.get("solvedRotationDeg"),
            payload.get("rmsErrorArcsec"),
            payload.get("matchedStars"),
            payload.get("footprintJson"),
            payload.get("wcsJsonPath"),
            payload.get("previewFileName"),
            payload.get("singleExposureSec"),
            payload.get("totalIntegrationSec"),
            payload.get("iso"),
            payload.get("deviceModel"),
        ]
        if has_exp_src:
            extra_sets.append(
                "ExposureSource = CASE WHEN ExposureSource IS NULL OR ExposureSource = 'NONE' THEN COALESCE(?, ExposureSource) ELSE ExposureSource END"
            )
            params.append(payload.get("exposureSource"))

        # Contract §3 quality / photometry fields (only update if columns exist in Captures)
        contract_cols = [
            ("LimitingMag", "limitingMag"),
            ("SkyBrightnessMagArcsec2", "skyBrightnessMagArcsec2"),
            ("PhotometricZeroPoint", "photometricZeroPoint"),
            ("FwhmArcsec", "fwhmArcsec"),
            ("Elongation", "elongation"),
            ("QualityScore", "qualityScore"),
            ("DetectedStars", "detectedStars"),
        ]
        for db_col, json_key in contract_cols:
            if db_col in cols and json_key in payload:
                extra_sets.append(f"{db_col} = COALESCE(?, {db_col})")
                params.append(payload.get(json_key))

        extra_sql = (",\n                " + ",\n                ".join(extra_sets)) if extra_sets else ""
        params.append(capture_id)
        cur.execute(
            f"""
            UPDATE Captures
            SET Status = COALESCE(?, Status),
                ErrorMessage = CASE WHEN ? THEN ? ELSE ErrorMessage END,
                SolveMode = COALESCE(?, SolveMode),
                IsBlindSolve = COALESCE(?, IsBlindSolve),
                SolvedRaDeg = COALESCE(?, SolvedRaDeg),
                SolvedDecDeg = COALESCE(?, SolvedDecDeg),
                SolvedFovHorizontalDeg = COALESCE(?, SolvedFovHorizontalDeg),
                SolvedFovVerticalDeg = COALESCE(?, SolvedFovVerticalDeg),
                SolvedRotationDeg = COALESCE(?, SolvedRotationDeg),
                RmsErrorArcsec = COALESCE(?, RmsErrorArcsec),
                MatchedStars = COALESCE(?, MatchedStars),
                FootprintJson = COALESCE(?, FootprintJson),
                WcsJsonPath = COALESCE(?, WcsJsonPath),
                PreviewFileName = COALESCE(?, PreviewFileName),
                SingleExposureSec = COALESCE(SingleExposureSec, ?),
                TotalIntegrationSec = COALESCE(TotalIntegrationSec, ?),
                Iso = COALESCE(Iso, ?),
                DeviceModel = COALESCE(DeviceModel, ?){extra_sql}
            WHERE CaptureId = ?
            """,
            tuple(params),
        )
        conn.commit()
    except Exception as exc:
        print(f"[AstroEngine] Erro no fallback SQLite para {capture_id}: {exc}")
        traceback.print_exc()
    finally:
        if conn is not None:
            try:
                conn.close()
            except Exception:
                pass


def _table_columns(conn: sqlite3.Connection, table: str) -> set[str]:
    try:
        return {str(r[1]) for r in conn.execute(f"PRAGMA table_info({table})").fetchall()}
    except Exception:
        return set()


def _get_capture_layer_settings(capture_id: str) -> tuple[float, bool, float, int, str]:
    """Returns (opacity, is_visible, feather_pct, layer_order, created_utc) for capture_id from SQLite."""
    if not config.OBSERVATORY_DB.exists():
        return 1.0, True, 8.0, 0, ""
    conn: Optional[sqlite3.Connection] = None
    try:
        conn = _open_sqlite(config.OBSERVATORY_DB, timeout=5.0)
        cols = _table_columns(conn, "Captures")
        if {"Opacity", "IsVisible", "FeatherPct"}.issubset(cols):
            lo_col = "COALESCE(LayerOrder, 0)" if "LayerOrder" in cols else "0"
            cu_col = "COALESCE(CreatedUtc, '')" if "CreatedUtc" in cols else "''"
            row = conn.execute(
                f"SELECT COALESCE(Opacity, 1.0), COALESCE(IsVisible, 1), COALESCE(FeatherPct, 8.0), {lo_col}, {cu_col} FROM Captures WHERE CaptureId = ?",
                (capture_id,),
            ).fetchone()
            if row is not None:
                return float(row[0]), bool(row[1]), float(row[2]), int(row[3] or 0), str(row[4] or "")
    except Exception as exc:
        print(f"[AstroEngine] Aviso ao ler camadas de {capture_id}: {exc}")
    finally:
        if conn is not None:
            try:
                conn.close()
            except Exception:
                pass
    return 1.0, True, 8.0, 0, ""


def _fetch_completed_captures_ordered() -> List[Dict[str, Any]]:
    """Returns COMPLETED captures ordered from bottom (lowest LayerOrder) to top (highest LayerOrder)."""
    if not config.OBSERVATORY_DB.exists():
        return []
    conn = _open_sqlite(config.OBSERVATORY_DB, timeout=10.0)
    try:
        cols = _table_columns(conn, "Captures")
        has_layers = {"LayerOrder", "Opacity", "IsVisible", "FeatherPct"}.issubset(cols)
        has_wcs_col = "WcsJsonPath" in cols
        wcs_sel = "WcsJsonPath" if has_wcs_col else "NULL"
        if has_layers:
            rows = conn.execute(
                f"""
                SELECT CaptureId, ImageFileName, TotalIntegrationSec,
                       COALESCE(LayerOrder, 0), COALESCE(Opacity, 1.0),
                       COALESCE(IsVisible, 1), COALESCE(FeatherPct, 8.0),
                       {wcs_sel}, COALESCE(CreatedUtc, '')
                FROM Captures
                WHERE Status = 'COMPLETED'
                ORDER BY COALESCE(LayerOrder, 0) ASC, CreatedUtc ASC
                """
            ).fetchall()
        else:
            rows = conn.execute(
                f"""
                SELECT CaptureId, ImageFileName, TotalIntegrationSec, 0, 1.0, 1, 8.0, {wcs_sel}, COALESCE(CreatedUtc, '')
                FROM Captures
                WHERE Status = 'COMPLETED'
                ORDER BY CreatedUtc ASC
                """
            ).fetchall()
    finally:
        conn.close()

    return [
        {
            "capture_id": str(r[0]),
            "image_file_name": str(r[1] or "stacked_linear.tiff"),
            "total_integration_sec": float(r[2] or 60.0),
            "layer_order": int(r[3] or 0),
            "opacity": float(r[4] if r[4] is not None else 1.0),
            "is_visible": bool(r[5] if r[5] is not None else True),
            "feather_pct": float(r[6] if r[6] is not None else 8.0),
            "wcs_json_path": str(r[7]) if r[7] else None,
            "created_utc": str(r[8] or ""),
        }
        for r in rows
    ]


def _wcs_overlaps_other(wcs_a: TanSipWcs, wcs_b: TanSipWcs) -> bool:
    """Fast spherical overlap test between two TanSipWcs instances."""
    r1, d1 = math.radians(wcs_a.crval_ra), math.radians(wcs_a.crval_dec)
    r2, d2 = math.radians(wcs_b.crval_ra), math.radians(wcs_b.crval_dec)
    dot = math.sin(d1) * math.sin(d2) + math.cos(d1) * math.cos(d2) * math.cos(r1 - r2)
    sep_deg = math.degrees(math.acos(max(-1.0, min(1.0, dot))))
    fh_a, fv_a = wcs_a.fov_deg
    fh_b, fv_b = wcs_b.fov_deg
    max_r = 0.55 * (math.hypot(fh_a, fv_a) + math.hypot(fh_b, fv_b)) + 3.0
    if sep_deg > max_r:
        return False

    xs = np.linspace(0.0, max(1.0, float(wcs_a.image_width - 1)), 9)
    ys = np.linspace(0.0, max(1.0, float(wcs_a.image_height - 1)), 9)
    gx, gy = np.meshgrid(xs, ys)
    ras, decs = wcs_a.pixel_to_world(gx.ravel(), gy.ravel())
    xb, yb = wcs_b.world_to_pixel(ras, decs)
    in_b = np.isfinite(xb) & np.isfinite(yb) & (xb >= 0.0) & (xb <= wcs_b.image_width - 1.0) & (yb >= 0.0) & (yb <= wcs_b.image_height - 1.0)
    if np.any(in_b):
        return True

    xs2 = np.linspace(0.0, max(1.0, float(wcs_b.image_width - 1)), 9)
    ys2 = np.linspace(0.0, max(1.0, float(wcs_b.image_height - 1)), 9)
    gx2, gy2 = np.meshgrid(xs2, ys2)
    ras2, decs2 = wcs_b.pixel_to_world(gx2.ravel(), gy2.ravel())
    xa, ya = wcs_a.world_to_pixel(ras2, decs2)
    in_a = np.isfinite(xa) & np.isfinite(ya) & (xa >= 0.0) & (xa <= wcs_a.image_width - 1.0) & (ya >= 0.0) & (ya <= wcs_a.image_height - 1.0)
    return bool(np.any(in_a))


def _needs_reprocess_for_layer_order(
    capture_id: str,
    wcs: TanSipWcs,
    my_layer_order: int,
    my_created_utc: str,
) -> bool:
    """
    Returns True if any visible COMPLETED capture overlapping `wcs` has a strictly higher
    Z-order (higher LayerOrder, or equal LayerOrder with newer CreatedUtc).
    In that case incremental compositing on top would violate LayerOrder semantics,
    so a full reprocess must be triggered instead.
    """
    caps = _fetch_completed_captures_ordered()
    for item in caps:
        other_id = item["capture_id"]
        if other_id == capture_id or not item["is_visible"]:
            continue
        other_lo = int(item["layer_order"])
        other_cu = str(item.get("created_utc") or "")
        is_above = (other_lo > my_layer_order) or (other_lo == my_layer_order and my_created_utc and other_cu > my_created_utc)
        if not is_above:
            continue
        wcs_path = config.SOLVED_DIR / f"{other_id}_wcs.json"
        if not wcs_path.exists():
            continue
        try:
            wcs_data = json.loads(wcs_path.read_text(encoding="utf-8"))
            if str(wcs_data.get("projection") or "").upper() == "EQUIRECTANGULAR":
                return True
            other_wcs = TanSipWcs.from_dict(wcs_data)
            if _wcs_overlaps_other(wcs, other_wcs):
                return True
        except Exception:
            continue
    return False


def _enqueue_reprocess_internal() -> int:
    """Enqueues a full mosaic reprocess job cleanly without recovering pending captures again."""
    global _reprocess_job_seq, _reprocess_pending_job_id
    with _queue_lock:
        if _reprocess_pending_job_id is not None:
            return _reprocess_pending_job_id
        _reprocess_job_seq += 1
        job_id = _reprocess_job_seq
        _reprocess_pending_job_id = job_id
        if _active_job != "REPROCESS_MOSAIC":
            _reprocess_status.update({
                "state": "queued",
                "job_id": job_id,
                "phase": "Na fila para reprocessar mosaico...",
                "error_message": None,
                "finished_at_ms": None,
            })
        _job_queue.put({"kind": "reprocess", "job_id": job_id})
        return job_id


def _process_single_capture(capture_id: str) -> None:
    if not capture_id or ".." in capture_id or "/" in capture_id or "\\" in capture_id:
        return
    capture_dir = config.CAPTURES_DIR / capture_id
    if not capture_dir.exists():
        _post_status(capture_id, {"status": "FAILED", "errorMessage": f"Pasta não encontrada: {capture_dir}"})
        return

    # Find science image (prefer stacked_linear.tiff, else any image file except preview_stretched.jpg)
    img_path: Optional[Path] = None
    tiff_candidate = capture_dir / "stacked_linear.tiff"
    if tiff_candidate.exists():
        img_path = tiff_candidate
    else:
        for p in sorted(capture_dir.iterdir()):
            if p.is_file() and p.name != "preview_stretched.jpg" and p.suffix.lower() in (".tif", ".tiff", ".png", ".jpg", ".jpeg", ".webp"):
                img_path = p
                break

    if img_path is None:
        _post_status(capture_id, {"status": "FAILED", "errorMessage": "Nenhum arquivo de imagem encontrado na captura."})
        return

    telemetry: Optional[Dict[str, Any]] = None
    tel_path = capture_dir / "telemetry.json"
    if tel_path.exists():
        try:
            telemetry = json.loads(tel_path.read_text(encoding="utf-8"))
        except Exception:
            telemetry = None

    _post_status(capture_id, {"status": "SOLVING_WCS", "errorMessage": ""})

    extracted_meta = metadata_extractor.extract_image_metadata(img_path)
    image_rgb, is_linear = plate_solver.load_science_image_with_meta(str(img_path))
    preview_name = _ensure_preview_jpg(image_rgb, capture_dir, is_linear=is_linear)

    solve_res = plate_solver.solve_plate(image_rgb, telemetry=telemetry, exif_meta=extracted_meta)
    if not solve_res.success or solve_res.wcs is None:
        _post_status(capture_id, {
            "status": "FAILED",
            "solveMode": solve_res.solve_mode,
            "previewFileName": preview_name,
            "errorMessage": solve_res.error_message or "Plate solving não convergiu.",
        })
        return

    wcs = solve_res.wcs

    # Photometric calibration, B-V color balance, PSF FWHM/elongation, limiting mag, sky brightness, quality score
    sky_idx = plate_solver._get_sky_index()
    photo = photometry.analyze_capture_photometry(
        image_rgb=image_rgb,
        wcs=wcs,
        is_linear=is_linear,
        sky_index=sky_idx,
        detected_stars_arr=solve_res.detected_stars_arr,
        matched_stars=solve_res.matched_stars,
        rms_error_arcsec=solve_res.rms_error_arcsec,
    )

    wcs_path = config.SOLVED_DIR / f"{capture_id}_wcs.json"
    wcs_payload = wcs.to_dict()
    wcs_payload["capture_id"] = capture_id
    wcs_payload["solve_mode"] = solve_res.solve_mode
    wcs_payload["matched_stars"] = solve_res.matched_stars
    wcs_payload["detected_stars"] = photo.get("detectedStars", solve_res.detected_stars)
    wcs_payload["rms_error_arcsec"] = round(solve_res.rms_error_arcsec, 3)
    wcs_payload["footprint"] = solve_res.footprint
    wcs_payload["limiting_mag"] = photo.get("limitingMag")
    wcs_payload["sky_brightness_mag_arcsec2"] = photo.get("skyBrightnessMagArcsec2")
    wcs_payload["photometric_zero_point"] = photo.get("photometricZeroPoint")
    wcs_payload["fwhm_arcsec"] = photo.get("fwhmArcsec")
    wcs_payload["elongation"] = photo.get("elongation")
    wcs_payload["quality_score"] = photo.get("qualityScore")
    wcs_payload["wb_gains"] = photo.get("wb_gains")
    wcs_payload["flux_scale"] = photo.get("flux_scale")
    wcs_payload["snr_weight"] = photo.get("snr_weight")
    wcs_path.write_text(json.dumps(wcs_payload, indent=2), encoding="utf-8")

    real_integration_sec: Optional[float] = None
    real_single_exp_sec: Optional[float] = None
    exposure_source: Optional[str] = None

    if telemetry and isinstance(telemetry.get("stack_info"), dict):
        st = telemetry["stack_info"]
        ti = st.get("total_integration_sec")
        fc = st.get("frame_count")
        se = st.get("single_exposure_sec")
        try:
            if ti is not None and float(ti) > 0:
                real_integration_sec = float(ti)
                exposure_source = "TELEMETRY"
            elif fc is not None and se is not None and int(fc) > 0 and float(se) > 0:
                real_single_exp_sec = float(se)
                real_integration_sec = int(fc) * float(se)
                exposure_source = "TELEMETRY"
        except (TypeError, ValueError):
            pass

    if real_integration_sec is None and extracted_meta.get("exposure_sec"):
        real_single_exp_sec = float(extracted_meta["exposure_sec"])
        real_integration_sec = real_single_exp_sec
        exposure_source = str(extracted_meta.get("exposure_source") or "EXIF")

    blend_integration_sec = real_integration_sec if (real_integration_sec is not None and real_integration_sec > 0) else 60.0

    opacity, is_visible, feather_pct, layer_order, created_utc = _get_capture_layer_settings(capture_id)

    with _queue_lock:
        force_reprocess = capture_id in _force_reprocess_ids
        _force_reprocess_ids.discard(capture_id)

    needs_full_reprocess = force_reprocess or (
        is_visible and _needs_reprocess_for_layer_order(capture_id, wcs, layer_order, created_utc)
    )

    if not needs_full_reprocess:
        _post_status(capture_id, {"status": "BLENDING_MOSAIC"})
        dirty_chunks = mosaic_builder.add_capture_to_mosaic(
            image_rgb,
            wcs,
            integration_sec=blend_integration_sec,
            is_linear=is_linear,
            opacity=opacity,
            feather_pct=feather_pct,
            is_visible=is_visible,
            wb_gains=photo.get("wb_gains"),
            flux_scale=photo.get("flux_scale") if is_linear else None,
            snr_weight=float(photo.get("snr_weight") or 1.0),
        )
        del image_rgb
        _post_status(capture_id, {"status": "GENERATING_TILES"})
        tile_generator.update_tiles_for_chunks(dirty_chunks)
    else:
        del image_rgb

    fov_h, fov_v = wcs.fov_deg
    completion_payload: Dict[str, Any] = {
        "status": "COMPLETED",
        "errorMessage": "",
        "solveMode": solve_res.solve_mode,
        "isBlindSolve": solve_res.solve_mode == "BLIND",
        "solvedRaDeg": round(wcs.crval_ra, 6),
        "solvedDecDeg": round(wcs.crval_dec, 6),
        "solvedFovHorizontalDeg": round(fov_h, 4),
        "solvedFovVerticalDeg": round(fov_v, 4),
        "solvedRotationDeg": round(wcs.rotation_deg, 3),
        "rmsErrorArcsec": round(solve_res.rms_error_arcsec, 3),
        "matchedStars": solve_res.matched_stars,
        "footprintJson": json.dumps(solve_res.footprint),
        "wcsJsonPath": str(wcs_path),
        "previewFileName": preview_name,
        "detectedStars": photo.get("detectedStars", solve_res.detected_stars),
    }
    for k in (
        "limitingMag",
        "skyBrightnessMagArcsec2",
        "photometricZeroPoint",
        "fwhmArcsec",
        "elongation",
        "qualityScore",
    ):
        if photo.get(k) is not None:
            completion_payload[k] = photo[k]

    if real_integration_sec is not None and real_integration_sec > 0:
        completion_payload["totalIntegrationSec"] = real_integration_sec
        if real_single_exp_sec is not None and real_single_exp_sec > 0:
            completion_payload["singleExposureSec"] = real_single_exp_sec
        completion_payload["exposureSource"] = exposure_source or "EXIF"
    else:
        completion_payload["exposureSource"] = "NONE"
    if extracted_meta.get("iso"):
        completion_payload["iso"] = int(extracted_meta["iso"])
    if extracted_meta.get("device_model"):
        completion_payload["deviceModel"] = str(extracted_meta["device_model"])

    _post_status(capture_id, completion_payload)

    if needs_full_reprocess:
        print(f"[AstroEngine] Captura {capture_id} requer reprocessamento completo (layerOrder/recuperação); enfileirando.")
        _enqueue_reprocess_internal()


def _cleanup_stale_staging_dirs() -> None:
    for parent, prefix in (
        (config.MOSAIC_STATE_DIR, ".staging_chunks_"),
        (config.MOSAIC_TILES_DIR, ".staging_files_"),
    ):
        if not parent.exists():
            continue
        for p in parent.iterdir():
            if p.is_dir() and p.name.startswith(prefix):
                shutil.rmtree(p, ignore_errors=True)


def _reprocess_all_mosaic(job_id: int = 0) -> None:
    started_ms = int(time.time() * 1000)
    caps = _fetch_completed_captures_ordered() if config.OBSERVATORY_DB.exists() else []
    visible_caps = [item for item in caps if item["is_visible"]]
    total_visible = len(visible_caps)

    _update_reprocess_status(
        state="running",
        job_id=job_id,
        phase=(
            f"Reconstruindo mosaico (0/{total_visible} fotos)..."
            if total_visible > 0
            else "Limpando mosaico (nenhuma foto visível)..."
        ),
        total_captures=total_visible,
        processed_captures=0,
        skipped_captures=0,
        error_message=None,
        started_at_ms=started_ms,
        finished_at_ms=None,
    )

    stamp = f"{job_id}_{time.time_ns()}"
    staging_chunks = config.MOSAIC_STATE_DIR / f".staging_chunks_{stamp}"
    staging_tiles = config.MOSAIC_TILES_DIR / f".staging_files_{stamp}"
    staging_chunks.mkdir(parents=True, exist_ok=True)
    staging_tiles.mkdir(parents=True, exist_ok=True)

    processed = 0
    skipped = 0
    all_dirty: set[tuple[int, int]] = set()

    try:
        for idx, item in enumerate(visible_caps, start=1):
            capture_id = item["capture_id"]
            img_name = item["image_file_name"]
            total_int = item["total_integration_sec"]
            label = img_name if img_name and not img_name.lower().startswith("input.") else capture_id[:8]

            _update_reprocess_status(
                phase=f"Compondo foto {idx}/{total_visible} ({label})...",
                processed_captures=processed,
                skipped_captures=skipped,
            )

            cap_dir = config.CAPTURES_DIR / capture_id
            wcs_path = config.SOLVED_DIR / f"{capture_id}_wcs.json"
            if not wcs_path.exists() and item.get("wcs_json_path"):
                alt_wcs = Path(item["wcs_json_path"])
                if alt_wcs.exists():
                    wcs_path = alt_wcs

            img_path = cap_dir / (img_name or "stacked_linear.tiff")
            if not img_path.exists() and cap_dir.exists():
                for p in sorted(cap_dir.iterdir()):
                    if p.is_file() and p.name != "preview_stretched.jpg" and p.suffix.lower() in (".tif", ".tiff", ".png", ".jpg", ".jpeg", ".webp"):
                        img_path = p
                        break

            if not wcs_path.exists() or not img_path.exists():
                print(
                    f"[AstroEngine] Ignorando captura {capture_id} no reprocessamento "
                    f"(wcs={wcs_path.exists()}, img={img_path.exists()})."
                )
                skipped += 1
                continue

            try:
                wcs_data = json.loads(wcs_path.read_text(encoding="utf-8"))
                wcs = TanSipWcs.from_dict(wcs_data)
                image_rgb, is_linear = plate_solver.load_science_image_with_meta(str(img_path))
                wb_gains = wcs_data.get("wb_gains")
                flux_scale = wcs_data.get("flux_scale") if is_linear else None
                snr_weight = float(wcs_data.get("snr_weight") or 1.0)
                _ensure_preview_jpg(image_rgb, cap_dir, is_linear=is_linear, force=False, wb_gains=wb_gains)
                dirty = mosaic_builder.add_capture_to_mosaic(
                    image_rgb,
                    wcs,
                    integration_sec=total_int,
                    is_linear=is_linear,
                    opacity=item["opacity"],
                    feather_pct=item["feather_pct"],
                    is_visible=item["is_visible"],
                    defer_finalize=True,
                    chunks_dir=staging_chunks,
                    wb_gains=wb_gains,
                    flux_scale=flux_scale,
                    snr_weight=snr_weight,
                )
                del image_rgb
                all_dirty.update(dirty)
                processed += 1
            except Exception as cap_exc:
                skipped += 1
                print(f"[AstroEngine] Erro ao compor captura {capture_id} no reprocessamento: {cap_exc}")
                traceback.print_exc()

        gs: Optional[Dict[str, Any]] = None
        if all_dirty:
            sorted_dirty = sorted(all_dirty)
            _update_reprocess_status(
                phase=f"Renderizando {len(sorted_dirty)} chunks do mosaico (stretch global)...",
                processed_captures=processed,
                skipped_captures=skipped,
            )
            gs = mosaic_builder.finalize_chunks(sorted_dirty, chunks_dir=staging_chunks)

            _update_reprocess_status(
                phase="Gerando pirâmide de tiles DeepZoom...",
                processed_captures=processed,
                skipped_captures=skipped,
            )
            tile_generator.update_tiles_for_chunks(
                sorted_dirty,
                chunks_dir=staging_chunks,
                files_dir=staging_tiles,
            )

        _update_reprocess_status(
            phase="Publicando mosaico atualizado...",
            processed_captures=processed,
            skipped_captures=skipped,
        )
        mosaic_builder.publish_staged_chunks(staging_chunks)
        tile_generator.publish_staged_tiles(staging_tiles)
        meta = mosaic_builder.update_mosaic_metadata(global_stretch=gs)

        _update_reprocess_status(
            state="completed",
            job_id=job_id,
            phase="Concluído",
            total_captures=total_visible,
            processed_captures=processed,
            skipped_captures=skipped,
            active_chunks=int(meta.get("active_chunks", 0)),
            sky_coverage_pct=float(meta.get("sky_coverage_pct", 0.0)),
            mosaic_version=int(meta.get("mosaic_version", 0)),
            error_message=None,
            finished_at_ms=int(time.time() * 1000),
        )
    except Exception as exc:
        traceback.print_exc()
        _update_reprocess_status(
            state="error",
            job_id=job_id,
            phase="Falha ao reprocessar mosaico",
            processed_captures=processed,
            skipped_captures=skipped,
            error_message=str(exc),
            finished_at_ms=int(time.time() * 1000),
        )
        raise
    finally:
        shutil.rmtree(staging_chunks, ignore_errors=True)
        shutil.rmtree(staging_tiles, ignore_errors=True)


def _decode_equirect_mask(wcs_data: Dict[str, Any]) -> Optional[np.ndarray]:
    b64 = wcs_data.get("coverage_mask_b64")
    mw = int(wcs_data.get("coverage_mask_w") or 0)
    mh = int(wcs_data.get("coverage_mask_h") or 0)
    if not b64 or mw <= 0 or mh <= 0:
        return None
    try:
        raw = zlib.decompress(base64.b64decode(b64))
        arr = np.frombuffer(raw, dtype=np.uint8)
        if arr.size != mw * mh:
            return None
        return arr.reshape((mh, mw)) > 0
    except Exception:
        return None


def compute_capture_overlaps() -> Dict[str, Any]:
    """
    Computes exact spherical overlaps between all COMPLETED captures using their solved
    TAN-SIP WCS transformations (plus EQUIRECTANGULAR unified mosaic layers).
    """
    caps = _fetch_completed_captures_ordered()
    # Highest layerOrder first for display consistency
    caps_desc = list(reversed(caps))

    grid_n = 20
    entries: List[Dict[str, Any]] = []
    for item in caps_desc:
        cid = item["capture_id"]
        wcs_path = config.SOLVED_DIR / f"{cid}_wcs.json"
        if not wcs_path.exists():
            continue
        try:
            wcs_data = json.loads(wcs_path.read_text(encoding="utf-8"))
        except Exception:
            continue

        if str(wcs_data.get("projection") or "").upper() == "EQUIRECTANGULAR":
            mask = _decode_equirect_mask(wcs_data)
            if mask is None or not np.any(mask):
                continue
            mh, mw = mask.shape
            my_idx, mx_idx = np.nonzero(mask)
            # Subsample covered cells evenly for fast vector/projection overlap tests
            if len(mx_idx) > 900:
                step = max(1, len(mx_idx) // 900)
                mx_sub = mx_idx[::step]
                my_sub = my_idx[::step]
            else:
                mx_sub, my_sub = mx_idx, my_idx
            ras = (360.0 * (1.0 - (mx_sub.astype(np.float64) + 0.5) / mw)) % 360.0
            decs = 90.0 - 180.0 * ((my_sub.astype(np.float64) + 0.5) / mh)
            ra_rad = np.deg2rad(ras)
            dec_rad = np.deg2rad(decs)
            vecs = np.column_stack([
                np.cos(dec_rad) * np.cos(ra_rad),
                np.cos(dec_rad) * np.sin(ra_rad),
                np.sin(dec_rad),
            ])
            c_ra = float(wcs_data.get("crval_ra") or 180.0)
            c_dec = float(wcs_data.get("crval_dec") or 0.0)
            c_ra_r = math.radians(c_ra)
            c_dec_r = math.radians(c_dec)
            cvec = np.array([
                math.cos(c_dec_r) * math.cos(c_ra_r),
                math.cos(c_dec_r) * math.sin(c_ra_r),
                math.sin(c_dec_r),
            ], dtype=np.float64)
            dots = np.clip(vecs @ cvec, -1.0, 1.0)
            radius_rad = float(np.max(np.arccos(dots))) if dots.size else math.pi
            area_sq_deg = float(wcs_data.get("sky_area_sq_deg") or 0.0)
            entries.append({
                "capture_id": cid,
                "layer_order": item["layer_order"],
                "kind": "equirect",
                "mask": mask,
                "mask_w": mw,
                "mask_h": mh,
                "ras": ras,
                "decs": decs,
                "vecs": vecs,
                "cvec": cvec,
                "radius_rad": radius_rad,
                "area_sq_deg": area_sq_deg,
            })
            continue

        try:
            wcs = TanSipWcs.from_dict(wcs_data)
        except Exception:
            continue

        xs_1d = np.linspace(0.0, max(1.0, float(wcs.image_width - 1)), grid_n)
        ys_1d = np.linspace(0.0, max(1.0, float(wcs.image_height - 1)), grid_n)
        gx, gy = np.meshgrid(xs_1d, ys_1d)
        ras, decs = wcs.pixel_to_world(gx.ravel(), gy.ravel())
        ra_rad = np.deg2rad(ras)
        dec_rad = np.deg2rad(decs)
        vecs = np.column_stack([
            np.cos(dec_rad) * np.cos(ra_rad),
            np.cos(dec_rad) * np.sin(ra_rad),
            np.sin(dec_rad),
        ])

        c_ra_r = math.radians(wcs.crval_ra)
        c_dec_r = math.radians(wcs.crval_dec)
        cvec = np.array([
            math.cos(c_dec_r) * math.cos(c_ra_r),
            math.cos(c_dec_r) * math.sin(c_ra_r),
            math.sin(c_dec_r),
        ], dtype=np.float64)
        dots = np.clip(vecs @ cvec, -1.0, 1.0)
        radius_rad = float(np.max(np.arccos(dots)))
        fov_h, fov_v = wcs.fov_deg

        entries.append({
            "capture_id": cid,
            "layer_order": item["layer_order"],
            "kind": "tan_sip",
            "wcs": wcs,
            "ras": ras,
            "decs": decs,
            "vecs": vecs,
            "cvec": cvec,
            "radius_rad": radius_rad,
            "area_sq_deg": float(fov_h * fov_v),
        })

    def _points_in_entry(entry: Dict[str, Any], ras_q: np.ndarray, decs_q: np.ndarray) -> np.ndarray:
        if entry["kind"] == "equirect":
            mw = entry["mask_w"]
            mh = entry["mask_h"]
            ra_norm = np.mod(ras_q, 360.0)
            mx = np.clip((((360.0 - ra_norm) / 360.0) * mw).astype(np.int32), 0, mw - 1)
            my = np.clip((((90.0 - decs_q) / 180.0) * mh).astype(np.int32), 0, mh - 1)
            return entry["mask"][my, mx]
        w_obj: TanSipWcs = entry["wcs"]
        xq, yq = w_obj.world_to_pixel(ras_q, decs_q)
        return (
            np.isfinite(xq) & np.isfinite(yq)
            & (xq >= 0.0) & (xq <= w_obj.image_width - 1.0)
            & (yq >= 0.0) & (yq <= w_obj.image_height - 1.0)
        )

    pairs: List[Dict[str, Any]] = []
    adj: Dict[str, set[str]] = {e["capture_id"]: set() for e in entries}
    entry_by_id: Dict[str, Dict[str, Any]] = {e["capture_id"]: e for e in entries}

    for i in range(len(entries)):
        ea = entries[i]
        for j in range(i + 1, len(entries)):
            eb = entries[j]

            center_dot = float(np.clip(np.dot(ea["cvec"], eb["cvec"]), -1.0, 1.0))
            center_sep = math.acos(center_dot)
            if center_sep > ea["radius_rad"] + eb["radius_rad"] + math.radians(3.0):
                continue

            in_b = _points_in_entry(eb, ea["ras"], ea["decs"])
            in_a = _points_in_entry(ea, eb["ras"], eb["decs"])

            cnt_a_in_b = int(np.sum(in_b))
            cnt_b_in_a = int(np.sum(in_a))
            if cnt_a_in_b == 0 and cnt_b_in_a == 0:
                continue

            pct_of_a = round(100.0 * cnt_a_in_b / max(1, len(in_b)), 1)
            pct_of_b = round(100.0 * cnt_b_in_a / max(1, len(in_a)), 1)
            max_pct = max(pct_of_a, pct_of_b)
            if max_pct < 1.0:
                continue

            ov_vecs_parts = []
            if cnt_a_in_b > 0:
                ov_vecs_parts.append(ea["vecs"][in_b])
            if cnt_b_in_a > 0:
                ov_vecs_parts.append(eb["vecs"][in_a])
            ov_vecs = np.vstack(ov_vecs_parts)
            mean_v = np.mean(ov_vecs, axis=0)
            norm_v = float(np.linalg.norm(mean_v))
            if norm_v < 1e-6:
                mean_v = ea["cvec"] + eb["cvec"]
                norm_v = max(1e-6, float(np.linalg.norm(mean_v)))
            mean_v /= norm_v
            ov_ra = (math.degrees(math.atan2(mean_v[1], mean_v[0])) + 360.0) % 360.0
            ov_dec = math.degrees(math.asin(max(-1.0, min(1.0, float(mean_v[2])))))

            # If one side is a full-sky/wide equirectangular unified layer, frame around the smaller capture + overlap
            if ea["kind"] == "equirect" and eb["kind"] != "equirect":
                frame_vecs = eb["vecs"]
            elif eb["kind"] == "equirect" and ea["kind"] != "equirect":
                frame_vecs = ea["vecs"]
            else:
                frame_vecs = np.vstack([ea["vecs"], eb["vecs"]])
            ang_from_ov = np.arccos(np.clip(frame_vecs @ mean_v, -1.0, 1.0))
            combined_fov = float(np.clip(math.degrees(float(np.percentile(ang_from_ov, 98))) * 2.15, 18.0, 138.0))
            ov_area = round(0.5 * ((pct_of_a / 100.0) * ea["area_sq_deg"] + (pct_of_b / 100.0) * eb["area_sq_deg"]), 1)

            adj[ea["capture_id"]].add(eb["capture_id"])
            adj[eb["capture_id"]].add(ea["capture_id"])

            pairs.append({
                "captureIdA": ea["capture_id"],
                "captureIdB": eb["capture_id"],
                "overlapPctOfA": pct_of_a,
                "overlapPctOfB": pct_of_b,
                "maxOverlapPct": max_pct,
                "overlapAreaSqDeg": ov_area,
                "overlapCenterRa": round(ov_ra, 4),
                "overlapCenterDec": round(ov_dec, 4),
                "combinedFovDeg": round(combined_fov, 2),
            })

    pairs.sort(key=lambda p: (-p["maxOverlapPct"], -p["overlapAreaSqDeg"]))

    # Connected components (clusters of mutually overlapping photos)
    visited: set[str] = set()
    groups: List[Dict[str, Any]] = []
    gid = 1
    for e in entries:
        cid = e["capture_id"]
        if cid in visited or not adj[cid]:
            continue
        comp: List[str] = []
        q = [cid]
        visited.add(cid)
        while q:
            cur = q.pop(0)
            comp.append(cur)
            for nb in adj[cur]:
                if nb not in visited:
                    visited.add(nb)
                    q.append(nb)
        # Keep group members ordered top-to-bottom (layerOrder DESC)
        comp.sort(key=lambda x: -entry_by_id[x]["layer_order"])
        all_v = np.vstack([entry_by_id[x]["vecs"] for x in comp])
        mean_v = np.mean(all_v, axis=0)
        norm_v = float(np.linalg.norm(mean_v))
        if norm_v < 1e-6:
            mean_v = entry_by_id[comp[0]]["cvec"]
        else:
            mean_v /= norm_v
        g_ra = (math.degrees(math.atan2(mean_v[1], mean_v[0])) + 360.0) % 360.0
        g_dec = math.degrees(math.asin(max(-1.0, min(1.0, float(mean_v[2])))))
        ang = np.arccos(np.clip(all_v @ mean_v, -1.0, 1.0))
        g_fov = float(np.clip(math.degrees(float(np.percentile(ang, 97))) * 2.1, 22.0, 145.0))
        groups.append({
            "groupId": gid,
            "captureIds": comp,
            "centerRa": round(g_ra, 4),
            "centerDec": round(g_dec, 4),
            "combinedFovDeg": round(g_fov, 2),
        })
        gid += 1

    groups.sort(key=lambda g: -len(g["captureIds"]))
    return {"pairs": pairs, "groups": groups, "source": "wcs_exact"}


def _enqueue_capture_id(capture_id: str) -> bool:
    """Enqueues a capture for processing if it is not already active or queued."""
    with _queue_lock:
        if _active_job == capture_id or capture_id in _queued_ids:
            return False
        _queued_ids.add(capture_id)
        _job_queue.put({"kind": "capture", "capture_id": capture_id})
        return True


def _recover_unfinished_captures() -> List[str]:
    """
    Finds captures left in PENDING or interrupted processing states in observatory.db,
    clears stale error messages, and enqueues any that are not already active/queued.
    Captures interrupted during BLENDING_MOSAIC or GENERATING_TILES are flagged for a
    full reprocess instead of incremental compositing so they are never double-added.
    """
    if not config.OBSERVATORY_DB.exists():
        return []
    queued: List[str] = []
    conn: Optional[sqlite3.Connection] = None
    try:
        with _queue_lock:
            in_flight: Set[str] = set(_queued_ids)
            if _active_job and _active_job != "REPROCESS_MOSAIC":
                in_flight.add(_active_job)

        conn = _open_sqlite(config.OBSERVATORY_DB, timeout=10.0)
        cur = conn.cursor()
        cur.execute(
            """
            SELECT CaptureId, Status
            FROM Captures
            WHERE Status IN ('PENDING', 'SOLVING_WCS', 'BLENDING_MOSAIC', 'GENERATING_TILES')
            ORDER BY CreatedUtc ASC
            """
        )
        rows = cur.fetchall()
        to_reset: List[str] = []
        interrupted_blends: List[str] = []
        for r in rows:
            cid = str(r[0])
            st = str(r[1] or "")
            if cid in in_flight:
                continue
            to_reset.append(cid)
            if st in ("BLENDING_MOSAIC", "GENERATING_TILES"):
                interrupted_blends.append(cid)

        if to_reset:
            placeholders = ",".join("?" for _ in to_reset)
            cur.execute(
                f"UPDATE Captures SET Status = 'PENDING', ErrorMessage = NULL WHERE CaptureId IN ({placeholders})",
                to_reset,
            )
            conn.commit()

        if interrupted_blends:
            with _queue_lock:
                _force_reprocess_ids.update(interrupted_blends)

        for cid in to_reset:
            if _enqueue_capture_id(cid):
                queued.append(cid)
    except Exception as exc:
        print(f"[AstroEngine] Erro ao recuperar capturas inacabadas: {exc}")
    finally:
        if conn is not None:
            try:
                conn.close()
            except Exception:
                pass
    return queued


def _worker_loop() -> None:
    global _active_job, _reprocess_pending_job_id
    while True:
        job = _job_queue.get()
        try:
            kind = job.get("kind")
            if kind == "capture":
                cid = job["capture_id"]
                with _queue_lock:
                    _queued_ids.discard(cid)
                    _active_job = cid
                _process_single_capture(cid)
            elif kind == "reprocess":
                job_id = int(job.get("job_id") or 0)
                with _queue_lock:
                    if _reprocess_pending_job_id == job_id:
                        _reprocess_pending_job_id = None
                    _active_job = "REPROCESS_MOSAIC"
                _reprocess_all_mosaic(job_id=job_id)
        except Exception as exc:
            traceback.print_exc()
            if job.get("kind") == "capture":
                _post_status(job["capture_id"], {
                    "status": "FAILED",
                    "errorMessage": f"Erro interno no motor Python: {exc}",
                })
        finally:
            with _queue_lock:
                _active_job = None
                if _reprocess_pending_job_id is not None and _reprocess_status.get("job_id") != _reprocess_pending_job_id:
                    _reprocess_status.update({
                        "state": "queued",
                        "job_id": _reprocess_pending_job_id,
                        "phase": "Na fila para reprocessar mosaico...",
                        "error_message": None,
                        "finished_at_ms": None,
                    })
            _job_queue.task_done()


@app.on_event("startup")
def on_startup() -> None:
    _cleanup_stale_staging_dirs()
    hw_accel.get_accelerator()
    tile_generator.ensure_dzi_manifest()
    tile_generator.ensure_blank_tile()
    import init_catalog
    rebuild_stars = not config.STAR_CATALOG_DB.exists()
    if not rebuild_stars and config.BUNDLED_BSC5_GZ.exists():
        try:
            conn = _open_sqlite(config.STAR_CATALOG_DB, timeout=10.0)
            cnt = int(conn.execute("SELECT COUNT(*) FROM stars").fetchone()[0])
            conn.close()
            if cnt < 1000:
                rebuild_stars = True
        except Exception:
            rebuild_stars = True
    if rebuild_stars:
        init_catalog.build_star_catalog(config.STAR_CATALOG_DB)
    if not config.DEEP_SKY_JSON.exists():
        init_catalog.build_deep_sky_catalog(config.DEEP_SKY_JSON)
    t = threading.Thread(target=_worker_loop, daemon=True, name="AstroWorker")
    t.start()
    recovered = _recover_unfinished_captures()
    if recovered:
        print(f"[AstroEngine] Retomando {len(recovered)} captura(s) pendente(s) na fila.")


class HardwareModeRequest(BaseModel):
    mode: str


@app.get("/health")
def health() -> Dict[str, Any]:
    with _queue_lock:
        active = _active_job
        reprocess_st = dict(_reprocess_status)
    return {
        "status": "ok",
        "service": ENGINE_SERVICE_ID,
        "astropy": telemetry_to_radec.HAS_ASTROPY,
        "sep": False,
        "queue_size": _job_queue.qsize(),
        "active_job": active,
        "hardware": hw_accel.get_accelerator().get_status(),
        "reprocess_status": reprocess_st,
    }


@app.get("/hardware/status")
def hardware_status() -> Dict[str, Any]:
    return hw_accel.get_accelerator().get_status()


@app.put("/hardware/mode")
def set_hardware_mode(req: HardwareModeRequest) -> Dict[str, Any]:
    try:
        return hw_accel.get_accelerator().set_mode(req.mode)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))


@app.post("/hardware/benchmark")
def run_hardware_benchmark() -> Dict[str, Any]:
    return hw_accel.get_accelerator().run_benchmark()


@app.post("/process/{capture_id}")
def enqueue_capture(capture_id: str) -> Dict[str, Any]:
    enqueued = _enqueue_capture_id(capture_id)
    return {"queued": True, "newly_queued": enqueued, "capture_id": capture_id, "queue_size": _job_queue.qsize()}


@app.post("/captures/process-pending")
def process_pending_captures() -> Dict[str, Any]:
    ids = _recover_unfinished_captures()
    return {"queued": len(ids), "capture_ids": ids, "queue_size": _job_queue.qsize()}


@app.post("/mosaic/reprocess")
def enqueue_reprocess() -> Dict[str, Any]:
    global _reprocess_job_seq, _reprocess_pending_job_id
    recovered = _recover_unfinished_captures()
    with _queue_lock:
        if _reprocess_pending_job_id is not None:
            job_id = _reprocess_pending_job_id
            newly_queued = False
        else:
            _reprocess_job_seq += 1
            job_id = _reprocess_job_seq
            _reprocess_pending_job_id = job_id
            newly_queued = True
            if _active_job != "REPROCESS_MOSAIC":
                _reprocess_status.update({
                    "state": "queued",
                    "job_id": job_id,
                    "phase": "Na fila para reprocessar mosaico...",
                    "error_message": None,
                    "finished_at_ms": None,
                })
            _job_queue.put({"kind": "reprocess", "job_id": job_id})
        reprocess_st = dict(_reprocess_status)
    return {
        "queued": True,
        "newly_queued": newly_queued,
        "job": "reprocess",
        "job_id": job_id,
        "recovered_pending": len(recovered),
        "queue_size": _job_queue.qsize(),
        "reprocess_status": reprocess_st,
    }


@app.get("/mosaic/reprocess/status")
def get_reprocess_status() -> Dict[str, Any]:
    return _get_reprocess_status()


@app.post("/captures/retry-failed")
def retry_failed_captures() -> Dict[str, Any]:
    if not config.OBSERVATORY_DB.exists():
        return {"queued": 0, "capture_ids": []}
    conn = _open_sqlite(config.OBSERVATORY_DB, timeout=10.0)
    try:
        cur = conn.cursor()
        cur.execute("SELECT CaptureId FROM Captures WHERE Status = 'FAILED' ORDER BY CreatedUtc ASC")
        ids = [str(r[0]) for r in cur.fetchall()]
        if ids:
            cur.execute("UPDATE Captures SET Status = 'PENDING', ErrorMessage = NULL WHERE Status = 'FAILED'")
            conn.commit()
    finally:
        conn.close()
    queued_ids: List[str] = []
    for cid in ids:
        if _enqueue_capture_id(cid):
            queued_ids.append(cid)
    return {"queued": len(queued_ids), "capture_ids": queued_ids}


_pixel_hash_lock = threading.Lock()
_pixel_hash_cache: Dict[str, tuple[str, int, int, str]] = {}
_phash_cache: Dict[str, tuple[str, int, int, str]] = {}


def _find_capture_science_image(cap_dir: Path) -> Optional[Path]:
    stacked = cap_dir / "stacked_linear.tiff"
    if stacked.exists() and stacked.is_file():
        return stacked
    for p in sorted(cap_dir.iterdir()):
        if p.is_file() and p.name != "preview_stretched.jpg" and p.suffix.lower() in (".tif", ".tiff", ".png", ".jpg", ".jpeg", ".webp"):
            return p
    return None


def _compute_exact_pixel_sha256(img_path: Path) -> Optional[str]:
    """Computes an exact SHA-256 of the decoded image dimensions, bit depth, and pixels."""
    try:
        img_rgb, _ = plate_solver.load_science_image_with_meta(str(img_path))
        h = hashlib.sha256()
        h.update(f"{img_rgb.shape[0]}x{img_rgb.shape[1]}x{img_rgb.shape[2]}:".encode("ascii"))
        h.update(np.ascontiguousarray(img_rgb, dtype=np.float32).tobytes())
        return h.hexdigest()
    except Exception:
        return None


def compute_perceptual_hash_from_rgb(img_rgb: np.ndarray) -> str:
    """
    Computes a 64-bit astro-aware difference hash (dHash, 16 hex chars) on downscaled
    luminance: removes smooth sky-gradient ramps, smooths local star/nebula energy into
    an 8x9 sector grid, and compares horizontally adjacent sector peaks.
    Monotonicity makes it invariant to linear vs stretched tone curves, while separating
    different starfields even under identical light-pollution gradients.
    """
    import cv2
    lum = (0.2126 * img_rgb[..., 0] + 0.7152 * img_rgb[..., 1] + 0.0722 * img_rgb[..., 2]).astype(np.float32)
    work = cv2.resize(np.maximum(0.0, lum), (256, 256), interpolation=cv2.INTER_AREA).astype(np.float32)
    bg = cv2.GaussianBlur(work, (0, 0), 12.0)
    detail = cv2.GaussianBlur(np.maximum(0.0, work - bg), (0, 0), 2.5)
    grid = np.empty((8, 9), dtype=np.float32)
    ys = np.linspace(0, 256, 9, dtype=np.int32)
    xs = np.linspace(0, 256, 10, dtype=np.int32)
    for r in range(8):
        for c in range(9):
            grid[r, c] = float(np.max(detail[ys[r] : ys[r + 1], xs[c] : xs[c + 1]]))
    bits = (grid[:, 1:] > grid[:, :-1]).ravel()
    val = 0
    for b in bits:
        val = (val << 1) | (1 if bool(b) else 0)
    return f"{val:016x}"


def _compute_perceptual_hash(img_path: Path) -> Optional[str]:
    try:
        img_rgb, _ = plate_solver.load_science_image_with_meta(str(img_path))
        return compute_perceptual_hash_from_rgb(img_rgb)
    except Exception:
        return None


def _compute_capture_hashes(perceptual: bool = False) -> Dict[str, str]:
    if not config.CAPTURES_DIR.exists():
        return {}

    cache = _phash_cache if perceptual else _pixel_hash_cache
    hash_fn = _compute_perceptual_hash if perceptual else _compute_exact_pixel_sha256

    candidates: List[tuple[str, Path, os.stat_result]] = []
    result: Dict[str, str] = {}

    for cap_dir in config.CAPTURES_DIR.iterdir():
        if not cap_dir.is_dir():
            continue
        cid = cap_dir.name
        if ".." in cid or "/" in cid or "\\" in cid:
            continue
        target = _find_capture_science_image(cap_dir)
        if target is None:
            continue
        try:
            st = target.stat()
        except OSError:
            continue
        key_path = str(target)
        with _pixel_hash_lock:
            cached = cache.get(cid)
        if cached and cached[0] == key_path and cached[1] == st.st_mtime_ns and cached[2] == st.st_size:
            result[cid] = cached[3]
        else:
            candidates.append((cid, target, st))

    if candidates:
        def _hash_one(entry: tuple[str, Path, os.stat_result]) -> Optional[tuple[str, str, int, int, str]]:
            cid, target, st = entry
            digest = hash_fn(target)
            if not digest:
                return None
            return (cid, str(target), st.st_mtime_ns, st.st_size, digest)

        # Bound concurrency to at most 2 workers (1 while background worker is active)
        with _queue_lock:
            worker_busy = _active_job is not None
        max_w = 1 if worker_busy else min(2, len(candidates))
        with ThreadPoolExecutor(max_workers=max(1, max_w)) as pool:
            for item in pool.map(_hash_one, candidates):
                if item is None:
                    continue
                cid, key_path, mtime_ns, size, digest = item
                with _pixel_hash_lock:
                    cache[cid] = (key_path, mtime_ns, size, digest)
                result[cid] = digest

    return result


def compute_all_pixel_hashes() -> Dict[str, str]:
    return _compute_capture_hashes(perceptual=False)


def compute_all_perceptual_hashes() -> Dict[str, str]:
    return _compute_capture_hashes(perceptual=True)


@app.get("/captures/pixel-hashes")
def get_pixel_hashes() -> Dict[str, Any]:
    hashes = compute_all_pixel_hashes()
    return {"hashes": hashes, "count": len(hashes)}


@app.get("/captures/perceptual-hashes")
def get_perceptual_hashes() -> Dict[str, Any]:
    hashes = compute_all_perceptual_hashes()
    return {"hashes": hashes, "count": len(hashes)}


def _validate_capture_id(capture_id: str) -> str:
    if not capture_id or ".." in capture_id or "/" in capture_id or "\\" in capture_id:
        raise HTTPException(status_code=400, detail="captureId inválido.")
    return capture_id


def _load_capture_wcs_and_data(capture_id: str) -> tuple[TanSipWcs, Dict[str, Any]]:
    _validate_capture_id(capture_id)
    wcs_path = config.SOLVED_DIR / f"{capture_id}_wcs.json"
    if not wcs_path.exists():
        raise HTTPException(status_code=404, detail=f"WCS não encontrado para captura {capture_id}.")
    try:
        wcs_data = json.loads(wcs_path.read_text(encoding="utf-8"))
        wcs = TanSipWcs.from_dict(wcs_data)
        return wcs, wcs_data
    except Exception as exc:
        raise HTTPException(status_code=500, detail=f"Erro ao carregar WCS de {capture_id}: {exc}")


def build_capture_annotations(capture_id: str, mag_limit: float = 6.5) -> Dict[str, Any]:
    """
    Projects catalog stars (<= mag_limit), deep-sky objects, and constellation centroids
    through the capture's solved TAN-SIP WCS, returning only items strictly inside the frame.
    """
    wcs, _ = _load_capture_wcs_and_data(capture_id)
    w = int(wcs.image_width)
    h = int(wcs.image_height)
    items: List[Dict[str, Any]] = []

    # 1. Stars from star_catalog.db
    if config.STAR_CATALOG_DB.exists():
        conn = _open_sqlite(config.STAR_CATALOG_DB, timeout=10.0)
        try:
            rows = conn.execute(
                "SELECT hip_id, name, ra_deg, dec_deg, vmag FROM stars WHERE vmag <= ? ORDER BY vmag ASC",
                (float(mag_limit),),
            ).fetchall()
        finally:
            conn.close()
        if rows:
            ras = np.array([float(r[2]) for r in rows], dtype=np.float64)
            decs = np.array([float(r[3]) for r in rows], dtype=np.float64)
            xs, ys = wcs.world_to_pixel(ras, decs)
            inside = np.isfinite(xs) & np.isfinite(ys) & (xs >= 0.0) & (xs <= w - 1.0) & (ys >= 0.0) & (ys <= h - 1.0)
            for idx in np.where(inside)[0]:
                hip_id, name, ra_v, dec_v, vmag = rows[int(idx)]
                label = str(name or "").strip() or (f"HIP {hip_id}" if hip_id else f"Star {idx}")
                items.append({
                    "name": label,
                    "kind": "star",
                    "ra": round(float(ra_v), 5),
                    "dec": round(float(dec_v), 5),
                    "x": round(float(xs[idx]), 2),
                    "y": round(float(ys[idx]), 2),
                    "mag": round(float(vmag), 2),
                    "sizeArcmin": None,
                })

    # 2. Deep-Sky Objects & Constellations from deep_sky_catalog.json
    if config.DEEP_SKY_JSON.exists():
        try:
            ds_data = json.loads(config.DEEP_SKY_JSON.read_text(encoding="utf-8"))
        except Exception:
            ds_data = {}

        dso_list = ds_data.get("objects") or []
        if dso_list:
            ras_d = np.array([float(o["ra"]) for o in dso_list], dtype=np.float64)
            decs_d = np.array([float(o["dec"]) for o in dso_list], dtype=np.float64)
            xs_d, ys_d = wcs.world_to_pixel(ras_d, decs_d)
            inside_d = np.isfinite(xs_d) & np.isfinite(ys_d) & (xs_d >= 0.0) & (xs_d <= w - 1.0) & (ys_d >= 0.0) & (ys_d <= h - 1.0)
            for idx in np.where(inside_d)[0]:
                o = dso_list[int(idx)]
                oid = str(o.get("id") or "").strip()
                oname = str(o.get("name") or "").strip()
                label = f"{oid} ({oname})" if (oid and oname and oid not in oname) else (oid or oname)
                sz = o.get("sizeArcmin") if "sizeArcmin" in o else o.get("size_arcmin")
                items.append({
                    "name": label,
                    "kind": "dso",
                    "ra": round(float(o["ra"]), 5),
                    "dec": round(float(o["dec"]), 5),
                    "x": round(float(xs_d[idx]), 2),
                    "y": round(float(ys_d[idx]), 2),
                    "mag": round(float(o["mag"]), 2) if o.get("mag") is not None else None,
                    "sizeArcmin": round(float(sz), 2) if sz is not None else None,
                })

        for con in (ds_data.get("constellations") or []):
            lines = con.get("lines") or []
            pts_ra: List[float] = []
            pts_dec: List[float] = []
            for seg in lines:
                for pt in seg:
                    if isinstance(pt, (list, tuple)) and len(pt) >= 2:
                        pts_ra.append(float(pt[0]))
                        pts_dec.append(float(pt[1]))
            if not pts_ra:
                continue
            r_rad = np.deg2rad(np.array(pts_ra, dtype=np.float64))
            d_rad = np.deg2rad(np.array(pts_dec, dtype=np.float64))
            vx = np.cos(d_rad) * np.cos(r_rad)
            vy = np.cos(d_rad) * np.sin(r_rad)
            vz = np.sin(d_rad)
            mv = np.array([float(np.mean(vx)), float(np.mean(vy)), float(np.mean(vz))], dtype=np.float64)
            mn = float(np.linalg.norm(mv))
            if mn < 1e-6:
                continue
            mv /= mn
            c_ra = math.degrees(math.atan2(mv[1], mv[0])) % 360.0
            c_dec = math.degrees(math.asin(max(-1.0, min(1.0, mv[2]))))
            cx_p, cy_p = wcs.world_to_pixel(c_ra, c_dec)
            cx_f, cy_f = float(cx_p), float(cy_p)
            if math.isfinite(cx_f) and math.isfinite(cy_f) and 0.0 <= cx_f <= w - 1.0 and 0.0 <= cy_f <= h - 1.0:
                items.append({
                    "name": str(con.get("name") or con.get("abbr") or ""),
                    "kind": "constellation",
                    "ra": round(c_ra, 5),
                    "dec": round(c_dec, 5),
                    "x": round(cx_f, 2),
                    "y": round(cy_f, 2),
                    "mag": None,
                    "sizeArcmin": None,
                })

    return {
        "captureId": capture_id,
        "imageWidth": w,
        "imageHeight": h,
        "items": items,
    }


@app.get("/captures/{capture_id}/annotations")
def get_capture_annotations(capture_id: str, mag_limit: float = 6.5) -> Dict[str, Any]:
    return build_capture_annotations(capture_id, mag_limit=mag_limit)


@app.get("/captures/{capture_id}/fits")
def export_capture_fits(capture_id: str) -> Dict[str, str]:
    wcs, wcs_data = _load_capture_wcs_and_data(capture_id)
    cap_dir = config.CAPTURES_DIR / capture_id
    if not cap_dir.exists():
        raise HTTPException(status_code=404, detail=f"Pasta de captura não encontrada: {capture_id}")
    img_path = _find_capture_science_image(cap_dir)
    if img_path is None:
        raise HTTPException(status_code=404, detail=f"Imagem científica não encontrada para {capture_id}")

    image_rgb, _ = plate_solver.load_science_image_with_meta(str(img_path))
    out_path = (config.EXPORTS_DIR / f"{capture_id}.fits").resolve()
    extra_meta = {
        "limitingMag": wcs_data.get("limiting_mag"),
        "skyBrightnessMagArcsec2": wcs_data.get("sky_brightness_mag_arcsec2"),
        "photometricZeroPoint": wcs_data.get("photometric_zero_point"),
        "fwhmArcsec": wcs_data.get("fwhm_arcsec"),
        "elongation": wcs_data.get("elongation"),
        "qualityScore": wcs_data.get("quality_score"),
    }
    fits_export.write_tan_sip_fits(out_path, image_rgb, wcs, extra_meta=extra_meta)
    return {"path": str(out_path)}


@app.get("/transients")
def get_transients(a: str, b: str) -> Dict[str, Any]:
    wcs_a, _ = _load_capture_wcs_and_data(a)
    wcs_b, _ = _load_capture_wcs_and_data(b)
    dir_a = config.CAPTURES_DIR / a
    dir_b = config.CAPTURES_DIR / b
    img_path_a = _find_capture_science_image(dir_a) if dir_a.exists() else None
    img_path_b = _find_capture_science_image(dir_b) if dir_b.exists() else None
    if img_path_a is None or img_path_b is None:
        raise HTTPException(status_code=404, detail="Imagem de uma ou ambas as capturas não encontrada.")
    img_a, lin_a = plate_solver.load_science_image_with_meta(str(img_path_a))
    img_b, lin_b = plate_solver.load_science_image_with_meta(str(img_path_b))
    return transients.detect_transients(a, img_a, lin_a, wcs_a, b, img_b, lin_b, wcs_b)


@app.post("/mosaic/export-hips")
def export_mosaic_hips() -> Dict[str, Any]:
    queued = hips_exporter.start_hips_export_async()
    return {"queued": queued}


@app.get("/mosaic/export-hips/status")
def get_mosaic_hips_status() -> Dict[str, Any]:
    return hips_exporter.get_hips_status()


@app.get("/captures/overlaps")
def get_captures_overlaps() -> Dict[str, Any]:
    return compute_capture_overlaps()


@app.get("/mosaic/meta")
def mosaic_meta() -> Dict[str, Any]:
    with _queue_lock:
        worker_busy = _active_job is not None
    return mosaic_builder.get_mosaic_metadata(allow_compute=not worker_busy)


if __name__ == "__main__":
    port = int(os.environ.get("ASTRO_PYTHON_PORT", "8011"))
    uvicorn.run(app, host="127.0.0.1", port=port, log_level="info")
