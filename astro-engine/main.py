"""
Python Scientific Engine Service (FastAPI on 127.0.0.1:8001).
Processes queued captures sequentially in a background worker thread:
  SOLVING_WCS -> BLENDING_MOSAIC -> GENERATING_TILES -> COMPLETED / FAILED
Notifies C# ASP.NET Core backend via internal webhook & updates mosaic/tile artifacts.
"""

from __future__ import annotations

import json
import math
from pathlib import Path
import queue
import sqlite3
import threading
import traceback
from typing import Any, Dict, List, Optional

from fastapi import FastAPI
import httpx
import numpy as np
from PIL import Image
import uvicorn

import config
import mosaic_builder
import plate_solver
import telemetry_to_radec
import tile_generator
from wcs_utils import TanSipWcs

app = FastAPI(title="AstroObservatory Scientific Engine", version="1.0.0")

_job_queue: queue.Queue[Dict[str, Any]] = queue.Queue()
_queue_lock = threading.Lock()
_active_job: Optional[str] = None


def _ensure_preview_jpg(image_rgb: np.ndarray, capture_dir: Path) -> str:
    """Generates an Asinh auto-stretched JPEG preview if manual upload lacked one."""
    preview_path = capture_dir / "preview_stretched.jpg"
    if preview_path.exists() and preview_path.stat().st_size > 0:
        return preview_path.name

    eq, _ = mosaic_builder._equalize_background(image_rgb)
    beta = 16.0
    inv = 1.0 / math.asinh(beta)
    sub = np.maximum(0.0, eq - mosaic_builder.SKY_PEDESTAL)
    stretched = np.clip(np.arcsinh(beta * (sub / 0.25)) * inv, 0.0, 1.0)
    rgb_u8 = np.clip(np.power(stretched, 1.0 / 2.2) * 255.0 + 0.5, 0, 255).astype(np.uint8)
    Image.fromarray(rgb_u8, mode="RGB").save(preview_path, format="JPEG", quality=90)
    return preview_path.name


def _post_status(capture_id: str, payload: Dict[str, Any]) -> None:
    url = f"{config.BACKEND_WEBHOOK_BASE}/api/internal/captures/{capture_id}/status"
    try:
        with httpx.Client(timeout=10.0) as client:
            client.post(url, json=payload)
    except Exception:
        # Also persist directly to SQLite if backend webhook is temporarily unreachable
        _fallback_update_sqlite(capture_id, payload)


def _fallback_update_sqlite(capture_id: str, payload: Dict[str, Any]) -> None:
    if not config.OBSERVATORY_DB.exists():
        return
    try:
        conn = sqlite3.connect(str(config.OBSERVATORY_DB), timeout=5.0)
        cur = conn.cursor()
        cur.execute(
            """
            UPDATE Captures
            SET Status = COALESCE(?, Status),
                ErrorMessage = COALESCE(?, ErrorMessage),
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
                PreviewFileName = COALESCE(?, PreviewFileName)
            WHERE CaptureId = ?
            """,
            (
                payload.get("status"),
                payload.get("errorMessage"),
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
                capture_id,
            ),
        )
        conn.commit()
        conn.close()
    except Exception:
        pass


def _process_single_capture(capture_id: str) -> None:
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
            if p.is_file() and p.name != "preview_stretched.jpg" and p.suffix.lower() in (".tif", ".tiff", ".png", ".jpg", ".jpeg"):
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

    _post_status(capture_id, {"status": "SOLVING_WCS"})

    image_rgb = plate_solver.load_science_image(str(img_path))
    preview_name = _ensure_preview_jpg(image_rgb, capture_dir)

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

    integration_sec = 60.0
    if telemetry and isinstance(telemetry.get("stack_info"), dict):
        integration_sec = float(telemetry["stack_info"].get("total_integration_sec") or 60.0)

    dirty_chunks = mosaic_builder.add_capture_to_mosaic(image_rgb, wcs, integration_sec=integration_sec)

    _post_status(capture_id, {"status": "GENERATING_TILES"})
    tile_generator.update_tiles_for_chunks(dirty_chunks)

    fov_h, fov_v = wcs.fov_deg
    _post_status(capture_id, {
        "status": "COMPLETED",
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
    })


def _reprocess_all_mosaic() -> None:
    mosaic_builder.reset_mosaic_state()
    tile_generator.reset_tiles()

    if not config.OBSERVATORY_DB.exists():
        return

    conn = sqlite3.connect(str(config.OBSERVATORY_DB), timeout=10.0)
    cur = conn.cursor()
    cur.execute("SELECT CaptureId, ImageFileName, TotalIntegrationSec FROM Captures WHERE Status = 'COMPLETED' ORDER BY CreatedUtc ASC")
    rows = cur.fetchall()
    conn.close()

    all_dirty: set[tuple[int, int]] = set()
    for capture_id, img_name, total_int in rows:
        wcs_path = config.SOLVED_DIR / f"{capture_id}_wcs.json"
        img_path = config.CAPTURES_DIR / capture_id / (img_name or "stacked_linear.tiff")
        if not wcs_path.exists() or not img_path.exists():
            continue
        wcs = TanSipWcs.from_dict(json.loads(wcs_path.read_text(encoding="utf-8")))
        image_rgb = plate_solver.load_science_image(str(img_path))
        dirty = mosaic_builder.add_capture_to_mosaic(image_rgb, wcs, integration_sec=float(total_int or 60.0))
        all_dirty.update(dirty)

    if all_dirty:
        tile_generator.update_tiles_for_chunks(sorted(all_dirty))


def _worker_loop() -> None:
    global _active_job
    while True:
        job = _job_queue.get()
        try:
            kind = job.get("kind")
            if kind == "capture":
                cid = job["capture_id"]
                with _queue_lock:
                    _active_job = cid
                _process_single_capture(cid)
            elif kind == "reprocess":
                with _queue_lock:
                    _active_job = "REPROCESS_MOSAIC"
                _reprocess_all_mosaic()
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
            _job_queue.task_done()


@app.on_event("startup")
def on_startup() -> None:
    tile_generator.ensure_dzi_manifest()
    tile_generator.ensure_blank_tile()
    if not config.STAR_CATALOG_DB.exists() or not config.DEEP_SKY_JSON.exists():
        import init_catalog
        init_catalog.build_star_catalog(config.STAR_CATALOG_DB)
        init_catalog.build_deep_sky_catalog(config.DEEP_SKY_JSON)
    t = threading.Thread(target=_worker_loop, daemon=True, name="AstroWorker")
    t.start()


@app.get("/health")
def health() -> Dict[str, Any]:
    with _queue_lock:
        active = _active_job
    return {
        "status": "ok",
        "astropy": telemetry_to_radec.HAS_ASTROPY,
        "sep": plate_solver.HAS_SEP,
        "queue_size": _job_queue.qsize(),
        "active_job": active,
    }


@app.post("/process/{capture_id}")
def enqueue_capture(capture_id: str) -> Dict[str, Any]:
    _job_queue.put({"kind": "capture", "capture_id": capture_id})
    return {"queued": True, "capture_id": capture_id, "queue_size": _job_queue.qsize()}


@app.post("/mosaic/reprocess")
def enqueue_reprocess() -> Dict[str, Any]:
    _job_queue.put({"kind": "reprocess"})
    return {"queued": True, "job": "reprocess", "queue_size": _job_queue.qsize()}


@app.get("/mosaic/meta")
def mosaic_meta() -> Dict[str, Any]:
    if config.MOSAIC_META_PATH.exists():
        return json.loads(config.MOSAIC_META_PATH.read_text(encoding="utf-8"))
    return mosaic_builder.update_mosaic_metadata()


if __name__ == "__main__":
    uvicorn.run(app, host="127.0.0.1", port=8001, log_level="info")
