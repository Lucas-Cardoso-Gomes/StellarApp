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
import hw_accel
import metadata_extractor
import mosaic_builder
import plate_solver
import telemetry_to_radec
import tile_generator
from wcs_utils import TanSipWcs

ENGINE_SERVICE_ID = "astro-observatory-engine"

app = FastAPI(title="AstroObservatory Scientific Engine", version="1.0.0")

_job_queue: queue.Queue[Dict[str, Any]] = queue.Queue()
_queue_lock = threading.Lock()
_active_job: Optional[str] = None
_queued_ids: Set[str] = set()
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


def _ensure_preview_jpg(
    image_rgb: np.ndarray,
    capture_dir: Path,
    is_linear: bool = True,
    force: bool = False,
) -> str:
    """Generates a clean sRGB JPEG preview (resizing cleanly for already-stretched photos)."""
    preview_path = capture_dir / "preview_stretched.jpg"
    if not force and preview_path.exists() and preview_path.stat().st_size > 0:
        return preview_path.name

    if not is_linear:
        rgb_u8 = np.clip(image_rgb * 255.0 + 0.5, 0, 255).astype(np.uint8)
        im = Image.fromarray(rgb_u8, mode="RGB")
    else:
        lin_rgb, _ = mosaic_builder.prepare_capture_for_mosaic(image_rgb, is_linear=True)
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
            client.post(url, json=payload)
    except Exception:
        # Also persist directly to SQLite if backend webhook is temporarily unreachable
        _fallback_update_sqlite(capture_id, payload)


def _fallback_update_sqlite(capture_id: str, payload: Dict[str, Any]) -> None:
    if not config.OBSERVATORY_DB.exists():
        return
    try:
        conn = sqlite3.connect(str(config.OBSERVATORY_DB), timeout=10.0)
        cur = conn.cursor()
        has_err_key = "errorMessage" in payload
        err_val = payload.get("errorMessage")
        if err_val == "":
            err_val = None
        cols = _table_columns(conn, "Captures")
        has_exp_src = "ExposureSource" in cols
        exp_src_sql = (
            ", ExposureSource = CASE WHEN ExposureSource IS NULL OR ExposureSource = 'NONE' THEN COALESCE(?, ExposureSource) ELSE ExposureSource END"
            if has_exp_src
            else ""
        )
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
            params.append(payload.get("exposureSource"))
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
                DeviceModel = COALESCE(DeviceModel, ?)
                {exp_src_sql}
            WHERE CaptureId = ?
            """,
            tuple(params),
        )
        conn.commit()
        conn.close()
    except Exception:
        pass


def _table_columns(conn: sqlite3.Connection, table: str) -> set[str]:
    try:
        return {str(r[1]) for r in conn.execute(f"PRAGMA table_info({table})").fetchall()}
    except Exception:
        return set()


def _get_capture_layer_settings(capture_id: str) -> tuple[float, bool, float]:
    """Returns (opacity, is_visible, feather_pct) for capture_id from SQLite."""
    if not config.OBSERVATORY_DB.exists():
        return 1.0, True, 8.0
    try:
        conn = sqlite3.connect(str(config.OBSERVATORY_DB), timeout=5.0)
        cols = _table_columns(conn, "Captures")
        if {"Opacity", "IsVisible", "FeatherPct"}.issubset(cols):
            row = conn.execute(
                "SELECT COALESCE(Opacity, 1.0), COALESCE(IsVisible, 1), COALESCE(FeatherPct, 8.0) FROM Captures WHERE CaptureId = ?",
                (capture_id,),
            ).fetchone()
            conn.close()
            if row is not None:
                return float(row[0]), bool(row[1]), float(row[2])
        else:
            conn.close()
    except Exception:
        pass
    return 1.0, True, 8.0


def _fetch_completed_captures_ordered() -> List[Dict[str, Any]]:
    """Returns COMPLETED captures ordered from bottom (lowest LayerOrder) to top (highest LayerOrder)."""
    if not config.OBSERVATORY_DB.exists():
        return []
    conn = sqlite3.connect(str(config.OBSERVATORY_DB), timeout=10.0)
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
                   {wcs_sel}
            FROM Captures
            WHERE Status = 'COMPLETED'
            ORDER BY COALESCE(LayerOrder, 0) ASC, CreatedUtc ASC
            """
        ).fetchall()
    else:
        rows = conn.execute(
            f"""
            SELECT CaptureId, ImageFileName, TotalIntegrationSec, 0, 1.0, 1, 8.0, {wcs_sel}
            FROM Captures
            WHERE Status = 'COMPLETED'
            ORDER BY CreatedUtc ASC
            """
        ).fetchall()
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
        }
        for r in rows
    ]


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

    image_rgb, is_linear = plate_solver.load_science_image_with_meta(str(img_path))
    preview_name = _ensure_preview_jpg(image_rgb, capture_dir, is_linear=is_linear)

    solve_res = plate_solver.solve_plate(image_rgb, telemetry=telemetry)
    if not solve_res.success or solve_res.wcs is None:
        _post_status(capture_id, {
            "status": "FAILED",
            "solveMode": solve_res.solve_mode,
            "previewFileName": preview_name,
            "errorMessage": solve_res.error_message or "Plate solving não convergiu.",
        })
        return

    wcs = solve_res.wcs
    wcs_path = config.SOLVED_DIR / f"{capture_id}_wcs.json"
    wcs_payload = wcs.to_dict()
    wcs_payload["capture_id"] = capture_id
    wcs_payload["solve_mode"] = solve_res.solve_mode
    wcs_payload["matched_stars"] = solve_res.matched_stars
    wcs_payload["rms_error_arcsec"] = round(solve_res.rms_error_arcsec, 3)
    wcs_payload["footprint"] = solve_res.footprint
    wcs_path.write_text(json.dumps(wcs_payload, indent=2), encoding="utf-8")

    _post_status(capture_id, {"status": "BLENDING_MOSAIC"})

    extracted_meta = metadata_extractor.extract_image_metadata(img_path)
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

    opacity, is_visible, feather_pct = _get_capture_layer_settings(capture_id)
    dirty_chunks = mosaic_builder.add_capture_to_mosaic(
        image_rgb,
        wcs,
        integration_sec=blend_integration_sec,
        is_linear=is_linear,
        opacity=opacity,
        feather_pct=feather_pct,
        is_visible=is_visible,
    )

    _post_status(capture_id, {"status": "GENERATING_TILES"})
    tile_generator.update_tiles_for_chunks(dirty_chunks)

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
    }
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
            unified_chunks_dir = cap_dir / "unified_chunks"
            if unified_chunks_dir.is_dir() and any(unified_chunks_dir.glob("chunk_*_*.npz")):
                try:
                    dirty = mosaic_builder.add_unified_layer_to_mosaic(
                        unified_chunks_dir,
                        opacity=item["opacity"],
                        is_visible=item["is_visible"],
                        defer_finalize=True,
                        chunks_dir=staging_chunks,
                    )
                    all_dirty.update(dirty)
                    processed += 1
                except Exception as cap_exc:
                    skipped += 1
                    print(f"[AstroEngine] Erro ao compor camada unificada {capture_id}: {cap_exc}")
                    traceback.print_exc()
                continue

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
                wcs = TanSipWcs.from_dict(json.loads(wcs_path.read_text(encoding="utf-8")))
                image_rgb, is_linear = plate_solver.load_science_image_with_meta(str(img_path))
                _ensure_preview_jpg(image_rgb, cap_dir, is_linear=is_linear, force=False)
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
                )
                all_dirty.update(dirty)
                processed += 1
            except Exception as cap_exc:
                skipped += 1
                print(f"[AstroEngine] Erro ao compor captura {capture_id} no reprocessamento: {cap_exc}")
                traceback.print_exc()

        if all_dirty:
            sorted_dirty = sorted(all_dirty)
            _update_reprocess_status(
                phase=f"Renderizando {len(sorted_dirty)} chunks do mosaico...",
                processed_captures=processed,
                skipped_captures=skipped,
            )
            mosaic_builder.finalize_chunks(sorted_dirty, chunks_dir=staging_chunks)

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
        meta = mosaic_builder.update_mosaic_metadata()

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
    """
    if not config.OBSERVATORY_DB.exists():
        return []
    queued: List[str] = []
    try:
        with _queue_lock:
            in_flight: Set[str] = set(_queued_ids)
            if _active_job and _active_job != "REPROCESS_MOSAIC":
                in_flight.add(_active_job)

        conn = sqlite3.connect(str(config.OBSERVATORY_DB), timeout=10.0)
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
        to_reset = [str(r[0]) for r in rows if str(r[0]) not in in_flight]
        if to_reset:
            placeholders = ",".join("?" for _ in to_reset)
            cur.execute(
                f"UPDATE Captures SET Status = 'PENDING', ErrorMessage = NULL WHERE CaptureId IN ({placeholders})",
                to_reset,
            )
            conn.commit()
        conn.close()

        for cid in to_reset:
            if _enqueue_capture_id(cid):
                queued.append(cid)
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
            conn = sqlite3.connect(str(config.STAR_CATALOG_DB))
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
        "sep": plate_solver.HAS_SEP,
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
    conn = sqlite3.connect(str(config.OBSERVATORY_DB), timeout=10.0)
    cur = conn.cursor()
    cur.execute("SELECT CaptureId FROM Captures WHERE Status = 'FAILED' ORDER BY CreatedUtc ASC")
    ids = [str(r[0]) for r in cur.fetchall()]
    if ids:
        cur.execute("UPDATE Captures SET Status = 'PENDING', ErrorMessage = NULL WHERE Status = 'FAILED'")
        conn.commit()
    conn.close()
    queued_ids: List[str] = []
    for cid in ids:
        if _enqueue_capture_id(cid):
            queued_ids.append(cid)
    return {"queued": len(queued_ids), "capture_ids": queued_ids}


_pixel_hash_lock = threading.Lock()
_pixel_hash_cache: Dict[str, tuple[str, int, int, str]] = {}
_unify_lock = threading.Lock()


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


def compute_all_pixel_hashes() -> Dict[str, str]:
    if not config.CAPTURES_DIR.exists():
        return {}

    candidates: List[tuple[str, Path, os.stat_result]] = []
    result: Dict[str, str] = {}

    for cap_dir in config.CAPTURES_DIR.iterdir():
        if not cap_dir.is_dir():
            continue
        cid = cap_dir.name
        if ".." in cid or "/" in cid or "\\" in cid:
            continue
        # Skip unified mosaic captures from duplicate pixel scanning
        if (cap_dir / "unified_chunks").is_dir():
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
            cached = _pixel_hash_cache.get(cid)
        if cached and cached[0] == key_path and cached[1] == st.st_mtime_ns and cached[2] == st.st_size:
            result[cid] = cached[3]
        else:
            candidates.append((cid, target, st))

    if candidates:
        def _hash_one(entry: tuple[str, Path, os.stat_result]) -> Optional[tuple[str, str, int, int, str]]:
            cid, target, st = entry
            digest = _compute_exact_pixel_sha256(target)
            if not digest:
                return None
            return (cid, str(target), st.st_mtime_ns, st.st_size, digest)

        workers = min(len(candidates), hw_accel.get_accelerator().get_recommended_cpu_workers())
        with ThreadPoolExecutor(max_workers=max(1, workers)) as pool:
            for item in pool.map(_hash_one, candidates):
                if item is None:
                    continue
                cid, key_path, mtime_ns, size, digest = item
                with _pixel_hash_lock:
                    _pixel_hash_cache[cid] = (key_path, mtime_ns, size, digest)
                result[cid] = digest

    return result


@app.get("/captures/pixel-hashes")
def get_pixel_hashes() -> Dict[str, Any]:
    hashes = compute_all_pixel_hashes()
    return {"hashes": hashes, "count": len(hashes)}


@app.get("/captures/perceptual-hashes")
def get_perceptual_hashes() -> Dict[str, Any]:
    hashes = compute_all_pixel_hashes()
    return {"hashes": hashes, "count": len(hashes)}


class UnifyMosaicRequest(BaseModel):
    replace_originals: bool = True
    unified_capture_id: Optional[str] = None


@app.post("/mosaic/unify")
def unify_mosaic(req: UnifyMosaicRequest) -> Dict[str, Any]:
    if not _unify_lock.acquire(blocking=False):
        raise HTTPException(status_code=409, detail="Uma unificação já está em andamento.")
    try:
        with _queue_lock:
            if _active_job is not None or not _job_queue.empty():
                raise HTTPException(
                    status_code=409,
                    detail="Aguarde o processamento atual da fila terminar antes de unificar o mosaico.",
                )

        caps = _fetch_completed_captures_ordered()
        visible_caps = [c for c in caps if c["is_visible"]]
        if not visible_caps:
            raise HTTPException(status_code=400, detail="Nenhuma foto visível e integrada encontrada para unificar.")

        if req.replace_originals:
            non_unified = [
                c for c in visible_caps
                if not (config.CAPTURES_DIR / c["capture_id"] / "unified_chunks").is_dir()
            ]
            if len(visible_caps) < 2 and len(non_unified) == 0:
                raise HTTPException(status_code=400, detail="O mosaico já está unificado em uma única camada.")

        has_npz = any(config.MOSAIC_CHUNKS_DIR.glob("chunk_*_*.npz"))
        if not has_npz:
            _reprocess_all_mosaic(job_id=0)

        stamp = datetime.now(timezone.utc).strftime("%Y%m%d_%H%M%S")
        img_name = f"mosaico_unificado_{stamp}.png"

        if req.replace_originals:
            unified_id = (req.unified_capture_id or "").strip() or str(uuid.uuid4())
            if ".." in unified_id or "/" in unified_id or "\\" in unified_id:
                raise HTTPException(status_code=400, detail="Identificador de captura unificada inválido.")
            cap_dir = config.CAPTURES_DIR / unified_id
            cap_dir.mkdir(parents=True, exist_ok=True)
            giant_png_path = cap_dir / img_name
            preview_jpg_path = cap_dir / "preview_stretched.jpg"
            unified_chunks_dst = cap_dir / "unified_chunks"
        else:
            unified_id = None
            exports_dir = config.DATA_DIR / "exports"
            exports_dir.mkdir(parents=True, exist_ok=True)
            giant_png_path = exports_dir / img_name
            preview_jpg_path = None
            unified_chunks_dst = None

        artifacts = mosaic_builder.build_unified_mosaic_artifacts(
            giant_png_path=giant_png_path,
            preview_jpg_path=preview_jpg_path,
            unified_chunks_dst=unified_chunks_dst,
        )
        meta = mosaic_builder.update_mosaic_metadata()
        sky_cov_pct = float(meta.get("sky_coverage_pct", 0.0))
        sky_cov_sq_deg = float(meta.get("sky_coverage_sq_deg", 0.0))

        # Aggregate scientific stats from visible completed source captures
        total_int = 0.0
        total_stars = 0
        total_frames = 0
        if config.OBSERVATORY_DB.exists():
            conn = sqlite3.connect(str(config.OBSERVATORY_DB), timeout=10.0)
            ids_list = [c["capture_id"] for c in visible_caps]
            for i in range(0, len(ids_list), 400):
                chunk_ids = ids_list[i:i + 400]
                ph = ",".join("?" for _ in chunk_ids)
                rows = conn.execute(
                    f"SELECT TotalIntegrationSec, MatchedStars, FrameCount FROM Captures WHERE CaptureId IN ({ph})",
                    chunk_ids,
                ).fetchall()
                for r in rows:
                    if r[0] is not None and math.isfinite(float(r[0])) and float(r[0]) > 0:
                        total_int += float(r[0])
                    if r[1] is not None and int(r[1]) > 0:
                        total_stars += int(r[1])
                    total_frames += int(r[2]) if (r[2] is not None and int(r[2]) > 0) else 1
            conn.close()

        wcs_path_str: Optional[str] = None
        if req.replace_originals and unified_id is not None:
            wcs_path = config.SOLVED_DIR / f"{unified_id}_wcs.json"
            pixel_scale = round((360.0 / float(config.MOSAIC_WIDTH)) * 3600.0, 4)
            wcs_payload = {
                "capture_id": unified_id,
                "ctype": ["RA---CAR", "DEC--CAR"],
                "projection": "EQUIRECTANGULAR",
                "solve_mode": "UNIFIED",
                "mosaic_width": config.MOSAIC_WIDTH,
                "mosaic_height": config.MOSAIC_HEIGHT,
                "chunk_size": config.CHUNK_SIZE,
                "crop_x": artifacts["crop_x"],
                "crop_y": artifacts["crop_y"],
                "crop_w": artifacts["out_w"],
                "crop_h": artifacts["out_h"],
                "image_width": artifacts["out_w"],
                "image_height": artifacts["out_h"],
                "crval_ra": artifacts["center_ra"],
                "crval_dec": artifacts["center_dec"],
                "pixel_scale_arcsec": pixel_scale,
                "fov_horizontal_deg": artifacts["fov_h_deg"],
                "fov_vertical_deg": artifacts["fov_v_deg"],
                "rotation_deg": 0.0,
                "sky_area_sq_deg": sky_cov_sq_deg,
                "matched_stars": total_stars,
                "source_capture_count": len(visible_caps),
                "active_chunks": artifacts["active_chunks"],
                "coverage_mask_w": artifacts["coverage_mask_w"],
                "coverage_mask_h": artifacts["coverage_mask_h"],
                "coverage_mask_b64": artifacts["coverage_mask_b64"],
            }
            wcs_path.write_text(json.dumps(wcs_payload, indent=2), encoding="utf-8")
            wcs_path_str = str(wcs_path)

        return {
            "unified_capture_id": unified_id,
            "replace_originals": req.replace_originals,
            "image_file_name": img_name,
            "preview_file_name": "preview_stretched.jpg" if req.replace_originals else None,
            "export_file_name": None if req.replace_originals else img_name,
            "wcs_json_path": wcs_path_str,
            "width": artifacts["out_w"],
            "height": artifacts["out_h"],
            "file_size_bytes": artifacts["file_size_bytes"],
            "source_capture_ids": [c["capture_id"] for c in visible_caps],
            "unified_count": len(visible_caps),
            "total_integration_sec": round(total_int, 2) if total_int > 0 else None,
            "matched_stars": total_stars,
            "frame_count": total_frames,
            "center_ra": artifacts["center_ra"],
            "center_dec": artifacts["center_dec"],
            "fov_h_deg": artifacts["fov_h_deg"],
            "fov_v_deg": artifacts["fov_v_deg"],
            "sky_coverage_pct": sky_cov_pct,
            "sky_coverage_sq_deg": sky_cov_sq_deg,
            "mosaic_version": int(meta.get("mosaic_version", 0)),
        }
    finally:
        _unify_lock.release()


@app.get("/captures/overlaps")
def get_captures_overlaps() -> Dict[str, Any]:
    return compute_capture_overlaps()


@app.get("/mosaic/meta")
def mosaic_meta() -> Dict[str, Any]:
    if config.MOSAIC_META_PATH.exists():
        return json.loads(config.MOSAIC_META_PATH.read_text(encoding="utf-8"))
    return mosaic_builder.update_mosaic_metadata()


if __name__ == "__main__":
    port = int(os.environ.get("ASTRO_PYTHON_PORT", "8011"))
    uvicorn.run(app, host="127.0.0.1", port=port, log_level="info")
