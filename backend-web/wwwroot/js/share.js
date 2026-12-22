/* StellarApp — Shareable URL hash (#ra=&dec=&fov=&mode=2d|sphere|timelapse&overlays=...)
 * + "Copiar link" + "Exportar PNG" composing OSD/WebGL canvas with overlay canvas. */
(() => {
  const U = window.SkyUtil;
  const App = window.StellarApp;
  if (!U || !App) return;

  let restoringFromHash = false;
  let pendingInitialParams = null;

  function parseViewHash(hash) {
    const raw = String(hash || "").replace(/^#/, "");
    if (!raw || raw.startsWith("/")) return null;
    const params = new URLSearchParams(raw);
    if (!params.has("ra") && !params.has("dec") && !params.has("mode") && !params.has("overlays")) {
      return null;
    }
    const ra = params.has("ra") ? Number(params.get("ra")) : null;
    const dec = params.has("dec") ? Number(params.get("dec")) : null;
    const fov = params.has("fov") ? Number(params.get("fov")) : null;
    const modeRaw = (params.get("mode") || "").toLowerCase();
    const mode = ["2d", "sphere", "timelapse"].includes(modeRaw) ? modeRaw : null;
    const subRaw = (params.get("sub") || "").toLowerCase();
    const sub = subRaw === "dome" || subRaw === "globe" ? subRaw : null;
    const overlays = params.has("overlays")
      ? params
          .get("overlays")
          .split(",")
          .map((s) => s.trim().toLowerCase())
          .filter(Boolean)
      : null;
    return {
      ra: Number.isFinite(ra) ? U.normRa(ra) : null,
      dec: Number.isFinite(dec) ? U.clamp(dec, -89.5, 89.5) : null,
      fov: Number.isFinite(fov) && fov > 0.5 ? U.clamp(fov, 2, 410) : null,
      mode,
      sub,
      overlays,
    };
  }

  function buildShareHash() {
    const v = App.getView();
    const flags = App.getOverlayFlags();
    const activeOverlays = Object.entries(flags)
      .filter(([, on]) => Boolean(on))
      .map(([k]) => k);
    const params = new URLSearchParams();
    params.set("ra", v.ra.toFixed(3));
    params.set("dec", v.dec.toFixed(3));
    params.set("fov", v.fov.toFixed(1));
    params.set("mode", v.mode || "2d");
    if (v.mode === "sphere" && v.sphereSubMode === "dome") {
      params.set("sub", "dome");
    }
    params.set("overlays", activeOverlays.join(","));
    return `#${params.toString()}`;
  }

  const updateUrlHashDebounced = U.debounce(() => {
    if (restoringFromHash) return;
    if (App.getState().currentPage !== "sky") return;
    const nextHash = buildShareHash();
    if (window.location.hash !== nextHash) {
      try {
        window.history.replaceState(null, "", nextHash);
      } catch {}
    }
  }, 450);

  function applyHashView(parsed) {
    if (!parsed) return;
    restoringFromHash = true;
    try {
      if (parsed.overlays) {
        const allFlags = App.getOverlayFlags();
        const set = new Set(parsed.overlays);
        const nextMap = {};
        for (const key of Object.keys(allFlags)) {
          nextMap[key] = set.has(key);
        }
        App.setOverlayFlags(nextMap);
      }
      if (parsed.mode) {
        App.setViewMode(parsed.mode, { persist: false });
      }
      if (parsed.sub && (parsed.mode === "sphere" || App.getState().viewMode === "sphere")) {
        App.setSphereSubMode(parsed.sub, false);
      }
      if (parsed.ra != null && parsed.dec != null) {
        App.flyTo(parsed.ra, parsed.dec, parsed.fov ?? 45, {
          mode: parsed.mode || undefined,
          sphereSubMode: parsed.sub || undefined,
          instant: true,
          persist: false,
        });
      }
    } finally {
      setTimeout(() => {
        restoringFromHash = false;
      }, 600);
    }
  }

  async function copyShareLink() {
    const hash = buildShareHash();
    if (App.getState().currentPage === "sky") {
      try {
        window.history.replaceState(null, "", hash);
      } catch {}
    }
    const fullUrl = `${window.location.origin}${window.location.pathname}${hash}`;
    const ok = await U.copyText(fullUrl);
    App.toast("share_link", {
      kind: ok ? "ok" : "warn",
      title: ok ? "Link da vista copiado!" : "Não foi possível copiar automaticamente",
      detail: ok ? fullUrl : "Copie o endereço na barra do navegador.",
      autoHideMs: 3800,
    });
  }

  function exportCurrentViewPng() {
    try {
      const info = App.getExportCanvases();
      if (!info || !info.overlayCanvas) {
        throw new Error("Canvas da vista indisponível.");
      }
      const w = Math.max(1, info.w || info.overlayCanvas.width);
      const h = Math.max(1, info.h || info.overlayCanvas.height);

      const out = document.createElement("canvas");
      out.width = w;
      out.height = h;
      const octx = out.getContext("2d");
      octx.fillStyle = info.nightMode ? "#000000" : "#05070c";
      octx.fillRect(0, 0, w, h);

      if (info.baseCanvas && info.baseCanvas.width > 0 && info.baseCanvas.height > 0) {
        octx.drawImage(info.baseCanvas, 0, 0, w, h);
      }
      if (info.overlayCanvas && info.overlayCanvas.width > 0 && info.overlayCanvas.height > 0) {
        octx.drawImage(info.overlayCanvas, 0, 0, w, h);
      }

      // Subtle footer stamp with J2000 coords
      const v = App.getView();
      const stamp = `Observatório Celeste • RA ${U.formatRaHms(v.ra)} • Dec ${U.formatDecDms(v.dec)} • FOV ${v.fov.toFixed(1)}°`;
      const fontPx = Math.max(12, Math.round(w / 95));
      octx.font = `600 ${fontPx}px Consolas, monospace`;
      const tw = octx.measureText(stamp).width;
      const pad = Math.round(fontPx * 0.7);
      octx.fillStyle = "rgba(5, 7, 12, 0.72)";
      octx.fillRect(12, h - fontPx - pad * 2 - 8, tw + pad * 2, fontPx + pad * 1.4);
      octx.fillStyle = info.nightMode ? "#ff6b6b" : "#7dd3fc";
      octx.fillText(stamp, 12 + pad, h - pad - 10);

      out.toBlob((blob) => {
        if (!blob) {
          App.toast("png_err", {
            kind: "err",
            title: "Falha ao gerar PNG",
            detail: "Não foi possível serializar o canvas atual.",
            autoHideMs: 4500,
          });
          return;
        }
        const url = URL.createObjectURL(blob);
        const a = document.createElement("a");
        a.href = url;
        a.download = `observatorio-ra${v.ra.toFixed(1)}-dec${v.dec.toFixed(1)}.png`;
        document.body.appendChild(a);
        a.click();
        a.remove();
        setTimeout(() => URL.revokeObjectURL(url), 4000);
        App.toast("png_ok", {
          kind: "ok",
          title: "Imagem PNG exportada",
          detail: `${w}×${h} px salvos com sobreposições ativas.`,
          autoHideMs: 3500,
        });
      }, "image/png");
    } catch (err) {
      App.toast("png_err", {
        kind: "err",
        title: "Erro ao exportar PNG",
        detail: err?.message || "Verifique se as imagens estão na mesma origem.",
        autoHideMs: 5000,
      });
    }
  }

  U.addToolButton({
    id: "btnShareLink",
    label: "🔗 Link",
    title: "Copiar link compartilhável com posição, modo e camadas atuais",
    order: 70,
    onClick: () => copyShareLink(),
  });

  U.addToolButton({
    id: "btnExportPng",
    label: "📷 PNG",
    title: "Exportar vista atual do céu com sobreposições em PNG",
    order: 72,
    onClick: () => exportCurrentViewPng(),
  });

  App.on("viewchange", updateUrlHashDebounced);
  App.on("overlaychange", updateUrlHashDebounced);
  App.on("hashchange", (h) => {
    const parsed = parseViewHash(h);
    if (parsed) applyHashView(parsed);
  });

  // Restore initial share link after all overlay modules register
  pendingInitialParams = parseViewHash(window.location.hash);
  if (pendingInitialParams) {
    const runRestore = () => {
      if (!pendingInitialParams) return;
      const p = pendingInitialParams;
      pendingInitialParams = null;
      setTimeout(() => applyHashView(p), 120);
    };
    App.on("osdopen", runRestore);
    window.addEventListener("load", () => {
      if (pendingInitialParams) runRestore();
    });
  }
})();
