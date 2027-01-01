/* StellarApp Service Worker — offline app shell, catalog cache & bounded tile LRU.
 * Security invariant: NEVER caches admin, auth, internal, or mutating endpoints. */
const SHELL_CACHE = "stellar-shell-v4";
const CATALOG_CACHE = "stellar-catalog-v2";
const TILE_CACHE = "stellar-tiles-v2";
const API_CACHE = "stellar-api-v2";
const MAX_CACHED_TILES = 250;

const APP_SHELL_URLS = [
  "/",
  "/index.html",
  "/manifest.webmanifest",
  "/icon.svg",
  "/css/observatory.css",
  "/css/captures-page.css",
  "/css/features.css",
  "/lib/openseadragon/openseadragon.min.js",
  "/js/sky-util.js",
  "/js/modal-a11y.js",
  "/js/version-poller.js",
  "/js/sphere-viewer.js",
  "/js/timelapse-viewer.js",
  "/js/photo-config.js",
  "/js/duplicate-comparator.js",
  "/js/sky-search.js",
  "/js/captures-page.js",
  "/js/observatory.js",
  "/js/lightbox-detail.js",
  "/js/share.js",
  "/js/stars-overlay.js",
  "/js/messier-progress.js",
  "/js/coverage-overlay.js",
  "/js/stats-dashboard.js",
  "/js/planner.js",
  "/js/favorites.js",
  "/js/tour.js",
  "/js/notifications.js",
  "/js/app-download.js",
  "/js/pwa.js",
];

// Endpoints that MUST NEVER be cached under any circumstance.
const NEVER_CACHE_PREFIXES = [
  "/api/auth/",
  "/api/internal/",
  "/api/hardware/",
  "/api/version",
  "/api/captures/overlaps",
  "/api/captures/duplicates",
  "/api/captures/upload",
  "/api/captures/delete",
  "/api/captures/retry",
  "/api/captures/process",
  "/api/mosaic/reprocess",
  "/api/mosaic/export-hips",
  "/api/app/android",
  "/download/apk",
];

function isNeverCachePath(pathname) {
  for (const prefix of NEVER_CACHE_PREFIXES) {
    if (pathname === prefix || pathname.startsWith(prefix)) return true;
  }
  return false;
}

self.addEventListener("install", (event) => {
  event.waitUntil(
    caches
      .open(SHELL_CACHE)
      .then((cache) =>
        Promise.allSettled(
          APP_SHELL_URLS.map((u) =>
            cache.add(new Request(u, { cache: "reload" })).catch(() => {})
          )
        )
      )
      .then(() => self.skipWaiting())
  );
});

self.addEventListener("activate", (event) => {
  const valid = new Set([SHELL_CACHE, CATALOG_CACHE, TILE_CACHE, API_CACHE]);
  event.waitUntil(
    caches
      .keys()
      .then((keys) =>
        Promise.all(keys.filter((k) => !valid.has(k)).map((k) => caches.delete(k)))
      )
      .then(() => self.clients.claim())
  );
});

async function trimTileCache() {
  try {
    const cache = await caches.open(TILE_CACHE);
    const keys = await cache.keys();
    if (keys.length <= MAX_CACHED_TILES) return;
    const excess = keys.length - MAX_CACHED_TILES + 25;
    for (let i = 0; i < Math.min(excess, keys.length); i++) {
      await cache.delete(keys[i]);
    }
  } catch {}
}

async function cacheFirstTile(req) {
  const cache = await caches.open(TILE_CACHE);
  const hit = await cache.match(req);
  if (hit) {
    // Touch LRU order by re-inserting asynchronously
    cache.delete(req).then(() => cache.put(req, hit.clone())).catch(() => {});
    return hit;
  }
  const res = await fetch(req);
  if (res && res.ok) {
    cache.put(req, res.clone()).then(() => trimTileCache()).catch(() => {});
  }
  return res;
}

async function staleWhileRevalidate(req, cacheName) {
  const cache = await caches.open(cacheName);
  const cached = await cache.match(req);
  const netPromise = fetch(req)
    .then((res) => {
      if (res && res.ok) {
        cache.put(req, res.clone()).catch(() => {});
      }
      return res;
    })
    .catch(() => null);
  if (cached) return cached;
  const netRes = await netPromise;
  if (netRes) return netRes;
  return new Response("Offline", { status: 503, statusText: "Offline" });
}

async function networkFirstApi(req) {
  const cache = await caches.open(API_CACHE);
  try {
    const res = await fetch(req);
    if (res && res.ok) {
      cache.put(req, res.clone()).catch(() => {});
    }
    return res;
  } catch {
    const cached = await cache.match(req);
    if (cached) return cached;
    return new Response(JSON.stringify({ error: "Sem conexão com o servidor." }), {
      status: 503,
      headers: { "Content-Type": "application/json" },
    });
  }
}

self.addEventListener("fetch", (event) => {
  const req = event.request;
  if (req.method !== "GET") return;

  let url;
  try {
    url = new URL(req.url);
  } catch {
    return;
  }
  if (url.origin !== self.location.origin) return;

  const pathname = url.pathname;

  // 1. Admin / Auth / Version / Mutating endpoints: strictly network-only
  if (isNeverCachePath(pathname)) return;

  // 2. Versioned mosaic tiles: cache-first with bounded LRU
  if (pathname.startsWith("/mosaic_tiles/sky_mosaic_files/")) {
    if (url.searchParams.has("v")) {
      event.respondWith(cacheFirstTile(req));
    }
    return;
  }

  // 3. Catalog endpoints: cacheable (stale-while-revalidate)
  if (pathname.startsWith("/api/catalog/")) {
    event.respondWith(staleWhileRevalidate(req, CATALOG_CACHE));
    return;
  }

  // 4. Other public read-only /api/* endpoints: network-first with offline fallback
  if (pathname.startsWith("/api/")) {
    event.respondWith(networkFirstApi(req));
    return;
  }

  // 5. Captures images / FITS / HiPS: let browser handle directly (can be large)
  if (pathname.startsWith("/captures/") || pathname.startsWith("/hips/")) {
    return;
  }

  // 6. App shell (HTML, CSS, JS, SVG, manifest)
  if (
    pathname === "/" ||
    pathname === "/index.html" ||
    pathname === "/manifest.webmanifest" ||
    pathname === "/icon.svg" ||
    pathname.startsWith("/css/") ||
    pathname.startsWith("/js/") ||
    pathname.startsWith("/lib/")
  ) {
    event.respondWith(staleWhileRevalidate(req, SHELL_CACHE));
  }
});
