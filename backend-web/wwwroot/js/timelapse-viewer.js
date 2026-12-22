(() => {
  const DEG2RAD = Math.PI / 180.0;
  const RAD2DEG = 180.0 / Math.PI;
  const MIN_FOV_H_DEG = 2.0;
  const MAX_FOV_H_DEG = 430.0;
  const BASE_STEP_DURATION_MS = 1850; // 1x speed duration per photo promotion
  const END_HOLD_MS = 950; // brief pause on final frame before looping
  const MAX_CONCURRENT_TEX_LOADS = 4;
  const HIGH_RES_MAX_DIM = 2048;
  const MAX_LRU_TEXTURES = 24;

  function isPowerOf2(v) {
    return v > 0 && (v & (v - 1)) === 0;
  }

  function clamp(v, lo, hi) {
    return Math.max(lo, Math.min(hi, v));
  }

  function normRaDeg(ra) {
    return ((ra % 360.0) + 360.0) % 360.0;
  }

  function parseCaptureDate(raw) {
    if (!raw || typeof raw !== "string") return null;
    const s = raw.trim();
    if (!s) return null;
    if (/^\d{4}-\d{2}-\d{2}$/.test(s)) {
      const [y, m, d] = s.split("-").map(Number);
      return { date: new Date(y, m - 1, d, 12, 0, 0), dateOnly: true };
    }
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

  function formatCaptureDate(raw) {
    const parsed = parseCaptureDate(raw);
    if (!parsed) return "Data desconhecida";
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

  function getDateSourceBadge(src) {
    const s = String(src || "").toUpperCase();
    if (s === "TELEMETRY") return "TELEMETRY";
    if (s === "EXIF") return "EXIF";
    if (s === "FILENAME") return "ARQUIVO";
    return "IMPORT";
  }

  function getDisplayName(cap) {
    if (cap?.imageFileName && !/^input\./i.test(cap.imageFileName)) {
      return cap.imageFileName;
    }
    return `Captura ${String(cap?.captureId || "").slice(0, 8)}`;
  }

  function compileShader(gl, type, src) {
    const sh = gl.createShader(type);
    gl.shaderSource(sh, src);
    gl.compileShader(sh);
    if (!gl.getShaderParameter(sh, gl.COMPILE_STATUS)) {
      const err = gl.getShaderInfoLog(sh);
      gl.deleteShader(sh);
      throw new Error(`Timelapse WebGL shader error: ${err}`);
    }
    return sh;
  }

  function createProgram(gl, vsSrc, fsSrc) {
    const vs = compileShader(gl, gl.VERTEX_SHADER, vsSrc);
    const fs = compileShader(gl, gl.FRAGMENT_SHADER, fsSrc);
    const prog = gl.createProgram();
    gl.attachShader(prog, vs);
    gl.attachShader(prog, fs);
    gl.linkProgram(prog);
    if (!gl.getProgramParameter(prog, gl.LINK_STATUS)) {
      const err = gl.getProgramInfoLog(prog);
      gl.deleteProgram(prog);
      throw new Error(`Timelapse WebGL program link error: ${err}`);
    }
    gl.deleteShader(vs);
    gl.deleteShader(fs);
    return prog;
  }

  const MAP_QUAD_VS = `
    attribute vec2 aPos;
    uniform vec4 uMapRect;
    uniform vec2 uCamCenter;
    uniform vec2 uCamSpan;
    varying vec2 vSkyDeg;
    void main() {
      float mapU = mix(uMapRect.x, uMapRect.z, aPos.x);
      float mapV = mix(uMapRect.y, uMapRect.w, aPos.y);
      float ndcX = ((mapU - uCamCenter.x) / uCamSpan.x) * 2.0;
      float ndcY = ((uCamCenter.y - mapV) / uCamSpan.y) * 2.0;
      gl_Position = vec4(ndcX, ndcY, 0.0, 1.0);
      vSkyDeg = vec2((1.0 - mapU) * 360.0, 90.0 - mapV * 180.0);
    }
  `;

  const SOLID_FS = `
    precision mediump float;
    uniform vec3 uColor;
    void main() {
      gl_FragColor = vec4(uColor, 1.0);
    }
  `;

  const PHOTO_WCS_FS = `
    #ifdef GL_FRAGMENT_PRECISION_HIGH
    precision highp float;
    #else
    precision mediump float;
    #endif

    varying vec2 vSkyDeg;

    uniform sampler2D uTex;
    uniform float uRa0;
    uniform float uSinD0;
    uniform float uCosD0;
    uniform vec4 uCdInv;
    uniform vec2 uCrpix;
    uniform vec2 uImgSize;
    uniform float uInvSipNorm;
    uniform float uSipPad;
    uniform int uSipOrder;
    uniform vec3 uASip0;
    uniform vec4 uASip1;
    uniform vec3 uBSip0;
    uniform vec4 uBSip1;
    uniform float uFeatherPx;
    uniform float uOpacity;

    const float DEG2RAD_C = 0.017453292519943295;
    const float RAD2DEG_C = 57.29577951308232;

    void main() {
      float raRad = vSkyDeg.x * DEG2RAD_C;
      float decRad = vSkyDeg.y * DEG2RAD_C;

      float sinD = sin(decRad);
      float cosD = cos(decRad);
      float dra = raRad - uRa0;
      float cosDra = cos(dra);
      float sinDra = sin(dra);

      float dotVal = uSinD0 * sinD + uCosD0 * cosD * cosDra;
      if (dotVal <= 0.05) {
        discard;
      }

      float invDotDeg = RAD2DEG_C / dotVal;
      float xiDeg = (cosD * sinDra) * invDotDeg;
      float etaDeg = (uCosD0 * sinD - uSinD0 * cosD * cosDra) * invDotDeg;

      float up = uCdInv.x * xiDeg + uCdInv.y * etaDeg;
      float vp = uCdInv.z * xiDeg + uCdInv.w * etaDeg;

      float linX = up + uCrpix.x;
      float linY = vp + uCrpix.y;
      if (linX < -uSipPad || linX > uImgSize.x + uSipPad ||
          linY < -uSipPad || linY > uImgSize.y + uSipPad) {
        discard;
      }

      float u = up;
      float v = vp;
      if (uSipOrder > 0) {
        for (int it = 0; it < 5; it++) {
          float un = u * uInvSipNorm;
          float vn = v * uInvSipNorm;
          float u2 = un * un;
          float uv = un * vn;
          float v2 = vn * vn;
          float du = uASip0.x * u2 + uASip0.y * uv + uASip0.z * v2;
          float dv = uBSip0.x * u2 + uBSip0.y * uv + uBSip0.z * v2;
          if (uSipOrder >= 3) {
            float u3 = u2 * un;
            float u2v = u2 * vn;
            float uv2 = un * v2;
            float v3 = v2 * vn;
            du += uASip1.x * u3 + uASip1.y * u2v + uASip1.z * uv2 + uASip1.w * v3;
            dv += uBSip1.x * u3 + uBSip1.y * u2v + uBSip1.z * uv2 + uBSip1.w * v3;
          }
          u = up - clamp(du, -200.0, 200.0);
          v = vp - clamp(dv, -200.0, 200.0);
        }
      }

      float srcX = u + uCrpix.x;
      float srcY = v + uCrpix.y;
      if (srcX < 0.0 || srcX > uImgSize.x - 1.0 || srcY < 0.0 || srcY > uImgSize.y - 1.0) {
        discard;
      }

      vec2 texUv = vec2((srcX + 0.5) / uImgSize.x, (srcY + 0.5) / uImgSize.y);
      vec3 rgb = texture2D(uTex, texUv).rgb;
      if (max(rgb.r, max(rgb.g, rgb.b)) <= 0.002) {
        discard;
      }

      float f = 1.0;
      if (uFeatherPx > 0.5) {
        float dEdge = min(
          min(srcX, uImgSize.x - 1.0 - srcX),
          min(srcY, uImgSize.y - 1.0 - srcY)
        );
        float t = clamp(dEdge / uFeatherPx, 0.0, 1.0);
        f = t * t * (3.0 - 2.0 * t);
      }

      float alpha = clamp(f * uOpacity, 0.0, 1.0);
      if (alpha <= 0.001) {
        discard;
      }
      gl_FragColor = vec4(rgb * alpha, alpha);
    }
  `;

  const BLEND_FBO_VS = `
    attribute vec2 aPos;
    varying vec2 vUv;
    void main() {
      vUv = aPos;
      gl_Position = vec4(aPos * 2.0 - 1.0, 0.0, 1.0);
    }
  `;

  const BLEND_FBO_FS = `
    precision mediump float;
    varying vec2 vUv;
    uniform sampler2D uTexA;
    uniform sampler2D uTexB;
    uniform float uMix;
    void main() {
      vec3 colA = texture2D(uTexA, vUv).rgb;
      vec3 colB = texture2D(uTexB, vUv).rgb;
      gl_FragColor = vec4(mix(colA, colB, uMix), 1.0);
    }
  `;

  function buildMapQuadsForCapture(cap) {
    let poly = null;
    if (cap.footprintJson) {
      try {
        poly = JSON.parse(cap.footprintJson);
      } catch {
        poly = null;
      }
    }
    if (!Array.isArray(poly) || poly.length < 3) {
      return [[0.0, 0.0, 1.0, 1.0]];
    }

    const refRa = Number.isFinite(Number(cap.solvedRaDeg)) ? Number(cap.solvedRaDeg) : Number(poly[0][0]) || 180.0;
    let minDeltaRa = Infinity;
    let maxDeltaRa = -Infinity;
    let minDec = Infinity;
    let maxDec = -Infinity;

    for (const pt of poly) {
      if (!Array.isArray(pt) || pt.length < 2) continue;
      const ra = Number(pt[0]);
      const dec = Number(pt[1]);
      if (!Number.isFinite(ra) || !Number.isFinite(dec)) continue;
      const dRa = ((((ra - refRa) % 360.0) + 540.0) % 360.0) - 180.0;
      if (dRa < minDeltaRa) minDeltaRa = dRa;
      if (dRa > maxDeltaRa) maxDeltaRa = dRa;
      if (dec < minDec) minDec = dec;
      if (dec > maxDec) maxDec = dec;
    }

    if (!Number.isFinite(minDeltaRa) || !Number.isFinite(minDec)) {
      return [[0.0, 0.0, 1.0, 1.0]];
    }

    const padDec = 14.0;
    const decLo = clamp(minDec - padDec, -90.0, 90.0);
    const decHi = clamp(maxDec + padDec, -90.0, 90.0);
    const v0 = clamp((90.0 - decHi) / 180.0, 0.0, 1.0);
    const v1 = clamp((90.0 - decLo) / 180.0, 0.0, 1.0);

    const maxAbsDec = Math.max(Math.abs(minDec), Math.abs(maxDec));
    if (maxAbsDec >= 76.0) {
      return [[0.0, maxDec > 0 ? 0.0 : v0, 1.0, minDec < 0 ? 1.0 : v1]];
    }

    const cosScale = Math.max(0.22, Math.cos(maxAbsDec * DEG2RAD));
    const padRa = Math.min(45.0, 14.0 / cosScale);
    const spanRa = (maxDeltaRa - minDeltaRa) + 2.0 * padRa;
    if (spanRa >= 340.0) {
      return [[0.0, v0, 1.0, v1]];
    }

    const raLow = refRa + minDeltaRa - padRa;
    const raHigh = refRa + maxDeltaRa + padRa;

    if (raLow >= 0.0 && raHigh <= 360.0) {
      const u0 = clamp((360.0 - raHigh) / 360.0, 0.0, 1.0);
      const u1 = clamp((360.0 - raLow) / 360.0, 0.0, 1.0);
      return [[u0, v0, u1, v1]];
    }

    if (raLow < 0.0) {
      const uRight0 = clamp((360.0 - Math.min(360.0, raHigh)) / 360.0, 0.0, 1.0);
      const uLeft1 = clamp(-raLow / 360.0, 0.0, 1.0);
      const quads = [];
      if (1.0 - uRight0 > 1e-4) quads.push([uRight0, v0, 1.0, v1]);
      if (uLeft1 > 1e-4) quads.push([0.0, v0, uLeft1, v1]);
      return quads.length ? quads : [[0.0, v0, 1.0, v1]];
    }

    // raHigh > 360.0
    const uLeft1 = clamp((360.0 - Math.max(0.0, raLow)) / 360.0, 0.0, 1.0);
    const uRight0 = clamp((720.0 - raHigh) / 360.0, 0.0, 1.0);
    const quads = [];
    if (uLeft1 > 1e-4) quads.push([0.0, v0, uLeft1, v1]);
    if (1.0 - uRight0 > 1e-4) quads.push([uRight0, v0, 1.0, v1]);
    return quads.length ? quads : [[0.0, v0, 1.0, v1]];
  }

  function prepareCaptureLayer(cap) {
    if (!cap || cap.status !== "COMPLETED" || cap.isVisible === false) return null;
    const ra0Deg = Number(cap.solvedRaDeg);
    const dec0Deg = Number(cap.solvedDecDeg);
    const crpixX = Number(cap.crpixX);
    const crpixY = Number(cap.crpixY);
    const cd = cap.cdMatrix;
    if (
      !Number.isFinite(ra0Deg) ||
      !Number.isFinite(dec0Deg) ||
      !Number.isFinite(crpixX) ||
      !Number.isFinite(crpixY) ||
      !Array.isArray(cd) ||
      cd.length !== 2 ||
      !Array.isArray(cd[0]) ||
      !Array.isArray(cd[1])
    ) {
      return null;
    }

    const c00 = Number(cd[0][0]);
    const c01 = Number(cd[0][1]);
    const c10 = Number(cd[1][0]);
    const c11 = Number(cd[1][1]);
    const det = c00 * c11 - c01 * c10;
    if (!Number.isFinite(det) || Math.abs(det) < 1e-18) return null;

    const wcsW = Number(cap.wcsImageWidth || cap.imageWidth);
    const wcsH = Number(cap.wcsImageHeight || cap.imageHeight);
    if (!Number.isFinite(wcsW) || !Number.isFinite(wcsH) || wcsW <= 1 || wcsH <= 1) return null;

    const rawA = Array.isArray(cap.aSip) ? cap.aSip.map(Number) : [];
    const rawB = Array.isArray(cap.bSip) ? cap.bSip.map(Number) : [];
    let sipOrder = 0;
    if (rawA.length >= 7 && rawB.length >= 7) sipOrder = 3;
    else if (rawA.length >= 3 && rawB.length >= 3) sipOrder = 2;

    const a0 = new Float32Array([rawA[0] || 0, rawA[1] || 0, rawA[2] || 0]);
    const a1 = new Float32Array([rawA[3] || 0, rawA[4] || 0, rawA[5] || 0, rawA[6] || 0]);
    const b0 = new Float32Array([rawB[0] || 0, rawB[1] || 0, rawB[2] || 0]);
    const b1 = new Float32Array([rawB[3] || 0, rawB[4] || 0, rawB[5] || 0, rawB[6] || 0]);

    const sipNorm = Number(cap.sipNorm) > 0 ? Number(cap.sipNorm) : Math.max(wcsW, wcsH) * 0.5;
    const featherPct = clamp(Number(cap.featherPct ?? 8.0), 0.0, 30.0);
    const featherPx =
      featherPct <= 0.1 ? 0.0 : Math.max(4.0, (featherPct / 100.0) * Math.min(wcsW, wcsH));

    const rawDate = cap.capturedAt || cap.timestampUtc || cap.createdUtc || "";
    const parsedDate = parseCaptureDate(rawDate);
    const createdParsed = parseCaptureDate(cap.createdUtc || "");
    const timestampMs = parsedDate
      ? parsedDate.date.getTime()
      : createdParsed
        ? createdParsed.date.getTime()
        : 0;

    let poly = [];
    if (cap.footprintJson) {
      try {
        poly = JSON.parse(cap.footprintJson) || [];
      } catch {
        poly = [];
      }
    }

    const ra0Rad = ra0Deg * DEG2RAD;
    const dec0Rad = dec0Deg * DEG2RAD;

    return {
      captureId: cap.captureId,
      capture: cap,
      displayName: getDisplayName(cap),
      dateText: formatCaptureDate(rawDate),
      dateSourceLabel: getDateSourceBadge(cap.dateSource),
      timestampMs,
      createdMs: createdParsed ? createdParsed.date.getTime() : 0,
      ra0Deg,
      dec0Deg,
      ra0Rad,
      sinD0: Math.sin(dec0Rad),
      cosD0: Math.cos(dec0Rad),
      cdInv: new Float32Array([c11 / det, -c01 / det, -c10 / det, c00 / det]),
      crpixX,
      crpixY,
      wcsW,
      wcsH,
      sipOrder,
      invSipNorm: 1.0 / Math.max(1e-6, sipNorm),
      sipPad: 0.22 * Math.max(wcsW, wcsH),
      a0,
      a1,
      b0,
      b1,
      featherPx,
      fovH: Number(cap.solvedFovHorizontalDeg) || 50.0,
      fovV: Number(cap.solvedFovVerticalDeg) || 40.0,
      mapQuads: buildMapQuadsForCapture(cap),
      poly,
      previewUrl: `/captures/${encodeURIComponent(cap.captureId)}/${encodeURIComponent(cap.previewFileName || "preview_stretched.jpg")}`,
      fullImageUrl:
        cap.imageFileName && !/\.tiff?$/i.test(cap.imageFileName)
          ? `/captures/${encodeURIComponent(cap.captureId)}/${encodeURIComponent(cap.imageFileName)}`
          : null,
    };
  }

  class TimelapseSkyViewer {
    constructor(opts = {}) {
      this.container = opts.containerEl;
      this.glCanvas = opts.glCanvasEl;
      this.overlayCanvas = opts.overlayCanvasEl;
      this.overlayCtx = this.overlayCanvas.getContext("2d");

      this.onCursorMove = opts.onCursorMove || null;
      this.onClickSky = opts.onClickSky || null;
      this.onViewChange = opts.onViewChange || null;
      this.onStateChange = opts.onStateChange || null;
      this.onRenderOverlays = opts.onRenderOverlays || null;
      this.getOverlayData = opts.getOverlayData || (() => ({}));

      // 2D Equirectangular Camera State: camU in [0..1], camV in [0..1]
      this.camU = 0.5; // RA = 180 deg
      this.camV = 0.55; // Dec = -9 deg
      this.skyFovH = 360.0; // Horizontal visible degrees across canvas width

      this.active = false;
      this.nightMode = false;

      // Chronological layers (index 0 = Oldest -> index N-1 = Newest)
      this.layers = [];
      this.layerKeySignature = "";

      // Playback state
      this.position = 0.0; // continuous [0 .. N-1]
      this.playing = false;
      this.direction = 1; // +1 forward, -1 backward (for pingpong)
      this.speed = 1.0; // 0.5 | 1 | 2 | 4
      this.loopMode = "loop"; // "loop" | "pingpong" | "once"
      this.transitionMode = "smooth"; // "smooth" | "step"
      this.highlightActive = true;
      this.autoFollow = false;
      this.scrubbing = false;
      this._endHoldRemainingMs = 0;
      this._lastTickTime = 0;
      this._lastFollowedIndex = -1;

      // Texture cache across refreshes: captureId -> { tex, tier: 'none'|'queued'|'preview'|'full'|'error', upgrading, width, height, imgEl, lastUsed }
      this.texCache = new Map();
      this.texQueue = [];
      this.inFlightLoads = 0;
      this.maxTexSize = 2048;
      this.frameCounter = 0;
      this.contextLost = false;
      this.isWebGL2 = false;
      this.dpr = 1;

      // Offscreen FBOs for artifact-free smooth crossfading between keyframe k and k+1
      this.fboA = null;
      this.fboB = null;
      this.fboWidth = 0;
      this.fboHeight = 0;

      // Pointer & fly-to interaction
      this.dragging = false;
      this.dragMoved = false;
      this.hoverPointer = false;
      this.downX = 0;
      this.downY = 0;
      this.lastX = 0;
      this.lastY = 0;
      this.activePointers = new Map();
      this.pinchStartDist = null;
      this.pinchStartFov = 360.0;
      this.flyAnim = null;

      this.cssWidth = 800;
      this.cssHeight = 600;
      this.needsRender = true;
      this.rafId = null;

      this.gl = null;
      this._initWebGL();
      this._bindEvents();
    }

    _initWebGL() {
      try {
        const attrs = { antialias: false, alpha: false, depth: false, premultipliedAlpha: true };
        const gl2 = this.glCanvas.getContext("webgl2", attrs);
        const gl =
          gl2 ||
          this.glCanvas.getContext("webgl", attrs) ||
          this.glCanvas.getContext("experimental-webgl", { antialias: false, alpha: false, depth: false });
        if (!gl) return;
        this.gl = gl;
        this.isWebGL2 = Boolean(gl2);
        this.maxTexSize = Math.min(HIGH_RES_MAX_DIM, gl.getParameter(gl.MAX_TEXTURE_SIZE) || 2048);

        this.solidProg = createProgram(gl, MAP_QUAD_VS, SOLID_FS);
        this.photoProg = createProgram(gl, MAP_QUAD_VS, PHOTO_WCS_FS);
        this.blendProg = createProgram(gl, BLEND_FBO_VS, BLEND_FBO_FS);

        this.solidLoc = {
          aPos: gl.getAttribLocation(this.solidProg, "aPos"),
          uMapRect: gl.getUniformLocation(this.solidProg, "uMapRect"),
          uCamCenter: gl.getUniformLocation(this.solidProg, "uCamCenter"),
          uCamSpan: gl.getUniformLocation(this.solidProg, "uCamSpan"),
          uColor: gl.getUniformLocation(this.solidProg, "uColor"),
        };

        this.photoLoc = {
          aPos: gl.getAttribLocation(this.photoProg, "aPos"),
          uMapRect: gl.getUniformLocation(this.photoProg, "uMapRect"),
          uCamCenter: gl.getUniformLocation(this.photoProg, "uCamCenter"),
          uCamSpan: gl.getUniformLocation(this.photoProg, "uCamSpan"),
          uTex: gl.getUniformLocation(this.photoProg, "uTex"),
          uRa0: gl.getUniformLocation(this.photoProg, "uRa0"),
          uSinD0: gl.getUniformLocation(this.photoProg, "uSinD0"),
          uCosD0: gl.getUniformLocation(this.photoProg, "uCosD0"),
          uCdInv: gl.getUniformLocation(this.photoProg, "uCdInv"),
          uCrpix: gl.getUniformLocation(this.photoProg, "uCrpix"),
          uImgSize: gl.getUniformLocation(this.photoProg, "uImgSize"),
          uInvSipNorm: gl.getUniformLocation(this.photoProg, "uInvSipNorm"),
          uSipPad: gl.getUniformLocation(this.photoProg, "uSipPad"),
          uSipOrder: gl.getUniformLocation(this.photoProg, "uSipOrder"),
          uASip0: gl.getUniformLocation(this.photoProg, "uASip0"),
          uASip1: gl.getUniformLocation(this.photoProg, "uASip1"),
          uBSip0: gl.getUniformLocation(this.photoProg, "uBSip0"),
          uBSip1: gl.getUniformLocation(this.photoProg, "uBSip1"),
          uFeatherPx: gl.getUniformLocation(this.photoProg, "uFeatherPx"),
          uOpacity: gl.getUniformLocation(this.photoProg, "uOpacity"),
        };

        this.blendLoc = {
          aPos: gl.getAttribLocation(this.blendProg, "aPos"),
          uTexA: gl.getUniformLocation(this.blendProg, "uTexA"),
          uTexB: gl.getUniformLocation(this.blendProg, "uTexB"),
          uMix: gl.getUniformLocation(this.blendProg, "uMix"),
        };

        // Shared unit quad [0, 1]^2 (2 triangles)
        const quadVerts = new Float32Array([
          0.0, 0.0,
          1.0, 0.0,
          0.0, 1.0,
          0.0, 1.0,
          1.0, 0.0,
          1.0, 1.0,
        ]);
        this.quadVbo = gl.createBuffer();
        gl.bindBuffer(gl.ARRAY_BUFFER, this.quadVbo);
        gl.bufferData(gl.ARRAY_BUFFER, quadVerts, gl.STATIC_DRAW);

        gl.disable(gl.DEPTH_TEST);
        gl.disable(gl.CULL_FACE);
      } catch (err) {
        console.warn("WebGL unavailable for TimelapseSkyViewer; using 2D canvas fallback.", err);
        this.gl = null;
      }
    }

    _ensureFbos(w, h) {
      const gl = this.gl;
      if (!gl) return false;
      if (this.fboA && this.fboB && this.fboWidth === w && this.fboHeight === h) {
        return true;
      }
      this._destroyFbos();
      const makeOne = () => {
        const tex = gl.createTexture();
        gl.bindTexture(gl.TEXTURE_2D, tex);
        gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
        gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
        gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
        gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);
        gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, w, h, 0, gl.RGBA, gl.UNSIGNED_BYTE, null);

        const fbo = gl.createFramebuffer();
        gl.bindFramebuffer(gl.FRAMEBUFFER, fbo);
        gl.framebufferTexture2D(gl.FRAMEBUFFER, gl.COLOR_ATTACHMENT0, gl.TEXTURE_2D, tex, 0);
        const status = gl.checkFramebufferStatus(gl.FRAMEBUFFER);
        gl.bindFramebuffer(gl.FRAMEBUFFER, null);
        if (status !== gl.FRAMEBUFFER_COMPLETE) {
          gl.deleteFramebuffer(fbo);
          gl.deleteTexture(tex);
          return null;
        }
        return { fbo, tex };
      };

      const a = makeOne();
      const b = makeOne();
      if (!a || !b) {
        if (a) {
          gl.deleteFramebuffer(a.fbo);
          gl.deleteTexture(a.tex);
        }
        if (b) {
          gl.deleteFramebuffer(b.fbo);
          gl.deleteTexture(b.tex);
        }
        return false;
      }
      this.fboA = a;
      this.fboB = b;
      this.fboWidth = w;
      this.fboHeight = h;
      return true;
    }

    _destroyFbos() {
      const gl = this.gl;
      if (!gl) return;
      for (const target of [this.fboA, this.fboB]) {
        if (target) {
          try {
            gl.deleteFramebuffer(target.fbo);
            gl.deleteTexture(target.tex);
          } catch {}
        }
      }
      this.fboA = null;
      this.fboB = null;
      this.fboWidth = 0;
      this.fboHeight = 0;
    }

    setCaptures(rawCaptures) {
      const prepared = [];
      for (const cap of rawCaptures || []) {
        const layer = prepareCaptureLayer(cap);
        if (layer) prepared.push(layer);
      }

      // Sort chronologically from Oldest (index 0) -> Newest (index N-1)
      prepared.sort((a, b) => {
        if (a.timestampMs !== b.timestampMs) return a.timestampMs - b.timestampMs;
        if (a.createdMs !== b.createdMs) return a.createdMs - b.createdMs;
        return String(a.captureId).localeCompare(String(b.captureId));
      });

      const sig = prepared
        .map((l) => `${l.captureId}:${l.featherPx.toFixed(1)}:${l.timestampMs}`)
        .join("|");

      const prevCount = this.layers.length;
      const prevActiveId = this.getActiveCapture()?.captureId || null;

      this.layers = prepared;

      // Evict textures of deleted captures
      const activeIds = new Set(prepared.map((l) => l.captureId));
      for (const [cid, entry] of this.texCache.entries()) {
        if (!activeIds.has(cid)) {
          if (this.gl && entry.tex) {
            try {
              this.gl.deleteTexture(entry.tex);
            } catch {}
          }
          this.texCache.delete(cid);
        }
      }

      if (prepared.length <= 1) {
        this.position = 0.0;
        this.playing = false;
      } else if (prevCount !== prepared.length) {
        if (prevActiveId) {
          const idx = prepared.findIndex((l) => l.captureId === prevActiveId);
          this.position = idx >= 0 ? idx : clamp(this.position, 0, prepared.length - 1);
        } else {
          this.position = clamp(this.position, 0, prepared.length - 1);
        }
      } else {
        this.position = clamp(this.position, 0, prepared.length - 1);
      }

      if (this.active) {
        this._queueMissingTextures();
      }

      if (sig !== this.layerKeySignature) {
        this.layerKeySignature = sig;
        this.requestRender();
        this._emitState();
      }
    }

    _queueMissingTextures() {
      if (this.contextLost) return;
      const n = this.layers.length;
      if (n === 0) return;
      const center = clamp(Math.round(this.position), 0, n - 1);
      // Prioritize layers around current playhead up to MAX_LRU_TEXTURES
      const indices = [];
      for (let i = 0; i < n; i++) indices.push(i);
      indices.sort((a, b) => Math.abs(a - center) - Math.abs(b - center));
      const budget = Math.min(n, MAX_LRU_TEXTURES);
      const prioritySet = new Set(indices.slice(0, budget));

      for (const i of indices) {
        const layer = this.layers[i];
        let entry = this.texCache.get(layer.captureId);
        if (!entry) {
          entry = {
            captureId: layer.captureId,
            tex: null,
            tier: "none",
            upgrading: false,
            imgEl: null,
            lastUsed: 0,
            previewUrl: layer.previewUrl,
            fullImageUrl: layer.fullImageUrl,
            wcsW: layer.wcsW,
            wcsH: layer.wcsH,
          };
          this.texCache.set(layer.captureId, entry);
        } else {
          entry.previewUrl = layer.previewUrl;
          entry.fullImageUrl = layer.fullImageUrl;
          entry.wcsW = layer.wcsW;
          entry.wcsH = layer.wcsH;
        }
        if (entry.tier === "none" && prioritySet.has(i)) {
          entry.tier = "queued";
          entry.lastUsed = this.frameCounter;
          this.texQueue.push({ entry, kind: "preview" });
        }
      }
      this._pumpTextureQueue();
    }

    _evictLruTextures(protectedIds = null) {
      const gl = this.gl;
      if (!gl || this.contextLost) return;
      const gpuEntries = [];
      for (const e of this.texCache.values()) {
        if (e.tex) gpuEntries.push(e);
      }
      if (gpuEntries.length <= MAX_LRU_TEXTURES) return;
      const center = Math.round(this.position);
      const idxById = new Map();
      this.layers.forEach((l, idx) => idxById.set(l.captureId, idx));
      gpuEntries.sort((a, b) => {
        const aProt = protectedIds && protectedIds.has(a.captureId) ? 1 : 0;
        const bProt = protectedIds && protectedIds.has(b.captureId) ? 1 : 0;
        if (aProt !== bProt) return aProt - bProt;
        if (a.lastUsed !== b.lastUsed) return a.lastUsed - b.lastUsed;
        const da = Math.abs((idxById.get(a.captureId) ?? center) - center);
        const db = Math.abs((idxById.get(b.captureId) ?? center) - center);
        return db - da;
      });
      const toEvict = gpuEntries.length - MAX_LRU_TEXTURES;
      for (let i = 0; i < toEvict; i++) {
        const e = gpuEntries[i];
        if (protectedIds && protectedIds.has(e.captureId)) continue;
        try {
          gl.deleteTexture(e.tex);
        } catch {}
        e.tex = null;
        e.imgEl = null;
        e.tier = "none";
        e.upgrading = false;
      }
    }

    _uploadImageToTexture(img) {
      const gl = this.gl;
      if (!gl || this.contextLost) return null;

      let source = img;
      const nw = img.naturalWidth || img.width;
      const nh = img.naturalHeight || img.height;
      let tw = nw;
      let th = nh;
      if (Math.max(nw, nh) > this.maxTexSize) {
        const sc = this.maxTexSize / Math.max(nw, nh);
        tw = Math.max(1, Math.round(nw * sc));
        th = Math.max(1, Math.round(nh * sc));
        const off = document.createElement("canvas");
        off.width = tw;
        off.height = th;
        const octx = off.getContext("2d");
        octx.drawImage(img, 0, 0, tw, th);
        source = off;
      }

      const tex = gl.createTexture();
      gl.bindTexture(gl.TEXTURE_2D, tex);
      gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
      gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
      gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);
      gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, source);
      if (this.isWebGL2 || (isPowerOf2(tw) && isPowerOf2(th))) {
        gl.generateMipmap(gl.TEXTURE_2D);
        gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR_MIPMAP_LINEAR);
      } else {
        gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
      }
      return tex;
    }

    _pumpTextureQueue() {
      if (this.contextLost) return;
      while (this.inFlightLoads < MAX_CONCURRENT_TEX_LOADS && this.texQueue.length > 0) {
        const task = this.texQueue.shift();
        if (!task || !task.entry) continue;
        const { entry, kind } = task;
        if (this.texCache.get(entry.captureId) !== entry) continue;

        const url = kind === "full" ? entry.fullImageUrl : entry.previewUrl;
        if (!url) continue;

        this.inFlightLoads++;
        const img = new Image();
        img.crossOrigin = "anonymous";
        img.decoding = "async";
        img.onload = () => {
          this.inFlightLoads = Math.max(0, this.inFlightLoads - 1);
          if (this.texCache.get(entry.captureId) !== entry || this.contextLost) {
            this._pumpTextureQueue();
            return;
          }

          if (kind === "full") {
            entry.upgrading = false;
            const nw = img.naturalWidth || img.width;
            const nh = img.naturalHeight || img.height;
            const aspectMatches = (nw >= nh) === (entry.wcsW >= entry.wcsH);
            if (!aspectMatches) {
              this._pumpTextureQueue();
              return;
            }
          }

          if (this.gl) {
            const newTex = this._uploadImageToTexture(img);
            if (newTex) {
              if (entry.tex) {
                try {
                  this.gl.deleteTexture(entry.tex);
                } catch {}
              }
              entry.tex = newTex;
            }
            // Release DOM image reference after GPU upload to keep memory low
            entry.imgEl = null;
          } else {
            entry.imgEl = img;
          }
          entry.lastUsed = this.frameCounter;
          entry.tier = kind === "full" ? "full" : "preview";
          this._evictLruTextures(new Set([entry.captureId]));

          // Queue high-res upgrade only when near current playhead & cache fits comfortably
          const activeLayer = this._getEffectiveDisplayLayer();
          if (
            kind === "preview" &&
            entry.fullImageUrl &&
            !entry.upgrading &&
            Math.max(entry.wcsW, entry.wcsH) > 1650 &&
            (this.layers.length <= MAX_LRU_TEXTURES || activeLayer?.captureId === entry.captureId)
          ) {
            entry.upgrading = true;
            this.texQueue.push({ entry, kind: "full" });
          }

          this.requestRender();
          this._emitState();
          this._pumpTextureQueue();
        };
        img.onerror = () => {
          this.inFlightLoads = Math.max(0, this.inFlightLoads - 1);
          if (kind === "preview" && entry.tier === "queued") {
            entry.tier = "error";
          }
          entry.upgrading = false;
          this._pumpTextureQueue();
        };
        img.src = url;
      }
    }

    setActive(isActive) {
      this.active = Boolean(isActive);
      if (this.active) {
        this.resize();
        this._queueMissingTextures();
        this.requestRender();
        this._lastTickTime = performance.now();
        if (!this.rafId) {
          this.rafId = requestAnimationFrame((ts) => this._tick(ts));
        }
        this._emitState();
      } else {
        this.playing = false;
        this.dragging = false;
        this.activePointers.clear();
        this.flyAnim = null;
        if (this.rafId) {
          cancelAnimationFrame(this.rafId);
          this.rafId = null;
        }
        this._emitState();
      }
    }

    setNightMode(isNight) {
      this.nightMode = Boolean(isNight);
      this.requestRender();
    }

    setHoverPointer(flag) {
      const next = Boolean(flag);
      if (this.hoverPointer === next) return;
      this.hoverPointer = next;
      if (!this.dragging) {
        this.glCanvas.style.cursor = this.hoverPointer ? "pointer" : "grab";
      }
    }

    // --- Playback Controls ---
    play() {
      if (this.layers.length < 2) return;
      const maxPos = this.layers.length - 1;
      if (this.position >= maxPos - 1e-4 && this.loopMode !== "pingpong") {
        this.position = 0.0;
        this.direction = 1;
      }
      this._endHoldRemainingMs = 0;
      this.playing = true;
      this._lastTickTime = performance.now();
      this.requestRender();
      this._emitState();
    }

    pause() {
      if (!this.playing) return;
      this.playing = false;
      this._endHoldRemainingMs = 0;
      this.requestRender();
      this._emitState();
    }

    togglePlay() {
      if (this.playing) this.pause();
      else this.play();
    }

    seekTo(pos, { fromScrub = false } = {}) {
      const maxPos = Math.max(0, this.layers.length - 1);
      this.position = clamp(Number(pos) || 0, 0, maxPos);
      this.scrubbing = Boolean(fromScrub);
      this._endHoldRemainingMs = 0;
      this._maybeFollowActiveCapture();
      this.requestRender();
      this._emitState();
    }

    endScrub() {
      if (this.scrubbing) {
        this.scrubbing = false;
        this.requestRender();
        this._emitState();
      }
    }

    stepBy(delta) {
      if (this.layers.length < 2) return;
      this.pause();
      const maxPos = this.layers.length - 1;
      const curIdx = delta > 0 ? Math.floor(this.position + 1e-4) : Math.ceil(this.position - 1e-4);
      let nextIdx = curIdx + delta;
      if (nextIdx > maxPos) nextIdx = 0;
      if (nextIdx < 0) nextIdx = maxPos;
      this.position = nextIdx;
      this._maybeFollowActiveCapture(true);
      this.requestRender();
      this._emitState();
    }

    setSpeed(mult) {
      const val = Number(mult);
      if ([0.5, 1, 2, 4].includes(val)) {
        this.speed = val;
        this._emitState();
      }
    }

    setLoopMode(mode) {
      this.loopMode = ["loop", "pingpong", "once"].includes(mode) ? mode : "loop";
      if (this.loopMode !== "pingpong") {
        this.direction = 1;
      }
      this._emitState();
    }

    setTransitionMode(mode) {
      this.transitionMode = mode === "step" ? "step" : "smooth";
      this.requestRender();
      this._emitState();
    }

    setHighlightActive(flag) {
      this.highlightActive = Boolean(flag);
      this.requestRender();
      this._emitState();
    }

    setAutoFollow(flag) {
      this.autoFollow = Boolean(flag);
      if (this.autoFollow) {
        this._maybeFollowActiveCapture(true);
      }
      this._emitState();
    }

    focusActiveCapture() {
      const activeLayer = this._getEffectiveDisplayLayer();
      if (!activeLayer) return;
      const fov = clamp(Math.max(activeLayer.fovH * 1.35, activeLayer.fovV * 1.55, 22.0), 14.0, 220.0);
      this.flyTo(activeLayer.ra0Deg, activeLayer.dec0Deg, fov, 460);
    }

    _maybeFollowActiveCapture(force = false) {
      if (!this.autoFollow && !force) return;
      if (!this.autoFollow) return;
      const idx = this._getEffectiveIndex();
      if (idx === this._lastFollowedIndex && !force) return;
      this._lastFollowedIndex = idx;
      const layer = this.layers[idx];
      if (!layer) return;
      const fov = clamp(Math.max(layer.fovH * 1.4, layer.fovV * 1.6, 25.0), 16.0, 240.0);
      this.flyTo(layer.ra0Deg, layer.dec0Deg, fov, 420);
    }

    _getBlendFrameInfo() {
      const n = this.layers.length;
      if (n === 0) {
        return { baseIndex: -1, nextIndex: -1, alpha: 0, effectiveIndex: -1 };
      }
      if (n === 1) {
        return { baseIndex: 0, nextIndex: 0, alpha: 0, effectiveIndex: 0 };
      }

      const pos = clamp(this.position, 0, n - 1);
      if (this.transitionMode === "step") {
        const k = clamp(Math.round(pos), 0, n - 1);
        return { baseIndex: k, nextIndex: k, alpha: 0, effectiveIndex: k };
      }

      const k = Math.min(n - 1, Math.floor(pos));
      const tau = pos - k;
      if (k >= n - 1 || tau <= 1e-4) {
        return { baseIndex: k, nextIndex: k, alpha: 0, effectiveIndex: k };
      }

      let alpha;
      if (this.playing && !this.scrubbing) {
        // Smooth glide over 76% of the step, then hold crisp 100% for 24% so star/object motion is crystal clear
        const tNorm = clamp(tau / 0.76, 0.0, 1.0);
        alpha = tNorm * tNorm * (3.0 - 2.0 * tNorm);
      } else {
        // Direct continuous scrub (0.5 = 50%/50% dual-epoch view!)
        alpha = tau;
      }

      const effectiveIndex = alpha >= 0.5 ? k + 1 : k;
      return {
        baseIndex: k,
        nextIndex: k + 1,
        alpha,
        effectiveIndex,
      };
    }

    _getEffectiveIndex() {
      return this._getBlendFrameInfo().effectiveIndex;
    }

    _getEffectiveDisplayLayer() {
      const idx = this._getEffectiveIndex();
      return idx >= 0 && idx < this.layers.length ? this.layers[idx] : null;
    }

    getActiveCapture() {
      return this._getEffectiveDisplayLayer()?.capture || null;
    }

    getPlaybackState() {
      const n = this.layers.length;
      const info = this._getBlendFrameInfo();
      const activeLayer = info.effectiveIndex >= 0 ? this.layers[info.effectiveIndex] : null;
      let loadedCount = 0;
      for (const l of this.layers) {
        const e = this.texCache.get(l.captureId);
        if (e && (e.tier === "preview" || e.tier === "full")) loadedCount++;
      }
      return {
        count: n,
        position: this.position,
        activeIndex: info.effectiveIndex,
        baseIndex: info.baseIndex,
        nextIndex: info.nextIndex,
        blendAlpha: info.alpha,
        playing: this.playing,
        speed: this.speed,
        loopMode: this.loopMode,
        transitionMode: this.transitionMode,
        highlightActive: this.highlightActive,
        autoFollow: this.autoFollow,
        activeLayer,
        oldestLayer: n > 0 ? this.layers[0] : null,
        newestLayer: n > 0 ? this.layers[n - 1] : null,
        loadedCount,
        layers: this.layers,
      };
    }

    _emitState() {
      if (this.onStateChange) {
        this.onStateChange(this.getPlaybackState());
      }
    }

    // --- Camera & Coordinate Conversions ---
    _getCameraBasis() {
      const w = Math.max(1, this.cssWidth || this.container.clientWidth || 800);
      const h = Math.max(1, this.cssHeight || this.container.clientHeight || 600);
      const fovH = clamp(this.skyFovH, MIN_FOV_H_DEG, MAX_FOV_H_DEG);
      const spanU = fovH / 360.0;
      const spanV = spanU * 2.0 * (h / w);
      return {
        w,
        h,
        fovH,
        fovV: spanV * 180.0,
        camU: this.camU,
        camV: this.camV,
        spanU,
        spanV,
      };
    }

    _constrainCamera() {
      this.skyFovH = clamp(this.skyFovH, MIN_FOV_H_DEG, MAX_FOV_H_DEG);
      const padU = Math.min(0.35, (this.skyFovH / 360.0) * 0.35);
      this.camU = clamp(this.camU, -padU, 1.0 + padU);
      this.camV = clamp(this.camV, 0.0, 1.0);
    }

    setView(raDeg, decDeg, skyFovDeg) {
      this.flyAnim = null;
      const raNorm = normRaDeg(raDeg);
      this.camU = (360.0 - raNorm) / 360.0;
      this.camV = (90.0 - clamp(decDeg, -89.8, 89.8)) / 180.0;
      if (skyFovDeg != null && Number.isFinite(skyFovDeg)) {
        this.skyFovH = clamp(skyFovDeg, MIN_FOV_H_DEG, MAX_FOV_H_DEG);
      }
      this._constrainCamera();
      this.requestRender();
      if (this.onViewChange) this.onViewChange(this.getViewState());
    }

    flyTo(raDeg, decDeg, skyFovDeg, durationMs = 480) {
      if (window.SkyUtil?.prefersReducedMotion?.() || durationMs <= 0) {
        this.setView(raDeg, decDeg, skyFovDeg);
        return;
      }
      const raNorm = normRaDeg(raDeg);
      const targetU = (360.0 - raNorm) / 360.0;
      const targetV = (90.0 - clamp(decDeg, -89.8, 89.8)) / 180.0;
      const targetFov =
        skyFovDeg != null && Number.isFinite(skyFovDeg)
          ? clamp(skyFovDeg, MIN_FOV_H_DEG, MAX_FOV_H_DEG)
          : this.skyFovH;

      this.flyAnim = {
        t0: performance.now(),
        dur: durationMs,
        startU: this.camU,
        targetU,
        startV: this.camV,
        targetV,
        startFov: this.skyFovH,
        targetFov,
      };
      this.requestRender();
    }

    zoomBy(factor, pivotSx = null, pivotSy = null) {
      this.flyAnim = null;
      const camBefore = this._getCameraBasis();
      const px = pivotSx != null ? pivotSx : camBefore.w * 0.5;
      const py = pivotSy != null ? pivotSy : camBefore.h * 0.5;

      const anchorU = camBefore.camU + ((px / camBefore.w) - 0.5) * camBefore.spanU;
      const anchorV = camBefore.camV + ((py / camBefore.h) - 0.5) * camBefore.spanV;

      this.skyFovH = clamp(this.skyFovH / factor, MIN_FOV_H_DEG, MAX_FOV_H_DEG);
      const camAfter = this._getCameraBasis();

      this.camU = anchorU - ((px / camAfter.w) - 0.5) * camAfter.spanU;
      this.camV = anchorV - ((py / camAfter.h) - 0.5) * camAfter.spanV;
      this._constrainCamera();
      this.requestRender();
      if (this.onViewChange) this.onViewChange(this.getViewState());
    }

    resetView() {
      const w = Math.max(1, this.cssWidth || 800);
      const h = Math.max(1, this.cssHeight || 600);
      const fitHeightFov = (180.0 * (w / h));
      const fullFitFov = clamp(Math.max(365.0, Math.min(410.0, fitHeightFov * 1.04)), 180.0, MAX_FOV_H_DEG);
      this.flyTo(180.0, 0.0, fullFitFov, 420);
    }

    getViewState() {
      const cam = this._getCameraBasis();
      const raDeg = normRaDeg((1.0 - clamp(cam.camU, 0.0, 1.0)) * 360.0);
      const decDeg = clamp(90.0 - cam.camV * 180.0, -89.8, 89.8);
      return {
        raDeg,
        decDeg,
        skyFovDeg: cam.fovH,
        skyFovVerticalDeg: cam.fovV,
      };
    }

    screenToRaDec(sx, sy) {
      const cam = this._getCameraBasis();
      const u = cam.camU + ((sx / cam.w) - 0.5) * cam.spanU;
      const v = cam.camV + ((sy / cam.h) - 0.5) * cam.spanV;
      if (u < 0.0 || u > 1.0 || v < 0.0 || v > 1.0) {
        return null;
      }
      return {
        ra: normRaDeg((1.0 - u) * 360.0),
        dec: 90.0 - v * 180.0,
      };
    }

    raDecToScreen(raDeg, decDeg, cam = null) {
      const c = cam || this._getCameraBasis();
      const raNorm = normRaDeg(raDeg);
      const u = (360.0 - raNorm) / 360.0;
      const v = (90.0 - decDeg) / 180.0;
      return {
        x: (((u - c.camU) / c.spanU) + 0.5) * c.w,
        y: (((v - c.camV) / c.spanV) + 0.5) * c.h,
      };
    }

    mapUvToScreen(u, v, cam) {
      return {
        x: (((u - cam.camU) / cam.spanU) + 0.5) * cam.w,
        y: (((v - cam.camV) / cam.spanV) + 0.5) * cam.h,
      };
    }

    requestRender() {
      this.needsRender = true;
    }

    resize() {
      if (!this.container) return;
      const w = Math.max(1, this.container.clientWidth);
      const h = Math.max(1, this.container.clientHeight);
      const dpr = Math.min(window.devicePixelRatio || 1, 2);
      const cw = Math.max(1, Math.round(w * dpr));
      const ch = Math.max(1, Math.round(h * dpr));

      if (this.glCanvas.width !== cw || this.glCanvas.height !== ch) {
        this.glCanvas.width = cw;
        this.glCanvas.height = ch;
      }
      if (this.overlayCanvas.width !== cw || this.overlayCanvas.height !== ch) {
        this.overlayCanvas.width = cw;
        this.overlayCanvas.height = ch;
        this.overlayCanvas.style.width = `${w}px`;
        this.overlayCanvas.style.height = `${h}px`;
      }
      this.dpr = dpr;
      this.cssWidth = w;
      this.cssHeight = h;
      this.requestRender();
    }

    renderNowForExport() {
      const cam = this._getCameraBasis();
      this._renderWebGL(cam);
      this._renderOverlays(cam);
    }

    // --- Chronological Draw Order ---
    // At keyframe k (0 <= k <= N-1):
    //   - Photos [k+1 .. N-1] have NOT moved to the front yet; they remain visible behind,
    //     ordered with older ones in front of newer ones -> drawn back-to-front as: N-1, N-2, ..., k+1.
    //   - Photos [0 .. k] HAVE moved to the front in chronological sequence -> drawn back-to-front as: 0, 1, ..., k
    //     (so photo k is on the very top, covering k-1, ..., 0, which cover k+1 .. N-1).
    _getDrawOrderIndices(stepK) {
      const n = this.layers.length;
      if (n === 0) return [];
      const k = clamp(stepK, 0, n - 1);
      const order = [];
      for (let i = n - 1; i >= k + 1; i--) {
        order.push(i);
      }
      for (let i = 0; i <= k; i++) {
        order.push(i);
      }
      return order;
    }

    _quadIntersectsCamera(quad, camMinU, camMaxU, camMinV, camMaxV) {
      return !(quad[2] < camMinU || quad[0] > camMaxU || quad[3] < camMinV || quad[1] > camMaxV);
    }

    _renderStackPass(stepK, cam, targetFbo = null) {
      const gl = this.gl;
      if (!gl) return;

      gl.bindFramebuffer(gl.FRAMEBUFFER, targetFbo ? targetFbo.fbo : null);
      gl.viewport(0, 0, this.glCanvas.width, this.glCanvas.height);

      if (this.nightMode) {
        gl.clearColor(0.0, 0.0, 0.0, 1.0);
      } else {
        gl.clearColor(2 / 255, 4 / 255, 8 / 255, 1.0);
      }
      gl.clear(gl.COLOR_BUFFER_BIT);

      // 1. Solid dark-sky map rectangle [0, 1] x [0, 1]
      gl.disable(gl.BLEND);
      gl.useProgram(this.solidProg);
      gl.bindBuffer(gl.ARRAY_BUFFER, this.quadVbo);
      gl.enableVertexAttribArray(this.solidLoc.aPos);
      gl.vertexAttribPointer(this.solidLoc.aPos, 2, gl.FLOAT, false, 0, 0);
      gl.uniform4f(this.solidLoc.uMapRect, 0.0, 0.0, 1.0, 1.0);
      gl.uniform2f(this.solidLoc.uCamCenter, cam.camU, cam.camV);
      gl.uniform2f(this.solidLoc.uCamSpan, cam.spanU, cam.spanV);
      if (this.nightMode) {
        gl.uniform3f(this.solidLoc.uColor, 0.024, 0.0, 0.0);
      } else {
        gl.uniform3f(this.solidLoc.uColor, 5 / 255, 7 / 255, 12 / 255);
      }
      gl.drawArrays(gl.TRIANGLES, 0, 6);

      if (this.layers.length === 0) return;

      // 2. Premultiplied Porter-Duff source-over composite of all photos in chronological z-order
      gl.enable(gl.BLEND);
      gl.blendFunc(gl.ONE, gl.ONE_MINUS_SRC_ALPHA);

      gl.useProgram(this.photoProg);
      gl.bindBuffer(gl.ARRAY_BUFFER, this.quadVbo);
      gl.enableVertexAttribArray(this.photoLoc.aPos);
      gl.vertexAttribPointer(this.photoLoc.aPos, 2, gl.FLOAT, false, 0, 0);
      gl.uniform2f(this.photoLoc.uCamCenter, cam.camU, cam.camV);
      gl.uniform2f(this.photoLoc.uCamSpan, cam.spanU, cam.spanV);
      gl.activeTexture(gl.TEXTURE0);
      gl.uniform1i(this.photoLoc.uTex, 0);

      const camMinU = cam.camU - cam.spanU * 0.5;
      const camMaxU = cam.camU + cam.spanU * 0.5;
      const camMinV = cam.camV - cam.spanV * 0.5;
      const camMaxV = cam.camV + cam.spanV * 0.5;

      const drawOrder = this._getDrawOrderIndices(stepK);
      let queuedAny = false;
      for (let idx = 0; idx < drawOrder.length; idx++) {
        const layer = this.layers[drawOrder[idx]];
        const visibleQuads = [];
        for (let q = 0; q < layer.mapQuads.length; q++) {
          const quad = layer.mapQuads[q];
          if (this._quadIntersectsCamera(quad, camMinU, camMaxU, camMinV, camMaxV)) {
            visibleQuads.push(quad);
          }
        }
        if (visibleQuads.length === 0) continue;

        const texEntry = this.texCache.get(layer.captureId);
        if (!texEntry) continue;
        texEntry.lastUsed = this.frameCounter;
        if (!texEntry.tex) {
          if (texEntry.tier === "none") {
            texEntry.tier = "queued";
            this.texQueue.push({ entry: texEntry, kind: "preview" });
            queuedAny = true;
          }
          continue;
        }

        gl.bindTexture(gl.TEXTURE_2D, texEntry.tex);
        gl.uniform1f(this.photoLoc.uRa0, layer.ra0Rad);
        gl.uniform1f(this.photoLoc.uSinD0, layer.sinD0);
        gl.uniform1f(this.photoLoc.uCosD0, layer.cosD0);
        gl.uniform4fv(this.photoLoc.uCdInv, layer.cdInv);
        gl.uniform2f(this.photoLoc.uCrpix, layer.crpixX, layer.crpixY);
        gl.uniform2f(this.photoLoc.uImgSize, layer.wcsW, layer.wcsH);
        gl.uniform1f(this.photoLoc.uInvSipNorm, layer.invSipNorm);
        gl.uniform1f(this.photoLoc.uSipPad, layer.sipPad);
        gl.uniform1i(this.photoLoc.uSipOrder, layer.sipOrder);
        gl.uniform3fv(this.photoLoc.uASip0, layer.a0);
        gl.uniform4fv(this.photoLoc.uASip1, layer.a1);
        gl.uniform3fv(this.photoLoc.uBSip0, layer.b0);
        gl.uniform4fv(this.photoLoc.uBSip1, layer.b1);
        gl.uniform1f(this.photoLoc.uFeatherPx, layer.featherPx);
        gl.uniform1f(this.photoLoc.uOpacity, 1.0);

        for (let q = 0; q < visibleQuads.length; q++) {
          const quad = visibleQuads[q];
          gl.uniform4f(this.photoLoc.uMapRect, quad[0], quad[1], quad[2], quad[3]);
          gl.drawArrays(gl.TRIANGLES, 0, 6);
        }
      }

      gl.disable(gl.BLEND);
      if (queuedAny) this._pumpTextureQueue();
    }

    _renderWebGL(cam) {
      const gl = this.gl;
      if (!gl || this.contextLost) return;
      this.frameCounter++;

      const info = this._getBlendFrameInfo();
      if (info.baseIndex < 0) {
        this._renderStackPass(0, cam, null);
        return;
      }

      if (info.alpha <= 0.002 || info.baseIndex === info.nextIndex) {
        this._renderStackPass(info.baseIndex, cam, null);
        return;
      }
      if (info.alpha >= 0.998) {
        this._renderStackPass(info.nextIndex, cam, null);
        return;
      }

      const cw = this.glCanvas.width;
      const ch = this.glCanvas.height;
      if (this._ensureFbos(cw, ch)) {
        this._renderStackPass(info.baseIndex, cam, this.fboA);
        this._renderStackPass(info.nextIndex, cam, this.fboB);

        gl.bindFramebuffer(gl.FRAMEBUFFER, null);
        gl.viewport(0, 0, cw, ch);
        gl.disable(gl.BLEND);
        gl.useProgram(this.blendProg);
        gl.bindBuffer(gl.ARRAY_BUFFER, this.quadVbo);
        gl.enableVertexAttribArray(this.blendLoc.aPos);
        gl.vertexAttribPointer(this.blendLoc.aPos, 2, gl.FLOAT, false, 0, 0);

        gl.activeTexture(gl.TEXTURE0);
        gl.bindTexture(gl.TEXTURE_2D, this.fboA.tex);
        gl.uniform1i(this.blendLoc.uTexA, 0);

        gl.activeTexture(gl.TEXTURE1);
        gl.bindTexture(gl.TEXTURE_2D, this.fboB.tex);
        gl.uniform1i(this.blendLoc.uTexB, 1);

        gl.uniform1f(this.blendLoc.uMix, info.alpha);
        gl.drawArrays(gl.TRIANGLES, 0, 6);
        gl.activeTexture(gl.TEXTURE0);
      } else {
        this._renderStackPass(info.effectiveIndex, cam, null);
      }
    }

    _drawFootprintPolygon2D(ctx, poly, cam, fillPath = false) {
      if (!Array.isArray(poly) || poly.length < 3) return;
      ctx.beginPath();
      let prevRa = poly[0][0];
      const s0 = this.raDecToScreen(poly[0][0], poly[0][1], cam);
      ctx.moveTo(s0.x, s0.y);

      let wrapped = false;
      for (let i = 1; i < poly.length; i++) {
        const [ra, dec] = poly[i];
        const s = this.raDecToScreen(ra, dec, cam);
        if (Math.abs(ra - prevRa) > 180.0) {
          wrapped = true;
          ctx.moveTo(s.x, s.y);
        } else {
          ctx.lineTo(s.x, s.y);
        }
        prevRa = ra;
      }
      if (!wrapped) {
        ctx.closePath();
        if (fillPath) ctx.fill();
      }
      ctx.stroke();
    }

    _renderOverlays(cam) {
      const ctx = this.overlayCtx;
      const w = cam.w;
      const h = cam.h;
      const dpr = this.dpr || 1;
      ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
      ctx.clearRect(0, 0, w, h);

      const proj = {
        w,
        h,
        fovDeg: cam.fovH,
        mode: "timelapse",
        subMode: null,
        wrapsRa: true,
        nightMode: this.nightMode,
        project: (ra, dec) => this.raDecToScreen(ra, dec, cam),
        unproject: (sx, sy) => this.screenToRaDec(sx, sy),
      };

      // Fallback sky background if WebGL unavailable
      if (!this.gl) {
        ctx.fillStyle = this.nightMode ? "#000000" : "#05070c";
        ctx.fillRect(0, 0, w, h);
      }

      // Subtle map frame outline around [0, 1] x [0, 1]
      const tl = this.mapUvToScreen(0.0, 0.0, cam);
      const br = this.mapUvToScreen(1.0, 1.0, cam);
      ctx.save();
      ctx.strokeStyle = this.nightMode ? "rgba(255, 60, 60, 0.24)" : "rgba(56, 189, 248, 0.22)";
      ctx.lineWidth = 1;
      ctx.strokeRect(tl.x, tl.y, br.x - tl.x, br.y - tl.y);
      ctx.restore();

      const ov = this.getOverlayData() || {};
      const gridColor = this.nightMode ? "rgba(255, 60, 60, 0.20)" : "rgba(56, 189, 248, 0.18)";
      const labelColor = this.nightMode ? "rgba(255, 110, 110, 0.72)" : "rgba(148, 163, 184, 0.75)";
      const constColor = this.nightMode ? "rgba(255, 70, 70, 0.42)" : "rgba(129, 140, 248, 0.45)";
      const dsoColor = this.nightMode ? "rgba(255, 90, 90, 0.85)" : "rgba(250, 204, 21, 0.85)";
      const footColor = this.nightMode ? "rgba(255, 50, 50, 0.75)" : "rgba(56, 189, 248, 0.78)";

      if (this.onRenderOverlays) {
        this.onRenderOverlays(ctx, proj, "under");
      }

      // 1. Equatorial RA / Dec Grid
      if (ov.showGrid) {
        ctx.save();
        ctx.strokeStyle = gridColor;
        ctx.lineWidth = 1;
        ctx.font = "11px Consolas, monospace";
        ctx.fillStyle = labelColor;

        for (let ra = 0; ra < 360; ra += 30) {
          const s1 = this.raDecToScreen(ra, 88, cam);
          const s2 = this.raDecToScreen(ra, -88, cam);
          ctx.beginPath();
          ctx.moveTo(s1.x, s1.y);
          ctx.lineTo(s2.x, s2.y);
          ctx.stroke();

          const sl = this.raDecToScreen(ra, 0, cam);
          if (sl.x > 0 && sl.x < w && sl.y > 0 && sl.y < h) {
            ctx.fillText(`${String(ra / 15).padStart(2, "0")}h`, sl.x + 3, sl.y - 4);
          }
        }

        for (let dec = -60; dec <= 60; dec += 30) {
          const s1 = this.raDecToScreen(359.99, dec, cam);
          const s2 = this.raDecToScreen(0.0, dec, cam);
          ctx.beginPath();
          ctx.moveTo(s1.x, s1.y);
          ctx.lineTo(s2.x, s2.y);
          ctx.stroke();

          const sl = this.mapUvToScreen(0.5, (90.0 - dec) / 180.0, cam);
          if (sl.y > 12 && sl.y < h - 12) {
            ctx.fillText(`${dec >= 0 ? "+" : ""}${dec}°`, Math.max(12, Math.min(w - 45, sl.x)), sl.y - 4);
          }
        }
        ctx.restore();
      }

      // 2. Constellations
      if (ov.showConst && ov.catalog?.constellations) {
        ctx.save();
        ctx.strokeStyle = constColor;
        ctx.fillStyle = constColor;
        ctx.lineWidth = 1.25;
        ctx.font = "12px Segoe UI, sans-serif";

        for (const con of ov.catalog.constellations) {
          for (const seg of con.lines || []) {
            const [ra1, dec1, ra2, dec2] = seg;
            if (Math.abs(ra2 - ra1) > 180) continue;
            const s1 = this.raDecToScreen(ra1, dec1, cam);
            const s2 = this.raDecToScreen(ra2, dec2, cam);
            ctx.beginPath();
            ctx.moveTo(s1.x, s1.y);
            ctx.lineTo(s2.x, s2.y);
            ctx.stroke();
          }
          if (con.center) {
            const sc = this.raDecToScreen(con.center[0], con.center[1], cam);
            if (sc.x > -40 && sc.x < w + 40 && sc.y > -20 && sc.y < h + 20) {
              ctx.fillText(con.name, sc.x, sc.y);
            }
          }
        }
        ctx.restore();
      }

      // 3. Messier & NGC Deep-Sky Markers
      if (ov.showDso && ov.catalog?.objects) {
        ctx.save();
        ctx.strokeStyle = dsoColor;
        ctx.fillStyle = dsoColor;
        ctx.lineWidth = 1.4;
        ctx.font = "11px Consolas, monospace";

        for (const obj of ov.catalog.objects) {
          const s = this.raDecToScreen(obj.ra, obj.dec, cam);
          if (s.x < -20 || s.x > w + 20 || s.y < -20 || s.y > h + 20) continue;

          ctx.beginPath();
          if (obj.type === "GAL") {
            ctx.ellipse(s.x, s.y, 7, 4, -0.4, 0, Math.PI * 2);
          } else {
            ctx.arc(s.x, s.y, 5, 0, Math.PI * 2);
          }
          ctx.stroke();
          ctx.fillText(obj.id, s.x + 8, s.y + 3);
        }
        ctx.restore();
      }

      // 4. Solved Capture Footprints (when toggled in Guides HUD)
      if (ov.showFoot && Array.isArray(ov.footprints) && ov.footprints.length > 0) {
        const selectedSet = new Set(ov.selectedCaptureIds || []);
        if (ov.selectedCaptureId) selectedSet.add(ov.selectedCaptureId);
        const candidateSet = ov.candidateCaptureIds || null;
        const hoveredId = ov.hoveredCaptureId;
        const hoveredMapSet = ov.hoveredMapCaptureIds || new Set();

        const rankOf = (fp) => {
          const cid = fp.captureId;
          if (cid === hoveredId || hoveredMapSet.has(cid)) return 3;
          if (selectedSet.has(cid)) return 2;
          if (candidateSet && candidateSet.has(cid)) return 1;
          return 0;
        };

        const ordered = [...ov.footprints].sort((a, b) => rankOf(a) - rankOf(b));
        ctx.save();
        for (const fp of ordered) {
          const poly = fp._poly;
          if (!Array.isArray(poly) || poly.length < 3) continue;

          const cid = fp.captureId;
          const isHov = cid === hoveredId || hoveredMapSet.has(cid);
          const isSel = selectedSet.has(cid);
          const isCand = Boolean(!isSel && candidateSet && candidateSet.has(cid));
          const isHidden = fp.isVisible === false;

          if (isHov) {
            ctx.strokeStyle = this.nightMode ? "#ff8a8a" : "#facc15";
            ctx.lineWidth = 2.7;
            ctx.setLineDash(isHidden ? [5, 4] : []);
            ctx.fillStyle = this.nightMode ? "rgba(255, 120, 120, 0.18)" : "rgba(250, 204, 21, 0.17)";
          } else if (isSel) {
            ctx.strokeStyle = this.nightMode ? "#ff5555" : "#22c55e";
            ctx.lineWidth = 2.4;
            ctx.setLineDash(isHidden ? [5, 4] : []);
            ctx.fillStyle = this.nightMode ? "rgba(255, 85, 85, 0.14)" : "rgba(34, 197, 94, 0.14)";
          } else if (isCand) {
            ctx.strokeStyle = this.nightMode ? "rgba(255, 130, 80, 0.72)" : "rgba(245, 158, 11, 0.75)";
            ctx.lineWidth = 1.6;
            ctx.setLineDash([6, 4]);
            ctx.fillStyle = "rgba(245, 158, 11, 0.05)";
          } else {
            ctx.strokeStyle = isHidden ? "rgba(148, 163, 184, 0.38)" : footColor;
            ctx.lineWidth = 1.3;
            ctx.setLineDash(isHidden ? [5, 4] : []);
            ctx.fillStyle = isHidden ? "rgba(148, 163, 184, 0.02)" : "rgba(56, 189, 248, 0.06)";
          }

          this._drawFootprintPolygon2D(ctx, poly, cam, true);
        }
        ctx.setLineDash([]);
        ctx.restore();
      }

      // 5. Optional Active Front Photo Highlight (subtle outline + epoch label without obscuring stars)
      if (this.highlightActive && this.layers.length > 0) {
        const info = this._getBlendFrameInfo();
        const frontLayer = info.effectiveIndex >= 0 ? this.layers[info.effectiveIndex] : null;
        if (frontLayer && Array.isArray(frontLayer.poly) && frontLayer.poly.length >= 3) {
          ctx.save();
          ctx.strokeStyle = this.nightMode ? "rgba(255, 95, 95, 0.85)" : "rgba(56, 189, 248, 0.88)";
          ctx.lineWidth = 2.0;
          ctx.shadowColor = this.nightMode ? "rgba(255, 40, 40, 0.45)" : "rgba(56, 189, 248, 0.45)";
          ctx.shadowBlur = 8;
          this._drawFootprintPolygon2D(ctx, frontLayer.poly, cam, false);
          ctx.shadowBlur = 0;

          // Draw compact epoch tag near top vertex of active photo if visible
          let topPt = null;
          for (const [ra, dec] of frontLayer.poly) {
            const s = this.raDecToScreen(ra, dec, cam);
            if (!topPt || s.y < topPt.y) topPt = s;
          }
          if (topPt && topPt.x >= -60 && topPt.x <= w + 60 && topPt.y >= 8 && topPt.y <= h - 90) {
            const rankNum = info.effectiveIndex + 1;
            const badgeTxt = `#${rankNum}/${this.layers.length} • ${frontLayer.dateText}`;
            ctx.font = "600 11px Consolas, monospace";
            const tw = ctx.measureText(badgeTxt).width;
            const bx = clamp(topPt.x - tw * 0.5 - 7, 8, Math.max(8, w - tw - 22));
            const by = Math.max(12, topPt.y - 24);
            ctx.fillStyle = this.nightMode ? "rgba(28, 0, 0, 0.86)" : "rgba(10, 16, 30, 0.86)";
            ctx.strokeStyle = this.nightMode ? "rgba(255, 80, 80, 0.7)" : "rgba(56, 189, 248, 0.7)";
            ctx.lineWidth = 1;
            ctx.beginPath();
            if (typeof ctx.roundRect === "function") {
              ctx.roundRect(bx, by, tw + 14, 20, 5);
            } else {
              ctx.rect(bx, by, tw + 14, 20);
            }
            ctx.fill();
            ctx.stroke();
            ctx.fillStyle = this.nightMode ? "#ff7a7a" : "#7dd3fc";
            ctx.fillText(badgeTxt, bx + 7, by + 14);
          }
          ctx.restore();
        }
      }

      if (this.onRenderOverlays) {
        this.onRenderOverlays(ctx, proj, "over");
      }
    }

    _tick(now) {
      if (!this.active) {
        this.rafId = null;
        return;
      }

      const dtMs = Math.min(120, Math.max(0, now - (this._lastTickTime || now)));
      this._lastTickTime = now;

      // 1. Advance fly-to camera animation
      if (this.flyAnim) {
        const t = clamp((now - this.flyAnim.t0) / Math.max(1, this.flyAnim.dur), 0.0, 1.0);
        const ease = 1.0 - Math.pow(1.0 - t, 3);
        this.camU = this.flyAnim.startU + (this.flyAnim.targetU - this.flyAnim.startU) * ease;
        this.camV = this.flyAnim.startV + (this.flyAnim.targetV - this.flyAnim.startV) * ease;
        this.skyFovH = this.flyAnim.startFov + (this.flyAnim.targetFov - this.flyAnim.startFov) * ease;
        this._constrainCamera();
        if (t >= 1.0) {
          this.flyAnim = null;
        }
        this.needsRender = true;
        if (this.onViewChange) this.onViewChange(this.getViewState());
      }

      // 2. Advance Timelapse playback
      if (this.playing && !this.scrubbing && this.layers.length >= 2) {
        const maxPos = this.layers.length - 1;
        if (this._endHoldRemainingMs > 0) {
          this._endHoldRemainingMs -= dtMs;
          if (this._endHoldRemainingMs <= 0) {
            this._endHoldRemainingMs = 0;
            if (this.loopMode === "loop") {
              this.position = 0.0;
              this.direction = 1;
              this._maybeFollowActiveCapture();
              this.needsRender = true;
              this._emitState();
            }
          }
        } else {
          const stepDur = BASE_STEP_DURATION_MS / Math.max(0.25, this.speed);
          const delta = (dtMs / stepDur) * this.direction;
          let nextPos = this.position + delta;

          if (this.direction > 0 && nextPos >= maxPos) {
            nextPos = maxPos;
            this.position = nextPos;
            if (this.loopMode === "pingpong") {
              this.direction = -1;
              this._endHoldRemainingMs = END_HOLD_MS * 0.5;
            } else if (this.loopMode === "loop") {
              this._endHoldRemainingMs = END_HOLD_MS;
            } else {
              this.playing = false;
            }
          } else if (this.direction < 0 && nextPos <= 0.0) {
            nextPos = 0.0;
            this.position = nextPos;
            this.direction = 1;
            this._endHoldRemainingMs = END_HOLD_MS * 0.5;
          } else {
            this.position = nextPos;
          }

          this._maybeFollowActiveCapture();
          this.needsRender = true;
          this._emitState();
        }
      }

      if (this.needsRender) {
        this.needsRender = false;
        const cam = this._getCameraBasis();
        this._renderWebGL(cam);
        this._renderOverlays(cam);
      }

      this.rafId = requestAnimationFrame((ts) => this._tick(ts));
    }

    _bindEvents() {
      const el = this.glCanvas;
      if (!el) return;

      el.addEventListener("webglcontextlost", (e) => {
        e.preventDefault();
        this.contextLost = true;
        this.texQueue = [];
        for (const entry of this.texCache.values()) {
          entry.tex = null;
          entry.tier = "none";
          entry.upgrading = false;
        }
        this.fboA = null;
        this.fboB = null;
        this.fboWidth = 0;
        this.fboHeight = 0;
        this.gl = null;
      });

      el.addEventListener("webglcontextrestored", () => {
        this.contextLost = false;
        this._initWebGL();
        this.resize();
        if (this.active) {
          this._queueMissingTextures();
          this.requestRender();
        }
      });

      el.addEventListener(
        "wheel",
        (e) => {
          if (!this.active) return;
          e.preventDefault();
          const rect = el.getBoundingClientRect();
          const sx = e.clientX - rect.left;
          const sy = e.clientY - rect.top;
          const factor = e.deltaY < 0 ? 1.18 : 1.0 / 1.18;
          this.zoomBy(factor, sx, sy);
        },
        { passive: false }
      );

      el.addEventListener("pointerdown", (e) => {
        if (!this.active) return;
        this.activePointers.set(e.pointerId, { x: e.clientX, y: e.clientY });
        try {
          el.setPointerCapture(e.pointerId);
        } catch {}

        if (this.activePointers.size === 2) {
          const pts = Array.from(this.activePointers.values());
          this.pinchStartDist = Math.hypot(pts[1].x - pts[0].x, pts[1].y - pts[0].y) || 1;
          this.pinchStartFov = this.skyFovH;
          this.dragMoved = true;
          return;
        }

        this.flyAnim = null;
        this.dragging = true;
        this.dragMoved = false;
        this.downX = e.clientX;
        this.downY = e.clientY;
        this.lastX = e.clientX;
        this.lastY = e.clientY;
        el.style.cursor = "grabbing";
      });

      el.addEventListener("pointermove", (e) => {
        if (!this.active) return;
        const rect = el.getBoundingClientRect();
        const sx = e.clientX - rect.left;
        const sy = e.clientY - rect.top;

        if (this.activePointers.has(e.pointerId)) {
          this.activePointers.set(e.pointerId, { x: e.clientX, y: e.clientY });
        }

        if (this.activePointers.size === 2 && this.pinchStartDist) {
          const pts = Array.from(this.activePointers.values());
          const dist = Math.hypot(pts[1].x - pts[0].x, pts[1].y - pts[0].y) || 1;
          const midX = (pts[0].x + pts[1].x) * 0.5 - rect.left;
          const midY = (pts[0].y + pts[1].y) * 0.5 - rect.top;
          const scale = dist / this.pinchStartDist;
          const desiredFov = clamp(this.pinchStartFov / scale, MIN_FOV_H_DEG, MAX_FOV_H_DEG);
          const factor = this.skyFovH / Math.max(0.1, desiredFov);
          if (Math.abs(factor - 1.0) > 1e-3) {
            this.zoomBy(factor, midX, midY);
          }
          return;
        }

        if (this.dragging) {
          const dx = e.clientX - this.lastX;
          const dy = e.clientY - this.lastY;
          this.lastX = e.clientX;
          this.lastY = e.clientY;

          if (Math.hypot(e.clientX - this.downX, e.clientY - this.downY) > 4) {
            this.dragMoved = true;
          }

          const cam = this._getCameraBasis();
          this.camU -= (dx / cam.w) * cam.spanU;
          this.camV -= (dy / cam.h) * cam.spanV;
          this._constrainCamera();
          this.requestRender();
          if (this.onViewChange) this.onViewChange(this.getViewState());
        } else {
          const sky = this.screenToRaDec(sx, sy);
          if (this.onCursorMove) this.onCursorMove(sky);
        }
      });

      const finishPointer = (e) => {
        this.activePointers.delete(e.pointerId);
        if (this.activePointers.size < 2) {
          this.pinchStartDist = null;
        }
        try {
          el.releasePointerCapture(e.pointerId);
        } catch {}

        if (this.dragging && this.activePointers.size === 0) {
          const wasClick = !this.dragMoved && Math.hypot(e.clientX - this.downX, e.clientY - this.downY) <= 4;
          this.dragging = false;
          el.style.cursor = this.hoverPointer ? "pointer" : "grab";
          if (wasClick && e.type === "pointerup" && this.onClickSky) {
            const rect = el.getBoundingClientRect();
            const sky = this.screenToRaDec(e.clientX - rect.left, e.clientY - rect.top);
            if (sky) {
              this.onClickSky(sky, {
                shiftKey: Boolean(e.shiftKey),
                ctrlKey: Boolean(e.ctrlKey || e.metaKey),
              });
            }
          }
        }
      };

      el.addEventListener("pointerup", finishPointer);
      el.addEventListener("pointercancel", finishPointer);

      el.addEventListener("mouseleave", () => {
        if (this.active && !this.dragging && this.onCursorMove) {
          this.onCursorMove(null);
        }
      });

      window.addEventListener("resize", () => {
        if (this.active) this.resize();
      });
    }
  }

  window.TimelapseSkyViewer = TimelapseSkyViewer;
})();
