/* StellarApp — Kiosk / Guided Auto-Tour Mode
 * Smoothly flies through solved captures & Messier objects with minimal UI; Esc to exit. */
(() => {
  const U = window.SkyUtil;
  const App = window.StellarApp;
  if (!U || !App) return;

  const DWELL_MS = 7000;
  let active = false;
  let paused = false;
  let stops = [];
  let currentIdx = 0;
  let stepStartMs = 0;
  let rafId = null;
  let cardEl = null;

  function buildPlaylist() {
    const list = [];
    const caps = (App.getCaptures() || []).filter(
      (c) => c && c.status === "COMPLETED" && c.isVisible !== false && c.solvedRaDeg != null && c.solvedDecDeg != null
    );
    for (const c of caps) {
      const name =
        c.imageFileName && !/^input\./i.test(c.imageFileName)
          ? c.imageFileName
          : `Captura ${String(c.captureId || "").slice(0, 8)}`;
      const metaParts = [];
      if (c.totalIntegrationSec > 0) metaParts.push(`Exp ${U.formatDuration(c.totalIntegrationSec)}`);
      if (c.matchedStars != null) metaParts.push(`${c.matchedStars}★`);
      if (c.deviceModel) metaParts.push(c.deviceModel);
      list.push({
        kind: "Captura",
        title: name,
        sub: metaParts.join(" • ") || "Captura integrada ao mosaico",
        ra: Number(c.solvedRaDeg),
        dec: Number(c.solvedDecDeg),
        fov: U.clamp(Number(c.solvedFovHorizontalDeg || 35) * 1.15, 14, 75),
      });
    }

    const objects = (App.getCatalog()?.objects || [])
      .filter((o) => /^M\s*\d+$/i.test(String(o.id || "")))
      .sort((a, b) => (Number(a.mag) || 99) - (Number(b.mag) || 99))
      .slice(0, 20);
    for (const o of objects) {
      list.push({
        kind: "Messier",
        title: `${o.id} — ${o.name || ""}`.trim(),
        sub: [o.type || "DSO", o.mag != null ? `Mag ${o.mag}` : null].filter(Boolean).join(" • "),
        ra: Number(o.ra),
        dec: Number(o.dec),
        fov: 20,
      });
    }
    return list;
  }

  function ensureCard() {
    if (cardEl) return cardEl;
    cardEl = document.createElement("aside");
    cardEl.id = "tourOverlayCard";
    cardEl.className = "tour-overlay-card hidden";
    cardEl.setAttribute("role", "region");
    cardEl.setAttribute("aria-label", "Modo Tour Guiado");
    cardEl.innerHTML = `
      <div class="tour-head">
        <div>
          <div class="tour-title" id="tourTitle">Tour Celeste</div>
          <div class="tour-sub" id="tourSub">--</div>
        </div>
        <button type="button" id="btnTourExit" class="btn-mini" title="Sair do modo Tour (Esc)">Sair (Esc)</button>
      </div>
      <div class="tour-progress-track"><div class="tour-progress-fill" id="tourProgressFill" style="width:0%"></div></div>
      <div class="tour-controls">
        <span class="tour-sub" id="tourCounter">0 / 0</span>
        <div style="display:flex;gap:5px;">
          <button type="button" id="btnTourPrev" class="btn-mini" aria-label="Alvo anterior">⏮</button>
          <button type="button" id="btnTourPause" class="btn-mini">⏸ Pausar</button>
          <button type="button" id="btnTourNext" class="btn-mini" aria-label="Próximo alvo">⏭</button>
        </div>
      </div>
    `;
    document.body.appendChild(cardEl);
    cardEl.querySelector("#btnTourExit")?.addEventListener("click", stopTour);
    cardEl.querySelector("#btnTourPrev")?.addEventListener("click", () => goToStop(currentIdx - 1));
    cardEl.querySelector("#btnTourNext")?.addEventListener("click", () => goToStop(currentIdx + 1));
    cardEl.querySelector("#btnTourPause")?.addEventListener("click", () => {
      paused = !paused;
      const b = cardEl.querySelector("#btnTourPause");
      if (b) b.textContent = paused ? "▶ Retomar" : "⏸ Pausar";
      if (!paused) stepStartMs = performance.now();
    });
    return cardEl;
  }

  function goToStop(idx) {
    if (!stops.length) return;
    currentIdx = ((idx % stops.length) + stops.length) % stops.length;
    const s = stops[currentIdx];
    stepStartMs = performance.now();

    const titleEl = cardEl?.querySelector("#tourTitle");
    const subEl = cardEl?.querySelector("#tourSub");
    const cntEl = cardEl?.querySelector("#tourCounter");
    if (titleEl) titleEl.textContent = `${s.kind}: ${s.title}`;
    if (subEl) subEl.textContent = `${s.sub} • RA ${U.formatRaHms(s.ra)} • Dec ${U.formatDecDms(s.dec)}`;
    if (cntEl) cntEl.textContent = `Parada ${currentIdx + 1} / ${stops.length}`;

    App.flyTo(s.ra, s.dec, s.fov, { durationMs: U.prefersReducedMotion() ? 0 : 1200 });
  }

  function tick(now) {
    if (!active) return;
    if (!paused) {
      const elapsed = now - stepStartMs;
      const pct = U.clamp((elapsed / DWELL_MS) * 100, 0, 100);
      const fill = cardEl?.querySelector("#tourProgressFill");
      if (fill) fill.style.width = `${pct.toFixed(1)}%`;
      if (elapsed >= DWELL_MS) {
        goToStop(currentIdx + 1);
      }
    }
    rafId = requestAnimationFrame(tick);
  }

  function startTour() {
    stops = buildPlaylist();
    if (!stops.length) {
      App.toast("tour_empty", {
        kind: "warn",
        title: "Sem alvos para o Tour",
        detail: "Adicione capturas ou aguarde o catálogo deep-sky carregar.",
        autoHideMs: 4000,
      });
      return;
    }
    active = true;
    paused = false;
    App.navigateTo("sky");
    document.body.classList.add("tour-mode");
    const el = ensureCard();
    el.classList.remove("hidden");
    const b = el.querySelector("#btnTourPause");
    if (b) b.textContent = "⏸ Pausar";
    goToStop(0);
    if (rafId) cancelAnimationFrame(rafId);
    rafId = requestAnimationFrame(tick);
    requestAnimationFrame(() => window.dispatchEvent(new Event("resize")));
  }

  function stopTour() {
    if (!active) return;
    active = false;
    paused = false;
    if (rafId) {
      cancelAnimationFrame(rafId);
      rafId = null;
    }
    document.body.classList.remove("tour-mode");
    cardEl?.classList.add("hidden");
    requestAnimationFrame(() => window.dispatchEvent(new Event("resize")));
  }

  document.addEventListener("keydown", (e) => {
    if (!active) return;
    if (e.key === "Escape") {
      e.preventDefault();
      stopTour();
    } else if (e.key === "ArrowRight") {
      e.preventDefault();
      goToStop(currentIdx + 1);
    } else if (e.key === "ArrowLeft") {
      e.preventDefault();
      goToStop(currentIdx - 1);
    } else if (e.code === "Space") {
      e.preventDefault();
      paused = !paused;
      const b = cardEl?.querySelector("#btnTourPause");
      if (b) b.textContent = paused ? "▶ Retomar" : "⏸ Pausar";
      if (!paused) stepStartMs = performance.now();
    }
  });

  U.addToolButton({
    id: "btnKioskTour",
    label: "▶ Tour",
    title: "Iniciar modo Kiosk / Tour automático pelas capturas e objetos Messier (Esc para sair)",
    order: 60,
    onClick: () => (active ? stopTour() : startTour()),
  });
})();
