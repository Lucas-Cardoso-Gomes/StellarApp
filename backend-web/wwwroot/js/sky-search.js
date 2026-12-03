(() => {
  function normalizeText(str) {
    return String(str ?? "")
      .normalize("NFD")
      .replace(/[\u0300-\u036f]/g, "")
      .toLowerCase()
      .trim();
  }

  function escapeHtml(str) {
    return String(str ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function defaultFormatRaHms(raDeg) {
    const totalHours = (((raDeg % 360) + 360) % 360) / 15.0;
    const h = Math.floor(totalHours);
    const mFloat = (totalHours - h) * 60.0;
    const m = Math.floor(mFloat);
    const s = (mFloat - m) * 60.0;
    return `${String(h).padStart(2, "0")}h ${String(m).padStart(2, "0")}m ${s.toFixed(1).padStart(4, "0")}s`;
  }

  function defaultFormatDecDms(decDeg) {
    const sign = decDeg >= 0 ? "+" : "-";
    const abs = Math.abs(decDeg);
    const d = Math.floor(abs);
    const mFloat = (abs - d) * 60.0;
    const m = Math.floor(mFloat);
    const s = Math.floor((mFloat - m) * 60.0);
    return `${sign}${String(d).padStart(2, "0")}° ${String(m).padStart(2, "0")}' ${String(s).padStart(2, "0")}"`;
  }

  function parseRaToken(raw) {
    const s = raw.trim();
    if (!s) return null;

    // HMS format: 05h 35m, 05h 35m 17.3s, 05h35m17s, 05:35:17.3, 05:35
    const hmsMatch = s.match(
      /^(\d{1,2})\s*(?:h|:)\s*(\d{1,2})(?:\s*m\s*(?:(\d{1,2}(?:\.\d+)?)\s*s?)?|\s*:\s*(\d{1,2}(?:\.\d+)?))?\s*$/i
    );
    if (hmsMatch) {
      const h = Number(hmsMatch[1]);
      const m = Number(hmsMatch[2]);
      const secStr = hmsMatch[3] ?? hmsMatch[4];
      const sec = secStr != null ? Number(secStr) : 0;
      if (h >= 0 && h <= 24 && m >= 0 && m < 60 && sec >= 0 && sec < 60) {
        const deg = (h + m / 60 + sec / 3600) * 15.0;
        return ((deg % 360) + 360) % 360;
      }
      return null;
    }

    // Plain decimal degrees
    const decMatch = s.match(/^([+-]?\d+(?:\.\d+)?)\s*°?$/);
    if (decMatch) {
      const deg = Number(decMatch[1]);
      if (Number.isFinite(deg) && deg >= -360 && deg <= 360) {
        return ((deg % 360) + 360) % 360;
      }
    }

    return null;
  }

  function parseDecToken(raw) {
    const s = raw.trim();
    if (!s) return null;

    // DMS format: -05° 23', -05° 23' 12", +41d 16m 09s, -05:23:12
    const dmsMatch = s.match(
      /^([+-]?\d{1,2})\s*(?:°|d|:)\s*(\d{1,2})(?:\s*(?:'|′|m)\s*(?:(\d{1,2}(?:\.\d+)?)\s*(?:"|″|s)?)?|\s*:\s*(\d{1,2}(?:\.\d+)?))?\s*$/i
    );
    if (dmsMatch) {
      const degStr = dmsMatch[1];
      const sign = degStr.startsWith("-") ? -1 : 1;
      const d = Math.abs(Number(degStr));
      const m = Number(dmsMatch[2]);
      const secStr = dmsMatch[3] ?? dmsMatch[4];
      const sec = secStr != null ? Number(secStr) : 0;
      if (d >= 0 && d <= 90 && m >= 0 && m < 60 && sec >= 0 && sec < 60) {
        const val = sign * (d + m / 60 + sec / 3600);
        if (val >= -90 && val <= 90) return val;
      }
      return null;
    }

    // Plain decimal degrees
    const decMatch = s.match(/^([+-]?\d+(?:\.\d+)?)\s*°?$/);
    if (decMatch) {
      const deg = Number(decMatch[1]);
      if (Number.isFinite(deg) && deg >= -90 && deg <= 90) {
        return deg;
      }
    }

    return null;
  }

  function parseJ2000Coordinates(query) {
    const cleaned = String(query || "")
      .replace(/ra\s*[:=]/gi, "")
      .replace(/dec\s*[:=]/gi, ",")
      .trim();
    if (!cleaned) return null;

    // 1. Comma or semicolon separated
    if (/[,;]/.test(cleaned)) {
      const parts = cleaned.split(/[,;]/).map((p) => p.trim()).filter(Boolean);
      if (parts.length === 2) {
        const ra = parseRaToken(parts[0]);
        const dec = parseDecToken(parts[1]);
        if (ra != null && dec != null) return { ra, dec };
      }
    }

    // 2. HMS + DMS without comma (e.g. "05h 35m -05° 23'" or "05h35m17s -05d23m")
    const splitHmsDms = cleaned.match(
      /^(\d{1,2}\s*(?:h|:)\s*\d{1,2}(?:\s*m\s*(?:\d{1,2}(?:\.\d+)?\s*s?)?|\s*:\s*\d{1,2}(?:\.\d+)?)?)\s+([+-]\s*\d{1,2}.*)$/i
    );
    if (splitHmsDms) {
      const ra = parseRaToken(splitHmsDms[1]);
      const dec = parseDecToken(splitHmsDms[2].replace(/\s+/g, " ").replace(/^([+-])\s+/, "$1"));
      if (ra != null && dec != null) return { ra, dec };
    }

    // 3. Space-separated decimal pair (e.g. "83.82 -5.39")
    const decPair = cleaned.match(/^([+-]?\d+(?:\.\d+)?)\s*°?\s+([+-]?\d+(?:\.\d+)?)\s*°?$/);
    if (decPair) {
      const ra = parseRaToken(decPair[1]);
      const dec = parseDecToken(decPair[2]);
      if (ra != null && dec != null) return { ra, dec };
    }

    return null;
  }

  class SkySearchController {
    constructor(opts = {}) {
      this.getCatalog = opts.getCatalog || (() => ({ constellations: [], objects: [] }));
      this.getCaptures = opts.getCaptures || (() => []);
      this.onSelectTarget = opts.onSelectTarget || null;
      this.formatRaHms = opts.formatRaHms || defaultFormatRaHms;
      this.formatDecDms = opts.formatDecDms || defaultFormatDecDms;

      this.modal = document.getElementById("skySearchModal");
      this.input = document.getElementById("skySearchInput");
      this.resultsEl = document.getElementById("skySearchResults");
      this.closeBtn = document.getElementById("btnCloseSkySearch");
      this.triggerBtn = document.getElementById("btnOpenSkySearch");

      this.isOpen = false;
      this.results = [];
      this.activeIndex = 0;

      this._bindEvents();
    }

    _bindEvents() {
      if (this.triggerBtn) {
        this.triggerBtn.addEventListener("click", () => this.open());
      }
      if (this.closeBtn) {
        this.closeBtn.addEventListener("click", () => this.close());
      }
      if (this.modal) {
        this.modal.addEventListener("click", (e) => {
          if (e.target === this.modal) this.close();
        });
      }
      if (this.input) {
        this.input.addEventListener("input", () => {
          this.activeIndex = 0;
          this._updateResults();
        });
        this.input.addEventListener("keydown", (e) => {
          if (e.key === "ArrowDown") {
            e.preventDefault();
            if (this.results.length > 0) {
              this.activeIndex = (this.activeIndex + 1) % this.results.length;
              this._renderResults();
            }
          } else if (e.key === "ArrowUp") {
            e.preventDefault();
            if (this.results.length > 0) {
              this.activeIndex = (this.activeIndex - 1 + this.results.length) % this.results.length;
              this._renderResults();
            }
          } else if (e.key === "Enter") {
            e.preventDefault();
            if (this.results[this.activeIndex]) {
              this._selectResult(this.results[this.activeIndex]);
            }
          } else if (e.key === "Escape") {
            e.preventDefault();
            this.close();
          }
        });
      }

      document.addEventListener("keydown", (e) => {
        if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "k") {
          e.preventDefault();
          if (this.isOpen) {
            this.close();
          } else {
            this.open();
          }
        } else if (e.key === "Escape" && this.isOpen) {
          e.preventDefault();
          this.close();
        }
      });
    }

    open() {
      if (!this.modal) return;
      this.isOpen = true;
      this.activeIndex = 0;
      this.modal.classList.remove("hidden");
      this._updateResults();
      requestAnimationFrame(() => {
        if (this.input) {
          this.input.focus();
          this.input.select();
        }
      });
    }

    close() {
      if (!this.modal) return;
      this.isOpen = false;
      this.modal.classList.add("hidden");
    }

    _buildSearchCandidates(queryRaw) {
      const q = normalizeText(queryRaw);
      const qCompact = q.replace(/\s+/g, "");
      const catalog = this.getCatalog() || {};
      const objects = Array.isArray(catalog.objects) ? catalog.objects : [];
      const constellations = Array.isArray(catalog.constellations) ? catalog.constellations : [];
      const captures = Array.isArray(this.getCaptures()) ? this.getCaptures() : [];

      const items = [];

      // 1. Direct J2000 coordinate match
      const parsedCoords = parseJ2000Coordinates(queryRaw);
      if (parsedCoords) {
        items.push({
          score: 1000,
          kind: "J2000",
          kindLabel: "Coord J2000",
          title: `Ir para ${this.formatRaHms(parsedCoords.ra)} • ${this.formatDecDms(parsedCoords.dec)}`,
          subtitle: `Coordenada direta (${parsedCoords.ra.toFixed(3)}°, ${parsedCoords.dec.toFixed(3)}°)`,
          ra: parsedCoords.ra,
          dec: parsedCoords.dec,
          fov: 28,
        });
      }

      // 2. Solved captures
      for (const cap of captures) {
        if (cap.status !== "COMPLETED" || cap.solvedRaDeg == null || cap.solvedDecDeg == null) continue;
        const name =
          cap.imageFileName && !/^input\./i.test(cap.imageFileName)
            ? cap.imageFileName
            : `Captura ${String(cap.captureId || "").slice(0, 8)}`;
        const hay = normalizeText(`${name} ${cap.captureId || ""} ${cap.deviceModel || ""} ${cap.solveMode || ""}`);
        let score = 0;
        if (!q) {
          score = 80;
        } else if (normalizeText(name).startsWith(q)) {
          score = 260;
        } else if (hay.includes(q)) {
          score = 190;
        }
        if (score > 0) {
          const fov = Math.max(10, Number(cap.solvedFovHorizontalDeg || 40));
          items.push({
            score,
            kind: "CAPTURE",
            kindLabel: "Captura",
            title: name,
            subtitle: [
              cap.solveMode || null,
              cap.matchedStars != null ? `${cap.matchedStars}★` : null,
              cap.deviceModel || null,
            ]
              .filter(Boolean)
              .join(" • ") || "Captura resolvida",
            ra: cap.solvedRaDeg,
            dec: cap.solvedDecDeg,
            fov,
            capture: cap,
          });
        }
      }

      // 3. Messier / NGC / Deep-sky objects
      for (const obj of objects) {
        const idNorm = normalizeText(obj.id || "");
        const idCompact = idNorm.replace(/\s+/g, "");
        const nameNorm = normalizeText(obj.name || "");
        let score = 0;
        if (!q) {
          score = Math.max(10, 50 - (Number(obj.mag) || 10));
        } else if (idNorm === q || idCompact === qCompact) {
          score = 500;
        } else if (idNorm.startsWith(q) || idCompact.startsWith(qCompact)) {
          score = 350;
        } else if (nameNorm.startsWith(q)) {
          score = 280;
        } else if (idNorm.includes(q) || idCompact.includes(qCompact) || nameNorm.includes(q)) {
          score = 200;
        }
        if (score > 0) {
          items.push({
            score,
            kind: "DSO",
            kindLabel: obj.type || "DSO",
            title: `${obj.id} — ${obj.name}`,
            subtitle: obj.mag != null ? `Catálogo Deep-Sky • Mag ${obj.mag}` : "Catálogo Deep-Sky",
            ra: obj.ra,
            dec: obj.dec,
            fov: 22,
          });
        }
      }

      // 4. Constellations
      for (const con of constellations) {
        if (!Array.isArray(con.center) || con.center.length < 2) continue;
        const abbrNorm = normalizeText(con.abbr || "");
        const nameNorm = normalizeText(con.name || "");
        let score = 0;
        if (!q) {
          score = 20;
        } else if (abbrNorm === q || nameNorm === q) {
          score = 420;
        } else if (nameNorm.startsWith(q) || abbrNorm.startsWith(q)) {
          score = 300;
        } else if (nameNorm.includes(q) || abbrNorm.includes(q)) {
          score = 180;
        }
        if (score > 0) {
          items.push({
            score,
            kind: "CONST",
            kindLabel: con.abbr || "Constelação",
            title: con.name || con.abbr,
            subtitle: "Constelação",
            ra: con.center[0],
            dec: con.center[1],
            fov: 65,
          });
        }
      }

      items.sort((a, b) => b.score - a.score || a.title.localeCompare(b.title));
      return items.slice(0, 18);
    }

    _updateResults() {
      const query = this.input ? this.input.value : "";
      this.results = this._buildSearchCandidates(query);
      if (this.activeIndex >= this.results.length) {
        this.activeIndex = 0;
      }
      this._renderResults();
    }

    _renderResults() {
      if (!this.resultsEl) return;
      if (!this.results.length) {
        this.resultsEl.innerHTML =
          '<div class="sky-search-empty">Nenhum objeto, constelação, captura ou coordenada J2000 encontrada.</div>';
        return;
      }

      this.resultsEl.innerHTML = "";
      this.results.forEach((item, idx) => {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = "sky-search-item" + (idx === this.activeIndex ? " active" : "");
        btn.setAttribute("role", "option");
        btn.setAttribute("aria-selected", idx === this.activeIndex ? "true" : "false");

        const coordsStr = `${this.formatRaHms(item.ra)} • ${this.formatDecDms(item.dec)}`;
        btn.innerHTML = `
          <div class="sky-search-item-main">
            <span class="sky-search-kind">${escapeHtml(item.kindLabel)}</span>
            <div class="sky-search-title-wrap">
              <span class="sky-search-title">${escapeHtml(item.title)}</span>
              <span class="sky-search-sub">${escapeHtml(item.subtitle)}</span>
            </div>
          </div>
          <span class="sky-search-coords">${escapeHtml(coordsStr)}</span>
        `;

        btn.addEventListener("mouseenter", () => {
          this.activeIndex = idx;
          const prev = this.resultsEl.querySelector(".sky-search-item.active");
          if (prev && prev !== btn) prev.classList.remove("active");
          btn.classList.add("active");
        });
        btn.addEventListener("click", () => this._selectResult(item));
        this.resultsEl.appendChild(btn);
      });

      const activeEl = this.resultsEl.querySelector(".sky-search-item.active");
      if (activeEl && activeEl.scrollIntoView) {
        activeEl.scrollIntoView({ block: "nearest" });
      }
    }

    _selectResult(item) {
      this.close();
      if (this.onSelectTarget) {
        this.onSelectTarget(item);
      }
    }
  }

  window.SkySearchController = SkySearchController;
})();
