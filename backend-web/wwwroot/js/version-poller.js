/* StellarApp — cheap change detection via GET /api/version.
 * - polls every ~2 s, never overlapping (in-flight guard + AbortController timeout)
 * - pauses while the tab is hidden, checks immediately when it becomes visible
 * - falls back to legacy periodic refresh when the endpoint is missing (404) */
(() => {
  class VersionPoller {
    constructor({ intervalMs = 2000, legacyIntervalMs = 3000, timeoutMs = 8000, onChange, onLegacyTick, onTick } = {}) {
      this.intervalMs = intervalMs;
      this.legacyIntervalMs = legacyIntervalMs;
      this.timeoutMs = timeoutMs;
      this.onChange = onChange || (() => {});
      this.onLegacyTick = onLegacyTick || (() => {});
      this.onTick = onTick || (() => {});
      this.last = null; // { capturesVersion, mosaicVersion, engineBusy }
      this.legacy = false;
      this.running = false;
      this.inFlight = null;
      this.timer = null;
      this.notFoundCount = 0;
      this.failCount = 0;
      this._onVisibility = () => {
        if (!this.running) return;
        if (document.hidden) {
          this._clearTimer();
          if (this.inFlight) this.inFlight.abort();
        } else {
          this.checkNow();
        }
      };
    }

    start() {
      if (this.running) return;
      this.running = true;
      document.addEventListener("visibilitychange", this._onVisibility);
      this.checkNow();
    }

    stop() {
      this.running = false;
      this._clearTimer();
      if (this.inFlight) this.inFlight.abort();
      document.removeEventListener("visibilitychange", this._onVisibility);
    }

    _clearTimer() {
      if (this.timer) {
        clearTimeout(this.timer);
        this.timer = null;
      }
    }

    _schedule() {
      this._clearTimer();
      if (!this.running || document.hidden) return;
      const base = this.legacy ? this.legacyIntervalMs : this.intervalMs;
      // Gentle backoff when the server is unreachable (max ~20 s).
      const delay = this.failCount > 0 ? Math.min(20000, base * Math.pow(1.6, this.failCount)) : base;
      this.timer = setTimeout(() => this.checkNow(), delay);
    }

    /** Runs a check right away (coalesced with any in-flight one). Resolves with the latest version info. */
    async checkNow() {
      if (this.inFlight) return this._inFlightPromise;
      this._clearTimer();
      if (this.legacy) {
        const p = Promise.resolve()
          .then(() => this.onLegacyTick())
          .catch(() => {})
          .finally(() => {
            this.inFlight = null;
            this._schedule();
          });
        this.inFlight = { abort() {} };
        this._inFlightPromise = p;
        return p;
      }

      const ctrl = new AbortController();
      this.inFlight = ctrl;
      const timeoutId = setTimeout(() => ctrl.abort(), this.timeoutMs);
      this._inFlightPromise = (async () => {
        try {
          const res = await fetch("/api/version", { cache: "no-store", signal: ctrl.signal });
          if (res.status === 404 || res.status === 405 || res.status === 501) {
            this.notFoundCount++;
            if (this.notFoundCount >= 2) {
              console.info("[VersionPoller] /api/version indisponível — usando atualização periódica legada.");
              this.legacy = true;
              this.onLegacyTick();
            }
            return this.last;
          }
          if (!res.ok) {
            this.failCount++;
            return this.last;
          }
          const data = await res.json();
          this.failCount = 0;
          this.notFoundCount = 0;
          const next = {
            capturesVersion: Number(data.capturesVersion ?? 0),
            mosaicVersion: Number(data.mosaicVersion ?? 0),
            engineBusy: Boolean(data.engineBusy),
          };
          const prev = this.last;
          this.last = next;
          this.onTick(next, prev);
          if (
            !prev ||
            prev.capturesVersion !== next.capturesVersion ||
            prev.mosaicVersion !== next.mosaicVersion ||
            prev.engineBusy !== next.engineBusy
          ) {
            await this.onChange(next, prev);
          }
          return next;
        } catch (err) {
          if (!(err && err.name === "AbortError")) this.failCount++;
          return this.last;
        } finally {
          clearTimeout(timeoutId);
          this.inFlight = null;
          this._schedule();
        }
      })();
      return this._inFlightPromise;
    }
  }

  window.VersionPoller = VersionPoller;
})();
