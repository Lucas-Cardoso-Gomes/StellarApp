/* StellarApp — Favorites / Bookmarks stored in localStorage,
 * listed, flyable, and rendered as markers on 2D, Sphere & Timelapse maps. */
(() => {
  const U = window.SkyUtil;
  const App = window.StellarApp;
  if (!U || !App) return;

  const LS_KEY = "stellar_favorites_v1";
  const LS_SHOW = "stellar_overlay_favorites";

  let favorites = Array.isArray(U.lsGet(LS_KEY, [])) ? U.lsGet(LS_KEY, []) : [];
  let showOnMap = U.lsGet(LS_SHOW, true) !== false;

  function persist() {
    U.lsSet(LS_KEY, favorites);
    App.requestRedraw();
  }

  function suggestDefaultName(ra, dec) {
    const objs = App.getCatalog()?.objects || [];
    let best = null;
    let bestSep = 3.0;
    for (const o of objs) {
      const sep = U.angularSepDeg(ra, dec, Number(o.ra), Number(o.dec));
      if (sep < bestSep) {
        bestSep = sep;
        best = o;
      }
    }
    if (best) return `${best.id} — ${best.name || ""}`.trim();
    return `Alvo ${U.formatRaHms(ra).slice(0, 7)} ${U.formatDecDms(dec).slice(0, 4)}`;
  }

  function addFavorite(name, note) {
    const v = App.getView();
    const cleanName = String(name || "").trim() || suggestDefaultName(v.ra, v.dec);
    const entry = {
      id: `fav_${Date.now()}_${Math.random().toString(36).slice(2, 6)}`,
      name: cleanName,
      note: String(note || "").trim(),
      ra: Number(v.ra.toFixed(4)),
      dec: Number(v.dec.toFixed(4)),
      fov: Number(U.clamp(v.fov || 30, 5, 160).toFixed(1)),
      createdAt: new Date().toISOString(),
    };
    favorites.unshift(entry);
    persist();
    App.toast("fav_added", {
      kind: "ok",
      title: `Marcador salvo: ${cleanName}`,
      detail: `RA ${U.formatRaHms(entry.ra)} • Dec ${U.formatDecDms(entry.dec)}`,
      autoHideMs: 3200,
    });
    renderPanel();
  }

  function removeFavorite(id) {
    favorites = favorites.filter((f) => f.id !== id);
    persist();
    renderPanel();
  }

  function renderPanel() {
    if (!panel || !panel.isOpen()) return;
    const v = App.getView();
    const defName = suggestDefaultName(v.ra, v.dec);

    panel.body.innerHTML = `
      <form id="favAddForm" class="fav-add-form">
        <div class="subtitle">Centro atual: RA ${U.escapeHtml(U.formatRaHms(v.ra))} • Dec ${U.escapeHtml(U.formatDecDms(v.dec))}</div>
        <input type="text" id="favNameInput" placeholder="${U.escapeHtml(defName)}" maxlength="80" aria-label="Nome do marcador favorito" />
        <input type="text" id="favNoteInput" placeholder="Nota opcional (ex.: alvo para tele 200mm)" maxlength="140" aria-label="Nota opcional" />
        <div style="display:flex;align-items:center;justify-content:space-between;gap:6px;flex-wrap:wrap;">
          <label class="toggle-chip toggle-chip-sm">
            <input type="checkbox" id="chkFavOnMap" ${showOnMap ? "checked" : ""} /> Exibir no mapa
          </label>
          <button type="submit" class="btn btn-primary btn-sm">★ Marcar posição atual</button>
        </div>
      </form>
      <div class="subtitle">${favorites.length} marcador(es) salvos neste navegador</div>
      <div class="mp-list" id="favList"></div>
    `;

    const form = panel.body.querySelector("#favAddForm");
    form?.addEventListener("submit", (e) => {
      e.preventDefault();
      const nameVal = panel.body.querySelector("#favNameInput")?.value || "";
      const noteVal = panel.body.querySelector("#favNoteInput")?.value || "";
      addFavorite(nameVal, noteVal);
    });

    panel.body.querySelector("#chkFavOnMap")?.addEventListener("change", (e) => {
      showOnMap = Boolean(e.target.checked);
      U.lsSet(LS_SHOW, showOnMap);
      App.requestRedraw();
      App.emit("overlaychange");
    });

    const listEl = panel.body.querySelector("#favList");
    if (!favorites.length) {
      listEl.innerHTML = `<div class="subtitle" style="padding:12px;text-align:center;">Nenhum favorito salvo ainda. Navegue até um objeto e clique em "Marcar posição atual".</div>`;
      return;
    }

    for (const f of favorites) {
      const row = document.createElement("div");
      row.className = "fav-item";
      row.innerHTML = `
        <div class="fav-item-main" role="button" tabindex="0" title="Ir para ${U.escapeHtml(f.name)}">
          <div class="fav-item-name">★ ${U.escapeHtml(f.name)}</div>
          <div class="fav-item-sub">${U.escapeHtml(U.formatRaHms(f.ra))} • ${U.escapeHtml(U.formatDecDms(f.dec))}${f.note ? ` • ${U.escapeHtml(f.note)}` : ""}</div>
        </div>
        <div class="fav-item-actions">
          <button type="button" class="btn-mini fav-btn-go" title="Voar para este marcador">Ir</button>
          <button type="button" class="btn-mini btn-danger fav-btn-del" title="Remover marcador" aria-label="Remover ${U.escapeHtml(f.name)}">✕</button>
        </div>
      `;
      const fly = () => App.flyTo(f.ra, f.dec, f.fov || 28, { popupLabel: `★ ${f.name}${f.note ? ` — ${f.note}` : ""}` });
      row.querySelector(".fav-item-main")?.addEventListener("click", fly);
      row.querySelector(".fav-item-main")?.addEventListener("keydown", (e) => {
        if (e.key === "Enter" || e.key === " ") {
          e.preventDefault();
          fly();
        }
      });
      row.querySelector(".fav-btn-go")?.addEventListener("click", fly);
      row.querySelector(".fav-btn-del")?.addEventListener("click", () => removeFavorite(f.id));
      listEl.appendChild(row);
    }
  }

  const panel = U.createPanel({
    id: "panelFavorites",
    title: "Favoritos & Marcadores",
    onOpen: renderPanel,
  });

  U.addToolButton({
    id: "btnFavorites",
    label: "★ Favoritos",
    title: "Salvar e visitar marcadores celestes favoritos",
    order: 40,
    onClick: (_, b) => panel.toggle(b),
  });

  App.registerOverlayFlag(
    "favorites",
    () => showOnMap,
    (v) => {
      showOnMap = Boolean(v);
      U.lsSet(LS_SHOW, showOnMap);
    }
  );

  App.registerOverlayRenderer(
    "favorites",
    (ctx, proj) => {
      if (!showOnMap || !favorites.length) return;
      const col = proj.nightMode ? "#ff7b7b" : "#f472b6";
      ctx.font = "600 11px Segoe UI, sans-serif";
      ctx.textBaseline = "middle";

      for (const f of favorites) {
        const s = proj.project(f.ra, f.dec);
        if (!U.onScreen(s, proj, 24)) continue;

        // Draw 4-point star diamond marker
        ctx.save();
        ctx.strokeStyle = col;
        ctx.fillStyle = col;
        ctx.lineWidth = 1.6;
        const r = 7;
        ctx.beginPath();
        ctx.moveTo(s.x, s.y - r);
        ctx.lineTo(s.x + 2.4, s.y - 2.4);
        ctx.lineTo(s.x + r, s.y);
        ctx.lineTo(s.x + 2.4, s.y + 2.4);
        ctx.lineTo(s.x, s.y + r);
        ctx.lineTo(s.x - 2.4, s.y + 2.4);
        ctx.lineTo(s.x - r, s.y);
        ctx.lineTo(s.x - 2.4, s.y - 2.4);
        ctx.closePath();
        ctx.fill();
        ctx.fillText(f.name, s.x + 10, s.y);
        ctx.restore();
      }
    },
    { layer: "over", zIndex: 30 }
  );
})();
