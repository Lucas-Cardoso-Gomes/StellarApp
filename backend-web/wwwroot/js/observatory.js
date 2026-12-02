(() => {
  const MOSAIC_W = 16384;
  const MOSAIC_H = 8192;
  const SUPPORTED_IMG_RE = /\.(tiff?|png|jpe?g|webp)$/i;

  const state = {
    captures: [],
    footprints: [],
    activeChunks: null,
    catalog: { constellations: [], objects: [] },
    selectedCaptureId: null,
    lastCompletedCount: -1,
    lastMosaicVersion: null,
    nightMode: false,
    viewMode: "2d", // "2d" | "sphere"
    osdNeedsReload: false,
    osdReloadToken: null,
    batchItems: [], // { key, imageFile, telemetryFile, status, detail }
    batchUploading: false,
    trackedReprocessJobId: null,
    lastNotifiedReprocessJobId: 0,
    reprocessRequested: false,
    reprocessActionLabel: "Reprocessamento",
    deletingCaptureIds: new Set(),
  };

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
    tileSources: "/mosaic_tiles/sky_mosaic.dzi",
    showNavigator: true,
    navigatorPosition: "TOP_RIGHT",
    animationTime: 0.45,
    blendTime: 0.08,
    minZoomImageRatio: 0.8,
    maxZoomPixelRatio: 3,
    visibilityRatio: 0.4,
    constrainDuringPan: false,
    showNavigationControl: false,
    crossOriginPolicy: "Anonymous",
  });

  function reloadMosaicPreservingView(versionOverride = null, force = false) {
    const ver = versionOverride || state.lastMosaicVersion || Date.now();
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
    if (hadItem && prevCenter && prevZoom) {
      viewer.addOnceHandler("open", () => {
        viewer.viewport.zoomTo(prevZoom, null, true);
        viewer.viewport.panTo(prevCenter, true);
      });
    }
    viewer.open(`/mosaic_tiles/sky_mosaic.dzi?t=${encodeURIComponent(cacheToken)}`);
  }

  const osdEl = document.getElementById("osdViewer");
  const canvas = document.getElementById("skyOverlayCanvas");
  const ctx = canvas.getContext("2d");
  const sphereContainer = document.getElementById("sphereContainer");
  const hudModeLabel = document.getElementById("hudModeLabel");
  const btnMode2D = document.getElementById("btnMode2D");
  const btnModeSphere = document.getElementById("btnModeSphere");
  const btnSphereGlobe = document.getElementById("btnSphereGlobe");
  const btnSphereDome = document.getElementById("btnSphereDome");
  const overlapCountBadge = document.getElementById("overlapCountBadge");
  const hwBackendBadge = document.getElementById("hwBackendBadge");
  const hwDeviceName = document.getElementById("hwDeviceName");
  const hwOpsMeta = document.getElementById("hwOpsMeta");
  const hwFallbackNote = document.getElementById("hwFallbackNote");
  const hwModeButtons = Array.from(document.querySelectorAll(".hw-mode-btn"));
  let hwSwitching = false;

  function renderHardwareStatus(hw, engineOnline) {
    if (!hwBackendBadge || !hwDeviceName) return;
    if (engineOnline === false || !hw) {
      hwBackendBadge.textContent = engineOnline === false ? "Offline" : "Indisponível";
      hwBackendBadge.className = "hw-badge hw-badge-err";
      hwDeviceName.textContent = "Motor Python offline";
      hwDeviceName.title = "";
      if (hwOpsMeta) hwOpsMeta.textContent = "";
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

  function showInspectPopup(ra, dec) {
    const popup = document.getElementById("inspectPopup");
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

    popup.innerHTML =
      `<strong>Coordenada Celeste (J2000)</strong><br/>` +
      `RA: ${formatRaHms(ra)} (${ra.toFixed(3)}°)<br/>` +
      `Dec: ${formatDecDms(dec)} (${dec.toFixed(3)}°)` +
      (nearestObj
        ? `<br/><br/><strong>Objeto Próximo:</strong> ${escapeHtml(nearestObj.id)} — ${escapeHtml(nearestObj.name)} (Mag ${nearestObj.mag})`
        : "");
    popup.classList.remove("hidden");
  }

  function updateModeHudText() {
    if (state.viewMode === "sphere" && sphereViewer) {
      const vs = sphereViewer.getViewState();
      const subLbl = vs.subMode === "dome" ? "Cúpula" : "Globo 3D";
      hudModeLabel.textContent = `Esférico (${subLbl}) • FOV ${vs.skyFovDeg.toFixed(0)}°`;
    } else {
      hudModeLabel.textContent = "2D Equiretangular";
    }
  }

  // --- Initialize Spherical WebGL Sky Viewer ---
  const sphereViewer = window.SphericalSkyViewer
    ? new window.SphericalSkyViewer({
        containerEl: sphereContainer,
        glCanvasEl: document.getElementById("sphereGlCanvas"),
        overlayCanvasEl: document.getElementById("sphereOverlayCanvas"),
        getOverlayData: () => ({
          showGrid: document.getElementById("chkGrid").checked,
          showConst: document.getElementById("chkConstellations").checked,
          showDso: document.getElementById("chkDso").checked,
          showFoot: document.getElementById("chkFootprints").checked,
          catalog: state.catalog,
          footprints: state.footprints,
          selectedCaptureId: state.selectedCaptureId,
        }),
        onCursorMove: (sky) => updateCursorHud(sky),
        onClickSky: (sky) => showInspectPopup(sky.ra, sky.dec),
        onViewChange: () => updateModeHudText(),
      })
    : null;

  function locateOnSky(raDeg, decDeg, fovDeg = 55.0) {
    const fov = Math.max(8, Math.min(135, fovDeg || 55));
    if (state.viewMode === "sphere" && sphereViewer) {
      sphereViewer.flyTo(raDeg, decDeg, fov);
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

  function setViewMode(mode) {
    const next = mode === "sphere" && sphereViewer ? "sphere" : "2d";
    if (state.viewMode === next) return;

    if (next === "sphere") {
      // Sync current 2D OpenSeadragon viewport center -> Spherical camera
      let targetRa = 180.0;
      let targetDec = -20.0;
      let targetFov = 110.0;
      if (viewer.world.getItemCount() > 0 && viewer.viewport) {
        const vpCenter = viewer.viewport.getCenter(true);
        const imgCenter = viewer.viewport.viewportToImageCoordinates(vpCenter);
        const sky = pixelToRaDec(imgCenter.x, imgCenter.y);
        if (Number.isFinite(sky.ra) && Number.isFinite(sky.dec)) {
          targetRa = sky.ra;
          targetDec = Math.max(-85, Math.min(85, sky.dec));
        }
        const bounds = viewer.viewport.getBounds(true);
        const imgBounds = viewer.viewport.viewportToImageRectangle(bounds);
        const hDeg = (imgBounds.width / MOSAIC_W) * 360.0;
        if (Number.isFinite(hDeg) && hDeg > 1) {
          targetFov = Math.max(10, Math.min(125, hDeg * 0.65));
        }
      }

      state.viewMode = "sphere";
      osdEl.classList.add("hidden");
      canvas.classList.add("hidden");
      sphereContainer.classList.remove("hidden");
      btnMode2D.classList.remove("active");
      btnModeSphere.classList.add("active");

      sphereViewer.setNightMode(state.nightMode);
      if (state.activeChunks) sphereViewer.setActiveChunks(state.activeChunks);
      if (state.lastMosaicVersion) sphereViewer.invalidateTiles(state.lastMosaicVersion);
      sphereViewer.setView(targetRa, targetDec, targetFov);
      sphereViewer.setActive(true);
      updateModeHudText();
    } else {
      // Sync Spherical camera -> 2D OpenSeadragon viewport
      const vs = sphereViewer ? sphereViewer.getViewState() : null;
      if (sphereViewer) sphereViewer.setActive(false);

      state.viewMode = "2d";
      sphereContainer.classList.add("hidden");
      osdEl.classList.remove("hidden");
      canvas.classList.remove("hidden");
      btnModeSphere.classList.remove("active");
      btnMode2D.classList.add("active");

      if (state.osdNeedsReload) {
        state.osdNeedsReload = false;
        const ver = state.osdReloadToken || state.lastMosaicVersion || Date.now();
        state.osdReloadToken = null;
        if (vs) {
          viewer.addOnceHandler("open", () => {
            const p = raDecToPixel(vs.raDeg, vs.decDeg);
            const vpCenter = viewer.viewport.imageToViewportCoordinates(p.x, p.y);
            const zoomRatio = Math.min(24, Math.max(1.0, 360.0 / Math.max(12, vs.skyFovDeg * 1.45)));
            viewer.viewport.panTo(vpCenter, true);
            viewer.viewport.zoomTo(zoomRatio, null, true);
            drawOverlays();
          });
        }
        viewer.open(`/mosaic_tiles/sky_mosaic.dzi?t=${encodeURIComponent(String(ver))}`);
      } else if (vs && viewer.world.getItemCount() > 0 && viewer.viewport) {
        const p = raDecToPixel(vs.raDeg, vs.decDeg);
        const vpCenter = viewer.viewport.imageToViewportCoordinates(p.x, p.y);
        const zoomRatio = Math.min(24, Math.max(1.0, 360.0 / Math.max(12, vs.skyFovDeg * 1.45)));
        viewer.viewport.panTo(vpCenter, true);
        viewer.viewport.zoomTo(zoomRatio, null, true);
      }
      drawOverlays();
      updateModeHudText();
    }
  }

  btnMode2D.addEventListener("click", () => setViewMode("2d"));
  btnModeSphere.addEventListener("click", () => setViewMode("sphere"));

  if (sphereViewer) {
    btnSphereGlobe.addEventListener("click", () => {
      sphereViewer.setSubMode("globe");
      btnSphereGlobe.classList.add("active");
      btnSphereDome.classList.remove("active");
      updateModeHudText();
    });
    btnSphereDome.addEventListener("click", () => {
      sphereViewer.setSubMode("dome");
      btnSphereDome.classList.add("active");
      btnSphereGlobe.classList.remove("active");
      updateModeHudText();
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

  // --- Initialize Photo Layers & Overlap Configurator ---
  let fastRefreshTimer = null;
  let fastRefreshTicks = 0;

  function stopFastReprocessPolling() {
    if (fastRefreshTimer) {
      clearInterval(fastRefreshTimer);
      fastRefreshTimer = null;
    }
    fastRefreshTicks = 0;
  }

  function startFastReprocessPolling() {
    if (fastRefreshTimer) return;
    fastRefreshTicks = 0;
    fastRefreshTimer = setInterval(() => {
      fastRefreshTicks++;
      refreshAll();
      // Safety ceiling (~5 min) in case backend disconnects permanently
      if (fastRefreshTicks >= 420) {
        stopFastReprocessPolling();
      }
    }, 700);
  }

  async function requestMosaicReprocess(reasonLabel = "Reprocessamento", opts = {}) {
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

      startFastReprocessPolling();
      refreshAll();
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

  const photoConfig = window.PhotoConfigModal
    ? new window.PhotoConfigModal({
        getCaptures: () => state.captures,
        onLocateOnMap: (ra, dec, fov) => locateOnSky(ra, dec, fov),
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
            startFastReprocessPolling();
          }
          refreshAll();
        },
        onOverlapCountUpdate: (count) => {
          if (count > 0) {
            overlapCountBadge.textContent = String(count);
            overlapCountBadge.classList.remove("hidden");
          } else {
            overlapCountBadge.classList.add("hidden");
          }
        },
      })
    : null;

  document.getElementById("btnPhotoConfig").addEventListener("click", () => {
    if (photoConfig) photoConfig.open();
  });

  function imgPtToScreen(px, py) {
    const vp = viewer.viewport.imageToViewportCoordinates(px, py);
    return viewer.viewport.pixelFromPoint(vp, true);
  }

  function resizeOverlayCanvas() {
    const w = osdEl.clientWidth;
    const h = osdEl.clientHeight;
    if (canvas.width !== w || canvas.height !== h) {
      canvas.width = w;
      canvas.height = h;
    }
  }

  function drawOverlays() {
    resizeOverlayCanvas();
    ctx.clearRect(0, 0, canvas.width, canvas.height);
    if (!viewer.world.getItemCount()) return;

    const showGrid = document.getElementById("chkGrid").checked;
    const showConst = document.getElementById("chkConstellations").checked;
    const showDso = document.getElementById("chkDso").checked;
    const showFoot = document.getElementById("chkFootprints").checked;

    const gridColor = state.nightMode ? "rgba(255, 60, 60, 0.20)" : "rgba(56, 189, 248, 0.18)";
    const labelColor = state.nightMode ? "rgba(255, 110, 110, 0.72)" : "rgba(148, 163, 184, 0.75)";
    const constColor = state.nightMode ? "rgba(255, 70, 70, 0.42)" : "rgba(129, 140, 248, 0.45)";
    const dsoColor = state.nightMode ? "rgba(255, 90, 90, 0.85)" : "rgba(250, 204, 21, 0.85)";
    const footColor = state.nightMode ? "rgba(255, 50, 50, 0.75)" : "rgba(56, 189, 248, 0.78)";

    // 1. Equatorial RA / Dec Grid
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
        ctx.beginPath();
        ctx.moveTo(s1.x, s1.y);
        ctx.lineTo(s2.x, s2.y);
        ctx.stroke();

        const pLbl = raDecToPixel(ra, 0);
        const sl = imgPtToScreen(pLbl.x, pLbl.y);
        if (sl.x > 0 && sl.x < canvas.width && sl.y > 0 && sl.y < canvas.height) {
          ctx.fillText(`${String(ra / 15).padStart(2, "0")}h`, sl.x + 3, sl.y - 4);
        }
      }

      for (let dec = -60; dec <= 60; dec += 30) {
        const pLeft = raDecToPixel(359.99, dec);
        const pRight = raDecToPixel(0.0, dec);
        const s1 = imgPtToScreen(pLeft.x, pLeft.y);
        const s2 = imgPtToScreen(pRight.x, pRight.y);
        ctx.beginPath();
        ctx.moveTo(s1.x, s1.y);
        ctx.lineTo(s2.x, s2.y);
        ctx.stroke();

        const sl = imgPtToScreen(MOSAIC_W * 0.5, pLeft.y);
        if (sl.y > 12 && sl.y < canvas.height - 12) {
          ctx.fillText(`${dec >= 0 ? "+" : ""}${dec}°`, Math.max(12, Math.min(canvas.width - 45, sl.x)), sl.y - 4);
        }
      }
      ctx.restore();
    }

    // 2. Constellations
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
          ctx.beginPath();
          ctx.moveTo(s1.x, s1.y);
          ctx.lineTo(s2.x, s2.y);
          ctx.stroke();
        }
        if (con.center) {
          const pc = raDecToPixel(con.center[0], con.center[1]);
          const sc = imgPtToScreen(pc.x, pc.y);
          if (sc.x > -40 && sc.x < canvas.width + 40 && sc.y > -20 && sc.y < canvas.height + 20) {
            ctx.fillText(con.name, sc.x, sc.y);
          }
        }
      }
      ctx.restore();
    }

    // 3. Messier & NGC Deep-Sky Markers
    if (showDso && state.catalog?.objects) {
      ctx.save();
      ctx.strokeStyle = dsoColor;
      ctx.fillStyle = dsoColor;
      ctx.lineWidth = 1.4;
      ctx.font = "11px Consolas, monospace";

      for (const obj of state.catalog.objects) {
        const p = raDecToPixel(obj.ra, obj.dec);
        const s = imgPtToScreen(p.x, p.y);
        if (s.x < -20 || s.x > canvas.width + 20 || s.y < -20 || s.y > canvas.height + 20) continue;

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

    // 4. Solved Capture Footprints
    if (showFoot && state.footprints.length > 0) {
      ctx.save();
      for (const fp of state.footprints) {
        let poly = [];
        try {
          poly = JSON.parse(fp.footprintJson || "[]");
        } catch {
          poly = [];
        }
        if (poly.length < 3) continue;

        const isSel = fp.captureId === state.selectedCaptureId;
        const isHidden = fp.isVisible === false;
        ctx.strokeStyle = isSel
          ? "#22c55e"
          : isHidden
            ? "rgba(148, 163, 184, 0.38)"
            : footColor;
        ctx.lineWidth = isSel ? 2.4 : 1.3;
        ctx.setLineDash(isHidden ? [5, 4] : []);
        ctx.fillStyle = isSel
          ? "rgba(34, 197, 94, 0.12)"
          : isHidden
            ? "rgba(148, 163, 184, 0.02)"
            : "rgba(56, 189, 248, 0.06)";

        ctx.beginPath();
        let prevRa = poly[0][0];
        const p0 = raDecToPixel(poly[0][0], poly[0][1]);
        const s0 = imgPtToScreen(p0.x, p0.y);
        ctx.moveTo(s0.x, s0.y);

        let wrapped = false;
        for (let i = 1; i < poly.length; i++) {
          const [ra, dec] = poly[i];
          if (Math.abs(ra - prevRa) > 180) {
            wrapped = true;
            const p = raDecToPixel(ra, dec);
            const s = imgPtToScreen(p.x, p.y);
            ctx.moveTo(s.x, s.y);
          } else {
            const p = raDecToPixel(ra, dec);
            const s = imgPtToScreen(p.x, p.y);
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
  }

  function redrawActiveOverlays() {
    if (state.viewMode === "sphere" && sphereViewer) {
      sphereViewer.requestRender();
    } else {
      drawOverlays();
    }
  }

  viewer.addHandler("open", drawOverlays);
  viewer.addHandler("update-viewport", drawOverlays);
  viewer.addHandler("animation", drawOverlays);
  window.addEventListener("resize", redrawActiveOverlays);

  ["chkGrid", "chkConstellations", "chkDso", "chkFootprints"].forEach((id) => {
    document.getElementById(id).addEventListener("change", redrawActiveOverlays);
  });

  // Live RA/Dec Cursor HUD + Click Inspect (2D Mode)
  osdEl.addEventListener("mousemove", (evt) => {
    if (state.viewMode !== "2d" || !viewer.world.getItemCount()) return;
    const rect = osdEl.getBoundingClientRect();
    const webPt = new OpenSeadragon.Point(evt.clientX - rect.left, evt.clientY - rect.top);
    const vpPt = viewer.viewport.pointFromPixel(webPt);
    const imgPt = viewer.viewport.viewportToImageCoordinates(vpPt);
    const { ra, dec } = pixelToRaDec(imgPt.x, imgPt.y);

    if (dec >= -90 && dec <= 90) {
      updateCursorHud({ ra, dec });
    }
  });

  viewer.addHandler("canvas-click", (evt) => {
    if (state.viewMode !== "2d" || !evt.quick || !viewer.world.getItemCount()) return;
    const vpPt = viewer.viewport.pointFromPixel(evt.position);
    const imgPt = viewer.viewport.viewportToImageCoordinates(vpPt);
    const { ra, dec } = pixelToRaDec(imgPt.x, imgPt.y);
    showInspectPopup(ra, dec);
  });

  function centerOnCapture(cap) {
    if (cap.solvedRaDeg == null || cap.solvedDecDeg == null) return;
    state.selectedCaptureId = cap.captureId;
    renderCaptures();
    redrawActiveOverlays();

    const fovDeg = Math.max(10, cap.solvedFovHorizontalDeg || 45);
    locateOnSky(cap.solvedRaDeg, cap.solvedDecDeg, fovDeg);
  }

  // Lightbox for original photo inspection
  const lightbox = document.getElementById("imageLightbox");
  const lightboxImg = document.getElementById("lightboxImg");
  const lightboxTitle = document.getElementById("lightboxTitle");
  const lightboxMeta = document.getElementById("lightboxMeta");

  function openLightbox(cap) {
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
      parts.push(`FOV ${cap.solvedFovHorizontalDeg.toFixed(1)}°×${cap.solvedFovVerticalDeg.toFixed(1)}°`);
    }
    if (cap.matchedStars != null) {
      parts.push(`${cap.matchedStars}★`);
    }
    if (cap.totalIntegrationSec != null && cap.totalIntegrationSec > 0) {
      parts.push(`Exp ${formatDuration(cap.totalIntegrationSec)}`);
    }
    if (cap.iso != null && cap.iso > 0) {
      parts.push(`ISO ${cap.iso}`);
    }
    lightboxMeta.textContent = parts.join("  |  ") || cap.status;
    lightboxImg.src = `/captures/${encodeURIComponent(cap.captureId)}/${encodeURIComponent(fileToShow)}`;
    lightbox.classList.remove("hidden");
  }

  document.getElementById("btnCloseLightbox").addEventListener("click", () => {
    lightbox.classList.add("hidden");
    lightboxImg.src = "";
  });
  lightbox.addEventListener("click", (e) => {
    if (e.target === lightbox) {
      lightbox.classList.add("hidden");
      lightboxImg.src = "";
    }
  });

  async function deleteCapture(cap, btnEl = null) {
    if (!cap || state.deletingCaptureIds.has(cap.captureId)) return;
    state.deletingCaptureIds.add(cap.captureId);
    if (btnEl) {
      btnEl.disabled = true;
      btnEl.textContent = "Excluindo...";
    }

    try {
      const res = await fetch(`/api/captures/${encodeURIComponent(cap.captureId)}`, { method: "DELETE" });
      if (!res.ok) {
        upsertToast("delete_err", {
          kind: "err",
          title: "Falha ao excluir captura",
          detail: `Erro HTTP ${res.status}`,
          autoHideMs: 5000,
        });
        return;
      }

      if (state.selectedCaptureId === cap.captureId) {
        state.selectedCaptureId = null;
      }

      const remainingCompleted = state.captures.filter(
        (c) => c.captureId !== cap.captureId && c.status === "COMPLETED"
      ).length;

      await requestMosaicReprocess("Exclusão", {
        initialTitle: remainingCompleted > 0
          ? "Foto removida — atualizando mosaico..."
          : "Última foto removida — limpando mosaico...",
        initialDetail: remainingCompleted > 0
          ? `Reconstruindo mosaico com ${remainingCompleted} foto(s) restante(s)...`
          : "Removendo tiles antigos...",
      });
    } catch (err) {
      upsertToast("delete_err", {
        kind: "err",
        title: "Erro de rede ao excluir captura",
        detail: err?.message || "Tente novamente.",
        autoHideMs: 5000,
      });
    } finally {
      state.deletingCaptureIds.delete(cap.captureId);
      if (btnEl && document.body.contains(btnEl)) {
        btnEl.disabled = false;
        btnEl.textContent = "Excluir";
      }
    }
  }

  function renderCaptures() {
    const container = document.getElementById("capturesList");
    if (!state.captures.length) {
      container.innerHTML =
        '<div class="empty-state">Nenhuma captura integrada ainda. Envie pelo app AstroStacker ou clique em "+ Importar em Lote".</div>';
      return;
    }

    container.innerHTML = "";
    for (const cap of state.captures) {
      const card = document.createElement("div");
      card.className = "capture-item" + (cap.captureId === state.selectedCaptureId ? " selected" : "");

      const thumbUrl = `/captures/${encodeURIComponent(cap.captureId)}/${encodeURIComponent(cap.previewFileName || "preview_stretched.jpg")}`;
      const coordsText =
        cap.solvedRaDeg != null && cap.solvedDecDeg != null
          ? `RA ${formatRaHms(cap.solvedRaDeg)} • Dec ${formatDecDms(cap.solvedDecDeg)}`
          : cap.errorMessage || "Aguardando solução astrométrica...";

      const detailParts = [];
      if (cap.solveMode) detailParts.push(cap.solveMode);
      if (cap.solvedFovHorizontalDeg != null && cap.solvedFovVerticalDeg != null) {
        detailParts.push(`FOV ${cap.solvedFovHorizontalDeg.toFixed(0)}°×${cap.solvedFovVerticalDeg.toFixed(0)}°`);
      }
      if (cap.matchedStars != null) detailParts.push(`${cap.matchedStars}★`);
      if (cap.rmsErrorArcsec != null) detailParts.push(`RMS ${cap.rmsErrorArcsec.toFixed(1)}"`);
      if (cap.totalIntegrationSec != null && cap.totalIntegrationSec > 0) {
        detailParts.push(`Exp ${formatDuration(cap.totalIntegrationSec)}`);
      }

      const displayName = cap.imageFileName && !/^input\./i.test(cap.imageFileName)
        ? `${cap.imageFileName} (${cap.captureId.slice(0, 6)})`
        : `${cap.captureId.slice(0, 8)}…`;

      const layerBadges = [];
      if (cap.status === "COMPLETED") {
        if (cap.isVisible === false) {
          layerBadges.push(`<span class="layer-badge-chip layer-badge-hidden">Oculta</span>`);
        } else if (cap.opacity != null && Math.round(cap.opacity * 100) < 100) {
          layerBadges.push(`<span class="layer-badge-chip">Opac. ${Math.round(cap.opacity * 100)}%</span>`);
        }
      }

      card.innerHTML = `
        <img class="capture-thumb clickable" src="${thumbUrl}" title="Clique para ampliar foto original" alt="Preview" onerror="this.style.visibility='hidden'" />
        <div class="capture-meta">
          <div class="capture-top">
            <span class="capture-id" title="${escapeHtml(cap.captureId)}">${escapeHtml(displayName)}</span>
            <span class="status-badge status-${escapeHtml(cap.status)}">${escapeHtml(cap.status)}</span>
          </div>
          <div class="capture-coords">${escapeHtml(coordsText)} ${layerBadges.join(" ")}</div>
          <div class="capture-detail">${escapeHtml(detailParts.join(" • ") || cap.deviceModel || "Upload Manual")}</div>
          <div class="capture-actions">
            ${cap.status === "COMPLETED" ? `<button class="btn-mini btn-center">Centralizar</button>` : ""}
            ${cap.status === "COMPLETED" ? `<button class="btn-mini btn-layer-cfg" title="Configurar sobreposição, ordem e transparência">⚙ Camada</button>` : ""}
            <button class="btn-mini btn-inspect">Ver Foto</button>
            <button class="btn-mini btn-danger btn-delete" title="Remover captura">Excluir</button>
          </div>
        </div>
      `;

      const thumbEl = card.querySelector(".capture-thumb");
      thumbEl.addEventListener("click", () => openLightbox(cap));
      card.querySelector(".btn-inspect").addEventListener("click", () => openLightbox(cap));
      const deleteBtn = card.querySelector(".btn-delete");
      if (state.deletingCaptureIds.has(cap.captureId)) {
        deleteBtn.disabled = true;
        deleteBtn.textContent = "Excluindo...";
      }
      deleteBtn.addEventListener("click", () => deleteCapture(cap, deleteBtn));
      const centerBtn = card.querySelector(".btn-center");
      if (centerBtn) {
        centerBtn.addEventListener("click", () => centerOnCapture(cap));
      }
      const cfgBtn = card.querySelector(".btn-layer-cfg");
      if (cfgBtn) {
        cfgBtn.addEventListener("click", () => {
          if (photoConfig) photoConfig.open(cap.captureId);
        });
      }
      container.appendChild(card);
    }
  }

  async function refreshAll() {
    try {
      const [statsRes, capsRes, overlaysRes] = await Promise.all([
        fetch("/api/observatory/stats"),
        fetch("/api/captures"),
        fetch("/api/observatory/overlays"),
      ]);

      const st = statsRes.ok ? await statsRes.json() : null;
      const caps = capsRes.ok ? await capsRes.json() : null;
      const ov = overlaysRes.ok ? await overlaysRes.json() : null;

      let shouldRefreshOverlaps = false;

      if (caps) {
        state.captures = caps;
        renderCaptures();
      }

      // Apply overlays & activeChunks BEFORE any mosaic tile reload so Sphere Viewer
      // always requests the exact newly published chunks.
      if (ov) {
        if (ov.catalog) state.catalog = ov.catalog;
        state.footprints = ov.footprints || [];
        if (Array.isArray(ov.activeChunks)) {
          state.activeChunks = ov.activeChunks;
          if (sphereViewer) sphereViewer.setActiveChunks(ov.activeChunks);
        }
        redrawActiveOverlays();
      }

      if (st) {
        const rs = st.reprocessStatus || null;
        const reprocessRunning =
          st.activeJob === "REPROCESS_MOSAIC" ||
          (rs && (rs.state === "queued" || rs.state === "running"));

        document.getElementById("statCompleted").textContent = st.completedCaptures;
        document.getElementById("statTotal").textContent = `${st.totalCaptures} recebidas`;
        document.getElementById("statIntegration").textContent = formatDuration(st.totalIntegrationSec);

        const missingExpEl = document.getElementById("statMissingExposure");
        if (missingExpEl) {
          const missingCount = Number(st.missingExposureCaptures || 0);
          if (missingCount > 0) {
            missingExpEl.textContent = `${missingCount} ${missingCount === 1 ? "imagem" : "imagens"} sem dados de exposição`;
            missingExpEl.classList.remove("hidden");
          } else {
            missingExpEl.textContent = "";
            missingExpEl.classList.add("hidden");
          }
        }

        document.getElementById("statProcessing").textContent =
          st.pythonEngineOnline === false
            ? "Motor Python offline!"
            : reprocessRunning
              ? (rs?.phase || "Reconstruindo mosaico...")
              : `${st.processingCaptures} em fila`;
        document.getElementById("statCoverage").textContent = `${Number(st.skyCoveragePct || 0).toFixed(3)}%`;
        document.getElementById("statCoverageDeg").textContent = `${Number(st.skyCoverageSqDeg || 0).toFixed(1)} deg² mapeados`;

        const retryBtn = document.getElementById("btnRetryFailed");
        if (st.failedCaptures > 0) {
          retryBtn.textContent = `Re-resolver Falhas (${st.failedCaptures})`;
          retryBtn.classList.remove("hidden");
        } else {
          retryBtn.classList.add("hidden");
        }

        const urlsEl = document.getElementById("lanUrls");
        urlsEl.textContent = (st.localLanUrls && st.localLanUrls.length)
          ? st.localLanUrls.join("  |  ")
          : window.location.origin;

        renderHardwareStatus(st.hardware, st.pythonEngineOnline);

        // Live reprocess button & notification status tracking
        let reprocessJustCompleted = false;
        if (st.pythonEngineOnline === false) {
          if (state.trackedReprocessJobId !== null) {
            state.trackedReprocessJobId = null;
            stopFastReprocessPolling();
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
          startFastReprocessPolling();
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
              stopFastReprocessPolling();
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
              stopFastReprocessPolling();
              upsertToast("reprocess", {
                kind: "err",
                title: "Erro ao reprocessar mosaico",
                detail: rs.errorMessage || "Ocorreu uma falha inesperada no motor científico.",
                autoHideMs: 8000,
              });
              state.reprocessActionLabel = "Reprocessamento";
            }
          } else if (state.trackedReprocessJobId === null) {
            stopFastReprocessPolling();
          }
        }

        const isInitial = state.lastCompletedCount === -1;
        const versionChanged =
          !isInitial &&
          st.mosaicVersion > 0 &&
          st.mosaicVersion !== state.lastMosaicVersion;
        const completedChanged =
          !isInitial && st.completedCaptures !== state.lastCompletedCount;

        if (isInitial || completedChanged || reprocessJustCompleted) {
          shouldRefreshOverlaps = true;
        }

        if (st.mosaicVersion > 0) {
          state.lastMosaicVersion = st.mosaicVersion;
        }
        state.lastCompletedCount = st.completedCaptures;

        if (reprocessJustCompleted) {
          reloadMosaicPreservingView(rs?.mosaicVersion || st.mosaicVersion || Date.now(), true);
        } else if (!reprocessRunning) {
          if (versionChanged || (completedChanged && st.completedCaptures >= 0)) {
            reloadMosaicPreservingView(st.mosaicVersion || Date.now(), st.completedCaptures === 0);
          } else if (isInitial && sphereViewer && st.mosaicVersion > 0) {
            sphereViewer.invalidateTiles(st.mosaicVersion);
          }
        }
      }

      if (shouldRefreshOverlaps && photoConfig) {
        photoConfig.refreshOverlapBadge();
      }
    } catch (err) {
      console.error("Refresh error:", err);
    }
  }

  // Controls
  document.getElementById("btnRefresh").addEventListener("click", () => {
    refreshAll();
    if (photoConfig) photoConfig.refreshOverlapBadge();
  });

  document.getElementById("btnRetryFailed").addEventListener("click", async () => {
    await fetch("/api/captures/retry-failed", { method: "POST" });
    refreshAll();
  });

  document.getElementById("btnNightMode").addEventListener("click", () => {
    state.nightMode = !state.nightMode;
    document.body.classList.toggle("night-mode", state.nightMode);
    if (sphereViewer) sphereViewer.setNightMode(state.nightMode);
    redrawActiveOverlays();
  });

  btnReprocess.addEventListener("click", async () => {
    if (btnReprocess.disabled) return;
    await requestMosaicReprocess("Reprocessamento", {
      initialTitle: "Reprocessando mosaico...",
      initialDetail: "Reconstruindo todas as fotos integradas e atualizando os tiles...",
    });
  });

  // Single Upload Modal
  const modal = document.getElementById("uploadModal");
  const uploadStatus = document.getElementById("uploadStatus");
  document.getElementById("btnUploadModal").addEventListener("click", () => {
    uploadStatus.textContent = "";
    modal.classList.remove("hidden");
  });
  document.getElementById("btnCloseModal").addEventListener("click", () => modal.classList.add("hidden"));
  document.getElementById("btnCancelUpload").addEventListener("click", () => modal.classList.add("hidden"));

  document.getElementById("uploadForm").addEventListener("submit", async (e) => {
    e.preventDefault();
    const imgInput = document.getElementById("fileImage");
    const telInput = document.getElementById("fileTelemetry");
    if (!imgInput.files.length) return;

    const fd = new FormData();
    fd.append("image", imgInput.files[0]);
    if (telInput.files.length) {
      fd.append("telemetry.json", telInput.files[0]);
    }

    uploadStatus.textContent = "Enviando para o motor científico...";
    const res = await fetch("/api/captures/upload", { method: "POST", body: fd });
    if (res.ok) {
      uploadStatus.textContent = "Recebido! Resolvendo astrometria em segundo plano...";
      e.target.reset();
      setTimeout(() => {
        modal.classList.add("hidden");
        refreshAll();
      }, 800);
    } else {
      const txt = await res.text();
      uploadStatus.textContent = `Erro: ${txt}`;
    }
  });

  // --- Batch Import Modal ---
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

    // Also attach JSONs dropped separately to already-queued images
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

  function renderBatchList() {
    const items = state.batchItems;
    if (!items.length) {
      batchSummary.textContent = "Nenhum arquivo selecionado.";
      batchFileList.classList.add("hidden");
      btnClearBatch.classList.add("hidden");
      btnSubmitBatch.disabled = true;
      batchFileList.innerHTML = "";
      return;
    }

    const totalSize = items.reduce((acc, it) => acc + it.imageFile.size, 0);
    batchSummary.textContent = `${items.length} foto(s) pronta(s) • ${formatBytes(totalSize)}`;
    batchFileList.classList.remove("hidden");
    btnClearBatch.classList.toggle("hidden", state.batchUploading);
    btnSubmitBatch.disabled = state.batchUploading;

    batchFileList.innerHTML = "";
    for (const it of items) {
      const row = document.createElement("div");
      row.className = "batch-file-row";
      const badgeLabel =
        it.status === "pending"
          ? it.detail
          : it.status === "uploading"
            ? "Enviando..."
            : it.status === "queued"
              ? "Na fila"
              : "Erro";
      row.innerHTML = `
        <span class="batch-file-name" title="${escapeHtml(it.imageFile.name)}">${escapeHtml(it.imageFile.name)}</span>
        <span class="batch-file-size">${formatBytes(it.imageFile.size)}</span>
        <span class="batch-file-badge batch-badge-${it.status}">${escapeHtml(badgeLabel)}</span>
      `;
      batchFileList.appendChild(row);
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

  document.getElementById("btnBatchModal").addEventListener("click", () => {
    batchProgressWrap.classList.add("hidden");
    batchStatus.textContent = "";
    renderBatchList();
    batchModal.classList.remove("hidden");
  });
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
    const queue = state.batchItems.filter((it) => it.status === "pending" || it.status === "error");
    if (!queue.length || state.batchUploading) return;

    state.batchUploading = true;
    batchProgressWrap.classList.remove("hidden");
    renderBatchList();

    let completed = 0;
    let okCount = 0;
    let errCount = 0;
    const total = queue.length;
    let cursor = 0;

    async function worker() {
      while (cursor < total) {
        const idx = cursor++;
        const item = queue[idx];
        item.status = "uploading";
        renderBatchList();

        const fd = new FormData();
        fd.append("image", item.imageFile);
        if (item.telemetryFile) {
          fd.append("telemetry.json", item.telemetryFile);
        }

        try {
          const res = await fetch("/api/captures/upload", { method: "POST", body: fd });
          if (res.ok) {
            item.status = "queued";
            okCount++;
          } else {
            item.status = "error";
            errCount++;
          }
        } catch {
          item.status = "error";
          errCount++;
        }

        completed++;
        const pct = Math.round((completed / total) * 100);
        batchProgressFill.style.width = `${pct}%`;
        batchStatus.textContent = `Enviando ${completed} / ${total} fotos (${okCount} na fila${errCount ? `, ${errCount} falha(s)` : ""})...`;
        renderBatchList();
      }
    }

    await Promise.all([worker(), worker()]);
    state.batchUploading = false;
    batchStatus.textContent = errCount
      ? `Concluído: ${okCount} foto(s) enviada(s), ${errCount} falha(s).`
      : `Lote enviado (${okCount}/${total})! Resolvendo astrometria e montando mosaico em segundo plano...`;
    renderBatchList();
    refreshAll();

    if (errCount === 0) {
      setTimeout(() => {
        resetBatchModal();
        batchModal.classList.add("hidden");
      }, 900);
    }
  });

  refreshAll();
  setInterval(refreshAll, 3000);
})();
