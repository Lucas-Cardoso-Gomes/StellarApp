"""
Extracts exposure time, ISO, and camera make/model from astronomical image files
(JPEG, TIFF, PNG, WebP) via EXIF, TIFF tags, XMP, and text metadata chunks.
"""

from __future__ import annotations

import math
from pathlib import Path
import re
from typing import Any, Dict, Optional

from PIL import Image

try:
    import tifffile
except ImportError:  # pragma: no cover
    tifffile = None

MIN_VALID_EXPOSURE_SEC = 1e-6
MAX_VALID_EXPOSURE_SEC = 86400.0 * 30.0

_XMP_EXPOSURE_RE = re.compile(
    r"""(?:exif|aux|tiff):ExposureTime\s*(?:=\s*["']([^"']+)["']|>\s*([^<\s]+)\s*<)""",
    re.IGNORECASE,
)
_XMP_SHUTTER_RE = re.compile(
    r"""exif:ShutterSpeedValue\s*(?:=\s*["']([^"']+)["']|>\s*([^<\s]+)\s*<)""",
    re.IGNORECASE,
)
_XMP_ISO_RE = re.compile(
    r"""exif:ISOSpeedRatings[^>]*>(?:\s*<rdf:Seq>\s*<rdf:li>)?\s*(\d+)""",
    re.IGNORECASE,
)
_XMP_FL35_RE = re.compile(
    r"""exif:FocalLengthIn35mmFilm\s*(?:=\s*["']([^"']+)["']|>\s*([^<\s]+)\s*<)""",
    re.IGNORECASE,
)
_XMP_FL_RE = re.compile(
    r"""exif:FocalLength\s*(?:=\s*["']([^"']+)["']|>\s*([^<\s]+)\s*<)""",
    re.IGNORECASE,
)
_TEXT_EXPOSURE_RE = re.compile(
    r"""\b(?:EXPTIME|EXPOSURE|ExposureTime)\s*[:=]\s*([0-9]+(?:\.[0-9]+)?(?:\s*/\s*[0-9]+(?:\.[0-9]+)?)?)""",
    re.IGNORECASE,
)


def _is_valid_exposure(val: Optional[float]) -> bool:
    return (
        val is not None
        and isinstance(val, (int, float))
        and math.isfinite(val)
        and MIN_VALID_EXPOSURE_SEC <= float(val) <= MAX_VALID_EXPOSURE_SEC
    )


def _to_float(val: Any) -> Optional[float]:
    if val is None:
        return None
    if isinstance(val, (int, float)):
        f = float(val)
        return f if math.isfinite(f) else None
    if isinstance(val, tuple) and len(val) == 2:
        try:
            num, den = float(val[0]), float(val[1])
            if den != 0:
                f = num / den
                return f if math.isfinite(f) else None
        except Exception:
            return None
    if hasattr(val, "numerator") and hasattr(val, "denominator"):
        try:
            den = float(val.denominator)
            if den != 0:
                f = float(val.numerator) / den
                return f if math.isfinite(f) else None
        except Exception:
            return None
    if isinstance(val, str):
        s = val.strip()
        if not s:
            return None
        if "/" in s:
            parts = s.split("/", 1)
            try:
                num, den = float(parts[0].strip()), float(parts[1].strip())
                if den != 0:
                    f = num / den
                    return f if math.isfinite(f) else None
            except Exception:
                return None
        try:
            f = float(s)
            return f if math.isfinite(f) else None
        except Exception:
            return None
    return None


def _to_iso(val: Any) -> Optional[int]:
    if val is None:
        return None
    if isinstance(val, (list, tuple)) and val:
        val = val[0]
    f = _to_float(val)
    if f is not None and 1 <= f <= 10_000_000:
        return int(round(f))
    return None


def _format_device(make: Any, model: Any) -> Optional[str]:
    mk = str(make).strip().strip("\x00") if make else ""
    md = str(model).strip().strip("\x00") if model else ""
    if not mk and not md:
        return None
    if not mk:
        return md
    if not md:
        return mk
    if md.lower().startswith(mk.lower()):
        return md
    return f"{mk} {md}"


def _parse_xmp_exposure(xmp: str) -> Optional[float]:
    m = _XMP_EXPOSURE_RE.search(xmp)
    if m:
        raw = m.group(1) or m.group(2)
        val = _to_float(raw)
        if _is_valid_exposure(val):
            return float(val)
    m2 = _XMP_SHUTTER_RE.search(xmp)
    if m2:
        raw = m2.group(1) or m2.group(2)
        tv = _to_float(raw)
        if tv is not None and -20.0 <= tv <= 30.0:
            sec = math.pow(2.0, -tv)
            if _is_valid_exposure(sec):
                return sec
    return None


def extract_image_metadata(image_path: str | Path) -> Dict[str, Any]:
    """
    Returns dict with keys:
      exposure_sec: Optional[float]
      exposure_source: Optional[str]  ('EXIF' | 'XMP' | 'METADATA' | None)
      iso: Optional[int]
      device_model: Optional[str]
    """
    path = Path(image_path)
    result: Dict[str, Any] = {
        "exposure_sec": None,
        "exposure_source": None,
        "iso": None,
        "device_model": None,
        "focal_length_mm": None,
        "focal_length_35mm_equiv": None,
    }
    if not path.exists():
        return result

    exposure_sec: Optional[float] = None
    exposure_source: Optional[str] = None
    shutter_apex: Optional[float] = None
    iso: Optional[int] = None
    make: Optional[str] = None
    model: Optional[str] = None
    focal_length_mm: Optional[float] = None
    focal_length_35mm_equiv: Optional[float] = None
    xmp_chunks: list[str] = []
    text_chunks: list[str] = []

    try:
        with Image.open(path) as im:
            exif = im.getexif()
            sub: Dict[Any, Any] = {}
            if exif:
                try:
                    sub = dict(exif.get_ifd(0x8769))
                except Exception:
                    sub = {}
                make = exif.get(271) or sub.get(271)
                model = exif.get(272) or sub.get(272)
                desc = exif.get(270)
                if isinstance(desc, str) and desc.strip():
                    text_chunks.append(desc)

                raw_exp = sub.get(33434) if 33434 in sub else exif.get(33434)
                val_exp = _to_float(raw_exp)
                if _is_valid_exposure(val_exp):
                    exposure_sec = float(val_exp)
                    exposure_source = "EXIF"

                raw_shutter = sub.get(37377) if 37377 in sub else exif.get(37377)
                val_shutter = _to_float(raw_shutter)
                if val_shutter is not None and -20.0 <= val_shutter <= 30.0:
                    shutter_apex = val_shutter

                raw_iso = (
                    sub.get(34855)
                    if 34855 in sub
                    else (exif.get(34855) if 34855 in exif else sub.get(34867))
                )
                iso = _to_iso(raw_iso)

                raw_fl = sub.get(37386) if 37386 in sub else exif.get(37386)
                v_fl = _to_float(raw_fl)
                if v_fl is not None and 0.5 <= v_fl <= 10000.0:
                    focal_length_mm = float(v_fl)

                raw_fl35 = sub.get(41989) if 41989 in sub else exif.get(41989)
                v_fl35 = _to_float(raw_fl35)
                if v_fl35 is not None and 4.0 <= v_fl35 <= 10000.0:
                    focal_length_35mm_equiv = float(v_fl35)

            for key, val in (im.info or {}).items():
                lk = str(key).lower()
                if lk in ("xmp", "xml:com.adobe.xmp"):
                    txt = val.decode("utf-8", "ignore") if isinstance(val, (bytes, bytearray)) else str(val)
                    xmp_chunks.append(txt)
                elif lk in ("exptime", "exposure", "exposuretime"):
                    v = _to_float(val)
                    if _is_valid_exposure(v) and exposure_sec is None:
                        exposure_sec = float(v)
                        exposure_source = "METADATA"
                elif isinstance(val, (str, bytes, bytearray)) and lk in ("comment", "description", "parameters"):
                    txt = val.decode("utf-8", "ignore") if isinstance(val, (bytes, bytearray)) else val
                    text_chunks.append(txt)
    except Exception:
        pass

    if path.suffix.lower() in (".tif", ".tiff") and tifffile is not None:
        try:
            with tifffile.TiffFile(path) as tf:
                tags = tf.pages[0].tags
                if "ExifTag" in tags and isinstance(tags["ExifTag"].value, dict):
                    ev = tags["ExifTag"].value
                    if exposure_sec is None:
                        v = _to_float(ev.get("ExposureTime") or ev.get(33434))
                        if _is_valid_exposure(v):
                            exposure_sec = float(v)
                            exposure_source = "EXIF"
                    if shutter_apex is None:
                        tv = _to_float(ev.get("ShutterSpeedValue") or ev.get(37377))
                        if tv is not None and -20.0 <= tv <= 30.0:
                            shutter_apex = tv
                    if iso is None:
                        iso = _to_iso(ev.get("ISOSpeedRatings") or ev.get(34855) or ev.get("ISOSpeed"))
                    if focal_length_mm is None:
                        v_fl = _to_float(ev.get("FocalLength") or ev.get(37386))
                        if v_fl is not None and 0.5 <= v_fl <= 10000.0:
                            focal_length_mm = float(v_fl)
                    if focal_length_35mm_equiv is None:
                        v_fl35 = _to_float(ev.get("FocalLengthIn35mmFilm") or ev.get(41989))
                        if v_fl35 is not None and 4.0 <= v_fl35 <= 10000.0:
                            focal_length_35mm_equiv = float(v_fl35)
                if "XMP" in tags and not xmp_chunks:
                    xv = tags["XMP"].value
                    xmp_chunks.append(xv.decode("utf-8", "ignore") if isinstance(xv, (bytes, bytearray)) else str(xv))
                if "ImageDescription" in tags:
                    dv = tags["ImageDescription"].value
                    if isinstance(dv, str) and dv.strip():
                        text_chunks.append(dv)
        except Exception:
            pass

    if exposure_sec is None and shutter_apex is not None:
        sec = math.pow(2.0, -shutter_apex)
        if _is_valid_exposure(sec):
            exposure_sec = sec
            exposure_source = "EXIF"

    if xmp_chunks:
        xmp_all = "\n".join(xmp_chunks)
        if exposure_sec is None:
            xmp_exp = _parse_xmp_exposure(xmp_all)
            if _is_valid_exposure(xmp_exp):
                exposure_sec = xmp_exp
                exposure_source = "XMP"
        if iso is None:
            m_iso = _XMP_ISO_RE.search(xmp_all)
            if m_iso:
                iso = _to_iso(m_iso.group(1))
        if focal_length_35mm_equiv is None:
            m_fl35 = _XMP_FL35_RE.search(xmp_all)
            if m_fl35:
                v_fl35 = _to_float(m_fl35.group(1) or m_fl35.group(2))
                if v_fl35 is not None and 4.0 <= v_fl35 <= 10000.0:
                    focal_length_35mm_equiv = float(v_fl35)
        if focal_length_mm is None:
            m_fl = _XMP_FL_RE.search(xmp_all)
            if m_fl:
                v_fl = _to_float(m_fl.group(1) or m_fl.group(2))
                if v_fl is not None and 0.5 <= v_fl <= 10000.0:
                    focal_length_mm = float(v_fl)

    if exposure_sec is None and text_chunks:
        for txt in text_chunks:
            m = _TEXT_EXPOSURE_RE.search(txt)
            if m:
                v = _to_float(m.group(1))
                if _is_valid_exposure(v):
                    exposure_sec = float(v)
                    exposure_source = "METADATA"
                    break

    if _is_valid_exposure(exposure_sec):
        result["exposure_sec"] = round(float(exposure_sec), 6)
        result["exposure_source"] = exposure_source or "EXIF"
    result["iso"] = iso
    result["device_model"] = _format_device(make, model)
    result["focal_length_mm"] = round(focal_length_mm, 3) if focal_length_mm is not None else None
    result["focal_length_35mm_equiv"] = round(focal_length_35mm_equiv, 2) if focal_length_35mm_equiv is not None else None
    return result
