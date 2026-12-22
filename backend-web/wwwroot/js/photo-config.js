(() => {
  const DEG2RAD = Math.PI / 180.0;
  const RAD2DEG = 180.0 / Math.PI;
  const PREVIEW_W = 540;
  const PREVIEW_H = 330;

  // Color palette for footprint borders inside the overlap preview
  const LAYER_COLORS = ["#38bdf8", "#f59e0b", "#22c55e", "#e879f9", "#fb7185", "#a3e635"];

  // Fast LUTs for IEC 61966-2-1 sRGB <-> Linear light (matches mosaic_builder.py)
  const SRGB_TO_LIN = new Float32Array(256);
  for (let i = 0; i < 256; i++) {
    const x = i / 255.0;
    SRGB_TO_LIN[i] = x <= 0.04045 ? x / 12.92 : Math.pow((x + 0.055) / 1.055, 2.4);
  }
  const LIN_LUT_SIZE = 4096;
  const LIN_TO_SRGB_U8 = new Uint8Array(LIN_LUT_SIZE + 1);
  for (let i = 0; i <= LIN_LUT_SIZE; i++) {
    const x = i / LIN_LUT_SIZE;
    const s = x <= 0.0031308 ? 12.92 * x : 1.055 * Math.pow(Math.max(x, 1e-7), 1.0 / 2.4) - 0.055;
    LIN_TO_SRGB_U8[i] = Math.max(0, Math.min(255, Math.round(s * 255.0)));
  }

  const SKY_BG_LIN = [SRGB_TO_LIN[5], SRGB_TO_LIN[7], SRGB_TO_LIN[12]];

  function escapeHtml(str) {
    return String(str ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function clamp(v, lo, hi) {
    return Math.max(lo, Math.min(hi, v));
  }

  function normRaDeg(ra) {
    return ((ra % 360.0) + 360.0) % 360.0;
  }

  function shortName(cap) {
    if (!cap) return "Foto";
    if (cap.imageFileName && !/^input\./i.test(cap.imageFileName)) {
      return cap.imageFileName;
    }
    return `Captura ${cap.captureId.slice(0, 8)}`;
  }

  function thumbUrlOf(cap) {
    return `/captures/${encodeURIComponent(cap.captureId)}/${encodeURIComponent(cap.previewFileName || "preview_stretched.jpg")}`;
  }

  function canonicalPairKey(idA, idB) {
    const a = String(idA || "").trim();
    const b = String(idB || "").trim();
    return a <= b ? `${a}|${b}` : `${b}|${a}`;
  }

  // --- Lightweight JS TanSipWcs + Equirectangular evaluator (mirrors astro-engine) ---
  function prepareWcs(raw) {
    if (String(raw.projection || "").toUpperCase() === "EQUIRECTANGULAR") {
      return {
        projection: "EQUIRECTANGULAR",
        mosaicWidth: Number(raw.mosaic_width) || 16384,
        mosaicHeight: Number(raw.mosaic_height) || 8192,
        cropX: Number(raw.crop_x) || 0,
        cropY: Number(raw.crop_y) || 0,
        width: Number(raw.image_width || raw.crop_w) || 16384,
        height: Number(raw.image_height || raw.crop_h) || 8192,
      };
    }
    const cd = raw.cd;
    const det = cd[0][0] * cd[1][1] - cd[0][1] * cd[1][0];
    if (!Number.isFinite(det) || Math.abs(det) < 1e-18) return null;
    const cdInv = [
      [cd[1][1] / det, -cd[0][1] / det],
      [-cd[1][0] / det, cd[0][0] / det],
    ];
    const ra0 = raw.crval_ra * DEG2RAD;
    const dec0 = raw.crval_dec * DEG2RAD;
    return {
      ra0,
      dec0,
      sinD0: Math.sin(dec0),
      cosD0: Math.cos(dec0),
      crpixX: raw.crpix_x,
      crpixY: raw.crpix_y,
      cdInv,
      width: raw.image_width,
      height: raw.image_height,
      aSip: Array.isArray(raw.a_sip) ? raw.a_sip : null,
      bSip: Array.isArray(raw.b_sip) ? raw.b_sip : null,
      sipNorm: raw.sip_norm && raw.sip_norm > 0 ? raw.sip_norm : 1.0,
    };
  }

  function evalSip(wcs, u, v) {
    const a = wcs.aSip;
    const b = wcs.bSip;
    if (!a || !b) return [0, 0];
    const un = u / wcs.sipNorm;
    const vn = v / wcs.sipNorm;
    const u2 = un * un;
    const uv = un * vn;
    const v2 = vn * vn;
    if (a.length >= 7 && b.length >= 7) {
      const u3 = u2 * un;
      const u2v = u2 * vn;
      const uv2 = un * v2;
      const v3 = v2 * vn;
      return [
        a[0] * u2 + a[1] * uv + a[2] * v2 + a[3] * u3 + a[4] * u2v + a[5] * uv2 + a[6] * v3,
        b[0] * u2 + b[1] * uv + b[2] * v2 + b[3] * u3 + b[4] * u2v + b[5] * uv2 + b[6] * v3,
      ];
    }
    return [
      a[0] * u2 + a[1] * uv + a[2] * v2,
      b[0] * u2 + b[1] * uv + b[2] * v2,
    ];
  }

  function wcsWorldToPixel(wcs, raRad, decRad, sinD, cosD) {
    if (wcs.projection === "EQUIRECTANGULAR") {
      let raDeg = (raRad * RAD2DEG) % 360.0;
      if (raDeg < 0) raDeg += 360.0;
      const decDeg = decRad * RAD2DEG;
      const mx = ((360.0 - raDeg) / 360.0) * wcs.mosaicWidth - 0.5;
      const my = ((90.0 - decDeg) / 180.0) * wcs.mosaicHeight - 0.5;
      const x = mx - wcs.cropX;
      const y = my - wcs.cropY;
      if (!Number.isFinite(x) || !Number.isFinite(y)) return null;
      if (x < 0 || x > wcs.width - 1 || y < 0 || y > wcs.height - 1) return null;
      return [x, y];
    }
    const dra = raRad - wcs.ra0;
    const cosDra = Math.cos(dra);
    const sinDra = Math.sin(dra);
    const dot = wcs.sinD0 * sinD + wcs.cosD0 * cosD * cosDra;
    if (dot <= 0.05) return null;

    const xiDeg = ((cosD * sinDra) / dot) * RAD2DEG;
    const etaDeg = ((wcs.cosD0 * sinD - wcs.sinD0 * cosD * cosDra) / dot) * RAD2DEG;

    const up = wcs.cdInv[0][0] * xiDeg + wcs.cdInv[0][1] * etaDeg;
    const vp = wcs.cdInv[1][0] * xiDeg + wcs.cdInv[1][1] * etaDeg;

    let u = up;
    let v = vp;
    if (wcs.aSip && wcs.bSip) {
      for (let it = 0; it < 4; it++) {
        const [du, dv] = evalSip(wcs, u, v);
        const nu = up - clamp(du, -200, 200);
        const nv = vp - clamp(dv, -200, 200);
        const step = Math.max(Math.abs(nu - u), Math.abs(nv - v));
        u = nu;
        v = nv;
        if (step < 1e-3) break;
      }
    }

    const x = u + wcs.crpixX;
    const y = v + wcs.crpixY;
    if (!Number.isFinite(x) || !Number.isFinite(y)) return null;
    if (x < 0 || x > wcs.width - 1 || y < 0 || y > wcs.height - 1) return null;
    return [x, y];
  }

  class PhotoConfigModal {
    constructor(opts) {
      this.getCaptures = opts.getCaptures;
      this.onLocateOnMap = opts.onLocateOnMap || null;
      this.onComparePair = opts.onComparePair || null;
      this.onApplied = opts.onApplied || null;
      this.onOverlapCountUpdate = opts.onOverlapCountUpdate || null;

      this.modal = document.getElementById("photoConfigModal");
      this.tabOverlapsBtn = document.getElementById("tabConfigOverlaps");
      this.tabLayersBtn = document.getElementById("tabConfigLayers");
      this.listContainer = document.getElementById("photoConfigList");
      this.previewCanvas = document.getElementById("overlapPreviewCanvas");
      this.previewCtx = this.previewCanvas.getContext("2d");
      this.previewTitle = document.getElementById("overlapPreviewTitle");
      this.previewSub = document.getElementById("overlapPreviewSub");
      this.previewLoading = document.getElementById("overlapPreviewLoading");
      this.controlsContainer = document.getElementById("overlapLayerControls");
      this.statusEl = document.getElementById("photoConfigStatus");
      this.btnComparePair = document.getElementById("btnCompareOverlapPair");
      this.btnSwapPair = document.getElementById("btnSwapOverlapPair");
      this.btnMarkResolved = document.getElementById("btnMarkOverlapResolved");
      this.btnLocateOverlap = document.getElementById("btnLocateOverlap");
      this.chkPreviewBorders = document.getElementById("chkPreviewBorders");
      this.btnPreviewZoomIn = document.getElementById("btnPreviewZoomIn");
      this.btnPreviewZoomOut = document.getElementById("btnPreviewZoomOut");
      this.btnPreviewZoomReset = document.getElementById("btnPreviewZoomReset");
      this.btnApply = document.getElementById("btnApplyPhotoConfig");
      this.btnReset = document.getElementById("btnResetPhotoConfig");

      this.isOpen = false;
      this.activeTab = "overlaps"; // "overlaps" | "layers"
      this.filterCaptureId = "";
      this.overlapsData = { pairs: [], groups: [], resolvedPairKeys: [] };
      this.resolvedPairKeys = new Set(); // canonical "idA|idB" keys already treated & hidden
      this.touchedPairKeys = new Set(); // pairs interacted with in this modal session -> auto-resolved on Apply
      this.showResolved = false; // treated combinations are hidden by default
      this.capturesById = new Map();
      this.orderedIds = []; // Top (index 0) -> Bottom (index N-1)
      this.draftMap = new Map(); // captureId -> { layerOrder, opacity, isVisible, featherPct }
      this.dirty = false;
      this.saving = false;

      // Active preview selection
      this.selection = null; // { kind: 'pair'|'group'|'single', captureIds, centerRa, centerDec, baseFovDeg, label, sublabel }
      this.previewZoom = 1.0;

      // Caches for fast real-time WCS warping
      this.wcsCache = new Map(); // captureId -> preparedWcs | null
      this.imgDataCache = new Map(); // captureId -> { width, height, data: Uint8ClampedArray } | null
      this.warpedCacheKey = "";
      this.warpedLayers = new Map(); // captureId -> { linR, linG, linB, edgeDistFrac }
      this.previewFrameToken = 0;

      // Drag-and-drop state
      this.draggedCaptureId = null;

      this._bindEvents();
    }

    _bindEvents() {
      document.getElementById("btnClosePhotoConfig").addEventListener("click", () => this.close());
      document.getElementById("btnCancelPhotoConfig").addEventListener("click", () => this.close());
      this.modal.addEventListener("click", (e) => {
        if (e.target === this.modal && !this.saving) this.close();
      });

      this.tabOverlapsBtn.addEventListener("click", () => {
        this.activeTab = "overlaps";
        this._renderTabs();
        this._renderLeftList();
      });
      this.tabLayersBtn.addEventListener("click", () => {
        this.activeTab = "layers";
        this._renderTabs();
        this._renderLeftList();
      });

      this.chkPreviewBorders.addEventListener("change", () => this._compositePreview());
      this.btnPreviewZoomIn.addEventListener("click", () => {
        this.previewZoom = clamp(this.previewZoom * 1.35, 0.7, 4.5);
        this._prepareAndRenderPreview();
      });
      this.btnPreviewZoomOut.addEventListener("click", () => {
        this.previewZoom = clamp(this.previewZoom / 1.35, 0.7, 4.5);
        this._prepareAndRenderPreview();
      });
      this.btnPreviewZoomReset.addEventListener("click", () => {
        this.previewZoom = 1.0;
        this._prepareAndRenderPreview();
      });

      if (this.btnComparePair) {
        this.btnComparePair.addEventListener("click", () => {
          if (!this.selection || this.selection.captureIds.length < 2 || !this.onComparePair) return;
          const sorted = this._sortByTopFirst(this.selection.captureIds);
          const capA = this.capturesById.get(sorted[0]);
          const capB = this.capturesById.get(sorted[1]);
          if (capA && capB) {
            this.close();
            this.onComparePair(capA, capB);
          }
        });
      }

      this.btnSwapPair.addEventListener("click", () => {
        if (!this.selection || this.selection.captureIds.length < 2) return;
        const sorted = this._sortByTopFirst(this.selection.captureIds);
        this._swapTwoLayers(sorted[0], sorted[1]);
      });

      if (this.btnMarkResolved) {
        this.btnMarkResolved.addEventListener("click", () => {
          if (!this.selection) return;
          const keys = this._pairKeysInSelection(this.selection);
          if (!keys.length) return;
          const allAlreadyResolved = keys.every((k) => this.resolvedPairKeys.has(k));
          if (allAlreadyResolved) {
            this._unresolvePairKeys(keys);
          } else {
            this._resolvePairKeys(keys);
          }
        });
      }

      this.btnLocateOverlap.addEventListener("click", () => {
        if (!this.selection || !this.onLocateOnMap) return;
        const { centerRa, centerDec, baseFovDeg } = this.selection;
        this.close();
        this.onLocateOnMap(centerRa, centerDec, baseFovDeg);
      });

      this.btnReset.addEventListener("click", () => {
        for (const id of this.orderedIds) {
          const d = this.draftMap.get(id);
          if (d) {
            d.opacity = 1.0;
            d.isVisible = true;
            d.featherPct = 8.0;
          }
        }
        this._markDirty(false);
        this._renderLeftList();
        this._renderControls();
        this._compositePreview();
      });

      this.btnApply.addEventListener("click", () => this._applyChanges());
    }

    async refreshOverlapBadge() {
      try {
        const res = await fetch("/api/captures/overlaps");
        if (!res.ok) return;
        const data = await res.json();
        this.overlapsData = data || { pairs: [], groups: [], resolvedPairKeys: [] };
        this.resolvedPairKeys = new Set(this.overlapsData.resolvedPairKeys || []);
        if (this.onOverlapCountUpdate) {
          const pendingCnt =
            typeof this.overlapsData.pendingCount === "number"
              ? this.overlapsData.pendingCount
              : (this.overlapsData.pairs || []).filter(
                  (p) => !this.resolvedPairKeys.has(canonicalPairKey(p.captureIdA, p.captureIdB))
                ).length;
          this.onOverlapCountUpdate(pendingCnt);
        }
      } catch {
        // Ignore silent badge refresh error
      }
    }

    _getPendingPairs() {
      return (this.overlapsData.pairs || []).filter(
        (p) => !this.resolvedPairKeys.has(canonicalPairKey(p.captureIdA, p.captureIdB))
      );
    }

    _getResolvedPairs() {
      return (this.overlapsData.pairs || []).filter((p) =>
        this.resolvedPairKeys.has(canonicalPairKey(p.captureIdA, p.captureIdB))
      );
    }

    _computeGroupsFromPairs(pairs) {
      if (!pairs.length) return [];
      const adj = new Map();
      const pairByKey = new Map();
      for (const p of pairs) {
        if (!adj.has(p.captureIdA)) adj.set(p.captureIdA, new Set());
        if (!adj.has(p.captureIdB)) adj.set(p.captureIdB, new Set());
        adj.get(p.captureIdA).add(p.captureIdB);
        adj.get(p.captureIdB).add(p.captureIdA);
        pairByKey.set(canonicalPairKey(p.captureIdA, p.captureIdB), p);
      }

      const visited = new Set();
      const groups = [];
      let gid = 1;
      for (const cid of this.orderedIds) {
        if (visited.has(cid) || !adj.has(cid)) continue;
        const comp = [];
        const q = [cid];
        visited.add(cid);
        while (q.length) {
          const cur = q.shift();
          comp.push(cur);
          for (const nb of adj.get(cur) || []) {
            if (!visited.has(nb)) {
              visited.add(nb);
              q.push(nb);
            }
          }
        }
        if (comp.length >= 3) {
          // Reuse center/FOV from server group if matching, else average from member pairs
          let sumX = 0, sumY = 0, sumZ = 0, maxFov = 75.0;
          for (let i = 0; i < comp.length; i++) {
            for (let j = i + 1; j < comp.length; j++) {
              const mp = pairByKey.get(canonicalPairKey(comp[i], comp[j]));
              if (mp) {
                const r = mp.overlapCenterRa * DEG2RAD;
                const d = mp.overlapCenterDec * DEG2RAD;
                sumX += Math.cos(d) * Math.cos(r);
                sumY += Math.cos(d) * Math.sin(r);
                sumZ += Math.sin(d);
                if (mp.combinedFovDeg && mp.combinedFovDeg > maxFov) maxFov = mp.combinedFovDeg;
              }
            }
          }
          const norm = Math.hypot(sumX, sumY, sumZ) || 1.0;
          const centerRa = normRaDeg(Math.atan2(sumY / norm, sumX / norm) * RAD2DEG);
          const centerDec = Math.asin(clamp(sumZ / norm, -1, 1)) * RAD2DEG;
          groups.push({
            groupId: gid++,
            captureIds: comp,
            centerRa,
            centerDec,
            combinedFovDeg: Math.min(145.0, maxFov * 1.05),
          });
        }
      }
      groups.sort((a, b) => b.captureIds.length - a.captureIds.length);
      return groups;
    }

    _pairKeysInSelection(sel) {
      if (!sel) return [];
      if (sel.kind === "pair" && sel.pair) {
        return [canonicalPairKey(sel.pair.captureIdA, sel.pair.captureIdB)];
      }
      if (sel.captureIds && sel.captureIds.length >= 2) {
        const idSet = new Set(sel.captureIds);
        return (this.overlapsData.pairs || [])
          .filter((p) => idSet.has(p.captureIdA) && idSet.has(p.captureIdB))
          .map((p) => canonicalPairKey(p.captureIdA, p.captureIdB));
      }
      return [];
    }

    _recordSelectionTouched() {
      if (!this.selection) return;
      for (const k of this._pairKeysInSelection(this.selection)) {
        this.touchedPairKeys.add(k);
      }
    }

    _notifyPendingBadge() {
      if (this.onOverlapCountUpdate) {
        this.onOverlapCountUpdate(this._getPendingPairs().length);
      }
    }

    async _resolvePairKeys(pairKeys) {
      const unique = Array.from(new Set((pairKeys || []).filter(Boolean)));
      if (!unique.length) return;
      try {
        const res = await fetch("/api/captures/overlaps/resolve", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ pairKeys: unique }),
        });
        if (!res.ok) {
          this.statusEl.textContent = "Falha ao marcar combinação como tratada.";
          return;
        }
      } catch (err) {
        this.statusEl.textContent = `Falha de rede ao marcar combinação: ${err.message || err}`;
        return;
      }

      for (const k of unique) {
        this.resolvedPairKeys.add(k);
        this.touchedPairKeys.delete(k);
      }
      this._renderTabs();
      this._notifyPendingBadge();
      this._advanceAfterResolve();

      const remaining = this._getPendingPairs().length;
      if (remaining > 0) {
        this.statusEl.textContent = `Combinação marcada como tratada e ocultada! Restam ${remaining} sobreposição(ões) pendente(s).`;
      } else {
        this.statusEl.textContent = "Todas as sobreposições foram tratadas e ocultadas!";
      }
    }

    async _unresolvePairKeys(pairKeys) {
      const unique = Array.from(new Set((pairKeys || []).filter(Boolean)));
      if (!unique.length) return;
      try {
        const res = await fetch("/api/captures/overlaps/unresolve", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ pairKeys: unique }),
        });
        if (!res.ok) {
          this.statusEl.textContent = "Falha ao reabrir combinação.";
          return;
        }
      } catch (err) {
        this.statusEl.textContent = `Falha de rede ao reabrir combinação: ${err.message || err}`;
        return;
      }

      for (const k of unique) {
        this.resolvedPairKeys.delete(k);
      }
      this._renderTabs();
      this._notifyPendingBadge();
      this._renderLeftList();
      this._renderControls();
      this.statusEl.textContent = "Combinação reaberta na lista de sobreposições pendentes.";
    }

    _advanceAfterResolve() {
      if (this.showResolved) {
        this._renderLeftList();
        this._renderControls();
        return;
      }
      const pending = this._getPendingPairs();
      const filtered = this.filterCaptureId
        ? pending.filter((p) => p.captureIdA === this.filterCaptureId || p.captureIdB === this.filterCaptureId)
        : pending;

      if (filtered.length > 0) {
        this._selectPair(filtered[0]);
      } else if (pending.length > 0) {
        this.filterCaptureId = "";
        this._selectPair(pending[0]);
      } else {
        this.filterCaptureId = "";
        this.selection = null;
        this._renderLeftList();
        this._renderEmptyPreview(
          "Todas as sobreposições foram tratadas!",
          "Novas combinações aparecerão aqui automaticamente ao importar mais fotos."
        );
      }
    }

    async open(target = null) {
      let focusCaptureId = null;
      let requestedIds = null;
      if (Array.isArray(target)) {
        requestedIds = target.filter((id) => typeof id === "string" && id.trim());
      } else if (target && typeof target === "object" && Array.isArray(target.captureIds)) {
        requestedIds = target.captureIds.filter((id) => typeof id === "string" && id.trim());
      } else if (typeof target === "string" && target.trim()) {
        focusCaptureId = target.trim();
      }

      this.isOpen = true;
      this.dirty = false;
      this.saving = false;
      this.previewZoom = 1.0;
      this.touchedPairKeys = new Set();
      this.showResolved = false;
      this.modal.classList.remove("hidden");
      this.statusEl.textContent = "Analisando sobreposições astrométricas...";

      const completed = (this.getCaptures() || []).filter((c) => c.status === "COMPLETED");
      this.capturesById = new Map(completed.map((c) => [c.captureId, c]));

      // Sort Top (highest layerOrder) -> Bottom (lowest layerOrder)
      const sorted = [...completed].sort((a, b) => {
        const loA = a.layerOrder ?? 0;
        const loB = b.layerOrder ?? 0;
        if (loB !== loA) return loB - loA;
        return String(b.createdUtc || "").localeCompare(String(a.createdUtc || ""));
      });

      this.orderedIds = sorted.map((c) => c.captureId);
      this.draftMap = new Map();
      const total = this.orderedIds.length;
      this.orderedIds.forEach((id, idx) => {
        const c = this.capturesById.get(id);
        this.draftMap.set(id, {
          captureId: id,
          layerOrder: total - idx,
          opacity: c.opacity != null ? clamp(Number(c.opacity), 0, 1) : 1.0,
          isVisible: c.isVisible !== false,
          featherPct: c.featherPct != null ? clamp(Number(c.featherPct), 0, 30) : 8.0,
        });
      });

      try {
        const res = await fetch("/api/captures/overlaps");
        if (res.ok) {
          this.overlapsData = await res.json();
        } else {
          this.overlapsData = { pairs: [], groups: [], resolvedPairKeys: [] };
        }
      } catch {
        this.overlapsData = { pairs: [], groups: [], resolvedPairKeys: [] };
      }

      // Filter overlaps to captures present in capturesById
      const validPairs = (this.overlapsData.pairs || []).filter(
        (p) => this.capturesById.has(p.captureIdA) && this.capturesById.has(p.captureIdB)
      );
      const validGroups = (this.overlapsData.groups || [])
        .map((g) => ({
          ...g,
          captureIds: (g.captureIds || []).filter((id) => this.capturesById.has(id)),
        }))
        .filter((g) => g.captureIds.length >= 2);
      const validKeySet = new Set(validPairs.map((p) => canonicalPairKey(p.captureIdA, p.captureIdB)));
      this.resolvedPairKeys = new Set(
        (this.overlapsData.resolvedPairKeys || []).filter((k) => validKeySet.has(k))
      );
      this.overlapsData = { pairs: validPairs, groups: validGroups };

      const pendingPairs = this._getPendingPairs();
      const resolvedCnt = this.resolvedPairKeys.size;
      this._notifyPendingBadge();

      const validRequestedIds = requestedIds
        ? Array.from(new Set(requestedIds.filter((id) => this.capturesById.has(id))))
        : [];

      if (validRequestedIds.length > 0) {
        this.filterCaptureId = "";
        this._updateDirtyUI();
        this._selectCustomSet(validRequestedIds);
        this.statusEl.textContent =
          validRequestedIds.length === 1
            ? `Editando camada selecionada no mapa (${shortName(this.capturesById.get(validRequestedIds[0]))}).`
            : `${validRequestedIds.length} foto(s) selecionada(s) manualmente no mapa.`;
        return;
      }

      this.activeTab = pendingPairs.length > 0 || resolvedCnt > 0 ? "overlaps" : "layers";
      this._renderTabs();
      this._updateDirtyUI();

      // Auto-select initial pending overlap pair or capture
      this.filterCaptureId = focusCaptureId && this.capturesById.has(focusCaptureId) ? focusCaptureId : "";
      if (focusCaptureId && this.capturesById.has(focusCaptureId)) {
        const matchPending = pendingPairs.find((p) => p.captureIdA === focusCaptureId || p.captureIdB === focusCaptureId);
        if (matchPending) {
          this._selectPair(matchPending);
        } else {
          const matchAny = validPairs.find((p) => p.captureIdA === focusCaptureId || p.captureIdB === focusCaptureId);
          if (matchAny) {
            this.showResolved = true;
            this._selectPair(matchAny);
          } else {
            this._selectSingle(focusCaptureId);
          }
        }
      } else if (pendingPairs.length > 0) {
        this._selectPair(pendingPairs[0]);
      } else if (resolvedCnt > 0) {
        this.selection = null;
        this._renderEmptyPreview(
          "Todas as sobreposições foram tratadas!",
          "Novas combinações aparecerão aqui automaticamente ao importar mais fotos."
        );
      } else if (this.orderedIds.length > 0) {
        this._selectSingle(this.orderedIds[0]);
      } else {
        this.selection = null;
        this._renderEmptyPreview();
      }

      this._renderLeftList();
      if (pendingPairs.length > 0) {
        const extra = resolvedCnt > 0 ? ` (${resolvedCnt} já tratada(s) e oculta(s))` : "";
        this.statusEl.textContent = `${pendingPairs.length} sobreposição(ões) pendente(s) em ${completed.length} foto(s)${extra}.`;
      } else if (resolvedCnt > 0) {
        this.statusEl.textContent = `Todas as ${resolvedCnt} sobreposição(ões) já foram tratadas e ocultadas.`;
      } else {
        this.statusEl.textContent = `${completed.length} foto(s) integrada(s). Nenhuma sobreposição detectada ainda.`;
      }
    }

    close() {
      if (this.saving) return;
      this.isOpen = false;
      this.modal.classList.add("hidden");
    }

    _syncOrderNumbers() {
      const n = this.orderedIds.length;
      this.orderedIds.forEach((id, idx) => {
        const d = this.draftMap.get(id);
        if (d) d.layerOrder = n - idx;
      });
    }

    _sortByTopFirst(ids) {
      return [...ids].sort((a, b) => {
        const oa = this.draftMap.get(a)?.layerOrder ?? 0;
        const ob = this.draftMap.get(b)?.layerOrder ?? 0;
        return ob - oa;
      });
    }

    _markDirty(trackSelection = true) {
      this.dirty = true;
      if (trackSelection) this._recordSelectionTouched();
      this._updateDirtyUI();
    }

    _updateDirtyUI() {
      this.btnApply.disabled = this.saving || this.orderedIds.length === 0;
      if (this.dirty && !this.saving) {
        this.statusEl.textContent = "Alterações pendentes — clique em \"Aplicar no Mosaico\" para gravar e ocultar combinações tratadas.";
      }
    }

    _swapTwoLayers(idA, idB) {
      const iA = this.orderedIds.indexOf(idA);
      const iB = this.orderedIds.indexOf(idB);
      if (iA < 0 || iB < 0 || iA === iB) return;
      this.orderedIds[iA] = idB;
      this.orderedIds[iB] = idA;
      this.touchedPairKeys.add(canonicalPairKey(idA, idB));
      this._syncOrderNumbers();
      this._markDirty();
      this._renderLeftList();
      this._renderControls();
      this._compositePreview();
    }

    _moveLayerRelative(id, delta, scopeIds = null) {
      if (scopeIds && scopeIds.length >= 2) {
        const sortedScope = this._sortByTopFirst(scopeIds);
        const pos = sortedScope.indexOf(id);
        const targetPos = pos + delta;
        if (pos < 0 || targetPos < 0 || targetPos >= sortedScope.length) return;
        this._swapTwoLayers(sortedScope[pos], sortedScope[targetPos]);
        return;
      }
      const idx = this.orderedIds.indexOf(id);
      const target = idx + delta;
      if (idx < 0 || target < 0 || target >= this.orderedIds.length) return;
      const tmp = this.orderedIds[idx];
      this.orderedIds[idx] = this.orderedIds[target];
      this.orderedIds[target] = tmp;
      this._syncOrderNumbers();
      this._markDirty();
      this._renderLeftList();
      this._renderControls();
      this._compositePreview();
    }

    _bringLayerToTop(id, scopeIds = null) {
      if (scopeIds && scopeIds.length >= 2) {
        const sortedScope = this._sortByTopFirst(scopeIds);
        const topId = sortedScope[0];
        if (topId === id) return;
        const curIdx = this.orderedIds.indexOf(id);
        const topIdx = this.orderedIds.indexOf(topId);
        if (curIdx < 0 || topIdx < 0) return;
        this.orderedIds.splice(curIdx, 1);
        const insertAt = this.orderedIds.indexOf(topId);
        this.orderedIds.splice(Math.max(0, insertAt), 0, id);
      } else {
        const curIdx = this.orderedIds.indexOf(id);
        if (curIdx <= 0) return;
        this.orderedIds.splice(curIdx, 1);
        this.orderedIds.unshift(id);
      }
      this._syncOrderNumbers();
      this._markDirty();
      this._renderLeftList();
      this._renderControls();
      this._compositePreview();
    }

    _renderTabs() {
      const pendingCnt = this._getPendingPairs().length;
      const totalCnt = this.orderedIds.length;
      this.tabOverlapsBtn.textContent = `Sobreposições (${pendingCnt})`;
      this.tabLayersBtn.textContent = `Ordem das Camadas (${totalCnt})`;
      this.tabOverlapsBtn.classList.toggle("active", this.activeTab === "overlaps");
      this.tabLayersBtn.classList.toggle("active", this.activeTab === "layers");
    }

    _overlapPartnersOf(captureId) {
      const partners = new Set();
      for (const p of this.overlapsData.pairs || []) {
        if (p.captureIdA === captureId) partners.add(p.captureIdB);
        else if (p.captureIdB === captureId) partners.add(p.captureIdA);
      }
      return Array.from(partners);
    }

    _selectPair(pair) {
      this.previewZoom = 1.0;
      const ids = [pair.captureIdA, pair.captureIdB];
      this.selection = {
        kind: "pair",
        key: `pair:${[pair.captureIdA, pair.captureIdB].sort().join("|")}`,
        pair,
        captureIds: ids,
        centerRa: pair.overlapCenterRa,
        centerDec: pair.overlapCenterDec,
        baseFovDeg: pair.combinedFovDeg || 75.0,
      };
      this._renderLeftList();
      this._renderControls();
      this._prepareAndRenderPreview();
    }

    _selectGroup(group) {
      this.previewZoom = 1.0;
      this.selection = {
        kind: "group",
        key: `group:${group.groupId}`,
        group,
        captureIds: [...group.captureIds],
        centerRa: group.centerRa,
        centerDec: group.centerDec,
        baseFovDeg: group.combinedFovDeg || 90.0,
      };
      this._renderLeftList();
      this._renderControls();
      this._prepareAndRenderPreview();
    }

    _selectSingle(captureId) {
      this.previewZoom = 1.0;
      const cap = this.capturesById.get(captureId);
      if (!cap) return;
      const partners = this._overlapPartnersOf(captureId);
      const ids = [captureId, ...partners];
      const fov = Math.max(25, Math.min(130, Math.max(cap.solvedFovHorizontalDeg || 65, cap.solvedFovVerticalDeg || 65) * 1.25));
      this.selection = {
        kind: partners.length ? "group" : "single",
        key: `single:${captureId}`,
        captureIds: ids,
        centerRa: cap.solvedRaDeg ?? 180,
        centerDec: cap.solvedDecDeg ?? 0,
        baseFovDeg: fov,
      };
      this._renderLeftList();
      this._renderControls();
      this._prepareAndRenderPreview();
    }

    _selectCustomSet(captureIds) {
      const ids = Array.from(new Set((captureIds || []).filter((id) => this.capturesById.has(id))));
      if (!ids.length) return;

      if (ids.length === 1) {
        this.activeTab = "layers";
        this._renderTabs();
        this._selectSingle(ids[0]);
        return;
      }

      if (ids.length === 2) {
        const key = canonicalPairKey(ids[0], ids[1]);
        const matchPair = (this.overlapsData.pairs || []).find(
          (p) => canonicalPairKey(p.captureIdA, p.captureIdB) === key
        );
        if (matchPair) {
          if (this.resolvedPairKeys.has(key)) {
            this.showResolved = true;
          }
          this.activeTab = "overlaps";
          this._renderTabs();
          this._selectPair(matchPair);
          return;
        }
      }

      // Compute spherical centroid and bounding FOV across the selected captures
      let sumX = 0;
      let sumY = 0;
      let sumZ = 0;
      const unitCenters = [];
      for (const id of ids) {
        const cap = this.capturesById.get(id);
        const ra = Number(cap?.solvedRaDeg);
        const dec = Number(cap?.solvedDecDeg);
        if (!Number.isFinite(ra) || !Number.isFinite(dec)) continue;
        const rRad = ra * DEG2RAD;
        const dRad = dec * DEG2RAD;
        const vx = Math.cos(dRad) * Math.cos(rRad);
        const vy = Math.cos(dRad) * Math.sin(rRad);
        const vz = Math.sin(dRad);
        sumX += vx;
        sumY += vy;
        sumZ += vz;
        unitCenters.push({ cap, vec: [vx, vy, vz] });
      }

      const norm = Math.hypot(sumX, sumY, sumZ) || 1.0;
      const cVec = [sumX / norm, sumY / norm, sumZ / norm];
      const centerRa = unitCenters.length ? normRaDeg(Math.atan2(cVec[1], cVec[0]) * RAD2DEG) : 180.0;
      const centerDec = unitCenters.length ? Math.asin(clamp(cVec[2], -1, 1)) * RAD2DEG : 0.0;

      let maxSpanDeg = 45.0;
      for (const item of unitCenters) {
        const dot = clamp(item.vec[0] * cVec[0] + item.vec[1] * cVec[1] + item.vec[2] * cVec[2], -1, 1);
        const sepDeg = Math.acos(dot) * RAD2DEG;
        const capFov = Math.max(item.cap.solvedFovHorizontalDeg || 45, item.cap.solvedFovVerticalDeg || 45);
        const span = sepDeg * 2.0 + capFov;
        if (span > maxSpanDeg) maxSpanDeg = span;
      }

      this.previewZoom = 1.0;
      this.activeTab = "layers";
      this._renderTabs();
      this.selection = {
        kind: "custom",
        key: `custom:${[...ids].sort().join("|")}`,
        captureIds: ids,
        centerRa,
        centerDec,
        baseFovDeg: clamp(maxSpanDeg * 1.12, 25.0, 138.0),
      };
      this._renderLeftList();
      this._renderControls();
      this._prepareAndRenderPreview();
    }

    _renderLeftList() {
      const container = this.listContainer;
      container.innerHTML = "";

      if (this.activeTab === "overlaps") {
        const allPairs = this.overlapsData.pairs || [];
        const pendingPairs = this._getPendingPairs();
        const resolvedPairs = this._getResolvedPairs();
        const visiblePool = this.showResolved ? allPairs : pendingPairs;
        const groups = this._computeGroupsFromPairs(visiblePool);

        if (!allPairs.length) {
          container.innerHTML = `
            <div class="empty-state">
              Nenhuma sobreposição detectada entre as fotos integradas.<br/><br/>
              Você ainda pode ajustar opacidade e visibilidade individual na aba <strong>Ordem das Camadas</strong>.
            </div>`;
          return;
        }

        // Banner showing hidden treated count & toggle to inspect/reopen if ever needed
        if (resolvedPairs.length > 0) {
          const bar = document.createElement("div");
          bar.className = "overlap-resolved-bar";
          bar.innerHTML = `
            <span><strong>${resolvedPairs.length}</strong> tratada(s) ${this.showResolved ? "exibida(s)" : "oculta(s)"}</span>
            <button type="button" class="btn-mini btn-toggle-resolved">
              ${this.showResolved ? "Ocultar tratadas" : "Mostrar tratadas"}
            </button>
          `;
          bar.querySelector(".btn-toggle-resolved").addEventListener("click", () => {
            this.showResolved = !this.showResolved;
            this._renderLeftList();
            if (!this.showResolved && this.selection) {
              const keys = this._pairKeysInSelection(this.selection);
              if (keys.length && keys.every((k) => this.resolvedPairKeys.has(k))) {
                this._advanceAfterResolve();
              }
            }
          });
          container.appendChild(bar);
        }

        if (!visiblePool.length) {
          const doneBox = document.createElement("div");
          doneBox.className = "empty-state empty-state-ok";
          doneBox.innerHTML = `
            <span class="ok-check">✓</span>
            <strong>Todas as ${resolvedPairs.length} sobreposição(ões) foram tratadas!</strong>
            <span>Elas ficam ocultas automaticamente para manter a lista limpa. Novas combinações aparecerão aqui quando você importar mais fotos.</span>
          `;
          container.appendChild(doneBox);
          return;
        }

        // Filter dropdown so large mosaics can focus on a single photo with pending overlaps instantly
        const filterWrap = document.createElement("div");
        filterWrap.className = "overlap-filter-row";
        const sel = document.createElement("select");
        sel.className = "overlap-filter-select";
        const optAll = document.createElement("option");
        optAll.value = "";
        optAll.textContent = this.showResolved
          ? `Todas as sobreposições (${visiblePool.length} pares)`
          : `Sobreposições pendentes (${visiblePool.length} pares)`;
        sel.appendChild(optAll);
        for (const cid of this.orderedIds) {
          const cnt = visiblePool.filter((p) => p.captureIdA === cid || p.captureIdB === cid).length;
          if (cnt === 0) continue;
          const cap = this.capturesById.get(cid);
          const opt = document.createElement("option");
          opt.value = cid;
          opt.textContent = `${shortName(cap)} (${cnt} sobrep.)`;
          if (cid === this.filterCaptureId) opt.selected = true;
          sel.appendChild(opt);
        }
        sel.addEventListener("change", () => {
          this.filterCaptureId = sel.value;
          this._renderLeftList();
        });
        filterWrap.appendChild(sel);
        container.appendChild(filterWrap);

        const pairs = this.filterCaptureId
          ? visiblePool.filter((p) => p.captureIdA === this.filterCaptureId || p.captureIdB === this.filterCaptureId)
          : visiblePool;

        if (groups.length > 0 && !this.filterCaptureId) {
          const grpHeader = document.createElement("div");
          grpHeader.className = "config-section-label";
          grpHeader.textContent = "Grupos de Múltiplas Sobreposições";
          container.appendChild(grpHeader);

          const grpRow = document.createElement("div");
          grpRow.className = "overlap-groups-row";
          for (const g of groups) {
            const btn = document.createElement("button");
            btn.type = "button";
            const isSel = this.selection?.key === `group:${g.groupId}`;
            btn.className = "group-chip" + (isSel ? " active" : "");
            btn.textContent = `Grupo #${g.groupId} (${g.captureIds.length} fotos)`;
            btn.addEventListener("click", () => this._selectGroup(g));
            grpRow.appendChild(btn);
          }
          container.appendChild(grpRow);
        }

        const pairHeader = document.createElement("div");
        pairHeader.className = "config-section-label";
        pairHeader.textContent = this.showResolved
          ? `Combinações (${pairs.length})`
          : `Combinações Pendentes (${pairs.length})`;
        container.appendChild(pairHeader);

        for (const p of pairs) {
          const [topId, botId] = this._sortByTopFirst([p.captureIdA, p.captureIdB]);
          const topCap = this.capturesById.get(topId);
          const botCap = this.capturesById.get(botId);
          const topDraft = this.draftMap.get(topId);
          const botDraft = this.draftMap.get(botId);
          if (!topCap || !botCap) continue;

          const canonKey = canonicalPairKey(p.captureIdA, p.captureIdB);
          const isResolved = this.resolvedPairKeys.has(canonKey);
          const pairKey = `pair:${canonKey}`;
          const isSel = this.selection?.key === pairKey;
          const topOpacityPct = Math.round((topDraft?.opacity ?? 1) * 100);
          const topHidden = topDraft?.isVisible === false;
          const botHidden = botDraft?.isVisible === false;

          const card = document.createElement("div");
          card.className =
            "overlap-pair-card" +
            (isSel ? " selected" : "") +
            (isResolved ? " is-resolved" : "");
          card.innerHTML = `
            <div class="pair-thumbs">
              <img class="pair-thumb pair-thumb-bot" src="${thumbUrlOf(botCap)}" alt="" />
              <img class="pair-thumb pair-thumb-top" src="${thumbUrlOf(topCap)}" alt="" />
            </div>
            <div class="pair-info">
              <div class="pair-row-top">
                <span class="pair-badge-pct">${p.maxOverlapPct.toFixed(0)}% sobrep.</span>
                <div class="pair-card-actions">
                  ${isResolved ? `<span class="pair-badge-resolved">✓ Tratada</span>` : ""}
                  <button type="button" class="btn-mini btn-inline-swap" title="Trocar qual foto fica por cima">⇅</button>
                  <button type="button" class="btn-mini ${isResolved ? "btn-inline-reopen" : "btn-inline-resolve"}" title="${isResolved ? "Reabrir combinação na lista pendente" : "Marcar como tratada e ocultar da lista"}">${isResolved ? "↺ Reabrir" : "✓ Tratada"}</button>
                </div>
              </div>
              <div class="pair-layer-line">
                <span class="role-tag role-top">POR CIMA</span>
                <span class="pair-name ${topHidden ? "is-muted-strike" : ""}" title="${escapeHtml(shortName(topCap))}">${escapeHtml(shortName(topCap))}</span>
                <span class="pair-op-tag">${topHidden ? "Oculta" : `${topOpacityPct}%`}</span>
              </div>
              <div class="pair-layer-line">
                <span class="role-tag role-bot">POR BAIXO</span>
                <span class="pair-name ${botHidden ? "is-muted-strike" : ""}" title="${escapeHtml(shortName(botCap))}">${escapeHtml(shortName(botCap))}</span>
              </div>
            </div>
          `;

          card.addEventListener("click", (e) => {
            if (e.target.closest("button")) return;
            this._selectPair(p);
          });
          card.querySelector(".btn-inline-swap").addEventListener("click", (e) => {
            e.stopPropagation();
            this._selectPair(p);
            this._swapTwoLayers(topId, botId);
          });
          const resBtn = card.querySelector(".btn-inline-resolve, .btn-inline-reopen");
          resBtn.addEventListener("click", (e) => {
            e.stopPropagation();
            if (isResolved) {
              this._unresolvePairKeys([canonKey]);
            } else {
              this._resolvePairKeys([canonKey]);
            }
          });
          container.appendChild(card);
        }
        return;
      }

      // Tab 2: Global Layers Stack (Top -> Bottom) with Drag-and-Drop
      if (!this.orderedIds.length) {
        container.innerHTML = '<div class="empty-state">Nenhuma foto concluída disponível.</div>';
        return;
      }

      const hint = document.createElement("div");
      hint.className = "config-section-label";
      hint.textContent = "Arraste ou use as setas • Topo fica por cima";
      container.appendChild(hint);

      this.orderedIds.forEach((cid, idx) => {
        const cap = this.capturesById.get(cid);
        const draft = this.draftMap.get(cid);
        if (!cap || !draft) return;

        const partners = this._overlapPartnersOf(cid);
        const opPct = Math.round(draft.opacity * 100);
        const isSel = this.selection?.captureIds?.includes(cid);

        const row = document.createElement("div");
        row.className = "global-layer-row" + (isSel ? " selected" : "") + (!draft.isVisible ? " layer-hidden" : "");
        row.draggable = true;
        row.dataset.captureId = cid;

        row.innerHTML = `
          <div class="layer-drag-handle" title="Arrastar para reordenar">⋮⋮</div>
          <span class="layer-rank">#${idx + 1}</span>
          <img class="layer-mini-thumb" src="${thumbUrlOf(cap)}" alt="" />
          <div class="layer-row-body">
            <div class="layer-row-head">
              <span class="layer-row-name" title="${escapeHtml(shortName(cap))}">${escapeHtml(shortName(cap))}</span>
              ${partners.length ? `<span class="overlap-mini-pill">${partners.length} sobrep.</span>` : ""}
            </div>
            <div class="layer-row-slider">
              <input type="range" min="0" max="100" step="1" value="${opPct}" class="inline-op-slider" />
              <span class="inline-op-val">${opPct}%</span>
            </div>
          </div>
          <div class="layer-row-btns">
            <button type="button" class="btn-mini btn-vis" title="${draft.isVisible ? "Ocultar foto" : "Mostrar foto"}">${draft.isVisible ? "👁" : "🚫"}</button>
            <button type="button" class="btn-mini btn-up" title="Subir camada" ${idx === 0 ? "disabled" : ""}>▲</button>
            <button type="button" class="btn-mini btn-down" title="Descer camada" ${idx === this.orderedIds.length - 1 ? "disabled" : ""}>▼</button>
          </div>
        `;

        row.addEventListener("click", (e) => {
          if (e.target.closest("button") || e.target.closest("input")) return;
          this._selectSingle(cid);
        });

        const slider = row.querySelector(".inline-op-slider");
        const valSpan = row.querySelector(".inline-op-val");
        slider.addEventListener("input", () => {
          const v = Number(slider.value);
          draft.opacity = v / 100.0;
          valSpan.textContent = `${v}%`;
          this._markDirty();
          this._renderControls();
          this._compositePreview();
        });

        row.querySelector(".btn-vis").addEventListener("click", () => {
          draft.isVisible = !draft.isVisible;
          this._markDirty();
          this._renderLeftList();
          this._renderControls();
          this._compositePreview();
        });
        row.querySelector(".btn-up").addEventListener("click", () => this._moveLayerRelative(cid, -1));
        row.querySelector(".btn-down").addEventListener("click", () => this._moveLayerRelative(cid, +1));

        // HTML5 Drag & Drop reordering
        row.addEventListener("dragstart", (e) => {
          this.draggedCaptureId = cid;
          row.classList.add("dragging");
          e.dataTransfer.effectAllowed = "move";
          e.dataTransfer.setData("text/plain", cid);
        });
        row.addEventListener("dragend", () => {
          this.draggedCaptureId = null;
          row.classList.remove("dragging");
          container.querySelectorAll(".drag-over").forEach((el) => el.classList.remove("drag-over"));
        });
        row.addEventListener("dragover", (e) => {
          e.preventDefault();
          if (this.draggedCaptureId && this.draggedCaptureId !== cid) {
            row.classList.add("drag-over");
          }
        });
        row.addEventListener("dragleave", () => row.classList.remove("drag-over"));
        row.addEventListener("drop", (e) => {
          e.preventDefault();
          row.classList.remove("drag-over");
          const srcId = this.draggedCaptureId || e.dataTransfer.getData("text/plain");
          if (!srcId || srcId === cid) return;
          const fromIdx = this.orderedIds.indexOf(srcId);
          const toIdx = this.orderedIds.indexOf(cid);
          if (fromIdx < 0 || toIdx < 0) return;
          this.orderedIds.splice(fromIdx, 1);
          this.orderedIds.splice(toIdx, 0, srcId);
          this._syncOrderNumbers();
          this._markDirty();
          this._renderLeftList();
          this._renderControls();
          this._compositePreview();
        });

        container.appendChild(row);
      });
    }

    _renderControls() {
      const container = this.controlsContainer;
      container.innerHTML = "";

      if (!this.selection || !this.selection.captureIds.length) {
        if (this.btnComparePair) this.btnComparePair.classList.add("hidden");
        this.btnSwapPair.classList.add("hidden");
        if (this.btnMarkResolved) this.btnMarkResolved.classList.add("hidden");
        this.btnLocateOverlap.classList.add("hidden");
        return;
      }

      const sortedIds = this._sortByTopFirst(this.selection.captureIds);
      if (this.btnComparePair) this.btnComparePair.classList.toggle("hidden", sortedIds.length < 2 || !this.onComparePair);
      this.btnSwapPair.classList.toggle("hidden", sortedIds.length < 2);
      if (this.btnMarkResolved) {
        const selKeys = this._pairKeysInSelection(this.selection);
        if (selKeys.length > 0) {
          const allRes = selKeys.every((k) => this.resolvedPairKeys.has(k));
          this.btnMarkResolved.classList.remove("hidden");
          this.btnMarkResolved.textContent = allRes
            ? "↺ Reabrir"
            : selKeys.length > 1
              ? `✓ Tratar Grupo (${selKeys.length})`
              : "✓ Marcar Tratada";
          this.btnMarkResolved.title = allRes
            ? "Reabrir esta combinação na lista de pendentes"
            : "Marcar como tratada e ocultar da lista";
        } else {
          this.btnMarkResolved.classList.add("hidden");
        }
      }
      this.btnLocateOverlap.classList.remove("hidden");

      if (this.selection.kind === "pair" && sortedIds.length === 2) {
        const topCap = this.capturesById.get(sortedIds[0]);
        const botCap = this.capturesById.get(sortedIds[1]);
        this.previewTitle.textContent = `${shortName(topCap)}  sobre  ${shortName(botCap)}`;
        const p = this.selection.pair;
        this.previewSub.textContent =
          `Sobreposição: ${p.maxOverlapPct.toFixed(0)}%  •  ` +
          `Centro RA ${p.overlapCenterRa.toFixed(1)}°, Dec ${p.overlapCenterDec >= 0 ? "+" : ""}${p.overlapCenterDec.toFixed(1)}°`;
      } else if (this.selection.kind === "custom" && sortedIds.length > 1) {
        this.previewTitle.textContent = `Seleção Manual (${sortedIds.length} fotos)`;
        this.previewSub.textContent =
          `Centro RA ${this.selection.centerRa.toFixed(1)}°, Dec ${this.selection.centerDec >= 0 ? "+" : ""}${this.selection.centerDec.toFixed(1)}° • Ajuste ordem e transparência abaixo`;
      } else if (sortedIds.length > 1) {
        this.previewTitle.textContent = `Grupo de Sobreposição (${sortedIds.length} fotos)`;
        this.previewSub.textContent =
          `Centro RA ${this.selection.centerRa.toFixed(1)}°, Dec ${this.selection.centerDec >= 0 ? "+" : ""}${this.selection.centerDec.toFixed(1)}° • Arraste ou ajuste a transparência abaixo`;
      } else {
        const cap = this.capturesById.get(sortedIds[0]);
        this.previewTitle.textContent = shortName(cap);
        this.previewSub.textContent = `Sem sobreposição detectada • Ajuste visibilidade ou suavização de borda`;
      }

      // Render detailed layer control cards (Top -> Bottom)
      sortedIds.forEach((cid, idx) => {
        const cap = this.capturesById.get(cid);
        const draft = this.draftMap.get(cid);
        if (!cap || !draft) return;

        const color = LAYER_COLORS[idx % LAYER_COLORS.length];
        const opPct = Math.round(draft.opacity * 100);
        const transPct = 100 - opPct;
        const featherVal = Math.round(draft.featherPct);
        const isTop = idx === 0 && sortedIds.length > 1;
        const isBottom = idx === sortedIds.length - 1 && sortedIds.length > 1;
        const roleLabel = isTop ? "POR CIMA" : isBottom ? "POR BAIXO" : `CAMADA ${idx + 1}`;
        const roleCls = isTop ? "role-top" : isBottom ? "role-bot" : "role-mid";

        const card = document.createElement("div");
        card.className = "control-layer-card" + (!draft.isVisible ? " layer-hidden" : "");
        card.innerHTML = `
          <div class="control-layer-top">
            <div class="control-layer-id">
              <span class="color-dot" style="background:${color}"></span>
              <span class="role-tag ${roleCls}">${roleLabel}</span>
              <img class="control-mini-thumb" src="${thumbUrlOf(cap)}" alt="" />
              <div class="control-name-col">
                <strong title="${escapeHtml(shortName(cap))}">${escapeHtml(shortName(cap))}</strong>
                <span class="control-meta">FOV ${(cap.solvedFovHorizontalDeg || 0).toFixed(0)}°×${(cap.solvedFovVerticalDeg || 0).toFixed(0)}° • ${cap.matchedStars ?? 0}★ • Ordem #${this.orderedIds.indexOf(cid) + 1}</span>
              </div>
            </div>
            <div class="control-layer-actions">
              ${sortedIds.length > 1 && idx > 0 ? `<button type="button" class="btn-mini btn-to-top" title="Colocar por cima de todas">⬆ Por Cima</button>` : ""}
              ${sortedIds.length > 1 ? `<button type="button" class="btn-mini btn-step-up" ${idx === 0 ? "disabled" : ""} title="Subir uma camada">▲</button>` : ""}
              ${sortedIds.length > 1 ? `<button type="button" class="btn-mini btn-step-down" ${idx === sortedIds.length - 1 ? "disabled" : ""} title="Descer uma camada">▼</button>` : ""}
              <label class="vis-toggle-label">
                <input type="checkbox" class="chk-layer-vis" ${draft.isVisible ? "checked" : ""} /> Visível
              </label>
            </div>
          </div>

          <div class="control-sliders-grid">
            <div class="slider-group">
              <div class="slider-header">
                <span>Opacidade sobre camadas abaixo: <strong class="lbl-op">${opPct}%</strong></span>
                <span class="muted-hint">Transparência: <strong class="lbl-tr">${transPct}%</strong></span>
              </div>
              <input type="range" min="0" max="100" step="1" value="${opPct}" class="ctrl-op-slider" ${!draft.isVisible ? "disabled" : ""} />
              <div class="preset-chips">
                <button type="button" class="preset-chip" data-op="100">100%</button>
                <button type="button" class="preset-chip" data-op="75">75%</button>
                <button type="button" class="preset-chip" data-op="50">50%</button>
                <button type="button" class="preset-chip" data-op="25">25%</button>
                <button type="button" class="preset-chip" data-op="0">0%</button>
              </div>
            </div>

            <div class="slider-group slider-group-feather">
              <div class="slider-header">
                <span>Suavização da borda</span>
                <strong class="lbl-fe">${featherVal}%</strong>
              </div>
              <input type="range" min="0" max="25" step="1" value="${featherVal}" class="ctrl-fe-slider" ${!draft.isVisible ? "disabled" : ""} />
            </div>
          </div>
          ${isBottom ? `<div class="base-layer-note">Esta foto está por baixo nesta sobreposição. Ajuste a transparência da foto acima para revelá-la ou clique em <strong>⬆ Por Cima</strong>.</div>` : ""}
        `;

        const opSlider = card.querySelector(".ctrl-op-slider");
        const lblOp = card.querySelector(".lbl-op");
        const lblTr = card.querySelector(".lbl-tr");
        const setOpPct = (pct, refreshList = false) => {
          const clamped = clamp(Math.round(pct), 0, 100);
          draft.opacity = clamped / 100.0;
          opSlider.value = String(clamped);
          lblOp.textContent = `${clamped}%`;
          lblTr.textContent = `${100 - clamped}%`;
          this._markDirty();
          this._compositePreview();
          if (refreshList) this._renderLeftList();
        };
        opSlider.addEventListener("input", () => setOpPct(Number(opSlider.value), false));
        opSlider.addEventListener("change", () => setOpPct(Number(opSlider.value), true));
        card.querySelectorAll(".preset-chip").forEach((chip) => {
          chip.addEventListener("click", () => {
            if (!draft.isVisible) return;
            setOpPct(Number(chip.dataset.op), true);
          });
        });

        const feSlider = card.querySelector(".ctrl-fe-slider");
        const lblFe = card.querySelector(".lbl-fe");
        feSlider.addEventListener("input", () => {
          const fv = Number(feSlider.value);
          draft.featherPct = fv;
          lblFe.textContent = `${fv}%`;
          this._markDirty();
          this._compositePreview();
        });

        card.querySelector(".chk-layer-vis").addEventListener("change", (e) => {
          draft.isVisible = e.target.checked;
          this._markDirty();
          this._renderLeftList();
          this._renderControls();
          this._compositePreview();
        });

        const btnTop = card.querySelector(".btn-to-top");
        if (btnTop) btnTop.addEventListener("click", () => this._bringLayerToTop(cid, sortedIds));
        const btnUp = card.querySelector(".btn-step-up");
        if (btnUp) btnUp.addEventListener("click", () => this._moveLayerRelative(cid, -1, sortedIds));
        const btnDown = card.querySelector(".btn-step-down");
        if (btnDown) btnDown.addEventListener("click", () => this._moveLayerRelative(cid, +1, sortedIds));

        container.appendChild(card);
      });
    }

    async _ensureWcs(captureId) {
      if (this.wcsCache.has(captureId)) return this.wcsCache.get(captureId);
      try {
        const res = await fetch(`/solved/${encodeURIComponent(captureId)}_wcs.json`);
        if (!res.ok) {
          this.wcsCache.set(captureId, null);
          return null;
        }
        const raw = await res.json();
        const prepared = prepareWcs(raw);
        this.wcsCache.set(captureId, prepared);
        return prepared;
      } catch {
        this.wcsCache.set(captureId, null);
        return null;
      }
    }

    async _ensureImagePixels(captureId) {
      if (this.imgDataCache.has(captureId)) return this.imgDataCache.get(captureId);
      const cap = this.capturesById.get(captureId);
      if (!cap) return null;
      return new Promise((resolve) => {
        const img = new Image();
        img.crossOrigin = "anonymous";
        img.onload = () => {
          const maxDim = 900;
          let tw = img.naturalWidth || img.width;
          let th = img.naturalHeight || img.height;
          if (Math.max(tw, th) > maxDim) {
            const sc = maxDim / Math.max(tw, th);
            tw = Math.max(1, Math.round(tw * sc));
            th = Math.max(1, Math.round(th * sc));
          }
          const off = document.createElement("canvas");
          off.width = tw;
          off.height = th;
          const octx = off.getContext("2d");
          octx.drawImage(img, 0, 0, tw, th);
          const imgData = octx.getImageData(0, 0, tw, th);
          const payload = { width: tw, height: th, data: imgData.data };
          this.imgDataCache.set(captureId, payload);
          resolve(payload);
        };
        img.onerror = () => {
          this.imgDataCache.set(captureId, null);
          resolve(null);
        };
        img.src = thumbUrlOf(cap);
      });
    }

    _renderEmptyPreview(
      message = "Selecione um par ou foto para visualizar a composição.",
      subMessage = ""
    ) {
      const ctx = this.previewCtx;
      this.previewCanvas.width = PREVIEW_W;
      this.previewCanvas.height = PREVIEW_H;
      ctx.fillStyle = "#05070c";
      ctx.fillRect(0, 0, PREVIEW_W, PREVIEW_H);
      ctx.fillStyle = "#e2e8f0";
      ctx.font = "600 13px Segoe UI, sans-serif";
      ctx.textAlign = "center";
      ctx.fillText(message, PREVIEW_W / 2, subMessage ? PREVIEW_H / 2 - 10 : PREVIEW_H / 2);
      if (subMessage) {
        ctx.fillStyle = "#8ca0bd";
        ctx.font = "12px Segoe UI, sans-serif";
        ctx.fillText(subMessage, PREVIEW_W / 2, PREVIEW_H / 2 + 12);
      }
      ctx.textAlign = "start";
      this.previewTitle.textContent = "Preview de Sobreposição";
      this.previewSub.textContent = "";
      this.btnSwapPair.classList.add("hidden");
      if (this.btnMarkResolved) this.btnMarkResolved.classList.add("hidden");
      this.btnLocateOverlap.classList.add("hidden");
      this.controlsContainer.innerHTML = "";
    }

    async _prepareAndRenderPreview() {
      if (!this.selection || !this.selection.captureIds.length) {
        this._renderEmptyPreview();
        return;
      }
      const token = ++this.previewFrameToken;
      const fovDeg = clamp(this.selection.baseFovDeg / this.previewZoom, 10.0, 138.0);
      const cacheKey = `${this.selection.key}@${fovDeg.toFixed(2)}:${this.selection.captureIds.join(",")}`;

      if (this.warpedCacheKey === cacheKey) {
        this._compositePreview();
        return;
      }

      this.previewLoading.classList.remove("hidden");

      const ids = this.selection.captureIds;
      const assets = await Promise.all(
        ids.map(async (id) => ({
          id,
          wcs: await this._ensureWcs(id),
          img: await this._ensureImagePixels(id),
        }))
      );
      if (token !== this.previewFrameToken) return;

      // Precompute tangent-plane (ra, dec) grid for PREVIEW_W x PREVIEW_H once
      const w = PREVIEW_W;
      const h = PREVIEW_H;
      const nPix = w * h;
      const ra0 = this.selection.centerRa * DEG2RAD;
      const dec0 = this.selection.centerDec * DEG2RAD;
      const sinD0 = Math.sin(dec0);
      const cosD0 = Math.cos(dec0);
      const span = 2.0 * Math.tan(fovDeg * 0.5 * DEG2RAD);
      const scale = span / w;

      const gridRa = new Float64Array(nPix);
      const gridDec = new Float64Array(nPix);
      const gridSinD = new Float64Array(nPix);
      const gridCosD = new Float64Array(nPix);

      let k = 0;
      for (let py = 0; py < h; py++) {
        const eta = -(py - h * 0.5) * scale;
        for (let px = 0; px < w; px++, k++) {
          const xi = -(px - w * 0.5) * scale;
          const denom = cosD0 - eta * sinD0;
          const ra = ra0 + Math.atan2(xi, denom);
          const dec = Math.atan2(sinD0 + eta * cosD0, Math.hypot(xi, denom));
          gridRa[k] = ra;
          gridDec[k] = dec;
          gridSinD[k] = Math.sin(dec);
          gridCosD[k] = Math.cos(dec);
        }
      }

      const warpedMap = new Map();
      for (const a of assets) {
        if (!a.wcs || !a.img) continue;
        const linR = new Float32Array(nPix);
        const linG = new Float32Array(nPix);
        const linB = new Float32Array(nPix);
        const edgeFrac = new Float32Array(nPix);

        const wcs = a.wcs;
        const imgW = a.img.width;
        const imgH = a.img.height;
        const imgData = a.img.data;
        const sxRatio = (imgW - 1) / Math.max(1, wcs.width - 1);
        const syRatio = (imgH - 1) / Math.max(1, wcs.height - 1);
        const minSide = Math.max(1, Math.min(wcs.width, wcs.height));
        const isEquirect = wcs.projection === "EQUIRECTANGULAR";

        for (let i = 0; i < nPix; i++) {
          const pt = wcsWorldToPixel(wcs, gridRa[i], gridDec[i], gridSinD[i], gridCosD[i]);
          if (!pt) continue;
          const [srcX, srcY] = pt;
          const ix = Math.round(srcX * sxRatio);
          const iy = Math.round(srcY * syRatio);
          const off = (iy * imgW + ix) * 4;
          const r8 = imgData[off];
          const g8 = imgData[off + 1];
          const b8 = imgData[off + 2];
          if (r8 === 0 && g8 === 0 && b8 === 0) continue;
          if (isEquirect && r8 <= 8 && g8 <= 10 && b8 <= 16) continue;

          linR[i] = SRGB_TO_LIN[r8];
          linG[i] = SRGB_TO_LIN[g8];
          linB[i] = SRGB_TO_LIN[b8];

          if (isEquirect) {
            edgeFrac[i] = 1.0;
          } else {
            const dEdge = Math.min(srcX, wcs.width - 1 - srcX, srcY, wcs.height - 1 - srcY);
            edgeFrac[i] = Math.max(1e-4, dEdge / minSide);
          }
        }

        warpedMap.set(a.id, { linR, linG, linB, edgeFrac });
      }

      this.warpedCacheKey = cacheKey;
      this.warpedLayers = warpedMap;
      this.previewMeta = { ra0, dec0, sinD0, cosD0, scale, fovDeg };
      this.previewLoading.classList.add("hidden");
      this._compositePreview();
    }

    _projectRaDecToPreview(raDeg, decDeg) {
      if (!this.previewMeta) return null;
      const { ra0, sinD0, cosD0, scale } = this.previewMeta;
      const r = raDeg * DEG2RAD;
      const d = decDeg * DEG2RAD;
      const sd = Math.sin(d);
      const cd = Math.cos(d);
      const dra = r - ra0;
      const dot = sinD0 * sd + cosD0 * cd * Math.cos(dra);
      if (dot <= 0.08) return null;
      const xi = (cd * Math.sin(dra)) / dot;
      const eta = (cosD0 * sd - sinD0 * cd * Math.cos(dra)) / dot;
      return {
        x: PREVIEW_W * 0.5 - xi / scale,
        y: PREVIEW_H * 0.5 - eta / scale,
      };
    }

    _compositePreview() {
      if (!this.selection || !this.selection.captureIds.length) return;
      const w = PREVIEW_W;
      const h = PREVIEW_H;
      const nPix = w * h;
      this.previewCanvas.width = w;
      this.previewCanvas.height = h;
      const ctx = this.previewCtx;

      // Composite bottom -> top (ascending layerOrder) matching mosaic_builder.py exactly
      const topFirstIds = this._sortByTopFirst(this.selection.captureIds);
      const bottomFirstIds = [...topFirstIds].reverse();

      const compR = new Float32Array(nPix);
      const compG = new Float32Array(nPix);
      const compB = new Float32Array(nPix);
      const compCov = new Float32Array(nPix);

      for (const cid of bottomFirstIds) {
        const draft = this.draftMap.get(cid);
        if (!draft || !draft.isVisible) continue;
        const warped = this.warpedLayers.get(cid);
        if (!warped) continue;

        const op = clamp(draft.opacity, 0.0, 1.0);
        const fp = clamp(draft.featherPct, 0.0, 30.0) / 100.0;
        const { linR, linG, linB, edgeFrac } = warped;

        for (let i = 0; i < nPix; i++) {
          const ef = edgeFrac[i];
          if (ef <= 0) continue;

          let f = 1.0;
          if (fp > 0.001) {
            const t = ef >= fp ? 1.0 : ef / fp;
            f = t * t * (3.0 - 2.0 * t);
          }
          if (f <= 1e-5) continue;

          const cov = compCov[i];
          const prevW = cov * (1.0 - f * op);
          const newW = f * (1.0 - cov * (1.0 - op));
          const outCov = prevW + newW;
          if (outCov > 1e-6) {
            const invCov = 1.0 / outCov;
            compR[i] = (compR[i] * prevW + linR[i] * newW) * invCov;
            compG[i] = (compG[i] * prevW + linG[i] * newW) * invCov;
            compB[i] = (compB[i] * prevW + linB[i] * newW) * invCov;
            compCov[i] = outCov > 1.0 ? 1.0 : outCov;
          }
        }
      }

      // Convert linear composition to sRGB ImageData
      const outImg = ctx.createImageData(w, h);
      const dst = outImg.data;
      const bgR = SKY_BG_LIN[0];
      const bgG = SKY_BG_LIN[1];
      const bgB = SKY_BG_LIN[2];

      for (let i = 0, p = 0; i < nPix; i++, p += 4) {
        const cov = compCov[i];
        if (cov <= 1e-5) {
          dst[p] = 5;
          dst[p + 1] = 7;
          dst[p + 2] = 12;
          dst[p + 3] = 255;
        } else {
          const inv = 1.0 - cov;
          const lr = compR[i] * cov + bgR * inv;
          const lg = compG[i] * cov + bgG * inv;
          const lb = compB[i] * cov + bgB * inv;
          dst[p] = LIN_TO_SRGB_U8[Math.min(LIN_LUT_SIZE, Math.max(0, (lr * LIN_LUT_SIZE) | 0))];
          dst[p + 1] = LIN_TO_SRGB_U8[Math.min(LIN_LUT_SIZE, Math.max(0, (lg * LIN_LUT_SIZE) | 0))];
          dst[p + 2] = LIN_TO_SRGB_U8[Math.min(LIN_LUT_SIZE, Math.max(0, (lb * LIN_LUT_SIZE) | 0))];
          dst[p + 3] = 255;
        }
      }
      ctx.putImageData(outImg, 0, 0);

      // Optional color-coded footprint outlines + labels on top of preview
      if (this.chkPreviewBorders.checked) {
        ctx.save();
        ctx.font = "600 11px Segoe UI, sans-serif";
        topFirstIds.forEach((cid, idx) => {
          const cap = this.capturesById.get(cid);
          const draft = this.draftMap.get(cid);
          if (!cap || !cap.footprintJson) return;
          let poly = [];
          try {
            poly = JSON.parse(cap.footprintJson);
          } catch {
            return;
          }
          if (poly.length < 3) return;

          const color = LAYER_COLORS[idx % LAYER_COLORS.length];
          ctx.strokeStyle = color;
          ctx.lineWidth = idx === 0 ? 2.0 : 1.35;
          ctx.setLineDash(draft?.isVisible === false ? [5, 4] : []);

          ctx.beginPath();
          let started = false;
          let labelPt = null;
          for (let i = 0; i <= poly.length; i++) {
            const v = poly[i % poly.length];
            const pt = this._projectRaDecToPreview(v[0], v[1]);
            if (!pt) {
              started = false;
              continue;
            }
            if (!labelPt && pt.x > 8 && pt.x < w - 110 && pt.y > 16 && pt.y < h - 10) {
              labelPt = pt;
            }
            if (!started) {
              ctx.moveTo(pt.x, pt.y);
              started = true;
            } else {
              ctx.lineTo(pt.x, pt.y);
            }
          }
          ctx.stroke();

          if (labelPt) {
            const tag = `${idx === 0 && topFirstIds.length > 1 ? "▲ " : ""}${shortName(cap)}`;
            const tw = ctx.measureText(tag).width + 10;
            ctx.setLineDash([]);
            ctx.fillStyle = "rgba(5, 7, 12, 0.78)";
            ctx.fillRect(labelPt.x + 2, labelPt.y - 14, tw, 17);
            ctx.fillStyle = color;
            ctx.fillText(tag, labelPt.x + 7, labelPt.y - 2);
          }
        });
        ctx.restore();
      }
    }

    async _applyChanges() {
      if (this.saving || !this.orderedIds.length) return;
      this.saving = true;
      this.btnApply.disabled = true;
      this.statusEl.textContent = "Salvando ordem e transparências e reconstruindo o mosaico...";

      this._syncOrderNumbers();
      const layers = this.orderedIds.map((id) => {
        const d = this.draftMap.get(id);
        return {
          captureId: id,
          layerOrder: d.layerOrder,
          opacity: Number(d.opacity.toFixed(4)),
          isVisible: Boolean(d.isVisible),
          featherPct: Number(d.featherPct.toFixed(2)),
        };
      });

      // Automatically mark all edited combinations + the currently inspected combination as treated
      const keysToResolve = new Set(this.touchedPairKeys);
      if (this.selection) {
        for (const k of this._pairKeysInSelection(this.selection)) {
          keysToResolve.add(k);
        }
      }
      const resolvePairKeys = Array.from(keysToResolve);

      try {
        const res = await fetch("/api/captures/layers", {
          method: "PUT",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ layers, reprocess: true, resolvePairKeys }),
        });
        if (!res.ok) {
          const errTxt = await res.text();
          this.statusEl.textContent = `Erro ao salvar: ${errTxt}`;
          this.saving = false;
          this.btnApply.disabled = false;
          return;
        }
        const result = await res.json();
        for (const k of resolvePairKeys) {
          this.resolvedPairKeys.add(k);
        }
        this.touchedPairKeys.clear();
        this.dirty = false;
        this.saving = false;
        this.btnApply.disabled = false;

        this._renderTabs();
        this._notifyPendingBadge();
        if (resolvePairKeys.length > 0 && this.activeTab === "overlaps") {
          this._advanceAfterResolve();
        } else {
          this._renderLeftList();
          this._renderControls();
        }

        const remaining = this._getPendingPairs().length;
        const treatedNote =
          resolvePairKeys.length > 0
            ? remaining > 0
              ? ` ${resolvePairKeys.length} combinação(ões) ocultada(s) como tratada(s) • ${remaining} pendente(s).`
              : ` Todas as sobreposições foram tratadas e ocultadas!`
            : "";

        this.statusEl.textContent = result.reprocessing
          ? `Configurações aplicadas! Reconstruindo mosaico em segundo plano.${treatedNote}`
          : `Configurações salvas (motor Python offline — clique em Reprocessar quando online).${treatedNote}`;
        if (this.onApplied) this.onApplied(result);
      } catch (err) {
        this.statusEl.textContent = `Falha de rede: ${err.message || err}`;
        this.saving = false;
        this.btnApply.disabled = false;
      }
    }
  }

  window.PhotoConfigModal = PhotoConfigModal;
})();
