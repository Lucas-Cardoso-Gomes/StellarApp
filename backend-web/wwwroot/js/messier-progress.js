/* StellarApp — Messier & NGC Catalog Progress Panel ("X/110 Messier capturados")
 * Reuses SkyUtil footprint containment to list captured & missing objects with one-click fly-to. */
(() => {
  const U = window.SkyUtil;
  const App = window.StellarApp;
  if (!U || !App) return;

  let catFilter = "messier"; // messier | ngc | all
  let statusFilter = "missing"; // missing | captured | all
  let searchQuery = "";
  let cachedSummary = null;
  let cachedKey = "";

  function computeCatalogProgress() {
    const st = App.getState();
    const objects = Array.isArray(st.catalog?.objects) ? st.catalog.objects : [];
    const caps = (st.captures || []).filter((c) => c && c.status === "COMPLETED" && c.isVisible !== false && c.footprintJson);
    const key = `${objects.length}|${caps.map((c) => c.captureId).join(",")}`;
    if (cachedSummary && cachedKey === key) return cachedSummary;

    const fps = caps
      .map((c) => ({ cap: c, fp: U.prepareFootprint(c.footprintJson, c.solvedRaDeg, c.solvedDecDeg) }))
      .filter((x) => x.fp);

    const rows = objects.map((obj) => {
      const matched = [];
      for (const item of fps) {
        if (U.footprintContains(item.fp, Number(obj.ra), Number(obj.dec))) {
          matched.push(item.cap.captureId);
        }
      }
      const idUpper = String(obj.id || "").toUpperCase();
      const isMessier = /^M\s*\d+$/i.test(idUpper);
      return {
        obj,
        isMessier,
        captured: matched.length > 0,
        captureCount: matched.length,
        messierNum: isMessier ? Number(idUpper.replace(/^M\s*/i, "")) : 9999,
      };
    });

    rows.sort((a, b) => {
      if (a.isMessier && b.isMessier) return a.messierNum - b.messierNum;
      if (a.isMessier !== b.isMessier) return a.isMessier ? -1 : 1;
      const am = a.obj.mag != null ? Number(a.obj.mag) : 99;
      const bm = b.obj.mag != null ? Number(b.obj.mag) : 99;
      if (am !== bm) return am - bm;
      return String(a.obj.id || "").localeCompare(String(b.obj.id || ""));
    });

    const messierAll = rows.filter((r) => r.isMessier);
    const messierCap = messierAll.filter((r) => r.captured).length;
    const ngcAll = rows.filter((r) => !r.isMessier);
    const ngcCap = ngcAll.filter((r) => r.captured).length;

    cachedKey = key;
    cachedSummary = {
      rows,
      messierCaptured: messierCap,
      messierCatalogTotal: messierAll.length,
      messierTarget: Math.max(110, messierAll.length),
      ngcCaptured: ngcCap,
      ngcTotal: ngcAll.length,
    };
    return cachedSummary;
  }

  function renderPanel() {
    if (!panel || !panel.isOpen()) return;
    const data = computeCatalogProgress();
    const pct = data.messierTarget > 0 ? Math.min(100, (data.messierCaptured / data.messierTarget) * 100) : 0;

    const q = searchQuery.trim().toLowerCase();
    const filtered = data.rows.filter((r) => {
      if (catFilter === "messier" && !r.isMessier) return false;
      if (catFilter === "ngc" && r.isMessier) return false;
      if (statusFilter === "missing" && r.captured) return false;
      if (statusFilter === "captured" && !r.captured) return false;
      if (q) {
        const hay = `${r.obj.id || ""} ${r.obj.name || ""} ${r.obj.type || ""}`.toLowerCase();
        if (!hay.includes(q)) return false;
      }
      return true;
    });

    panel.body.innerHTML = `
      <div class="mp-summary">
        <div class="mp-summary-top">
          <strong>${data.messierCaptured}/${data.messierTarget} Messier capturados</strong>
          <span class="subtitle">${pct.toFixed(1)}% • NGC/Outros: ${data.ngcCaptured}/${data.ngcTotal}</span>
        </div>
        <div class="mp-bar"><div class="mp-bar-fill" style="width:${pct.toFixed(1)}%"></div></div>
      </div>

      <div class="mp-controls">
        <div class="mp-filter-row" role="group" aria-label="Catálogo">
          <button type="button" class="btn-mini${catFilter === "messier" ? " sky-tool-btn active" : ""}" data-mp-cat="messier">Messier (${data.messierCatalogTotal})</button>
          <button type="button" class="btn-mini${catFilter === "ngc" ? " sky-tool-btn active" : ""}" data-mp-cat="ngc">NGC / IC (${data.ngcTotal})</button>
          <button type="button" class="btn-mini${catFilter === "all" ? " sky-tool-btn active" : ""}" data-mp-cat="all">Todos (${data.rows.length})</button>
        </div>
        <div class="mp-filter-row" role="group" aria-label="Status">
          <button type="button" class="btn-mini${statusFilter === "missing" ? " sky-tool-btn active" : ""}" data-mp-st="missing">Faltantes</button>
          <button type="button" class="btn-mini${statusFilter === "captured" ? " sky-tool-btn active" : ""}" data-mp-st="captured">Capturados</button>
          <button type="button" class="btn-mini${statusFilter === "all" ? " sky-tool-btn active" : ""}" data-mp-st="all">Todos</button>
        </div>
        <input type="search" class="mp-search" id="mpSearchInput" placeholder="Filtrar objeto (ex.: M42, Andrômeda, GAL)..." value="${U.escapeHtml(searchQuery)}" aria-label="Filtrar objetos Messier ou NGC" />
      </div>

      <div class="subtitle">${filtered.length} objeto(s) — clique para voar no mapa celeste</div>
      <div class="mp-list" id="mpList"></div>
    `;

    panel.body.querySelectorAll("[data-mp-cat]").forEach((btn) => {
      btn.addEventListener("click", () => {
        catFilter = btn.dataset.mpCat;
        renderPanel();
      });
    });
    panel.body.querySelectorAll("[data-mp-st]").forEach((btn) => {
      btn.addEventListener("click", () => {
        statusFilter = btn.dataset.mpSt;
        renderPanel();
      });
    });
    const searchInput = panel.body.querySelector("#mpSearchInput");
    if (searchInput) {
      searchInput.addEventListener("input", () => {
        searchQuery = searchInput.value || "";
        renderPanel();
        const ref = panel.body.querySelector("#mpSearchInput");
        if (ref) {
          ref.focus();
          ref.setSelectionRange(searchQuery.length, searchQuery.length);
        }
      });
    }

    const listEl = panel.body.querySelector("#mpList");
    if (!filtered.length) {
      listEl.innerHTML = `<div class="subtitle" style="padding:12px;text-align:center;">Nenhum objeto neste filtro.</div>`;
      return;
    }

    const frag = document.createDocumentFragment();
    for (const r of filtered) {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "mp-row" + (r.captured ? " is-captured" : "");
      const magStr = r.obj.mag != null ? `Mag ${Number(r.obj.mag).toFixed(1)}` : "";
      const meta = [r.obj.type || "DSO", magStr, r.captured ? `${r.captureCount}×` : null].filter(Boolean).join(" • ");
      btn.innerHTML = `
        <span class="mp-row-left">
          <span class="mp-status-dot ${r.captured ? "ok" : "miss"}" aria-hidden="true">${r.captured ? "✓" : "○"}</span>
          <span class="mp-row-title"><strong>${U.escapeHtml(r.obj.id)}</strong> ${U.escapeHtml(r.obj.name || "")}</span>
        </span>
        <span class="mp-row-meta">${U.escapeHtml(meta)}</span>
      `;
      btn.addEventListener("click", () => {
        App.flyTo(Number(r.obj.ra), Number(r.obj.dec), 18, {
          popupLabel: `${r.obj.id} — ${r.obj.name || ""} (${r.captured ? "Capturado" : "Faltante"})`,
        });
      });
      frag.appendChild(btn);
    }
    listEl.appendChild(frag);
  }

  const panel = U.createPanel({
    id: "panelMessier",
    title: "Progresso Messier & NGC",
    onOpen: renderPanel,
  });

  const btn = U.addToolButton({
    id: "btnMessierProgress",
    label: "✦ Messier",
    title: "Acompanhar progresso Messier/NGC e voar para objetos faltantes",
    order: 20,
    onClick: (_, b) => panel.toggle(b),
  });

  function updateButtonBadge() {
    if (!btn) return;
    const data = computeCatalogProgress();
    btn.textContent = `✦ Messier ${data.messierCaptured}/${data.messierTarget}`;
  }

  App.on("captures", () => {
    cachedKey = "";
    updateButtonBadge();
    if (panel.isOpen()) renderPanel();
  });
  App.on("catalog", () => {
    cachedKey = "";
    updateButtonBadge();
    if (panel.isOpen()) renderPanel();
  });

  // Expose helper for planner.js to reuse missing Messier list
  window.StellarMessierProgress = {
    getProgress: computeCatalogProgress,
  };
})();
