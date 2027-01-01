/* StellarApp — AstroStacker Android APK download modal & admin upload controls. */
(() => {
  const btnOpen = document.getElementById("btnAppDownload");
  const modal = document.getElementById("appDownloadModal");
  const btnClose = document.getElementById("btnCloseAppDownloadModal");
  const btnCloseFooter = document.getElementById("btnCloseAppDownloadFooter");
  const btnRefresh = document.getElementById("btnAppDlRefresh");

  const elLoading = document.getElementById("appDlLoading");
  const elAvailable = document.getElementById("appDlAvailable");
  const elMissing = document.getElementById("appDlMissing");
  const elFileName = document.getElementById("appDlFileName");
  const elVersionBadge = document.getElementById("appDlVersionBadge");
  const elPrimaryBtn = document.getElementById("appDlPrimaryBtn");
  const elSize = document.getElementById("appDlSize");
  const elUpdated = document.getElementById("appDlUpdated");
  const elShortUrl = document.getElementById("appDlShortUrl");
  const elOriginUrl = document.getElementById("appDlOriginUrl");
  const elSha256 = document.getElementById("appDlSha256");

  const btnCopyShort = document.getElementById("btnAppDlCopyShort");
  const btnCopyOrigin = document.getElementById("btnAppDlCopyOrigin");
  const btnCopySha = document.getElementById("btnAppDlCopySha");

  // System dashboard Card C elements (admin)
  const sysStatusText = document.getElementById("sysApkStatusText");
  const sysBadge = document.getElementById("sysApkBadge");
  const sysDownloadLink = document.getElementById("sysApkDownloadLink");
  const btnSysCopyLink = document.getElementById("btnSysApkCopyLink");
  const btnSysDelete = document.getElementById("btnSysApkDelete");
  const sysUploadForm = document.getElementById("sysApkUploadForm");
  const sysFileInput = document.getElementById("sysApkFileInput");
  const btnSysUpload = document.getElementById("btnSysApkUpload");
  const sysUploadMsg = document.getElementById("sysApkUploadMsg");
  const sysProgressWrap = document.getElementById("sysApkUploadProgressWrap");
  const sysProgressFill = document.getElementById("sysApkUploadProgressFill");

  let latestInfo = null;

  function formatBytes(bytes) {
    const n = Number(bytes);
    if (!Number.isFinite(n) || n <= 0) return "--";
    if (n < 1024) return `${n} B`;
    if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`;
    return `${(n / (1024 * 1024)).toFixed(2)} MB`;
  }

  function formatLocalDate(iso) {
    if (!iso) return "--";
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return String(iso);
    return d.toLocaleString("pt-BR", {
      day: "2-digit",
      month: "2-digit",
      year: "numeric",
      hour: "2-digit",
      minute: "2-digit",
    });
  }

  async function copyText(text, btn) {
    if (!text) return;
    let ok = false;
    if (navigator.clipboard && navigator.clipboard.writeText) {
      try {
        await navigator.clipboard.writeText(text);
        ok = true;
      } catch {}
    }
    if (!ok) {
      const ta = document.createElement("textarea");
      ta.value = text;
      ta.style.position = "fixed";
      ta.style.opacity = "0";
      document.body.appendChild(ta);
      ta.select();
      try {
        ok = document.execCommand("copy");
      } catch {}
      document.body.removeChild(ta);
    }
    if (btn) {
      const prev = btn.textContent;
      btn.textContent = ok ? "Copiado!" : "Falhou";
      setTimeout(() => {
        if (document.body.contains(btn)) btn.textContent = prev;
      }, 1500);
    }
  }

  function getDirectShortUrl(info) {
    const path = (info && info.shortDownloadUrl) || "/download/apk";
    return `${window.location.origin}${path}`;
  }

  function renderInfo(info) {
    latestInfo = info || { available: false };
    const available = Boolean(latestInfo.available);
    const shortUrl = getDirectShortUrl(latestInfo);
    const downloadUrl = latestInfo.downloadUrl || "/api/app/android/download";

    if (btnOpen) {
      btnOpen.classList.toggle("has-apk", available);
    }

    if (elLoading) elLoading.classList.add("hidden");
    if (elAvailable) elAvailable.classList.toggle("hidden", !available);
    if (elMissing) elMissing.classList.toggle("hidden", available);

    if (available) {
      if (elFileName) elFileName.textContent = latestInfo.fileName || "AstroStacker.apk";
      if (elVersionBadge) {
        if (latestInfo.versionHint) {
          elVersionBadge.textContent = `v${latestInfo.versionHint}`;
          elVersionBadge.classList.remove("hidden");
        } else {
          elVersionBadge.classList.add("hidden");
        }
      }
      if (elPrimaryBtn) {
        elPrimaryBtn.href = downloadUrl;
        elPrimaryBtn.setAttribute("download", latestInfo.fileName || "AstroStacker.apk");
      }
      if (elSize) elSize.textContent = formatBytes(latestInfo.sizeBytes);
      if (elUpdated) elUpdated.textContent = formatLocalDate(latestInfo.updatedUtc);
      if (elShortUrl) elShortUrl.textContent = shortUrl;
      if (elOriginUrl) elOriginUrl.textContent = window.location.origin;
      if (elSha256) elSha256.textContent = latestInfo.sha256 || "--";
    }

    // Update Card C (System tab)
    if (sysBadge) {
      if (available) {
        sysBadge.textContent = latestInfo.versionHint ? `v${latestInfo.versionHint}` : "Disponível";
        sysBadge.className = "hw-badge hw-badge-gpu";
      } else {
        sysBadge.textContent = "Ausente";
        sysBadge.className = "hw-badge hw-badge-warn";
      }
    }
    if (sysStatusText) {
      if (available) {
        sysStatusText.textContent = `${latestInfo.fileName} • ${formatBytes(latestInfo.sizeBytes)} • ${formatLocalDate(latestInfo.updatedUtc)}`;
      } else {
        sysStatusText.textContent = "Nenhum APK publicado em data/apk ou android-astrostacker/dist.";
      }
    }
    if (sysDownloadLink) {
      sysDownloadLink.href = downloadUrl;
      sysDownloadLink.setAttribute("download", latestInfo.fileName || "AstroStacker.apk");
      sysDownloadLink.classList.toggle("hidden", !available);
    }
    if (btnSysCopyLink) btnSysCopyLink.classList.toggle("hidden", !available);
    if (btnSysDelete) {
      const canDelete = available && latestInfo.source === "data/apk";
      btnSysDelete.classList.toggle("hidden", !canDelete);
    }
  }

  async function fetchApkStatus() {
    try {
      const res = await fetch("/api/app/android", { cache: "no-store" });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const data = await res.json();
      renderInfo(data);
    } catch {
      renderInfo({ available: false });
    }
  }

  function openModal() {
    if (!modal) return;
    modal.classList.remove("hidden");
    fetchApkStatus();
  }

  function closeModal() {
    if (!modal) return;
    modal.classList.add("hidden");
  }

  if (btnOpen) btnOpen.addEventListener("click", openModal);
  if (btnClose) btnClose.addEventListener("click", closeModal);
  if (btnCloseFooter) btnCloseFooter.addEventListener("click", closeModal);
  if (btnRefresh) btnRefresh.addEventListener("click", () => fetchApkStatus());

  if (modal) {
    modal.addEventListener("click", (e) => {
      if (e.target === modal) closeModal();
    });
  }

  if (btnCopyShort) {
    btnCopyShort.addEventListener("click", () => copyText(getDirectShortUrl(latestInfo), btnCopyShort));
  }
  if (btnCopyOrigin) {
    btnCopyOrigin.addEventListener("click", () => copyText(window.location.origin, btnCopyOrigin));
  }
  if (btnCopySha) {
    btnCopySha.addEventListener("click", () => copyText(latestInfo && latestInfo.sha256, btnCopySha));
  }
  if (btnSysCopyLink) {
    btnSysCopyLink.addEventListener("click", () => copyText(getDirectShortUrl(latestInfo), btnSysCopyLink));
  }

  if (btnSysDelete) {
    btnSysDelete.addEventListener("click", async () => {
      if (!window.confirm("Remover o APK publicado em data/apk/?")) return;
      btnSysDelete.disabled = true;
      if (sysUploadMsg) sysUploadMsg.textContent = "Removendo...";
      try {
        const res = await fetch("/api/app/android", { method: "DELETE" });
        const body = await res.json().catch(() => ({}));
        if (!res.ok) throw new Error(body.error || `Erro HTTP ${res.status}`);
        if (sysUploadMsg) sysUploadMsg.textContent = "APK removido.";
        await fetchApkStatus();
      } catch (err) {
        if (sysUploadMsg) sysUploadMsg.textContent = err.message || "Falha ao remover APK.";
      } finally {
        btnSysDelete.disabled = false;
      }
    });
  }

  if (sysUploadForm) {
    sysUploadForm.addEventListener("submit", (e) => {
      e.preventDefault();
      const file = sysFileInput && sysFileInput.files && sysFileInput.files[0];
      if (!file) return;

      const fd = new FormData();
      fd.append("apk", file, file.name);

      if (btnSysUpload) btnSysUpload.disabled = true;
      if (sysUploadMsg) sysUploadMsg.textContent = "Enviando APK...";
      if (sysProgressWrap) sysProgressWrap.classList.remove("hidden");
      if (sysProgressFill) sysProgressFill.style.width = "0%";

      const xhr = new XMLHttpRequest();
      xhr.open("POST", "/api/app/android/upload", true);
      xhr.upload.addEventListener("progress", (ev) => {
        if (!ev.lengthComputable) return;
        const pct = Math.min(100, Math.round((ev.loaded / ev.total) * 100));
        if (sysProgressFill) sysProgressFill.style.width = `${pct}%`;
        if (sysUploadMsg) sysUploadMsg.textContent = `Enviando... ${pct}%`;
      });

      xhr.addEventListener("load", () => {
        if (btnSysUpload) btnSysUpload.disabled = false;
        let body = {};
        try {
          body = JSON.parse(xhr.responseText || "{}");
        } catch {}

        if (xhr.status >= 200 && xhr.status < 300) {
          if (sysProgressFill) sysProgressFill.style.width = "100%";
          if (sysUploadMsg) sysUploadMsg.textContent = "APK publicado com sucesso!";
          if (sysFileInput) sysFileInput.value = "";
          renderInfo(body);
          setTimeout(() => {
            if (sysProgressWrap) sysProgressWrap.classList.add("hidden");
          }, 1800);
        } else {
          if (sysProgressWrap) sysProgressWrap.classList.add("hidden");
          if (sysUploadMsg) sysUploadMsg.textContent = body.error || `Falha no envio (HTTP ${xhr.status}).`;
        }
      });

      xhr.addEventListener("error", () => {
        if (btnSysUpload) btnSysUpload.disabled = false;
        if (sysProgressWrap) sysProgressWrap.classList.add("hidden");
        if (sysUploadMsg) sysUploadMsg.textContent = "Erro de rede ao enviar APK.";
      });

      xhr.send(fd);
    });
  }

  // Refresh when the System diagnostic button is clicked too
  const btnSystemRefresh = document.getElementById("btnSystemRefresh");
  if (btnSystemRefresh) {
    btnSystemRefresh.addEventListener("click", () => fetchApkStatus());
  }

  fetchApkStatus();
})();
