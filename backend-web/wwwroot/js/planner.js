/* StellarApp — Night Planner in Sphere "Cúpula" (Dome) mode:
 * - Local horizon + alt/az grid from observer lat/lon (geolocation or manual, persisted in localStorage)
 * - Time offset slider (-12h .. +12h)
 * - Highlights uncovered sky cells above 30° altitude
 * - Lists "Sugestões para hoje à noite" (biggest uncovered regions + visible missing Messier objects) */
(() => {
  const U = window.SkyUtil;
  const App = window.StellarApp;
  if (!U || !App) return;

  const LS_LOC = "stellar_planner_location_v1";
  const LS_SHOW = "stellar_planner_overlay_v1";

  const savedLoc = U.lsGet(LS_LOC, { lat: -23.55, lon: -46.63 });
  let obsLat = Number.isFinite(Number(savedLoc?.lat)) ? U.clamp(Number(savedLoc.lat), -90, 90) : -23.55;
  let obsLon = Number.isFinite(Number(savedLoc?.lon)) ? U.clamp(Number(savedLoc.lon), -180, 180) : -46.63;
  let timeOffsetMin = 0;
  let overlayEnabled = Boolean(U.lsGet(LS_SHOW, false));
  let coverageGrid = null;

  function getPlanDate() {
    return new Date(Date.now() + timeOffsetMin * 60000);
  }

  function formatPlanTime(dt) {
    return dt.toLocaleString("pt-BR", {
      day: "2-digit",
      month: "2-digit",
      hour: "2-digit",
      minute: "2-digit",
    });
  }

  function azToCompass(az) {
    const dirs = ["N", "NE", "L", "SE", "S", "SO", "O", "NO"];
    return dirs[Math.round(U.normRa(az) / 45) % 8];
  }

  async function ensureGrid() {
    if (window.StellarCoverage?.getGrid) {
      coverageGrid = await window.StellarCoverage.getGrid();
    }
    return coverageGrid;
  }

  function computeSuggestions() {
    const dt = getPlanDate();
    const gapTargets = [];

    // 1. Uncovered sky regions above 30° altitude
    if (coverageGrid && Array.isArray(coverageGrid.cells)) {
      const { raCells, decCells, cells } = coverageGrid;
      const raStep = 360 / raCells;
      const decStep = 180 / decCells;
      // Aggregate into coarse 3x3 patches (15°x15°) to find biggest contiguous holes overhead
      for (let r = 1; r < decCells - 1; r += 3) {
        const dec = 90 - (r + 0.5) * decStep;
        for (let c = 0; c < raCells; c += 3) {
          const ra = (c + 0.5) * raStep;
          const horiz = U.raDecToAltAz(ra, dec, obsLat, obsLon, dt);
          if (horiz.alt < 32) continue;
          let emptyCnt = 0;
          for (let dr = -1; dr <= 1; dr++) {
            const rr = U.clamp(r + dr, 0, decCells - 1);
            for (let dc = -1; dc <= 1; dc++) {
              const cc = (c + dc + raCells) % raCells;
              if (!(Number(cells[rr * raCells + cc]) > 0)) emptyCnt++;
            }
          }
          if (emptyCnt >= 6) {
            gapTargets.push({
              ra,
              dec,
              alt: horiz.alt,
              az: horiz.az,
              emptyCnt,
              score: emptyCnt * 12 + horiz.alt,
            });
          }
        }
      }
      gapTargets.sort((a, b) => b.score - a.score);
    }

    // 2. Visible missing Messier objects above 30° altitude
    const messierTargets = [];
    const prog = window.StellarMessierProgress?.getProgress?.();
    if (prog && Array.isArray(prog.rows)) {
      for (const r of prog.rows) {
        if (!r.isMessier || r.captured) continue;
        const horiz = U.raDecToAltAz(Number(r.obj.ra), Number(r.obj.dec), obsLat, obsLon, dt);
        if (horiz.alt >= 30) {
          messierTargets.push({
            obj: r.obj,
            alt: horiz.alt,
            az: horiz.az,
            score: horiz.alt * 1.2 - (Number(r.obj.mag) || 10) * 3,
          });
        }
      }
      messierTargets.sort((a, b) => b.score - a.score);
    }

    return {
      gaps: gapTargets.slice(0, 6),
      messier: messierTargets.slice(0, 8),
    };
  }

  function flyToDomeTarget(ra, dec, fov, label) {
    App.flyTo(ra, dec, fov, {
      mode: "sphere",
      sphereSubMode: "dome",
      popupLabel: label,
    });
  }

  async function renderPanel() {
    if (!panel || !panel.isOpen()) return;
    await ensureGrid();
    const dt = getPlanDate();
    const lst = U.lstDeg(dt, obsLon);
    const { gaps, messier } = computeSuggestions();

    panel.body.innerHTML = `
      <div class="planner-loc-grid">
        <label class="planner-field">
          <span>Latitude (°)</span>
          <input type="number" id="plannerLat" step="0.01" min="-90" max="90" value="${obsLat.toFixed(2)}" />
        </label>
        <label class="planner-field">
          <span>Longitude (°)</span>
          <input type="number" id="plannerLon" step="0.01" min="-180" max="180" value="${obsLon.toFixed(2)}" />
        </label>
        <button type="button" id="btnPlannerGps" class="btn-mini" title="Detectar localização pelo navegador">📍 GPS</button>
      </div>

      <div class="planner-time-box">
        <div class="planner-time-row">
          <span>${U.escapeHtml(formatPlanTime(dt))}</span>
          <span>LST ${U.escapeHtml(U.formatRaHms(lst).slice(0, 8))}</span>
        </div>
        <input type="range" id="plannerTimeSlider" min="-720" max="720" step="15" value="${timeOffsetMin}" aria-label="Deslocamento de horário para planejamento noturno" />
        <div class="planner-time-row">
          <span class="subtitle">${timeOffsetMin === 0 ? "Agora" : `${timeOffsetMin > 0 ? "+" : ""}${(timeOffsetMin / 60).toFixed(2)}h`}</span>
          <div style="display:flex;gap:4px;">
            <button type="button" id="btnPlannerNow" class="btn-mini">Agora</button>
            <button type="button" id="btnPlannerOpenDome" class="btn-mini">Abrir na Cúpula</button>
          </div>
        </div>
      </div>

      <label class="toggle-chip" style="justify-content:space-between;">
        <span><input type="checkbox" id="chkPlannerOverlay" ${overlayEnabled ? "checked" : ""} /> Horizonte, Grade Alt/Az &amp; Lacunas (&gt;30°)</span>
      </label>

      <div class="planner-section-title">Sugestões para hoje à noite — Lacunas (&gt;30° alt.)</div>
      <div class="planner-list" id="plannerGapsList"></div>

      <div class="planner-section-title">Messier faltantes visíveis agora (&gt;30° alt.)</div>
      <div class="planner-list" id="plannerMessierList"></div>
    `;

    const latInput = panel.body.querySelector("#plannerLat");
    const lonInput = panel.body.querySelector("#plannerLon");
    const saveLoc = () => {
      const la = Number(latInput.value);
      const lo = Number(lonInput.value);
      if (Number.isFinite(la) && Number.isFinite(lo)) {
        obsLat = U.clamp(la, -90, 90);
        obsLon = U.clamp(lo, -180, 180);
        U.lsSet(LS_LOC, { lat: obsLat, lon: obsLon });
        App.requestRedraw();
        renderPanel();
      }
    };
    latInput?.addEventListener("change", saveLoc);
    lonInput?.addEventListener("change", saveLoc);

    panel.body.querySelector("#btnPlannerGps")?.addEventListener("click", () => {
      if (!navigator.geolocation) {
        App.toast("planner_gps", {
          kind: "warn",
          title: "Geolocalização indisponível",
          detail: "Informe sua latitude e longitude manualmente.",
          autoHideMs: 4000,
        });
        return;
      }
      navigator.geolocation.getCurrentPosition(
        (pos) => {
          obsLat = Number(pos.coords.latitude.toFixed(4));
          obsLon = Number(pos.coords.longitude.toFixed(4));
          U.lsSet(LS_LOC, { lat: obsLat, lon: obsLon });
          App.requestRedraw();
          renderPanel();
          App.toast("planner_gps", {
            kind: "ok",
            title: "Localização atualizada",
            detail: `${obsLat.toFixed(2)}°, ${obsLon.toFixed(2)}°`,
            autoHideMs: 3000,
          });
        },
        () => {
          App.toast("planner_gps", {
            kind: "warn",
            title: "Permissão de localização negada",
            detail: "Digite latitude e longitude manualmente (salvas localmente).",
            autoHideMs: 4000,
          });
        },
        { timeout: 8000 }
      );
    });

    const slider = panel.body.querySelector("#plannerTimeSlider");
    slider?.addEventListener("input", () => {
      timeOffsetMin = Number(slider.value) || 0;
      App.requestRedraw();
      const dtNow = getPlanDate();
      const row0 = panel.body.querySelector(".planner-time-row");
      if (row0) {
        row0.children[0].textContent = formatPlanTime(dtNow);
        row0.children[1].textContent = `LST ${U.formatRaHms(U.lstDeg(dtNow, obsLon)).slice(0, 8)}`;
      }
    });
    slider?.addEventListener("change", () => renderPanel());

    panel.body.querySelector("#btnPlannerNow")?.addEventListener("click", () => {
      timeOffsetMin = 0;
      App.requestRedraw();
      renderPanel();
    });

    panel.body.querySelector("#btnPlannerOpenDome")?.addEventListener("click", () => {
      overlayEnabled = true;
      U.lsSet(LS_SHOW, true);
      const zenith = U.altAzToRaDec(89.0, 0, obsLat, obsLon, getPlanDate());
      flyToDomeTarget(zenith.ra, zenith.dec, 105, "Zênite Local (Cúpula)");
      renderPanel();
    });

    panel.body.querySelector("#chkPlannerOverlay")?.addEventListener("change", (e) => {
      overlayEnabled = Boolean(e.target.checked);
      U.lsSet(LS_SHOW, overlayEnabled);
      if (overlayEnabled) ensureGrid().then(() => App.requestRedraw());
      else App.requestRedraw();
      App.emit("overlaychange");
    });

    const gapsEl = panel.body.querySelector("#plannerGapsList");
    if (!gaps.length) {
      gapsEl.innerHTML = `<div class="subtitle">Nenhuma lacuna grande acima de 30° neste horário.</div>`;
    } else {
      gaps.forEach((g, idx) => {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = "mp-row";
        btn.innerHTML = `
          <span class="mp-row-left">
            <span class="mp-status-dot ok">◎</span>
            <span class="mp-row-title"><strong>Lacuna #${idx + 1}</strong> • Alt ${g.alt.toFixed(0)}° ${azToCompass(g.az)}</span>
          </span>
          <span class="mp-row-meta">${U.formatRaHms(g.ra).slice(0, 7)} ${U.formatDecDms(g.dec).slice(0, 4)}</span>
        `;
        btn.addEventListener("click", () => {
          overlayEnabled = true;
          U.lsSet(LS_SHOW, true);
          flyToDomeTarget(g.ra, g.dec, 42, `Lacuna #${idx + 1} (Alt ${g.alt.toFixed(0)}° ${azToCompass(g.az)})`);
        });
        gapsEl.appendChild(btn);
      });
    }

    const mesEl = panel.body.querySelector("#plannerMessierList");
    if (!messier.length) {
      mesEl.innerHTML = `<div class="subtitle">Nenhum Messier faltante acima de 30° neste horário.</div>`;
    } else {
      for (const m of messier) {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = "mp-row";
        btn.innerHTML = `
          <span class="mp-row-left">
            <span class="mp-status-dot miss">✦</span>
            <span class="mp-row-title"><strong>${U.escapeHtml(m.obj.id)}</strong> ${U.escapeHtml(m.obj.name || "")}</span>
          </span>
          <span class="mp-row-meta">Alt ${m.alt.toFixed(0)}° ${azToCompass(m.az)} • Mag ${m.obj.mag ?? "--"}</span>
        `;
        btn.addEventListener("click", () => {
          overlayEnabled = true;
          U.lsSet(LS_SHOW, true);
          flyToDomeTarget(Number(m.obj.ra), Number(m.obj.dec), 24, `${m.obj.id} — ${m.obj.name || ""} (Alt ${m.alt.toFixed(0)}° ${azToCompass(m.az)})`);
        });
        mesEl.appendChild(btn);
      }
    }
  }

  const panel = U.createPanel({
    id: "panelPlanner",
    title: "Planejador Noturno (Cúpula)",
    onOpen: () => {
      ensureGrid().then(() => {
        renderPanel();
        App.requestRedraw();
      });
    },
  });

  U.addToolButton({
    id: "btnNightPlanner",
    label: "🌙 Planejador",
    title: "Horizonte local, grade Alt/Az na Cúpula e sugestões de alvos para hoje à noite",
    order: 30,
    onClick: (_, b) => panel.toggle(b),
  });

  App.registerOverlayFlag(
    "planner",
    () => overlayEnabled,
    (v) => {
      overlayEnabled = Boolean(v);
      U.lsSet(LS_SHOW, overlayEnabled);
      if (overlayEnabled) ensureGrid();
    }
  );

  // Draw horizon, alt/az grid & uncovered cells above 30° altitude (primarily in Sphere Dome mode)
  App.registerOverlayRenderer(
    "planner",
    (ctx, proj) => {
      if (!overlayEnabled) return;
      const isDome = proj.mode === "sphere" && proj.subMode === "dome";
      const dt = getPlanDate();

      // 1. Highlight uncovered cells above 30° altitude in Dome mode
      if (isDome && coverageGrid && Array.isArray(coverageGrid.cells)) {
        const { raCells, decCells, cells } = coverageGrid;
        const raStep = 360 / raCells;
        const decStep = 180 / decCells;
        ctx.fillStyle = proj.nightMode ? "rgba(255, 80, 40, 0.12)" : "rgba(34, 197, 94, 0.11)";
        ctx.strokeStyle = proj.nightMode ? "rgba(255, 110, 60, 0.28)" : "rgba(34, 197, 94, 0.25)";
        ctx.lineWidth = 0.8;

        for (let r = 0; r < decCells; r++) {
          const decHi = 90 - r * decStep;
          const decLo = decHi - decStep;
          const decMid = (decHi + decLo) * 0.5;
          for (let c = 0; c < raCells; c++) {
            if (Number(cells[r * raCells + c]) > 0) continue;
            const ra0 = c * raStep;
            const ra1 = (c + 1) * raStep;
            const raMid = (ra0 + ra1) * 0.5;
            const horiz = U.raDecToAltAz(raMid, decMid, obsLat, obsLon, dt);
            if (horiz.alt < 30) continue;
            const p0 = proj.project(ra0, decHi);
            const p1 = proj.project(ra1, decHi);
            const p2 = proj.project(ra1, decLo);
            const p3 = proj.project(ra0, decLo);
            if (!p0 || !p1 || !p2 || !p3) continue;
            ctx.beginPath();
            ctx.moveTo(p0.x, p0.y);
            ctx.lineTo(p1.x, p1.y);
            ctx.lineTo(p2.x, p2.y);
            ctx.lineTo(p3.x, p3.y);
            ctx.closePath();
            ctx.fill();
            ctx.stroke();
          }
        }
      }

      // 2. Local Horizon (alt = 0°) and Altitude Circles (30°, 60°)
      const horizonCol = proj.nightMode ? "rgba(255, 95, 65, 0.85)" : "rgba(34, 197, 94, 0.82)";
      const altGridCol = proj.nightMode ? "rgba(255, 80, 50, 0.34)" : "rgba(34, 197, 94, 0.30)";

      const altsToDraw = isDome ? [0, 30, 60] : [0];
      for (const altDeg of altsToDraw) {
        const pts = [];
        for (let az = 0; az <= 360; az += 5) {
          const sky = U.altAzToRaDec(altDeg, az, obsLat, obsLon, dt);
          pts.push([sky.ra, sky.dec]);
        }
        ctx.strokeStyle = altDeg === 0 ? horizonCol : altGridCol;
        ctx.lineWidth = altDeg === 0 ? 2.0 : 1.0;
        ctx.setLineDash(altDeg === 0 ? [8, 5] : [3, 4]);
        U.strokeSkyPolyline(ctx, proj, pts, false);
      }
      ctx.setLineDash([]);

      // 3. Azimuth meridians & zenith in Dome mode
      if (isDome) {
        ctx.strokeStyle = altGridCol;
        ctx.lineWidth = 1.0;
        for (let az = 0; az < 360; az += 45) {
          const pts = [];
          for (let alt = 0; alt <= 88; alt += 6) {
            const sky = U.altAzToRaDec(alt, az, obsLat, obsLon, dt);
            pts.push([sky.ra, sky.dec]);
          }
          U.strokeSkyPolyline(ctx, proj, pts, false);
        }

        const zSky = U.altAzToRaDec(90, 0, obsLat, obsLon, dt);
        const zs = proj.project(zSky.ra, zSky.dec);
        if (U.onScreen(zs, proj, 10)) {
          ctx.strokeStyle = horizonCol;
          ctx.lineWidth = 1.4;
          ctx.beginPath();
          ctx.moveTo(zs.x - 6, zs.y);
          ctx.lineTo(zs.x + 6, zs.y);
          ctx.moveTo(zs.x, zs.y - 6);
          ctx.lineTo(zs.x, zs.y + 6);
          ctx.stroke();
          ctx.font = "700 11px Consolas, monospace";
          ctx.fillStyle = horizonCol;
          ctx.fillText("Zênite", zs.x + 8, zs.y + 4);
        }
      }

      // 4. Cardinal labels along the horizon
      const cardinals = [
        [0, "N"],
        [45, "NE"],
        [90, "L"],
        [135, "SE"],
        [180, "S"],
        [225, "SO"],
        [270, "O"],
        [315, "NO"],
      ];
      ctx.font = "700 12px Consolas, monospace";
      ctx.fillStyle = horizonCol;
      for (const [az, lbl] of cardinals) {
        const sky = U.altAzToRaDec(1.5, az, obsLat, obsLon, dt);
        const p = proj.project(sky.ra, sky.dec);
        if (U.onScreen(p, proj, 16)) {
          ctx.fillText(lbl, p.x - 6, p.y - 6);
        }
      }
    },
    { layer: "over", zIndex: 20 }
  );

  App.on("captures", () => {
    coverageGrid = null;
    if (overlayEnabled || panel.isOpen()) {
      ensureGrid().then(() => {
        if (panel.isOpen()) renderPanel();
        App.requestRedraw();
      });
    }
  });

  if (overlayEnabled) ensureGrid();
})();
