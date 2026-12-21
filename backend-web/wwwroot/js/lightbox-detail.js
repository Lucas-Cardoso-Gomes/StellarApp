/* StellarApp — Lightbox quality metrics (with Bortle estimate),
 * capture annotation overlay (/api/captures/{id}/annotations) & FITS export (/api/captures/{id}/export/fits). */
(() => {
  const U = window.SkyUtil;
  const App = window.StellarApp;
  if (!U || !App) return;

  const metricsEl = document.getElementById("lightboxMetrics");
  const imgEl = document.getElementById("lightboxImg");
  const annoCanvas = document.getElementById("lightboxAnnotationCanvas");
  const chkAnno = document.getElementById("chkLightboxAnnotations");
  const lblAnno = document.getElementById("lblLightboxAnno");
  const btnFits = document.getElementById("btnLightboxFits");

  let activeCap = null;
  const annoCache = new Map(); // captureId -> { status, data, error }

  /** Convert sky surface brightness (mag/arcsec^2) to Bortle class 1..9. */
  function estimateBortle(sqm) {
    const v = Number(sqm);
    if (!Number.isFinite(v)) return null;
    if (v >= 21.99) return { cls: 1, name: "Céu escuro excelente" };
    if (v >= 21.89) return { cls: 2, name: "Céu verdadeiramente escuro" };
    if (v >= 21.69) return { cls: 3, name: "Céu rural" };
    if (v >= 20.49) return { cls: 4, name: "Transição rural/suburbano" };
    if (v >= 19.50) return { cls: 5, name: "Céu suburbano" };
    if (v >= 18.94) return { cls: 6, name: "Suburbano brilhante" };
    if (v >= 18.38) return { cls: 7, name: "Transição suburbano/urbano" };
    if (v >= 17.80) return { cls: 8, name: "Céu urbano" };
    return { cls: 9, name: "Centro urbano" };
  }

  function renderMetrics(cap) {
    if (!metricsEl) return;
    const chips = [];
    if (cap.qualityScore != null && Number.isFinite(Number(cap.qualityScore))) {
      const q = Number(cap.qualityScore);
      const cls = q >= 75 ? "q-high" : q >= 45 ? "q-mid" : "q-low";
      chips.push(`<span class="lb-metric-chip ${cls}"><span class="lbl">Qualidade:</span> ${Math.round(q)}/100</span>`);
    }
    if (cap.limitingMag != null && Number.isFinite(Number(cap.limitingMag))) {
      chips.push(`<span class="lb-metric-chip"><span class="lbl">Mag limite:</span> ${Number(cap.limitingMag).toFixed(2)}</span>`);
    }
    if (cap.skyBrightnessMagArcsec2 != null && Number.isFinite(Number(cap.skyBrightnessMagArcsec2))) {
      const sqm = Number(cap.skyBrightnessMagArcsec2);
      const b = estimateBortle(sqm);
      const bTxt = b ? ` • Bortle ${b.cls}` : "";
      chips.push(
        `<span class="lb-metric-chip" title="${U.escapeHtml(b ? `Bortle ${b.cls}: ${b.name}` : "")}"><span class="lbl">Céu:</span> ${sqm.toFixed(2)} mag/″²${bTxt}</span>`
      );
    }
    if (cap.fwhmArcsec != null && Number.isFinite(Number(cap.fwhmArcsec))) {
      chips.push(`<span class="lb-metric-chip"><span class="lbl">FWHM:</span> ${Number(cap.fwhmArcsec).toFixed(2)}"</span>`);
    }
    if (cap.elongation != null && Number.isFinite(Number(cap.elongation))) {
      chips.push(`<span class="lb-metric-chip"><span class="lbl">Elongação:</span> ${Number(cap.elongation).toFixed(2)}</span>`);
    }
    if (cap.detectedStars != null && Number.isFinite(Number(cap.detectedStars))) {
      chips.push(`<span class="lb-metric-chip"><span class="lbl">Estrelas det.:</span> ${Number(cap.detectedStars)}</span>`);
    }
    if (cap.photometricZeroPoint != null && Number.isFinite(Number(cap.photometricZeroPoint))) {
      chips.push(`<span class="lb-metric-chip"><span class="lbl">ZP:</span> ${Number(cap.photometricZeroPoint).toFixed(2)}</span>`);
    }

    if (chips.length) {
      metricsEl.innerHTML = chips.join("");
      metricsEl.classList.remove("hidden");
    } else {
      metricsEl.innerHTML = "";
      metricsEl.classList.add("hidden");
    }
  }

  function clearAnnotationsCanvas() {
    if (!annoCanvas) return;
    annoCanvas.classList.add("hidden");
    const c = annoCanvas.getContext("2d");
    if (c) c.clearRect(0, 0, annoCanvas.width, annoCanvas.height);
  }

  function drawAnnotations() {
    if (!annoCanvas || !imgEl || !activeCap || !chkAnno?.checked) {
      clearAnnotationsCanvas();
      return;
    }
    const entry = annoCache.get(activeCap.captureId);
    if (!entry || entry.status !== "ok" || !entry.data) {
      clearAnnotationsCanvas();
      return;
    }
    const w = imgEl.clientWidth;
    const h = imgEl.clientHeight;
    if (w < 10 || h < 10) return;

    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    annoCanvas.width = Math.round(w * dpr);
    annoCanvas.height = Math.round(h * dpr);
    annoCanvas.style.width = `${w}px`;
    annoCanvas.style.height = `${h}px`;
    annoCanvas.classList.remove("hidden");

    const ctx = annoCanvas.getContext("2d");
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, w, h);

    const data = entry.data;
    const refW = Number(data.imageWidth || activeCap.wcsImageWidth || activeCap.imageWidth || imgEl.naturalWidth || w);
    const refH = Number(data.imageHeight || activeCap.wcsImageHeight || activeCap.imageHeight || imgEl.naturalHeight || h);
    const scaleX = w / Math.max(1, refW);
    const scaleY = h / Math.max(1, refH);
    const night = App.getState().nightMode;
    const items = Array.isArray(data.items) ? data.items : [];

    const placed = [];
    const overlapsLabel = (bx, by, bw, bh) => {
      for (const r of placed) {
        if (bx < r.x + r.w && bx + bw > r.x && by < r.y + r.h && by + bh > r.y) return true;
      }
      return false;
    };

    ctx.textBaseline = "middle";
    for (const it of items) {
      const sx = Number(it.x) * scaleX;
      const sy = Number(it.y) * scaleY;
      if (!Number.isFinite(sx) || !Number.isFinite(sy) || sx < -10 || sx > w + 10 || sy < -10 || sy > h + 10) {
        continue;
      }
      const kind = String(it.kind || "star").toLowerCase();
      if (kind === "dso") {
        const col = night ? "rgba(255, 100, 100, 0.92)" : "rgba(250, 204, 21, 0.92)";
        ctx.strokeStyle = col;
        ctx.fillStyle = col;
        ctx.lineWidth = 1.5;
        ctx.beginPath();
        ctx.arc(sx, sy, 8, 0, Math.PI * 2);
        ctx.stroke();
        if (it.name) {
          ctx.font = "600 11px Consolas, monospace";
          const tw = ctx.measureText(it.name).width;
          if (!overlapsLabel(sx + 10, sy - 7, tw + 4, 14)) {
            placed.push({ x: sx + 10, y: sy - 7, w: tw + 4, h: 14 });
            ctx.fillText(it.name, sx + 11, sy);
          }
        }
      } else if (kind === "constellation") {
        const col = night ? "rgba(255, 130, 130, 0.72)" : "rgba(129, 140, 248, 0.85)";
        ctx.fillStyle = col;
        ctx.font = "700 12px Segoe UI, sans-serif";
        if (it.name) ctx.fillText(it.name, sx, sy);
      } else {
        const col = night ? "rgba(255, 90, 90, 0.88)" : "rgba(56, 189, 248, 0.88)";
        ctx.strokeStyle = col;
        ctx.fillStyle = col;
        ctx.lineWidth = 1.2;
        ctx.beginPath();
        ctx.arc(sx, sy, 5, 0, Math.PI * 2);
        ctx.stroke();
        if (it.name) {
          ctx.font = "11px Segoe UI, sans-serif";
          const lbl = it.mag != null ? `${it.name} (${Number(it.mag).toFixed(1)})` : it.name;
          const tw = ctx.measureText(lbl).width;
          if (!overlapsLabel(sx + 8, sy - 6, tw + 4, 13)) {
            placed.push({ x: sx + 8, y: sy - 6, w: tw + 4, h: 13 });
            ctx.fillText(lbl, sx + 9, sy);
          }
        }
      }
    }
  }

  async function ensureAnnotationsLoaded(cap) {
    if (!cap?.captureId) return;
    const cached = annoCache.get(cap.captureId);
    if (cached && (cached.status === "ok" || cached.status === "notfound")) {
      if (cached.status === "ok") drawAnnotations();
      else {
        App.toast("lb_anno_404", {
          kind: "warn",
          title: "Anotações indisponíveis",
          detail: "Este servidor não retornou anotações para a captura.",
          autoHideMs: 3500,
        });
      }
      return;
    }

    annoCache.set(cap.captureId, { status: "loading", data: null });
    const res = await U.fetchJson(`/api/captures/${encodeURIComponent(cap.captureId)}/annotations?magLimit=6.5`);
    if (res.notFound) {
      annoCache.set(cap.captureId, { status: "notfound", data: null });
      App.toast("lb_anno_404", {
        kind: "warn",
        title: "Anotações indisponíveis",
        detail: "Endpoint /api/captures/{id}/annotations indisponível.",
        autoHideMs: 3500,
      });
      if (chkAnno) chkAnno.checked = false;
      return;
    }
    if (!res.ok || !res.data) {
      annoCache.delete(cap.captureId);
      App.toast("lb_anno_err", {
        kind: "err",
        title: "Falha ao carregar anotações",
        detail: U.friendlyHttpError(res.status, res.error),
        autoHideMs: 4500,
      });
      if (chkAnno) chkAnno.checked = false;
      return;
    }
    annoCache.set(cap.captureId, { status: "ok", data: res.data });
    if (activeCap && activeCap.captureId === cap.captureId) {
      drawAnnotations();
    }
  }

  if (chkAnno) {
    chkAnno.addEventListener("change", () => {
      if (!activeCap) return;
      if (chkAnno.checked) {
        ensureAnnotationsLoaded(activeCap);
      } else {
        clearAnnotationsCanvas();
      }
    });
  }

  if (imgEl) {
    imgEl.addEventListener("load", () => {
      if (chkAnno?.checked && activeCap) drawAnnotations();
    });
  }

  window.addEventListener("resize", () => {
    if (chkAnno?.checked && activeCap) drawAnnotations();
  });

  if (btnFits) {
    btnFits.addEventListener("click", async () => {
      if (!activeCap?.captureId || btnFits.disabled) return;
      const cid = activeCap.captureId;
      btnFits.disabled = true;
      const origTxt = btnFits.textContent;
      btnFits.textContent = "Gerando FITS...";
      try {
        const res = await fetch(`/api/captures/${encodeURIComponent(cid)}/export/fits`);
        if (res.status === 404 || res.status === 501) {
          App.toast("fits_unavail", {
            kind: "warn",
            title: "Exportação FITS indisponível",
            detail: "Endpoint /api/captures/{id}/export/fits não disponível neste servidor.",
            autoHideMs: 4500,
          });
          return;
        }
        if (!res.ok) {
          const body = await res.json().catch(() => null);
          App.toast("fits_err", {
            kind: "err",
            title: "Falha ao gerar FITS",
            detail: U.friendlyHttpError(res.status, body?.error),
            autoHideMs: 5000,
          });
          return;
        }
        const blob = await res.blob();
        const url = URL.createObjectURL(blob);
        const a = document.createElement("a");
        a.href = url;
        a.download = `${cid}.fits`;
        document.body.appendChild(a);
        a.click();
        a.remove();
        setTimeout(() => URL.revokeObjectURL(url), 4000);
        App.toast("fits_ok", {
          kind: "ok",
          title: "FITS baixado",
          detail: `${cid}.fits com cabeçalho WCS TAN-SIP.`,
          autoHideMs: 3500,
        });
      } catch (err) {
        App.toast("fits_err", {
          kind: "err",
          title: "Erro de rede ao baixar FITS",
          detail: err?.message || "Tente novamente.",
          autoHideMs: 4500,
        });
      } finally {
        btnFits.disabled = false;
        btnFits.textContent = origTxt;
      }
    });
  }

  App.on("lightbox:open", (cap) => {
    activeCap = cap;
    renderMetrics(cap);
    const solved = cap && cap.status === "COMPLETED";
    if (lblAnno) lblAnno.classList.toggle("hidden", !solved);
    if (btnFits) btnFits.classList.toggle("hidden", !solved);
    if (chkAnno) chkAnno.checked = false;
    clearAnnotationsCanvas();
  });

  App.on("lightbox:close", () => {
    activeCap = null;
    clearAnnotationsCanvas();
  });
})();
