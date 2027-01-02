/* StellarApp — PWA registration (secure context only) & offline/install status. */
(() => {
  let deferredInstallPrompt = null;

  let swUpdatePromptShown = false;

  function showSwUpdateToast() {
    if (swUpdatePromptShown) return;
    swUpdatePromptShown = true;
    window.StellarApp?.toast("sw_update", {
      kind: "info",
      title: "Nova versão do site disponível",
      detail: "Clique em Recarregar para aplicar as atualizações mais recentes.",
      autoHideMs: 0,
    });
    const toastHost = document.getElementById("toastContainer");
    if (toastHost && !toastHost.querySelector(".sw-reload-btn")) {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "btn btn-primary btn-sm sw-reload-btn";
      btn.style.marginTop = "6px";
      btn.textContent = "↻ Recarregar agora";
      btn.addEventListener("click", () => window.location.reload());
      const lastCard = toastHost.lastElementChild;
      if (lastCard) lastCard.appendChild(btn);
    }
  }

  function registerSw() {
    if (!window.isSecureContext || !("serviceWorker" in navigator)) return;
    let hadController = Boolean(navigator.serviceWorker.controller);

    navigator.serviceWorker.addEventListener("controllerchange", () => {
      if (hadController) {
        showSwUpdateToast();
      } else {
        hadController = true;
      }
    });

    navigator.serviceWorker
      .register("/sw.js", { scope: "/" })
      .then((reg) => {
        if (reg.waiting && hadController) {
          showSwUpdateToast();
        }
        reg.addEventListener("updatefound", () => {
          const worker = reg.installing;
          if (!worker) return;
          worker.addEventListener("statechange", () => {
            if (worker.state === "installed" && navigator.serviceWorker.controller) {
              showSwUpdateToast();
            }
          });
        });
      })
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
