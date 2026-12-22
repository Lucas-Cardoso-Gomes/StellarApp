/* StellarApp — accessible modal dialogs (role/aria, focus trap, Esc, focus restore)
 * and automatic aria-labels for icon-only buttons. Works with the existing
 * ".modal-backdrop.hidden" convention through a MutationObserver, so the feature
 * modules don't need to know about it. */
(() => {
  const FOCUSABLE =
    'a[href], area[href], button:not([disabled]), input:not([disabled]):not([type="hidden"]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"]), [contenteditable="true"]';

  const ICON_LABELS = {
    "✕": "Fechar",
    "×": "Fechar",
    "+": "Aproximar",
    "−": "Afastar",
    "-": "Afastar",
    "⌂": "Restaurar visualização",
    "⏮": "Anterior",
    "⏭": "Próxima",
    "▶": "Reproduzir",
    "⏸": "Pausar",
    "1×": "Zoom padrão",
    "🔍": "Ampliar",
    "⚙": "Configurar",
    "★": "Favorito",
    "🗑": "Excluir",
  };

  const openStack = []; // [{ el, restoreTo }]
  let idSeq = 0;

  function isVisible(el) {
    if (!el || el.classList.contains("hidden")) return false;
    const st = window.getComputedStyle(el);
    return st.display !== "none" && st.visibility !== "hidden";
  }

  function focusablesIn(el) {
    return Array.from(el.querySelectorAll(FOCUSABLE)).filter((n) => {
      if (n.closest(".hidden")) return false;
      return n.offsetParent !== null || n === document.activeElement;
    });
  }

  function enhanceDialog(el) {
    if (!el || el.dataset.a11yDialog === "1") return;
    el.dataset.a11yDialog = "1";
    if (!el.hasAttribute("role")) el.setAttribute("role", "dialog");
    el.setAttribute("aria-modal", "true");
    if (!el.hasAttribute("aria-labelledby") && !el.hasAttribute("aria-label")) {
      const heading = el.querySelector("h1, h2, h3, h4");
      if (heading) {
        if (!heading.id) heading.id = `dlgTitle${++idSeq}`;
        el.setAttribute("aria-labelledby", heading.id);
      }
    }
    if (el.classList.contains("hidden")) el.setAttribute("aria-hidden", "true");
  }

  function findCloseButton(el) {
    const explicit = el.querySelector("[data-modal-close]");
    if (explicit) return explicit;
    const candidates = Array.from(el.querySelectorAll("button")).filter((b) => !b.disabled && !b.closest(".hidden"));
    return (
      candidates.find((b) => /^btnClose/i.test(b.id || "")) ||
      candidates.find((b) => /^(✕|×)$/.test((b.textContent || "").trim())) ||
      candidates.find((b) => /^btnCancel/i.test(b.id || "")) ||
      null
    );
  }

  function onOpened(el) {
    if (openStack.some((s) => s.el === el)) return;
    const restoreTo = document.activeElement && document.activeElement !== document.body ? document.activeElement : null;
    openStack.push({ el, restoreTo });
    el.removeAttribute("aria-hidden");
    requestAnimationFrame(() => {
      if (!isVisible(el)) return;
      if (el.contains(document.activeElement)) return;
      const preferred = el.querySelector("[autofocus], input:not([type=hidden]):not([disabled])");
      const list = focusablesIn(el);
      const target = preferred && preferred.offsetParent !== null ? preferred : list[0];
      if (target) {
        try {
          target.focus({ preventScroll: true });
        } catch {}
      } else {
        el.setAttribute("tabindex", "-1");
        el.focus({ preventScroll: true });
      }
    });
  }

  function onClosed(el) {
    el.setAttribute("aria-hidden", "true");
    const idx = openStack.findIndex((s) => s.el === el);
    if (idx < 0) return;
    const [entry] = openStack.splice(idx, 1);
    const restore = entry.restoreTo;
    if (restore && document.body.contains(restore) && !restore.closest(".hidden")) {
      requestAnimationFrame(() => {
        try {
          restore.focus({ preventScroll: true });
        } catch {}
      });
    }
  }

  function topDialog() {
    for (let i = openStack.length - 1; i >= 0; i--) {
      if (isVisible(openStack[i].el)) return openStack[i].el;
    }
    return null;
  }

  document.addEventListener(
    "keydown",
    (e) => {
      const dlg = topDialog();
      if (!dlg) return;
      if (e.key === "Tab") {
        const list = focusablesIn(dlg);
        if (!list.length) {
          e.preventDefault();
          return;
        }
        const first = list[0];
        const last = list[list.length - 1];
        if (!dlg.contains(document.activeElement)) {
          e.preventDefault();
          first.focus();
        } else if (e.shiftKey && document.activeElement === first) {
          e.preventDefault();
          last.focus();
        } else if (!e.shiftKey && document.activeElement === last) {
          e.preventDefault();
          first.focus();
        }
      } else if (e.key === "Escape") {
        // Modals that implement Esc themselves opt out with data-esc="self".
        if (dlg.dataset.esc === "self") return;
        const btn = findCloseButton(dlg);
        if (btn) {
          e.preventDefault();
          e.stopPropagation();
          btn.click();
        }
      }
    },
    true
  );

  function labelIconButton(btn) {
    if (!btn || btn.hasAttribute("aria-label")) return;
    const txt = (btn.textContent || "").trim();
    if (!txt || txt.length > 3) return;
    if (/[A-Za-zÀ-ÿ0-9]{2,}/.test(txt)) return;
    const label = btn.getAttribute("title") || ICON_LABELS[txt];
    if (label) btn.setAttribute("aria-label", label);
  }

  function scan(root) {
    if (!root || root.nodeType !== 1) return;
    if (root.matches && root.matches(".modal-backdrop")) enhanceDialog(root);
    root.querySelectorAll && root.querySelectorAll(".modal-backdrop").forEach(enhanceDialog);
    if (root.matches && root.matches("button")) labelIconButton(root);
    root.querySelectorAll && root.querySelectorAll("button").forEach(labelIconButton);
  }

  const observer = new MutationObserver((mutations) => {
    for (const m of mutations) {
      if (m.type === "attributes" && m.attributeName === "class") {
        const el = m.target;
        if (!el.classList || !el.classList.contains("modal-backdrop")) continue;
        const wasHidden = String(m.oldValue || "").split(/\s+/).includes("hidden");
        const nowHidden = el.classList.contains("hidden");
        if (wasHidden && !nowHidden) onOpened(el);
        else if (!wasHidden && nowHidden) onClosed(el);
      } else if (m.type === "childList") {
        m.addedNodes.forEach((n) => scan(n));
      }
    }
  });

  function init() {
    scan(document.body);
    observer.observe(document.body, {
      subtree: true,
      childList: true,
      attributes: true,
      attributeFilter: ["class"],
      attributeOldValue: true,
    });
    document.querySelectorAll(".modal-backdrop:not(.hidden)").forEach(onOpened);
  }

  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", init);
  } else {
    init();
  }

  window.ModalA11y = { enhanceDialog, topDialog };
})();
