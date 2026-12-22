/* StellarApp — Coverage Heatmap Overlay from GET /api/coverage/grid
 * Color scale by integration seconds (log-scaled) + floating legend. */
(() => {
  const U = window.SkyUtil;
  const App = window.StellarApp;
  if (!U || !App) return;

  const LS_ENABLED = "stellar_overlay_coverage";
  let enabled = Boolean(U.lsGet(LS_ENABLED, false));
  let gridData = null; // { raCells, decCells, cells, maxVal, minPos }
  let fetchedVersion = null;
  let endpointNotFound = false;

  // Color ramp: sky-blue -> emerald -> yellow -> orange -> red (or red intensity in nightMode)
  function colorForRatio(t, nightMode) {
    const x = U.clamp(t, 0, 1);
    if (nightMode) {
      const r = Math.round(90 + 165 * x);
      const a = 0.14 + 0.42 * x;
      return `rgba(${r}, 12, 12, ${a.toFixed(3)})`;
    }
    const stops = [
      [14, 165, 233],
      [34, 197, 94],
      [250, 204, 21],
      [249, 115, 22],
      [239, 68, 68],
    ];
    const scaled = x * (stops.length - 1);
    const i = Math.min(stops.length - 2, Math.floor(scaled));
    const f = scaled - i;
    const c0 = stops[i];
    const c1 = stops[i + 1];
    const r = Math.round(c0[0] + (c1[0] - c0[0]) * f);
    const g = Math.round(c0[1] + (c1[1] - c0[1]) * f);
    const b = Math.round(c0[2] + (c1[2] - c0[2]) * f);
    const a = 0.18 + 0.36 * x;
    return `rgba(${r}, ${g}, ${b}, ${a.toFixed(3)})`;
  }

  function computeFallbackGrid() {
    const raCells = 72;
    const decCells = 36;
    const cells = new Float32Array(raCells * decCells);
    const caps = (App.getCaptures() || []).filter((c) => c && c.status === "COMPLETED" && c.isVisible !== false && c.footprintJson);
    const fps = caps
      .map((c) => ({
        exp: Math.max(1, Number(c.totalIntegrationSec) || 1),
        fp: U.prepareFootprint(c.footprintJson, c.solvedRaDeg, c.solvedDecDeg),
      }))
      .filter((x) => x.fp);

    const raStep = 360 / raCells;
    const decStep = 180 / decCells;
    for (let row = 0; row < decCells; row++) {
      const dec = 90 - (row + 0.5) * decStep;
      for (let col = 0; col < raCells; col++) {
        const ra = (col + 0.5) * raStep;
        let sum = 0;
        for (const item of fps) {
          if (U.footprintContains(item.fp, ra, dec)) sum += item.exp;
        }
        cells[row * raCells + col] = sum;
      }
    }
    return buildGridStats(raCells, decCells, Array.from(cells), true);
  }

  function buildGridStats(raCells, decCells, cells, isFallback = false) {
    let maxVal = 0;
    let minPos = Infinity;
    for (let i = 0; i < cells.length; i++) {
      const v = Number(cells[i]) || 0;
      if (v > maxVal) maxVal = v;
      if (v > 0 && v < minPos) minPos = v;
    }
    return {
      raCells,
      decCells,
      cells,
      maxVal,
      minPos: Number.isFinite(minPos) ? minPos : 0,
      isFallback,
    };
  }

  async function fetchGrid(force = false) {
    const curVer = App.getState().capturesVersion;
    if (!force && gridData && fetchedVersion === curVer) return gridData;

    if (!endpointNotFound) {
      const res = await U.fetchJson("/api/coverage/grid?raCells=72&decCells=36");
      if (res.ok && res.data && Array.isArray(res.data.cells)) {
        gridData = buildGridStats(
          Number(res.data.raCells) || 72,
          Number(res.data.decCells) || 36,
          res.data.cells,
          false
        );
        fetchedVersion = curVer;
        updateLegend();
        App.requestRedraw();
        return gridData;
      }
      if (res.notFound) {
        endpointNotFound = true;
      }
    }

    // Graceful client-side fallback when endpoint is 404
    gridData = computeFallbackGrid();
    fetchedVersion = curVer;
    updateLegend();
    App.requestRedraw();
    return gridData;
  }

  // Legend DOM element inside #pageSky
  let legendEl = null;
  function ensureLegend() {
    if (legendEl) return legendEl;
    const host = document.getElementById("pageSky");
    if (!host) return null;
    legendEl = document.createElement("div");
    legendEl.id = "coverageLegend";
    legendEl.className = "coverage-legend hidden";
    legendEl.setAttribute("aria-label", "Legenda do mapa de calor de cobertura");
    legendEl.innerHTML = `
      <div class="coverage-legend-title">Profundidade (Integração)</div>
      <div class="coverage-legend-bar"></div>
      <div class="coverage-legend-ticks">
        <span id="covMinTick">0s</span>
        <span id="covMidTick">--</span>
        <span id="covMaxTick">--</span>
      </div>
    `;
    host.appendChild(legendEl);
    return legendEl;
  }

  function updateLegend() {
    const el = ensureLegend();
    if (!el) return;
    el.classList.toggle("hidden", !enabled || !gridData || gridData.maxVal <= 0);
    if (!gridData || gridData.maxVal <= 0) return;
    const minT = el.querySelector("#covMinTick");
    const midT = el.querySelector("#covMidTick");
    const maxT = el.querySelector("#covMaxTick");
    const lo = gridData.minPos || 0;
    const hi = gridData.maxVal;
    const mid = Math.sqrt(Math.max(1, lo) * Math.max(1, hi));
    if (minT) minT.textContent = U.formatDuration(lo);
    if (midT) midT.textContent = U.formatDuration(mid);
    if (maxT) maxT.textContent = U.formatDuration(hi);
  }

  const toggleEl = U.addLayerToggle({
    id: "chkCoverage",
    label: "Cobertura",
    checked: enabled,
    title: "Mapa de calor de cobertura e tempo total de integração por região do céu",
    onChange: (checked) => {
      enabled = Boolean(checked);
      U.lsSet(LS_ENABLED, enabled);
      if (enabled) fetchGrid(false);
      updateLegend();
      App.requestRedraw();
      App.emit("overlaychange");
    },
  });

  App.registerOverlayFlag(
    "coverage",
    () => enabled,
    (v) => {
      enabled = Boolean(v);
      U.lsSet(LS_ENABLED, enabled);
      if (toggleEl) toggleEl.checked = enabled;
      if (enabled) fetchGrid(false);
      updateLegend();
    }
  );

  App.registerOverlayRenderer(
    "coverage",
    (ctx, proj) => {
      if (!enabled || !gridData || gridData.maxVal <= 0) return;
      const { raCells, decCells, cells, maxVal } = gridData;
      const raStep = 360 / raCells;
      const decStep = 180 / decCells;
      const logMax = Math.log1p(maxVal);

      for (let row = 0; row < decCells; row++) {
        const decHi = 90 - row * decStep;
        const decLo = decHi - decStep;
        const rowOffset = row * raCells;
        for (let col = 0; col < raCells; col++) {
          const val = Number(cells[rowOffset + col]) || 0;
          if (val <= 0) continue;

          const ra0 = col * raStep;
          const ra1 = (col + 1) * raStep;
          const ratio = logMax > 0 ? Math.log1p(val) / logMax : 1;

          if (proj.mode === "sphere") {
            const p00 = proj.project(ra0, decHi);
            const p10 = proj.project(ra1, decHi);
            const p11 = proj.project(ra1, decLo);
            const p01 = proj.project(ra0, decLo);
            if (!p00 || !p10 || !p11 || !p01) continue;
            if (
              Math.max(p00.x, p10.x, p11.x, p01.x) < -20 ||
              Math.min(p00.x, p10.x, p11.x, p01.x) > proj.w + 20 ||
              Math.max(p00.y, p10.y, p11.y, p01.y) < -20 ||
              Math.min(p00.y, p10.y, p11.y, p01.y) > proj.h + 20
            ) {
              continue;
            }
            ctx.fillStyle = colorForRatio(ratio, proj.nightMode);
            ctx.beginPath();
            ctx.moveTo(p00.x, p00.y);
            ctx.lineTo(p10.x, p10.y);
            ctx.lineTo(p11.x, p11.y);
            ctx.lineTo(p01.x, p01.y);
            ctx.closePath();
            ctx.fill();
          } else {
            // In 2D equirectangular, RA decreases left -> right (ra1 is to the left of ra0)
            const tl = proj.project(ra1 - 1e-4, decHi);
            const br = proj.project(ra0 + 1e-4, decLo);
            if (!tl || !br) continue;
            const x = Math.min(tl.x, br.x);
            const y = Math.min(tl.y, br.y);
            const rw = Math.abs(br.x - tl.x);
            const rh = Math.abs(br.y - tl.y);
            if (x + rw < -10 || x > proj.w + 10 || y + rh < -10 || y > proj.h + 10) continue;
            ctx.fillStyle = colorForRatio(ratio, proj.nightMode);
            ctx.fillRect(x, y, rw + 0.6, rh + 0.6);
          }
        }
      }
    },
    { layer: "under", zIndex: -10 }
  );

  App.on("captures", () => {
    fetchedVersion = null;
    if (enabled) fetchGrid(true);
  });

  if (enabled) {
    fetchGrid(false);
  }

  // Expose grid fetcher for planner.js (uncovered cells > 30° altitude)
  window.StellarCoverage = {
    getGrid: () => fetchGrid(false),
  };
})();
