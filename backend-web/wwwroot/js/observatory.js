(() => {
  const MOSAIC_W = 16384;
  const MOSAIC_H = 8192;
  const SUPPORTED_IMG_RE = /\.(tiff?|png|jpe?g|webp)$/i;
  const VIEW_PREFS_COOKIE = "astro_view_prefs";
  const COOKIE_MAX_AGE_SEC = 60 * 60 * 24 * 365;

  const DEFAULT_VIEW_PREFS = {
    viewMode: "2d",
    sphereSubMode: "globe",
    nightMode: false,
    filters2d: { grid: true, constellations: true, dso: true, footprints: false },
    filtersSphere: { grid: true, constellations: true, dso: true, footprints: false },
    filtersTimelapse: { grid: true, constellations: true, dso: true, footprints: false },
  };

  function readCookie(name) {
    const prefix = `${name}=`;
    const parts = document.cookie ? document.cookie.split(";") : [];
    for (let part of parts) {
      part = part.trim();
      if (part.startsWith(prefix)) {
        try {
          return decodeURIComponent(part.slice(prefix.length));
        } catch {
          return null;
        }
      }
    }
    return null;
  }

  function writeCookie(name, value, maxAgeSec = COOKIE_MAX_AGE_SEC) {
    document.cookie = `${name}=${encodeURIComponent(value)}; Max-Age=${maxAgeSec}; Path=/; SameSite=Lax`;
  }

  function cloneDefaultViewPrefs() {
    return {
      viewMode: DEFAULT_VIEW_PREFS.viewMode,
      sphereSubMode: DEFAULT_VIEW_PREFS.sphereSubMode,
      nightMode: DEFAULT_VIEW_PREFS.nightMode,
      filters2d: { ...DEFAULT_VIEW_PREFS.filters2d },
      filtersSphere: { ...DEFAULT_VIEW_PREFS.filtersSphere },
      filtersTimelapse: { ...DEFAULT_VIEW_PREFS.filtersTimelapse },
    };
  }

  function sanitizeFilterPrefs(raw, fallback) {
    const src = raw && typeof raw === "object" ? raw : {};
    return {
      grid: typeof src.grid === "boolean" ? src.grid : fallback.grid,
      constellations: typeof src.constellations === "boolean" ? src.constellations : fallback.constellations,
      dso: typeof src.dso === "boolean" ? src.dso : fallback.dso,
      footprints: typeof src.footprints === "boolean" ? src.footprints : fallback.footprints,
    };
  }

  function loadViewPrefs() {
    const defaults = cloneDefaultViewPrefs();
    const rawStr = readCookie(VIEW_PREFS_COOKIE);
    if (!rawStr) return defaults;
    try {
      const parsed = JSON.parse(rawStr);
      if (!parsed || typeof parsed !== "object") return defaults;
      const rawMode = parsed.viewMode;
      const validMode = rawMode === "sphere" || rawMode === "timelapse" ? rawMode : "2d";
      return {
        viewMode: validMode,
        sphereSubMode: parsed.sphereSubMode === "dome" ? "dome" : "globe",
        nightMode: typeof parsed.nightMode === "boolean" ? parsed.nightMode : defaults.nightMode,
        filters2d: sanitizeFilterPrefs(parsed.filters2d, defaults.filters2d),
        filtersSphere: sanitizeFilterPrefs(parsed.filtersSphere, defaults.filtersSphere),
        filtersTimelapse: sanitizeFilterPrefs(parsed.filtersTimelapse, defaults.filtersTimelapse),
      };
    } catch {
      return defaults;
    }
  }

  function saveViewPrefs() {
    try {
      writeCookie(VIEW_PREFS_COOKIE, JSON.stringify(state.viewPrefs));
    } catch {}
  }

  const PAGE_TO_HASH = {
    sky: "#/mapa",
    captures: "#/capturas",
    stats: "#/estatisticas",
    system: "#/sistema",
  };

  const state = {
    auth: {
      setupRequired: false,
      isAdmin: false,
      loaded: false,
    },
    currentPage: "sky", // "sky" | "captures" | "stats" | "system"
    captures: [],
    prevCapturesById: new Map(),
    footprints: [],
    activeChunks: null,
    catalog: { constellations: [], objects: [] },
    catalogLoadedFromEndpoint: false,
    lastStats: null,
    pendingOverlapsCount: 0,
    duplicateRemovableCount: 0,
    selectedCaptureId: null,
    selectedCaptureIds: new Set(),
    hoveredCaptureId: null,
    hoveredMapCaptureIds: new Set(),
    footprintPicker: {
      open: false,
      ra: 0,
      dec: 0,
      candidateIds: [],
      multiSelectMode: false,
    },
    lastCompletedCount: -1,
    lastMosaicVersion: null,
    capturesVersion: null,
    viewPrefs: loadViewPrefs(),
    nightMode: false,
    viewMode: "2d", // "2d" | "sphere" | "timelapse"
    osdNeedsReload: false,
    osdReloadToken: null,
    dziMeta: null,
    batchItems: [], // { key, imageFile, telemetryFile, status, detail, errorMsg }
    batchUploading: false,
    trackedReprocessJobId: null,
    lastNotifiedReprocessJobId: 0,
    reprocessRequested: false,
    reprocessActionLabel: "Reprocessamento",
    deletingCaptureIds: new Set(),
  };

  // --- Modular Event Bus & Custom Overlay Renderers ---
  const eventListeners = new Map();
  function onEvent(name, fn) {
    if (!eventListeners.has(name)) eventListeners.set(name, new Set());
    eventListeners.get(name).add(fn);
    return () => offEvent(name, fn);
  }
  function offEvent(name, fn) {
    eventListeners.get(name)?.delete(fn);
  }
  function emitEvent(name, payload) {
    const set = eventListeners.get(name);
    if (!set) return;
    for (const fn of Array.from(set)) {
      try {
        fn(payload);
      } catch (err) {
        console.error(`[StellarApp] Event '${name}' handler error:`, err);
      }
    }
  }

  const customOverlays = new Map(); // id -> { fn, layer, zIndex }
  const customOverlayFlags = new Map(); // id -> { get, set }
  function registerOverlayRenderer(id, fn, opts = {}) {
    customOverlays.set(id, {
      id,
      fn,
      layer: opts.layer === "under" ? "under" : "over",
      zIndex: Number(opts.zIndex ?? 0),
    });
    redrawActiveOverlays();
    return () => {
      customOverlays.delete(id);
      redrawActiveOverlays();
    };
  }
  function registerOverlayFlag(id, getter, setter) {
    customOverlayFlags.set(id, { get: getter, set: setter });
  }
  function runCustomOverlays(ctxObj, proj, layer) {
    if (!customOverlays.size) return;
    const list = Array.from(customOverlays.values())
      .filter((o) => o.layer === layer)
      .sort((a, b) => a.zIndex - b.zIndex);
    for (const ov of list) {
      try {
        ctxObj.save();
        ov.fn(ctxObj, proj, state);
      } catch (err) {
        console.error(`[StellarApp] Overlay '${ov.id}' error:`, err);
      } finally {
        ctxObj.restore();
      }
    }
  }

  // --- Coordinate conversions matching mosaic_builder.py ---
  function pixelToRaDec(px, py) {
    const ra = (((360.0 * (1.0 - (px + 0.5) / MOSAIC_W)) % 360.0) + 360.0) % 360.0;
    const dec = 90.0 - 180.0 * ((py + 0.5) / MOSAIC_H);
    return { ra, dec };
  }

  function raDecToPixel(raDeg, decDeg) {
    const raNorm = ((raDeg % 360.0) + 360.0) % 360.0;
    const px = ((360.0 - raNorm) / 360.0) * MOSAIC_W - 0.5;
    const py = ((90.0 - decDeg) / 180.0) * MOSAIC_H - 0.5;
    return { x: px, y: py };
  }

  function formatRaHms(raDeg) {
    const totalHours = (((raDeg % 360) + 360) % 360) / 15.0;
    const h = Math.floor(totalHours);
    const mFloat = (totalHours - h) * 60.0;
    const m = Math.floor(mFloat);
    const s = (mFloat - m) * 60.0;
    return `${String(h).padStart(2, "0")}h ${String(m).padStart(2, "0")}m ${s.toFixed(1).padStart(4, "0")}s`;
  }

  function formatDecDms(decDeg) {
    const sign = decDeg >= 0 ? "+" : "-";
    const abs = Math.abs(decDeg);
    const d = Math.floor(abs);
    const mFloat = (abs - d) * 60.0;
    const m = Math.floor(mFloat);
    const s = Math.floor((mFloat - m) * 60.0);
    return `${sign}${String(d).padStart(2, "0")}° ${String(m).padStart(2, "0")}' ${String(s).padStart(2, "0")}"`;
  }

  function formatDuration(sec) {
    const val = Number(sec);
    if (!Number.isFinite(val) || val <= 0) return "0s";
    if (val < 1) {
      if (val < 0.01) return `${(val * 1000).toFixed(1).replace(/\.0$/, "")}ms`;
      return `${val.toFixed(2).replace(/\.?0+$/, "")}s`;
    }
    if (val < 60) {
      const rounded = Math.round(val);
      return Math.abs(val - rounded) < 0.05 ? `${rounded}s` : `${val.toFixed(1)}s`;
    }
    const s = Math.round(val);
    const hrs = Math.floor(s / 3600);
    const mins = Math.floor((s % 3600) / 60);
    const remSec = s % 60;
    if (hrs > 0) return mins > 0 ? `${hrs}h ${mins}m` : `${hrs}h`;
    return remSec > 0 ? `${mins}m ${remSec}s` : `${mins}m`;
  }

  function formatBytes(bytes) {
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(0)} KB`;
    return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
  }

  function escapeHtml(str) {
    return String(str ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  // --- Initialize OpenSeadragon ---
  const viewer = OpenSeadragon({
    id: "osdViewer",
    tileSources: null,
    showNavigator: true,
    navigatorPosition: "TOP_RIGHT",
    animationTime: window.SkyUtil?.prefersReducedMotion?.() ? 0 : 0.45,
    blendTime: 0.08,
    minZoomImageRatio: 0.8,
    maxZoomPixelRatio: 3,
    visibilityRatio: 0.4,
    constrainDuringPan: false,
    showNavigationControl: false,
    crossOriginPolicy: "Anonymous",
  });

  async function ensureDziMetadata(forceRefresh = false) {
    if (state.dziMeta && !forceRefresh) return state.dziMeta;
    const defaults = {
      width: MOSAIC_W,
      height: MOSAIC_H,
      tileSize: 256,
      tileOverlap: 0,
      format: "jpg",
      maxLevel: Math.ceil(Math.log2(Math.max(MOSAIC_W, MOSAIC_H))),
    };
    try {
      const res = await fetch(`/mosaic_tiles/sky_mosaic.dzi?_=${Date.now()}`, { cache: "no-store" });
      if (!res.ok) return state.dziMeta || defaults;
      const txt = await res.text();
      const tileSize = Number(txt.match(/TileSize="(\d+)"/i)?.[1]) || defaults.tileSize;
      const tileOverlap = Number(txt.match(/Overlap="(\d+)"/i)?.[1] ?? defaults.tileOverlap);
      const format = (txt.match(/Format="([a-z0-9]+)"/i)?.[1] || defaults.format).toLowerCase();
      const width = Number(txt.match(/Width="(\d+)"/i)?.[1]) || defaults.width;
      const height = Number(txt.match(/Height="(\d+)"/i)?.[1]) || defaults.height;
      const maxLevel = Math.ceil(Math.log2(Math.max(width, height)));
      state.dziMeta = { width, height, tileSize, tileOverlap, format, maxLevel };
      return state.dziMeta;
    } catch {
      return state.dziMeta || defaults;
    }
  }

  function makeVersionedTileSource(meta, versionToken) {
    const vQuery = versionToken != null && String(versionToken) !== "" ? `?v=${encodeURIComponent(String(versionToken))}` : "";
    const fmt = meta.format || "jpg";
    return {
      width: meta.width,
      height: meta.height,
      tileSize: meta.tileSize,
      tileOverlap: meta.tileOverlap,
      minLevel: 0,
      maxLevel: meta.maxLevel,
      getTileUrl(level, x, y) {
        return `/mosaic_tiles/sky_mosaic_files/${level}/${x}_${y}.${fmt}${vQuery}`;
      },
    };
  }

  let osdOpenSeq = 0;
  async function openVersionedMosaic(cacheToken, forceMeta = false, preserveView = null) {
    const seq = ++osdOpenSeq;
    const meta = await ensureDziMetadata(forceMeta);
    if (seq !== osdOpenSeq) return;
    if (preserveView && preserveView.center && preserveView.zoom) {
      viewer.addOnceHandler("open", () => {
        viewer.viewport.zoomTo(preserveView.zoom, null, true);
        viewer.viewport.panTo(preserveView.center, true);
      });
    }
    viewer.open(makeVersionedTileSource(meta, cacheToken));
  }

  function reloadMosaicPreservingView(versionOverride = null, force = false) {
    const ver = versionOverride != null ? versionOverride : (state.lastMosaicVersion ?? 0);
    const cacheToken = force ? `${ver}_${Date.now()}` : String(ver);
    if (sphereViewer) {
      sphereViewer.invalidateTiles(ver, force);
    }
    if (state.viewMode !== "2d") {
      state.osdNeedsReload = true;
      state.osdReloadToken = cacheToken;
      return;
    }
    state.osdNeedsReload = false;
    state.osdReloadToken = null;
    const hadItem = viewer.world.getItemCount() > 0;
    const prevCenter = hadItem && viewer.viewport ? viewer.viewport.getCenter(true) : null;
    const prevZoom = hadItem && viewer.viewport ? viewer.viewport.getZoom(true) : null;
    openVersionedMosaic(cacheToken, force, hadItem ? { center: prevCenter, zoom: prevZoom } : null);
  }

  // --- Core DOM references ---
  const osdEl = document.getElementById("osdViewer");
  const canvas = document.getElementById("skyOverlayCanvas");
  const ctx = canvas.getContext("2d");
  const sphereContainer = document.getElementById("sphereContainer");
  const timelapseContainer = document.getElementById("timelapseContainer");
  const hudModeLabel = document.getElementById("hudModeLabel");
  const btnMode2D = document.getElementById("btnMode2D");
  const btnModeSphere = document.getElementById("btnModeSphere");
  const btnModeTimelapse = document.getElementById("btnModeTimelapse");
  const btnSphereGlobe = document.getElementById("btnSphereGlobe");
  const btnSphereDome = document.getElementById("btnSphereDome");
  const overlapCountBadge = document.getElementById("overlapCountBadge");

  const pageSky = document.getElementById("pageSky");
  const pageCaptures = document.getElementById("pageCaptures");
  const pageStats = document.getElementById("pageStats");
  const pageSystem = document.getElementById("pageSystem");
  const navTabSky = document.getElementById("navTabSky");
  const navTabCaptures = document.getElementById("navTabCaptures");
  const navTabStats = document.getElementById("navTabStats");
  const navTabSystem = document.getElementById("navTabSystem");
  const navCapturesCount = document.getElementById("navCapturesCount");
  const navSystemDot = document.getElementById("navSystemDot");
  const topSkySummary = document.getElementById("topSkySummary");
  const setupBannerPill = document.getElementById("setupBannerPill");
  const btnAuthAction = document.getElementById("btnAuthAction");

  // Sky HUD collapse toggle (for narrow screens)
  const skyHudTopLeft = document.getElementById("skyHudTopLeft");
  const btnToggleSkyHud = document.getElementById("btnToggleSkyHud");
  if (skyHudTopLeft && btnToggleSkyHud) {
    btnToggleSkyHud.addEventListener("click", () => {
      const collapsed = skyHudTopLeft.classList.toggle("collapsed");
      btnToggleSkyHud.setAttribute("aria-expanded", collapsed ? "false" : "true");
    });
  }

  // Hardware UI refs (inside #pageSystem)
  const hwBackendBadge = document.getElementById("hwBackendBadge");
  const hwDeviceName = document.getElementById("hwDeviceName");
  const hwOpsMeta = document.getElementById("hwOpsMeta");
  const hwExtraMeta = document.getElementById("hwExtraMeta");
  const hwFallbackNote = document.getElementById("hwFallbackNote");
  const hwModeButtons = Array.from(document.querySelectorAll(".hw-mode-btn"));
  let hwSwitching = false;

  function renderHardwareStatus(hw, engineOnline) {
    if (!hwBackendBadge || !hwDeviceName) return;
    if (engineOnline === false || !hw) {
      hwBackendBadge.textContent = engineOnline === false ? "Offline" : "Indisponível";
      hwBackendBadge.className = "hw-badge hw-badge-err";
      hwDeviceName.textContent = engineOnline === false ? "Motor Python offline" : "Aguardando diagnóstico";
      hwDeviceName.title = "";
      if (hwOpsMeta) hwOpsMeta.textContent = "";
      if (hwExtraMeta) hwExtraMeta.textContent = "";
      if (hwFallbackNote) hwFallbackNote.classList.add("hidden");
      return;
    }

    const reqMode = String(hw.requestedMode || "auto").toLowerCase();
    for (const btn of hwModeButtons) {
      btn.classList.toggle("active", btn.dataset.hwMode === reqMode);
      btn.disabled = hwSwitching;
    }

    if (hw.usingGpu) {
      hwBackendBadge.textContent = "GPU OpenCL";
      hwBackendBadge.className = "hw-badge hw-badge-gpu";
      const parts = [hw.deviceName || "GPU OpenCL"];
      if (hw.computeUnits > 0) parts.push(`${hw.computeUnits} CUs`);
      if (hw.globalMemMb > 0) parts.push(`${hw.globalMemMb} MB`);
      if (hw.hardwareProfile === "integrated_legacy") parts.push("iGPU legado");
      const text = parts.join(" • ");
      hwDeviceName.textContent = text;
      const tipParts = [text];
      if (hw.openclVersion) tipParts.push(hw.openclVersion);
      if (hw.tuningSummary) tipParts.push(hw.tuningSummary);
      hwDeviceName.title = tipParts.join(" — ");
    } else if (hw.fallbackActive) {
      hwBackendBadge.textContent = "CPU (Fallback)";
      hwBackendBadge.className = "hw-badge hw-badge-warn";
      hwDeviceName.textContent = hw.deviceName || "CPU";
      hwDeviceName.title = hw.tuningSummary ? `${hw.deviceName || "CPU"} — ${hw.tuningSummary}` : (hw.deviceName || "CPU");
    } else {
      hwBackendBadge.textContent = "CPU";
      hwBackendBadge.className = "hw-badge hw-badge-cpu";
      const suffix = hw.gpuAvailable ? " • GPU disponível" : "";
      const text = `${hw.deviceName || "CPU"}${suffix}`;
      hwDeviceName.textContent = text;
      hwDeviceName.title = hw.tuningSummary ? `${text} — ${hw.tuningSummary}` : text;
    }

    if (hwOpsMeta) {
      const gOps = Number(hw.gpuOpsCount || 0);
      const fOps = Number(hw.cpuFallbackOpsCount || 0);
      if (gOps > 0 && fOps > 0) {
        hwOpsMeta.textContent = `${gOps} GPU • ${fOps} fallback`;
      } else if (gOps > 0) {
        hwOpsMeta.textContent = `${gOps} ops GPU`;
      } else if (fOps > 0) {
        hwOpsMeta.textContent = `${fOps} fallback CPU`;
      } else {
        hwOpsMeta.textContent = hw.usingGpu ? "Pronto (GPU)" : "Pronto (CPU)";
      }
    }

    if (hwExtraMeta) {
      const extra = [];
      if (hw.deviceVendor) extra.push(hw.deviceVendor);
      if (hw.openclVersion) extra.push(hw.openclVersion);
      if (hw.computeUnits > 0) extra.push(`${hw.computeUnits} CUs`);
      if (hw.globalMemMb > 0) extra.push(`VRAM ${hw.globalMemMb} MB`);
      if (hw.cpuThreads > 0) extra.push(`${hw.cpuThreads} threads CPU`);
      if (hw.tuningSummary) extra.push(hw.tuningSummary);
      hwExtraMeta.textContent = extra.join(" • ");
    }

    if (hwFallbackNote) {
      if ((hw.fallbackActive || (hw.cpuFallbackOpsCount || 0) > 0) && hw.fallbackReason) {
        hwFallbackNote.textContent = `Fallback automático para CPU: ${hw.fallbackReason}`;
        hwFallbackNote.classList.remove("hidden");
      } else {
        hwFallbackNote.textContent = "";
        hwFallbackNote.classList.add("hidden");
      }
    }
  }

  for (const btn of hwModeButtons) {
    btn.addEventListener("click", async () => {
      if (!state.auth.isAdmin) return;
      const mode = btn.dataset.hwMode;
      if (!mode || hwSwitching) return;
      hwSwitching = true;
      for (const b of hwModeButtons) b.disabled = true;
      try {
        const res = await fetch("/api/hardware/mode", {
          method: "PUT",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ mode }),
        });
        if (res.status === 401) {
          await fetchAuthStatus();
          return;
        }
        if (res.ok) {
          const hw = await res.json();
          hwSwitching = false;
          renderHardwareStatus(hw, true);
          return;
        }
      } catch (err) {
        console.error("Failed to switch hardware mode:", err);
      } finally {
        hwSwitching = false;
        for (const b of hwModeButtons) b.disabled = false;
      }
    });
  }

  function updateCursorHud(sky) {
    if (sky && sky.dec >= -90 && sky.dec <= 90) {
      document.getElementById("hudRa").textContent = formatRaHms(sky.ra);
      document.getElementById("hudDec").textContent = formatDecDms(sky.dec);
      document.getElementById("hudDeg").textContent = `${sky.ra.toFixed(3)}°, ${sky.dec.toFixed(3)}°`;
    } else {
      document.getElementById("hudRa").textContent = "--h --m --.-s";
      document.getElementById("hudDec").textContent = "+--° --' --\"";
      document.getElementById("hudDeg").textContent = "---.---°, --.---°";
    }
  }

  function findNearestCatalogObject(ra, dec) {
    let nearestObj = null;
    let bestSep = 4.0;
    for (const obj of state.catalog?.objects || []) {
      const dra = ((((obj.ra - ra) + 540) % 360) - 180) * Math.cos((dec * Math.PI) / 180);
      const d = Math.hypot(dra, obj.dec - dec);
      if (d < bestSep) {
        bestSep = d;
        nearestObj = obj;
      }
    }
    return nearestObj;
  }

  function showInspectPopup(ra, dec, customTargetLabel = null) {
    const popup = document.getElementById("inspectPopup");
    if (!popup) return;
    popup.classList.remove("inspect-popup-footprints");
    const nearestObj = findNearestCatalogObject(ra, dec);

    popup.innerHTML =
      `<div class="inspect-popup-header">` +
        `<strong>Coordenada Celeste (J2000)</strong>` +
        `<button type="button" id="btnCloseInspectPopup" class="inspect-popup-close" title="Fechar inspeção">✕</button>` +
      `</div>` +
      (customTargetLabel ? `<div style="margin-bottom:4px;color:var(--accent);font-weight:600;">${escapeHtml(customTargetLabel)}</div>` : "") +
      `<div>RA: ${formatRaHms(ra)} (${ra.toFixed(3)}°)</div>` +
      `<div>Dec: ${formatDecDms(dec)} (${dec.toFixed(3)}°)</div>` +
      (nearestObj
        ? `<div style="margin-top:6px;"><strong>Objeto Próximo:</strong> ${escapeHtml(nearestObj.id)} — ${escapeHtml(nearestObj.name)} (Mag ${nearestObj.mag})</div>`
        : "");

    const closeBtn = document.getElementById("btnCloseInspectPopup");
    if (closeBtn) {
      closeBtn.addEventListener("click", () => popup.classList.add("hidden"));
    }
    popup.classList.remove("hidden");
  }

  const DEG2RAD = Math.PI / 180.0;

  function raDecToVec(raDeg, decDeg) {
    const r = raDeg * DEG2RAD;
    const d = decDeg * DEG2RAD;
    const cd = Math.cos(d);
    return [cd * Math.cos(r), cd * Math.sin(r), Math.sin(d)];
  }

  function prepareFootprints(rawFootprints) {
    if (!Array.isArray(rawFootprints)) return [];
    return rawFootprints.map((fp) => {
      let poly = [];
      try {
        poly = JSON.parse(fp.footprintJson || "[]");
      } catch {
        poly = [];
      }
      if (!Array.isArray(poly) || poly.length < 3) {
        return { ...fp, _poly: [], _unitVerts: null, _centerVec: null, _minCos: -1 };
      }
      const unitVerts = poly.map(([ra, dec]) => raDecToVec(ra, dec));
      let sx = 0;
      let sy = 0;
      let sz = 0;
      for (const v of unitVerts) {
        sx += v[0];
        sy += v[1];
        sz += v[2];
      }
      const norm = Math.hypot(sx, sy, sz) || 1.0;
      const centerVec = [sx / norm, sy / norm, sz / norm];
      let minCos = 1.0;
      for (const v of unitVerts) {
        const dot = v[0] * centerVec[0] + v[1] * centerVec[1] + v[2] * centerVec[2];
        if (dot < minCos) minCos = dot;
      }
      return {
        ...fp,
        _poly: poly,
        _unitVerts: unitVerts,
        _centerVec: centerVec,
        _minCos: minCos - 0.02,
      };
    });
  }

  function pointInPolygon2D(px, py, pts) {
    let inside = false;
    for (let i = 0, j = pts.length - 1; i < pts.length; j = i++) {
      const xi = pts[i][0];
      const yi = pts[i][1];
      const xj = pts[j][0];
      const yj = pts[j][1];
      const intersect = (yi > py) !== (yj > py) && px < ((xj - xi) * (py - yi)) / (yj - yi + 1e-18) + xi;
      if (intersect) inside = !inside;
    }
    return inside;
  }

  function hitTestFootprints(raDeg, decDeg) {
    const chkFoot = document.getElementById("chkFootprints");
    if (!chkFoot || !chkFoot.checked || !state.footprints.length) return [];
    if (!Number.isFinite(raDeg) || !Number.isFinite(decDeg)) return [];

    const ra0 = raDeg * DEG2RAD;
    const dec0 = decDeg * DEG2RAD;
    const sinR0 = Math.sin(ra0);
    const cosR0 = Math.cos(ra0);
    const sinD0 = Math.sin(dec0);
    const cosD0 = Math.cos(dec0);

    const pVec = [cosD0 * cosR0, cosD0 * sinR0, sinD0];
    // Local tangent basis at (ra0, dec0): east = [-sinR0, cosR0, 0], north = [-sinD0*cosR0, -sinD0*sinR0, cosD0]
    const eastX = -sinR0;
    const eastY = cosR0;
    const northX = -sinD0 * cosR0;
    const northY = -sinD0 * sinR0;
    const northZ = cosD0;

    const hits = [];
    for (const fp of state.footprints) {
      const verts = fp._unitVerts;
      const cVec = fp._centerVec;
      if (!verts || verts.length < 3 || !cVec) continue;

      const cDot = pVec[0] * cVec[0] + pVec[1] * cVec[1] + pVec[2] * cVec[2];
      if (cDot < fp._minCos) continue;

      const proj = [];
      let valid = true;
      for (let i = 0; i < verts.length; i++) {
        const v = verts[i];
        const dot = v[0] * pVec[0] + v[1] * pVec[1] + v[2] * pVec[2];
        if (dot <= 0.05) {
          valid = false;
          break;
        }
        const x = (v[0] * eastX + v[1] * eastY) / dot;
        const y = (v[0] * northX + v[1] * northY + v[2] * northZ) / dot;
        proj.push([x, y]);
      }
      if (!valid) continue;
      if (pointInPolygon2D(0, 0, proj)) {
        hits.push(fp);
      }
    }

    hits.sort((a, b) => {
      const loA = a.layerOrder ?? 0;
      const loB = b.layerOrder ?? 0;
      if (loB !== loA) return loB - loA;
      return String(b.timestampUtc || "").localeCompare(String(a.timestampUtc || ""));
    });
    return hits;
  }

  function setsEqual(a, b) {
    if (a.size !== b.size) return false;
    for (const item of a) {
      if (!b.has(item)) return false;
    }
    return true;
  }

  function updateFootprintHover(sky) {
    const chkFoot = document.getElementById("chkFootprints");
    const footprintsOn = Boolean(chkFoot && chkFoot.checked);
    const hits = footprintsOn && sky && sky.dec >= -90 && sky.dec <= 90
      ? hitTestFootprints(sky.ra, sky.dec)
      : [];
    const nextSet = new Set(hits.map((h) => h.captureId));
    const hasHits = nextSet.size > 0;

    if (state.viewMode === "2d") {
      osdEl.style.cursor = hasHits ? "pointer" : "";
    } else if (state.viewMode === "sphere" && sphereViewer) {
      sphereViewer.setHoverPointer(hasHits);
    } else if (state.viewMode === "timelapse" && timelapseViewer) {
      timelapseViewer.setHoverPointer(hasHits);
    }

    if (!setsEqual(state.hoveredMapCaptureIds, nextSet)) {
      state.hoveredMapCaptureIds = nextSet;
      redrawActiveOverlays();
    }
  }

  function closeFootprintPicker(clearSelection = false) {
    const wasOpen = state.footprintPicker.open;
    state.footprintPicker.open = false;
    state.footprintPicker.multiSelectMode = false;
    state.footprintPicker.candidateIds = [];
    state.hoveredCaptureId = null;
    if (clearSelection) {
      state.selectedCaptureIds.clear();
      state.selectedCaptureId = null;
      syncCapturesPage();
    }
    const popup = document.getElementById("inspectPopup");
    if (popup && wasOpen) {
      popup.classList.add("hidden");
      popup.classList.remove("inspect-popup-footprints");
    }
    redrawActiveOverlays();
  }

  function getCaptureDisplayInfo(captureId) {
    const cap = state.captures.find((c) => c.captureId === captureId) || null;
    const fp = state.footprints.find((f) => f.captureId === captureId) || null;
    const src = cap || fp || { captureId };
    const name =
      src.imageFileName && !/^input\./i.test(src.imageFileName)
        ? src.imageFileName
        : `Captura ${String(captureId).slice(0, 8)}`;
    const previewFile = src.previewFileName || "preview_stretched.jpg";
    const thumbUrl = `/captures/${encodeURIComponent(captureId)}/${encodeURIComponent(previewFile)}`;
    return { cap, fp, src, name, thumbUrl };
  }

  function getLayerRankMap() {
    const completed = (state.captures || [])
      .filter((c) => c.status === "COMPLETED")
      .sort((a, b) => {
        const loA = a.layerOrder ?? 0;
        const loB = b.layerOrder ?? 0;
        if (loB !== loA) return loB - loA;
        return String(b.createdUtc || "").localeCompare(String(a.createdUtc || ""));
      });
    const rankMap = new Map();
    completed.forEach((c, idx) => rankMap.set(c.captureId, idx + 1));
    return rankMap;
  }

  function renderFootprintInspectPopup() {
    const popup = document.getElementById("inspectPopup");
    if (!popup) return;
    const picker = state.footprintPicker;
    if (!picker.open || !picker.candidateIds.length) {
      popup.classList.add("hidden");
      popup.classList.remove("inspect-popup-footprints");
      return;
    }

    popup.classList.add("inspect-popup-footprints");
    const rankMap = getLayerRankMap();
    const { ra, dec, candidateIds, multiSelectMode } = picker;
    const nearestObj = findNearestCatalogObject(ra, dec);
    const selCount = candidateIds.filter((id) => state.selectedCaptureIds.has(id)).length;

    const titleText = multiSelectMode
      ? `Seleção Manual (${selCount}/${candidateIds.length})`
      : candidateIds.length === 1
        ? "1 foto nesta região"
        : `${candidateIds.length} fotos sobrepostas`;

    let html = `
      <div class="inspect-popup-header">
        <strong>${escapeHtml(titleText)}</strong>
        <button type="button" id="btnCloseInspectPopup" class="inspect-popup-close" title="Fechar seleção">✕</button>
      </div>
      <div class="fp-pick-coords">
        <span>RA ${formatRaHms(ra)} • Dec ${formatDecDms(dec)}</span>
        ${nearestObj ? `<span class="fp-pick-dso"> • ${escapeHtml(nearestObj.id)}</span>` : ""}
      </div>
      <div class="fp-pick-toolbar">
        ${candidateIds.length > 1
          ? `<button type="button" id="btnFpSelectAll" class="btn-mini">Todas</button>
             <button type="button" id="btnFpSelectNone" class="btn-mini">Nenhuma</button>`
          : ""}
        <button type="button" id="btnFpToggleMulti" class="btn-mini fp-pick-mode-btn${multiSelectMode ? " active" : ""}" title="Permite clicar em outras fotos no mapa para somar à seleção (ou segure Shift/Ctrl ao clicar)">
          ${multiSelectMode ? "✓ Somando cliques" : "+ Somar cliques"}
        </button>
      </div>
      <div class="fp-pick-list">
    `;

    for (const cid of candidateIds) {
      const { cap, src, name, thumbUrl } = getCaptureDisplayInfo(cid);
      const isSelected = state.selectedCaptureIds.has(cid);
      const isHidden = src.isVisible === false;
      const opPct = src.opacity != null ? Math.round(Number(src.opacity) * 100) : 100;
      const rank = rankMap.get(cid);
      const metaParts = [];
      if (state.auth.isAdmin && rank) metaParts.push(`Camada #${rank}`);
      if (src.solvedFovHorizontalDeg != null && src.solvedFovVerticalDeg != null) {
        metaParts.push(`${Number(src.solvedFovHorizontalDeg).toFixed(0)}°×${Number(src.solvedFovVerticalDeg).toFixed(0)}°`);
      }
      if (src.totalIntegrationSec != null && Number(src.totalIntegrationSec) > 0) {
        metaParts.push(formatDuration(src.totalIntegrationSec));
      }
      if (isHidden) {
        metaParts.push("Oculta");
      } else if (opPct < 100) {
        metaParts.push(`Opac ${opPct}%`);
      }

      html += `
        <div class="fp-pick-item${isSelected ? " is-selected" : ""}${isHidden ? " is-hidden-layer" : ""}" data-cid="${escapeHtml(cid)}">
          <input type="checkbox" class="fp-pick-chk" ${isSelected ? "checked" : ""} aria-label="Selecionar ${escapeHtml(name)}" />
          <img class="fp-pick-thumb" src="${thumbUrl}" alt="" loading="lazy" decoding="async" />
          <div class="fp-pick-info">
            <div class="fp-pick-name" title="${escapeHtml(name)}">${escapeHtml(name)}</div>
            <div class="fp-pick-meta">${escapeHtml(metaParts.join(" • ") || "Foto integrada")}</div>
          </div>
          <div class="fp-pick-row-actions">
            ${cap ? `<button type="button" class="btn-mini btn-fp-lightbox" title="Ver captura original">🔍</button>` : ""}
            ${state.auth.isAdmin && cap ? `<button type="button" class="btn-mini btn-fp-edit-one" title="Editar esta foto">⚙</button>` : ""}
            ${state.auth.isAdmin && cap ? `<button type="button" class="btn-mini cp-btn-danger btn-fp-delete-one" title="Excluir esta foto">🗑</button>` : ""}
          </div>
        </div>
      `;
    }

    html += `</div><div class="fp-pick-footer">`;
    if (state.auth.isAdmin) {
      const btnLabel = selCount <= 1 ? "⚙ Editar Foto" : `⚙ Editar Selecionadas (${selCount})`;
      html += `<button type="button" id="btnFpEditSelected" class="btn btn-primary fp-pick-edit-btn" ${selCount === 0 ? "disabled" : ""}>${btnLabel}</button>`;
    } else {
      html += `<span class="fp-pick-guest-note">Entre como Admin para editar ordem e transparência das fotos.</span>`;
    }
    html += `</div>`;

    popup.innerHTML = html;
    popup.classList.remove("hidden");

    const closeBtn = document.getElementById("btnCloseInspectPopup");
    if (closeBtn) {
      closeBtn.addEventListener("click", () => closeFootprintPicker(false));
    }

    const btnAll = document.getElementById("btnFpSelectAll");
    if (btnAll) {
      btnAll.addEventListener("click", () => {
        state.selectedCaptureIds = new Set(picker.candidateIds);
        state.selectedCaptureId = picker.candidateIds[0] || null;
        renderFootprintInspectPopup();
        syncCapturesPage();
        redrawActiveOverlays();
      });
    }

    const btnNone = document.getElementById("btnFpSelectNone");
    if (btnNone) {
      btnNone.addEventListener("click", () => {
        state.selectedCaptureIds.clear();
        state.selectedCaptureId = null;
        renderFootprintInspectPopup();
        syncCapturesPage();
        redrawActiveOverlays();
      });
    }

    const btnMulti = document.getElementById("btnFpToggleMulti");
    if (btnMulti) {
      btnMulti.addEventListener("click", () => {
        picker.multiSelectMode = !picker.multiSelectMode;
        renderFootprintInspectPopup();
      });
    }

    const btnEditSelected = document.getElementById("btnFpEditSelected");
    if (btnEditSelected) {
      btnEditSelected.addEventListener("click", () => {
        if (!state.auth.isAdmin || !photoConfig) return;
        const ids = picker.candidateIds.filter((id) => state.selectedCaptureIds.has(id));
        if (!ids.length) return;
        photoConfig.open({ captureIds: ids });
      });
    }

    popup.querySelectorAll(".fp-pick-item").forEach((rowEl) => {
      const cid = rowEl.dataset.cid;
      const chk = rowEl.querySelector(".fp-pick-chk");
      const updateRowToggle = () => {
        if (chk.checked) {
          state.selectedCaptureIds.add(cid);
        } else {
          state.selectedCaptureIds.delete(cid);
        }
        state.selectedCaptureId = state.selectedCaptureIds.values().next().value || null;
        rowEl.classList.toggle("is-selected", chk.checked);
        const curSel = picker.candidateIds.filter((id) => state.selectedCaptureIds.has(id)).length;
        if (btnEditSelected) {
          btnEditSelected.disabled = curSel === 0;
          btnEditSelected.textContent = curSel <= 1 ? "⚙ Editar Foto" : `⚙ Editar Selecionadas (${curSel})`;
        }
        const titleEl = popup.querySelector(".inspect-popup-header strong");
        if (titleEl && picker.multiSelectMode) {
          titleEl.textContent = `Seleção Manual (${curSel}/${picker.candidateIds.length})`;
        }
        syncCapturesPage();
        redrawActiveOverlays();
      };

      chk.addEventListener("change", updateRowToggle);
      rowEl.addEventListener("click", (e) => {
        if (e.target.closest("button") || e.target === chk) return;
        chk.checked = !chk.checked;
        updateRowToggle();
      });

      rowEl.addEventListener("mouseenter", () => {
        state.hoveredCaptureId = cid;
        redrawActiveOverlays();
      });
      rowEl.addEventListener("mouseleave", () => {
        if (state.hoveredCaptureId === cid) {
          state.hoveredCaptureId = null;
          redrawActiveOverlays();
        }
      });

      const lbBtn = rowEl.querySelector(".btn-fp-lightbox");
      if (lbBtn) {
        lbBtn.addEventListener("click", (e) => {
          e.stopPropagation();
          const { cap } = getCaptureDisplayInfo(cid);
          if (cap) openLightbox(cap);
        });
      }

      const editOneBtn = rowEl.querySelector(".btn-fp-edit-one");
      if (editOneBtn) {
        editOneBtn.addEventListener("click", (e) => {
          e.stopPropagation();
          if (state.auth.isAdmin && photoConfig) {
            photoConfig.open({ captureIds: [cid] });
          }
        });
      }

      const delOneBtn = rowEl.querySelector(".btn-fp-delete-one");
      if (delOneBtn) {
        let confirmTimer = null;
        delOneBtn.addEventListener("click", async (e) => {
          e.stopPropagation();
          const { cap } = getCaptureDisplayInfo(cid);
          if (!state.auth.isAdmin || !cap || state.deletingCaptureIds.has(cap.captureId)) return;
          if (!confirmTimer) {
            delOneBtn.classList.add("is-confirming");
            delOneBtn.textContent = "OK?";
            confirmTimer = window.setTimeout(() => {
              confirmTimer = null;
              if (document.body.contains(delOneBtn)) {
                delOneBtn.classList.remove("is-confirming");
                delOneBtn.textContent = "🗑";
              }
            }, 4500);
            return;
          }
          clearTimeout(confirmTimer);
          confirmTimer = null;
          delOneBtn.classList.remove("is-confirming");
          await deleteCapture(cap, delOneBtn);
        });
      }
    });
  }

  function handleSkyClick(ra, dec, modifiers = {}) {
    const chkFoot = document.getElementById("chkFootprints");
    const footprintsOn = Boolean(chkFoot && chkFoot.checked);
    if (!footprintsOn) {
      closeFootprintPicker(false);
      showInspectPopup(ra, dec);
      return false;
    }

    const hits = hitTestFootprints(ra, dec);
    const additive = Boolean(
      state.footprintPicker.multiSelectMode || modifiers.shiftKey || modifiers.ctrlKey
    );

    if (!hits.length) {
      if (additive && state.footprintPicker.open) {
        return true;
      }
      state.footprintPicker.open = false;
      state.footprintPicker.multiSelectMode = false;
      state.footprintPicker.candidateIds = [];
      state.hoveredCaptureId = null;
      state.selectedCaptureIds.clear();
      state.selectedCaptureId = null;
      syncCapturesPage();
      redrawActiveOverlays();
      showInspectPopup(ra, dec);
      return false;
    }

    const hitIds = hits.map((h) => h.captureId);
    if (additive && state.footprintPicker.open) {
      const existingSet = new Set(state.footprintPicker.candidateIds);
      for (const id of hitIds) {
        if (!existingSet.has(id)) {
          state.footprintPicker.candidateIds.push(id);
          existingSet.add(id);
        }
      }
      const allAlreadySelected = hitIds.every((id) => state.selectedCaptureIds.has(id));
      if (allAlreadySelected) {
        for (const id of hitIds) state.selectedCaptureIds.delete(id);
      } else {
        for (const id of hitIds) state.selectedCaptureIds.add(id);
      }
    } else {
      state.footprintPicker.candidateIds = hitIds;
      state.selectedCaptureIds = new Set(hitIds);
    }

    state.footprintPicker.open = true;
    state.footprintPicker.ra = ra;
    state.footprintPicker.dec = dec;
    state.selectedCaptureId = state.selectedCaptureIds.values().next().value || null;
    renderFootprintInspectPopup();
    syncCapturesPage();
    redrawActiveOverlays();
    return true;
  }

  function updateModeHudText() {
    if (state.viewMode === "sphere" && sphereViewer) {
      const vs = sphereViewer.getViewState();
      const subLbl = vs.subMode === "dome" ? "Cúpula" : "Globo 3D";
      hudModeLabel.textContent = `Esférico (${subLbl}) • FOV ${vs.skyFovDeg.toFixed(0)}°`;
    } else if (state.viewMode === "timelapse" && timelapseViewer) {
      const vs = timelapseViewer.getViewState();
      const ps = timelapseViewer.getPlaybackState();
      const stepTxt = ps.count > 0 ? `${ps.activeIndex + 1}/${ps.count}` : "0";
      hudModeLabel.textContent = `Timelapse (${stepTxt}) • FOV ${vs.skyFovDeg.toFixed(0)}°`;
    } else {
      hudModeLabel.textContent = "2D Equiretangular";
    }
  }

  function buildOverlayDataPayload() {
    return {
      showGrid: document.getElementById("chkGrid").checked,
      showConst: document.getElementById("chkConstellations").checked,
      showDso: document.getElementById("chkDso").checked,
      showFoot: document.getElementById("chkFootprints").checked,
      catalog: state.catalog,
      footprints: state.footprints,
      selectedCaptureId: state.selectedCaptureId,
      selectedCaptureIds: state.selectedCaptureIds,
      candidateCaptureIds: state.footprintPicker.open ? new Set(state.footprintPicker.candidateIds) : null,
      hoveredCaptureId: state.hoveredCaptureId,
      hoveredMapCaptureIds: state.hoveredMapCaptureIds,
    };
  }

  // --- Initialize Spherical WebGL Sky Viewer ---
  const sphereViewer = window.SphericalSkyViewer
    ? new window.SphericalSkyViewer({
        containerEl: sphereContainer,
        glCanvasEl: document.getElementById("sphereGlCanvas"),
        overlayCanvasEl: document.getElementById("sphereOverlayCanvas"),
        getOverlayData: buildOverlayDataPayload,
        onCursorMove: (sky) => {
          updateCursorHud(sky);
          updateFootprintHover(sky);
        },
        onClickSky: (sky, modifiers) => {
          if (sky) handleSkyClick(sky.ra, sky.dec, modifiers);
        },
        onViewChange: () => {
          updateModeHudText();
          emitEvent("viewchange");
        },
        onRenderOverlays: (ctxObj, proj, layer) => runCustomOverlays(ctxObj, proj, layer),
      })
    : null;

  // --- Initialize Chronological Timelapse Mosaic Viewer ---
  let tlRenderedTickCount = -1;
  const tlRefs = {
    activeThumb: document.getElementById("tlActiveThumb"),
    orderBadge: document.getElementById("tlOrderBadge"),
    activeName: document.getElementById("tlActiveName"),
    activeMeta: document.getElementById("tlActiveMeta"),
    btnFocusPhoto: document.getElementById("btnTlFocusPhoto"),
    btnOpenPhoto: document.getElementById("btnTlOpenPhoto"),
    btnTransition: document.getElementById("btnTlTransition"),
    chkHighlight: document.getElementById("chkTlHighlight"),
    oldestDate: document.getElementById("tlOldestDate"),
    newestDate: document.getElementById("tlNewestDate"),
    scrubber: document.getElementById("tlScrubber"),
    ticks: document.getElementById("tlTicks"),
    btnPrev: document.getElementById("btnTlPrev"),
    btnPlay: document.getElementById("btnTlPlay"),
    btnNext: document.getElementById("btnTlNext"),
    speedBtns: Array.from(document.querySelectorAll("[data-tl-speed]")),
    btnLoopMode: document.getElementById("btnTlLoopMode"),
    chkAutoFollow: document.getElementById("chkTlAutoFollow"),
  };

  function renderTimelapseDock(ps) {
    if (!ps || !tlRefs.orderBadge) return;
    updateModeHudText();

    const count = ps.count || 0;
    const canAnimate = count >= 2;
    const activeLayer = ps.activeLayer;

    if (tlRefs.btnPlay) {
      tlRefs.btnPlay.disabled = !canAnimate;
      tlRefs.btnPlay.textContent = ps.playing ? "⏸ Pausar" : "▶ Reproduzir";
    }
    if (tlRefs.btnPrev) tlRefs.btnPrev.disabled = !canAnimate;
    if (tlRefs.btnNext) tlRefs.btnNext.disabled = !canAnimate;
    if (tlRefs.scrubber) {
      tlRefs.scrubber.disabled = !canAnimate;
      tlRefs.scrubber.max = String(Math.max(1, count - 1));
      if (!timelapseViewer?.scrubbing) {
        tlRefs.scrubber.value = String(ps.position || 0);
      }
    }

    if (count === 0) {
      if (tlRefs.activeThumb) tlRefs.activeThumb.classList.add("hidden");
      tlRefs.orderBadge.textContent = "0 fotos";
      if (tlRefs.activeName) tlRefs.activeName.textContent = "Nenhuma foto integrada visível";
      if (tlRefs.activeMeta) {
        tlRefs.activeMeta.textContent = "Envie fotos astronômicas resolvidas para visualizar a evolução temporal do céu.";
      }
      if (tlRefs.oldestDate) tlRefs.oldestDate.textContent = "--";
      if (tlRefs.newestDate) tlRefs.newestDate.textContent = "--";
      if (tlRefs.btnFocusPhoto) tlRefs.btnFocusPhoto.disabled = true;
      if (tlRefs.btnOpenPhoto) tlRefs.btnOpenPhoto.disabled = true;
    } else if (activeLayer) {
      const idx1 = ps.activeIndex + 1;
      const posTag =
        count > 1 && idx1 === 1
          ? " • Mais antiga"
          : count > 1 && idx1 === count
            ? " • Mais recente"
            : "";
      tlRefs.orderBadge.textContent = `Foto ${idx1}/${count} na frente${posTag}`;

      if (tlRefs.activeThumb) {
        if (tlRefs.activeThumb.getAttribute("src") !== activeLayer.previewUrl) {
          tlRefs.activeThumb.src = activeLayer.previewUrl;
        }
        tlRefs.activeThumb.classList.remove("hidden");
      }
      if (tlRefs.activeName) {
        tlRefs.activeName.textContent = activeLayer.displayName;
        tlRefs.activeName.title = activeLayer.displayName;
      }
      if (tlRefs.activeMeta) {
        const metaParts = [
          `${activeLayer.dateText} (${activeLayer.dateSourceLabel})`,
          `FOV ${activeLayer.fovH.toFixed(0)}°×${activeLayer.fovV.toFixed(0)}°`,
        ];
        if (ps.loadedCount < count) {
          metaParts.push(`Carregando texturas ${ps.loadedCount}/${count}...`);
        } else if (count === 1) {
          metaParts.push("Adicione mais fotos para animar o timelapse");
        }
        tlRefs.activeMeta.textContent = metaParts.join(" • ");
      }
      if (tlRefs.oldestDate) {
        tlRefs.oldestDate.textContent = ps.oldestLayer ? ps.oldestLayer.dateText.split(",")[0].split(" ")[0] : "--";
        tlRefs.oldestDate.title = ps.oldestLayer ? `Início (mais antiga na frente): ${ps.oldestLayer.dateText}` : "";
      }
      if (tlRefs.newestDate) {
        tlRefs.newestDate.textContent = ps.newestLayer ? ps.newestLayer.dateText.split(",")[0].split(" ")[0] : "--";
        tlRefs.newestDate.title = ps.newestLayer ? `Fim (mais recente na frente): ${ps.newestLayer.dateText}` : "";
      }
      if (tlRefs.btnFocusPhoto) tlRefs.btnFocusPhoto.disabled = false;
      if (tlRefs.btnOpenPhoto) tlRefs.btnOpenPhoto.disabled = false;
    }

    if (tlRefs.btnTransition) {
      const isStep = ps.transitionMode === "step";
      tlRefs.btnTransition.textContent = isStep ? "Transição: Blink" : "Transição: Suave";
      tlRefs.btnTransition.classList.toggle("tl-pill-active", !isStep);
      tlRefs.btnTransition.classList.toggle("tl-pill-blink", isStep);
    }

    if (tlRefs.btnLoopMode) {
      if (ps.loopMode === "pingpong") {
        tlRefs.btnLoopMode.textContent = "⇄ Vai-e-Volta";
      } else if (ps.loopMode === "once") {
        tlRefs.btnLoopMode.textContent = "→ 1×";
      } else {
        tlRefs.btnLoopMode.textContent = "↻ Loop";
      }
    }

    for (const btn of tlRefs.speedBtns) {
      btn.classList.toggle("active", Number(btn.dataset.tlSpeed) === ps.speed);
    }

    if (tlRefs.chkHighlight && tlRefs.chkHighlight.checked !== ps.highlightActive) {
      tlRefs.chkHighlight.checked = ps.highlightActive;
    }
    if (tlRefs.chkAutoFollow && tlRefs.chkAutoFollow.checked !== ps.autoFollow) {
      tlRefs.chkAutoFollow.checked = ps.autoFollow;
    }

    // Render clickable timeline photo ticks
    if (tlRefs.ticks) {
      if (tlRenderedTickCount !== count) {
        tlRenderedTickCount = count;
        tlRefs.ticks.innerHTML = "";
        if (count >= 2 && count <= 80) {
          for (let i = 0; i < count; i++) {
            const dot = document.createElement("button");
            dot.type = "button";
            dot.className = "tl-tick-dot";
            dot.style.left = `${(i / (count - 1)) * 100}%`;
            const l = ps.layers[i];
            dot.title = `#${i + 1}: ${l.displayName} (${l.dateText})`;
            dot.addEventListener("click", () => {
              if (!timelapseViewer) return;
              timelapseViewer.pause();
              timelapseViewer.seekTo(i);
            });
            tlRefs.ticks.appendChild(dot);
          }
        }
      }
      if (count >= 2 && count <= 80) {
        const dots = tlRefs.ticks.children;
        for (let i = 0; i < dots.length; i++) {
          dots[i].classList.toggle("is-active", i === ps.activeIndex);
          dots[i].classList.toggle("is-passed", i < ps.activeIndex);
        }
      }
    }
  }

  const timelapseViewer = window.TimelapseSkyViewer && timelapseContainer
    ? new window.TimelapseSkyViewer({
        containerEl: timelapseContainer,
        glCanvasEl: document.getElementById("timelapseGlCanvas"),
        overlayCanvasEl: document.getElementById("timelapseOverlayCanvas"),
        getOverlayData: buildOverlayDataPayload,
        onCursorMove: (sky) => {
          updateCursorHud(sky);
          updateFootprintHover(sky);
        },
        onClickSky: (sky, modifiers) => {
          if (sky) handleSkyClick(sky.ra, sky.dec, modifiers);
        },
        onViewChange: () => {
          updateModeHudText();
          emitEvent("viewchange");
        },
        onStateChange: (ps) => renderTimelapseDock(ps),
        onRenderOverlays: (ctxObj, proj, layer) => runCustomOverlays(ctxObj, proj, layer),
      })
    : null;

  if (timelapseViewer) {
    document.getElementById("btnTlZoomIn")?.addEventListener("click", () => timelapseViewer.zoomBy(1.35));
    document.getElementById("btnTlZoomOut")?.addEventListener("click", () => timelapseViewer.zoomBy(1 / 1.35));
    document.getElementById("btnTlZoomReset")?.addEventListener("click", () => timelapseViewer.resetView());

    tlRefs.btnPlay?.addEventListener("click", () => timelapseViewer.togglePlay());
    tlRefs.btnPrev?.addEventListener("click", () => timelapseViewer.stepBy(-1));
    tlRefs.btnNext?.addEventListener("click", () => timelapseViewer.stepBy(1));

    tlRefs.scrubber?.addEventListener("input", () => {
      timelapseViewer.seekTo(Number(tlRefs.scrubber.value), { fromScrub: true });
    });
    tlRefs.scrubber?.addEventListener("change", () => {
      timelapseViewer.endScrub();
    });

    tlRefs.speedBtns.forEach((btn) => {
      btn.addEventListener("click", () => {
        timelapseViewer.setSpeed(Number(btn.dataset.tlSpeed));
      });
    });

    tlRefs.btnLoopMode?.addEventListener("click", () => {
      const cur = timelapseViewer.getPlaybackState().loopMode;
      const next = cur === "loop" ? "pingpong" : cur === "pingpong" ? "once" : "loop";
      timelapseViewer.setLoopMode(next);
    });

    tlRefs.btnTransition?.addEventListener("click", () => {
      const cur = timelapseViewer.getPlaybackState().transitionMode;
      timelapseViewer.setTransitionMode(cur === "smooth" ? "step" : "smooth");
    });

    tlRefs.chkHighlight?.addEventListener("change", (e) => {
      timelapseViewer.setHighlightActive(Boolean(e.target.checked));
    });

    tlRefs.chkAutoFollow?.addEventListener("change", (e) => {
      timelapseViewer.setAutoFollow(Boolean(e.target.checked));
    });

    tlRefs.btnFocusPhoto?.addEventListener("click", () => {
      timelapseViewer.focusActiveCapture();
    });

    tlRefs.btnOpenPhoto?.addEventListener("click", () => {
      const cap = timelapseViewer.getActiveCapture();
      if (cap) openLightbox(cap);
    });

    window.addEventListener("keydown", (e) => {
      if (state.currentPage !== "sky" || state.viewMode !== "timelapse") return;
      const tag = document.activeElement?.tagName;
      if (tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT") return;
      // Ignore if any modal is open
      if (document.querySelector(".modal-backdrop:not(.hidden)")) return;

      if (e.code === "Space" && tag !== "BUTTON") {
        e.preventDefault();
        timelapseViewer.togglePlay();
      } else if (e.key === "ArrowLeft") {
        e.preventDefault();
        timelapseViewer.stepBy(-1);
      } else if (e.key === "ArrowRight") {
        e.preventDefault();
        timelapseViewer.stepBy(1);
      }
    });
  }

  function locateOnSky(raDeg, decDeg, fovDeg = 55.0) {
    const fov = Math.max(8, Math.min(180, fovDeg || 55));
    if (state.viewMode === "sphere" && sphereViewer) {
      sphereViewer.flyTo(raDeg, decDeg, Math.min(135, fov));
      updateModeHudText();
      return;
    }
    if (state.viewMode === "timelapse" && timelapseViewer) {
      timelapseViewer.flyTo(raDeg, decDeg, Math.max(12, fov * 1.35));
      updateModeHudText();
      return;
    }
    if (viewer.world.getItemCount() > 0) {
      const p = raDecToPixel(raDeg, decDeg);
      const vpCenter = viewer.viewport.imageToViewportCoordinates(p.x, p.y);
      const zoomRatio = Math.min(24, Math.max(1.2, 360.0 / (fov * 1.35)));
      viewer.viewport.panTo(vpCenter);
      viewer.viewport.zoomTo(zoomRatio);
    }
  }

  function getActiveFilterPrefs() {
    if (state.viewMode === "sphere") return state.viewPrefs.filtersSphere;
    if (state.viewMode === "timelapse") return state.viewPrefs.filtersTimelapse;
    return state.viewPrefs.filters2d;
  }

  function syncCheckboxesFromViewPrefs() {
    const prefs = getActiveFilterPrefs();
    const chkGrid = document.getElementById("chkGrid");
    const chkConst = document.getElementById("chkConstellations");
    const chkDso = document.getElementById("chkDso");
    const chkFoot = document.getElementById("chkFootprints");
    if (chkGrid) chkGrid.checked = prefs.grid;
    if (chkConst) chkConst.checked = prefs.constellations;
    if (chkDso) chkDso.checked = prefs.dso;
    if (chkFoot) chkFoot.checked = prefs.footprints;
  }

  function captureCurrentCameraForSync() {
    if (state.viewMode === "sphere" && sphereViewer) {
      const vs = sphereViewer.getViewState();
      return {
        ra: vs.raDeg,
        dec: vs.decDeg,
        fov2dH: Math.max(14, Math.min(390, vs.skyFovDeg * 1.45)),
        fovSphere: vs.skyFovDeg,
      };
    }
    if (state.viewMode === "timelapse" && timelapseViewer) {
      const vs = timelapseViewer.getViewState();
      return {
        ra: vs.raDeg,
        dec: vs.decDeg,
        fov2dH: vs.skyFovDeg,
        fovSphere: Math.max(10, Math.min(125, vs.skyFovDeg * 0.65)),
      };
    }
    let ra = 180.0;
    let dec = -15.0;
    let fov2dH = 360.0;
    if (viewer.world.getItemCount() > 0 && viewer.viewport) {
      const vpCenter = viewer.viewport.getCenter(true);
      const imgCenter = viewer.viewport.viewportToImageCoordinates(vpCenter);
      const sky = pixelToRaDec(imgCenter.x, imgCenter.y);
      if (Number.isFinite(sky.ra) && Number.isFinite(sky.dec)) {
        ra = sky.ra;
        dec = Math.max(-88, Math.min(88, sky.dec));
      }
      const bounds = viewer.viewport.getBounds(true);
      const imgBounds = viewer.viewport.viewportToImageRectangle(bounds);
      const hDeg = (imgBounds.width / MOSAIC_W) * 360.0;
      if (Number.isFinite(hDeg) && hDeg > 1) {
        fov2dH = Math.max(4, Math.min(410, hDeg));
      }
    }
    return {
      ra,
      dec,
      fov2dH,
      fovSphere: Math.max(10, Math.min(125, fov2dH * 0.65)),
    };
  }

  function setViewMode(mode, { persist = true, autoPlayTimelapse = false } = {}) {
    let next = "2d";
    if (mode === "sphere" && sphereViewer) next = "sphere";
    else if (mode === "timelapse" && timelapseViewer) next = "timelapse";

    if (state.viewMode === next) return;

    const cam = captureCurrentCameraForSync();

    if (state.viewMode === "sphere" && sphereViewer) {
      sphereViewer.setActive(false);
    } else if (state.viewMode === "timelapse" && timelapseViewer) {
      timelapseViewer.setActive(false);
    }

    state.viewMode = next;
    syncCheckboxesFromViewPrefs();

    osdEl.classList.toggle("hidden", next !== "2d");
    canvas.classList.toggle("hidden", next !== "2d");
    sphereContainer.classList.toggle("hidden", next !== "sphere");
    if (timelapseContainer) timelapseContainer.classList.toggle("hidden", next !== "timelapse");

    btnMode2D.classList.toggle("active", next === "2d");
    btnModeSphere.classList.toggle("active", next === "sphere");
    if (btnModeTimelapse) btnModeTimelapse.classList.toggle("active", next === "timelapse");

    if (next === "sphere") {
      sphereViewer.setNightMode(state.nightMode);
      if (state.activeChunks) sphereViewer.setActiveChunks(state.activeChunks);
      if (state.lastMosaicVersion) sphereViewer.invalidateTiles(state.lastMosaicVersion);
      sphereViewer.setView(cam.ra, Math.max(-85, Math.min(85, cam.dec)), cam.fovSphere);
      sphereViewer.setActive(true);
      updateModeHudText();
    } else if (next === "timelapse") {
      timelapseViewer.setNightMode(state.nightMode);
      timelapseViewer.setCaptures(state.captures);
      timelapseViewer.setView(cam.ra, cam.dec, cam.fov2dH);
      timelapseViewer.setActive(true);
      if (autoPlayTimelapse && timelapseViewer.getPlaybackState().count >= 2) {
        timelapseViewer.seekTo(0);
        timelapseViewer.play();
      }
      updateModeHudText();
    } else {
      if (state.osdNeedsReload) {
        state.osdNeedsReload = false;
        const ver = state.osdReloadToken || state.lastMosaicVersion || 0;
        state.osdReloadToken = null;
        ensureDziMetadata(false).then((meta) => {
          viewer.addOnceHandler("open", () => {
            const p = raDecToPixel(cam.ra, cam.dec);
            const vpCenter = viewer.viewport.imageToViewportCoordinates(p.x, p.y);
            const zoomRatio = Math.min(24, Math.max(0.85, 360.0 / Math.max(4, cam.fov2dH)));
            viewer.viewport.panTo(vpCenter, true);
            viewer.viewport.zoomTo(zoomRatio, null, true);
            drawOverlays();
          });
          viewer.open(makeVersionedTileSource(meta, ver));
        });
      } else if (viewer.world.getItemCount() > 0 && viewer.viewport) {
        const p = raDecToPixel(cam.ra, cam.dec);
        const vpCenter = viewer.viewport.imageToViewportCoordinates(p.x, p.y);
        const zoomRatio = Math.min(24, Math.max(0.85, 360.0 / Math.max(4, cam.fov2dH)));
        viewer.viewport.panTo(vpCenter, true);
        viewer.viewport.zoomTo(zoomRatio, null, true);
      }
      drawOverlays();
      updateModeHudText();
    }

    if (!document.getElementById("chkFootprints")?.checked) {
      state.hoveredCaptureId = null;
      state.hoveredMapCaptureIds = new Set();
      osdEl.style.cursor = "";
      if (sphereViewer) sphereViewer.setHoverPointer(false);
      if (timelapseViewer) timelapseViewer.setHoverPointer(false);
    }

    if (persist) {
      state.viewPrefs.viewMode = next;
      saveViewPrefs();
    }
    emitEvent("viewchange");
  }

  btnMode2D.addEventListener("click", () => setViewMode("2d"));
  btnModeSphere.addEventListener("click", () => setViewMode("sphere"));
  if (btnModeTimelapse) {
    btnModeTimelapse.addEventListener("click", () => setViewMode("timelapse", { autoPlayTimelapse: true }));
  }

  if (sphereViewer) {
    btnSphereGlobe.addEventListener("click", () => {
      sphereViewer.setSubMode("globe");
      btnSphereGlobe.classList.add("active");
      btnSphereDome.classList.remove("active");
      state.viewPrefs.sphereSubMode = "globe";
      saveViewPrefs();
      updateModeHudText();
      emitEvent("viewchange");
    });
    btnSphereDome.addEventListener("click", () => {
      sphereViewer.setSubMode("dome");
      btnSphereDome.classList.add("active");
      btnSphereGlobe.classList.remove("active");
      state.viewPrefs.sphereSubMode = "dome";
      saveViewPrefs();
      updateModeHudText();
      emitEvent("viewchange");
    });
    document.getElementById("btnSphereZoomIn").addEventListener("click", () => sphereViewer.zoomBy(1.35));
    document.getElementById("btnSphereZoomOut").addEventListener("click", () => sphereViewer.zoomBy(1 / 1.35));
    document.getElementById("btnSphereReset").addEventListener("click", () => sphereViewer.resetView());
  }

  // --- Status Toast Notification Manager ---
  const toastContainer = document.getElementById("toastContainer");
  const btnReprocess = document.getElementById("btnReprocess");
  const activeToasts = new Map(); // key -> { el, timerId }

  function dismissToast(key) {
    const entry = activeToasts.get(key);
    if (!entry) return;
    if (entry.timerId) clearTimeout(entry.timerId);
    if (entry.el && entry.el.parentNode) entry.el.parentNode.removeChild(entry.el);
    activeToasts.delete(key);
  }

  function upsertToast(key, opts) {
    if (!toastContainer) return;
    const {
      kind = "info",
      title = "",
      detail = "",
      progress = null, // null | "indeterminate" | number (0..100)
      busy = false,
      autoHideMs = 0,
    } = opts || {};

    let entry = activeToasts.get(key);
    if (!entry) {
      const el = document.createElement("div");
      el.className = `toast toast-${kind}`;
      el.setAttribute("role", "status");
      toastContainer.appendChild(el);
      entry = { el, timerId: null };
      activeToasts.set(key, entry);
    } else {
      entry.el.className = `toast toast-${kind}`;
      if (entry.timerId) {
        clearTimeout(entry.timerId);
        entry.timerId = null;
      }
    }

    const iconHtml = busy
      ? '<span class="btn-spinner"></span>'
      : kind === "ok"
        ? "✓"
        : kind === "err"
          ? "✕"
          : kind === "warn"
            ? "!"
            : "✦";

    let progressHtml = "";
    if (progress === "indeterminate") {
      progressHtml = '<div class="toast-progress-track"><div class="toast-progress-fill indeterminate"></div></div>';
    } else if (typeof progress === "number" && Number.isFinite(progress)) {
      const pct = Math.max(4, Math.min(100, Math.round(progress)));
      progressHtml = `<div class="toast-progress-track"><div class="toast-progress-fill" style="width:${pct}%"></div></div>`;
    }

    entry.el.innerHTML = `
      <div class="toast-row">
        <div class="toast-main">
          <span class="toast-icon">${iconHtml}</span>
          <div class="toast-text">
            <div class="toast-title">${escapeHtml(title)}</div>
            ${detail ? `<div class="toast-detail">${escapeHtml(detail)}</div>` : ""}
          </div>
        </div>
        <button type="button" class="toast-close" title="Fechar notificação">✕</button>
      </div>
      ${progressHtml}
    `;

    const closeBtn = entry.el.querySelector(".toast-close");
    if (closeBtn) {
      closeBtn.addEventListener("click", () => dismissToast(key));
    }

    if (autoHideMs > 0) {
      entry.timerId = setTimeout(() => dismissToast(key), autoHideMs);
    }
  }

  function setReprocessButtonBusy(isBusy, label = "Reprocessando...") {
    if (!btnReprocess) return;
    btnReprocess.disabled = Boolean(isBusy);
    btnReprocess.classList.toggle("is-busy", Boolean(isBusy));
    if (isBusy) {
      btnReprocess.innerHTML = `<span class="btn-spinner"></span> ${escapeHtml(label)}`;
    } else {
      btnReprocess.textContent = "Reprocessar Mosaico";
    }
  }

  // --- Version Poller trigger helper (replaces legacy 700ms fast timer) ---
  let versionPoller = null;
  function triggerImmediateSync() {
    if (versionPoller) versionPoller.checkNow();
    else refreshAll();
  }

  async function requestMosaicReprocess(reasonLabel = "Reprocessamento", opts = {}) {
    if (!state.auth.isAdmin) return false;
    const initialTitle = opts.initialTitle || "Reprocessando mosaico...";
    const initialDetail = opts.initialDetail || "Enviando solicitação ao motor científico...";

    state.reprocessRequested = true;
    state.reprocessActionLabel = reasonLabel;
    setReprocessButtonBusy(true, "Reprocessando...");
    upsertToast("reprocess", {
      kind: "info",
      title: initialTitle,
      detail: initialDetail,
      progress: "indeterminate",
      busy: true,
    });

    try {
      const res = await fetch("/api/mosaic/reprocess", { method: "POST" });
      if (res.status === 401) {
        state.reprocessRequested = false;
        setReprocessButtonBusy(false);
        await fetchAuthStatus();
        return false;
      }
      if (!res.ok) {
        let errMsg = "Motor científico Python offline ou indisponível.";
        try {
          const body = await res.json();
          if (body && body.error) errMsg = body.error;
        } catch {}
        state.reprocessRequested = false;
        setReprocessButtonBusy(false);
        upsertToast("reprocess", {
          kind: "err",
          title: "Não foi possível reprocessar o mosaico",
          detail: errMsg,
          autoHideMs: 7000,
        });
        return false;
      }

      const data = await res.json().catch(() => ({}));
      if (data && data.jobId) {
        state.trackedReprocessJobId = data.jobId;
      } else {
        state.trackedReprocessJobId = -1;
      }
      state.reprocessRequested = false;

      const phase = data?.reprocessStatus?.phase || "Reconstruindo mosaico em segundo plano...";
      upsertToast("reprocess", {
        kind: "info",
        title: initialTitle,
        detail: phase,
        progress: "indeterminate",
        busy: true,
      });

      triggerImmediateSync();
      refreshStatsOnly();
      return true;
    } catch (err) {
      state.reprocessRequested = false;
      setReprocessButtonBusy(false);
      upsertToast("reprocess", {
        kind: "err",
        title: "Erro de comunicação ao reprocessar mosaico",
        detail: err?.message || "Verifique se o servidor local está em execução.",
        autoHideMs: 7000,
      });
      return false;
    }
  }

  // --- Photo Layers & Overlap Configurator (Admin-only) ---
  const photoConfig = window.PhotoConfigModal
    ? new window.PhotoConfigModal({
        getCaptures: () => state.captures,
        onLocateOnMap: (ra, dec, fov) => {
          navigateTo("sky");
          requestAnimationFrame(() => locateOnSky(ra, dec, fov));
        },
        onComparePair: (capA, capB) => {
          if (duplicateComparator) duplicateComparator.openPair(capA, capB);
        },
        onApplied: (result) => {
          if (result && result.reprocessing) {
            state.trackedReprocessJobId = result.reprocessJobId || -1;
            state.reprocessActionLabel = "Camadas";
            setReprocessButtonBusy(true, "Reprocessando...");
            upsertToast("reprocess", {
              kind: "info",
              title: "Aplicando configuração de camadas...",
              detail: result.reprocessStatus?.phase || "Reconstruindo mosaico em segundo plano...",
              progress: "indeterminate",
              busy: true,
            });
          }
          refreshAll();
        },
        onOverlapCountUpdate: (count) => {
          const n = Math.max(0, Number(count) || 0);
          state.pendingOverlapsCount = n;
          if (overlapCountBadge) {
            if (state.auth.isAdmin && n > 0) {
              overlapCountBadge.textContent = String(n);
              overlapCountBadge.classList.remove("hidden");
            } else {
              overlapCountBadge.classList.add("hidden");
            }
          }
          syncCapturesPage();
        },
      })
    : null;

  document.getElementById("btnPhotoConfig").addEventListener("click", () => {
    if (!state.auth.isAdmin) return;
    if (photoConfig) photoConfig.open();
  });

  const duplicateCountBadge = document.getElementById("duplicateCountBadge");
  const duplicateComparator = window.DuplicateComparatorModal
    ? new window.DuplicateComparatorModal({
        getCaptures: () => state.captures,
        getIsAdmin: () => state.auth.isAdmin,
        onLocateOnMap: (ra, dec, fov) => {
          navigateTo("sky");
          requestAnimationFrame(() => locateOnSky(ra, dec, fov));
        },
        onCleaned: (result) => {
          const deletedCount = Number(result?.deletedCount || 0);
          if (result && result.reprocessing) {
            state.trackedReprocessJobId = result.reprocessJobId || -1;
            state.reprocessActionLabel = "Limpeza";
            setReprocessButtonBusy(true, "Reprocessando...");
            upsertToast("reprocess", {
              kind: "info",
              title: `${deletedCount} foto(s) duplicada(s) removida(s) — atualizando mosaico...`,
              detail: result.reprocessStatus?.phase || "Reconstruindo mosaico em segundo plano...",
              progress: "indeterminate",
              busy: true,
            });
          } else if (deletedCount > 0) {
            upsertToast("dup_clean_ok", {
              kind: "ok",
              title: `${deletedCount} foto(s) duplicada(s) removida(s)`,
              detail: "Espaço liberado sem necessidade de reconstruir o mosaico.",
              autoHideMs: 4500,
            });
          }
          refreshAll();
        },
        onDuplicateCountUpdate: (count) => {
          const n = Math.max(0, Number(count) || 0);
          state.duplicateRemovableCount = n;
          if (duplicateCountBadge) {
            if (state.auth.isAdmin && n > 0) {
              duplicateCountBadge.textContent = String(n);
              duplicateCountBadge.classList.remove("hidden");
            } else {
              duplicateCountBadge.classList.add("hidden");
            }
          }
          syncCapturesPage();
        },
      })
    : null;

  const btnDuplicateModal = document.getElementById("btnDuplicateModal");
  if (btnDuplicateModal) {
    btnDuplicateModal.addEventListener("click", () => {
      if (!state.auth.isAdmin) return;
      if (duplicateComparator) duplicateComparator.open();
    });
  }

  // --- 2D Canvas Overlays (HiDPI devicePixelRatio + Viewport Culling) ---
  function imgPtToScreen(px, py) {
    const vp = viewer.viewport.imageToViewportCoordinates(px, py);
    return viewer.viewport.pixelFromPoint(vp, true);
  }

  let overlayCssW = 1;
  let overlayCssH = 1;
  let overlayDpr = 1;

  function resizeOverlayCanvas() {
    const w = Math.max(1, osdEl.clientWidth);
    const h = Math.max(1, osdEl.clientHeight);
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const cw = Math.round(w * dpr);
    const ch = Math.round(h * dpr);
    if (canvas.width !== cw || canvas.height !== ch) {
      canvas.width = cw;
      canvas.height = ch;
      canvas.style.width = `${w}px`;
      canvas.style.height = `${h}px`;
    }
    overlayCssW = w;
    overlayCssH = h;
    overlayDpr = dpr;
  }

  function get2dHorizontalFovDeg() {
    if (!viewer.world.getItemCount() || !viewer.viewport) return 360.0;
    const bounds = viewer.viewport.getBounds(true);
    const imgBounds = viewer.viewport.viewportToImageRectangle(bounds);
    const hDeg = (imgBounds.width / MOSAIC_W) * 360.0;
    return Number.isFinite(hDeg) && hDeg > 0.1 ? Math.min(410, hDeg) : 360.0;
  }

  function drawOverlays() {
    resizeOverlayCanvas();
    const w = overlayCssW;
    const h = overlayCssH;
    ctx.setTransform(overlayDpr, 0, 0, overlayDpr, 0, 0);
    ctx.clearRect(0, 0, w, h);
    if (!viewer.world.getItemCount()) return;

    const proj2d = {
      w,
      h,
      fovDeg: get2dHorizontalFovDeg(),
      mode: "2d",
      subMode: null,
      wrapsRa: true,
      nightMode: state.nightMode,
      project: (ra, dec) => {
        const p = raDecToPixel(ra, dec);
        const s = imgPtToScreen(p.x, p.y);
        return { x: s.x, y: s.y };
      },
      unproject: (sx, sy) => {
        const vpPt = viewer.viewport.pointFromPixel(new OpenSeadragon.Point(sx, sy), true);
        const imgPt = viewer.viewport.viewportToImageCoordinates(vpPt);
        return pixelToRaDec(imgPt.x, imgPt.y);
      },
    };

    runCustomOverlays(ctx, proj2d, "under");

    const showGrid = document.getElementById("chkGrid").checked;
    const showConst = document.getElementById("chkConstellations").checked;
    const showDso = document.getElementById("chkDso").checked;
    const showFoot = document.getElementById("chkFootprints").checked;

    const gridColor = state.nightMode ? "rgba(255, 60, 60, 0.20)" : "rgba(56, 189, 248, 0.18)";
    const labelColor = state.nightMode ? "rgba(255, 110, 110, 0.72)" : "rgba(148, 163, 184, 0.75)";
    const constColor = state.nightMode ? "rgba(255, 70, 70, 0.42)" : "rgba(129, 140, 248, 0.45)";
    const dsoColor = state.nightMode ? "rgba(255, 90, 90, 0.85)" : "rgba(250, 204, 21, 0.85)";
    const footColor = state.nightMode ? "rgba(255, 50, 50, 0.75)" : "rgba(56, 189, 248, 0.78)";

    // 1. Equatorial RA / Dec Grid (viewport culled)
    if (showGrid) {
      ctx.save();
      ctx.strokeStyle = gridColor;
      ctx.lineWidth = 1;
      ctx.font = "11px Consolas, monospace";
      ctx.fillStyle = labelColor;

      for (let ra = 0; ra < 360; ra += 30) {
        const pTop = raDecToPixel(ra, 88);
        const pBot = raDecToPixel(ra, -88);
        const s1 = imgPtToScreen(pTop.x, pTop.y);
        const s2 = imgPtToScreen(pBot.x, pBot.y);
        if (Math.max(s1.x, s2.x) < -20 || Math.min(s1.x, s2.x) > w + 20) continue;
        ctx.beginPath();
        ctx.moveTo(s1.x, Math.max(-10, s1.y));
        ctx.lineTo(s2.x, Math.min(h + 10, s2.y));
        ctx.stroke();

        const pLbl = raDecToPixel(ra, 0);
        const sl = imgPtToScreen(pLbl.x, pLbl.y);
        if (sl.x > 0 && sl.x < w - 24 && sl.y > 12 && sl.y < h - 8) {
          ctx.fillText(`${String(ra / 15).padStart(2, "0")}h`, sl.x + 3, sl.y - 4);
        }
      }

      for (let dec = -60; dec <= 60; dec += 30) {
        const pLeft = raDecToPixel(359.99, dec);
        const pRight = raDecToPixel(0.0, dec);
        const s1 = imgPtToScreen(pLeft.x, pLeft.y);
        const s2 = imgPtToScreen(pRight.x, pRight.y);
        if (Math.max(s1.y, s2.y) < -20 || Math.min(s1.y, s2.y) > h + 20) continue;
        ctx.beginPath();
        ctx.moveTo(Math.max(-10, s1.x), s1.y);
        ctx.lineTo(Math.min(w + 10, s2.x), s2.y);
        ctx.stroke();

        const sl = imgPtToScreen(MOSAIC_W * 0.5, pLeft.y);
        if (sl.y > 12 && sl.y < h - 12) {
          ctx.fillText(`${dec >= 0 ? "+" : ""}${dec}°`, Math.max(12, Math.min(w - 45, sl.x)), sl.y - 4);
        }
      }
      ctx.restore();
    }

    // 2. Constellations (viewport culled)
    if (showConst && state.catalog?.constellations) {
      ctx.save();
      ctx.strokeStyle = constColor;
      ctx.fillStyle = constColor;
      ctx.lineWidth = 1.25;
      ctx.font = "12px Segoe UI, sans-serif";

      for (const con of state.catalog.constellations) {
        for (const seg of con.lines || []) {
          const [ra1, dec1, ra2, dec2] = seg;
          if (Math.abs(ra2 - ra1) > 180) continue;
          const p1 = raDecToPixel(ra1, dec1);
          const p2 = raDecToPixel(ra2, dec2);
          const s1 = imgPtToScreen(p1.x, p1.y);
          const s2 = imgPtToScreen(p2.x, p2.y);
          if (
            Math.max(s1.x, s2.x) < -20 ||
            Math.min(s1.x, s2.x) > w + 20 ||
            Math.max(s1.y, s2.y) < -20 ||
            Math.min(s1.y, s2.y) > h + 20
          ) {
            continue;
          }
          ctx.beginPath();
          ctx.moveTo(s1.x, s1.y);
          ctx.lineTo(s2.x, s2.y);
          ctx.stroke();
        }
        if (con.center) {
          const pc = raDecToPixel(con.center[0], con.center[1]);
          const sc = imgPtToScreen(pc.x, pc.y);
          if (sc.x > -40 && sc.x < w + 40 && sc.y > -20 && sc.y < h + 20) {
            ctx.fillText(con.name, sc.x, sc.y);
          }
        }
      }
      ctx.restore();
    }

    // 3. Messier & NGC Deep-Sky Markers (viewport culled)
    if (showDso && state.catalog?.objects) {
      ctx.save();
      ctx.strokeStyle = dsoColor;
      ctx.fillStyle = dsoColor;
      ctx.lineWidth = 1.4;
      ctx.font = "11px Consolas, monospace";

      for (const obj of state.catalog.objects) {
        const p = raDecToPixel(obj.ra, obj.dec);
        const s = imgPtToScreen(p.x, p.y);
        if (s.x < -24 || s.x > w + 24 || s.y < -24 || s.y > h + 24) continue;

        ctx.beginPath();
        if (obj.type === "GAL") {
          ctx.ellipse(s.x, s.y, 7, 4, -0.4, 0, Math.PI * 2);
        } else {
          ctx.arc(s.x, s.y, 5, 0, Math.PI * 2);
        }
        ctx.stroke();
        ctx.fillText(obj.id, s.x + 8, s.y + 3);
      }
      ctx.restore();
    }

    // 4. Solved Capture Footprints (viewport culled)
    if (showFoot && state.footprints.length > 0) {
      const selectedSet = new Set(state.selectedCaptureIds);
      if (state.selectedCaptureId) selectedSet.add(state.selectedCaptureId);
      const candidateSet = state.footprintPicker.open
        ? new Set(state.footprintPicker.candidateIds)
        : null;
      const hoveredId = state.hoveredCaptureId;
      const hoveredMapSet = state.hoveredMapCaptureIds;

      const rankOf = (fp) => {
        const cid = fp.captureId;
        if (cid === hoveredId || hoveredMapSet.has(cid)) return 3;
        if (selectedSet.has(cid)) return 2;
        if (candidateSet && candidateSet.has(cid)) return 1;
        return 0;
      };

      const orderedFootprints = [...state.footprints].sort((a, b) => rankOf(a) - rankOf(b));

      ctx.save();
      for (const fp of orderedFootprints) {
        let poly = fp._poly;
        if (!Array.isArray(poly)) {
          try {
            poly = JSON.parse(fp.footprintJson || "[]");
          } catch {
            poly = [];
          }
        }
        if (poly.length < 3) continue;

        const screenPts = [];
        let minX = Infinity, maxX = -Infinity, minY = Infinity, maxY = -Infinity;
        for (let i = 0; i < poly.length; i++) {
          const p = raDecToPixel(poly[i][0], poly[i][1]);
          const s = imgPtToScreen(p.x, p.y);
          screenPts.push(s);
          if (s.x < minX) minX = s.x;
          if (s.x > maxX) maxX = s.x;
          if (s.y < minY) minY = s.y;
          if (s.y > maxY) maxY = s.y;
        }
        if (maxX < -20 || minX > w + 20 || maxY < -20 || minY > h + 20) continue;

        const cid = fp.captureId;
        const isHov = cid === hoveredId || hoveredMapSet.has(cid);
        const isSel = selectedSet.has(cid);
        const isCand = Boolean(!isSel && candidateSet && candidateSet.has(cid));
        const isHidden = fp.isVisible === false;

        if (isHov) {
          ctx.strokeStyle = state.nightMode ? "#ff8a8a" : "#facc15";
          ctx.lineWidth = 2.7;
          ctx.setLineDash(isHidden ? [5, 4] : []);
          ctx.fillStyle = state.nightMode ? "rgba(255, 120, 120, 0.18)" : "rgba(250, 204, 21, 0.17)";
        } else if (isSel) {
          ctx.strokeStyle = state.nightMode ? "#ff5555" : "#22c55e";
          ctx.lineWidth = 2.4;
          ctx.setLineDash(isHidden ? [5, 4] : []);
          ctx.fillStyle = state.nightMode ? "rgba(255, 85, 85, 0.14)" : "rgba(34, 197, 94, 0.14)";
        } else if (isCand) {
          ctx.strokeStyle = state.nightMode ? "rgba(255, 130, 80, 0.72)" : "rgba(245, 158, 11, 0.75)";
          ctx.lineWidth = 1.6;
          ctx.setLineDash([6, 4]);
          ctx.fillStyle = "rgba(245, 158, 11, 0.05)";
        } else {
          ctx.strokeStyle = isHidden ? "rgba(148, 163, 184, 0.38)" : footColor;
          ctx.lineWidth = 1.3;
          ctx.setLineDash(isHidden ? [5, 4] : []);
          ctx.fillStyle = isHidden ? "rgba(148, 163, 184, 0.02)" : "rgba(56, 189, 248, 0.06)";
        }

        ctx.beginPath();
        let prevRa = poly[0][0];
        ctx.moveTo(screenPts[0].x, screenPts[0].y);

        let wrapped = false;
        for (let i = 1; i < poly.length; i++) {
          const ra = poly[i][0];
          const s = screenPts[i];
          if (Math.abs(ra - prevRa) > 180) {
            wrapped = true;
            ctx.moveTo(s.x, s.y);
          } else {
            ctx.lineTo(s.x, s.y);
          }
          prevRa = ra;
        }
        if (!wrapped) {
          ctx.closePath();
          ctx.fill();
        }
        ctx.stroke();
      }
      ctx.setLineDash([]);
      ctx.restore();
    }

    runCustomOverlays(ctx, proj2d, "over");
  }

  function redrawActiveOverlays() {
    if (state.viewMode === "sphere" && sphereViewer) {
      sphereViewer.requestRender();
    } else if (state.viewMode === "timelapse" && timelapseViewer) {
      timelapseViewer.requestRender();
    } else {
      drawOverlays();
    }
  }

  viewer.addHandler("open", () => {
    drawOverlays();
    emitEvent("osdopen");
  });
  viewer.addHandler("update-viewport", () => {
    drawOverlays();
    emitEvent("viewchange");
  });
  viewer.addHandler("animation", drawOverlays);
  window.addEventListener("resize", redrawActiveOverlays);

  function saveCurrentFilterCheckboxes() {
    const prefs = getActiveFilterPrefs();
    prefs.grid = Boolean(document.getElementById("chkGrid")?.checked);
    prefs.constellations = Boolean(document.getElementById("chkConstellations")?.checked);
    prefs.dso = Boolean(document.getElementById("chkDso")?.checked);
    prefs.footprints = Boolean(document.getElementById("chkFootprints")?.checked);
    saveViewPrefs();
  }

  ["chkGrid", "chkConstellations", "chkDso", "chkFootprints"].forEach((id) => {
    document.getElementById(id).addEventListener("change", () => {
      saveCurrentFilterCheckboxes();
      if (id === "chkFootprints" && !document.getElementById("chkFootprints").checked) {
        state.hoveredCaptureId = null;
        state.hoveredMapCaptureIds = new Set();
        osdEl.style.cursor = "";
        if (sphereViewer) sphereViewer.setHoverPointer(false);
        if (timelapseViewer) timelapseViewer.setHoverPointer(false);
        closeFootprintPicker(false);
      } else {
        redrawActiveOverlays();
      }
      emitEvent("overlaychange");
    });
  });

  // Live RA/Dec Cursor HUD + Hover + Click Inspect (2D Mode)
  osdEl.addEventListener("mousemove", (evt) => {
    if (state.viewMode !== "2d" || !viewer.world.getItemCount()) return;
    const rect = osdEl.getBoundingClientRect();
    const webPt = new OpenSeadragon.Point(evt.clientX - rect.left, evt.clientY - rect.top);
    const vpPt = viewer.viewport.pointFromPixel(webPt);
    const imgPt = viewer.viewport.viewportToImageCoordinates(vpPt);
    const { ra, dec } = pixelToRaDec(imgPt.x, imgPt.y);

    if (dec >= -90 && dec <= 90) {
      updateCursorHud({ ra, dec });
      updateFootprintHover({ ra, dec });
    } else {
      updateFootprintHover(null);
    }
  });

  osdEl.addEventListener("mouseleave", () => {
    if (state.viewMode === "2d") {
      updateFootprintHover(null);
    }
  });

  viewer.addHandler("canvas-click", (evt) => {
    if (state.viewMode !== "2d" || !evt.quick || !viewer.world.getItemCount()) return;
    const vpPt = viewer.viewport.pointFromPixel(evt.position);
    const imgPt = viewer.viewport.viewportToImageCoordinates(vpPt);
    const { ra, dec } = pixelToRaDec(imgPt.x, imgPt.y);
    const handled = handleSkyClick(ra, dec, {
      shiftKey: Boolean(evt.originalEvent?.shiftKey),
      ctrlKey: Boolean(evt.originalEvent?.ctrlKey || evt.originalEvent?.metaKey),
    });
    if (handled) {
      evt.preventDefaultAction = true;
    }
  });

  // --- SPA Page Navigation ---
  function pageFromHash(hash) {
    const h = String(hash || "").toLowerCase();
    if (h === "#/capturas" || h === "#capturas") return "captures";
    if (h === "#/estatisticas" || h === "#estatisticas" || h === "#/stats") return "stats";
    if (h === "#/sistema" || h === "#sistema") return "system";
    return "sky";
  }

  function isShareLinkHash(hash) {
    const h = String(hash || "");
    return /^#(?:ra=|dec=|fov=|mode=|overlays=)/i.test(h);
  }

  function navigateTo(page, { updateHash = true } = {}) {
    let target = page === "captures" || page === "stats" || page === "system" ? page : "sky";
    if (target === "system" && !state.auth.isAdmin) {
      target = "sky";
      updateHash = true;
    }
    state.currentPage = target;

    if (pageSky) pageSky.classList.toggle("hidden", target !== "sky");
    if (pageCaptures) pageCaptures.classList.toggle("hidden", target !== "captures");
    if (pageStats) pageStats.classList.toggle("hidden", target !== "stats");
    if (pageSystem) pageSystem.classList.toggle("hidden", target !== "system");

    if (navTabSky) navTabSky.classList.toggle("active", target === "sky");
    if (navTabCaptures) navTabCaptures.classList.toggle("active", target === "captures");
    if (navTabStats) navTabStats.classList.toggle("active", target === "stats");
    if (navTabSystem) navTabSystem.classList.toggle("active", target === "system");

    if (updateHash) {
      const desiredHash = PAGE_TO_HASH[target] || "#/mapa";
      if (target !== "sky" || !isShareLinkHash(window.location.hash)) {
        if (window.location.hash !== desiredHash) {
          window.history.replaceState(null, "", desiredHash);
        }
      }
    }

    if (capturesPage) {
      capturesPage.setActive(target === "captures");
    }

    if (target === "system" && state.auth.isAdmin) {
      pollHipsStatusOnce();
    }

    emitEvent("pagechange", target);

    if (target === "sky") {
      requestAnimationFrame(() => {
        window.dispatchEvent(new Event("resize"));
        if (viewer && viewer.world.getItemCount() > 0 && typeof viewer.forceRedraw === "function") {
          viewer.forceRedraw();
        }
        if (state.viewMode === "timelapse" && timelapseViewer) {
          timelapseViewer.resize();
        }
        redrawActiveOverlays();
      });
    } else if (state.viewMode === "timelapse" && timelapseViewer) {
      timelapseViewer.pause();
    }
  }

  if (navTabSky) navTabSky.addEventListener("click", () => navigateTo("sky"));
  if (navTabCaptures) navTabCaptures.addEventListener("click", () => navigateTo("captures"));
  if (navTabStats) navTabStats.addEventListener("click", () => navigateTo("stats"));
  if (navTabSystem) navTabSystem.addEventListener("click", () => navigateTo("system"));

  window.addEventListener("hashchange", () => {
    navigateTo(pageFromHash(window.location.hash), { updateHash: false });
    emitEvent("hashchange", window.location.hash);
  });

  // --- Captures Page Controller Wiring ---
  const capturesPage =
    window.CapturesPageController && pageCaptures
      ? new window.CapturesPageController({
          containerEl: pageCaptures,
          onViewOnMap: (cap) => {
            navigateTo("sky");
            requestAnimationFrame(() => centerOnCapture(cap));
          },
          onOpenLightbox: (cap) => openLightbox(cap),
          onOpenLayerConfig: (captureId) => {
            if (state.auth.isAdmin && photoConfig) {
              photoConfig.open(captureId || null);
            }
          },
          onOpenDuplicates: () => {
            if (state.auth.isAdmin && duplicateComparator) {
              duplicateComparator.open();
            }
          },
          onOpenOverlapsComparator: () => {
            if (duplicateComparator) duplicateComparator.openOverlaps();
          },
          onOpenUploadModal: () => openUploadModal(),
          onOpenBatchModal: () => openBatchModal(),
          onDeleteCapture: (cap, btnEl) => deleteCapture(cap, btnEl),
          onBatchDeleteCaptures: (ids) => deleteCapturesBatch(ids),
          onRetryFailed: async () => {
            await retryFailedCaptures();
          },
          onRefreshRequested: () => refreshAll(),
        })
      : null;

  function syncCapturesPage() {
    if (!capturesPage) return;
    capturesPage.update({
      captures: state.captures,
      stats: state.lastStats,
      catalog: state.catalog,
      isAdmin: state.auth.isAdmin,
      selectedCaptureId: state.selectedCaptureId,
      deletingCaptureIds: state.deletingCaptureIds,
      pendingOverlapsCount: state.pendingOverlapsCount,
      duplicateRemovableCount: state.duplicateRemovableCount,
    });
  }

  function centerOnCapture(cap) {
    if (!cap || cap.solvedRaDeg == null || cap.solvedDecDeg == null) return;
    state.footprintPicker.open = false;
    state.footprintPicker.multiSelectMode = false;
    state.footprintPicker.candidateIds = [];
    state.selectedCaptureId = cap.captureId;
    state.selectedCaptureIds = new Set([cap.captureId]);
    syncCapturesPage();
    redrawActiveOverlays();

    const fovDeg = Math.max(10, cap.solvedFovHorizontalDeg || 45);
    locateOnSky(cap.solvedRaDeg, cap.solvedDecDeg, fovDeg);
    showInspectPopup(
      cap.solvedRaDeg,
      cap.solvedDecDeg,
      cap.imageFileName && !/^input\./i.test(cap.imageFileName)
        ? cap.imageFileName
        : `Captura ${String(cap.captureId || "").slice(0, 8)}`
    );
  }

  // --- Offline Quick Celestial Search Wiring ---
  if (window.SkySearchController) {
    new window.SkySearchController({
      getCatalog: () => state.catalog,
      getCaptures: () => state.captures,
      formatRaHms,
      formatDecDms,
      onSelectTarget: (target) => {
        if (!target) return;
        state.footprintPicker.open = false;
        state.footprintPicker.multiSelectMode = false;
        state.footprintPicker.candidateIds = [];
        if (target.capture && target.capture.captureId) {
          state.selectedCaptureId = target.capture.captureId;
          state.selectedCaptureIds = new Set([target.capture.captureId]);
          syncCapturesPage();
        }
        navigateTo("sky");
        requestAnimationFrame(() => {
          locateOnSky(target.ra, target.dec, target.fov || 30);
          showInspectPopup(target.ra, target.dec, target.title || null);
          redrawActiveOverlays();
        });
      },
    });
  }

  // --- Lightbox for photo inspection ---
  const lightbox = document.getElementById("imageLightbox");
  const lightboxImg = document.getElementById("lightboxImg");
  const lightboxTitle = document.getElementById("lightboxTitle");
  const lightboxMeta = document.getElementById("lightboxMeta");
  const btnLightboxDelete = document.getElementById("btnLightboxDelete");
  let lightboxCurrentCap = null;
  let lightboxDeleteConfirmTimer = null;

  function resetLightboxDeleteBtn() {
    if (lightboxDeleteConfirmTimer) {
      clearTimeout(lightboxDeleteConfirmTimer);
      lightboxDeleteConfirmTimer = null;
    }
    if (!btnLightboxDelete) return;
    btnLightboxDelete.disabled = false;
    btnLightboxDelete.classList.remove("is-confirming");
    btnLightboxDelete.textContent = "🗑 Excluir";
  }

  function openLightbox(cap) {
    if (!cap) return;
    lightboxCurrentCap = cap;
    resetLightboxDeleteBtn();
    if (btnLightboxDelete) {
      btnLightboxDelete.classList.toggle("hidden", !state.auth.isAdmin);
    }
    const isTiff = /\.tiff?$/i.test(cap.imageFileName || "");
    const fileToShow = isTiff
      ? (cap.previewFileName || "preview_stretched.jpg")
      : (cap.imageFileName || cap.previewFileName || "preview_stretched.jpg");
    const label = cap.imageFileName && !/^input\./i.test(cap.imageFileName)
      ? cap.imageFileName
      : `Captura ${cap.captureId.slice(0, 8)}`;
    lightboxTitle.textContent = label;
    const parts = [];
    if (cap.solvedRaDeg != null && cap.solvedDecDeg != null) {
      parts.push(`RA ${formatRaHms(cap.solvedRaDeg)} • Dec ${formatDecDms(cap.solvedDecDeg)}`);
    }
    if (cap.solvedFovHorizontalDeg != null && cap.solvedFovVerticalDeg != null) {
      let fovText = `FOV ${cap.solvedFovHorizontalDeg.toFixed(1)}°×${cap.solvedFovVerticalDeg.toFixed(1)}°`;
      if (cap.skyAreaSqDeg != null && Number(cap.skyAreaSqDeg) > 0) {
        fovText += ` (${Number(cap.skyAreaSqDeg).toFixed(1)} deg²)`;
      }
      parts.push(fovText);
    } else if (cap.skyAreaSqDeg != null && Number(cap.skyAreaSqDeg) > 0) {
      parts.push(`${Number(cap.skyAreaSqDeg).toFixed(1)} deg²`);
    }
    if (cap.pixelScaleArcsec != null && Number(cap.pixelScaleArcsec) > 0) {
      parts.push(`${Number(cap.pixelScaleArcsec).toFixed(2)}"/px`);
    }
    if (cap.matchedStars != null) {
      parts.push(`${cap.matchedStars}★`);
    }
    if (cap.rmsErrorArcsec != null && Number.isFinite(Number(cap.rmsErrorArcsec))) {
      parts.push(`RMS ${Number(cap.rmsErrorArcsec).toFixed(2)}"`);
    }
    if (cap.totalIntegrationSec != null && cap.totalIntegrationSec > 0) {
      let expText = `Exp ${formatDuration(cap.totalIntegrationSec)}`;
      if (cap.frameCount > 0 && cap.singleExposureSec > 0) {
        expText += ` (${cap.frameCount}×${formatDuration(cap.singleExposureSec)})`;
      }
      parts.push(expText);
    }
    if (cap.iso != null && cap.iso > 0) {
      parts.push(`ISO ${cap.iso}`);
    }
    if (cap.fNumber != null && Number(cap.fNumber) > 0) {
      parts.push(`f/${Number(cap.fNumber).toFixed(1).replace(/\.0$/, "")}`);
    }
    if (cap.focalLengthMm != null && Number(cap.focalLengthMm) > 0) {
      parts.push(`${Number(cap.focalLengthMm).toFixed(1).replace(/\.0$/, "")} mm`);
    }
    if (cap.imageWidth > 0 && cap.imageHeight > 0) {
      let dimText = `${cap.imageWidth}×${cap.imageHeight}`;
      if (cap.megapixels != null && Number(cap.megapixels) > 0) {
        dimText += ` (${Number(cap.megapixels).toFixed(1)} MP)`;
      }
      parts.push(dimText);
    }
    const fileParts = [];
    if (cap.fileFormat) fileParts.push(cap.fileFormat);
    if (cap.fileSizeBytes != null && Number(cap.fileSizeBytes) > 0) {
      fileParts.push(formatBytes(Number(cap.fileSizeBytes)));
    }
    if (fileParts.length) {
      parts.push(fileParts.join(" • "));
    }
    lightboxMeta.textContent = parts.join("  |  ") || cap.status;
    lightboxImg.src = `/captures/${encodeURIComponent(cap.captureId)}/${encodeURIComponent(fileToShow)}`;
    lightbox.classList.remove("hidden");
    emitEvent("lightbox:open", cap);
  }

  function closeLightbox() {
    lightboxCurrentCap = null;
    resetLightboxDeleteBtn();
    lightbox.classList.add("hidden");
    lightboxImg.src = "";
    emitEvent("lightbox:close");
  }

  if (btnLightboxDelete) {
    btnLightboxDelete.addEventListener("click", async () => {
      const cap = lightboxCurrentCap;
      if (!state.auth.isAdmin || !cap || state.deletingCaptureIds.has(cap.captureId)) return;
      if (!lightboxDeleteConfirmTimer) {
        btnLightboxDelete.classList.add("is-confirming");
        btnLightboxDelete.textContent = "Confirmar exclusão?";
        lightboxDeleteConfirmTimer = window.setTimeout(() => {
          resetLightboxDeleteBtn();
        }, 4500);
        return;
      }
      resetLightboxDeleteBtn();
      const deleted = await deleteCapture(cap, btnLightboxDelete);
      if (deleted && lightboxCurrentCap && lightboxCurrentCap.captureId === cap.captureId) {
        closeLightbox();
      }
    });
  }

  document.getElementById("btnCloseLightbox").addEventListener("click", closeLightbox);
  lightbox.addEventListener("click", (e) => {
    if (e.target === lightbox) closeLightbox();
  });

  // --- Admin Auth UI & Strict Role Guarding ---
  const authModal = document.getElementById("authModal");
  const authModalTitle = document.getElementById("authModalTitle");
  const authModalSubtitle = document.getElementById("authModalSubtitle");
  const authSetupNotice = document.getElementById("authSetupNotice");
  const authForm = document.getElementById("authForm");
  const authSetupTokenGroup = document.getElementById("authSetupTokenGroup");
  const authSetupToken = document.getElementById("authSetupToken");
  const authPasswordLabel = document.getElementById("authPasswordLabel");
  const authPassword = document.getElementById("authPassword");
  const authConfirmGroup = document.getElementById("authConfirmGroup");
  const authConfirmPassword = document.getElementById("authConfirmPassword");
  const authStatus = document.getElementById("authStatus");
  const btnAuthSubmit = document.getElementById("btnAuthSubmit");

  function isLoopbackHost() {
    const h = String(window.location.hostname || "").toLowerCase();
    return h === "localhost" || h === "127.0.0.1" || h === "::1" || h === "[::1]";
  }

  function openAuthModal(mode = null) {
    if (!authModal) return;
    const isSetup = mode === "setup" || (mode !== "login" && state.auth.setupRequired);
    authStatus.textContent = "";
    authForm.reset();

    if (isSetup) {
      const needToken = !isLoopbackHost();
      authModalTitle.textContent = "Configuração Inicial do Administrador";
      authModalSubtitle.textContent = "Crie a senha de administrador (mín. 10 caracteres) para liberar upload, camadas e diagnóstico";
      authPasswordLabel.textContent = "Nova Senha de Administrador (mín. 10 caracteres)";
      authPassword.setAttribute("autocomplete", "new-password");
      authPassword.minLength = 10;
      authSetupNotice.classList.remove("hidden");
      authConfirmGroup.classList.remove("hidden");
      authConfirmPassword.required = true;
      authConfirmPassword.minLength = 10;
      if (authSetupTokenGroup) authSetupTokenGroup.classList.toggle("hidden", !needToken);
      if (authSetupToken) authSetupToken.required = needToken;
      btnAuthSubmit.textContent = "Definir Senha e Entrar";
    } else {
      authModalTitle.textContent = "Acesso Administrativo";
      authModalSubtitle.textContent = "Entre com a senha de administrador para gerenciar capturas, camadas e sistema";
      authPasswordLabel.textContent = "Senha de Administrador";
      authPassword.setAttribute("autocomplete", "current-password");
      authPassword.removeAttribute("minlength");
      authSetupNotice.classList.add("hidden");
      authConfirmGroup.classList.add("hidden");
      authConfirmPassword.required = false;
      if (authSetupTokenGroup) authSetupTokenGroup.classList.add("hidden");
      if (authSetupToken) authSetupToken.required = false;
      btnAuthSubmit.textContent = "Entrar";
    }

    authModal.classList.remove("hidden");
    requestAnimationFrame(() => (isSetup && !isLoopbackHost() && authSetupToken ? authSetupToken : authPassword).focus());
  }

  function closeAuthModal() {
    if (!authModal) return;
    authModal.classList.add("hidden");
    authStatus.textContent = "";
  }

  document.getElementById("btnCloseAuthModal").addEventListener("click", closeAuthModal);
  document.getElementById("btnCancelAuth").addEventListener("click", closeAuthModal);
  authModal.addEventListener("click", (e) => {
    if (e.target === authModal) closeAuthModal();
  });

  if (setupBannerPill) {
    setupBannerPill.addEventListener("click", () => openAuthModal("setup"));
  }

  if (btnAuthAction) {
    btnAuthAction.addEventListener("click", () => {
      if (state.auth.isAdmin) {
        navigateTo("system");
      } else if (state.auth.setupRequired) {
        openAuthModal("setup");
      } else {
        openAuthModal("login");
      }
    });
  }

  function applyAuthUi() {
    const isAdmin = state.auth.isAdmin === true;
    const setupRequired = state.auth.setupRequired === true;

    document.querySelectorAll(".admin-only").forEach((el) => {
      el.classList.toggle("hidden", !isAdmin);
    });

    if (setupBannerPill) {
      setupBannerPill.classList.toggle("hidden", isAdmin || !setupRequired);
    }

    if (btnAuthAction) {
      btnAuthAction.classList.remove("is-admin", "is-setup");
      if (isAdmin) {
        btnAuthAction.textContent = "🔓 Admin";
        btnAuthAction.classList.add("is-admin");
        btnAuthAction.title = "Sessão administrativa ativa — abrir painel Sistema";
      } else if (setupRequired) {
        btnAuthAction.textContent = "🔐 Configurar Admin";
        btnAuthAction.classList.add("is-setup");
        btnAuthAction.title = "Configurar senha inicial de administrador";
      } else {
        btnAuthAction.textContent = "🔒 Admin";
        btnAuthAction.title = "Entrar como administrador";
      }
    }

    if (!isAdmin) {
      state.pendingOverlapsCount = 0;
      state.duplicateRemovableCount = 0;
      if (overlapCountBadge) overlapCountBadge.classList.add("hidden");
      if (duplicateCountBadge) duplicateCountBadge.classList.add("hidden");
      if (state.currentPage === "system") {
        navigateTo("sky");
      }
      // Close any admin-only modals if session expired or logged out
      if (photoConfig && photoConfig.isOpen) photoConfig.close();
      if (duplicateComparator && duplicateComparator.isOpen) duplicateComparator.close();
      const upModal = document.getElementById("uploadModal");
      if (upModal) upModal.classList.add("hidden");
      const bModal = document.getElementById("batchModal");
      if (bModal && !state.batchUploading) bModal.classList.add("hidden");
    }

    if (state.footprintPicker.open) {
      renderFootprintInspectPopup();
    }

    syncCapturesPage();
  }

  async function fetchAuthStatus() {
    try {
      const res = await fetch("/api/auth/status");
      if (res.ok) {
        const data = await res.json();
        state.auth.setupRequired = Boolean(data.setupRequired);
        state.auth.isAdmin = Boolean(data.isAdmin);
        state.auth.loaded = true;
      }
    } catch {
      state.auth.loaded = true;
    }
    applyAuthUi();
  }

  authForm.addEventListener("submit", async (e) => {
    e.preventDefault();
    const pwd = authPassword.value || "";
    const isSetup = state.auth.setupRequired === true;

    if (isSetup) {
      if (!isLoopbackHost() && authSetupToken && !authSetupToken.value.trim()) {
        authStatus.textContent = "Informe o código de configuração exibido no servidor.";
        authSetupToken.focus();
        return;
      }
      if (pwd.length < 10) {
        authStatus.textContent = "A nova senha de administrador deve ter pelo menos 10 caracteres.";
        return;
      }
      if (pwd !== (authConfirmPassword.value || "")) {
        authStatus.textContent = "A confirmação de senha não confere.";
        return;
      }
    } else if (!pwd.length) {
      authStatus.textContent = "Informe a senha de administrador.";
      return;
    }

    btnAuthSubmit.disabled = true;
    authStatus.textContent = isSetup ? "Salvando senha inicial..." : "Verificando credenciais...";

    try {
      const endpoint = isSetup ? "/api/auth/setup" : "/api/auth/login";
      const payload = isSetup
        ? { password: pwd, setupToken: (authSetupToken?.value || "").trim() || undefined }
        : { password: pwd };
      const res = await fetch(endpoint, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(payload),
      });

      const body = await res.json().catch(() => ({}));
      if (!res.ok) {
        authStatus.textContent = body.error || `Falha na autenticação (HTTP ${res.status}).`;
        return;
      }

      state.auth.setupRequired = Boolean(body.setupRequired);
      state.auth.isAdmin = Boolean(body.isAdmin);
      state.lastCompletedCount = -1; // Force overlap/tile sync on elevation
      closeAuthModal();
      applyAuthUi();
      emitEvent("authchange", state.auth);
      await refreshAll();

      upsertToast("auth_ok", {
        kind: "ok",
        title: isSetup ? "Senha de administrador configurada" : "Sessão administrativa iniciada",
        detail: "Gerenciamento de capturas, camadas e sistema liberado.",
        autoHideMs: 4000,
      });
    } catch (err) {
      authStatus.textContent = err?.message || "Erro de rede ao autenticar.";
    } finally {
      btnAuthSubmit.disabled = false;
    }
  });

  // --- Admin Actions: Delete, Retry, Process Pending, System Dashboard ---
  async function deleteCapture(cap, btnEl = null) {
    if (!state.auth.isAdmin || !cap || state.deletingCaptureIds.has(cap.captureId)) return false;
    state.deletingCaptureIds.add(cap.captureId);
    syncCapturesPage();
    if (btnEl) {
      btnEl.disabled = true;
      btnEl.textContent = "Excluindo...";
    }

    try {
      const res = await fetch(`/api/captures/${encodeURIComponent(cap.captureId)}`, {
        method: "DELETE",
        credentials: "same-origin",
        cache: "no-store",
      });
      if (res.status === 401) {
        await fetchAuthStatus();
        upsertToast("delete_auth", {
          kind: "err",
          title: "Sessão expirada",
          detail: "Faça login novamente como administrador para excluir capturas.",
          autoHideMs: 5000,
        });
        return false;
      }
      if (!res.ok) {
        let errDetail = `Erro HTTP ${res.status}`;
        try {
          const body = await res.json();
          if (body && body.error) errDetail = body.error;
        } catch {}
        upsertToast("delete_err", {
          kind: "err",
          title: "Falha ao excluir captura",
          detail: errDetail,
          autoHideMs: 5000,
        });
        return false;
      }

      const wasCompleted = cap.status === "COMPLETED";
      // Immediately remove from local state so the UI updates right away even if reprocess fails
      state.captures = state.captures.filter((c) => c.captureId !== cap.captureId);
      state.selectedCaptureIds.delete(cap.captureId);
      if (state.selectedCaptureId === cap.captureId) {
        state.selectedCaptureId = state.selectedCaptureIds.values().next().value || null;
      }
      if (state.footprintPicker.open) {
        state.footprintPicker.candidateIds = state.footprintPicker.candidateIds.filter(
          (id) => id !== cap.captureId
        );
        if (!state.footprintPicker.candidateIds.length) {
          closeFootprintPicker(false);
        } else {
          renderFootprintInspectPopup();
        }
      }
      syncCapturesPage();
      redrawActiveOverlays();

      const remainingCompleted = state.captures.filter((c) => c.status === "COMPLETED").length;

      if (wasCompleted) {
        await requestMosaicReprocess("Exclusão", {
          initialTitle: remainingCompleted > 0
            ? "Foto removida — atualizando mosaico..."
            : "Última foto removida — limpando mosaico...",
          initialDetail: remainingCompleted > 0
            ? `Reconstruindo mosaico com ${remainingCompleted} foto(s) restante(s)...`
            : "Removendo tiles antigos...",
        });
      } else {
        upsertToast("delete_ok", {
          kind: "ok",
          title: "Captura excluída",
          detail: cap.imageFileName || cap.captureId.slice(0, 8),
          autoHideMs: 3500,
        });
      }
      await refreshAll();
      return true;
    } catch (err) {
      upsertToast("delete_err", {
        kind: "err",
        title: "Erro de rede ao excluir captura",
        detail: err?.message || "Tente novamente.",
        autoHideMs: 5000,
      });
      return false;
    } finally {
      state.deletingCaptureIds.delete(cap.captureId);
      syncCapturesPage();
      if (btnEl && document.body.contains(btnEl)) {
        btnEl.disabled = false;
        btnEl.textContent = btnEl === btnLightboxDelete
          ? "🗑 Excluir"
          : btnEl.classList.contains("btn-fp-delete-one")
            ? "🗑"
            : "Excluir";
      }
    }
  }

  async function deleteCapturesBatch(ids) {
    if (!state.auth.isAdmin || !Array.isArray(ids) || ids.length === 0) return false;
    const validIds = ids.filter((id) => typeof id === "string" && id.length > 0 && !state.deletingCaptureIds.has(id));
    if (validIds.length === 0) return false;

    for (const id of validIds) state.deletingCaptureIds.add(id);
    syncCapturesPage();

    try {
      const res = await fetch("/api/captures/delete-batch", {
        method: "POST",
        credentials: "same-origin",
        cache: "no-store",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ captureIds: validIds, reprocess: true }),
      });

      if (res.status === 401) {
        await fetchAuthStatus();
        upsertToast("delete_auth", {
          kind: "err",
          title: "Sessão expirada",
          detail: "Faça login novamente como administrador para excluir capturas.",
          autoHideMs: 5000,
        });
        return false;
      }

      const body = await res.json().catch(() => ({}));
      if (!res.ok) {
        upsertToast("delete_err", {
          kind: "err",
          title: "Falha ao excluir lote",
          detail: body?.error || `Erro HTTP ${res.status}`,
          autoHideMs: 5000,
        });
        return false;
      }

      const deletedSet = new Set(Array.isArray(body.deletedIds) ? body.deletedIds : validIds);
      state.captures = state.captures.filter((c) => !deletedSet.has(c.captureId));
      for (const id of deletedSet) state.selectedCaptureIds.delete(id);
      if (state.selectedCaptureId && deletedSet.has(state.selectedCaptureId)) {
        state.selectedCaptureId = state.selectedCaptureIds.values().next().value || null;
      }
      syncCapturesPage();
      redrawActiveOverlays();

      const deletedCount = Number(body.deletedCount || deletedSet.size);
      if (body.reprocessing) {
        state.trackedReprocessJobId = body.reprocessJobId || -1;
        state.reprocessActionLabel = "Exclusão";
        setReprocessButtonBusy(true, "Reprocessando...");
        upsertToast("reprocess", {
          kind: "info",
          title: `${deletedCount} captura(s) excluída(s) — atualizando mosaico...`,
          detail: body.reprocessStatus?.phase || "Reconstruindo mosaico uma única vez em segundo plano...",
          progress: "indeterminate",
          busy: true,
        });
      } else {
        upsertToast("delete_ok", {
          kind: "ok",
          title: `${deletedCount} captura(s) excluída(s)`,
          detail: "Lista atualizada sem necessidade de reconstruir o mosaico.",
          autoHideMs: 3500,
        });
      }
      await refreshAll();
      return true;
    } catch (err) {
      upsertToast("delete_err", {
        kind: "err",
        title: "Erro de rede ao excluir lote",
        detail: err?.message || "Tente novamente.",
        autoHideMs: 5000,
      });
      return false;
    } finally {
      for (const id of validIds) state.deletingCaptureIds.delete(id);
      syncCapturesPage();
    }
  }

  async function retryFailedCaptures() {
    if (!state.auth.isAdmin) return;
    try {
      const res = await fetch("/api/captures/retry-failed", { method: "POST" });
      if (res.status === 401) {
        await fetchAuthStatus();
        return;
      }
      if (!res.ok) {
        upsertToast("retry_err", {
          kind: "err",
          title: "Erro ao reenfileirar falhas",
          detail: `HTTP ${res.status}`,
          autoHideMs: 5000,
        });
        return;
      }
      const data = await res.json().catch(() => ({}));
      upsertToast("retry_ok", {
        kind: "info",
        title: "Capturas com falha reenfileiradas",
        detail: `${data.queued ?? 0} de ${data.total_failed ?? 0} enviadas ao motor científico.`,
        autoHideMs: 4000,
      });
      await refreshAll();
    } catch (err) {
      upsertToast("retry_err", {
        kind: "err",
        title: "Erro de rede ao reenfileirar falhas",
        detail: err?.message || "Tente novamente.",
        autoHideMs: 5000,
      });
    }
  }

  async function processPendingCaptures() {
    if (!state.auth.isAdmin) return;
    const btn = document.getElementById("btnProcessPending");
    if (btn) btn.disabled = true;
    try {
      const res = await fetch("/api/captures/process-pending", { method: "POST" });
      if (res.status === 401) {
        await fetchAuthStatus();
        return;
      }
      if (!res.ok) {
        upsertToast("proc_pending_err", {
          kind: "err",
          title: "Motor Python indisponível",
          detail: "Não foi possível processar a fila pendente.",
          autoHideMs: 5000,
        });
        return;
      }
      upsertToast("proc_pending_ok", {
        kind: "info",
        title: "Processamento de fila acionado",
        detail: "Verificando capturas pendentes no motor científico.",
        autoHideMs: 3500,
      });
      await refreshAll();
    } catch (err) {
      upsertToast("proc_pending_err", {
        kind: "err",
        title: "Erro ao processar pendentes",
        detail: err?.message || "Tente novamente.",
        autoHideMs: 5000,
      });
    } finally {
      if (btn) btn.disabled = false;
    }
  }

  function renderLanUrls(urls) {
    const container = document.getElementById("lanUrls");
    if (!container) return;
    const list = Array.isArray(urls) && urls.length ? urls : [window.location.origin];
    container.innerHTML = "";
    for (const url of list) {
      const row = document.createElement("div");
      row.className = "lan-url-row";

      const span = document.createElement("span");
      span.className = "lan-url-text";
      span.textContent = url;

      const copyBtn = document.createElement("button");
      copyBtn.type = "button";
      copyBtn.className = "btn-mini";
      copyBtn.textContent = "Copiar";
      copyBtn.addEventListener("click", async () => {
        let copied = false;
        if (navigator.clipboard && navigator.clipboard.writeText) {
          try {
            await navigator.clipboard.writeText(url);
            copied = true;
          } catch {}
        }
        if (!copied) {
          const ta = document.createElement("textarea");
          ta.value = url;
          ta.style.position = "fixed";
          ta.style.opacity = "0";
          document.body.appendChild(ta);
          ta.select();
          try {
            copied = document.execCommand("copy");
          } catch {}
          document.body.removeChild(ta);
        }
        copyBtn.textContent = copied ? "Copiado!" : "Falhou";
        setTimeout(() => {
          if (document.body.contains(copyBtn)) copyBtn.textContent = "Copiar";
        }, 1600);
      });

      row.appendChild(span);
      row.appendChild(copyBtn);
      container.appendChild(row);
    }
  }

  function renderSystemDashboard(st, reprocessRunning) {
    const rs = st.reprocessStatus || null;
    const engineBadge = document.getElementById("sysEngineBadge");
    if (engineBadge) {
      if (st.pythonEngineOnline === false) {
        engineBadge.textContent = "Motor Python Offline";
        engineBadge.className = "hw-badge hw-badge-err";
      } else if (reprocessRunning || st.engineBusy) {
        engineBadge.textContent = "Processando";
        engineBadge.className = "hw-badge hw-badge-warn";
      } else {
        engineBadge.textContent = "Python Online";
        engineBadge.className = "hw-badge hw-badge-gpu";
      }
    }

    const activeJobEl = document.getElementById("sysActiveJob");
    if (activeJobEl) {
      activeJobEl.textContent = st.activeJob || (reprocessRunning ? "REPROCESS_MOSAIC" : "Ocioso");
    }

    const phaseEl = document.getElementById("sysPhase");
    if (phaseEl) {
      if (st.pythonEngineOnline === false) {
        phaseEl.textContent = "Sem conexão com o motor científico Python";
      } else if (reprocessRunning) {
        phaseEl.textContent = rs?.phase || "Reconstruindo mosaico...";
      } else if (st.processingCaptures > 0) {
        phaseEl.textContent = `Resolvendo ${st.processingCaptures} captura(s) na fila`;
      } else {
        phaseEl.textContent = "Pronto";
      }
    }

    const setTxt = (id, val) => {
      const el = document.getElementById(id);
      if (el) el.textContent = val;
    };
    setTxt("sysStatTotal", String(st.totalCaptures ?? 0));
    setTxt("sysStatCompleted", String(st.completedCaptures ?? 0));
    setTxt("sysStatProcessing", String(st.processingCaptures ?? 0));
    setTxt("sysStatFailed", String(st.failedCaptures ?? 0));
    setTxt("sysStatMissingExposure", String(st.missingExposureCaptures ?? 0));
    setTxt("sysStatIntegration", formatDuration(st.totalIntegrationSec));
    setTxt("sysStatCoverage", `${Number(st.skyCoveragePct || 0).toFixed(3)}%`);
    setTxt("sysStatCoverageDeg", `${Number(st.skyCoverageSqDeg || 0).toFixed(2)} deg²`);
    setTxt("sysStatChunks", String(st.activeChunks ?? 0));
    setTxt("sysStatMosaicVersion", `v${st.mosaicVersion ?? 0}`);

    const retryBtn = document.getElementById("btnRetryFailed");
    if (retryBtn) {
      if (st.failedCaptures > 0) {
        retryBtn.textContent = `Re-resolver Falhas (${st.failedCaptures})`;
        retryBtn.classList.remove("hidden");
      } else {
        retryBtn.classList.add("hidden");
      }
    }

    renderLanUrls(st.localLanUrls);
    renderHardwareStatus(st.hardware, st.pythonEngineOnline);
  }

  // System Dashboard event listeners
  const btnSystemRefresh = document.getElementById("btnSystemRefresh");
  if (btnSystemRefresh) {
    btnSystemRefresh.addEventListener("click", () => {
      refreshAll();
    });
  }

  const btnProcessPending = document.getElementById("btnProcessPending");
  if (btnProcessPending) {
    btnProcessPending.addEventListener("click", () => processPendingCaptures());
  }

  const btnRetryFailed = document.getElementById("btnRetryFailed");
  if (btnRetryFailed) {
    btnRetryFailed.addEventListener("click", () => retryFailedCaptures());
  }

  if (btnReprocess) {
    btnReprocess.addEventListener("click", async () => {
      if (!state.auth.isAdmin || btnReprocess.disabled) return;
      await requestMosaicReprocess("Reprocessamento", {
        initialTitle: "Reprocessando mosaico...",
        initialDetail: "Reconstruindo todas as fotos integradas e atualizando os tiles...",
      });
    });
  }

  const changePasswordForm = document.getElementById("changePasswordForm");
  const changePasswordStatus = document.getElementById("changePasswordStatus");
  if (changePasswordForm) {
    changePasswordForm.addEventListener("submit", async (e) => {
      e.preventDefault();
      if (!state.auth.isAdmin) return;
      const curPwd = document.getElementById("currentPassword").value || "";
      const newPwd = document.getElementById("newPassword").value || "";
      const confPwd = document.getElementById("confirmNewPassword").value || "";

      if (newPwd.length < 10) {
        changePasswordStatus.textContent = "A nova senha deve ter pelo menos 10 caracteres.";
        return;
      }
      if (newPwd !== confPwd) {
        changePasswordStatus.textContent = "A confirmação da nova senha não confere.";
        return;
      }

      changePasswordStatus.textContent = "Atualizando senha...";
      try {
        const res = await fetch("/api/auth/change-password", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ currentPassword: curPwd, newPassword: newPwd }),
        });
        if (res.status === 401) {
          const body = await res.json().catch(() => ({}));
          changePasswordStatus.textContent = body.error || "Senha atual incorreta ou sessão expirada.";
          return;
        }
        const body = await res.json().catch(() => ({}));
        if (!res.ok) {
          changePasswordStatus.textContent = body.error || `Erro HTTP ${res.status}`;
          return;
        }
        changePasswordForm.reset();
        changePasswordStatus.textContent = "Senha alterada com sucesso!";
        upsertToast("pwd_changed", {
          kind: "ok",
          title: "Senha do administrador atualizada",
          detail: "Sessões anteriores em outros dispositivos foram invalidadas.",
          autoHideMs: 4500,
        });
      } catch (err) {
        changePasswordStatus.textContent = err?.message || "Erro de rede.";
      }
    });
  }

  const btnLogoutAdmin = document.getElementById("btnLogoutAdmin");
  if (btnLogoutAdmin) {
    btnLogoutAdmin.addEventListener("click", async () => {
      try {
        const res = await fetch("/api/auth/logout", { method: "POST" });
        const data = await res.json().catch(() => ({}));
        state.auth.isAdmin = false;
        if (typeof data.setupRequired === "boolean") {
          state.auth.setupRequired = data.setupRequired;
        }
      } catch {
        state.auth.isAdmin = false;
      }
      state.lastCompletedCount = -1;
      applyAuthUi();
      emitEvent("authchange", state.auth);
      navigateTo("sky");
      await refreshAll();
      upsertToast("logout_ok", {
        kind: "info",
        title: "Sessão administrativa encerrada",
        detail: "Modo visitante público ativo.",
        autoHideMs: 3500,
      });
    });
  }

  // --- HiPS / HEALPix Export (Admin) ---
  const btnExportHips = document.getElementById("btnExportHips");
  const hipsStatusBox = document.getElementById("hipsStatusBox");
  const hipsStatusTitle = document.getElementById("hipsStatusTitle");
  const hipsStatusMeta = document.getElementById("hipsStatusMeta");
  const hipsProgressFill = document.getElementById("hipsProgressFill");
  const hipsStatusPhase = document.getElementById("hipsStatusPhase");
  const hipsOpenLink = document.getElementById("hipsOpenLink");
  let hipsPollTimer = null;

  function renderHipsStatus(data) {
    if (!hipsStatusBox || !data) return;
    const st = String(data.state || "idle").toLowerCase();
    if (st === "idle") {
      hipsStatusBox.classList.add("hidden");
      if (btnExportHips) btnExportHips.disabled = false;
      return;
    }
    hipsStatusBox.classList.remove("hidden");
    const pct = Math.max(0, Math.min(100, Math.round(Number(data.progressPct ?? (st === "completed" ? 100 : 0)))));
    if (hipsProgressFill) {
      hipsProgressFill.style.width = `${pct}%`;
      hipsProgressFill.classList.toggle("indeterminate", st === "running" && pct <= 2);
    }
    if (hipsStatusTitle) {
      hipsStatusTitle.textContent =
        st === "running"
          ? `Exportando HiPS (${pct}%)`
          : st === "completed"
            ? "Exportação HiPS concluída"
            : "Erro na exportação HiPS";
    }
    const metaParts = [];
    if (data.maxOrder != null) metaParts.push(`Order ${data.maxOrder}`);
    if (data.tileCount != null) metaParts.push(`${data.tileCount} tiles`);
    if (hipsStatusMeta) hipsStatusMeta.textContent = metaParts.join(" • ");
    if (hipsStatusPhase) {
      hipsStatusPhase.textContent =
        st === "error"
          ? (data.errorMessage || "Falha inesperada na geração HiPS.")
          : (data.phase || (st === "completed" ? "Pronto para abrir em /hips/index.html" : "Gerando pirâmide HEALPix..."));
    }
    if (hipsOpenLink) hipsOpenLink.classList.toggle("hidden", st !== "completed");
    if (btnExportHips) btnExportHips.disabled = st === "running";
  }

  function stopHipsPolling() {
    if (hipsPollTimer) {
      clearTimeout(hipsPollTimer);
      hipsPollTimer = null;
    }
  }

  async function pollHipsStatusOnce() {
    const res = await window.SkyUtil.fetchJson("/api/mosaic/export-hips/status", { cache: "no-store" });
    if (res.notFound || !res.ok || !res.data) return null;
    renderHipsStatus(res.data);
    if (String(res.data.state || "").toLowerCase() === "running") {
      stopHipsPolling();
      hipsPollTimer = setTimeout(pollHipsStatusOnce, 1500);
    }
    return res.data;
  }

  if (btnExportHips) {
    btnExportHips.addEventListener("click", async () => {
      if (!state.auth.isAdmin || btnExportHips.disabled) return;
      btnExportHips.disabled = true;
      const res = await window.SkyUtil.fetchJson("/api/mosaic/export-hips", { method: "POST" });
      if (res.status === 401) {
        btnExportHips.disabled = false;
        await fetchAuthStatus();
        return;
      }
      if (res.notFound) {
        btnExportHips.disabled = false;
        upsertToast("hips_unavail", {
          kind: "warn",
          title: "Exportação HiPS indisponível",
          detail: "Este servidor ainda não habilitou o endpoint /api/mosaic/export-hips.",
          autoHideMs: 5000,
        });
        return;
      }
      if (!res.ok) {
        btnExportHips.disabled = false;
        upsertToast("hips_err", {
          kind: "err",
          title: "Falha ao iniciar exportação HiPS",
          detail: window.SkyUtil.friendlyHttpError(res.status, res.error),
          autoHideMs: 6000,
        });
        return;
      }
      renderHipsStatus({ state: "running", phase: "Enfileirado no motor científico...", progressPct: 2 });
      upsertToast("hips_start", {
        kind: "info",
        title: "Exportação HiPS iniciada",
        detail: "Gerando tiles HEALPix em segundo plano...",
        autoHideMs: 4000,
      });
      stopHipsPolling();
      hipsPollTimer = setTimeout(pollHipsStatusOnce, 1200);
    });
  }

  // --- Main Polling & Data Sync (with AbortController in-flight guard) ---
  let refreshAbortCtrl = null;
  let statsAbortCtrl = null;

  async function loadDeepSkyCatalogOnce() {
    if (state.catalogLoadedFromEndpoint) return;
    const res = await window.SkyUtil.fetchJson("/api/catalog/deepsky");
    if (res.ok && res.data && (Array.isArray(res.data.objects) || Array.isArray(res.data.constellations))) {
      state.catalog = res.data;
      state.catalogLoadedFromEndpoint = true;
      emitEvent("catalog", state.catalog);
      redrawActiveOverlays();
    }
  }

  function applyStatsPayload(st, capsLenForBadge = null) {
    if (!st) return { shouldRefreshOverlaps: false };
    state.lastStats = st;
    const rs = st.reprocessStatus || null;
    const reprocessRunning =
      st.activeJob === "REPROCESS_MOSAIC" ||
      (rs && (rs.state === "queued" || rs.state === "running"));

    if (topSkySummary) {
      const count = st.completedCaptures ?? 0;
      const cov = Number(st.skyCoveragePct || 0).toFixed(3);
      topSkySummary.textContent = `${count} ${count === 1 ? "foto" : "fotos"} • ${cov}% do céu`;
    }
    if (navCapturesCount) {
      navCapturesCount.textContent = String(
        capsLenForBadge != null ? capsLenForBadge : (state.captures.length || st.completedCaptures || 0)
      );
    }

    if (navSystemDot) {
      navSystemDot.className = "system-dot " + (
        st.pythonEngineOnline === false
          ? "offline"
          : (reprocessRunning || st.engineBusy || (st.processingCaptures || 0) > 0)
            ? "busy"
            : "online"
      );
    }

    let shouldRefreshOverlaps = false;
    let reprocessJustCompleted = false;

    if (state.auth.isAdmin) {
      renderSystemDashboard(st, reprocessRunning);

      if (st.pythonEngineOnline === false) {
        if (state.trackedReprocessJobId !== null) {
          state.trackedReprocessJobId = null;
          upsertToast("reprocess", {
            kind: "err",
            title: "Motor científico Python offline",
            detail: "Não foi possível concluir o reprocessamento do mosaico.",
            autoHideMs: 7000,
          });
        }
        setReprocessButtonBusy(false);
      } else if (reprocessRunning) {
        setReprocessButtonBusy(true, "Reprocessando...");
        if (rs && rs.jobId && state.trackedReprocessJobId === null) {
          state.trackedReprocessJobId = rs.jobId;
        }
        const pct =
          rs && rs.totalCaptures > 0 && rs.state === "running"
            ? Math.min(96, Math.round((rs.processedCaptures / rs.totalCaptures) * 85) + 8)
            : "indeterminate";
        upsertToast("reprocess", {
          kind: "info",
          title: state.reprocessActionLabel === "Exclusão"
            ? "Atualizando mosaico após exclusão..."
            : state.reprocessActionLabel === "Camadas"
              ? "Aplicando configuração de camadas..."
              : "Reprocessando mosaico...",
          detail: rs?.phase || "Reconstruindo chunks e pirâmide de tiles...",
          progress: pct,
          busy: true,
        });
      } else {
        if (!state.reprocessRequested) {
          setReprocessButtonBusy(false);
        }

        if (
          rs &&
          state.trackedReprocessJobId !== null &&
          (state.trackedReprocessJobId === -1 || rs.jobId >= state.trackedReprocessJobId) &&
          rs.jobId > state.lastNotifiedReprocessJobId
        ) {
          if (rs.state === "completed") {
            state.lastNotifiedReprocessJobId = rs.jobId;
            state.trackedReprocessJobId = null;
            reprocessJustCompleted = true;

            const covPct = Number(rs.skyCoveragePct ?? st.skyCoveragePct ?? 0).toFixed(2);
            const detailParts = [];
            if (rs.processedCaptures > 0) {
              detailParts.push(`${rs.processedCaptures} foto(s) no mosaico • ${covPct}% do céu`);
            } else {
              detailParts.push("Nenhuma foto visível no mosaico.");
            }
            if (rs.skippedCaptures > 0) {
              detailParts.push(`${rs.skippedCaptures} ignorada(s)`);
            }
            upsertToast("reprocess", {
              kind: "ok",
              title: state.reprocessActionLabel === "Exclusão"
                ? "Mosaico atualizado após exclusão!"
                : "Mosaico reprocessado com sucesso!",
              detail: detailParts.join(" • "),
              progress: 100,
              autoHideMs: 5000,
            });
            state.reprocessActionLabel = "Reprocessamento";
          } else if (rs.state === "error") {
            state.lastNotifiedReprocessJobId = rs.jobId;
            state.trackedReprocessJobId = null;
            upsertToast("reprocess", {
              kind: "err",
              title: "Erro ao reprocessar mosaico",
              detail: rs.errorMessage || "Ocorreu uma falha inesperada no motor científico.",
              autoHideMs: 8000,
            });
            state.reprocessActionLabel = "Reprocessamento";
          }
        }
      }
    }

    const isInitial = state.lastCompletedCount === -1;
    const mosaicVer = Number(st.mosaicVersion || 0);
    const versionChanged =
      !isInitial &&
      mosaicVer > 0 &&
      mosaicVer !== state.lastMosaicVersion;
    const completedChanged =
      !isInitial && st.completedCaptures !== state.lastCompletedCount;

    if (state.auth.isAdmin && (isInitial || completedChanged || reprocessJustCompleted)) {
      shouldRefreshOverlaps = true;
    }

    if (mosaicVer > 0) {
      state.lastMosaicVersion = mosaicVer;
    }
    state.lastCompletedCount = st.completedCaptures;

    if (reprocessJustCompleted) {
      reloadMosaicPreservingView(rs?.mosaicVersion || mosaicVer || Date.now(), true);
      emitEvent("mosaicversion", state.lastMosaicVersion);
    } else if (!reprocessRunning) {
      if (versionChanged || (completedChanged && st.completedCaptures >= 0)) {
        reloadMosaicPreservingView(mosaicVer || Date.now(), st.completedCaptures === 0);
        emitEvent("mosaicversion", state.lastMosaicVersion);
      } else if (isInitial) {
        if (viewer.world.getItemCount() === 0) {
          openVersionedMosaic(mosaicVer || 0, false);
        }
        if (sphereViewer && mosaicVer > 0) {
          sphereViewer.invalidateTiles(mosaicVer);
        }
      }
    }

    return { shouldRefreshOverlaps };
  }

  async function refreshStatsOnly() {
    if (statsAbortCtrl) statsAbortCtrl.abort();
    const ctrl = new AbortController();
    statsAbortCtrl = ctrl;
    try {
      const res = await fetch("/api/observatory/stats", { signal: ctrl.signal });
      if (!res.ok) return;
      const st = await res.json();
      if (ctrl.signal.aborted) return;
      const { shouldRefreshOverlaps } = applyStatsPayload(st);
      if (state.auth.isAdmin && shouldRefreshOverlaps) {
        if (photoConfig) photoConfig.refreshOverlapBadge();
        if (duplicateComparator) duplicateComparator.refreshDuplicateBadge();
      }
    } catch (err) {
      if (err?.name !== "AbortError") console.error("Stats refresh error:", err);
    } finally {
      if (statsAbortCtrl === ctrl) statsAbortCtrl = null;
    }
  }

  async function refreshAll() {
    if (refreshAbortCtrl) refreshAbortCtrl.abort();
    const ctrl = new AbortController();
    refreshAbortCtrl = ctrl;
    try {
      const [statsRes, capsRes, overlaysRes] = await Promise.all([
        fetch("/api/observatory/stats", { signal: ctrl.signal }),
        fetch("/api/captures", { signal: ctrl.signal, credentials: "same-origin", cache: "no-store" }),
        fetch("/api/observatory/overlays", { signal: ctrl.signal }),
      ]);
      if (ctrl.signal.aborted) return;

      const st = statsRes.ok ? await statsRes.json() : null;
      const caps = capsRes.ok ? await capsRes.json() : null;
      const ov = overlaysRes.ok ? await overlaysRes.json() : null;
      if (ctrl.signal.aborted) return;

      if (caps) {
        const prevById = state.prevCapturesById;
        const nextById = new Map();
        for (const c of caps) nextById.set(c.captureId, c);
        state.captures = caps;
        state.prevCapturesById = nextById;
        if (timelapseViewer) {
          timelapseViewer.setCaptures(caps);
        }
        emitEvent("captures", { captures: caps, prevById, capturesVersion: state.capturesVersion });
      }

      if (ov) {
        if (ov.catalog && !state.catalogLoadedFromEndpoint) {
          state.catalog = ov.catalog;
          emitEvent("catalog", state.catalog);
        }
        state.footprints = prepareFootprints(ov.footprints || []);
        const validFpIds = new Set(state.footprints.map((f) => f.captureId));
        for (const id of Array.from(state.selectedCaptureIds)) {
          if (!validFpIds.has(id)) state.selectedCaptureIds.delete(id);
        }
        if (state.selectedCaptureId && !validFpIds.has(state.selectedCaptureId)) {
          state.selectedCaptureId = state.selectedCaptureIds.values().next().value || null;
        }
        if (state.footprintPicker.open) {
          state.footprintPicker.candidateIds = state.footprintPicker.candidateIds.filter((id) =>
            validFpIds.has(id)
          );
          if (!state.footprintPicker.candidateIds.length) {
            closeFootprintPicker(false);
          } else {
            renderFootprintInspectPopup();
          }
        }
        if (Array.isArray(ov.activeChunks)) {
          state.activeChunks = ov.activeChunks;
          if (sphereViewer) sphereViewer.setActiveChunks(ov.activeChunks);
        }
        redrawActiveOverlays();
      }

      const { shouldRefreshOverlaps } = applyStatsPayload(st, caps ? caps.length : null);
      syncCapturesPage();

      if (state.auth.isAdmin && shouldRefreshOverlaps) {
        if (photoConfig) photoConfig.refreshOverlapBadge();
        if (duplicateComparator) duplicateComparator.refreshDuplicateBadge();
      }
    } catch (err) {
      if (err?.name !== "AbortError") console.error("Refresh error:", err);
    } finally {
      if (refreshAbortCtrl === ctrl) refreshAbortCtrl = null;
    }
  }

  // --- Night Mode ---
  document.getElementById("btnNightMode").addEventListener("click", () => {
    state.nightMode = !state.nightMode;
    state.viewPrefs.nightMode = state.nightMode;
    saveViewPrefs();
    document.body.classList.toggle("night-mode", state.nightMode);
    if (sphereViewer) sphereViewer.setNightMode(state.nightMode);
    if (timelapseViewer) timelapseViewer.setNightMode(state.nightMode);
    redrawActiveOverlays();
    emitEvent("nightmode", state.nightMode);
  });

  // --- Single Upload Modal (Admin-only, XHR progress + friendly pt-BR errors) ---
  const modal = document.getElementById("uploadModal");
  const uploadStatus = document.getElementById("uploadStatus");
  const uploadProgressWrap = document.getElementById("uploadProgressWrap");
  const uploadProgressFill = document.getElementById("uploadProgressFill");
  const btnSubmitUpload = document.getElementById("btnSubmitUpload");
  let singleUploading = false;

  function openUploadModal() {
    if (!state.auth.isAdmin) return;
    uploadStatus.textContent = "";
    if (uploadProgressWrap) uploadProgressWrap.classList.add("hidden");
    if (uploadProgressFill) uploadProgressFill.style.width = "0%";
    modal.classList.remove("hidden");
  }

  document.getElementById("btnUploadModal").addEventListener("click", openUploadModal);
  document.getElementById("btnCloseModal").addEventListener("click", () => {
    if (!singleUploading) modal.classList.add("hidden");
  });
  document.getElementById("btnCancelUpload").addEventListener("click", () => {
    if (!singleUploading) modal.classList.add("hidden");
  });

  function xhrUploadForm(url, formData, onProgress) {
    return new Promise((resolve, reject) => {
      const xhr = new XMLHttpRequest();
      xhr.open("POST", url);
      xhr.upload.onprogress = (ev) => {
        if (ev.lengthComputable && onProgress) {
          onProgress(ev.loaded, ev.total);
        }
      };
      xhr.onload = () => {
        let json = null;
        try {
          json = JSON.parse(xhr.responseText || "null");
        } catch {}
        resolve({ status: xhr.status, ok: xhr.status >= 200 && xhr.status < 300, json, text: xhr.responseText || "" });
      };
      xhr.onerror = () => reject(new Error("Falha de rede ao enviar arquivo."));
      xhr.onabort = () => reject(new Error("Envio cancelado."));
      xhr.send(formData);
    });
  }

  document.getElementById("uploadForm").addEventListener("submit", async (e) => {
    e.preventDefault();
    if (!state.auth.isAdmin || singleUploading) return;
    const imgInput = document.getElementById("fileImage");
    const telInput = document.getElementById("fileTelemetry");
    if (!imgInput.files.length) return;

    const fd = new FormData();
    fd.append("image", imgInput.files[0]);
    if (telInput.files.length) {
      fd.append("telemetry.json", telInput.files[0]);
    }

    singleUploading = true;
    if (btnSubmitUpload) btnSubmitUpload.disabled = true;
    if (uploadProgressWrap) uploadProgressWrap.classList.remove("hidden");
    if (uploadProgressFill) uploadProgressFill.style.width = "0%";
    uploadStatus.textContent = "Enviando para o motor científico...";

    try {
      const res = await xhrUploadForm("/api/captures/upload", fd, (loaded, total) => {
        const pct = Math.min(100, Math.round((loaded / Math.max(1, total)) * 100));
        if (uploadProgressFill) uploadProgressFill.style.width = `${pct}%`;
        uploadStatus.textContent = `Enviando... ${pct}% (${formatBytes(loaded)} / ${formatBytes(total)})`;
      });

      if (res.status === 401) {
        modal.classList.add("hidden");
        await fetchAuthStatus();
        return;
      }
      if (res.ok) {
        if (uploadProgressFill) uploadProgressFill.style.width = "100%";
        uploadStatus.textContent = "Recebido! Resolvendo astrometria em segundo plano...";
        e.target.reset();
        setTimeout(() => {
          modal.classList.add("hidden");
          triggerImmediateSync();
        }, 700);
      } else {
        const msg = window.SkyUtil.friendlyHttpError(res.status, res.json?.error || (res.text && res.text.length < 180 ? res.text : null));
        uploadStatus.textContent = `Erro: ${msg}`;
      }
    } catch (err) {
      uploadStatus.textContent = `Erro: ${err?.message || "Falha de comunicação com o servidor."}`;
    } finally {
      singleUploading = false;
      if (btnSubmitUpload) btnSubmitUpload.disabled = false;
    }
  });

  // --- Batch Import Modal (Admin-only) ---
  const batchModal = document.getElementById("batchModal");
  const batchDropzone = document.getElementById("batchDropzone");
  const fileBatchImages = document.getElementById("fileBatchImages");
  const fileBatchFolder = document.getElementById("fileBatchFolder");
  const batchSummary = document.getElementById("batchSummary");
  const batchFileList = document.getElementById("batchFileList");
  const batchProgressWrap = document.getElementById("batchProgressWrap");
  const batchProgressFill = document.getElementById("batchProgressFill");
  const batchStatus = document.getElementById("batchStatus");
  const btnSubmitBatch = document.getElementById("btnSubmitBatch");
  const btnClearBatch = document.getElementById("btnClearBatch");

  function stemOf(name) {
    const idx = name.lastIndexOf(".");
    return (idx > 0 ? name.slice(0, idx) : name).toLowerCase();
  }

  function addBatchFiles(fileList) {
    const files = Array.from(fileList || []);
    if (!files.length) return;

    const jsonByStem = new Map();
    let singleTel = null;
    for (const f of files) {
      if (/\.json$/i.test(f.name)) {
        const s = stemOf(f.name);
        jsonByStem.set(s, f);
        if (s.endsWith("_telemetry")) {
          jsonByStem.set(s.slice(0, -"_telemetry".length), f);
        }
        if (f.name.toLowerCase() === "telemetry.json") {
          singleTel = f;
        }
      }
    }

    const existingKeys = new Set(state.batchItems.map((it) => it.key));
    const newImages = files.filter((f) => SUPPORTED_IMG_RE.test(f.name) && f.name !== "preview_stretched.jpg");
    for (const img of newImages) {
      const key = `${img.name}::${img.size}::${img.lastModified}`;
      if (existingKeys.has(key)) continue;
      existingKeys.add(key);

      const s = stemOf(img.name);
      const matchedJson = jsonByStem.get(s) || (newImages.length === 1 ? singleTel : null);
      state.batchItems.push({
        key,
        imageFile: img,
        telemetryFile: matchedJson || null,
        status: "pending", // pending | uploading | queued | error
        detail: matchedJson ? "Telemetria JSON" : "Blind Solve",
      });
    }

    for (const item of state.batchItems) {
      if (!item.telemetryFile) {
        const s = stemOf(item.imageFile.name);
        if (jsonByStem.has(s)) {
          item.telemetryFile = jsonByStem.get(s);
          item.detail = "Telemetria JSON";
        }
      }
    }

    renderBatchList();
  }

  const batchRowMap = new Map(); // key -> { row, badge }

  function updateBatchItemRow(it) {
    const entry = batchRowMap.get(it.key);
    if (!entry) return;
    const badgeLabel =
      it.status === "pending"
        ? it.detail
        : it.status === "uploading"
          ? "Enviando..."
          : it.status === "queued"
            ? "Na fila"
            : "Erro";
    entry.badge.className = `batch-file-badge batch-badge-${it.status}`;
    entry.badge.textContent = badgeLabel;
    entry.badge.title = it.errorMsg || badgeLabel;
  }

  function renderBatchList() {
    const items = state.batchItems;
    if (!items.length) {
      batchSummary.textContent = "Nenhum arquivo selecionado.";
      batchFileList.classList.add("hidden");
      btnClearBatch.classList.add("hidden");
      btnSubmitBatch.disabled = true;
      batchFileList.innerHTML = "";
      batchRowMap.clear();
      return;
    }

    const totalSize = items.reduce((acc, it) => acc + it.imageFile.size, 0);
    batchSummary.textContent = `${items.length} foto(s) pronta(s) • ${formatBytes(totalSize)}`;
    batchFileList.classList.remove("hidden");
    btnClearBatch.classList.toggle("hidden", state.batchUploading);
    btnSubmitBatch.disabled = state.batchUploading;

    const currentKeys = new Set();
    for (const it of items) {
      currentKeys.add(it.key);
      if (batchRowMap.has(it.key)) {
        updateBatchItemRow(it);
        continue;
      }
      const row = document.createElement("div");
      row.className = "batch-file-row";
      row.innerHTML = `
        <span class="batch-file-name" title="${escapeHtml(it.imageFile.name)}">${escapeHtml(it.imageFile.name)}</span>
        <span class="batch-file-size">${formatBytes(it.imageFile.size)}</span>
        <span class="batch-file-badge"></span>
      `;
      const badge = row.querySelector(".batch-file-badge");
      batchRowMap.set(it.key, { row, badge });
      updateBatchItemRow(it);
      batchFileList.appendChild(row);
    }
    for (const [k, entry] of Array.from(batchRowMap.entries())) {
      if (!currentKeys.has(k)) {
        entry.row.remove();
        batchRowMap.delete(k);
      }
    }
  }

  function resetBatchModal() {
    if (state.batchUploading) return;
    state.batchItems = [];
    fileBatchImages.value = "";
    fileBatchFolder.value = "";
    batchProgressWrap.classList.add("hidden");
    batchProgressFill.style.width = "0%";
    batchStatus.textContent = "";
    renderBatchList();
  }

  function openBatchModal() {
    if (!state.auth.isAdmin) return;
    batchProgressWrap.classList.add("hidden");
    batchStatus.textContent = "";
    renderBatchList();
    batchModal.classList.remove("hidden");
  }

  document.getElementById("btnBatchModal").addEventListener("click", openBatchModal);
  document.getElementById("btnCloseBatchModal").addEventListener("click", () => {
    if (!state.batchUploading) batchModal.classList.add("hidden");
  });
  document.getElementById("btnCancelBatch").addEventListener("click", () => {
    if (!state.batchUploading) batchModal.classList.add("hidden");
  });
  btnClearBatch.addEventListener("click", resetBatchModal);

  document.getElementById("btnPickBatchImages").addEventListener("click", () => fileBatchImages.click());
  document.getElementById("btnPickBatchFolder").addEventListener("click", () => fileBatchFolder.click());
  fileBatchImages.addEventListener("change", (e) => {
    addBatchFiles(e.target.files);
    e.target.value = "";
  });
  fileBatchFolder.addEventListener("change", (e) => {
    addBatchFiles(e.target.files);
    e.target.value = "";
  });

  ["dragenter", "dragover"].forEach((ev) => {
    batchDropzone.addEventListener(ev, (e) => {
      e.preventDefault();
      e.stopPropagation();
      batchDropzone.classList.add("drag-active");
    });
  });
  ["dragleave", "drop"].forEach((ev) => {
    batchDropzone.addEventListener(ev, (e) => {
      e.preventDefault();
      e.stopPropagation();
      batchDropzone.classList.remove("drag-active");
    });
  });
  batchDropzone.addEventListener("drop", (e) => {
    if (e.dataTransfer?.files) {
      addBatchFiles(e.dataTransfer.files);
    }
  });

  btnSubmitBatch.addEventListener("click", async () => {
    if (!state.auth.isAdmin) return;
    const queue = state.batchItems.filter((it) => it.status === "pending" || it.status === "error");
    if (!queue.length || state.batchUploading) return;

    state.batchUploading = true;
    batchProgressWrap.classList.remove("hidden");
    renderBatchList();

    let completed = 0;
    let okCount = 0;
    let errCount = 0;
    let unauthorized = false;
    const total = queue.length;
    let cursor = 0;

    async function worker() {
      while (cursor < total && !unauthorized) {
        const idx = cursor++;
        const item = queue[idx];
        item.status = "uploading";
        item.errorMsg = "";
        updateBatchItemRow(item);

        const fd = new FormData();
        fd.append("image", item.imageFile);
        if (item.telemetryFile) {
          fd.append("telemetry.json", item.telemetryFile);
        }

        try {
          const res = await fetch("/api/captures/upload", { method: "POST", body: fd });
          if (res.status === 401) {
            unauthorized = true;
            item.status = "error";
            item.errorMsg = "Sessão administrativa expirada.";
            errCount++;
          } else if (res.ok) {
            item.status = "queued";
            okCount++;
          } else {
            const errJson = await res.json().catch(() => null);
            item.status = "error";
            item.errorMsg = window.SkyUtil.friendlyHttpError(res.status, errJson?.error);
            errCount++;
          }
        } catch (err) {
          item.status = "error";
          item.errorMsg = err?.message || "Falha de rede.";
          errCount++;
        }

        completed++;
        const pct = Math.round((completed / total) * 100);
        batchProgressFill.style.width = `${pct}%`;
        batchStatus.textContent = `Enviando ${completed} / ${total} fotos (${okCount} na fila${errCount ? `, ${errCount} falha(s)` : ""})...`;
        updateBatchItemRow(item);
      }
    }

    await Promise.all([worker(), worker()]);
    state.batchUploading = false;
    if (unauthorized) {
      batchModal.classList.add("hidden");
      await fetchAuthStatus();
      return;
    }
    batchStatus.textContent = errCount
      ? `Concluído: ${okCount} foto(s) enviada(s), ${errCount} falha(s). Passe o mouse em "Erro" para detalhes.`
      : `Lote enviado (${okCount}/${total})! Resolvendo astrometria e montando mosaico em segundo plano...`;
    renderBatchList();
    triggerImmediateSync();

    if (errCount === 0) {
      setTimeout(() => {
        resetBatchModal();
        batchModal.classList.add("hidden");
      }, 900);
    }
  });

  // --- Apply Persisted View Preferences & Boot Sequence ---
  function applyInitialViewPrefs() {
    const prefs = state.viewPrefs;
    state.nightMode = Boolean(prefs.nightMode);
    document.body.classList.toggle("night-mode", state.nightMode);

    if (sphereViewer) {
      sphereViewer.setNightMode(state.nightMode);
      const sub = prefs.sphereSubMode === "dome" ? "dome" : "globe";
      sphereViewer.setSubMode(sub);
      if (btnSphereGlobe) btnSphereGlobe.classList.toggle("active", sub === "globe");
      if (btnSphereDome) btnSphereDome.classList.toggle("active", sub === "dome");
    }

    if (timelapseViewer) {
      timelapseViewer.setNightMode(state.nightMode);
    }

    syncCheckboxesFromViewPrefs();

    if (prefs.viewMode === "sphere" && sphereViewer) {
      setViewMode("sphere", { persist: false });
    } else if (prefs.viewMode === "timelapse" && timelapseViewer) {
      setViewMode("timelapse", { persist: false, autoPlayTimelapse: false });
    } else {
      updateModeHudText();
    }
  }

  // --- Public StellarApp API for Modular Feature Scripts ---
  function getExportCanvases() {
    if (state.viewMode === "sphere" && sphereViewer) {
      sphereViewer.renderNowForExport();
      return {
        baseCanvas: sphereViewer.glCanvas,
        overlayCanvas: sphereViewer.overlayCanvas,
        w: sphereViewer.glCanvas.width,
        h: sphereViewer.glCanvas.height,
        nightMode: state.nightMode,
      };
    }
    if (state.viewMode === "timelapse" && timelapseViewer) {
      timelapseViewer.renderNowForExport();
      return {
        baseCanvas: timelapseViewer.glCanvas,
        overlayCanvas: timelapseViewer.overlayCanvas,
        w: timelapseViewer.glCanvas.width,
        h: timelapseViewer.glCanvas.height,
        nightMode: state.nightMode,
      };
    }
    drawOverlays();
    const osdCanvas = viewer.drawer?.canvas || osdEl.querySelector("canvas");
    return {
      baseCanvas: osdCanvas,
      overlayCanvas: canvas,
      w: canvas.width,
      h: canvas.height,
      nightMode: state.nightMode,
    };
  }

  function getView() {
    const cam = captureCurrentCameraForSync();
    return {
      ra: cam.ra,
      dec: cam.dec,
      fov: state.viewMode === "sphere" ? cam.fovSphere : cam.fov2dH,
      mode: state.viewMode,
      sphereSubMode: sphereViewer ? sphereViewer.subMode : state.viewPrefs.sphereSubMode,
    };
  }

  function setSphereSubMode(sub, persist = true) {
    if (!sphereViewer) return;
    const next = sub === "dome" ? "dome" : "globe";
    sphereViewer.setSubMode(next);
    if (btnSphereGlobe) btnSphereGlobe.classList.toggle("active", next === "globe");
    if (btnSphereDome) btnSphereDome.classList.toggle("active", next === "dome");
    if (persist) {
      state.viewPrefs.sphereSubMode = next;
      saveViewPrefs();
    }
    updateModeHudText();
    emitEvent("viewchange");
  }

  function flyToSky(ra, dec, fov = 35, opts = {}) {
    if (opts.mode && opts.mode !== state.viewMode) {
      setViewMode(opts.mode, { persist: opts.persist !== false });
    }
    if (opts.sphereSubMode && state.viewMode === "sphere") {
      setSphereSubMode(opts.sphereSubMode, opts.persist !== false);
    }
    if (state.currentPage !== "sky") {
      navigateTo("sky");
    }
    const apply = () => {
      if (state.viewMode === "sphere" && sphereViewer) {
        if (opts.instant) sphereViewer.setView(ra, dec, fov);
        else sphereViewer.flyTo(ra, dec, fov, opts.durationMs ?? 520);
        updateModeHudText();
      } else if (state.viewMode === "timelapse" && timelapseViewer) {
        if (opts.instant) timelapseViewer.setView(ra, dec, fov);
        else timelapseViewer.flyTo(ra, dec, fov, opts.durationMs ?? 480);
        updateModeHudText();
      } else if (viewer.world.getItemCount() > 0 && viewer.viewport) {
        const p = raDecToPixel(ra, dec);
        const vpCenter = viewer.viewport.imageToViewportCoordinates(p.x, p.y);
        const zoomRatio = Math.min(24, Math.max(0.85, 360.0 / Math.max(4, fov || 35)));
        const imm = Boolean(opts.instant || window.SkyUtil?.prefersReducedMotion?.());
        viewer.viewport.panTo(vpCenter, imm);
        viewer.viewport.zoomTo(zoomRatio, null, imm);
      } else {
        viewer.addOnceHandler("open", () => flyToSky(ra, dec, fov, { ...opts, instant: true }));
      }
      if (opts.popupLabel) {
        showInspectPopup(ra, dec, opts.popupLabel);
      }
      emitEvent("viewchange");
    };
    requestAnimationFrame(apply);
  }

  function getOverlayFlags() {
    const flags = {
      grid: Boolean(document.getElementById("chkGrid")?.checked),
      const: Boolean(document.getElementById("chkConstellations")?.checked),
      dso: Boolean(document.getElementById("chkDso")?.checked),
      footprints: Boolean(document.getElementById("chkFootprints")?.checked),
    };
    for (const [k, acc] of customOverlayFlags.entries()) {
      flags[k] = Boolean(acc.get());
    }
    return flags;
  }

  function setOverlayFlags(map) {
    if (!map || typeof map !== "object") return;
    const std = [
      ["grid", "chkGrid"],
      ["const", "chkConstellations"],
      ["dso", "chkDso"],
      ["footprints", "chkFootprints"],
    ];
    for (const [key, id] of std) {
      if (key in map) {
        const el = document.getElementById(id);
        if (el) el.checked = Boolean(map[key]);
      }
    }
    saveCurrentFilterCheckboxes();
    for (const [k, acc] of customOverlayFlags.entries()) {
      if (k in map && acc.set) acc.set(Boolean(map[k]));
    }
    redrawActiveOverlays();
    emitEvent("overlaychange");
  }

  window.StellarApp = {
    getState: () => ({
      currentPage: state.currentPage,
      viewMode: state.viewMode,
      sphereSubMode: sphereViewer ? sphereViewer.subMode : state.viewPrefs.sphereSubMode,
      nightMode: state.nightMode,
      isAdmin: state.auth.isAdmin,
      captures: state.captures,
      footprints: state.footprints,
      catalog: state.catalog,
      lastStats: state.lastStats,
      mosaicVersion: state.lastMosaicVersion,
      capturesVersion: state.capturesVersion,
    }),
    getCaptures: () => state.captures,
    getCatalog: () => state.catalog,
    getView,
    flyTo: flyToSky,
    setViewMode,
    setSphereSubMode,
    navigateTo,
    getOverlayFlags,
    setOverlayFlags,
    registerOverlayRenderer,
    registerOverlayFlag,
    requestRedraw: redrawActiveOverlays,
    on: onEvent,
    off: offEvent,
    emit: emitEvent,
    toast: upsertToast,
    dismissToast,
    openLightbox,
    showInspectPopup,
    openComparatorPair: (capA, capB) => duplicateComparator?.openPair(capA, capB),
    openComparatorOverlaps: (cid) => duplicateComparator?.openOverlaps(cid),
    getExportCanvases,
    getVersionPoller: () => versionPoller,
    refreshAll,
  };

  async function boot() {
    applyInitialViewPrefs();
    await fetchAuthStatus();
    navigateTo(pageFromHash(window.location.hash), { updateHash: true });
    loadDeepSkyCatalogOnce();

    if (window.VersionPoller) {
      versionPoller = new window.VersionPoller({
        intervalMs: 2000,
        legacyIntervalMs: 3000,
        onChange: async (next, prev) => {
          state.capturesVersion = next.capturesVersion;
          if (!prev || prev.capturesVersion !== next.capturesVersion) {
            if (next.mosaicVersion > 0 && state.lastMosaicVersion === null) {
              state.lastMosaicVersion = next.mosaicVersion;
            }
            await refreshAll();
          } else if (prev.mosaicVersion !== next.mosaicVersion) {
            state.lastMosaicVersion = next.mosaicVersion;
            reloadMosaicPreservingView(next.mosaicVersion, false);
            emitEvent("mosaicversion", next.mosaicVersion);
            await refreshStatsOnly();
          } else if (prev.engineBusy !== next.engineBusy) {
            await refreshStatsOnly();
          }
        },
        onTick: (next) => {
          if (next.engineBusy || state.trackedReprocessJobId !== null) {
            refreshStatsOnly();
          }
        },
        onLegacyTick: () => refreshAll(),
      });
      await versionPoller.checkNow();
      versionPoller.start();
    } else {
      await refreshAll();
    }

    // Ensure OSD has a mosaic open even if /api/version & stats returned mosaicVersion=0
    if (viewer.world.getItemCount() === 0 && state.viewMode === "2d") {
      openVersionedMosaic(state.lastMosaicVersion || 0, false);
    }

    emitEvent("ready");
  }

  boot();
})();
