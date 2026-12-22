/* StellarApp — Named Stars Overlay from GET /api/catalog/stars?magLimit=
 * with magnitude-limit slider, B-V color tinting, and zoom-dependent star names. */
(() => {
  const U = window.SkyUtil;
  const App = window.StellarApp;
  if (!U || !App) return;

  const LS_ENABLED = "stellar_overlay_stars";
  const LS_MAG = "stellar_overlay_stars_mag";

  let enabled = Boolean(U.lsGet(LS_ENABLED, false));
  let magLimit = U.clamp(Number(U.lsGet(LS_MAG, 5.0)) || 5.0, 2.0, 7.5);
  let stars = [];
  let loadedMag = -1;
  let endpointUnavailable = false;
  let inFlightCtrl = null;

  function bvToColor(bv, nightMode) {
    if (nightMode) return "#ff6b6b";
    if (bv == null || !Number.isFinite(Number(bv))) return "#e2e8f0";
    const v = Number(bv);
    if (v < -0.1) return "#93c5fd";
    if (v < 0.25) return "#dbeafe";
    if (v < 0.55) return "#f8fafc";
    if (v < 0.9) return "#fef08a";
    if (v < 1.35) return "#fdba74";
    return "#fca5a5";
  }

  async function loadStars(targetMag) {
    if (endpointUnavailable) return;
    if (loadedMag >= targetMag && stars.length > 0) {
      App.requestRedraw();
      return;
    }
    if (inFlightCtrl) inFlightCtrl.abort();
    inFlightCtrl = new AbortController();
    const res = await U.fetchJson(`/api/catalog/stars?magLimit=${encodeURIComponent(targetMag.toFixed(1))}`, {
      signal: inFlightCtrl.signal,
    });
    if (res.aborted) return;
    if (res.notFound) {
      endpointUnavailable = true;
      enabled = false;
      if (toggleEl) {
        toggleEl.checked = false;
        toggleEl.disabled = true;
      }
      if (sliderWrap) sliderWrap.classList.add("hidden");
      App.toast("stars_404", {
        kind: "warn",
        title: "Catálogo de estrelas indisponível",
        detail: "O servidor ainda não expõe /api/catalog/stars.",
        autoHideMs: 4000,
      });
      return;
    }
    if (res.ok && Array.isArray(res.data)) {
      stars = res.data;
      loadedMag = targetMag;
      App.requestRedraw();
    }
  }

  const debouncedLoad = U.debounce((m) => loadStars(m), 220);

  const toggleEl = U.addLayerToggle({
    id: "chkStars",
    label: "Estrelas",
    checked: enabled,
    title: "Exibir estrelas do catálogo com nomes próprios e controle de magnitude",
    onChange: (checked) => {
      enabled = Boolean(checked);
      U.lsSet(LS_ENABLED, enabled);
      if (sliderWrap) sliderWrap.classList.toggle("hidden", !enabled);
      if (enabled) loadStars(magLimit);
      App.requestRedraw();
      App.emit("overlaychange");
    },
  });

  // Compact magnitude limit slider right next to the layer toggles
  let sliderWrap = null;
  const togglesHost = document.querySelector("#skyHudBody .layer-toggles");
  if (togglesHost) {
    sliderWrap = document.createElement("label");
    sliderWrap.className = "star-mag-control" + (enabled ? "" : " hidden");
    sliderWrap.title = "Magnitude limite exibida no mapa de estrelas";
    sliderWrap.innerHTML = `
      <span>Mag≤<strong id="starsMagVal">${magLimit.toFixed(1)}</strong></span>
      <input type="range" id="starsMagSlider" min="2.0" max="7.5" step="0.5" value="${magLimit.toFixed(1)}" aria-label="Limite de magnitude das estrelas" />
    `;
    togglesHost.appendChild(sliderWrap);
    const range = sliderWrap.querySelector("#starsMagSlider");
    const valEl = sliderWrap.querySelector("#starsMagVal");
    range.addEventListener("input", () => {
      magLimit = U.clamp(Number(range.value) || 5.0, 2.0, 7.5);
      valEl.textContent = magLimit.toFixed(1);
      U.lsSet(LS_MAG, magLimit);
      debouncedLoad(magLimit);
      App.requestRedraw();
    });
  }

  App.registerOverlayFlag(
    "stars",
    () => enabled,
    (v) => {
      if (endpointUnavailable) return;
      enabled = Boolean(v);
      U.lsSet(LS_ENABLED, enabled);
      if (toggleEl) toggleEl.checked = enabled;
      if (sliderWrap) sliderWrap.classList.toggle("hidden", !enabled);
      if (enabled) loadStars(magLimit);
    }
  );

  App.registerOverlayRenderer(
    "stars",
    (ctx, proj) => {
      if (!enabled || !stars.length) return;
      const fov = Number(proj.fovDeg || 120);
      const nameMagCutoff = fov < 25 ? magLimit : fov < 60 ? Math.min(magLimit, 4.0) : fov < 120 ? 2.6 : 1.7;
      const placedLabels = [];
      const collides = (x, y, w, h) => {
        for (const r of placedLabels) {
          if (x < r.x + r.w && x + w > r.x && y < r.y + r.h && y + h > r.y) return true;
        }
        return false;
      };

      ctx.font = "11px Segoe UI, sans-serif";
      ctx.textBaseline = "middle";

      for (let i = 0; i < stars.length; i++) {
        const st = stars[i];
        const mag = Number(st.mag);
        if (!Number.isFinite(mag) || mag > magLimit) continue;
        const s = proj.project(st.ra, st.dec);
        if (!U.onScreen(s, proj, 12)) continue;

        const radius = U.clamp(3.6 - mag * 0.44, 0.85, 4.0);
        const col = bvToColor(st.bv, proj.nightMode);
        ctx.fillStyle = col;
        ctx.beginPath();
        ctx.arc(s.x, s.y, radius, 0, Math.PI * 2);
        ctx.fill();

        if (st.name && mag <= nameMagCutoff) {
          const lx = s.x + radius + 4;
          const ly = s.y;
          const tw = ctx.measureText(st.name).width;
          if (!collides(lx - 2, ly - 7, tw + 6, 14)) {
            placedLabels.push({ x: lx - 2, y: ly - 7, w: tw + 6, h: 14 });
            ctx.fillStyle = proj.nightMode ? "rgba(255, 130, 130, 0.86)" : "rgba(226, 232, 240, 0.85)";
            ctx.fillText(st.name, lx, ly);
          }
        }
      }
    },
    { layer: "over", zIndex: 10 }
  );

  if (enabled) {
    loadStars(magLimit);
  }
})();
