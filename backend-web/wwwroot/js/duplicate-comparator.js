(() => {
  function escapeHtml(str) {
    return String(str ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#39;");
  }

  function formatBytes(bytes) {
    const val = Number(bytes);
    if (!Number.isFinite(val) || val <= 0) return "0 B";
    if (val < 1024) return `${Math.round(val)} B`;
    if (val < 1024 * 1024) return `${(val / 1024).toFixed(0)} KB`;
    if (val < 1024 * 1024 * 1024) return `${(val / (1024 * 1024)).toFixed(1)} MB`;
    return `${(val / (1024 * 1024 * 1024)).toFixed(2)} GB`;
  }

  function formatDuration(sec) {
    const val = Number(sec);
    if (!Number.isFinite(val) || val <= 0) return "--";
    if (val < 1) return `${val.toFixed(2).replace(/\.?0+$/, "")}s`;
    if (val < 60) {
      const r = Math.round(val);
      return Math.abs(val - r) < 0.05 ? `${r}s` : `${val.toFixed(1)}s`;
    }
    const s = Math.round(val);
    const hrs = Math.floor(s / 3600);
    const mins = Math.floor((s % 3600) / 60);
    const rem = s % 60;
    if (hrs > 0) return mins > 0 ? `${hrs}h ${mins}m` : `${hrs}h`;
    return rem > 0 ? `${mins}m ${rem}s` : `${mins}m`;
  }

  function formatDateShort(raw) {
    if (!raw) return "--";
    const dt = new Date(raw);
    if (Number.isNaN(dt.getTime())) return String(raw);
    return dt.toLocaleString("pt-BR", {
      day: "2-digit",
      month: "2-digit",
      year: "numeric",
      hour: "2-digit",
      minute: "2-digit",
    });
  }

  function getDisplayName(cap) {
    if (cap?.imageFileName && !/^input\./i.test(cap.imageFileName)) {
      return cap.imageFileName;
    }
    return `Captura ${String(cap?.captureId || "").slice(0, 8)}`;
  }

  function getPreviewUrl(cap) {
    if (!cap) return "";
    const id = encodeURIComponent(cap.captureId || "");
    const isTiff = /\.tiff?$/i.test(cap.imageFileName || "");
    const file = isTiff
      ? cap.previewFileName || "preview_stretched.jpg"
      : cap.previewFileName || cap.imageFileName || "preview_stretched.jpg";
    return `/captures/${id}/${encodeURIComponent(file)}`;
  }

  function getThumbUrl(cap) {
    if (!cap) return "";
    const id = encodeURIComponent(cap.captureId || "");
    const file = encodeURIComponent(cap.previewFileName || "preview_stretched.jpg");
    return `/captures/${id}/${file}`;
  }

  class DuplicateComparatorModal {
    constructor(options = {}) {
      this.onCleaned = typeof options.onCleaned === "function" ? options.onCleaned : () => {};
      this.onLocateOnMap = typeof options.onLocateOnMap === "function" ? options.onLocateOnMap : () => {};
      this.onDuplicateCountUpdate =
        typeof options.onDuplicateCountUpdate === "function" ? options.onDuplicateCountUpdate : () => {};

      this.modalEl = document.getElementById("duplicateModal");
      this.isOpen = false;
      this.isLoading = false;
      this.isDeleting = false;
      this.confirmingBatchDelete = false;

      this.mode = "exact"; // exact | pixel
      this.scanResult = null;
      this.groups = [];

      // Per-group user state
      this.keepByGroup = new Map();       // groupId -> captureId kept
      this.selectedForDelete = new Set(); // captureIds checked for deletion
      this.ignoredGroups = new Set();     // groupIds user chose to ignore
      this.multiSelectMode = false;       // false = only current active comparison is selected by default

      this.activeGroupId = null;
      this.compareCandidateId = null;     // Photo B in current group
      this.compareMode = "side";          // side | split | blink
      this.splitRatio = 0.5;
      this.blinkShowB = false;
      this.autoBlinkTimer = null;

      // Synchronized pan & zoom state
      this.zoom = 1.0;
      this.panX = 0.0;
      this.panY = 0.0;
      this._draggingPan = false;
      this._draggingSplit = false;
      this._dragStartX = 0;
      this._dragStartY = 0;
      this._panOriginX = 0;
      this._panOriginY = 0;

      this._imageCache = new Map(); // captureId -> HTMLImageElement
      this._refs = {};

      if (this.modalEl) {
        this._bindDom();
      }
    }

    _bindDom() {
      const q = (id) => document.getElementById(id);
      this._refs = {
        subtitle: q("dupModalSubtitle"),
        modeBtns: Array.from(this.modalEl.querySelectorAll("[data-dup-mode]")),
        btnRescan: q("btnDupRescan"),
        btnClose: q("btnCloseDuplicateModal"),
        btnSelectSuggested: q("btnDupSelectSuggested"),
        btnSelectExact: q("btnDupSelectExact"),
        btnSelectNone: q("btnDupSelectNone"),
        groupList: q("dupGroupList"),
        compareHeaderTitle: q("dupCompareTitle"),
        compareHeaderBadge: q("dupCompareBadge"),
        candidateTabs: q("dupCandidateTabs"),
        viewModeBtns: Array.from(this.modalEl.querySelectorAll("[data-dup-view]")),
        btnBlinkStep: q("btnDupBlinkStep"),
        btnAutoBlink: q("btnDupAutoBlink"),
        btnZoomIn: q("btnDupZoomIn"),
        btnZoomOut: q("btnDupZoomOut"),
        btnZoomReset: q("btnDupZoomReset"),
        btnLocate: q("btnDupLocateMap"),
        stageWrap: q("dupStageWrap"),
        canvas: q("dupCompareCanvas"),
        stageOverlay: q("dupStageOverlay"),
        btnSwapKeep: q("btnDupPromoteB"),
        btnToggleDeleteB: q("btnDupToggleDeleteB"),
        diffTableWrap: q("dupDiffTableWrap"),
        footerSummary: q("dupFooterSummary"),
        btnCancelConfirm: q("btnDupCancelConfirm"),
        btnCleanSelected: q("btnDupCleanSelected"),
        btnCloseFooter: q("btnDupCloseFooter"),
      };

      this._refs.btnClose?.addEventListener("click", () => this.close());
      this._refs.btnCloseFooter?.addEventListener("click", () => this.close());
      this.modalEl.addEventListener("click", (e) => {
        if (e.target === this.modalEl && !this.isDeleting) this.close();
      });

      this._refs.modeBtns.forEach((btn) => {
        btn.addEventListener("click", () => {
          const nextMode = btn.dataset.dupMode === "pixel" ? "pixel" : "exact";
          if (this.mode === nextMode || this.isLoading || this.isDeleting) return;
          this.mode = nextMode;
          this._syncModeButtons();
          this.scan();
        });
      });

      this._refs.btnRescan?.addEventListener("click", () => {
        if (!this.isLoading && !this.isDeleting) this.scan();
      });

      this._refs.btnSelectSuggested?.addEventListener("click", () => {
        this._resetConfirm();
        this.multiSelectMode = true;
        this._applySuggestedSelection(false);
        this._renderAll();
      });

      this._refs.btnSelectExact?.addEventListener("click", () => {
        this._resetConfirm();
        this.multiSelectMode = true;
        this._applySuggestedSelection(true);
        this._renderAll();
      });

      this._refs.btnSelectNone?.addEventListener("click", () => {
        this._resetConfirm();
        this.multiSelectMode = false;
        this.selectedForDelete.clear();
        this._renderAll();
      });

      this._refs.viewModeBtns.forEach((btn) => {
        btn.addEventListener("click", () => {
          const v = btn.dataset.dupView || "side";
          this._setCompareMode(v);
        });
      });

      this._refs.btnBlinkStep?.addEventListener("click", () => {
        this.blinkShowB = !this.blinkShowB;
        this._drawStage();
      });

      this._refs.btnAutoBlink?.addEventListener("click", () => {
        if (this.autoBlinkTimer) {
          this._stopAutoBlink();
        } else {
          this._startAutoBlink();
        }
        this._syncViewModeButtons();
      });

      this._refs.btnZoomIn?.addEventListener("click", () => this._adjustZoom(1.35));
      this._refs.btnZoomOut?.addEventListener("click", () => this._adjustZoom(1 / 1.35));
      this._refs.btnZoomReset?.addEventListener("click", () => {
        this.zoom = 1.0;
        this.panX = 0.0;
        this.panY = 0.0;
        this._drawStage();
      });

      this._refs.btnLocate?.addEventListener("click", () => {
        const pair = this._getActivePair();
        const ref = pair?.keep?.capture || pair?.candidate?.capture;
        if (ref && ref.solvedRaDeg != null && ref.solvedDecDeg != null) {
          const fov = Math.max(12, Number(ref.solvedFovHorizontalDeg) || 45);
          this.close();
          this.onLocateOnMap(Number(ref.solvedRaDeg), Number(ref.solvedDecDeg), fov);
        }
      });

      this._refs.btnSwapKeep?.addEventListener("click", () => {
        const group = this._getActiveGroup();
        const pair = this._getActivePair();
        if (!group || !pair?.candidate) return;
        this._promoteToKeep(group, pair.candidate.capture.captureId);
      });

      this._refs.btnToggleDeleteB?.addEventListener("click", () => {
        const pair = this._getActivePair();
        if (!pair?.candidate) return;
        const cid = pair.candidate.capture.captureId;
        this._resetConfirm();
        if (this.selectedForDelete.has(cid)) {
          this.selectedForDelete.delete(cid);
        } else {
          this.selectedForDelete.add(cid);
        }
        this._renderAll();
      });

      this._refs.btnCancelConfirm?.addEventListener("click", () => {
        this._resetConfirm();
        this._renderFooter();
      });

      this._refs.btnCleanSelected?.addEventListener("click", () => {
        this._handleBatchCleanClick();
      });

      this._bindCanvasInteractions();

      window.addEventListener("keydown", (e) => {
        if (!this.isOpen) return;
        if (e.key === "Escape" && !this.isDeleting) {
          this.close();
        } else if (e.code === "Space" && document.activeElement?.tagName !== "INPUT" && document.activeElement?.tagName !== "BUTTON") {
          if (this.compareMode === "blink") {
            e.preventDefault();
            this.blinkShowB = !this.blinkShowB;
            this._drawStage();
          }
        }
      });

      window.addEventListener("resize", () => {
        if (this.isOpen) this._drawStage();
      });
    }

    _bindCanvasInteractions() {
      const canvas = this._refs.canvas;
      if (!canvas) return;

      canvas.addEventListener(
        "wheel",
        (e) => {
          e.preventDefault();
          const factor = e.deltaY < 0 ? 1.18 : 1 / 1.18;
          this._adjustZoom(factor);
        },
        { passive: false }
      );

      canvas.addEventListener("pointerdown", (e) => {
        const rect = canvas.getBoundingClientRect();
        const relX = (e.clientX - rect.left) / Math.max(1, rect.width);

        if (this.compareMode === "split" && Math.abs(relX - this.splitRatio) < 0.035) {
          this._draggingSplit = true;
          canvas.setPointerCapture(e.pointerId);
          return;
        }

        this._draggingPan = true;
        this._dragStartX = e.clientX;
        this._dragStartY = e.clientY;
        this._panOriginX = this.panX;
        this._panOriginY = this.panY;
        canvas.setPointerCapture(e.pointerId);
      });

      canvas.addEventListener("pointermove", (e) => {
        const rect = canvas.getBoundingClientRect();
        if (this._draggingSplit) {
          this.splitRatio = Math.max(0.05, Math.min(0.95, (e.clientX - rect.left) / Math.max(1, rect.width)));
          this._drawStage();
          return;
        }
        if (this._draggingPan) {
          const dx = e.clientX - this._dragStartX;
          const dy = e.clientY - this._dragStartY;
          this.panX = this._panOriginX + dx;
          this.panY = this._panOriginY + dy;
          this._drawStage();
        }
      });

      const endDrag = (e) => {
        if (this._draggingPan || this._draggingSplit) {
          this._draggingPan = false;
          this._draggingSplit = false;
          try {
            canvas.releasePointerCapture(e.pointerId);
          } catch {}
        }
      };
      canvas.addEventListener("pointerup", endDrag);
      canvas.addEventListener("pointercancel", endDrag);
    }

    async refreshDuplicateBadge() {
      try {
        const res = await fetch(`/api/captures/duplicates?mode=${encodeURIComponent(this.mode)}`);
        if (!res.ok) return;
        const data = await res.json();
        this.onDuplicateCountUpdate(Number(data.removableCapturesCount || 0));
      } catch {}
    }

    async open() {
      if (!this.modalEl) return;
      this.isOpen = true;
      this._resetConfirm();
      this.modalEl.classList.remove("hidden");
      this._syncModeButtons();
      this._syncViewModeButtons();
      await this.scan();
    }

    close() {
      if (!this.modalEl) return;
      this.isOpen = false;
      this._stopAutoBlink();
      this._resetConfirm();
      this.modalEl.classList.add("hidden");
    }

    async scan() {
      this.isLoading = true;
      this._resetConfirm();
      if (this._refs.subtitle) {
        this._refs.subtitle.textContent =
          this.mode === "pixel"
            ? "Analisando arquivos SHA-256 idênticos e conteúdo pixel a pixel exato..."
            : "Analisando arquivos 100% idênticos bit a bit (SHA-256)...";
      }
      if (this._refs.groupList) {
        this._refs.groupList.innerHTML = `<div class="dup-empty-side">Analisando capturas em busca de fotos 100% idênticas...</div>`;
      }

      try {
        const res = await fetch(`/api/captures/duplicates?mode=${encodeURIComponent(this.mode)}`);
        if (!res.ok) {
          throw new Error(`HTTP ${res.status}`);
        }
        const data = await res.json();
        this.scanResult = data;
        this.groups = Array.isArray(data.groups) ? data.groups : [];
        this.onDuplicateCountUpdate(Number(data.removableCapturesCount || 0));

        this.keepByGroup.clear();
        this.selectedForDelete.clear();
        this.ignoredGroups.clear();
        this.multiSelectMode = false;

        for (const g of this.groups) {
          const keepId = g.recommendedKeepId || g.members?.[0]?.capture?.captureId;
          if (keepId) this.keepByGroup.set(g.groupId, keepId);
        }

        if (this.groups.length > 0) {
          this._selectGroup(this.groups[0].groupId, false);
        } else {
          this.activeGroupId = null;
          this.compareCandidateId = null;
        }
      } catch (err) {
        this.scanResult = null;
        this.groups = [];
        if (this._refs.subtitle) {
          this._refs.subtitle.textContent = `Falha ao analisar duplicadas: ${err?.message || "Erro desconhecido"}`;
        }
      } finally {
        this.isLoading = false;
        this._renderAll();
      }
    }

    _applySuggestedSelection(onlyExact) {
      this.selectedForDelete.clear();
      for (const g of this.groups) {
        if (this.ignoredGroups.has(g.groupId)) continue;
        const keepId = this.keepByGroup.get(g.groupId) || g.recommendedKeepId;
        for (const m of g.members || []) {
          const cid = m.capture?.captureId;
          if (!cid || cid === keepId) continue;
          if (onlyExact) {
            if (m.exactSha256Match === true) this.selectedForDelete.add(cid);
          } else {
            this.selectedForDelete.add(cid);
          }
        }
      }
    }

    _selectGroup(groupId, rerender = true, preferredCandidateId = null) {
      this._resetConfirm();
      this.activeGroupId = groupId;
      const g = this._getActiveGroup();
      if (g) {
        const keepId = this.keepByGroup.get(g.groupId) || g.recommendedKeepId;
        const preferred =
          preferredCandidateId && preferredCandidateId !== keepId
            ? (g.members || []).find((m) => m.capture?.captureId === preferredCandidateId)
            : null;
        const firstOther = preferred || (g.members || []).find((m) => m.capture?.captureId !== keepId);
        this.compareCandidateId = firstOther?.capture?.captureId || g.members?.[0]?.capture?.captureId || null;

        if (!this.multiSelectMode) {
          this.selectedForDelete.clear();
          if (
            !this.ignoredGroups.has(g.groupId) &&
            this.compareCandidateId &&
            this.compareCandidateId !== keepId
          ) {
            this.selectedForDelete.add(this.compareCandidateId);
          }
        }
      } else {
        this.compareCandidateId = null;
        if (!this.multiSelectMode) {
          this.selectedForDelete.clear();
        }
      }
      this.zoom = 1.0;
      this.panX = 0.0;
      this.panY = 0.0;
      this.blinkShowB = false;
      if (rerender) this._renderAll();
    }

    _promoteToKeep(group, newKeepCaptureId) {
      if (!group || !newKeepCaptureId) return;
      const prevKeepId = this.keepByGroup.get(group.groupId);
      if (prevKeepId === newKeepCaptureId) return;

      this._resetConfirm();
      this.keepByGroup.set(group.groupId, newKeepCaptureId);
      this.selectedForDelete.delete(newKeepCaptureId);

      if (this.compareCandidateId === newKeepCaptureId) {
        this.compareCandidateId =
          prevKeepId ||
          group.members.find((m) => m.capture.captureId !== newKeepCaptureId)?.capture?.captureId ||
          null;
      }

      if (!this.multiSelectMode) {
        this.selectedForDelete.clear();
        if (
          !this.ignoredGroups.has(group.groupId) &&
          this.compareCandidateId &&
          this.compareCandidateId !== newKeepCaptureId
        ) {
          this.selectedForDelete.add(this.compareCandidateId);
        }
      } else if (prevKeepId && !this.ignoredGroups.has(group.groupId)) {
        this.selectedForDelete.add(prevKeepId);
      }
      this._renderAll();
    }

    _getActiveGroup() {
      return this.groups.find((g) => g.groupId === this.activeGroupId) || null;
    }

    _getActivePair() {
      const g = this._getActiveGroup();
      if (!g || !Array.isArray(g.members) || g.members.length === 0) return null;
      const keepId = this.keepByGroup.get(g.groupId) || g.recommendedKeepId;
      const keep = g.members.find((m) => m.capture?.captureId === keepId) || g.members[0];
      const others = g.members.filter((m) => m.capture?.captureId !== keep.capture?.captureId);
      const candidate =
        others.find((m) => m.capture?.captureId === this.compareCandidateId) || others[0] || null;
      return { group: g, keep, candidate, others };
    }

    _setCompareMode(mode) {
      this.compareMode = ["side", "split", "blink"].includes(mode) ? mode : "side";
      if (this.compareMode !== "blink") {
        this._stopAutoBlink();
      }
      this._syncViewModeButtons();
      this._drawStage();
    }

    _startAutoBlink() {
      this._stopAutoBlink();
      this.compareMode = "blink";
      this.autoBlinkTimer = setInterval(() => {
        if (!this.isOpen) {
          this._stopAutoBlink();
          return;
        }
        this.blinkShowB = !this.blinkShowB;
        this._drawStage();
      }, 750);
    }

    _stopAutoBlink() {
      if (this.autoBlinkTimer) {
        clearInterval(this.autoBlinkTimer);
        this.autoBlinkTimer = null;
      }
    }

    _adjustZoom(factor) {
      const next = Math.max(1.0, Math.min(12.0, this.zoom * factor));
      if (next === 1.0) {
        this.panX = 0.0;
        this.panY = 0.0;
      }
      this.zoom = next;
      this._drawStage();
    }

    _resetConfirm() {
      this.confirmingBatchDelete = false;
    }

    _syncModeButtons() {
      this._refs.modeBtns.forEach((btn) => {
        btn.classList.toggle("active", btn.dataset.dupMode === this.mode);
      });
      if (this._refs.btnSelectExact) {
        this._refs.btnSelectExact.classList.toggle("hidden", this.mode !== "pixel");
      }
    }

    _syncViewModeButtons() {
      this._refs.viewModeBtns.forEach((btn) => {
        btn.classList.toggle("active", btn.dataset.dupView === this.compareMode);
      });
      const isBlink = this.compareMode === "blink";
      this._refs.btnBlinkStep?.classList.toggle("hidden", !isBlink);
      this._refs.btnAutoBlink?.classList.toggle("hidden", !isBlink);
      if (this._refs.btnAutoBlink) {
        this._refs.btnAutoBlink.classList.toggle("active", Boolean(this.autoBlinkTimer));
        this._refs.btnAutoBlink.textContent = this.autoBlinkTimer ? "⏸ Pausar Blink" : "▶ Auto-Blink";
      }
    }

    _renderAll() {
      this._renderHeaderSubtitle();
      this._renderGroupList();
      this._renderWorkspace();
      this._renderFooter();
    }

    _renderHeaderSubtitle() {
      if (!this._refs.subtitle) return;
      if (!this.scanResult) return;
      const total = Number(this.scanResult.totalCapturesScanned || 0);
      const gCount = this.groups.length;
      if (gCount === 0) {
        this._refs.subtitle.textContent = `Nenhuma foto duplicada detectada nas ${total} capturas analisadas.`;
        return;
      }
      const remCount = Number(this.scanResult.removableCapturesCount || 0);
      const reclaim = formatBytes(this.scanResult.reclaimableBytes || 0);
      const engineNote =
        this.mode === "pixel"
          ? (this.scanResult.perceptualEngineActive ? "SHA-256 + Pixels Exatos" : "SHA-256 Exato")
          : "SHA-256 Exato (100% Idênticas)";
      this._refs.subtitle.textContent = `${gCount} grupo(s) idêntico(s) • ${remCount} cópia(s) duplicada(s) (${reclaim}) • Motor: ${engineNote}`;
    }

    _renderGroupList() {
      const listEl = this._refs.groupList;
      if (!listEl) return;

      if (this.groups.length === 0) {
        listEl.innerHTML = `
          <div class="dup-empty-side">
            <div class="dup-empty-icon">✓</div>
            <strong>Acervo sem duplicatas!</strong>
            <span>Nenhuma foto 100% idêntica encontrada (${this.mode === "pixel" ? "Arquivo SHA-256 ou Pixels Exatos" : "Arquivo SHA-256"}). Fotos diferentes da mesma região do céu não são misturadas aqui — use <em>⚙ Camadas</em> para gerenciá-las.</span>
          </div>
        `;
        return;
      }

      listEl.innerHTML = "";
      for (const g of this.groups) {
        const isActive = g.groupId === this.activeGroupId;
        const isIgnored = this.ignoredGroups.has(g.groupId);
        const keepId = this.keepByGroup.get(g.groupId) || g.recommendedKeepId;

        const card = document.createElement("div");
        card.className = `dup-group-card${isActive ? " active" : ""}${isIgnored ? " is-ignored" : ""}`;

        const selectedInGroup = (g.members || []).filter((m) =>
          this.selectedForDelete.has(m.capture?.captureId)
        );
        const selectedBytes = selectedInGroup.reduce((acc, m) => acc + Number(m.diskSizeBytes || 0), 0);

        const head = document.createElement("div");
        head.className = "dup-group-head";
        head.innerHTML = `
          <div class="dup-group-title-row">
            <span class="dup-group-num">Grupo #${g.groupId}</span>
            <span class="dup-kind-pill ${g.primaryKind === "EXACT_HASH" ? "is-exact" : ""}">${escapeHtml(g.primaryBadge)}</span>
          </div>
          <div class="dup-group-sub">
            <span>${g.members.length} fotos • ${Math.round(g.maxSimilarityPct)}% similar</span>
            <span>${selectedInGroup.length > 0 ? `Excluir ${selectedInGroup.length} (${formatBytes(selectedBytes)})` : "Mantendo todas"}</span>
          </div>
        `;
        head.addEventListener("click", () => this._selectGroup(g.groupId));
        card.appendChild(head);

        const membersWrap = document.createElement("div");
        membersWrap.className = "dup-group-members";

        for (const m of g.members || []) {
          const cap = m.capture;
          const cid = cap.captureId;
          const isKeep = cid === keepId;
          const isChecked = this.selectedForDelete.has(cid);
          const isComparing = isActive && (isKeep || cid === this.compareCandidateId);

          const row = document.createElement("div");
          row.className = `dup-member-row${isKeep ? " is-keep" : ""}${isChecked ? " is-delete" : ""}${isComparing ? " is-comparing" : ""}`;

          const fmt = cap.fileFormat || (cap.imageFileName?.split(".").pop() || "").toUpperCase();
          const bits = cap.bitsPerSample ? ` ${cap.bitsPerSample}b` : "";
          const sizeTxt = formatBytes(m.diskSizeBytes || cap.fileSizeBytes || 0);

          row.innerHTML = `
            <img class="dup-member-thumb" src="${escapeHtml(getThumbUrl(cap))}" alt="" loading="lazy" />
            <div class="dup-member-info">
              <div class="dup-member-name" title="${escapeHtml(getDisplayName(cap))}">${escapeHtml(getDisplayName(cap))}</div>
              <div class="dup-member-meta">${escapeHtml(fmt)}${escapeHtml(bits)} • ${escapeHtml(sizeTxt)} • ${escapeHtml(cap.status)}</div>
            </div>
            <div class="dup-member-actions"></div>
          `;

          row.addEventListener("click", (evt) => {
            if (evt.target.closest("button, input, label")) return;
            if (this.activeGroupId !== g.groupId) {
              this._selectGroup(g.groupId, true, !isKeep ? cid : null);
              return;
            }
            if (!isKeep) {
              this.compareCandidateId = cid;
              if (!this.multiSelectMode && !this.ignoredGroups.has(g.groupId)) {
                this._resetConfirm();
                this.selectedForDelete.clear();
                this.selectedForDelete.add(cid);
              }
            }
            this._renderAll();
          });

          const actionsEl = row.querySelector(".dup-member-actions");
          if (isKeep) {
            const keepTag = document.createElement("span");
            keepTag.className = "dup-keep-tag";
            keepTag.title = m.recommendationReason || "Foto escolhida para permanecer no acervo";
            keepTag.textContent = "★ Manter";
            actionsEl.appendChild(keepTag);
          } else {
            const btnKeep = document.createElement("button");
            btnKeep.type = "button";
            btnKeep.className = "btn-mini dup-btn-make-keep";
            btnKeep.title = "Definir esta foto como a principal a manter";
            btnKeep.textContent = "★";
            btnKeep.addEventListener("click", () => {
              this.activeGroupId = g.groupId;
              this._promoteToKeep(g, cid);
            });
            actionsEl.appendChild(btnKeep);

            const chkLabel = document.createElement("label");
            chkLabel.className = "dup-del-chk-wrap";
            chkLabel.title = "Marcar para excluir na limpeza";
            const chk = document.createElement("input");
            chk.type = "checkbox";
            chk.checked = isChecked;
            chk.addEventListener("change", () => {
              this._resetConfirm();
              if (chk.checked) {
                this.ignoredGroups.delete(g.groupId);
                this.selectedForDelete.add(cid);
                if (g.groupId !== this.activeGroupId || this.selectedForDelete.size > 1) {
                  this.multiSelectMode = true;
                }
              } else {
                this.selectedForDelete.delete(cid);
                if (this.selectedForDelete.size === 0) {
                  this.multiSelectMode = false;
                }
              }
              this._renderAll();
            });
            const trashSpan = document.createElement("span");
            trashSpan.textContent = "🗑";
            chkLabel.appendChild(chk);
            chkLabel.appendChild(trashSpan);
            actionsEl.appendChild(chkLabel);
          }

          membersWrap.appendChild(row);
        }

        const groupFoot = document.createElement("div");
        groupFoot.className = "dup-group-foot";
        const ignoreBtn = document.createElement("button");
        ignoreBtn.type = "button";
        ignoreBtn.className = "btn-mini";
        ignoreBtn.textContent = isIgnored ? "Reativar Grupo" : "Manter Ambas (Ignorar)";
        ignoreBtn.addEventListener("click", () => {
          this._resetConfirm();
          if (isIgnored) {
            this.ignoredGroups.delete(g.groupId);
            if (this.multiSelectMode) {
              for (const m of g.members || []) {
                const cid = m.capture?.captureId;
                if (cid && cid !== keepId) this.selectedForDelete.add(cid);
              }
            } else if (g.groupId === this.activeGroupId && this.compareCandidateId && this.compareCandidateId !== keepId) {
              this.selectedForDelete.clear();
              this.selectedForDelete.add(this.compareCandidateId);
            }
          } else {
            this.ignoredGroups.add(g.groupId);
            for (const m of g.members || []) {
              const cid = m.capture?.captureId;
              if (cid) this.selectedForDelete.delete(cid);
            }
          }
          this._renderAll();
        });
        groupFoot.appendChild(ignoreBtn);
        card.appendChild(membersWrap);
        card.appendChild(groupFoot);

        listEl.appendChild(card);
      }
    }

    _renderWorkspace() {
      const pair = this._getActivePair();
      if (!pair || !pair.keep || !pair.candidate) {
        if (this._refs.compareHeaderTitle) {
          this._refs.compareHeaderTitle.textContent = "Nenhuma duplicata selecionada";
        }
        if (this._refs.compareHeaderBadge) {
          this._refs.compareHeaderBadge.textContent = "";
          this._refs.compareHeaderBadge.classList.add("hidden");
        }
        if (this._refs.candidateTabs) this._refs.candidateTabs.innerHTML = "";
        if (this._refs.diffTableWrap) {
          this._refs.diffTableWrap.innerHTML = `<div class="dup-no-selection">Quando houver cópias 100% idênticas no acervo, compare os metadados e previews lado a lado aqui antes de limpar.</div>`;
        }
        if (this._refs.btnLocate) this._refs.btnLocate.classList.add("hidden");
        if (this._refs.btnSwapKeep) this._refs.btnSwapKeep.disabled = true;
        if (this._refs.btnToggleDeleteB) this._refs.btnToggleDeleteB.disabled = true;
        this._drawStage();
        return;
      }

      const { group, keep, candidate, others } = pair;
      const capA = keep.capture;
      const capB = candidate.capture;

      if (this._refs.compareHeaderTitle) {
        this._refs.compareHeaderTitle.textContent = `Grupo #${group.groupId}: ${getDisplayName(capA)} vs ${getDisplayName(capB)}`;
      }
      if (this._refs.compareHeaderBadge) {
        this._refs.compareHeaderBadge.textContent = `${candidate.matchBadge} (${Math.round(candidate.similarityPct)}%)`;
        this._refs.compareHeaderBadge.classList.remove("hidden");
      }

      // Tabs if group has 3+ photos
      if (this._refs.candidateTabs) {
        this._refs.candidateTabs.innerHTML = "";
        if (others.length > 1) {
          others.forEach((m, idx) => {
            const btn = document.createElement("button");
            btn.type = "button";
            const active = m.capture.captureId === capB.captureId;
            btn.className = `btn-mini${active ? " active" : ""}`;
            btn.textContent = `Cópia ${idx + 1}: ${getDisplayName(m.capture).slice(0, 18)}`;
            btn.addEventListener("click", () => {
              this.compareCandidateId = m.capture.captureId;
              if (!this.multiSelectMode && !this.ignoredGroups.has(group.groupId)) {
                this._resetConfirm();
                this.selectedForDelete.clear();
                this.selectedForDelete.add(m.capture.captureId);
              }
              this._renderAll();
            });
            this._refs.candidateTabs.appendChild(btn);
          });
        }
      }

      const hasCoords =
        (capA.solvedRaDeg != null && capA.solvedDecDeg != null) ||
        (capB.solvedRaDeg != null && capB.solvedDecDeg != null);
      this._refs.btnLocate?.classList.toggle("hidden", !hasCoords);

      if (this._refs.btnSwapKeep) {
        this._refs.btnSwapKeep.disabled = false;
      }
      if (this._refs.btnToggleDeleteB) {
        this._refs.btnToggleDeleteB.disabled = false;
        const marked = this.selectedForDelete.has(capB.captureId);
        this._refs.btnToggleDeleteB.classList.toggle("is-marked", marked);
        this._refs.btnToggleDeleteB.textContent = marked
          ? "✓ B Marcada p/ Excluir"
          : "🗑 Marcar B p/ Excluir";
      }

      this._renderDiffTable(keep, candidate);
      this._ensurePairImagesLoaded(capA, capB);
      this._drawStage();
    }

    _renderDiffTable(keepMember, candMember) {
      const wrap = this._refs.diffTableWrap;
      if (!wrap) return;
      const a = keepMember.capture;
      const b = candMember.capture;

      const cmpNum = (va, vb, higherIsBetter = true) => {
        const na = Number(va);
        const nb = Number(vb);
        if (!Number.isFinite(na) || !Number.isFinite(nb) || Math.abs(na - nb) < 1e-6) return [false, false];
        return higherIsBetter ? [na > nb, nb > na] : [na < nb, nb < na];
      };

      const [bitsWinA, bitsWinB] = cmpNum(a.bitsPerSample || 8, b.bitsPerSample || 8, true);
      const [expWinA, expWinB] = cmpNum(a.totalIntegrationSec || 0, b.totalIntegrationSec || 0, true);
      const [starsWinA, starsWinB] = cmpNum(a.matchedStars || 0, b.matchedStars || 0, true);
      const [rmsWinA, rmsWinB] = cmpNum(a.rmsErrorArcsec ?? Infinity, b.rmsErrorArcsec ?? Infinity, false);
      const [mpWinA, mpWinB] = cmpNum(
        (a.imageWidth || 0) * (a.imageHeight || 0),
        (b.imageWidth || 0) * (b.imageHeight || 0),
        true
      );

      const fmtA = `${a.fileFormat || "IMG"}${a.bitsPerSample ? ` (${a.bitsPerSample}-bit)` : ""} • ${formatBytes(keepMember.diskSizeBytes)}`;
      const fmtB = `${b.fileFormat || "IMG"}${b.bitsPerSample ? ` (${b.bitsPerSample}-bit)` : ""} • ${formatBytes(candMember.diskSizeBytes)}`;

      const resA = a.imageWidth && a.imageHeight ? `${a.imageWidth}×${a.imageHeight} (${a.megapixels || "--"} MP)` : "--";
      const resB = b.imageWidth && b.imageHeight ? `${b.imageWidth}×${b.imageHeight} (${b.megapixels || "--"} MP)` : "--";

      const expA = `${formatDuration(a.totalIntegrationSec)}${a.iso ? ` • ISO ${a.iso}` : ""}`;
      const expB = `${formatDuration(b.totalIntegrationSec)}${b.iso ? ` • ISO ${b.iso}` : ""}`;

      const wcsA =
        a.status === "COMPLETED"
          ? `${a.matchedStars ?? "--"}★ • RMS ${a.rmsErrorArcsec != null ? Number(a.rmsErrorArcsec).toFixed(2) + '"' : "--"}`
          : a.status;
      const wcsB =
        b.status === "COMPLETED"
          ? `${b.matchedStars ?? "--"}★ • RMS ${b.rmsErrorArcsec != null ? Number(b.rmsErrorArcsec).toFixed(2) + '"' : "--"}`
          : b.status;

      const shaNote = candMember.exactSha256Match
        ? `Idêntico (${escapeHtml(keepMember.sha256Short || "SHA-256")})`
        : `${escapeHtml(keepMember.sha256Short || "--")} vs ${escapeHtml(candMember.sha256Short || "--")}`;

      wrap.innerHTML = `
        <div class="dup-reason-banner">
          <strong>Diagnóstico:</strong> ${escapeHtml(candMember.recommendationReason)}
          • <strong>Sugestão:</strong> ${escapeHtml(keepMember.recommendationReason)}
        </div>
        <table class="dup-diff-table">
          <thead>
            <tr>
              <th>Critério Técnico</th>
              <th class="col-keep">★ Foto A (Manter): ${escapeHtml(getDisplayName(a))}</th>
              <th class="col-cand">Foto B (Comparada): ${escapeHtml(getDisplayName(b))}</th>
            </tr>
          </thead>
          <tbody>
            <tr>
              <td>Formato &amp; Disco</td>
              <td class="${bitsWinA ? "dup-win" : ""}">${escapeHtml(fmtA)}</td>
              <td class="${bitsWinB ? "dup-win" : ""}">${escapeHtml(fmtB)}</td>
            </tr>
            <tr>
              <td>Resolução</td>
              <td class="${mpWinA ? "dup-win" : ""}">${escapeHtml(resA)}</td>
              <td class="${mpWinB ? "dup-win" : ""}">${escapeHtml(resB)}</td>
            </tr>
            <tr>
              <td>Exposição &amp; ISO</td>
              <td class="${expWinA ? "dup-win" : ""}">${escapeHtml(expA)}</td>
              <td class="${expWinB ? "dup-win" : ""}">${escapeHtml(expB)}</td>
            </tr>
            <tr>
              <td>Astrometria WCS</td>
              <td class="${starsWinA || rmsWinA || (a.status === "COMPLETED" && b.status !== "COMPLETED") ? "dup-win" : ""}">${escapeHtml(wcsA)}</td>
              <td class="${starsWinB || rmsWinB || (b.status === "COMPLETED" && a.status !== "COMPLETED") ? "dup-win" : ""}">${escapeHtml(wcsB)}</td>
            </tr>
            <tr>
              <td>Captura / Importação</td>
              <td>${escapeHtml(formatDateShort(a.capturedAt || a.createdUtc))}</td>
              <td>${escapeHtml(formatDateShort(b.capturedAt || b.createdUtc))}</td>
            </tr>
            <tr>
              <td>Hash SHA-256</td>
              <td colspan="2" class="dup-mono-cell">${shaNote}</td>
            </tr>
          </tbody>
        </table>
      `;
    }

    _ensurePairImagesLoaded(capA, capB) {
      for (const cap of [capA, capB]) {
        if (!cap?.captureId) continue;
        if (this._imageCache.has(cap.captureId)) continue;
        const img = new Image();
        img.decoding = "async";
        img.onload = () => {
          if (this.isOpen) this._drawStage();
        };
        img.onerror = () => {
          img._failed = true;
          if (this.isOpen) this._drawStage();
        };
        img.src = getPreviewUrl(cap);
        this._imageCache.set(cap.captureId, img);
      }
    }

    _drawStage() {
      const canvas = this._refs.canvas;
      const wrap = this._refs.stageWrap;
      if (!canvas || !wrap) return;

      const dpr = Math.min(2, window.devicePixelRatio || 1);
      const cssW = Math.max(320, wrap.clientWidth || 640);
      const cssH = Math.max(210, wrap.clientHeight || 290);
      if (canvas.width !== Math.round(cssW * dpr) || canvas.height !== Math.round(cssH * dpr)) {
        canvas.width = Math.round(cssW * dpr);
        canvas.height = Math.round(cssH * dpr);
      }

      const ctx = canvas.getContext("2d");
      ctx.save();
      ctx.scale(dpr, dpr);
      ctx.fillStyle = "#04070d";
      ctx.fillRect(0, 0, cssW, cssH);

      const pair = this._getActivePair();
      if (!pair || !pair.keep || !pair.candidate) {
        ctx.fillStyle = "#8ca0bd";
        ctx.font = "13px Segoe UI, sans-serif";
        ctx.textAlign = "center";
        ctx.fillText("Sem capturas duplicadas para comparar", cssW / 2, cssH / 2);
        ctx.restore();
        return;
      }

      const capA = pair.keep.capture;
      const capB = pair.candidate.capture;
      const imgA = this._imageCache.get(capA.captureId);
      const imgB = this._imageCache.get(capB.captureId);

      const drawContained = (img, boxX, boxY, boxW, boxH, label, badgeColor) => {
        ctx.save();
        ctx.beginPath();
        ctx.rect(boxX, boxY, boxW, boxH);
        ctx.clip();

        if (!img || !img.complete || img.naturalWidth <= 0 || img._failed) {
          ctx.fillStyle = "#8ca0bd";
          ctx.font = "12px Segoe UI, sans-serif";
          ctx.textAlign = "center";
          ctx.fillText(img?._failed ? "Preview indisponível" : "Carregando imagem...", boxX + boxW / 2, boxY + boxH / 2);
        } else {
          const baseScale = Math.min((boxW - 12) / img.naturalWidth, (boxH - 12) / img.naturalHeight);
          const drawW = img.naturalWidth * baseScale * this.zoom;
          const drawH = img.naturalHeight * baseScale * this.zoom;
          const cx = boxX + boxW / 2 + this.panX;
          const cy = boxY + boxH / 2 + this.panY;
          ctx.imageSmoothingEnabled = this.zoom < 3.0;
          ctx.drawImage(img, cx - drawW / 2, cy - drawH / 2, drawW, drawH);
        }

        if (label) {
          ctx.font = "600 11px Segoe UI, sans-serif";
          const padX = 8;
          const textW = ctx.measureText(label).width;
          ctx.fillStyle = "rgba(5, 8, 15, 0.82)";
          ctx.fillRect(boxX + 8, boxY + 8, textW + padX * 2, 22);
          ctx.strokeStyle = badgeColor;
          ctx.lineWidth = 1;
          ctx.strokeRect(boxX + 8, boxY + 8, textW + padX * 2, 22);
          ctx.fillStyle = badgeColor;
          ctx.textAlign = "left";
          ctx.fillText(label, boxX + 8 + padX, boxY + 23);
        }
        ctx.restore();
      };

      const isMarkedB = this.selectedForDelete.has(capB.captureId);
      const labelA = `★ A (Manter): ${getDisplayName(capA)}`;
      const labelB = `${isMarkedB ? "🗑 " : ""}B (Comparada): ${getDisplayName(capB)}`;

      if (this.compareMode === "side") {
        const halfW = Math.floor(cssW / 2);
        drawContained(imgA, 0, 0, halfW - 1, cssH, labelA, "#22c55e");
        drawContained(imgB, halfW + 1, 0, cssW - halfW - 1, cssH, labelB, isMarkedB ? "#ef4444" : "#38bdf8");
        ctx.fillStyle = "#1e2d45";
        ctx.fillRect(halfW - 1, 0, 2, cssH);
      } else if (this.compareMode === "split") {
        const splitX = Math.round(cssW * this.splitRatio);
        // Full box coordinates for both so they overlay pixel-aligned!
        ctx.save();
        ctx.beginPath();
        ctx.rect(0, 0, splitX, cssH);
        ctx.clip();
        drawContained(imgA, 0, 0, cssW, cssH, null, "#22c55e");
        ctx.restore();

        ctx.save();
        ctx.beginPath();
        ctx.rect(splitX, 0, cssW - splitX, cssH);
        ctx.clip();
        drawContained(imgB, 0, 0, cssW, cssH, null, "#ef4444");
        ctx.restore();

        // Split handle line
        ctx.strokeStyle = "#38bdf8";
        ctx.lineWidth = 2;
        ctx.beginPath();
        ctx.moveTo(splitX, 0);
        ctx.lineTo(splitX, cssH);
        ctx.stroke();

        ctx.fillStyle = "#0c121e";
        ctx.beginPath();
        ctx.arc(splitX, cssH / 2, 13, 0, Math.PI * 2);
        ctx.fill();
        ctx.stroke();
        ctx.fillStyle = "#e2e8f0";
        ctx.font = "bold 11px Segoe UI, sans-serif";
        ctx.textAlign = "center";
        ctx.fillText("↔", splitX, cssH / 2 + 4);

        // Corner labels
        drawContainedLabelOnly(ctx, 8, 8, labelA, "#22c55e");
        drawContainedLabelOnly(ctx, cssW - 8, 8, labelB, isMarkedB ? "#ef4444" : "#38bdf8", true);
      } else {
        // Blink comparator
        const activeImg = this.blinkShowB ? imgB : imgA;
        const activeLbl = this.blinkShowB ? `[BLINK: FOTO B] ${labelB}` : `[BLINK: FOTO A] ${labelA}`;
        const activeCol = this.blinkShowB ? (isMarkedB ? "#ef4444" : "#38bdf8") : "#22c55e";
        drawContained(activeImg, 0, 0, cssW, cssH, activeLbl, activeCol);
      }

      if (this.zoom > 1.01) {
        const zTxt = `${this.zoom.toFixed(1)}×`;
        ctx.font = "11px Consolas, monospace";
        ctx.fillStyle = "rgba(5, 8, 15, 0.8)";
        ctx.fillRect(cssW - 56, cssH - 26, 48, 18);
        ctx.fillStyle = "#38bdf8";
        ctx.textAlign = "center";
        ctx.fillText(zTxt, cssW - 32, cssH - 13);
      }

      ctx.restore();
    }

    _renderFooter() {
      const count = this.selectedForDelete.size;
      let totalBytes = 0;
      for (const g of this.groups) {
        for (const m of g.members || []) {
          if (this.selectedForDelete.has(m.capture?.captureId)) {
            totalBytes += Number(m.diskSizeBytes || 0);
          }
        }
      }

      const activeGroup = this._getActiveGroup();
      const isSingleActive =
        count === 1 &&
        activeGroup &&
        this.compareCandidateId &&
        this.selectedForDelete.has(this.compareCandidateId);

      if (this._refs.footerSummary) {
        this._refs.footerSummary.textContent =
          count > 0
            ? isSingleActive
              ? `Comparação atual (Grupo #${activeGroup.groupId}): 1 cópia marcada • ${formatBytes(totalBytes)} será liberado`
              : `${count} foto(s) marcada(s) para limpeza • ${formatBytes(totalBytes)} serão liberados`
            : "Nenhuma foto marcada para exclusão.";
      }

      if (this._refs.btnCancelConfirm) {
        this._refs.btnCancelConfirm.classList.toggle("hidden", !this.confirmingBatchDelete);
      }

      if (this._refs.btnCleanSelected) {
        this._refs.btnCleanSelected.disabled = count === 0 || this.isDeleting || this.isLoading;
        if (this.isDeleting) {
          this._refs.btnCleanSelected.textContent = "Limpando duplicadas...";
        } else if (this.confirmingBatchDelete) {
          this._refs.btnCleanSelected.textContent = isSingleActive
            ? `⚠ Confirmar Exclusão desta Cópia`
            : `⚠ Confirmar Exclusão de ${count} Foto(s)`;
        } else {
          this._refs.btnCleanSelected.textContent =
            count > 0
              ? isSingleActive
                ? `🗑 Limpar Cópia Atual (${formatBytes(totalBytes)})`
                : `🗑 Limpar ${count} Repetida(s) (${formatBytes(totalBytes)})`
              : "🗑 Limpar Selecionadas";
        }
      }
    }

    async _handleBatchCleanClick() {
      const ids = Array.from(this.selectedForDelete);
      if (ids.length === 0 || this.isDeleting) return;

      if (!this.confirmingBatchDelete) {
        this.confirmingBatchDelete = true;
        this._renderFooter();
        return;
      }

      this.isDeleting = true;
      this._renderFooter();

      try {
        const res = await fetch("/api/captures/delete-batch", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            captureIds: ids,
            reprocess: true,
          }),
        });

        if (!res.ok) {
          const errBody = await res.json().catch(() => ({}));
          throw new Error(errBody.error || `Erro HTTP ${res.status}`);
        }

        const result = await res.json();
        this.confirmingBatchDelete = false;
        this.onCleaned(result);
        await this.scan();
      } catch (err) {
        if (this._refs.footerSummary) {
          this._refs.footerSummary.textContent = `Erro ao limpar duplicadas: ${err?.message || "Tente novamente."}`;
        }
      } finally {
        this.isDeleting = false;
        this._renderFooter();
      }
    }
  }

  function drawContainedLabelOnly(ctx, x, y, label, color, alignRight = false) {
    ctx.save();
    ctx.font = "600 11px Segoe UI, sans-serif";
    const padX = 8;
    const textW = ctx.measureText(label).width;
    const boxW = textW + padX * 2;
    const bx = alignRight ? x - boxW : x;
    ctx.fillStyle = "rgba(5, 8, 15, 0.84)";
    ctx.fillRect(bx, y, boxW, 22);
    ctx.strokeStyle = color;
    ctx.lineWidth = 1;
    ctx.strokeRect(bx, y, boxW, 22);
    ctx.fillStyle = color;
    ctx.textAlign = "left";
    ctx.fillText(label, bx + padX, y + 15);
    ctx.restore();
  }

  window.DuplicateComparatorModal = DuplicateComparatorModal;
})();
