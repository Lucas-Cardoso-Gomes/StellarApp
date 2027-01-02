(() => {
  const PROCESSING_STATUSES = new Set([
    "PENDING",
    "SOLVING_WCS",
    "BLENDING_MOSAIC",
    "GENERATING_TILES",
  ]);

  const DEG_TO_RAD = Math.PI / 180.0;

  function escapeHtml(str) {
    return String(str ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#39;");
  }

  function normalizeText(str) {
    return String(str ?? "")
      .toLowerCase()
      .normalize("NFD")
      .replace(/[\u0300-\u036f]/g, "");
  }

  function formatRaHms(raDeg) {
    const val = Number(raDeg);
    if (!Number.isFinite(val)) return "--";
    const totalHours = (((val % 360) + 360) % 360) / 15.0;
    const h = Math.floor(totalHours);
    const mFloat = (totalHours - h) * 60.0;
    const m = Math.floor(mFloat);
    const s = (mFloat - m) * 60.0;
    return `${String(h).padStart(2, "0")}h ${String(m).padStart(2, "0")}m ${s.toFixed(1).padStart(4, "0")}s`;
  }

  function formatDecDms(decDeg) {
    const val = Number(decDeg);
    if (!Number.isFinite(val)) return "--";
    const sign = val >= 0 ? "+" : "-";
    const abs = Math.abs(val);
    const d = Math.floor(abs);
    const mFloat = (abs - d) * 60.0;
    const m = Math.floor(mFloat);
    const s = Math.floor((mFloat - m) * 60.0);
    return `${sign}${String(d).padStart(2, "0")}° ${String(m).padStart(2, "0")}' ${String(s).padStart(2, "0")}"`;
  }

  function formatDuration(sec) {
    const val = Number(sec);
    if (!Number.isFinite(val) || val <= 0) return "0s";
    if (val < 1) {
      if (val < 0.01) return `${(val * 1000).toFixed(1).replace(/\.0$/, "")}ms`;
      return `${val.toFixed(2).replace(/\.?0+$/, "")}s`;
    }
    if (val < 60) {
      const rounded = Math.round(val);
      return Math.abs(val - rounded) < 0.05 ? `${rounded}s` : `${val.toFixed(1)}s`;
    }
    const s = Math.round(val);
    const hrs = Math.floor(s / 3600);
    const mins = Math.floor((s % 3600) / 60);
    const remSec = s % 60;
    if (hrs > 0) return mins > 0 ? `${hrs}h ${mins}m` : `${hrs}h`;
    return remSec > 0 ? `${mins}m ${remSec}s` : `${mins}m`;
  }

  function formatBytes(bytes) {
    const val = Number(bytes);
    if (!Number.isFinite(val) || val <= 0) return "--";
    if (val < 1024) return `${Math.round(val)} B`;
    if (val < 1024 * 1024) return `${(val / 1024).toFixed(0)} KB`;
    if (val < 1024 * 1024 * 1024) return `${(val / (1024 * 1024)).toFixed(1)} MB`;
    return `${(val / (1024 * 1024 * 1024)).toFixed(2)} GB`;
  }

  function parseDateValue(raw) {
    if (!raw || typeof raw !== "string") return null;
    const s = raw.trim();
    if (!s) return null;
    // Date-only "YYYY-MM-DD"
    if (/^\d{4}-\d{2}-\d{2}$/.test(s)) {
      const [y, m, d] = s.split("-").map(Number);
      return { date: new Date(y, m - 1, d), dateOnly: true };
    }
    // EXIF / local timestamp "YYYY-MM-DD HH:MM:SS"
    const mLocal = s.match(/^(\d{4})-(\d{2})-(\d{2})[ T](\d{2}):(\d{2})(?::(\d{2}))?$/);
    if (mLocal) {
      return {
        date: new Date(
          Number(mLocal[1]),
          Number(mLocal[2]) - 1,
          Number(mLocal[3]),
          Number(mLocal[4]),
          Number(mLocal[5]),
          Number(mLocal[6] || 0)
        ),
        dateOnly: false,
      };
    }
    const dt = new Date(s);
    if (Number.isNaN(dt.getTime())) return null;
    return { date: dt, dateOnly: false };
  }

  function formatDateTimeText(raw) {
    const parsed = parseDateValue(raw);
    if (!parsed) return "--";
    if (parsed.dateOnly) {
      return parsed.date.toLocaleDateString("pt-BR", {
        day: "2-digit",
        month: "2-digit",
        year: "numeric",
      });
    }
    return parsed.date.toLocaleString("pt-BR", {
      day: "2-digit",
      month: "2-digit",
      year: "numeric",
      hour: "2-digit",
      minute: "2-digit",
    });
  }

  function getDateTimestampMs(raw) {
    const parsed = parseDateValue(raw);
    return parsed ? parsed.date.getTime() : 0;
  }

  function getDateSourceLabel(source) {
    const s = String(source || "").toUpperCase();
    if (s === "TELEMETRY") return "TELEMETRY";
    if (s === "EXIF") return "EXIF";
    if (s === "FILENAME") return "ARQUIVO";
    if (s === "IMPORT") return "IMPORT";
    return s || "IMPORT";
  }

  function getDisplayName(cap) {
    if (cap?.imageFileName && !/^input\./i.test(cap.imageFileName)) {
      return cap.imageFileName;
    }
    return `Captura ${String(cap?.captureId || "").slice(0, 8)}`;
  }

  function getSolveKind(cap) {
    const mode = String(cap?.solveMode || "").toUpperCase();
    if (cap?.isBlindSolve === true || mode === "BLIND") return "BLIND";
    if (mode === "GUIDED") return "GUIDED";
    return "";
  }

  function getThumbnailUrl(cap) {
    const id = encodeURIComponent(cap?.captureId || "");
    const file = encodeURIComponent(cap?.previewFileName || "preview_stretched.jpg");
    return `/captures/${id}/${file}`;
  }

  function getHemisphere(decDeg) {
    const val = Number(decDeg);
    if (!Number.isFinite(val)) return "";
    if (val > 1) return "Norte";
    if (val < -1) return "Sul";
    return "Equatorial";
  }

  function formatProjectionLabel(cap) {
    const proj = cap?.wcsProjection ? String(cap.wcsProjection).toUpperCase() : "";
    const sip = Number(cap?.sipOrder || 0);
    if (proj === "TAN-SIP" && sip > 0) return `TAN-SIP ${sip}ª ordem`;
    if (proj) return proj;
    if (cap?.status === "COMPLETED") return sip > 0 ? `TAN-SIP ${sip}ª ordem` : "TAN";
    return "--";
  }

  function formatCdValue(val) {
    const n = Number(val);
    if (!Number.isFinite(n)) return "--";
    return n.toExponential(4);
  }

  // --- Gnomonic Projection & Celestial Field Cross-Matching ---
  function projectGnomonic(raDeg, decDeg, cRaDeg, cDecDeg) {
    const r0 = cRaDeg * DEG_TO_RAD;
    const d0 = cDecDeg * DEG_TO_RAD;
    const r = raDeg * DEG_TO_RAD;
    const d = decDeg * DEG_TO_RAD;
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

  function pointInPolygon2D(px, py, poly) {
    let inside = false;
    const n = poly.length;
    for (let i = 0, j = n - 1; i < n; j = i++) {
      const xi = poly[i].x;
      const yi = poly[i].y;
      const xj = poly[j].x;
      const yj = poly[j].y;
      if (yi > py !== yj > py && px < ((xj - xi) * (py - yi)) / (yj - yi + 1e-12) + xi) {
        inside = !inside;
      }
    }
    return inside;
  }

  function orient2D(ax, ay, bx, by, cx, cy) {
    return (bx - ax) * (cy - ay) - (by - ay) * (cx - ax);
  }

  function onSegment2D(ax, ay, bx, by, px, py) {
    return (
      px >= Math.min(ax, bx) - 1e-12 &&
      px <= Math.max(ax, bx) + 1e-12 &&
      py >= Math.min(ay, by) - 1e-12 &&
      py <= Math.max(ay, by) + 1e-12
    );
  }

  function segmentsIntersect2D(a, b, c, d) {
    const o1 = orient2D(a.x, a.y, b.x, b.y, c.x, c.y);
    const o2 = orient2D(a.x, a.y, b.x, b.y, d.x, d.y);
    const o3 = orient2D(c.x, c.y, d.x, d.y, a.x, a.y);
    const o4 = orient2D(c.x, c.y, d.x, d.y, b.x, b.y);

    if (((o1 > 0 && o2 < 0) || (o1 < 0 && o2 > 0)) && ((o3 > 0 && o4 < 0) || (o3 < 0 && o4 > 0))) {
      return true;
    }
    if (Math.abs(o1) <= 1e-12 && onSegment2D(a.x, a.y, b.x, b.y, c.x, c.y)) return true;
    if (Math.abs(o2) <= 1e-12 && onSegment2D(a.x, a.y, b.x, b.y, d.x, d.y)) return true;
    if (Math.abs(o3) <= 1e-12 && onSegment2D(c.x, c.y, d.x, d.y, a.x, a.y)) return true;
    if (Math.abs(o4) <= 1e-12 && onSegment2D(c.x, c.y, d.x, d.y, b.x, b.y)) return true;
    return false;
  }

  function segmentIntersectsPoly2D(a, b, poly) {
    if (pointInPolygon2D(a.x, a.y, poly) || pointInPolygon2D(b.x, b.y, poly)) {
      return true;
    }
    for (let i = 0, j = poly.length - 1; i < poly.length; j = i++) {
      if (segmentsIntersect2D(a, b, poly[j], poly[i])) return true;
    }
    return false;
  }

  function computeRaDecBoundingBox(rawPoly, centerRaDeg) {
    if (!Array.isArray(rawPoly) || rawPoly.length === 0) return null;
    let minRaOffset = Infinity;
    let maxRaOffset = -Infinity;
    let minDec = Infinity;
    let maxDec = -Infinity;
    const refRa = Number.isFinite(centerRaDeg) ? centerRaDeg : Number(rawPoly[0][0]) || 0;

    for (const pt of rawPoly) {
      if (!Array.isArray(pt) || pt.length < 2) continue;
      const ra = Number(pt[0]);
      const dec = Number(pt[1]);
      if (!Number.isFinite(ra) || !Number.isFinite(dec)) continue;
      // Unwrap RA around refRa in [-180, 180]
      let delta = (((ra - refRa) % 360) + 540) % 360 - 180;
      if (delta < minRaOffset) minRaOffset = delta;
      if (delta > maxRaOffset) maxRaOffset = delta;
      if (dec < minDec) minDec = dec;
      if (dec > maxDec) maxDec = dec;
    }

    if (!Number.isFinite(minRaOffset) || !Number.isFinite(minDec)) return null;
    const normRa = (r) => ((r % 360) + 360) % 360;
    return {
      raMin: normRa(refRa + minRaOffset),
      raMax: normRa(refRa + maxRaOffset),
      decMin: minDec,
      decMax: maxDec,
    };
  }

  class CapturesPageController {
    constructor(options = {}) {
      this.containerEl = options.containerEl || null;
      this.onViewOnMap = typeof options.onViewOnMap === "function" ? options.onViewOnMap : () => {};
      this.onOpenLightbox = typeof options.onOpenLightbox === "function" ? options.onOpenLightbox : () => {};
      this.onOpenLayerConfig = typeof options.onOpenLayerConfig === "function" ? options.onOpenLayerConfig : () => {};
      this.onOpenDuplicates = typeof options.onOpenDuplicates === "function" ? options.onOpenDuplicates : () => {};
      this.onOpenOverlapsComparator = typeof options.onOpenOverlapsComparator === "function" ? options.onOpenOverlapsComparator : () => {};
      this.onOpenUploadModal = typeof options.onOpenUploadModal === "function" ? options.onOpenUploadModal : () => {};
      this.onOpenBatchModal = typeof options.onOpenBatchModal === "function" ? options.onOpenBatchModal : () => {};
      this.onDeleteCapture = typeof options.onDeleteCapture === "function" ? options.onDeleteCapture : async () => {};
      this.onBatchDeleteCaptures = typeof options.onBatchDeleteCaptures === "function" ? options.onBatchDeleteCaptures : async () => false;
      this.onRetryFailed = typeof options.onRetryFailed === "function" ? options.onRetryFailed : async () => {};
      this.onRefreshRequested = typeof options.onRefreshRequested === "function" ? options.onRefreshRequested : async () => {};

      this.captures = [];
      this.stats = null;
      this.catalog = { constellations: [], objects: [] };
      this.isAdmin = false;
      this.selectedCaptureId = null;
      this.deletingCaptureIds = new Set();
      this.pendingOverlapsCount = 0;
      this.duplicateRemovableCount = 0;
      this.isActive = false;

      this.searchQuery = "";
      this.solveFilter = "ALL";   // ALL | GUIDED | BLIND
      this.statusFilter = "ALL";  // ALL | COMPLETED | PROCESSING | FAILED | HIDDEN
      this.sortBy = "captured";   // captured | recent | exposure | rms | stars | mp | area | scale | ra | layer
      this.viewMode = "grid";     // grid | list | table

      this.confirmDeleteTimers = new Map();
      this.bulkSelectedIds = new Set();
      this.bulkConfirmTimer = null;
      this.isBulkDeleting = false;
      this.expandedWcsIds = new Set();
      this._fieldMatchCache = new Map();
      this._nodeCache = new Map();
      this._lastRenderedViewMode = null;
      this._dirty = true;
      this.pageSize = 36;
      this.currentPage = 1;
      this.showAll = false;
      this.isRefreshing = false;
      this.isRetrying = false;
      this._mounted = false;
      this._lastAdminSortState = null;
      this._refs = {};

      if (this.containerEl) {
        this._mountSkeleton();
      }
    }

    setActive(isActive) {
      const next = Boolean(isActive);
      this.isActive = next;
      if (this.isActive && this._mounted && this._dirty) {
        this._dirty = false;
        this._renderAll();
      }
    }

    update(payload = {}) {
      if (Array.isArray(payload.captures)) {
        this.captures = payload.captures;
      } else if (payload.captures === null) {
        this.captures = [];
      }
      if ("stats" in payload) {
        this.stats = payload.stats || null;
      }
      if ("catalog" in payload && payload.catalog) {
        this.catalog = {
          constellations: Array.isArray(payload.catalog.constellations) ? payload.catalog.constellations : [],
          objects: Array.isArray(payload.catalog.objects) ? payload.catalog.objects : [],
        };
      }
      if ("isAdmin" in payload) {
        this.isAdmin = Boolean(payload.isAdmin);
      }
      if ("selectedCaptureId" in payload) {
        this.selectedCaptureId = payload.selectedCaptureId || null;
      }
      if (payload.deletingCaptureIds instanceof Set) {
        this.deletingCaptureIds = payload.deletingCaptureIds;
      } else if (Array.isArray(payload.deletingCaptureIds)) {
        this.deletingCaptureIds = new Set(payload.deletingCaptureIds);
      }
      if ("pendingOverlapsCount" in payload) {
        this.pendingOverlapsCount = Number(payload.pendingOverlapsCount || 0);
      }
      if ("duplicateRemovableCount" in payload) {
        this.duplicateRemovableCount = Number(payload.duplicateRemovableCount || 0);
      }

      if (!this.isAdmin) {
        this.statusFilter = "ALL";
        if (this.sortBy === "layer") {
          this.sortBy = "captured";
        }
        this._clearAllDeleteConfirmations();
        this.bulkSelectedIds.clear();
        this._clearBulkConfirm();
      } else {
        const liveIds = new Set(this.captures.map((c) => c.captureId));
        for (const id of Array.from(this.bulkSelectedIds)) {
          if (!liveIds.has(id)) this.bulkSelectedIds.delete(id);
        }
      }

      if (!this.containerEl) return;
      if (!this._mounted) this._mountSkeleton();

      this._dirty = true;
      if (!this.isActive) return;

      const prevScrollTop = this.containerEl.scrollTop;
      this._dirty = false;
      this._renderAll();
      if (this.containerEl.scrollTop !== prevScrollTop) {
        this.containerEl.scrollTop = prevScrollTop;
      }
    }

    _clearAllDeleteConfirmations() {
      for (const timerId of this.confirmDeleteTimers.values()) {
        clearTimeout(timerId);
      }
      this.confirmDeleteTimers.clear();
    }

    _clearDeleteConfirmation(captureId) {
      const timerId = this.confirmDeleteTimers.get(captureId);
      if (timerId != null) {
        clearTimeout(timerId);
        this.confirmDeleteTimers.delete(captureId);
      }
    }

    _clearBulkConfirm() {
      if (this.bulkConfirmTimer != null) {
        clearTimeout(this.bulkConfirmTimer);
        this.bulkConfirmTimer = null;
      }
    }

    _renderBulkBar(pageItems) {
      const bar = this._refs.bulkBar;
      if (!bar) return;
      if (!this.isAdmin || this.captures.length === 0) {
        bar.classList.add("hidden");
        bar.innerHTML = "";
        return;
      }

      const selCount = this.bulkSelectedIds.size;
      if (selCount === 0) {
        bar.classList.add("hidden");
        bar.innerHTML = "";
        return;
      }

      bar.classList.remove("hidden");
      bar.innerHTML = "";

      const info = document.createElement("span");
      info.className = "cp-bulk-info";
      info.textContent = `${selCount} captura(s) selecionada(s)`;
      bar.appendChild(info);

      const pageBtn = document.createElement("button");
      pageBtn.type = "button";
      pageBtn.className = "cp-btn cp-btn-sm";
      pageBtn.disabled = this.isBulkDeleting;
      pageBtn.textContent = `Selecionar página (${pageItems.length})`;
      pageBtn.addEventListener("click", () => {
        for (const c of pageItems) this.bulkSelectedIds.add(c.captureId);
        this._clearBulkConfirm();
        this._renderResultsOnly();
      });
      bar.appendChild(pageBtn);

      const clearBtn = document.createElement("button");
      clearBtn.type = "button";
      clearBtn.className = "cp-btn cp-btn-sm";
      clearBtn.disabled = this.isBulkDeleting;
      clearBtn.textContent = "Limpar seleção";
      clearBtn.addEventListener("click", () => {
        this.bulkSelectedIds.clear();
        this._clearBulkConfirm();
        this._renderResultsOnly();
      });
      bar.appendChild(clearBtn);

      const delBtn = document.createElement("button");
      delBtn.type = "button";
      delBtn.className = "cp-btn cp-btn-sm cp-btn-danger cp-bulk-del-btn" + (this.bulkConfirmTimer != null ? " is-confirming" : "");
      delBtn.disabled = this.isBulkDeleting;
      delBtn.textContent = this.isBulkDeleting
        ? "Excluindo lote..."
        : this.bulkConfirmTimer != null
          ? `Confirmar exclusão de ${selCount}?`
          : `🗑 Excluir selecionadas (${selCount})`;
      delBtn.addEventListener("click", async () => {
        if (this.isBulkDeleting) return;
        if (this.bulkConfirmTimer == null) {
          this.bulkConfirmTimer = window.setTimeout(() => {
            this.bulkConfirmTimer = null;
            this._renderBulkBar(pageItems);
          }, 4500);
          this._renderBulkBar(pageItems);
          return;
        }
        const ids = Array.from(this.bulkSelectedIds);
        this._clearBulkConfirm();
        this.isBulkDeleting = true;
        this._renderBulkBar(pageItems);
        try {
          const ok = await this.onBatchDeleteCaptures(ids);
          if (ok) {
            for (const id of ids) this.bulkSelectedIds.delete(id);
          }
        } finally {
          this.isBulkDeleting = false;
          this._renderResultsOnly();
        }
      });
      bar.appendChild(delBtn);
    }

    _getFieldMatches(cap) {
      const objList = this.catalog?.objects || [];
      const conList = this.catalog?.constellations || [];
      const fpRaw = cap?.footprintJson || "";
      const key = `${cap?.captureId || ""}|${fpRaw.length}|${cap?.solvedRaDeg ?? ""}|${cap?.solvedDecDeg ?? ""}|${objList.length}|${conList.length}`;
      const cached = this._fieldMatchCache.get(key);
      if (cached) return cached;

      const emptyResult = { constellationsInField: [], objectsInField: [], bbox: null };
      if (!fpRaw || cap?.solvedRaDeg == null || cap?.solvedDecDeg == null) {
        this._fieldMatchCache.set(key, emptyResult);
        return emptyResult;
      }

      let rawPoly = null;
      try {
        rawPoly = JSON.parse(fpRaw);
      } catch {
        rawPoly = null;
      }
      if (!Array.isArray(rawPoly) || rawPoly.length < 3) {
        this._fieldMatchCache.set(key, emptyResult);
        return emptyResult;
      }

      const cRa = Number(cap.solvedRaDeg);
      const cDec = Number(cap.solvedDecDeg);
      const bbox = computeRaDecBoundingBox(rawPoly, cRa);

      const polyXY = [];
      let minX = Infinity;
      let maxX = -Infinity;
      let minY = Infinity;
      let maxY = -Infinity;

      for (const pt of rawPoly) {
        if (!Array.isArray(pt) || pt.length < 2) continue;
        const proj = projectGnomonic(Number(pt[0]), Number(pt[1]), cRa, cDec);
        if (!proj) {
          this._fieldMatchCache.set(key, { constellationsInField: [], objectsInField: [], bbox });
          return { constellationsInField: [], objectsInField: [], bbox };
        }
        polyXY.push(proj);
        if (proj.x < minX) minX = proj.x;
        if (proj.x > maxX) maxX = proj.x;
        if (proj.y < minY) minY = proj.y;
        if (proj.y > maxY) maxY = proj.y;
      }

      if (polyXY.length < 3) {
        this._fieldMatchCache.set(key, { constellationsInField: [], objectsInField: [], bbox });
        return { constellationsInField: [], objectsInField: [], bbox };
      }

      // 1. Deep-Sky Objects inside footprint
      const objectsInField = [];
      for (const obj of objList) {
        if (obj == null || obj.ra == null || obj.dec == null) continue;
        const p = projectGnomonic(Number(obj.ra), Number(obj.dec), cRa, cDec);
        if (!p) continue;
        if (p.x < minX || p.x > maxX || p.y < minY || p.y > maxY) continue;
        if (pointInPolygon2D(p.x, p.y, polyXY)) {
          objectsInField.push({
            id: obj.id || "",
            name: obj.name || "",
            type: obj.type || "DSO",
            mag: obj.mag != null ? Number(obj.mag) : null,
          });
        }
      }
      objectsInField.sort((a, b) => {
        const am = Number.isFinite(a.mag) ? a.mag : 99;
        const bm = Number.isFinite(b.mag) ? b.mag : 99;
        if (am !== bm) return am - bm;
        return String(a.id).localeCompare(String(b.id));
      });

      // 2. Constellations intersecting footprint (lines or center)
      const constellationsSet = new Set();
      for (const con of conList) {
        if (!con) continue;
        const label = con.name || con.abbr;
        if (!label) continue;
        let hit = false;

        if (Array.isArray(con.center) && con.center.length >= 2) {
          const pc = projectGnomonic(Number(con.center[0]), Number(con.center[1]), cRa, cDec);
          if (pc && pc.x >= minX && pc.x <= maxX && pc.y >= minY && pc.y <= maxY) {
            if (pointInPolygon2D(pc.x, pc.y, polyXY)) hit = true;
          }
        }

        if (!hit && Array.isArray(con.lines)) {
          for (const seg of con.lines) {
            if (!Array.isArray(seg) || seg.length < 4) continue;
            const p1 = projectGnomonic(Number(seg[0]), Number(seg[1]), cRa, cDec);
            const p2 = projectGnomonic(Number(seg[2]), Number(seg[3]), cRa, cDec);
            if (!p1 || !p2) continue;
            if (Math.max(p1.x, p2.x) < minX || Math.min(p1.x, p2.x) > maxX) continue;
            if (Math.max(p1.y, p2.y) < minY || Math.min(p1.y, p2.y) > maxY) continue;
            if (segmentIntersectsPoly2D(p1, p2, polyXY)) {
              hit = true;
              break;
            }
          }
        }

        if (hit) constellationsSet.add(label);
      }

      const result = {
        constellationsInField: Array.from(constellationsSet).sort((a, b) => a.localeCompare(b)),
        objectsInField,
        bbox,
      };
      this._fieldMatchCache.set(key, result);
      return result;
    }

    _mountSkeleton() {
      if (!this.containerEl || this._mounted) return;
      this.containerEl.innerHTML = `
        <div class="cp-shell">
          <header class="cp-header">
            <div class="cp-header-text">
              <div class="cp-title-row">
                <h2 class="cp-title">Capturas &amp; Astrometria</h2>
                <span class="cp-role-pill" data-ref="rolePill"></span>
              </div>
              <p class="cp-subtitle" data-ref="subtitle"></p>
            </div>
            <div class="cp-header-actions" data-ref="headerActions"></div>
          </header>

          <section class="cp-kpi-strip" data-ref="kpiStrip" aria-label="Resumo do observatório"></section>

          <section class="cp-toolbar" aria-label="Filtros, busca e ordenação">
            <div class="cp-search-wrap">
              <span class="cp-search-icon" aria-hidden="true">🔍</span>
              <input type="search" class="cp-search-input" data-ref="searchInput"
                placeholder="Buscar arquivo, constelação, Messier/NGC, câmera, óptica, RA/Dec..."
                aria-label="Buscar capturas" />
              <button type="button" class="cp-search-clear hidden" data-ref="searchClear" title="Limpar busca">✕</button>
            </div>

            <div class="cp-filter-groups">
              <div class="cp-pill-group" data-ref="solveFilterGroup" role="group" aria-label="Modo de resolução"></div>
              <div class="cp-pill-group hidden" data-ref="statusFilterGroup" role="group" aria-label="Status da captura"></div>
            </div>

            <div class="cp-toolbar-right">
              <label class="cp-sort-label">
                <span>Ordenar</span>
                <select class="cp-sort-select" data-ref="sortSelect" aria-label="Ordenar capturas"></select>
              </label>
              <div class="cp-view-toggle" data-ref="viewToggle" role="group" aria-label="Modo de exibição">
                <button type="button" class="cp-view-btn active" data-view="grid" title="Grade Completa">
                  <span aria-hidden="true">⊞</span> Grade Completa
                </button>
                <button type="button" class="cp-view-btn" data-view="list" title="Lista Detalhada">
                  <span aria-hidden="true">▤</span> Lista Detalhada
                </button>
                <button type="button" class="cp-view-btn" data-view="table" title="Tabela Científica">
                  <span aria-hidden="true">☰</span> Tabela Científica
                </button>
              </div>
            </div>
          </section>

          <div class="cp-results-meta" data-ref="resultsMeta"></div>

          <div class="cp-bulk-bar hidden" data-ref="bulkBar" role="region" aria-label="Ações em lote"></div>

          <section class="cp-content" data-ref="content"></section>
        </div>
      `;

      const q = (ref) => this.containerEl.querySelector(`[data-ref="${ref}"]`);
      this._refs = {
        rolePill: q("rolePill"),
        subtitle: q("subtitle"),
        headerActions: q("headerActions"),
        kpiStrip: q("kpiStrip"),
        searchInput: q("searchInput"),
        searchClear: q("searchClear"),
        solveFilterGroup: q("solveFilterGroup"),
        statusFilterGroup: q("statusFilterGroup"),
        sortSelect: q("sortSelect"),
        viewToggle: q("viewToggle"),
        resultsMeta: q("resultsMeta"),
        bulkBar: q("bulkBar"),
        content: q("content"),
      };

      this._refs.searchInput.addEventListener("input", (evt) => {
        this.searchQuery = evt.target.value || "";
        this.currentPage = 1;
        this._syncSearchClearButton();
        this._renderResultsOnly();
      });

      this._refs.searchClear.addEventListener("click", () => {
        this._applySearchFilter("");
        this._refs.searchInput.focus();
      });

      this._refs.sortSelect.addEventListener("change", (evt) => {
        this.sortBy = evt.target.value || "captured";
        this.currentPage = 1;
        this._renderResultsOnly();
      });

      this._refs.viewToggle.querySelectorAll(".cp-view-btn").forEach((btn) => {
        btn.addEventListener("click", () => {
          const nextView = ["grid", "list", "table"].includes(btn.dataset.view)
            ? btn.dataset.view
            : "grid";
          if (this.viewMode === nextView) return;
          this.viewMode = nextView;
          this._syncViewToggleButtons();
          this._renderResultsOnly();
        });
      });

      this._mounted = true;
    }

    _applySearchFilter(text) {
      this.searchQuery = text || "";
      this.currentPage = 1;
      if (this._refs.searchInput) {
        this._refs.searchInput.value = this.searchQuery;
      }
      this._syncSearchClearButton();
      this._renderResultsOnly();
    }

    _syncSearchClearButton() {
      if (!this._refs.searchClear) return;
      this._refs.searchClear.classList.toggle("hidden", !this.searchQuery);
    }

    _syncViewToggleButtons() {
      if (!this._refs.viewToggle) return;
      this._refs.viewToggle.querySelectorAll(".cp-view-btn").forEach((btn) => {
        btn.classList.toggle("active", btn.dataset.view === this.viewMode);
      });
    }

    _getRoleScopedCaptures() {
      if (this.isAdmin) {
        return this.captures.slice();
      }
      return this.captures.filter(
        (cap) => cap && cap.status === "COMPLETED" && cap.isVisible !== false
      );
    }

    _renderAll() {
      if (!this._mounted) return;
      this._renderHeader();
      this._renderKpis();
      this._renderToolbarState();
      this._renderResultsOnly();
    }

    _renderHeader() {
      const { rolePill, subtitle, headerActions } = this._refs;
      if (this.isAdmin) {
        rolePill.textContent = "Admin";
        rolePill.classList.add("is-admin");
        subtitle.textContent =
          "Gerencie capturas enviadas, acompanhe o processamento astrométrico completo, óptica EXIF/WCS e camadas do mosaico.";
      } else {
        rolePill.textContent = "Galeria Pública";
        rolePill.classList.remove("is-admin");
        subtitle.textContent =
          "Catálogo público das capturas integradas ao mosaico celeste com metadados ópticos, WCS J2000 e objetos no campo.";
      }

      headerActions.innerHTML = "";

      if (this.isAdmin) {
        const uploadBtn = document.createElement("button");
        uploadBtn.type = "button";
        uploadBtn.className = "cp-btn";
        uploadBtn.textContent = "+ Upload Manual";
        uploadBtn.addEventListener("click", () => this.onOpenUploadModal());
        headerActions.appendChild(uploadBtn);

        const batchBtn = document.createElement("button");
        batchBtn.type = "button";
        batchBtn.className = "cp-btn cp-btn-primary";
        batchBtn.textContent = "+ Importar em Lote";
        batchBtn.addEventListener("click", () => this.onOpenBatchModal());
        headerActions.appendChild(batchBtn);

        const layersBtn = document.createElement("button");
        layersBtn.type = "button";
        layersBtn.className = "cp-btn";
        layersBtn.innerHTML =
          `⚙ Camadas &amp; Sobreposições` +
          (this.pendingOverlapsCount > 0
            ? ` <span class="cp-pill-badge">${escapeHtml(this.pendingOverlapsCount)}</span>`
            : "");
        layersBtn.addEventListener("click", () => this.onOpenLayerConfig(null));
        headerActions.appendChild(layersBtn);

        const dupBtn = document.createElement("button");
        dupBtn.type = "button";
        dupBtn.className = "cp-btn";
        dupBtn.innerHTML =
          `⧉ Comparar Duplicadas` +
          (this.duplicateRemovableCount > 0
            ? ` <span class="cp-pill-badge">${escapeHtml(this.duplicateRemovableCount)}</span>`
            : "");
        dupBtn.addEventListener("click", () => this.onOpenDuplicates());
        headerActions.appendChild(dupBtn);

        const failedCount = Number(this.stats?.failedCaptures ?? 0);
        if (failedCount > 0) {
          const retryBtn = document.createElement("button");
          retryBtn.type = "button";
          retryBtn.className = "cp-btn cp-btn-warn";
          retryBtn.disabled = this.isRetrying;
          retryBtn.textContent = this.isRetrying
            ? "Re-resolvendo..."
            : `Re-resolver Falhas (${failedCount})`;
          retryBtn.addEventListener("click", async () => {
            if (this.isRetrying) return;
            this.isRetrying = true;
            this._renderHeader();
            try {
              await this.onRetryFailed();
            } finally {
              this.isRetrying = false;
              this._renderHeader();
            }
          });
          headerActions.appendChild(retryBtn);
        }
      }

      const cmpOverlapsBtn = document.createElement("button");
      cmpOverlapsBtn.type = "button";
      cmpOverlapsBtn.className = "cp-btn";
      cmpOverlapsBtn.title = "Comparar qualquer par sobreposto (Cortina / Blink / Transientes)";
      cmpOverlapsBtn.textContent = "⇄ Comparar Sobreposições";
      cmpOverlapsBtn.addEventListener("click", () => this.onOpenOverlapsComparator());
      headerActions.appendChild(cmpOverlapsBtn);

      const csvLink = document.createElement("a");
      csvLink.className = "cp-btn";
      csvLink.href = "/api/export/captures.csv";
      csvLink.download = "capturas.csv";
      csvLink.title = "Exportar tabela de capturas em CSV";
      csvLink.textContent = "⬇ CSV";
      headerActions.appendChild(csvLink);

      const jsonLink = document.createElement("a");
      jsonLink.className = "cp-btn";
      jsonLink.href = "/api/export/captures.json";
      jsonLink.download = "capturas.json";
      jsonLink.title = "Exportar capturas em JSON";
      jsonLink.textContent = "⬇ JSON";
      headerActions.appendChild(jsonLink);

      const kmlLink = document.createElement("a");
      kmlLink.className = "cp-btn";
      kmlLink.href = "/api/export/footprints.kml";
      kmlLink.download = "footprints.kml";
      kmlLink.title = "Exportar footprints em KML";
      kmlLink.textContent = "⬇ KML";
      headerActions.appendChild(kmlLink);

      const refreshBtn = document.createElement("button");
      refreshBtn.type = "button";
      refreshBtn.className = "cp-btn";
      refreshBtn.disabled = this.isRefreshing;
      refreshBtn.innerHTML = this.isRefreshing
        ? `<span class="cp-spin" aria-hidden="true">↻</span> Atualizando...`
        : `↻ Atualizar`;
      refreshBtn.addEventListener("click", async () => {
        if (this.isRefreshing) return;
        this.isRefreshing = true;
        this._renderHeader();
        try {
          await this.onRefreshRequested();
        } finally {
          this.isRefreshing = false;
          this._renderHeader();
        }
      });
      headerActions.appendChild(refreshBtn);
    }

    _renderKpis() {
      const scoped = this._getRoleScopedCaptures();
      const solvedVisible = scoped.filter((c) => c.status === "COMPLETED");

      // KPI 1: Fotos & Volume
      const completedCount =
        this.stats?.completedCaptures != null
          ? Number(this.stats.completedCaptures)
          : solvedVisible.length;

      let totalMp = 0;
      let totalBytes = 0;
      for (const c of scoped) {
        const mp =
          c.megapixels != null
            ? Number(c.megapixels)
            : c.imageWidth && c.imageHeight
              ? (Number(c.imageWidth) * Number(c.imageHeight)) / 1_000_000.0
              : 0;
        if (Number.isFinite(mp) && mp > 0) totalMp += mp;
        const bytes = Number(c.fileSizeBytes);
        if (Number.isFinite(bytes) && bytes > 0) totalBytes += bytes;
      }
      const kpi1Sub = `${totalMp.toFixed(1)} MP • ${formatBytes(totalBytes)} em disco`;

      // KPI 2: Exposição Acumulada
      const totalIntegrationSec =
        this.stats?.totalIntegrationSec != null
          ? Number(this.stats.totalIntegrationSec)
          : solvedVisible.reduce((acc, c) => acc + (Number(c.totalIntegrationSec) || 0), 0);
      const withExpCount =
        this.stats?.withExposureCaptures != null
          ? Number(this.stats.withExposureCaptures)
          : solvedVisible.filter((c) => Number(c.totalIntegrationSec) > 0).length;
      const avgExpSec = withExpCount > 0 ? totalIntegrationSec / withExpCount : 0;
      const missingExp = Number(this.stats?.missingExposureCaptures || 0);
      const kpi2Sub =
        this.isAdmin && missingExp > 0
          ? `<span class="cp-kpi-sub is-warn">Média ${formatDuration(avgExpSec)} • ${withExpCount} com exp. (${missingExp} sem)</span>`
          : `<span class="cp-kpi-sub">Média ${avgExpSec > 0 ? formatDuration(avgExpSec) : "--"}/foto • ${withExpCount} com exp.</span>`;

      // KPI 3: Cobertura Celeste
      const covPct = Number(this.stats?.skyCoveragePct || 0);
      const covDeg = Number(this.stats?.skyCoverageSqDeg || 0);
      const sumFieldSqDeg = solvedVisible.reduce((acc, c) => {
        const area =
          c.skyAreaSqDeg != null
            ? Number(c.skyAreaSqDeg)
            : c.solvedFovHorizontalDeg != null && c.solvedFovVerticalDeg != null
              ? Number(c.solvedFovHorizontalDeg) * Number(c.solvedFovVerticalDeg)
              : 0;
        return acc + (Number.isFinite(area) && area > 0 ? area : 0);
      }, 0);
      const kpi3Sub = `${covDeg.toFixed(1)} deg² únicos • Σ ${sumFieldSqDeg.toFixed(1)} deg²`;

      // KPI 4: Precisão & Escala WCS
      const rmsArcVals = solvedVisible
        .map((c) => Number(c.rmsErrorArcsec))
        .filter((v) => Number.isFinite(v) && v >= 0);
      const rmsPxVals = solvedVisible
        .map((c) => Number(c.rmsErrorPixels))
        .filter((v) => Number.isFinite(v) && v >= 0);
      const scaleVals = solvedVisible
        .map((c) => Number(c.pixelScaleArcsec))
        .filter((v) => Number.isFinite(v) && v > 0);
      const meanRmsArc = rmsArcVals.length
        ? rmsArcVals.reduce((a, b) => a + b, 0) / rmsArcVals.length
        : null;
      const meanRmsPx = rmsPxVals.length
        ? rmsPxVals.reduce((a, b) => a + b, 0) / rmsPxVals.length
        : null;
      const meanScale = scaleVals.length
        ? scaleVals.reduce((a, b) => a + b, 0) / scaleVals.length
        : null;
      const kpi4Val = meanRmsArc != null ? `${meanRmsArc.toFixed(2)}"` : "--";
      const kpi4Sub = `${meanRmsPx != null ? `${meanRmsPx.toFixed(2)} px` : "-- px"} • escala ${meanScale != null ? `${meanScale.toFixed(2)} "/px` : "--"}`;

      // KPI 5: Estrelas & Objetos no Campo
      const totalStars = solvedVisible.reduce(
        (acc, c) => acc + (Number.isFinite(Number(c.matchedStars)) ? Number(c.matchedStars) : 0),
        0
      );
      const uniqueConstellations = new Set();
      const uniqueObjects = new Set();
      for (const c of solvedVisible) {
        const matches = this._getFieldMatches(c);
        for (const conName of matches.constellationsInField) uniqueConstellations.add(conName);
        for (const obj of matches.objectsInField) uniqueObjects.add(obj.id || obj.name);
      }
      const kpi5Sub = `${uniqueConstellations.size} constelações • ${uniqueObjects.size} obj. DSO`;

      // KPI 6: Role-specific
      let kpi6Html = "";
      if (this.isAdmin) {
        const processing = Number(
          this.stats?.processingCaptures ??
            scoped.filter((c) => PROCESSING_STATUSES.has(c.status)).length
        );
        const failed = Number(
          this.stats?.failedCaptures ??
            scoped.filter((c) => c.status === "FAILED").length
        );
        const hiddenCount = scoped.filter((c) => c.isVisible === false).length;
        const overlapsCount = Number(this.pendingOverlapsCount || 0);
        const featherVals = solvedVisible
          .map((c) => Number(c.featherPct))
          .filter((v) => Number.isFinite(v) && v >= 0);
        const avgFeather = featherVals.length
          ? featherVals.reduce((a, b) => a + b, 0) / featherVals.length
          : 8;

        const tone = failed > 0 || overlapsCount > 0 ? "kpi-warn" : "kpi-accent2";
        const val =
          processing > 0
            ? `${processing} em fila`
            : failed > 0
              ? `${failed} ${failed === 1 ? "falha" : "falhas"}`
              : overlapsCount > 0
                ? `${overlapsCount} sobrepos.`
                : "Em dia";
        kpi6Html = `
          <article class="cp-kpi-card ${tone}">
            <span class="cp-kpi-label">Fila, Camadas &amp; Sobreposições</span>
            <strong class="cp-kpi-value">${escapeHtml(val)}</strong>
            <span class="cp-kpi-sub">${processing} fila • ${failed} falhas • ${hiddenCount} ocultas • ${overlapsCount} sobrep. • feather ${avgFeather.toFixed(0)}%</span>
          </article>
        `;
      } else {
        const devices = new Set(
          solvedVisible.map((c) => (c.deviceModel || "").trim()).filter(Boolean)
        );
        const isos = solvedVisible
          .map((c) => Number(c.iso))
          .filter((v) => Number.isFinite(v) && v > 0);
        const fovs = solvedVisible
          .map((c) => Number(c.solvedFovHorizontalDeg))
          .filter((v) => Number.isFinite(v) && v > 0);

        const isoRange = isos.length
          ? Math.min(...isos) === Math.max(...isos)
            ? `ISO ${Math.min(...isos)}`
            : `ISO ${Math.min(...isos)}–${Math.max(...isos)}`
          : "ISO --";
        const fovRange = fovs.length
          ? Math.min(...fovs).toFixed(1) === Math.max(...fovs).toFixed(1)
            ? `FOV ${Math.min(...fovs).toFixed(1)}°`
            : `FOV ${Math.min(...fovs).toFixed(1)}°–${Math.max(...fovs).toFixed(1)}°`
          : "FOV --";

        kpi6Html = `
          <article class="cp-kpi-card kpi-accent2">
            <span class="cp-kpi-label">Óptica &amp; Sensores</span>
            <strong class="cp-kpi-value">${devices.size} ${devices.size === 1 ? "câmera" : "câmeras"}</strong>
            <span class="cp-kpi-sub">${escapeHtml(isoRange)} • ${escapeHtml(fovRange)}</span>
          </article>
        `;
      }

      this._refs.kpiStrip.innerHTML = `
        <article class="cp-kpi-card kpi-primary">
          <span class="cp-kpi-label">Fotos &amp; Volume</span>
          <strong class="cp-kpi-value">${escapeHtml(completedCount)} fotos</strong>
          <span class="cp-kpi-sub">${escapeHtml(kpi1Sub)}</span>
        </article>
        <article class="cp-kpi-card kpi-ok">
          <span class="cp-kpi-label">Exposição Acumulada</span>
          <strong class="cp-kpi-value">${escapeHtml(formatDuration(totalIntegrationSec))}</strong>
          ${kpi2Sub}
        </article>
        <article class="cp-kpi-card">
          <span class="cp-kpi-label">Cobertura Celeste</span>
          <strong class="cp-kpi-value">${covPct.toFixed(3)}%</strong>
          <span class="cp-kpi-sub">${escapeHtml(kpi3Sub)}</span>
        </article>
        <article class="cp-kpi-card kpi-accent2">
          <span class="cp-kpi-label">Precisão &amp; Escala WCS</span>
          <strong class="cp-kpi-value">${escapeHtml(kpi4Val)}</strong>
          <span class="cp-kpi-sub">${escapeHtml(kpi4Sub)}</span>
        </article>
        <article class="cp-kpi-card">
          <span class="cp-kpi-label">Estrelas &amp; Objetos no Campo</span>
          <strong class="cp-kpi-value">${escapeHtml(totalStars.toLocaleString("pt-BR"))}★</strong>
          <span class="cp-kpi-sub">${escapeHtml(kpi5Sub)}</span>
        </article>
        ${kpi6Html}
      `;
    }

    _renderToolbarState() {
      const { searchInput, solveFilterGroup, statusFilterGroup, sortSelect } = this._refs;

      if (document.activeElement !== searchInput && searchInput.value !== this.searchQuery) {
        searchInput.value = this.searchQuery;
      }
      this._syncSearchClearButton();
      this._syncViewToggleButtons();

      const solveOptions = [
        { key: "ALL", label: "Todos" },
        { key: "GUIDED", label: "Guiado" },
        { key: "BLIND", label: "Blind Solve" },
      ];
      solveFilterGroup.innerHTML = "";
      for (const opt of solveOptions) {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = "cp-filter-pill" + (this.solveFilter === opt.key ? " active" : "");
        btn.textContent = opt.label;
        btn.addEventListener("click", () => {
          if (this.solveFilter === opt.key) return;
          this.solveFilter = opt.key;
          this.currentPage = 1;
          this._renderToolbarState();
          this._renderResultsOnly();
        });
        solveFilterGroup.appendChild(btn);
      }

      if (this.isAdmin) {
        statusFilterGroup.classList.remove("hidden");
        const statusOptions = [
          { key: "ALL", label: "Todas" },
          { key: "COMPLETED", label: "Integradas" },
          { key: "PROCESSING", label: "Processando" },
          { key: "FAILED", label: "Falhas" },
          { key: "HIDDEN", label: "Ocultas" },
        ];
        statusFilterGroup.innerHTML = "";
        for (const opt of statusOptions) {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = "cp-filter-pill" + (this.statusFilter === opt.key ? " active" : "");
          btn.textContent = opt.label;
          btn.addEventListener("click", () => {
            if (this.statusFilter === opt.key) return;
            this.statusFilter = opt.key;
            this.currentPage = 1;
            this._renderToolbarState();
            this._renderResultsOnly();
          });
          statusFilterGroup.appendChild(btn);
        }
      } else {
        statusFilterGroup.classList.add("hidden");
        statusFilterGroup.innerHTML = "";
      }

      if (this._lastAdminSortState !== this.isAdmin) {
        this._lastAdminSortState = this.isAdmin;
        const sortOptions = [
          { value: "captured", label: "Data da Foto (Real/EXIF)" },
          { value: "recent", label: "Importação (Recentes)" },
          { value: "exposure", label: "Maior Exposição" },
          { value: "rms", label: "Menor Erro RMS" },
          { value: "stars", label: "Mais Estrelas ★" },
          { value: "mp", label: "Maior Resolução (MP)" },
          { value: "area", label: "Maior Área Celeste (deg²)" },
          { value: "scale", label: 'Menor Escala ("/px)' },
          { value: "ra", label: "RA (J2000)" },
        ];
        if (this.isAdmin) {
          sortOptions.push({ value: "layer", label: "Ordem de Camada" });
        }
        sortSelect.innerHTML = sortOptions
          .map((o) => `<option value="${escapeHtml(o.value)}">${escapeHtml(o.label)}</option>`)
          .join("");
      }
      sortSelect.value = this.sortBy;
    }

    _getFilteredAndSortedCaptures() {
      const scoped = this._getRoleScopedCaptures();
      const terms = normalizeText(this.searchQuery).trim().split(/\s+/).filter(Boolean);

      const filtered = scoped.filter((cap) => {
        if (this.solveFilter !== "ALL") {
          if (getSolveKind(cap) !== this.solveFilter) return false;
        }

        if (this.isAdmin && this.statusFilter !== "ALL") {
          if (this.statusFilter === "COMPLETED" && cap.status !== "COMPLETED") return false;
          if (this.statusFilter === "PROCESSING" && !PROCESSING_STATUSES.has(cap.status)) return false;
          if (this.statusFilter === "FAILED" && cap.status !== "FAILED") return false;
          if (this.statusFilter === "HIDDEN" && cap.isVisible !== false) return false;
        }

        if (terms.length > 0) {
          const matches = this._getFieldMatches(cap);
          const raHms = cap.solvedRaDeg != null ? formatRaHms(cap.solvedRaDeg) : "";
          const decDms = cap.solvedDecDeg != null ? formatDecDms(cap.solvedDecDeg) : "";
          const coordsDeg =
            cap.solvedRaDeg != null && cap.solvedDecDeg != null
              ? `${cap.solvedRaDeg.toFixed(3)} ${cap.solvedDecDeg.toFixed(3)}`
              : "";
          const resStr =
            cap.imageWidth && cap.imageHeight
              ? `${cap.imageWidth}x${cap.imageHeight} ${cap.megapixels ?? ""}mp`
              : "";
          const opticsStr = [
            cap.fNumber != null ? `f/${cap.fNumber}` : "",
            cap.focalLengthMm != null ? `${cap.focalLengthMm}mm` : "",
            cap.software || "",
            cap.fileFormat || "",
          ].join(" ");
          const fieldStr = [
            ...matches.constellationsInField,
            ...matches.objectsInField.map((o) => `${o.id} ${o.name} ${o.type}`),
          ].join(" ");

          const haystack = normalizeText(
            [
              getDisplayName(cap),
              cap.imageFileName,
              cap.captureId,
              cap.deviceModel,
              cap.solveMode,
              cap.capturedAt,
              formatDateTimeText(cap.capturedAt || cap.timestampUtc || cap.createdUtc),
              opticsStr,
              resStr,
              raHms,
              decDms,
              coordsDeg,
              fieldStr,
            ].join(" ")
          );
          for (const term of terms) {
            if (!haystack.includes(term)) return false;
          }
        }

        return true;
      });

      const cmpNumDesc = (aVal, bVal) => {
        const aOk = Number.isFinite(aVal);
        const bOk = Number.isFinite(bVal);
        if (aOk && bOk) return bVal - aVal;
        if (aOk) return -1;
        if (bOk) return 1;
        return 0;
      };

      const cmpNumAsc = (aVal, bVal) => {
        const aOk = Number.isFinite(aVal);
        const bOk = Number.isFinite(bVal);
        if (aOk && bOk) return aVal - bVal;
        if (aOk) return -1;
        if (bOk) return 1;
        return 0;
      };

      filtered.sort((a, b) => {
        let diff = 0;
        switch (this.sortBy) {
          case "recent":
            diff = getDateTimestampMs(b.createdUtc) - getDateTimestampMs(a.createdUtc);
            break;
          case "exposure":
            diff = cmpNumDesc(
              a.totalIntegrationSec != null ? Number(a.totalIntegrationSec) : NaN,
              b.totalIntegrationSec != null ? Number(b.totalIntegrationSec) : NaN
            );
            break;
          case "rms":
            diff = cmpNumAsc(
              a.rmsErrorArcsec != null ? Number(a.rmsErrorArcsec) : NaN,
              b.rmsErrorArcsec != null ? Number(b.rmsErrorArcsec) : NaN
            );
            break;
          case "stars":
            diff = cmpNumDesc(
              a.matchedStars != null ? Number(a.matchedStars) : NaN,
              b.matchedStars != null ? Number(b.matchedStars) : NaN
            );
            break;
          case "mp": {
            const amp =
              a.megapixels != null
                ? Number(a.megapixels)
                : a.imageWidth && a.imageHeight
                  ? (a.imageWidth * a.imageHeight) / 1_000_000.0
                  : NaN;
            const bmp =
              b.megapixels != null
                ? Number(b.megapixels)
                : b.imageWidth && b.imageHeight
                  ? (b.imageWidth * b.imageHeight) / 1_000_000.0
                  : NaN;
            diff = cmpNumDesc(amp, bmp);
            break;
          }
          case "area":
            diff = cmpNumDesc(
              a.skyAreaSqDeg != null ? Number(a.skyAreaSqDeg) : NaN,
              b.skyAreaSqDeg != null ? Number(b.skyAreaSqDeg) : NaN
            );
            break;
          case "scale":
            diff = cmpNumAsc(
              a.pixelScaleArcsec != null ? Number(a.pixelScaleArcsec) : NaN,
              b.pixelScaleArcsec != null ? Number(b.pixelScaleArcsec) : NaN
            );
            break;
          case "ra":
            diff = cmpNumAsc(
              a.solvedRaDeg != null ? Number(a.solvedRaDeg) : NaN,
              b.solvedRaDeg != null ? Number(b.solvedRaDeg) : NaN
            );
            break;
          case "layer":
            if (this.isAdmin) {
              diff = Number(b.layerOrder ?? 0) - Number(a.layerOrder ?? 0);
            }
            break;
          case "captured":
          default:
            diff =
              getDateTimestampMs(b.capturedAt || b.timestampUtc || b.createdUtc) -
              getDateTimestampMs(a.capturedAt || a.timestampUtc || a.createdUtc);
            break;
        }
        if (diff !== 0) return diff;
        return (
          getDateTimestampMs(b.capturedAt || b.timestampUtc || b.createdUtc) -
          getDateTimestampMs(a.capturedAt || a.timestampUtc || a.createdUtc)
        );
      });

      return { scopedTotal: scoped.length, items: filtered };
    }

    _itemSignature(cap) {
      return [
        this.viewMode,
        this.isAdmin ? 1 : 0,
        cap.captureId,
        cap.status,
        cap.isVisible === false ? 0 : 1,
        cap.layerOrder ?? 0,
        cap.opacity ?? 1,
        cap.featherPct ?? 8,
        cap.captureId === this.selectedCaptureId ? 1 : 0,
        this.deletingCaptureIds.has(cap.captureId) ? 1 : 0,
        this.bulkSelectedIds.has(cap.captureId) ? 1 : 0,
        this.expandedWcsIds.has(cap.captureId) ? 1 : 0,
        cap.matchedStars ?? "",
        cap.rmsErrorArcsec ?? "",
        cap.totalIntegrationSec ?? "",
        cap.qualityScore ?? "",
        cap.limitingMag ?? "",
        cap.fwhmArcsec ?? "",
        cap.skyBrightnessMagArcsec2 ?? "",
        cap.previewFileName ?? "",
        cap.errorMessage ?? "",
        (this.catalog?.objects?.length || 0),
      ].join("|");
    }

    _buildQualityRowHtml(cap) {
      const chips = [];
      if (cap.qualityScore != null && Number.isFinite(Number(cap.qualityScore))) {
        const q = Number(cap.qualityScore);
        const cls = q >= 75 ? "q-good" : q >= 45 ? "q-mid" : "q-low";
        chips.push(`<span class="cp-q-badge ${cls}">Qual. ${Math.round(q)}/100</span>`);
      }
      if (cap.limitingMag != null && Number.isFinite(Number(cap.limitingMag))) {
        chips.push(`<span class="cp-q-badge">Mag lim. ${Number(cap.limitingMag).toFixed(1)}</span>`);
      }
      if (cap.fwhmArcsec != null && Number.isFinite(Number(cap.fwhmArcsec))) {
        chips.push(`<span class="cp-q-badge">FWHM ${Number(cap.fwhmArcsec).toFixed(1)}"</span>`);
      }
      if (cap.skyBrightnessMagArcsec2 != null && Number.isFinite(Number(cap.skyBrightnessMagArcsec2))) {
        chips.push(`<span class="cp-q-badge">Céu ${Number(cap.skyBrightnessMagArcsec2).toFixed(1)} m/″²</span>`);
      }
      return chips.length ? `<div class="cp-quality-row">${chips.join("")}</div>` : "";
    }

    _renderResultsOnly() {
      const { resultsMeta, content } = this._refs;
      const { scopedTotal, items } = this._getFilteredAndSortedCaptures();
      const hasActiveFilters =
        Boolean(this.searchQuery.trim()) ||
        this.solveFilter !== "ALL" ||
        (this.isAdmin && this.statusFilter !== "ALL");

      const totalPages = this.showAll ? 1 : Math.max(1, Math.ceil(items.length / this.pageSize));
      if (this.currentPage > totalPages) this.currentPage = totalPages;
      const pageItems =
        this.showAll || items.length <= this.pageSize
          ? items
          : items.slice((this.currentPage - 1) * this.pageSize, this.currentPage * this.pageSize);

      resultsMeta.innerHTML = "";
      const countText = document.createElement("span");
      const baseCount =
        items.length === scopedTotal
          ? `Exibindo ${pageItems.length} de ${items.length} ${items.length === 1 ? "captura" : "capturas"}`
          : `Exibindo ${pageItems.length} de ${items.length} filtradas (${scopedTotal} no total)`;
      countText.textContent =
        pageItems.length === items.length
          ? (items.length === scopedTotal
              ? `Exibindo ${items.length} ${items.length === 1 ? "captura" : "capturas"}`
              : `Exibindo ${items.length} de ${scopedTotal} capturas`)
          : baseCount;
      resultsMeta.appendChild(countText);

      if (hasActiveFilters) {
        const clearFiltersBtn = document.createElement("button");
        clearFiltersBtn.type = "button";
        clearFiltersBtn.className = "cp-btn cp-btn-sm";
        clearFiltersBtn.textContent = "Limpar filtros";
        clearFiltersBtn.addEventListener("click", () => {
          this.solveFilter = "ALL";
          this.statusFilter = "ALL";
          this._applySearchFilter("");
          this._renderToolbarState();
        });
        resultsMeta.appendChild(clearFiltersBtn);
      }

      this._renderBulkBar(pageItems);

      if (scopedTotal === 0) {
        this._nodeCache.clear();
        this._lastRenderedViewMode = null;
        content.innerHTML = "";
        const empty = document.createElement("div");
        empty.className = "cp-empty";
        empty.innerHTML = `
          <div class="cp-empty-icon">✦</div>
          <h3>Nenhuma captura integrada ainda</h3>
          <p>${
            this.isAdmin
              ? 'Envie fotos pelo aplicativo AstroStacker ou utilize "+ Upload Manual" e "+ Importar em Lote" acima.'
              : "O observatório ainda não possui capturas públicas integradas ao mosaico celeste."
          }</p>
        `;
        content.appendChild(empty);
        return;
      }

      if (items.length === 0) {
        this._nodeCache.clear();
        this._lastRenderedViewMode = null;
        content.innerHTML = "";
        const empty = document.createElement("div");
        empty.className = "cp-empty";
        empty.innerHTML = `
          <div class="cp-empty-icon">🔭</div>
          <h3>Nenhuma captura encontrada para este filtro</h3>
          <p>Ajuste os termos de busca (arquivo, objeto Messier/NGC, constelação, equipamento ou coordenada) para ver mais resultados.</p>
        `;
        const resetBtn = document.createElement("button");
        resetBtn.type = "button";
        resetBtn.className = "cp-btn cp-btn-primary";
        resetBtn.textContent = "Limpar filtros";
        resetBtn.addEventListener("click", () => {
          this.solveFilter = "ALL";
          this.statusFilter = "ALL";
          this._applySearchFilter("");
          this._renderToolbarState();
        });
        empty.appendChild(resetBtn);
        content.appendChild(empty);
        return;
      }

      const modeKey = `${this.viewMode}:${this.isAdmin ? 1 : 0}`;
      if (this._lastRenderedViewMode !== modeKey) {
        this._nodeCache.clear();
        this._lastRenderedViewMode = modeKey;
        content.innerHTML = "";
      }

      if (this.viewMode === "table") {
        this._reconcileTableView(content, pageItems);
      } else if (this.viewMode === "list") {
        this._reconcileContainerView(content, "cp-sheet-list", pageItems, (cap) => this._buildSheetItem(cap));
      } else {
        this._reconcileContainerView(content, "cp-grid", pageItems, (cap) => this._buildGridCard(cap));
      }

      this._renderPagination(content, items.length, totalPages);
    }

    _reconcileContainerView(content, className, items, factory) {
      let host = content.querySelector(`:scope > .${className}`);
      if (!host) {
        content.innerHTML = "";
        host = document.createElement("div");
        host.className = className;
        content.appendChild(host);
      }
      const nextIds = new Set();
      let cursor = host.firstChild;
      for (const cap of items) {
        const id = cap.captureId;
        nextIds.add(id);
        const sig = this._itemSignature(cap);
        let entry = this._nodeCache.get(id);
        if (!entry || entry.sig !== sig) {
          const el = factory(cap);
          el.dataset.captureId = id;
          if (entry && entry.el && entry.el.parentNode === host) {
            host.replaceChild(el, entry.el);
          }
          entry = { sig, el };
          this._nodeCache.set(id, entry);
        }
        const el = entry.el;
        if (el !== cursor) {
          host.insertBefore(el, cursor);
        } else {
          cursor = cursor.nextSibling;
        }
      }
      while (cursor) {
        const next = cursor.nextSibling;
        host.removeChild(cursor);
        cursor = next;
      }
      for (const id of Array.from(this._nodeCache.keys())) {
        if (!nextIds.has(id)) this._nodeCache.delete(id);
      }
    }

    _renderPagination(content, totalCount, totalPages) {
      const existing = content.querySelector(":scope > .cp-pagination");
      if (existing) existing.remove();
      if (totalCount <= this.pageSize) return;

      const nav = document.createElement("nav");
      nav.className = "cp-pagination";
      nav.setAttribute("aria-label", "Paginação de capturas");

      if (!this.showAll) {
        const prevBtn = document.createElement("button");
        prevBtn.type = "button";
        prevBtn.className = "cp-btn cp-btn-sm";
        prevBtn.textContent = "← Anterior";
        prevBtn.disabled = this.currentPage <= 1;
        prevBtn.addEventListener("click", () => {
          if (this.currentPage > 1) {
            this.currentPage--;
            this._renderResultsOnly();
            this.containerEl.scrollTop = 0;
          }
        });
        nav.appendChild(prevBtn);

        const info = document.createElement("span");
        info.className = "cp-page-info";
        info.textContent = `Página ${this.currentPage} de ${totalPages} (${totalCount} capturas)`;
        nav.appendChild(info);

        const nextBtn = document.createElement("button");
        nextBtn.type = "button";
        nextBtn.className = "cp-btn cp-btn-sm";
        nextBtn.textContent = "Próxima →";
        nextBtn.disabled = this.currentPage >= totalPages;
        nextBtn.addEventListener("click", () => {
          if (this.currentPage < totalPages) {
            this.currentPage++;
            this._renderResultsOnly();
            this.containerEl.scrollTop = 0;
          }
        });
        nav.appendChild(nextBtn);
      }

      const toggleAll = document.createElement("button");
      toggleAll.type = "button";
      toggleAll.className = "cp-btn cp-btn-sm";
      toggleAll.textContent = this.showAll ? `Paginar (${this.pageSize}/pág)` : `Mostrar todas (${totalCount})`;
      toggleAll.addEventListener("click", () => {
        this.showAll = !this.showAll;
        this.currentPage = 1;
        this._renderResultsOnly();
      });
      nav.appendChild(toggleAll);

      content.appendChild(nav);
    }

    _buildCaptureVm(cap) {
      const displayName = getDisplayName(cap);
      const shortId = String(cap.captureId || "").slice(0, 8);
      const solveKind = getSolveKind(cap);
      const thumbUrl = getThumbnailUrl(cap);

      const capturedText = formatDateTimeText(cap.capturedAt || cap.timestampUtc || cap.createdUtc);
      const dateSourceLbl = getDateSourceLabel(cap.dateSource);
      const dateSourceClass =
        dateSourceLbl === "EXIF"
          ? "is-exif"
          : dateSourceLbl === "TELEMETRY"
            ? "is-telemetry"
            : "";
      const uploadText = formatDateTimeText(cap.createdUtc);

      const fmt = cap.fileFormat ? String(cap.fileFormat).toUpperCase() : "";
      const bits = cap.bitsPerSample ? `${cap.bitsPerSample}-bit` : "";
      const formatBits = [fmt, bits].filter(Boolean).join(" ") || "--";

      const resText =
        cap.imageWidth && cap.imageHeight
          ? `${cap.imageWidth}×${cap.imageHeight} px`
          : "--";
      const mpVal =
        cap.megapixels != null
          ? Number(cap.megapixels)
          : cap.imageWidth && cap.imageHeight
            ? (cap.imageWidth * cap.imageHeight) / 1_000_000.0
            : null;
      const mpText = mpVal != null && Number.isFinite(mpVal) ? `${mpVal.toFixed(1)} MP` : "";
      const sizeText = formatBytes(cap.fileSizeBytes);

      const hasExp = cap.totalIntegrationSec != null && Number(cap.totalIntegrationSec) > 0;
      const expText = hasExp ? formatDuration(cap.totalIntegrationSec) : "--";
      const expBreakdown =
        cap.frameCount > 0 && cap.singleExposureSec > 0
          ? `${cap.frameCount}×${formatDuration(cap.singleExposureSec)}`
          : "";
      const expSource = String(cap.exposureSource || "").toUpperCase();
      const expSourceLbl = hasExp
        ? expSource && expSource !== "NONE"
          ? expSource
          : "META"
        : "Sem EXIF";
      const expSourceClass = !hasExp
        ? "is-missing"
        : expSourceLbl === "EXIF"
          ? "is-exif"
          : expSourceLbl === "TELEMETRY"
            ? "is-telemetry"
            : "";

      const isoText = cap.iso != null && Number(cap.iso) > 0 ? `ISO ${cap.iso}` : "--";
      const apertureText = cap.fNumber != null && Number(cap.fNumber) > 0 ? `f/${Number(cap.fNumber).toFixed(1).replace(/\.0$/, "")}` : "--";
      const focalText =
        cap.focalLengthMm != null && Number(cap.focalLengthMm) > 0
          ? `${Number(cap.focalLengthMm).toFixed(2).replace(/\.?0+$/, "")} mm`
          : "--";
      const focal35Text =
        cap.focalLength35mm != null && Number(cap.focalLength35mm) > 0
          ? `${cap.focalLength35mm} mm eq. 35mm`
          : "";
      const deviceText = cap.deviceModel || "--";
      const softwareText = cap.software || "";

      const hasPointing =
        Boolean(cap.hasTelemetry) &&
        (cap.azimuthTrueDeg != null || cap.altitudeDeg != null || cap.rollDeg != null);
      const pointingText = hasPointing
        ? [
            cap.azimuthTrueDeg != null ? `Az ${Number(cap.azimuthTrueDeg).toFixed(1)}°` : "",
            cap.altitudeDeg != null ? `Alt ${Number(cap.altitudeDeg).toFixed(1)}°` : "",
            cap.rollDeg != null ? `Roll ${Number(cap.rollDeg).toFixed(1)}°` : "",
          ]
            .filter(Boolean)
            .join(" • ")
        : "";

      const hasCoords = cap.solvedRaDeg != null && cap.solvedDecDeg != null;
      const raHms = hasCoords ? formatRaHms(cap.solvedRaDeg) : "--";
      const raDeg = hasCoords ? `${Number(cap.solvedRaDeg).toFixed(3)}°` : "";
      const decDms = hasCoords ? formatDecDms(cap.solvedDecDeg) : "--";
      const decDeg = hasCoords ? `${Number(cap.solvedDecDeg).toFixed(3)}°` : "";
      const hemisphere = hasCoords ? getHemisphere(cap.solvedDecDeg) : "";

      const fovText =
        cap.solvedFovHorizontalDeg != null && cap.solvedFovVerticalDeg != null
          ? `${Number(cap.solvedFovHorizontalDeg).toFixed(2)}° × ${Number(cap.solvedFovVerticalDeg).toFixed(2)}°`
          : "--";
      const fovShort =
        cap.solvedFovHorizontalDeg != null && cap.solvedFovVerticalDeg != null
          ? `${Number(cap.solvedFovHorizontalDeg).toFixed(1)}°×${Number(cap.solvedFovVerticalDeg).toFixed(1)}°`
          : "--";
      const diagText =
        cap.solvedDiagonalDeg != null && Number(cap.solvedDiagonalDeg) > 0
          ? `Diag ${Number(cap.solvedDiagonalDeg).toFixed(2)}°`
          : "";
      const areaText =
        cap.skyAreaSqDeg != null && Number(cap.skyAreaSqDeg) > 0
          ? `${Number(cap.skyAreaSqDeg).toFixed(2)} deg²`
          : "";
      const scaleText =
        cap.pixelScaleArcsec != null && Number(cap.pixelScaleArcsec) > 0
          ? `${Number(cap.pixelScaleArcsec).toFixed(2)} "/px`
          : "--";
      const rotText =
        cap.solvedRotationDeg != null ? `${Number(cap.solvedRotationDeg).toFixed(2)}°` : "--";
      const projText = formatProjectionLabel(cap);
      const starsText = cap.matchedStars != null ? `${cap.matchedStars}★` : "--";
      const rmsArcText =
        cap.rmsErrorArcsec != null ? `${Number(cap.rmsErrorArcsec).toFixed(2)}"` : "--";
      const rmsPxText =
        cap.rmsErrorPixels != null ? `${Number(cap.rmsErrorPixels).toFixed(2)} px` : "--";
      const crpixText =
        cap.crpixX != null && cap.crpixY != null
          ? `(${Number(cap.crpixX).toFixed(1)}, ${Number(cap.crpixY).toFixed(1)})`
          : "--";

      const fieldMatches = this._getFieldMatches(cap);
      const hasWcsDrawer =
        (Array.isArray(cap.cdMatrix) && cap.cdMatrix.length === 2) ||
        Boolean(fieldMatches.bbox);

      return {
        displayName,
        shortId,
        solveKind,
        thumbUrl,
        capturedText,
        dateSourceLbl,
        dateSourceClass,
        uploadText,
        formatBits,
        resText,
        mpText,
        sizeText,
        hasExp,
        expText,
        expBreakdown,
        expSourceLbl,
        expSourceClass,
        isoText,
        apertureText,
        focalText,
        focal35Text,
        deviceText,
        softwareText,
        pointingText,
        hasCoords,
        raHms,
        raDeg,
        decDms,
        decDeg,
        hemisphere,
        fovText,
        fovShort,
        diagText,
        areaText,
        scaleText,
        rotText,
        projText,
        starsText,
        rmsArcText,
        rmsPxText,
        crpixText,
        fieldMatches,
        hasWcsDrawer,
      };
    }

    _buildSectionFileHtml(cap, vm) {
      return `
        <div class="cp-sec-block">
          <div class="cp-sec-title">
            <span>Arquivo &amp; Sensor</span>
            <span class="cp-source-chip ${vm.dateSourceClass}">${escapeHtml(vm.dateSourceLbl)}</span>
          </div>
          <div class="cp-kv-grid">
            <div class="cp-kv span-2">
              <span class="cp-kv-lbl">Data Real / Importação</span>
              <span class="cp-kv-val">${escapeHtml(vm.capturedText)}</span>
              <span class="cp-kv-sub">Importado em ${escapeHtml(vm.uploadText)}</span>
            </div>
            <div class="cp-kv">
              <span class="cp-kv-lbl">Formato &amp; Bits</span>
              <span class="cp-kv-val">${escapeHtml(vm.formatBits)}</span>
            </div>
            <div class="cp-kv">
              <span class="cp-kv-lbl">Tamanho</span>
              <span class="cp-kv-val">${escapeHtml(vm.sizeText)}</span>
            </div>
            <div class="cp-kv span-2">
              <span class="cp-kv-lbl">Resolução</span>
              <span class="cp-kv-val">${escapeHtml(vm.resText)}${vm.mpText ? ` • ${escapeHtml(vm.mpText)}` : ""}</span>
            </div>
          </div>
        </div>
      `;
    }

    _buildSectionOpticsHtml(cap, vm) {
      return `
        <div class="cp-sec-block">
          <div class="cp-sec-title">
            <span>Exposição, Câmera &amp; Óptica</span>
            <span class="cp-source-chip ${vm.expSourceClass}">${escapeHtml(vm.expSourceLbl)}</span>
          </div>
          <div class="cp-kv-grid">
            <div class="cp-kv">
              <span class="cp-kv-lbl">Exposição</span>
              <span class="cp-kv-val">${escapeHtml(vm.expText)}</span>
              ${vm.expBreakdown ? `<span class="cp-kv-sub">${escapeHtml(vm.expBreakdown)}</span>` : ""}
            </div>
            <div class="cp-kv">
              <span class="cp-kv-lbl">Sensibilidade</span>
              <span class="cp-kv-val">${escapeHtml(vm.isoText)}</span>
            </div>
            <div class="cp-kv">
              <span class="cp-kv-lbl">Abertura</span>
              <span class="cp-kv-val">${escapeHtml(vm.apertureText)}</span>
            </div>
            <div class="cp-kv">
              <span class="cp-kv-lbl">Distância Focal</span>
              <span class="cp-kv-val">${escapeHtml(vm.focalText)}</span>
              ${vm.focal35Text ? `<span class="cp-kv-sub">${escapeHtml(vm.focal35Text)}</span>` : ""}
            </div>
            <div class="cp-kv span-2">
              <span class="cp-kv-lbl">Equipamento${vm.softwareText ? " • Software" : ""}</span>
              <span class="cp-kv-val">${escapeHtml(vm.deviceText)}${vm.softwareText ? ` • ${escapeHtml(vm.softwareText)}` : ""}</span>
            </div>
            ${
              vm.pointingText
                ? `
              <div class="cp-kv span-2">
                <span class="cp-kv-lbl">Telemetria Alt-Az</span>
                <span class="cp-kv-val">${escapeHtml(vm.pointingText)}</span>
              </div>
            `
                : ""
            }
          </div>
        </div>
      `;
    }

    _buildSectionWcsHtml(cap, vm) {
      if (!vm.hasCoords) {
        return `
          <div class="cp-sec-block">
            <div class="cp-sec-title"><span>Astrometria &amp; WCS (J2000)</span></div>
            <div class="cp-kv-sub">Aguardando solução astrométrica...</div>
          </div>
        `;
      }
      const modeLabel = vm.solveKind || "--";
      return `
        <div class="cp-sec-block">
          <div class="cp-sec-title">
            <span>Astrometria &amp; WCS (J2000)</span>
            <span class="cp-source-chip">${escapeHtml(vm.projText)}${modeLabel !== "--" ? ` • ${escapeHtml(modeLabel)}` : ""}</span>
          </div>
          <div class="cp-kv-grid">
            <div class="cp-kv">
              <span class="cp-kv-lbl">RA (J2000)</span>
              <span class="cp-kv-val">${escapeHtml(vm.raHms)}</span>
              <span class="cp-kv-sub">${escapeHtml(vm.raDeg)}</span>
            </div>
            <div class="cp-kv">
              <span class="cp-kv-lbl">Dec (J2000)</span>
              <span class="cp-kv-val">${escapeHtml(vm.decDms)}</span>
              <span class="cp-kv-sub">${escapeHtml(vm.decDeg)} • ${escapeHtml(vm.hemisphere)}</span>
            </div>
            <div class="cp-kv span-2">
              <span class="cp-kv-lbl">FOV • Diagonal • Área</span>
              <span class="cp-kv-val">${escapeHtml(vm.fovText)}${vm.diagText ? ` • ${escapeHtml(vm.diagText)}` : ""}${vm.areaText ? ` • ${escapeHtml(vm.areaText)}` : ""}</span>
            </div>
            <div class="cp-kv">
              <span class="cp-kv-lbl">Escala de Placa</span>
              <span class="cp-kv-val">${escapeHtml(vm.scaleText)}</span>
            </div>
            <div class="cp-kv">
              <span class="cp-kv-lbl">Rotação / PA</span>
              <span class="cp-kv-val">${escapeHtml(vm.rotText)}</span>
            </div>
            <div class="cp-kv">
              <span class="cp-kv-lbl">Estrelas ★</span>
              <span class="cp-kv-val">${escapeHtml(vm.starsText)}</span>
            </div>
            <div class="cp-kv">
              <span class="cp-kv-lbl">Erro RMS</span>
              <span class="cp-kv-val">${escapeHtml(vm.rmsArcText)}${vm.rmsPxText !== "--" ? ` • ${escapeHtml(vm.rmsPxText)}` : ""}</span>
            </div>
            <div class="cp-kv span-2">
              <span class="cp-kv-lbl">Centro Óptico CRPIX (X, Y)</span>
              <span class="cp-kv-val">${escapeHtml(vm.crpixText)}</span>
            </div>
          </div>
        </div>
      `;
    }

    _buildFieldChipsEl(vm) {
      const { constellationsInField, objectsInField } = vm.fieldMatches;
      if (!constellationsInField.length && !objectsInField.length) return null;

      const wrap = document.createElement("div");
      wrap.className = "cp-sec-block";

      const title = document.createElement("div");
      title.className = "cp-sec-title";
      title.innerHTML = `<span>Objetos &amp; Constelações no Campo</span><span>${constellationsInField.length} const. • ${objectsInField.length} DSO</span>`;
      wrap.appendChild(title);

      const tags = document.createElement("div");
      tags.className = "cp-field-tags";

      for (const conName of constellationsInField) {
        const chip = document.createElement("button");
        chip.type = "button";
        chip.className = "cp-sky-chip is-const";
        chip.title = `Filtrar por constelação ${conName}`;
        chip.textContent = `✦ ${conName}`;
        chip.addEventListener("click", () => this._applySearchFilter(conName));
        tags.appendChild(chip);
      }

      for (const obj of objectsInField) {
        const chip = document.createElement("button");
        chip.type = "button";
        chip.className = "cp-sky-chip is-dso";
        const magStr = obj.mag != null && Number.isFinite(obj.mag) ? ` • Mag ${obj.mag}` : "";
        chip.title = `${obj.id} — ${obj.name} (${obj.type}${magStr}). Clique para filtrar.`;
        chip.textContent = obj.name ? `${obj.id} · ${obj.name}` : obj.id;
        chip.addEventListener("click", () => this._applySearchFilter(obj.id || obj.name));
        tags.appendChild(chip);
      }

      wrap.appendChild(tags);
      return wrap;
    }

    _buildWcsMatrixInnerHtml(cap, vm) {
      const cd = Array.isArray(cap.cdMatrix) && cap.cdMatrix.length === 2 ? cap.cdMatrix : null;
      const bbox = vm.fieldMatches.bbox;

      let cdHtml = "";
      if (cd && Array.isArray(cd[0]) && Array.isArray(cd[1])) {
        cdHtml = `
          <div>
            <div class="cp-kv-lbl" style="margin-bottom:4px;">Matriz CD (deg/px)</div>
            <div class="cp-cd-matrix">
              <span>CD1_1 = ${escapeHtml(formatCdValue(cd[0][0]))}</span>
              <span>CD1_2 = ${escapeHtml(formatCdValue(cd[0][1]))}</span>
              <span>CD2_1 = ${escapeHtml(formatCdValue(cd[1][0]))}</span>
              <span>CD2_2 = ${escapeHtml(formatCdValue(cd[1][1]))}</span>
            </div>
          </div>
        `;
      }

      let bboxHtml = "";
      if (bbox) {
        bboxHtml = `
          <div>
            <div class="cp-kv-lbl" style="margin-bottom:4px;">Limites do Footprint (J2000)</div>
            <div class="cp-bbox-grid">
              <span>RA mín: ${escapeHtml(formatRaHms(bbox.raMin))} (${bbox.raMin.toFixed(3)}°)</span>
              <span>RA máx: ${escapeHtml(formatRaHms(bbox.raMax))} (${bbox.raMax.toFixed(3)}°)</span>
              <span>Dec mín: ${escapeHtml(formatDecDms(bbox.decMin))} (${bbox.decMin.toFixed(3)}°)</span>
              <span>Dec máx: ${escapeHtml(formatDecDms(bbox.decMax))} (${bbox.decMax.toFixed(3)}°)</span>
            </div>
          </div>
        `;
      }

      return `${cdHtml}${bboxHtml}`;
    }

    _buildWcsDrawerEl(cap, vm) {
      if (!vm.hasWcsDrawer) return null;
      const isOpen = this.expandedWcsIds.has(cap.captureId);
      const wrap = document.createElement("div");
      wrap.className = "cp-wcs-drawer-wrap";

      const toggleBtn = document.createElement("button");
      toggleBtn.type = "button";
      toggleBtn.className = "cp-wcs-toggle" + (isOpen ? " is-open" : "");
      toggleBtn.textContent = isOpen ? "▴ Matriz WCS & Cantos" : "▾ Matriz WCS & Cantos";

      const drawer = document.createElement("div");
      drawer.className = "cp-wcs-drawer" + (isOpen ? "" : " hidden");
      drawer.innerHTML = this._buildWcsMatrixInnerHtml(cap, vm);

      toggleBtn.addEventListener("click", () => {
        const nextOpen = !this.expandedWcsIds.has(cap.captureId);
        if (nextOpen) {
          this.expandedWcsIds.add(cap.captureId);
        } else {
          this.expandedWcsIds.delete(cap.captureId);
        }
        toggleBtn.classList.toggle("is-open", nextOpen);
        toggleBtn.textContent = nextOpen ? "▴ Matriz WCS & Cantos" : "▾ Matriz WCS & Cantos";
        drawer.classList.toggle("hidden", !nextOpen);
      });

      wrap.appendChild(toggleBtn);
      wrap.appendChild(drawer);
      return wrap;
    }

    _buildTitleWithCopyIdEl(cap, vm) {
      const wrap = document.createElement("div");
      wrap.className = "cp-card-name-wrap";

      const nameEl = document.createElement("h3");
      nameEl.className = "cp-card-name";
      nameEl.title = vm.displayName;
      nameEl.textContent = vm.displayName;

      const idRow = document.createElement("div");
      idRow.className = "cp-id-row";
      const idText = document.createElement("span");
      idText.title = cap.captureId;
      idText.textContent = `ID ${vm.shortId}`;
      const copyBtn = document.createElement("button");
      copyBtn.type = "button";
      copyBtn.className = "cp-copy-btn";
      copyBtn.title = "Copiar CaptureId completo";
      copyBtn.textContent = "Copiar ID";
      copyBtn.addEventListener("click", async () => {
        try {
          if (navigator.clipboard && navigator.clipboard.writeText) {
            await navigator.clipboard.writeText(cap.captureId);
          }
          copyBtn.classList.add("is-copied");
          copyBtn.textContent = "✓ Copiado";
          window.setTimeout(() => {
            if (document.body.contains(copyBtn)) {
              copyBtn.classList.remove("is-copied");
              copyBtn.textContent = "Copiar ID";
            }
          }, 1800);
        } catch {
          copyBtn.textContent = vm.shortId;
        }
      });

      idRow.appendChild(idText);
      idRow.appendChild(copyBtn);
      wrap.appendChild(nameEl);
      wrap.appendChild(idRow);
      return wrap;
    }

    _buildAdminLayerChipsHtml(cap) {
      if (!this.isAdmin || cap.status !== "COMPLETED") return "";
      const layerOrder = Number(cap.layerOrder ?? 0);
      const opacityPct = Math.round(Number(cap.opacity ?? 1) * 100);
      const featherPct = Number(cap.featherPct ?? 8);
      const visChip =
        cap.isVisible === false
          ? `<span class="cp-layer-chip is-hidden">Oculta</span>`
          : `<span class="cp-layer-chip is-visible">Visível</span>`;
      return `
        <div class="cp-layer-chips">
          <span class="cp-layer-chip">Camada #${escapeHtml(layerOrder)}</span>
          <span class="cp-layer-chip">Opacidade ${escapeHtml(opacityPct)}%</span>
          <span class="cp-layer-chip">Feather ${escapeHtml(featherPct.toFixed(0))}%</span>
          ${visChip}
        </div>
      `;
    }

    _buildMediaEl(cap, vm) {
      const solveChipHtml =
        vm.solveKind === "BLIND"
          ? `<span class="cp-chip cp-chip-blind">BLIND</span>`
          : vm.solveKind === "GUIDED"
            ? `<span class="cp-chip cp-chip-guided">GUIDED</span>`
            : "";

      const statusChipHtml = this.isAdmin
        ? `<span class="cp-status-badge cp-status-${escapeHtml(cap.status)}">${escapeHtml(cap.status)}</span>`
        : "";

      const media = document.createElement("div");
      media.className = "cp-card-media";
      media.title = "Clique para ampliar imagem";
      media.innerHTML = `
        <div class="cp-thumb-fallback"><span>✦</span><span>Sem preview</span></div>
        <img class="cp-card-thumb" src="${vm.thumbUrl}" alt="${escapeHtml(vm.displayName)}" loading="lazy" decoding="async" />
        <div class="cp-media-top-left">${solveChipHtml}</div>
        <div class="cp-media-top-right">${statusChipHtml}</div>
        ${vm.fovShort !== "--" ? `<div class="cp-media-bottom-left"><span class="cp-chip cp-chip-fov">FOV ${escapeHtml(vm.fovShort)}</span>${vm.areaText ? `<span class="cp-chip cp-chip-fov">${escapeHtml(vm.areaText)}</span>` : ""}</div>` : ""}
      `;

      const imgEl = media.querySelector(".cp-card-thumb");
      imgEl.addEventListener("error", () => {
        imgEl.style.display = "none";
      });
      media.addEventListener("click", () => this.onOpenLightbox(cap));
      return media;
    }

    _buildGridCard(cap) {
      const vm = this._buildCaptureVm(cap);
      const card = document.createElement("article");
      card.className =
        "cp-card" +
        (cap.captureId === this.selectedCaptureId ? " is-selected" : "") +
        (this.isAdmin && cap.isVisible === false ? " is-hidden-layer" : "");

      card.appendChild(this._buildMediaEl(cap, vm));

      const body = document.createElement("div");
      body.className = "cp-card-body";

      const titleRow = document.createElement("div");
      titleRow.className = "cp-card-title-row";
      titleRow.appendChild(this._buildTitleWithCopyIdEl(cap, vm));
      body.appendChild(titleRow);

      const qHtml = this._buildQualityRowHtml(cap);
      if (qHtml) {
        const qWrap = document.createElement("div");
        qWrap.innerHTML = qHtml;
        body.appendChild(qWrap.firstElementChild);
      }

      const adminLayersHtml = this._buildAdminLayerChipsHtml(cap);
      if (adminLayersHtml) {
        const layerWrap = document.createElement("div");
        layerWrap.innerHTML = adminLayersHtml;
        body.appendChild(layerWrap.firstElementChild);
      }

      if (this.isAdmin && cap.status === "FAILED") {
        const errBanner = document.createElement("div");
        errBanner.className = "cp-error-banner";
        errBanner.textContent = cap.errorMessage || "Falha no processamento astrométrico.";
        body.appendChild(errBanner);
      }

      const sectionsWrap = document.createElement("div");
      sectionsWrap.style.display = "flex";
      sectionsWrap.style.flexDirection = "column";
      sectionsWrap.style.gap = "8px";
      sectionsWrap.innerHTML =
        this._buildSectionFileHtml(cap, vm) +
        this._buildSectionOpticsHtml(cap, vm) +
        this._buildSectionWcsHtml(cap, vm);
      body.appendChild(sectionsWrap);

      const fieldChips = this._buildFieldChipsEl(vm);
      if (fieldChips) body.appendChild(fieldChips);

      const wcsDrawer = this._buildWcsDrawerEl(cap, vm);
      if (wcsDrawer) body.appendChild(wcsDrawer);

      card.appendChild(body);

      const actionsEl = document.createElement("div");
      actionsEl.className = "cp-card-actions";
      this._populateCaptureActions(actionsEl, cap);
      card.appendChild(actionsEl);
      return card;
    }

    _buildSheetItem(cap) {
      const vm = this._buildCaptureVm(cap);
      const sheet = document.createElement("article");
      sheet.className =
        "cp-sheet" +
        (cap.captureId === this.selectedCaptureId ? " is-selected" : "") +
        (this.isAdmin && cap.isVisible === false ? " is-hidden-layer" : "");

      const aside = document.createElement("div");
      aside.className = "cp-sheet-aside";
      aside.appendChild(this._buildMediaEl(cap, vm));

      const asideActions = document.createElement("div");
      asideActions.className = "cp-sheet-aside-actions";
      this._populateCaptureActions(asideActions, cap);
      aside.appendChild(asideActions);

      const main = document.createElement("div");
      main.className = "cp-sheet-main";

      const header = document.createElement("div");
      header.className = "cp-sheet-header";
      header.appendChild(this._buildTitleWithCopyIdEl(cap, vm));
      const adminLayersHtml = this._buildAdminLayerChipsHtml(cap);
      if (adminLayersHtml) {
        const layerWrap = document.createElement("div");
        layerWrap.innerHTML = adminLayersHtml;
        header.appendChild(layerWrap.firstElementChild);
      }
      main.appendChild(header);

      const qHtml = this._buildQualityRowHtml(cap);
      if (qHtml) {
        const qWrap = document.createElement("div");
        qWrap.innerHTML = qHtml;
        main.appendChild(qWrap.firstElementChild);
      }

      if (this.isAdmin && cap.status === "FAILED") {
        const errBanner = document.createElement("div");
        errBanner.className = "cp-error-banner";
        errBanner.textContent = cap.errorMessage || "Falha no processamento astrométrico.";
        main.appendChild(errBanner);
      }

      const sections = document.createElement("div");
      sections.className = "cp-sheet-sections";
      sections.innerHTML =
        this._buildSectionFileHtml(cap, vm) +
        this._buildSectionOpticsHtml(cap, vm) +
        this._buildSectionWcsHtml(cap, vm);
      main.appendChild(sections);

      const fieldChips = this._buildFieldChipsEl(vm);
      if (fieldChips) main.appendChild(fieldChips);

      const wcsDrawer = this._buildWcsDrawerEl(cap, vm);
      if (wcsDrawer) main.appendChild(wcsDrawer);

      sheet.appendChild(aside);
      sheet.appendChild(main);
      return sheet;
    }

    _reconcileTableView(content, items) {
      let wrap = content.querySelector(":scope > .cp-table-wrap");
      if (!wrap) {
        content.innerHTML = "";
        wrap = document.createElement("div");
        wrap.className = "cp-table-wrap";
        const table = document.createElement("table");
        table.className = "cp-table";
        table.innerHTML = this.isAdmin
          ? `
            <thead>
              <tr>
                <th>Preview</th>
                <th>Captura &amp; Data</th>
                <th>Status</th>
                <th>Camada</th>
                <th>Formato / Res.</th>
                <th>Exposição &amp; Óptica</th>
                <th>RA / Dec (J2000)</th>
                <th>FOV / Escala / Área</th>
                <th>Estrelas / RMS / WCS</th>
                <th>No Campo</th>
                <th>Ações</th>
              </tr>
            </thead>
            <tbody></tbody>
          `
          : `
            <thead>
              <tr>
                <th>Preview</th>
                <th>Captura &amp; Data</th>
                <th>Formato / Res.</th>
                <th>Exposição &amp; Óptica</th>
                <th>RA / Dec (J2000)</th>
                <th>FOV / Escala / Área</th>
                <th>Estrelas / RMS / WCS</th>
                <th>No Campo</th>
                <th>Ações</th>
              </tr>
            </thead>
            <tbody></tbody>
          `;
        wrap.appendChild(table);
        content.appendChild(wrap);
      }

      const tbody = wrap.querySelector("tbody");
      const colSpan = this.isAdmin ? 11 : 9;
      const nextIds = new Set();
      let cursor = tbody.firstChild;

      for (const cap of items) {
        const id = cap.captureId;
        nextIds.add(id);
        const sig = this._itemSignature(cap);
        let entry = this._nodeCache.get(id);
        if (!entry || entry.sig !== sig) {
          const { tr, wcsRow } = this._buildTableRowPair(cap, colSpan);
          if (entry && entry.el && entry.el.parentNode === tbody) {
            tbody.replaceChild(tr, entry.el);
            if (entry.wcsRow && entry.wcsRow.parentNode === tbody) {
              if (wcsRow) tbody.replaceChild(wcsRow, entry.wcsRow);
              else tbody.removeChild(entry.wcsRow);
            } else if (wcsRow) {
              tbody.insertBefore(wcsRow, tr.nextSibling);
            }
          }
          entry = { sig, el: tr, wcsRow };
          this._nodeCache.set(id, entry);
        }
        if (entry.el !== cursor) {
          tbody.insertBefore(entry.el, cursor);
        } else {
          cursor = cursor.nextSibling;
        }
        if (entry.wcsRow) {
          if (entry.wcsRow !== cursor) {
            tbody.insertBefore(entry.wcsRow, cursor);
          } else {
            cursor = cursor.nextSibling;
          }
        }
      }

      while (cursor) {
        const next = cursor.nextSibling;
        tbody.removeChild(cursor);
        cursor = next;
      }
      for (const id of Array.from(this._nodeCache.keys())) {
        if (!nextIds.has(id)) this._nodeCache.delete(id);
      }
    }

    _buildTableRowPair(cap, colSpan) {
      const vm = this._buildCaptureVm(cap);
      const tr = document.createElement("tr");
      if (cap.captureId === this.selectedCaptureId) tr.classList.add("is-selected");
      if (this.isAdmin && cap.isVisible === false) tr.classList.add("is-hidden-layer");

      const solveBadge =
        vm.solveKind === "BLIND"
          ? `<span class="cp-chip cp-chip-blind">BLIND</span>`
          : vm.solveKind === "GUIDED"
            ? `<span class="cp-chip cp-chip-guided">GUIDED</span>`
            : "";

      const captureCellHtml = `
        <div class="cp-tbl-name-col">
          <span class="cp-tbl-name" title="${escapeHtml(vm.displayName)}">${escapeHtml(vm.displayName)}</span>
          <div class="cp-tbl-sub">
            ${solveBadge}
            <span>${escapeHtml(vm.shortId)}</span>
            <span class="cp-source-chip ${vm.dateSourceClass}">${escapeHtml(vm.dateSourceLbl)}</span>
          </div>
          <div class="cp-tbl-subline">${escapeHtml(vm.capturedText)}</div>
          ${this.isAdmin && cap.status === "FAILED" ? `<div class="cp-tbl-err" title="${escapeHtml(cap.errorMessage || "Falha.")}">${escapeHtml(cap.errorMessage || "Falha.")}</div>` : ""}
        </div>
      `;

      const formatCellHtml = `
        <div class="cp-tbl-mono">${escapeHtml(vm.formatBits)}</div>
        <div class="cp-tbl-subline">${escapeHtml(vm.resText)}${vm.mpText ? ` (${escapeHtml(vm.mpText)})` : ""}</div>
        <div class="cp-tbl-subline">${escapeHtml(vm.sizeText)}</div>
      `;

      const opticsLine = [vm.apertureText, vm.focalText].filter((x) => x !== "--").join(" • ") || "--";
      const opticsCellHtml = `
        <div class="cp-tbl-mono">${escapeHtml(vm.expText)} ${vm.expBreakdown ? `(${escapeHtml(vm.expBreakdown)})` : ""}</div>
        <div class="cp-tbl-subline">${escapeHtml(vm.isoText)} • ${escapeHtml(opticsLine)}</div>
        <div class="cp-tbl-subline" title="${escapeHtml(vm.deviceText)}">${escapeHtml(vm.deviceText)}</div>
      `;

      const coordsCellHtml = vm.hasCoords
        ? `
          <div class="cp-tbl-mono">${escapeHtml(vm.raHms)}</div>
          <div class="cp-tbl-subline">${escapeHtml(vm.decDms)}</div>
          <div class="cp-tbl-subline">${escapeHtml(vm.hemisphere)}</div>
        `
        : `<span class="cp-tbl-subline">--</span>`;

      const fovCellHtml = vm.hasCoords
        ? `
          <div class="cp-tbl-mono">${escapeHtml(vm.fovShort)}</div>
          <div class="cp-tbl-subline">${escapeHtml(vm.scaleText)} • PA ${escapeHtml(vm.rotText)}</div>
          <div class="cp-tbl-subline">${escapeHtml(vm.areaText || "--")}</div>
        `
        : `<span class="cp-tbl-subline">--</span>`;

      const wcsCellHtml = vm.hasCoords
        ? `
          <div class="cp-tbl-mono">${escapeHtml(vm.starsText)} • RMS ${escapeHtml(vm.rmsArcText)}</div>
          <div class="cp-tbl-subline">${escapeHtml(vm.rmsPxText)} • ${escapeHtml(vm.projText)}</div>
          <div class="cp-tbl-subline">CRPIX ${escapeHtml(vm.crpixText)}</div>
        `
        : `<span class="cp-tbl-subline">--</span>`;

      if (this.isAdmin) {
        const layerHtml =
          cap.status === "COMPLETED"
            ? `
              <div class="cp-tbl-mono">#${escapeHtml(Number(cap.layerOrder ?? 0))} • ${escapeHtml(Math.round(Number(cap.opacity ?? 1) * 100))}%</div>
              <div class="cp-tbl-subline">Feather ${escapeHtml(Number(cap.featherPct ?? 8).toFixed(0))}%</div>
              <div class="cp-tbl-subline" style="color:${cap.isVisible === false ? "var(--warn)" : "var(--ok)"};">${cap.isVisible === false ? "Oculta" : "Visível"}</div>
            `
            : `<span class="cp-tbl-subline">--</span>`;

        tr.innerHTML = `
          <td><img class="cp-tbl-thumb" src="${vm.thumbUrl}" alt="${escapeHtml(vm.displayName)}" loading="lazy" decoding="async" /></td>
          <td>${captureCellHtml}</td>
          <td><span class="cp-status-badge cp-status-${escapeHtml(cap.status)}">${escapeHtml(cap.status)}</span></td>
          <td>${layerHtml}</td>
          <td>${formatCellHtml}</td>
          <td>${opticsCellHtml}</td>
          <td>${coordsCellHtml}</td>
          <td>${fovCellHtml}</td>
          <td>${wcsCellHtml}</td>
          <td class="cp-tbl-field-cell"></td>
          <td><div class="cp-tbl-actions"></div></td>
        `;
      } else {
        tr.innerHTML = `
          <td><img class="cp-tbl-thumb" src="${vm.thumbUrl}" alt="${escapeHtml(vm.displayName)}" loading="lazy" decoding="async" /></td>
          <td>${captureCellHtml}</td>
          <td>${formatCellHtml}</td>
          <td>${opticsCellHtml}</td>
          <td>${coordsCellHtml}</td>
          <td>${fovCellHtml}</td>
          <td>${wcsCellHtml}</td>
          <td class="cp-tbl-field-cell"></td>
          <td><div class="cp-tbl-actions"></div></td>
        `;
      }

      const thumbEl = tr.querySelector(".cp-tbl-thumb");
      thumbEl.addEventListener("error", () => {
        thumbEl.style.visibility = "hidden";
      });
      thumbEl.addEventListener("click", () => this.onOpenLightbox(cap));

      const fieldCell = tr.querySelector(".cp-tbl-field-cell");
      const { constellationsInField, objectsInField } = vm.fieldMatches;
      if (!constellationsInField.length && !objectsInField.length) {
        fieldCell.innerHTML = `<span class="cp-tbl-subline">--</span>`;
      } else {
        const chipsWrap = document.createElement("div");
        chipsWrap.className = "cp-field-tags";
        for (const conName of constellationsInField.slice(0, 3)) {
          const cBtn = document.createElement("button");
          cBtn.type = "button";
          cBtn.className = "cp-sky-chip is-const";
          cBtn.textContent = `✦ ${conName}`;
          cBtn.addEventListener("click", () => this._applySearchFilter(conName));
          chipsWrap.appendChild(cBtn);
        }
        for (const obj of objectsInField.slice(0, 4)) {
          const oBtn = document.createElement("button");
          oBtn.type = "button";
          oBtn.className = "cp-sky-chip is-dso";
          oBtn.title = `${obj.id} — ${obj.name}`;
          oBtn.textContent = obj.id;
          oBtn.addEventListener("click", () => this._applySearchFilter(obj.id || obj.name));
          chipsWrap.appendChild(oBtn);
        }
        fieldCell.appendChild(chipsWrap);
      }

      const actionsEl = tr.querySelector(".cp-tbl-actions");
      this._populateCaptureActions(actionsEl, cap);

      let wcsRow = null;
      if (vm.hasWcsDrawer) {
        const isOpen = this.expandedWcsIds.has(cap.captureId);
        const wcsBtn = document.createElement("button");
        wcsBtn.type = "button";
        wcsBtn.className = "cp-btn cp-btn-xs" + (isOpen ? " is-open" : "");
        wcsBtn.title = "Exibir Matriz CD e limites do footprint";
        wcsBtn.textContent = isOpen ? "▴ WCS" : "▾ WCS";

        wcsRow = document.createElement("tr");
        wcsRow.className = "cp-tbl-wcs-row" + (isOpen ? "" : " hidden");
        wcsRow.innerHTML = `<td colspan="${colSpan}"><div class="cp-wcs-drawer">${this._buildWcsMatrixInnerHtml(cap, vm)}</div></td>`;

        wcsBtn.addEventListener("click", () => {
          const nextOpen = !this.expandedWcsIds.has(cap.captureId);
          if (nextOpen) {
            this.expandedWcsIds.add(cap.captureId);
          } else {
            this.expandedWcsIds.delete(cap.captureId);
          }
          wcsBtn.textContent = nextOpen ? "▴ WCS" : "▾ WCS";
          wcsRow.classList.toggle("hidden", !nextOpen);
        });
        actionsEl.appendChild(wcsBtn);
      }

      return { tr, wcsRow };
    }

    _populateCaptureActions(actionsEl, cap) {
      if (!this.isAdmin) {
        const viewMapBtn = document.createElement("button");
        viewMapBtn.type = "button";
        viewMapBtn.className = "cp-btn cp-btn-sm";
        viewMapBtn.textContent = "🔭 Ver no Mapa";
        viewMapBtn.addEventListener("click", () => this.onViewOnMap(cap));
        actionsEl.appendChild(viewMapBtn);

        const zoomBtn = document.createElement("button");
        zoomBtn.type = "button";
        zoomBtn.className = "cp-btn cp-btn-sm";
        zoomBtn.textContent = "🔍 Ampliar";
        zoomBtn.addEventListener("click", () => this.onOpenLightbox(cap));
        actionsEl.appendChild(zoomBtn);
        return;
      }

      // Admin batch selection checkbox
      const chkLabel = document.createElement("label");
      chkLabel.className = "cp-bulk-chk";
      chkLabel.title = "Selecionar para exclusão em lote";
      const chk = document.createElement("input");
      chk.type = "checkbox";
      chk.checked = this.bulkSelectedIds.has(cap.captureId);
      chk.disabled = this.isBulkDeleting || this.deletingCaptureIds.has(cap.captureId);
      chk.addEventListener("change", (e) => {
        e.stopPropagation();
        if (chk.checked) {
          this.bulkSelectedIds.add(cap.captureId);
        } else {
          this.bulkSelectedIds.delete(cap.captureId);
        }
        this._clearBulkConfirm();
        const { items } = this._getFilteredAndSortedCaptures();
        const pageItems = this.showAll || items.length <= this.pageSize
          ? items
          : items.slice((this.currentPage - 1) * this.pageSize, this.currentPage * this.pageSize);
        this._renderBulkBar(pageItems);
      });
      chkLabel.appendChild(chk);
      chkLabel.appendChild(document.createTextNode(" Sel."));
      actionsEl.appendChild(chkLabel);

      // Admin actions
      if (cap.status === "COMPLETED") {
        const viewMapBtn = document.createElement("button");
        viewMapBtn.type = "button";
        viewMapBtn.className = "cp-btn cp-btn-sm";
        viewMapBtn.textContent = "🔭 Ver no Mapa";
        viewMapBtn.addEventListener("click", () => this.onViewOnMap(cap));
        actionsEl.appendChild(viewMapBtn);

        const layerBtn = document.createElement("button");
        layerBtn.type = "button";
        layerBtn.className = "cp-btn cp-btn-sm";
        layerBtn.title = "Configurar sobreposição, ordem e transparência";
        layerBtn.textContent = "⚙ Camada";
        layerBtn.addEventListener("click", () => this.onOpenLayerConfig(cap.captureId));
        actionsEl.appendChild(layerBtn);
      }

      const viewPhotoBtn = document.createElement("button");
      viewPhotoBtn.type = "button";
      viewPhotoBtn.className = "cp-btn cp-btn-sm";
      viewPhotoBtn.textContent = "🔍 Ver Foto";
      viewPhotoBtn.addEventListener("click", () => this.onOpenLightbox(cap));
      actionsEl.appendChild(viewPhotoBtn);

      const delBtn = document.createElement("button");
      delBtn.type = "button";
      delBtn.className = "cp-btn cp-btn-sm cp-btn-danger";
      delBtn.dataset.captureId = cap.captureId;
      delBtn.title = "Remover captura";

      const isDeleting = this.deletingCaptureIds.has(cap.captureId);
      const isConfirming = this.confirmDeleteTimers.has(cap.captureId);

      if (isDeleting) {
        delBtn.disabled = true;
        delBtn.textContent = "Excluindo...";
      } else if (isConfirming) {
        delBtn.classList.add("is-confirming");
        delBtn.textContent = "Confirmar?";
      } else {
        delBtn.textContent = "Excluir";
      }

      delBtn.addEventListener("click", (e) => {
        e.stopPropagation();
        if (this.deletingCaptureIds.has(cap.captureId)) return;

        if (!this.confirmDeleteTimers.has(cap.captureId)) {
          const cid = cap.captureId;
          const timerId = window.setTimeout(() => {
            this.confirmDeleteTimers.delete(cid);
            // Reset whichever live button currently represents this capture (survives DOM reconciliation)
            if (!this.deletingCaptureIds.has(cid) && this.containerEl) {
              const liveBtns = this.containerEl.querySelectorAll(".cp-btn-danger");
              for (const b of liveBtns) {
                if (b.dataset.captureId === cid) {
                  b.classList.remove("is-confirming");
                  b.textContent = "Excluir";
                }
              }
            }
          }, 4500);
          this.confirmDeleteTimers.set(cid, timerId);
          delBtn.classList.add("is-confirming");
          delBtn.textContent = "Confirmar?";
          return;
        }

        this._clearDeleteConfirmation(cap.captureId);
        delBtn.classList.remove("is-confirming");
        this.onDeleteCapture(cap, delBtn);
      });

      actionsEl.appendChild(delBtn);
    }
  }

  window.CapturesPageController = CapturesPageController;
})();
