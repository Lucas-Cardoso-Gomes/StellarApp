(() => {
  const MOSAIC_W = 16384;
  const MOSAIC_H = 8192;

  const state = {
    captures: [],
    footprints: [],
    catalog: { constellations: [], objects: [] },
    selectedCaptureId: null,
    lastCompletedCount: -1,
    nightMode: false,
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
    const s = Math.max(0, Math.round(sec || 0));
    const hrs = Math.floor(s / 3600);
    const mins = Math.floor((s % 3600) / 60);
    if (hrs > 0) return `${hrs}h ${mins}m`;
    if (mins > 0) return `${mins}m ${s % 60}s`;
    return `${s}s`;
  }

  // --- Initialize OpenSeadragon ---
  const viewer = OpenSeadragon({
    id: "osdViewer",
    tileSources: "/mosaic_tiles/sky_mosaic.dzi",
    showNavigator: true,
    navigatorPosition: "TOP_RIGHT",
    animationTime: 0.5,
    blendTime: 0.1,
    minZoomImageRatio: 0.8,
    maxZoomPixelRatio: 8,
    visibilityRatio: 0.4,
    constrainDuringPan: false,
    showNavigationControl: true,
    crossOriginPolicy: "Anonymous",
  });

  const osdEl = document.getElementById("osdViewer");
  const canvas = document.getElementById("skyOverlayCanvas");
  const ctx = canvas.getContext("2d");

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

      // RA meridians every 2 hours (30 deg)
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

      // Dec parallels every 30 deg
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
          if (Math.abs(ra2 - ra1) > 180) continue; // skip RA=0/360 seam jump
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
        ctx.strokeStyle = isSel ? "#22c55e" : footColor;
        ctx.lineWidth = isSel ? 2.4 : 1.3;
        ctx.fillStyle = isSel ? "rgba(34, 197, 94, 0.12)" : "rgba(56, 189, 248, 0.06)";

        // Split strokes if polygon wraps across RA=0/360 boundary
        ctx.beginPath();
        let prevRa = poly[0][0];
        let p0 = raDecToPixel(poly[0][0], poly[0][1]);
        let s0 = imgPtToScreen(p0.x, p0.y);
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
      ctx.restore();
    }
  }

  viewer.addHandler("open", drawOverlays);
  viewer.addHandler("update-viewport", drawOverlays);
  viewer.addHandler("animation", drawOverlays);
  window.addEventListener("resize", drawOverlays);

  ["chkGrid", "chkConstellations", "chkDso", "chkFootprints"].forEach((id) => {
    document.getElementById(id).addEventListener("change", drawOverlays);
  });

  // Live RA/Dec Cursor HUD + Click Inspect
  osdEl.addEventListener("mousemove", (evt) => {
    if (!viewer.world.getItemCount()) return;
    const rect = osdEl.getBoundingClientRect();
    const webPt = new OpenSeadragon.Point(evt.clientX - rect.left, evt.clientY - rect.top);
    const vpPt = viewer.viewport.pointFromPixel(webPt);
    const imgPt = viewer.viewport.viewportToImageCoordinates(vpPt);
    const { ra, dec } = pixelToRaDec(imgPt.x, imgPt.y);

    if (dec >= -90 && dec <= 90) {
      document.getElementById("hudRa").textContent = formatRaHms(ra);
      document.getElementById("hudDec").textContent = formatDecDms(dec);
      document.getElementById("hudDeg").textContent = `${ra.toFixed(3)}°, ${dec.toFixed(3)}°`;
    }
  });

  viewer.addHandler("canvas-click", (evt) => {
    if (!evt.quick || !viewer.world.getItemCount()) return;
    const vpPt = viewer.viewport.pointFromPixel(evt.position);
    const imgPt = viewer.viewport.viewportToImageCoordinates(vpPt);
    const { ra, dec } = pixelToRaDec(imgPt.x, imgPt.y);

    const popup = document.getElementById("inspectPopup");
    let nearestObj = null;
    let bestSep = 4.0;
    for (const obj of state.catalog?.objects || []) {
      const d = Math.hypot((obj.ra - ra) * Math.cos((dec * Math.PI) / 180), obj.dec - dec);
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
        ? `<br/><br/><strong>Objeto Próximo:</strong> ${nearestObj.id} — ${nearestObj.name} (Mag ${nearestObj.mag})`
        : "");
    popup.classList.remove("hidden");
  });

  function centerOnCapture(cap) {
    if (cap.solvedRaDeg == null || cap.solvedDecDeg == null) return;
    state.selectedCaptureId = cap.captureId;
    renderCaptures();
    drawOverlays();

    const p = raDecToPixel(cap.solvedRaDeg, cap.solvedDecDeg);
    const vpCenter = viewer.viewport.imageToViewportCoordinates(p.x, p.y);
    const fovDeg = Math.max(10, cap.solvedFovHorizontalDeg || 45);
    const zoomRatio = Math.min(24, Math.max(1.5, 360.0 / (fovDeg * 1.4)));
    viewer.viewport.panTo(vpCenter);
    viewer.viewport.zoomTo(zoomRatio);
  }

  function renderCaptures() {
    const container = document.getElementById("capturesList");
    if (!state.captures.length) {
      container.innerHTML =
        '<div class="empty-state">Nenhuma captura integrada ainda. Envie pelo app AstroStacker ou clique em "+ Upload Manual".</div>';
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
      if (cap.rmsErrorArcsec != null) detailParts.push(`RMS ${cap.rmsErrorArcsec.toFixed(1)}"`);
      if (cap.matchedStars != null) detailParts.push(`${cap.matchedStars}★`);
      if (cap.totalIntegrationSec != null) detailParts.push(`${Math.round(cap.totalIntegrationSec)}s`);

      card.innerHTML = `
        <img class="capture-thumb" src="${thumbUrl}" alt="Preview" onerror="this.style.visibility='hidden'" />
        <div class="capture-meta">
          <div class="capture-top">
            <span class="capture-id">${cap.captureId.slice(0, 8)}…</span>
            <span class="status-badge status-${cap.status}">${cap.status}</span>
          </div>
          <div class="capture-coords">${coordsText}</div>
          <div class="capture-detail">${detailParts.join(" • ") || (cap.deviceModel || "Upload Manual")}</div>
          <div class="capture-actions">
            ${
              cap.status === "COMPLETED"
                ? `<button class="btn-mini btn-center">Centralizar</button>`
                : ""
            }
          </div>
        </div>
      `;

      const centerBtn = card.querySelector(".btn-center");
      if (centerBtn) {
        centerBtn.addEventListener("click", () => centerOnCapture(cap));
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

      if (statsRes.ok) {
        const st = await statsRes.json();
        document.getElementById("statCompleted").textContent = st.completedCaptures;
        document.getElementById("statTotal").textContent = `${st.totalCaptures} recebidas`;
        document.getElementById("statIntegration").textContent = formatDuration(st.totalIntegrationSec);
        document.getElementById("statProcessing").textContent = `${st.processingCaptures} em fila`;
        document.getElementById("statCoverage").textContent = `${Number(st.skyCoveragePct || 0).toFixed(3)}%`;
        document.getElementById("statCoverageDeg").textContent = `${Number(st.skyCoverageSqDeg || 0).toFixed(1)} deg² mapeados`;

        const urlsEl = document.getElementById("lanUrls");
        urlsEl.textContent = (st.localLanUrls && st.localLanUrls.length)
          ? st.localLanUrls.join("  |  ")
          : window.location.origin;

        // Reload DeepZoom mosaic tiles cleanly whenever a new capture finishes
        if (state.lastCompletedCount !== -1 && st.completedCaptures > state.lastCompletedCount) {
          viewer.open(`/mosaic_tiles/sky_mosaic.dzi?t=${Date.now()}`);
        }
        state.lastCompletedCount = st.completedCaptures;
      }

      if (capsRes.ok) {
        state.captures = await capsRes.json();
        renderCaptures();
      }

      if (overlaysRes.ok) {
        const ov = await overlaysRes.json();
        if (ov.catalog) state.catalog = ov.catalog;
        state.footprints = ov.footprints || [];
        drawOverlays();
      }
    } catch (err) {
      console.error("Refresh error:", err);
    }
  }

  // Controls
  document.getElementById("btnRefresh").addEventListener("click", refreshAll);

  document.getElementById("btnNightMode").addEventListener("click", () => {
    state.nightMode = !state.nightMode;
    document.body.classList.toggle("night-mode", state.nightMode);
    drawOverlays();
  });

  document.getElementById("btnReprocess").addEventListener("click", async () => {
    await fetch("/api/mosaic/reprocess", { method: "POST" });
    setTimeout(() => {
      viewer.open(`/mosaic_tiles/sky_mosaic.dzi?t=${Date.now()}`);
      refreshAll();
    }, 1500);
  });

  // Upload modal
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

  refreshAll();
  setInterval(refreshAll, 3000);
})();
