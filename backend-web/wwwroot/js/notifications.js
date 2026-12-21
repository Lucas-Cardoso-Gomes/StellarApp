/* StellarApp — Capture Status Transition Notifications
 * Watches VersionPoller diffs on captures; notifies on transition to COMPLETED or FAILED
 * via in-app toast and optional Web Notification API alert. */
(() => {
  const U = window.SkyUtil;
  const App = window.StellarApp;
  if (!U || !App) return;

  const LS_WEB_NOTIF = "stellar_web_notifications_v1";
  const PROCESSING = new Set(["PENDING", "SOLVING_WCS", "BLENDING_MOSAIC", "GENERATING_TILES"]);

  let webNotifEnabled = Boolean(U.lsGet(LS_WEB_NOTIF, false));
  let initialized = false;

  function displayNameOf(cap) {
    if (cap?.imageFileName && !/^input\./i.test(cap.imageFileName)) return cap.imageFileName;
    return `Captura ${String(cap?.captureId || "").slice(0, 8)}`;
  }

  function fireWebNotification(title, body) {
    if (!webNotifEnabled) return;
    if (typeof Notification === "undefined" || Notification.permission !== "granted") return;
    try {
      new Notification(title, { body, icon: "/icon.svg" });
    } catch {}
  }

  function updateNotifButton() {
    if (!notifBtn) return;
    const supported = typeof Notification !== "undefined";
    if (!supported) {
      notifBtn.classList.add("hidden");
      return;
    }
    const active = webNotifEnabled && Notification.permission === "granted";
    notifBtn.classList.toggle("active", active);
    notifBtn.textContent = active ? "🔔 Alertas" : "🔕 Alertas";
    notifBtn.title = active
      ? "Alertas do navegador ativos ao concluir/falhar capturas (clique para desativar)"
      : "Ativar notificações do navegador quando capturas concluírem ou falharem";
  }

  const notifBtn = U.addToolButton({
    id: "btnToggleWebNotif",
    label: "🔕 Alertas",
    title: "Ativar notificações do navegador para status das capturas",
    order: 85,
    onClick: async () => {
      if (typeof Notification === "undefined") return;
      if (webNotifEnabled && Notification.permission === "granted") {
        webNotifEnabled = false;
        U.lsSet(LS_WEB_NOTIF, false);
        updateNotifButton();
        App.toast("notif_pref", {
          kind: "info",
          title: "Notificações do navegador desativadas",
          detail: "Os avisos internos na página continuam ativos.",
          autoHideMs: 3000,
        });
        return;
      }
      if (Notification.permission === "denied") {
        App.toast("notif_denied", {
          kind: "warn",
          title: "Notificações bloqueadas no navegador",
          detail: "Libere a permissão nas configurações do site para receber alertas.",
          autoHideMs: 4500,
        });
        return;
      }
      try {
        const perm = await Notification.requestPermission();
        webNotifEnabled = perm === "granted";
        U.lsSet(LS_WEB_NOTIF, webNotifEnabled);
        updateNotifButton();
        App.toast("notif_pref", {
          kind: webNotifEnabled ? "ok" : "warn",
          title: webNotifEnabled ? "Alertas do navegador ativados" : "Permissão não concedida",
          detail: webNotifEnabled
            ? "Você será avisado quando novas capturas forem concluídas ou falharem."
            : "Os avisos continuarão aparecendo dentro da interface.",
          autoHideMs: 3500,
        });
      } catch {}
    },
  });

  updateNotifButton();

  App.on("captures", ({ captures, prevById }) => {
    if (!Array.isArray(captures)) return;
    if (!initialized) {
      initialized = true;
      return;
    }
    if (!(prevById instanceof Map) || prevById.size === 0) return;

    for (const cap of captures) {
      const prev = prevById.get(cap.captureId);
      const prevStatus = prev ? prev.status : null;
      const nextStatus = cap.status;
      if (prevStatus === nextStatus) continue;

      const cameFromProcessing = prevStatus && PROCESSING.has(prevStatus);
      const isNewTerminal = !prev && (nextStatus === "COMPLETED" || nextStatus === "FAILED");
      if (!cameFromProcessing && !isNewTerminal) continue;

      const name = displayNameOf(cap);
      if (nextStatus === "COMPLETED") {
        const parts = [];
        if (cap.solvedRaDeg != null && cap.solvedDecDeg != null) {
          parts.push(`RA ${U.formatRaHms(cap.solvedRaDeg)} • Dec ${U.formatDecDms(cap.solvedDecDeg)}`);
        }
        if (cap.matchedStars != null) parts.push(`${cap.matchedStars}★`);
        if (cap.qualityScore != null) parts.push(`Qual. ${Math.round(Number(cap.qualityScore))}/100`);
        const detail = parts.join(" • ") || "Integrada ao mosaico celeste.";
        App.toast(`cap_done_${cap.captureId}`, {
          kind: "ok",
          title: `Captura concluída: ${name}`,
          detail,
          autoHideMs: 6500,
        });
        fireWebNotification(`Captura concluída: ${name}`, detail);
      } else if (nextStatus === "FAILED") {
        const detail = cap.errorMessage || "Falha ao resolver astrometria.";
        App.toast(`cap_fail_${cap.captureId}`, {
          kind: "err",
          title: `Falha na captura: ${name}`,
          detail,
          autoHideMs: 8000,
        });
        fireWebNotification(`Falha na captura: ${name}`, detail);
      }
    }
  });
})();
