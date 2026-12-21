from pathlib import Path
import os

ENGINE_DIR = Path(__file__).resolve().parent
REPO_ROOT = ENGINE_DIR.parent
DATA_DIR = Path(os.environ.get("ASTRO_DATA_DIR", REPO_ROOT / "data")).resolve()

CAPTURES_DIR = DATA_DIR / "captures"
SOLVED_DIR = DATA_DIR / "solved"
MOSAIC_TILES_DIR = DATA_DIR / "mosaic_tiles"
MOSAIC_STATE_DIR = DATA_DIR / "mosaic_state"
MOSAIC_CHUNKS_DIR = MOSAIC_STATE_DIR / "chunks"
MOSAIC_META_PATH = MOSAIC_STATE_DIR / "mosaic_meta.json"
EXPORTS_DIR = DATA_DIR / "exports"
HIPS_DIR = DATA_DIR / "hips"

STAR_CATALOG_DB = DATA_DIR / "star_catalog.db"
QUAD_INDEX_PATH = DATA_DIR / "quad_index.npz"
BUNDLED_BSC5_GZ = ENGINE_DIR / "catalogs" / "bsc5.csv.gz"
DEEP_SKY_JSON = DATA_DIR / "deep_sky_catalog.json"
OBSERVATORY_DB = DATA_DIR / "observatory.db"

_DEFAULT_SCHEME = "http" if os.environ.get("ASTRO_DISABLE_HTTPS") == "1" else "https"
_DEFAULT_WEB_PORT = os.environ.get("ASTRO_WEB_PORT", "5000")
BACKEND_WEBHOOK_BASE = os.environ.get("ASTRO_BACKEND_URL", f"{_DEFAULT_SCHEME}://127.0.0.1:{_DEFAULT_WEB_PORT}")

# Master equirectangular sky canvas: 16384 x 8192 (360° x 180°, ~79.1 arcsec/px at equator)
MOSAIC_WIDTH = 16384
MOSAIC_HEIGHT = 8192
CHUNK_SIZE = 1024
TILE_SIZE = 256
DZI_MAX_LEVEL = 14  # log2(16384) = 14

for _d in (
    DATA_DIR,
    CAPTURES_DIR,
    SOLVED_DIR,
    MOSAIC_TILES_DIR,
    MOSAIC_STATE_DIR,
    MOSAIC_CHUNKS_DIR,
    EXPORTS_DIR,
    HIPS_DIR,
):
    _d.mkdir(parents=True, exist_ok=True)
