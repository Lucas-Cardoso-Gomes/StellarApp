/* StellarApp — Stats & Timeline Dashboard (#pageStats) using GET /api/stats/timeline
 * Pure SVG visualizations (zero external libs): nights calendar, cumulative integration/captures,
 * breakdown by device and by constellation (clickable to fly there). */
(() => {
  const U = window.SkyUtil;
  const App = window.StellarApp;
  if (!U || !App) return;

  const container = document.getElementById("pageStats");
  if (!container) return;

  let timelineData = null;
  let fetchedVersion = null;
  let isActive = false;

  function buildFallbackTimeline() {
    const caps = (App.getCaptures() || []).filter((c) => c && c.status === "COMPLETED");
    const nightMap = new Map();
    const devMap = new Map();
    const constMap = new Map();
    const catalog = App.getCatalog() || { constellations: [] };

    for (const c of caps) {
      const raw = c.capturedAt || c.timestampUtc || c.createdUtc || "";
      const dateMatch = String(raw).match(/^(\d{4}-\d{2}-\d{2})/);
      const dateStr = dateMatch ? dateMatch[1] : new Date(raw || Date.now()).toISOString().slice(0, 10);
      const exp = Math.max(0, Number(c.totalIntegrationSec) || 0);

      const n = nightMap.get(dateStr) || { date: dateStr, captures: 0, integrationSec: 0 };
      n.captures += 1;
      n.integrationSec += exp;
      nightMap.set(dateStr, n);

      const dev = (c.deviceModel || "Desconhecido").trim() || "Desconhecido";
      const d = devMap.get(dev) || { device: dev, captures: 0, integrationSec: 0 };
      d.captures += 1;
      d.integrationSec += exp;
      devMap.set(dev, d);

      if (c.solvedRaDeg != null && c.solvedDecDeg != null && Array.isArray(catalog.constellations)) {
        let bestName = null;
        let bestSep = 35;
        for (const con of catalog.constellations) {
          if (!Array.isArray(con.center) || con.center.length < 2) continue;
          const sep = U.angularSepDeg(c.solvedRaDeg, c.solvedDecDeg, con.center[0], con.center[1]);
          if (sep < bestSep) {
            bestSep = sep;
            bestName = con.name || con.abbr;
          }
        }
        if (bestName) {
          constMap.set(bestName, (constMap.get(bestName) || 0) + 1);
        }
      }
    }

    const nights = Array.from(nightMap.values()).sort((a, b) => a.date.localeCompare(b.date));
    let cumC = 0;
    let cumI = 0;
    const coverageOverTime = nights.map((n) => {
      cumC += n.captures;
      cumI += n.integrationSec;
      return { date: n.date, cumulativeCaptures: cumC, cumulativeIntegrationSec: cumI };
    });

    const byDevice = Array.from(devMap.values()).sort((a, b) => b.integrationSec - a.integrationSec || b.captures - a.captures);
    const byConstellation = Array.from(constMap.entries())
      .map(([constellation, captures]) => ({ constellation, captures }))
      .sort((a, b) => b.captures - a.captures);

    return { nights, byDevice, byConstellation, coverageOverTime, _fallback: true };
  }

  async function fetchTimeline(force = false) {
    const curVer = App.getState().capturesVersion;
    if (!force && timelineData && fetchedVersion === curVer) return timelineData;

    const res = await U.fetchJson("/api/stats/timeline");
    if (res.ok && res.data && Array.isArray(res.data.nights)) {
      timelineData = res.data;
    } else {
      timelineData = buildFallbackTimeline();
    }
    fetchedVersion = curVer;
    return timelineData;
  }

  function renderNightsCalendarSvg(nights) {
    // 52-week contribution heatmap ending at latest activity date or today
    const map = new Map();
    let maxScore = 1;
    let latestMs = Date.now();
    for (const n of nights || []) {
      if (!n?.date) continue;
      const score = (Number(n.integrationSec) || 0) > 0 ? Number(n.integrationSec) : (Number(n.captures) || 0) * 60;
      map.set(n.date, { captures: Number(n.captures) || 0, integrationSec: Number(n.integrationSec) || 0, score });
      if (score > maxScore) maxScore = score;
      const t = Date.parse(`${n.date}T12:00:00Z`);
      if (Number.isFinite(t) && t > latestMs) latestMs = t;
    }

    const end = new Date(latestMs);
    end.setUTCHours(12, 0, 0, 0);
    // Align end to Saturday
    const endDay = end.getUTCDay();
    end.setUTCDate(end.getUTCDate() + (6 - endDay));
    const weeks = 52;
    const totalDays = weeks * 7;
    const start = new Date(end.getTime() - (totalDays - 1) * 86400000);

    const cell = 13;
    const gap = 3;
    const padL = 28;
    const padT = 20;
    const svgW = padL + weeks * (cell + gap) + 12;
    const svgH = padT + 7 * (cell + gap) + 10;

    const monthsPt = ["Jan", "Fev", "Mar", "Abr", "Mai", "Jun", "Jul", "Ago", "Set", "Out", "Nov", "Dez"];
    const dayLabels = [
      [1, "Seg"],
      [3, "Qua"],
      [5, "Sex"],
    ];

    let rects = "";
    let monthTexts = "";
    let lastMonth = -1;

    for (let w = 0; w < weeks; w++) {
      for (let d = 0; d < 7; d++) {
        const dt = new Date(start.getTime() + (w * 7 + d) * 86400000);
        const iso = dt.toISOString().slice(0, 10);
        if (d === 0 && dt.getUTCMonth() !== lastMonth) {
          lastMonth = dt.getUTCMonth();
          const x = padL + w * (cell + gap);
          monthTexts += `<text x="${x}" y="12" fill="var(--muted)" font-size="10" font-family="Consolas, monospace">${monthsPt[lastMonth]}</text>`;
        }
        const entry = map.get(iso);
        let fill = "rgba(148, 163, 184, 0.12)";
        let tip = `${iso}: sem capturas`;
        if (entry && entry.captures > 0) {
          const lvl = Math.log1p(entry.score) / Math.log1p(maxScore);
          const alpha = (0.28 + 0.72 * lvl).toFixed(2);
          fill = `color-mix(in srgb, var(--accent) ${Math.round(Number(alpha) * 100)}%, var(--surface-2))`;
          tip = `${iso}: ${entry.captures} foto(s) • ${U.formatDuration(entry.integrationSec)}`;
        }
        const x = padL + w * (cell + gap);
        const y = padT + d * (cell + gap);
        rects += `<rect x="${x}" y="${y}" width="${cell}" height="${cell}" rx="2.5" fill="${fill}" stroke="rgba(255,255,255,0.06)"><title>${U.escapeHtml(tip)}</title></rect>`;
      }
    }

    let dayTexts = "";
    for (const [row, lbl] of dayLabels) {
      const y = padT + row * (cell + gap) + 10;
      dayTexts += `<text x="0" y="${y}" fill="var(--muted)" font-size="9.5" font-family="Consolas, monospace">${lbl}</text>`;
    }

    return `<svg viewBox="0 0 ${svgW} ${svgH}" width="100%" style="max-width:${svgW}px;display:block;" role="img" aria-label="Calendário de noites de observação">${monthTexts}${dayTexts}${rects}</svg>`;
  }

  function renderCumulativeChartSvg(series) {
    if (!Array.isArray(series) || series.length === 0) {
      return `<div class="subtitle" style="padding:20px 0;text-align:center;">Sem dados históricos suficientes para o gráfico.</div>`;
    }
    const pts = series.length === 1 ? [series[0], series[0]] : series;
    const W = 720;
    const H = 220;
    const padL = 52;
    const padR = 52;
    const padT = 18;
    const padB = 30;
    const plotW = W - padL - padR;
    const plotH = H - padT - padB;

    const maxCap = Math.max(1, ...pts.map((p) => Number(p.cumulativeCaptures) || 0));
    const maxHrs = Math.max(0.01, ...pts.map((p) => (Number(p.cumulativeIntegrationSec) || 0) / 3600));

    const xOf = (i) => padL + (i / Math.max(1, pts.length - 1)) * plotW;
    const yCap = (v) => padT + plotH - (v / maxCap) * plotH;
    const yHrs = (v) => padT + plotH - (v / maxHrs) * plotH;

    const capPath = pts.map((p, i) => `${i === 0 ? "M" : "L"}${xOf(i).toFixed(1)},${yCap(Number(p.cumulativeCaptures) || 0).toFixed(1)}`).join(" ");
    const capArea = `${capPath} L${xOf(pts.length - 1).toFixed(1)},${(padT + plotH).toFixed(1)} L${padL},${(padT + plotH).toFixed(1)} Z`;
    const hrsPath = pts.map((p, i) => `${i === 0 ? "M" : "L"}${xOf(i).toFixed(1)},${yHrs((Number(p.cumulativeIntegrationSec) || 0) / 3600).toFixed(1)}`).join(" ");

    let grid = "";
    for (let g = 0; g <= 4; g++) {
      const y = padT + (plotH * g) / 4;
      const capTick = Math.round(maxCap * (1 - g / 4));
      const hrTick = (maxHrs * (1 - g / 4)).toFixed(maxHrs < 2 ? 2 : 1);
      grid += `<line x1="${padL}" y1="${y.toFixed(1)}" x2="${W - padR}" y2="${y.toFixed(1)}" stroke="var(--border)" stroke-dasharray="3 3" />`;
      grid += `<text x="${padL - 6}" y="${(y + 3).toFixed(1)}" text-anchor="end" fill="var(--accent)" font-size="10" font-family="Consolas, monospace">${capTick}</text>`;
      grid += `<text x="${W - padR + 6}" y="${(y + 3).toFixed(1)}" text-anchor="start" fill="var(--ok)" font-size="10" font-family="Consolas, monospace">${hrTick}h</text>`;
    }

    const xLabelIdxs = pts.length <= 4 ? pts.map((_, i) => i) : [0, Math.floor(pts.length / 3), Math.floor((pts.length * 2) / 3), pts.length - 1];
    let xLabels = "";
    const seenX = new Set();
    for (const idx of xLabelIdxs) {
      if (seenX.has(idx)) continue;
      seenX.add(idx);
      xLabels += `<text x="${xOf(idx).toFixed(1)}" y="${H - 8}" text-anchor="middle" fill="var(--muted)" font-size="10" font-family="Consolas, monospace">${U.escapeHtml(pts[idx].date || "")}</text>`;
    }

    let dots = "";
    if (series.length <= 45) {
      for (let i = 0; i < series.length; i++) {
        const p = series[i];
        const cx = xOf(series.length === 1 ? 0 : i);
        const cy = yCap(Number(p.cumulativeCaptures) || 0);
        const tip = `${p.date}: ${p.cumulativeCaptures} fotos • ${U.formatDuration(p.cumulativeIntegrationSec)}`;
        dots += `<circle cx="${cx.toFixed(1)}" cy="${cy.toFixed(1)}" r="3" fill="var(--accent)"><title>${U.escapeHtml(tip)}</title></circle>`;
      }
    }

    return `
      <svg viewBox="0 0 ${W} ${H}" width="100%" style="display:block;" role="img" aria-label="Evolução acumulada de capturas e exposição">
        ${grid}
        <path d="${capArea}" fill="var(--accent)" fill-opacity="0.14" />
        <path d="${capPath}" fill="none" stroke="var(--accent)" stroke-width="2.2" />
        <path d="${hrsPath}" fill="none" stroke="var(--ok)" stroke-width="2" stroke-dasharray="5 3" />
        ${dots}
        ${xLabels}
      </svg>
      <div class="subtitle" style="display:flex;gap:14px;flex-wrap:wrap;margin-top:4px;">
        <span style="color:var(--accent);">━ Capturas acumuladas (eixo esq.)</span>
        <span style="color:var(--ok);">┄ Horas de integração acumuladas (eixo dir.)</span>
      </div>
    `;
  }

  function renderBars(rows, { labelKey, valueFn, maxVal, formatVal, onClickLabel }) {
    if (!rows || !rows.length) {
      return `<div class="subtitle" style="padding:14px 0;text-align:center;">Sem dados registrados.</div>`;
    }
    const wrap = document.createElement("div");
    wrap.className = "stats-bar-list";
    for (const r of rows) {
      const val = valueFn(r);
      const pct = maxVal > 0 ? Math.max(3, Math.round((val / maxVal) * 100)) : 0;
      const row = document.createElement("div");
      row.className = "stats-bar-row";
      const lblText = String(r[labelKey] || "Desconhecido");

      if (onClickLabel) {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = "stats-bar-label-btn";
        btn.title = `Voar para ${lblText} no Mapa Celeste`;
        btn.textContent = lblText;
        btn.addEventListener("click", () => onClickLabel(r));
        row.appendChild(btn);
      } else {
        const span = document.createElement("span");
        span.className = "stats-bar-label";
        span.title = lblText;
        span.textContent = lblText;
        row.appendChild(span);
      }

      const track = document.createElement("div");
      track.className = "stats-bar-track";
      const fill = document.createElement("div");
      fill.className = "stats-bar-fill";
      fill.style.width = `${pct}%`;
      track.appendChild(fill);
      row.appendChild(track);

      const valEl = document.createElement("span");
      valEl.className = "stats-bar-val";
      valEl.textContent = formatVal(r);
      row.appendChild(valEl);

      wrap.appendChild(row);
    }
    return wrap;
  }

  async function render() {
    if (!isActive) return;
    const data = await fetchTimeline(false);
    if (!isActive || !data) return;

    const nights = Array.isArray(data.nights) ? data.nights : [];
    const byDevice = Array.isArray(data.byDevice) ? data.byDevice : [];
    const byConst = Array.isArray(data.byConstellation) ? data.byConstellation : [];
    const series = Array.isArray(data.coverageOverTime) ? data.coverageOverTime : [];

    const totalCaptures = nights.reduce((a, n) => a + (Number(n.captures) || 0), 0);
    const totalInt = nights.reduce((a, n) => a + (Number(n.integrationSec) || 0), 0);
    const bestNight = nights.reduce(
      (best, n) => (!best || (Number(n.integrationSec) || 0) > (Number(best.integrationSec) || 0) ? n : best),
      null
    );

    container.innerHTML = `
      <div class="stats-shell">
        <header class="stats-header">
          <div>
            <h2>Estatísticas &amp; Linha do Tempo</h2>
            <p class="subtitle">Histórico de noites de observação, integração acumulada, sensores e constelações mapeadas${data._fallback ? " (calculado localmente)" : ""}</p>
          </div>
          <div class="stats-header-actions">
            <a class="btn btn-outline btn-sm" href="/api/export/captures.csv" download="capturas.csv">⬇ CSV</a>
            <a class="btn btn-outline btn-sm" href="/api/export/captures.json" download="capturas.json">⬇ JSON</a>
            <a class="btn btn-outline btn-sm" href="/api/export/footprints.kml" download="footprints.kml">⬇ KML</a>
            <button type="button" id="btnStatsRefresh" class="btn btn-outline btn-sm">↻ Atualizar</button>
          </div>
        </header>

        <section class="stats-kpis" aria-label="Indicadores do observatório">
          <article class="stats-kpi">
            <span class="stats-kpi-lbl">Noites Ativas</span>
            <strong class="stats-kpi-val">${nights.length}</strong>
            <span class="stats-kpi-sub">${bestNight ? `Melhor: ${bestNight.date}` : "Sem noites"}</span>
          </article>
          <article class="stats-kpi">
            <span class="stats-kpi-lbl">Capturas Concluídas</span>
            <strong class="stats-kpi-val">${totalCaptures}</strong>
            <span class="stats-kpi-sub">${nights.length ? `${(totalCaptures / nights.length).toFixed(1)} fotos/noite` : "--"}</span>
          </article>
          <article class="stats-kpi">
            <span class="stats-kpi-lbl">Integração Total</span>
            <strong class="stats-kpi-val">${U.escapeHtml(U.formatDuration(totalInt))}</strong>
            <span class="stats-kpi-sub">${bestNight ? `Pico: ${U.formatDuration(bestNight.integrationSec)}` : "--"}</span>
          </article>
          <article class="stats-kpi">
            <span class="stats-kpi-lbl">Equipamentos</span>
            <strong class="stats-kpi-val">${byDevice.length}</strong>
            <span class="stats-kpi-sub">${U.escapeHtml(byDevice[0]?.device || "--")}</span>
          </article>
          <article class="stats-kpi">
            <span class="stats-kpi-lbl">Constelações</span>
            <strong class="stats-kpi-val">${byConst.length}</strong>
            <span class="stats-kpi-sub">${U.escapeHtml(byConst[0]?.constellation || "--")}</span>
          </article>
        </section>

        <div class="stats-grid">
          <article class="stats-card stats-card-wide">
            <div class="stats-card-head">
              <h3>Calendário de Noites (52 semanas)</h3>
              <span class="subtitle">Passe o cursor nos quadrados para ver capturas e exposição da noite</span>
            </div>
            <div class="stats-chart-wrap">${renderNightsCalendarSvg(nights)}</div>
          </article>

          <article class="stats-card stats-card-wide">
            <div class="stats-card-head">
              <h3>Evolução Acumulada ao Longo do Tempo</h3>
              <span class="subtitle">${series.length} ponto(s) no histórico</span>
            </div>
            <div class="stats-chart-wrap">${renderCumulativeChartSvg(series)}</div>
          </article>

          <article class="stats-card">
            <div class="stats-card-head">
              <h3>Por Equipamento / Câmera</h3>
              <span class="subtitle">Capturas e tempo de integração</span>
            </div>
            <div id="statsByDeviceHost"></div>
          </article>

          <article class="stats-card">
            <div class="stats-card-head">
              <h3>Por Constelação (Top 15)</h3>
              <span class="subtitle">Clique para localizar no Mapa Celeste</span>
            </div>
            <div id="statsByConstHost"></div>
          </article>
        </div>
      </div>
    `;

    container.querySelector("#btnStatsRefresh")?.addEventListener("click", async () => {
      fetchedVersion = null;
      await fetchTimeline(true);
      render();
    });

    const devHost = container.querySelector("#statsByDeviceHost");
    if (devHost) {
      const topDev = byDevice.slice(0, 12);
      const maxDev = Math.max(1, ...topDev.map((d) => Number(d.integrationSec) || Number(d.captures) || 0));
      const useInt = topDev.some((d) => Number(d.integrationSec) > 0);
      const el = renderBars(topDev, {
        labelKey: "device",
        valueFn: (r) => (useInt ? Number(r.integrationSec) || 0 : Number(r.captures) || 0),
        maxVal: maxDev,
        formatVal: (r) => `${r.captures} foto(s) • ${U.formatDuration(r.integrationSec)}`,
      });
      if (typeof el === "string") devHost.innerHTML = el;
      else devHost.appendChild(el);
    }

    const constHost = container.querySelector("#statsByConstHost");
    if (constHost) {
      const topCon = byConst.slice(0, 15);
      const maxCon = Math.max(1, ...topCon.map((c) => Number(c.captures) || 0));
      const catalog = App.getCatalog() || { constellations: [] };
      const el = renderBars(topCon, {
        labelKey: "constellation",
        valueFn: (r) => Number(r.captures) || 0,
        maxVal: maxCon,
        formatVal: (r) => `${r.captures} captura(s)`,
        onClickLabel: (r) => {
          const targetName = String(r.constellation || "").toLowerCase();
          const match = (catalog.constellations || []).find(
            (c) =>
              String(c.name || "").toLowerCase() === targetName ||
              String(c.abbr || "").toLowerCase() === targetName
          );
          if (match && Array.isArray(match.center)) {
            App.flyTo(match.center[0], match.center[1], 65, { popupLabel: `Constelação ${match.name || match.abbr}` });
          } else {
            App.navigateTo("sky");
          }
        },
      });
      if (typeof el === "string") constHost.innerHTML = el;
      else constHost.appendChild(el);
    }
  }

  App.on("pagechange", (page) => {
    isActive = page === "stats";
    if (isActive) render();
  });

  App.on("captures", () => {
    fetchedVersion = null;
    if (isActive) render();
  });
})();
