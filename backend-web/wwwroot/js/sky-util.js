/* StellarApp — shared helpers for the Web UI modules (offline, vanilla JS).
 * Exposes window.SkyUtil. Loaded before observatory.js and every feature module. */
(() => {
  const DEG2RAD = Math.PI / 180.0;
  const RAD2DEG = 180.0 / Math.PI;

  function clamp(v, lo, hi) {
    return Math.max(lo, Math.min(hi, v));
  }

  function normRa(ra) {
    return ((ra % 360.0) + 360.0) % 360.0;
  }

  function escapeHtml(str) {
    return String(str ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#39;");
  }

  function formatRaHms(raDeg) {
    const v = Number(raDeg);
    if (!Number.isFinite(v)) return "--";
    const totalHours = normRa(v) / 15.0;
    const h = Math.floor(totalHours);
    const mFloat = (totalHours - h) * 60.0;
    const m = Math.floor(mFloat);
    const s = (mFloat - m) * 60.0;
    return `${String(h).padStart(2, "0")}h ${String(m).padStart(2, "0")}m ${s.toFixed(1).padStart(4, "0")}s`;
  }

  function formatDecDms(decDeg) {
    const v = Number(decDeg);
    if (!Number.isFinite(v)) return "--";
    const sign = v >= 0 ? "+" : "-";
    const abs = Math.abs(v);
    const d = Math.floor(abs);
    const mFloat = (abs - d) * 60.0;
    const m = Math.floor(mFloat);
    const s = Math.floor((mFloat - m) * 60.0);
    return `${sign}${String(d).padStart(2, "0")}° ${String(m).padStart(2, "0")}' ${String(s).padStart(2, "0")}"`;
  }

  function formatDuration(sec) {
    const val = Number(sec);
    if (!Number.isFinite(val) || val <= 0) return "0s";
    if (val < 60) return `${Math.round(val)}s`;
    const s = Math.round(val);
    const hrs = Math.floor(s / 3600);
    const mins = Math.floor((s % 3600) / 60);
    if (hrs > 0) return mins > 0 ? `${hrs}h ${mins}m` : `${hrs}h`;
    const rem = s % 60;
    return rem > 0 ? `${mins}m ${rem}s` : `${mins}m`;
  }

  function debounce(fn, ms) {
    let t = null;
    const wrapped = (...args) => {
      if (t) clearTimeout(t);
      t = setTimeout(() => {
        t = null;
        fn(...args);
      }, ms);
    };
    wrapped.cancel = () => {
      if (t) clearTimeout(t);
      t = null;
    };
    return wrapped;
  }

  /**
   * fetch wrapper that never throws for HTTP errors.
   * Resolves { ok, status, data, notFound, error, aborted }.
   */
  async function fetchJson(url, opts = {}) {
    const init = { method: opts.method || "GET", signal: opts.signal, headers: {}, cache: opts.cache };
    if (opts.body !== undefined) {
      init.headers["Content-Type"] = "application/json";
      init.body = typeof opts.body === "string" ? opts.body : JSON.stringify(opts.body);
    }
    try {
      const res = await fetch(url, init);
      let data = null;
      const ct = res.headers.get("content-type") || "";
      if (ct.includes("json")) {
        data = await res.json().catch(() => null);
      } else if (opts.text) {
        data = await res.text().catch(() => null);
      }
      return {
        ok: res.ok,
        status: res.status,
        data,
        notFound: res.status === 404 || res.status === 405 || res.status === 501,
        error: res.ok ? null : (data && data.error) || `HTTP ${res.status}`,
        aborted: false,
      };
    } catch (err) {
      const aborted = err && err.name === "AbortError";
      return { ok: false, status: 0, data: null, notFound: false, error: aborted ? "Cancelado" : (err?.message || "Falha de rede"), aborted };
    }
  }

  /** Friendly pt-BR message for an HTTP failure. */
  function friendlyHttpError(status, serverMsg) {
    if (serverMsg && typeof serverMsg === "string" && serverMsg.length < 240) return serverMsg;
    if (status === 0) return "Sem conexão com o servidor. Verifique a rede e tente novamente.";
    if (status === 400) return "Requisição inválida. Verifique os arquivos e tente novamente.";
    if (status === 401) return "Sessão administrativa expirada. Entre novamente.";
    if (status === 403) return "Acesso negado.";
    if (status === 404) return "Recurso não encontrado neste servidor.";
    if (status === 409) return "Conflito: a operação já está em andamento.";
    if (status === 413) return "Arquivo grande demais para o servidor.";
    if (status === 415) return "Formato de arquivo não suportado.";
    if (status === 429) return "Muitas requisições. Aguarde alguns segundos.";
    if (status >= 500) return "Erro interno no servidor ou motor científico indisponível.";
    return `Erro HTTP ${status}`;
  }

  // --- Geometry -------------------------------------------------------------
  function raDecToVec(raDeg, decDeg) {
    const r = raDeg * DEG2RAD;
    const d = decDeg * DEG2RAD;
    const cd = Math.cos(d);
    return [cd * Math.cos(r), cd * Math.sin(r), Math.sin(d)];
  }

  function vecToRaDec(v) {
    const len = Math.hypot(v[0], v[1], v[2]) || 1;
    return {
      ra: normRa(Math.atan2(v[1], v[0]) * RAD2DEG),
      dec: Math.asin(clamp(v[2] / len, -1, 1)) * RAD2DEG,
    };
  }

  function angularSepDeg(ra1, dec1, ra2, dec2) {
    const a = raDecToVec(ra1, dec1);
    const b = raDecToVec(ra2, dec2);
    const dot = a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    return Math.acos(clamp(dot, -1, 1)) * RAD2DEG;
  }

  function projectGnomonic(raDeg, decDeg, cRaDeg, cDecDeg) {
    const r0 = cRaDeg * DEG2RAD;
    const d0 = cDecDeg * DEG2RAD;
    const r = raDeg * DEG2RAD;
    const d = decDeg * DEG2RAD;
    const dr = r - r0;
    const sd0 = Math.sin(d0);
    const cd0 = Math.cos(d0);
    const sd = Math.sin(d);
    const cd = Math.cos(d);
    const cosC = sd0 * sd + cd0 * cd * Math.cos(dr);
    if (cosC <= 0.05) return null;
    return {
      x: (cd * Math.sin(dr)) / cosC,
      y: (cd0 * sd - sd0 * cd * Math.cos(dr)) / cosC,
    };
  }

  function pointInPolygonXY(px, py, poly) {
    let inside = false;
    for (let i = 0, j = poly.length - 1; i < poly.length; j = i++) {
      const xi = poly[i].x;
      const yi = poly[i].y;
      const xj = poly[j].x;
      const yj = poly[j].y;
      if (yi > py !== yj > py && px < ((xj - xi) * (py - yi)) / (yj - yi + 1e-12) + xi) inside = !inside;
    }
    return inside;
  }

  function parsePoly(json) {
    if (Array.isArray(json)) return json;
    if (!json || typeof json !== "string") return null;
    try {
      const p = JSON.parse(json);
      return Array.isArray(p) && p.length >= 3 ? p : null;
    } catch {
      return null;
    }
  }

  /** Prepared footprint for fast repeated containment tests. */
  function prepareFootprint(polyRaDec, centerRa, centerDec) {
    const poly = parsePoly(polyRaDec);
    if (!poly) return null;
    let cRa = Number(centerRa);
    let cDec = Number(centerDec);
    if (!Number.isFinite(cRa) || !Number.isFinite(cDec)) {
      let sx = 0, sy = 0, sz = 0;
      for (const p of poly) {
        const v = raDecToVec(Number(p[0]), Number(p[1]));
        sx += v[0];
        sy += v[1];
        sz += v[2];
      }
      const c = vecToRaDec([sx, sy, sz]);
      cRa = c.ra;
      cDec = c.dec;
    }
    const xy = [];
    let maxR = 0;
    for (const p of poly) {
      const q = projectGnomonic(Number(p[0]), Number(p[1]), cRa, cDec);
      if (!q) return null;
      xy.push(q);
      maxR = Math.max(maxR, angularSepDeg(cRa, cDec, Number(p[0]), Number(p[1])));
    }
    return { poly, xy, cRa, cDec, radiusDeg: maxR };
  }

  function footprintContains(fp, ra, dec) {
    if (!fp) return false;
    if (angularSepDeg(fp.cRa, fp.cDec, ra, dec) > fp.radiusDeg + 0.01) return false;
    const q = projectGnomonic(ra, dec, fp.cRa, fp.cDec);
    if (!q) return false;
    return pointInPolygonXY(q.x, q.y, fp.xy);
  }

  /** Approximate overlap percentage (of A and of B) between two prepared footprints. */
  function footprintOverlap(fpA, fpB, gridN = 20) {
    if (!fpA || !fpB) return null;
    if (angularSepDeg(fpA.cRa, fpA.cDec, fpB.cRa, fpB.cDec) > fpA.radiusDeg + fpB.radiusDeg) return null;
    const mid = vecToRaDec(
      raDecToVec(fpA.cRa, fpA.cDec).map((v, i) => v + raDecToVec(fpB.cRa, fpB.cDec)[i])
    );
    const pa = [];
    const pb = [];
    for (const p of fpA.poly) {
      const q = projectGnomonic(Number(p[0]), Number(p[1]), mid.ra, mid.dec);
      if (!q) return null;
      pa.push(q);
    }
    for (const p of fpB.poly) {
      const q = projectGnomonic(Number(p[0]), Number(p[1]), mid.ra, mid.dec);
      if (!q) return null;
      pb.push(q);
    }
    let minX = Infinity, maxX = -Infinity, minY = Infinity, maxY = -Infinity;
    for (const q of pa.concat(pb)) {
      minX = Math.min(minX, q.x);
      maxX = Math.max(maxX, q.x);
      minY = Math.min(minY, q.y);
      maxY = Math.max(maxY, q.y);
    }
    let cA = 0, cB = 0, cAB = 0;
    for (let gy = 0; gy < gridN; gy++) {
      const y = minY + ((maxY - minY) * (gy + 0.5)) / gridN;
      for (let gx = 0; gx < gridN; gx++) {
        const x = minX + ((maxX - minX) * (gx + 0.5)) / gridN;
        const inA = pointInPolygonXY(x, y, pa);
        const inB = pointInPolygonXY(x, y, pb);
        if (inA) cA++;
        if (inB) cB++;
        if (inA && inB) cAB++;
      }
    }
    if (!cAB || !cA || !cB) return null;
    return { pctOfA: (100 * cAB) / cA, pctOfB: (100 * cAB) / cB, centerRa: mid.ra, centerDec: mid.dec };
  }

  // --- Time & horizontal coordinates ----------------------------------------
  function julianDate(date) {
    return date.getTime() / 86400000.0 + 2440587.5;
  }

  function gmstDeg(date) {
    const jd = julianDate(date);
    const t = (jd - 2451545.0) / 36525.0;
    const g = 280.46061837 + 360.98564736629 * (jd - 2451545.0) + 0.000387933 * t * t - (t * t * t) / 38710000.0;
    return normRa(g);
  }

  function lstDeg(date, lonDeg) {
    return normRa(gmstDeg(date) + lonDeg);
  }

  /** Equatorial -> horizontal. Azimuth from North through East (degrees). */
  function raDecToAltAz(raDeg, decDeg, latDeg, lonDeg, date) {
    const ha = (lstDeg(date, lonDeg) - raDeg) * DEG2RAD;
    const dec = decDeg * DEG2RAD;
    const lat = latDeg * DEG2RAD;
    const sinAlt = Math.sin(dec) * Math.sin(lat) + Math.cos(dec) * Math.cos(lat) * Math.cos(ha);
    const alt = Math.asin(clamp(sinAlt, -1, 1));
    const y = -Math.cos(dec) * Math.sin(ha);
    const x = Math.sin(dec) * Math.cos(lat) - Math.cos(dec) * Math.sin(lat) * Math.cos(ha);
    const az = Math.atan2(y, x);
    return { alt: alt * RAD2DEG, az: normRa(az * RAD2DEG) };
  }

  /** Horizontal -> equatorial (azimuth from North through East). */
  function altAzToRaDec(altDeg, azDeg, latDeg, lonDeg, date) {
    const alt = altDeg * DEG2RAD;
    const az = azDeg * DEG2RAD;
    const lat = latDeg * DEG2RAD;
    const sinDec = Math.sin(alt) * Math.sin(lat) + Math.cos(alt) * Math.cos(lat) * Math.cos(az);
    const dec = Math.asin(clamp(sinDec, -1, 1));
    const y = -Math.sin(az) * Math.cos(alt);
    const x = Math.sin(alt) * Math.cos(lat) - Math.cos(alt) * Math.sin(lat) * Math.cos(az);
    const ha = Math.atan2(y, x) * RAD2DEG;
    return { ra: normRa(lstDeg(date, lonDeg) - ha), dec: dec * RAD2DEG };
  }

  // --- WCS (TAN-SIP, same conventions as timelapse-viewer.js shader) --------
  function buildWcs(cap) {
    if (!cap) return null;
    const ra0 = Number(cap.solvedRaDeg);
    const dec0 = Number(cap.solvedDecDeg);
    const crpixX = Number(cap.crpixX);
    const crpixY = Number(cap.crpixY);
    const cd = cap.cdMatrix;
    if (!Number.isFinite(ra0) || !Number.isFinite(dec0) || !Number.isFinite(crpixX) || !Number.isFinite(crpixY)) return null;
    if (!Array.isArray(cd) || cd.length !== 2 || !Array.isArray(cd[0]) || !Array.isArray(cd[1])) return null;
    const c00 = Number(cd[0][0]);
    const c01 = Number(cd[0][1]);
    const c10 = Number(cd[1][0]);
    const c11 = Number(cd[1][1]);
    const det = c00 * c11 - c01 * c10;
    if (!Number.isFinite(det) || Math.abs(det) < 1e-18) return null;
    const width = Number(cap.wcsImageWidth || cap.imageWidth);
    const height = Number(cap.wcsImageHeight || cap.imageHeight);
    if (!(width > 1 && height > 1)) return null;
    const A = Array.isArray(cap.aSip) ? cap.aSip.map(Number) : [];
    const B = Array.isArray(cap.bSip) ? cap.bSip.map(Number) : [];
    const order = A.length >= 7 && B.length >= 7 ? 3 : A.length >= 3 && B.length >= 3 ? 2 : 0;
    const norm = Number(cap.sipNorm) > 0 ? Number(cap.sipNorm) : Math.max(width, height) * 0.5;
    const inv = [c11 / det, -c01 / det, -c10 / det, c00 / det];

    const sip = (u, v) => {
      if (!order) return [0, 0];
      const un = u / norm;
      const vn = v / norm;
      const u2 = un * un, uv = un * vn, v2 = vn * vn;
      let du = (A[0] || 0) * u2 + (A[1] || 0) * uv + (A[2] || 0) * v2;
      let dv = (B[0] || 0) * u2 + (B[1] || 0) * uv + (B[2] || 0) * v2;
      if (order >= 3) {
        const u3 = u2 * un, u2v = u2 * vn, uv2 = un * v2, v3 = v2 * vn;
        du += (A[3] || 0) * u3 + (A[4] || 0) * u2v + (A[5] || 0) * uv2 + (A[6] || 0) * v3;
        dv += (B[3] || 0) * u3 + (B[4] || 0) * u2v + (B[5] || 0) * uv2 + (B[6] || 0) * v3;
      }
      return [clamp(du, -200, 200), clamp(dv, -200, 200)];
    };

    const r0 = ra0 * DEG2RAD;
    const d0 = dec0 * DEG2RAD;
    const P0 = [Math.cos(d0) * Math.cos(r0), Math.cos(d0) * Math.sin(r0), Math.sin(d0)];
    const E = [-Math.sin(r0), Math.cos(r0), 0];
    const N = [-Math.sin(d0) * Math.cos(r0), -Math.sin(d0) * Math.sin(r0), Math.cos(d0)];

    return {
      width,
      height,
      pixToSky(x, y) {
        const u = x - crpixX;
        const v = y - crpixY;
        const [du, dv] = sip(u, v);
        const U = u + du;
        const V = v + dv;
        const xi = (c00 * U + c01 * V) * DEG2RAD;
        const eta = (c10 * U + c11 * V) * DEG2RAD;
        return vecToRaDec([
          P0[0] + xi * E[0] + eta * N[0],
          P0[1] + xi * E[1] + eta * N[1],
          P0[2] + xi * E[2] + eta * N[2],
        ]);
      },
      skyToPix(ra, dec) {
        const q = projectGnomonic(ra, dec, ra0, dec0);
        if (!q) return null;
        const xi = q.x * RAD2DEG;
        const eta = q.y * RAD2DEG;
        const up = inv[0] * xi + inv[1] * eta;
        const vp = inv[2] * xi + inv[3] * eta;
        let u = up;
        let v = vp;
        for (let i = 0; i < 6 && order; i++) {
          const [du, dv] = sip(u, v);
          u = up - du;
          v = vp - dv;
        }
        return { x: u + crpixX, y: v + crpixY };
      },
    };
  }

  /** Least-squares affine transform mapping src points to dst points: dst = M*src + t. */
  function fitAffine(src, dst) {
    const n = Math.min(src.length, dst.length);
    if (n < 3) return null;
    let sxx = 0, sxy = 0, syy = 0, sx = 0, sy = 0;
    let bx0 = 0, bx1 = 0, bx2 = 0, by0 = 0, by1 = 0, by2 = 0;
    for (let i = 0; i < n; i++) {
      const x = src[i].x, y = src[i].y, X = dst[i].x, Y = dst[i].y;
      sxx += x * x; sxy += x * y; syy += y * y; sx += x; sy += y;
      bx0 += x * X; bx1 += y * X; bx2 += X;
      by0 += x * Y; by1 += y * Y; by2 += Y;
    }
    const m = [[sxx, sxy, sx], [sxy, syy, sy], [sx, sy, n]];
    const solve = (b) => {
      const a = m.map((row, i) => [...row, b[i]]);
      for (let c = 0; c < 3; c++) {
        let piv = c;
        for (let r = c + 1; r < 3; r++) if (Math.abs(a[r][c]) > Math.abs(a[piv][c])) piv = r;
        if (Math.abs(a[piv][c]) < 1e-12) return null;
        [a[c], a[piv]] = [a[piv], a[c]];
        for (let r = 0; r < 3; r++) {
          if (r === c) continue;
          const f = a[r][c] / a[c][c];
          for (let k = c; k < 4; k++) a[r][k] -= f * a[c][k];
        }
      }
      return [a[0][3] / a[0][0], a[1][3] / a[1][1], a[2][3] / a[2][2]];
    };
    const px = solve([bx0, bx1, bx2]);
    const py = solve([by0, by1, by2]);
    if (!px || !py) return null;
    // Canvas transform order: a, b, c, d, e, f  => X = a*x + c*y + e ; Y = b*x + d*y + f
    return { a: px[0], c: px[1], e: px[2], b: py[0], d: py[1], f: py[2] };
  }

  // --- Overlay drawing helpers ---------------------------------------------
  /** Strokes a polyline of [ra, dec] points with a projector from StellarApp overlay hooks. */
  function strokeSkyPolyline(ctx, proj, pts, closed = false) {
    if (!pts || pts.length < 2) return;
    const list = closed ? pts.concat([pts[0]]) : pts;
    const maxJump = Math.max(proj.w, proj.h) * 0.6;
    let pen = false;
    let prev = null;
    let prevRa = null;
    ctx.beginPath();
    for (const p of list) {
      const s = proj.project(p[0], p[1]);
      if (!s) {
        pen = false;
        prev = null;
        continue;
      }
      const wrapBreak = proj.wrapsRa && prevRa != null && Math.abs(p[0] - prevRa) > 180;
      const jumpBreak = prev && Math.hypot(s.x - prev.x, s.y - prev.y) > maxJump;
      if (!pen || wrapBreak || jumpBreak) {
        ctx.moveTo(s.x, s.y);
        pen = true;
      } else {
        ctx.lineTo(s.x, s.y);
      }
      prev = s;
      prevRa = p[0];
    }
    ctx.stroke();
  }

  function onScreen(s, proj, margin = 20) {
    return Boolean(s) && s.x >= -margin && s.y >= -margin && s.x <= proj.w + margin && s.y <= proj.h + margin;
  }

  // --- Local storage ---------------------------------------------------------
  function lsGet(key, fallback) {
    try {
      const raw = localStorage.getItem(key);
      if (raw == null) return fallback;
      return JSON.parse(raw);
    } catch {
      return fallback;
    }
  }

  function lsSet(key, value) {
    try {
      localStorage.setItem(key, JSON.stringify(value));
      return true;
    } catch {
      return false;
    }
  }

  async function copyText(text) {
    if (navigator.clipboard && navigator.clipboard.writeText && window.isSecureContext) {
      try {
        await navigator.clipboard.writeText(text);
        return true;
      } catch {}
    }
    const ta = document.createElement("textarea");
    ta.value = text;
    ta.setAttribute("readonly", "");
    ta.style.position = "fixed";
    ta.style.opacity = "0";
    document.body.appendChild(ta);
    ta.select();
    let ok = false;
    try {
      ok = document.execCommand("copy");
    } catch {}
    document.body.removeChild(ta);
    return ok;
  }

  function prefersReducedMotion() {
    return Boolean(window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches);
  }

  // --- Floating tool panels (one visible at a time on the sky page) ---------
  const panels = new Map();

  function getPanelHost() {
    let host = document.getElementById("toolPanelHost");
    if (!host) {
      host = document.createElement("div");
      host.id = "toolPanelHost";
      host.className = "tool-panel-host";
      const stage = document.getElementById("pageSky") || document.body;
      stage.appendChild(host);
    }
    return host;
  }

  /**
   * createPanel({ id, title, onOpen, onClose }) -> { el, body, open(), close(), toggle(), isOpen() }
   */
  function createPanel({ id, title, onOpen, onClose, wide = false }) {
    if (panels.has(id)) return panels.get(id);
    const el = document.createElement("section");
    el.className = "tool-panel hidden" + (wide ? " tool-panel-wide" : "");
    el.id = id;
    el.setAttribute("role", "region");
    const titleId = `${id}Title`;
    el.setAttribute("aria-labelledby", titleId);
    el.innerHTML = `
      <header class="tool-panel-head">
        <h3 id="${titleId}">${escapeHtml(title)}</h3>
        <button type="button" class="tool-panel-close" aria-label="Fechar painel ${escapeHtml(title)}" title="Fechar">✕</button>
      </header>
      <div class="tool-panel-body"></div>
    `;
    getPanelHost().appendChild(el);
    const body = el.querySelector(".tool-panel-body");
    let lastTrigger = null;
    const api = {
      el,
      body,
      isOpen: () => !el.classList.contains("hidden"),
      open(trigger = null) {
        for (const [pid, p] of panels.entries()) {
          if (pid !== id && p.isOpen()) p.close(false);
        }
        lastTrigger = trigger || document.activeElement;
        el.classList.remove("hidden");
        if (onOpen) onOpen();
      },
      close(restoreFocus = true) {
        if (el.classList.contains("hidden")) return;
        el.classList.add("hidden");
        if (onClose) onClose();
        if (restoreFocus && lastTrigger && document.body.contains(lastTrigger)) {
          try {
            lastTrigger.focus();
          } catch {}
        }
      },
      toggle(trigger = null) {
        if (api.isOpen()) api.close();
        else api.open(trigger);
      },
      setTitle(t) {
        el.querySelector(`#${titleId}`).textContent = t;
      },
    };
    el.querySelector(".tool-panel-close").addEventListener("click", () => api.close());
    el.addEventListener("keydown", (e) => {
      if (e.key === "Escape") {
        e.stopPropagation();
        api.close();
      }
    });
    panels.set(id, api);
    return api;
  }

  /** Adds a button to the sky "Ferramentas" toolbar (created lazily). */
  function addToolButton({ id, label, title, onClick, order = 50 }) {
    let bar = document.getElementById("skyToolsBar");
    if (!bar) {
      const body = document.getElementById("skyHudBody");
      if (!body) return null;
      bar = document.createElement("div");
      bar.id = "skyToolsBar";
      bar.className = "sky-tools-bar";
      bar.setAttribute("role", "toolbar");
      bar.setAttribute("aria-label", "Ferramentas do mapa");
      body.appendChild(bar);
    }
    if (document.getElementById(id)) return document.getElementById(id);
    const btn = document.createElement("button");
    btn.type = "button";
    btn.id = id;
    btn.className = "btn-mini sky-tool-btn";
    btn.innerHTML = label;
    if (title) {
      btn.title = title;
      btn.setAttribute("aria-label", title);
    }
    btn.dataset.order = String(order);
    btn.addEventListener("click", (e) => onClick && onClick(e, btn));
    const siblings = Array.from(bar.children);
    const before = siblings.find((s) => Number(s.dataset.order || 50) > order);
    bar.insertBefore(btn, before || null);
    return btn;
  }

  /** Adds a checkbox chip to the HUD layer toggles. */
  function addLayerToggle({ id, label, checked = false, title = "", onChange }) {
    const wrap = document.querySelector("#skyHudBody .layer-toggles");
    if (!wrap) return null;
    if (document.getElementById(id)) return document.getElementById(id);
    const lbl = document.createElement("label");
    lbl.className = "toggle-chip";
    if (title) lbl.title = title;
    const input = document.createElement("input");
    input.type = "checkbox";
    input.id = id;
    input.checked = Boolean(checked);
    lbl.appendChild(input);
    lbl.appendChild(document.createTextNode(` ${label}`));
    wrap.appendChild(lbl);
    input.addEventListener("change", () => onChange && onChange(input.checked));
    return input;
  }

  window.SkyUtil = {
    DEG2RAD,
    RAD2DEG,
    clamp,
    normRa,
    escapeHtml,
    formatRaHms,
    formatDecDms,
    formatDuration,
    debounce,
    fetchJson,
    friendlyHttpError,
    raDecToVec,
    vecToRaDec,
    angularSepDeg,
    projectGnomonic,
    pointInPolygonXY,
    parsePoly,
    prepareFootprint,
    footprintContains,
    footprintOverlap,
    julianDate,
    gmstDeg,
    lstDeg,
    raDecToAltAz,
    altAzToRaDec,
    buildWcs,
    fitAffine,
    strokeSkyPolyline,
    onScreen,
    lsGet,
    lsSet,
    copyText,
    prefersReducedMotion,
    createPanel,
    addToolButton,
    addLayerToggle,
  };
})();
