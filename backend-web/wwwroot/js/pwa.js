/* StellarApp — PWA registration (secure context only) & offline/install status. */
(() => {
  let deferredInstallPrompt = null;

  function registerSw() {
    if (!window.isSecureContext || !("serviceWorker" in navigator)) return;
    navigator.serviceWorker
      .register("/sw.js", { scope: "/" })
      .catch((err) => console.info("[PWA] Service worker não registrado:", err?.message || err));
  }

  window.addEventListener("beforeinstallprompt", (e) => {
    e.preventDefault();
    deferredInstallPrompt = e;
    const btn = window.SkyUtil?.addToolButton({
      id: "btnPwaInstall",
      label: "⬇ App",
      title: "Instalar Observatório Celeste como aplicativo (PWA)",
      order: 95,
      onClick: async () => {
        if (!deferredInstallPrompt) return;
        deferredInstallPrompt.prompt();
        try {
          await deferredInstallPrompt.userChoice;
        } catch {}
        deferredInstallPrompt = null;
        btn?.remove();
      },
    });
  });

  window.addEventListener("offline", () => {
    window.StellarApp?.toast("pwa_offline", {
      kind: "warn",
      title: "Modo offline ativo",
      detail: "Exibindo dados e tiles em cache local até a conexão retornar.",
      autoHideMs: 5000,
    });
  });

  window.addEventListener("online", () => {
    window.StellarApp?.dismissToast("pwa_offline");
    window.StellarApp?.toast("pwa_online", {
      kind: "ok",
      title: "Conexão restabelecida",
      detail: "Sincronizando dados com o observatório.",
      autoHideMs: 3000,
    });
    window.StellarApp?.getVersionPoller?.()?.checkNow?.();
  });

  if (document.readyState === "complete") {
    registerSw();
  } else {
    window.addEventListener("load", registerSw);
  }
})();
