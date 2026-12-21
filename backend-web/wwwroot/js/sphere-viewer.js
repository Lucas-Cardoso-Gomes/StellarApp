(() => {
  const DEG2RAD = Math.PI / 180.0;
  const RAD2DEG = 180.0 / Math.PI;
  const TWO_PI = Math.PI * 2.0;

  const GLOBE_CAM_DIST = 2.55;
  const GLOBE_BASE_FOV_DEG = 48.0;
  const DOME_BASE_FOV_DEG = 92.0;
  const MIN_ZOOM = 0.85;
  const MAX_ZOOM = 42.0;
  const MAX_CACHE_TILES = 280;
  const MAX_CONCURRENT_LOADS = 8;

  function normRaDeg(ra) {
    return ((ra % 360.0) + 360.0) % 360.0;
  }

  function clamp(v, lo, hi) {
    return Math.max(lo, Math.min(hi, v));
  }

  function raDecToUnitVec(raDeg, decDeg, signZ) {
    const r = raDeg * DEG2RAD;
    const d = decDeg * DEG2RAD;
    const cd = Math.cos(d);
    return [cd * Math.cos(r), Math.sin(d), signZ * cd * Math.sin(r)];
  }

  function dot3(a, b) {
    return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
  }

  function cross3(a, b) {
    return [
      a[1] * b[2] - a[2] * b[1],
      a[2] * b[0] - a[0] * b[2],
      a[0] * b[1] - a[1] * b[0],
    ];
  }

  function norm3(v) {
    const len = Math.hypot(v[0], v[1], v[2]) || 1.0;
    return [v[0] / len, v[1] / len, v[2] / len];
  }

  function makeSubdividedQuad(segX, segY) {
    const verts = [];
    const indices = [];
    for (let j = 0; j <= segY; j++) {
      const v = j / segY;
      for (let i = 0; i <= segX; i++) {
        const u = i / segX;
        verts.push(u, v);
      }
    }
    const stride = segX + 1;
    for (let j = 0; j < segY; j++) {
      for (let i = 0; i < segX; i++) {
        const a = j * stride + i;
        const b = (j + 1) * stride + i;
        const c = (j + 1) * stride + (i + 1);
        const d = j * stride + (i + 1);
        // CCW on screen when u increases right and v increases down
        indices.push(a, b, c, a, c, d);
      }
    }
    return {
      vertices: new Float32Array(verts),
      indices: new Uint16Array(indices),
    };
  }

  function compileShader(gl, type, src) {
    const sh = gl.createShader(type);
    gl.shaderSource(sh, src);
    gl.compileShader(sh);
    if (!gl.getShaderParameter(sh, gl.COMPILE_STATUS)) {
      const err = gl.getShaderInfoLog(sh);
      gl.deleteShader(sh);
      throw new Error(`WebGL shader error: ${err}`);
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
      throw new Error(`WebGL link error: ${err}`);
    }
    gl.deleteShader(vs);
    gl.deleteShader(fs);
    return prog;
  }

  const SPHERE_VS = `
    attribute vec2 aPos;
    uniform mat4 uViewProj;
    uniform vec4 uUvRect;
    uniform float uSignZ;
    varying vec2 vTexCoord;
    const float PI = 3.1415926535897932;
    const float TWO_PI = 6.2831853071795865;
    void main() {
      float u = mix(uUvRect.x, uUvRect.z, aPos.x);
      float v = mix(uUvRect.y, uUvRect.w, aPos.y);
      float ra  = (1.0 - u) * TWO_PI;
      float dec = (0.5 - v) * PI;
      float cosD = cos(dec);
      vec3 pos = vec3(cosD * cos(ra), sin(dec), uSignZ * cosD * sin(ra));
      gl_Position = uViewProj * vec4(pos, 1.0);
      vTexCoord = aPos;
    }
  `;

  const TILE_FS = `
    precision mediump float;
    uniform sampler2D uTex;
    varying vec2 vTexCoord;
    void main() {
      gl_FragColor = texture2D(uTex, vTexCoord);
    }
  `;

  const BG_FS = `
    precision mediump float;
    uniform vec3 uColor;
    void main() {
      gl_FragColor = vec4(uColor, 1.0);
    }
  `;

  class SphericalSkyViewer {
    constructor(opts) {
      this.container = opts.containerEl;
      this.glCanvas = opts.glCanvasEl;
      this.overlayCanvas = opts.overlayCanvasEl;
      this.overlayCtx = this.overlayCanvas.getContext("2d");

      this.onCursorMove = opts.onCursorMove || null;
      this.onClickSky = opts.onClickSky || null;
      this.onViewChange = opts.onViewChange || null;
      this.onRenderOverlays = opts.onRenderOverlays || null;
      this.getOverlayData = opts.getOverlayData || (() => ({}));

      // Camera state
      this.raDeg = 180.0;
      this.decDeg = -20.0;
      this.zoom = 1.05;
      this.subMode = "globe"; // "globe" | "dome"
      this.active = false;
      this.nightMode = false;

      // Mosaic tile tracking
      this.mosaicVersion = 0;
      this.tileVersionQuery = "";
      this.cacheEpoch = 0;
      this.activeChunkSet = null; // Set<"cx,cy"> or null before first load
      this.tileCache = new Map(); // key -> { tex, state, lastUsed }
      this.loadQueue = [];
      this.inFlight = 0;
      this.frameCounter = 0;
      this.contextLost = false;
      this.dpr = 1;

      // Interaction & animation state
      this.dragging = false;
      this.dragMoved = false;
      this.hoverPointer = false;
      this.lastPtrX = 0;
      this.lastPtrY = 0;
      this.downPtrX = 0;
      this.downPtrY = 0;
      this.velRa = 0;
      this.velDec = 0;
      this.pinchStartDist = null;
      this.pinchStartZoom = 1.0;
      this.flyAnim = null;
      this.needsRender = true;
      this.rafId = null;

      this.gl = null;
      this._initWebGL();
      this._bindEvents();
    }

    _initWebGL() {
      try {
        const gl =
          this.glCanvas.getContext("webgl", { antialias: true, alpha: false, depth: false }) ||
          this.glCanvas.getContext("experimental-webgl", { antialias: true, alpha: false, depth: false });
        if (!gl) return;
        this.gl = gl;

        this.tileProg = createProgram(gl, SPHERE_VS, TILE_FS);
        this.bgProg = createProgram(gl, SPHERE_VS, BG_FS);

        this.tileLoc = {
          aPos: gl.getAttribLocation(this.tileProg, "aPos"),
          uViewProj: gl.getUniformLocation(this.tileProg, "uViewProj"),
          uUvRect: gl.getUniformLocation(this.tileProg, "uUvRect"),
          uSignZ: gl.getUniformLocation(this.tileProg, "uSignZ"),
          uTex: gl.getUniformLocation(this.tileProg, "uTex"),
        };
        this.bgLoc = {
          aPos: gl.getAttribLocation(this.bgProg, "aPos"),
          uViewProj: gl.getUniformLocation(this.bgProg, "uViewProj"),
          uUvRect: gl.getUniformLocation(this.bgProg, "uUvRect"),
          uSignZ: gl.getUniformLocation(this.bgProg, "uSignZ"),
          uColor: gl.getUniformLocation(this.bgProg, "uColor"),
        };

        // High-density sphere for solid background disc
        const bgMesh = makeSubdividedQuad(48, 24);
        this.bgVbo = gl.createBuffer();
        gl.bindBuffer(gl.ARRAY_BUFFER, this.bgVbo);
        gl.bufferData(gl.ARRAY_BUFFER, bgMesh.vertices, gl.STATIC_DRAW);
        this.bgIbo = gl.createBuffer();
        gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, this.bgIbo);
        gl.bufferData(gl.ELEMENT_ARRAY_BUFFER, bgMesh.indices, gl.STATIC_DRAW);
        this.bgIndexCount = bgMesh.indices.length;

        // Per-tile curved patch mesh (8x8 subdivisions -> silky smooth sphere)
        const tileMesh = makeSubdividedQuad(8, 8);
        this.tileVbo = gl.createBuffer();
        gl.bindBuffer(gl.ARRAY_BUFFER, this.tileVbo);
        gl.bufferData(gl.ARRAY_BUFFER, tileMesh.vertices, gl.STATIC_DRAW);
        this.tileIbo = gl.createBuffer();
        gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, this.tileIbo);
        gl.bufferData(gl.ELEMENT_ARRAY_BUFFER, tileMesh.indices, gl.STATIC_DRAW);
        this.tileIndexCount = tileMesh.indices.length;

        gl.disable(gl.DEPTH_TEST);
        gl.enable(gl.CULL_FACE);
        gl.cullFace(gl.BACK);
        gl.frontFace(gl.CCW);
      } catch (err) {
        console.warn("WebGL unavailable for SphericalSkyViewer; falling back to vector sphere.", err);
        this.gl = null;
      }
    }

    setActive(isActive) {
      this.active = Boolean(isActive);
      if (this.active) {
        this.resize();
        this.requestRender();
        if (!this.rafId) {
          this.rafId = requestAnimationFrame(() => this._tick());
        }
      } else {
        this.dragging = false;
        this.velRa = 0;
        this.velDec = 0;
        this.flyAnim = null;
        if (this.rafId) {
          cancelAnimationFrame(this.rafId);
          this.rafId = null;
        }
      }
    }

    setSubMode(mode) {
      const next = mode === "dome" ? "dome" : "globe";
      if (this.subMode === next) return;
      // Preserve approximate visible sky FOV across globe <-> dome transition
      const curFov = this.getApproxSkyFovDeg();
      this.subMode = next;
      this.zoom = this._zoomForSkyFov(curFov);
      this.requestRender();
      if (this.onViewChange) this.onViewChange(this.getViewState());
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

    setActiveChunks(chunkCoords) {
      if (!Array.isArray(chunkCoords)) return;
      const s = new Set();
      for (const pair of chunkCoords) {
        if (Array.isArray(pair) && pair.length >= 2) {
          s.add(`${pair[0]},${pair[1]}`);
        }
      }
      this.activeChunkSet = s;
      this.requestRender();
    }

    invalidateTiles(newVersion, force = false) {
      const ver = newVersion || Date.now();
      if (!force && ver === this.mosaicVersion && this.tileCache.size > 0) return;
      this.mosaicVersion = ver;
      this.cacheEpoch++;
      this.tileVersionQuery = force ? `${ver}_${this.cacheEpoch}` : String(ver);
      this.loadQueue = [];
      if (this.gl && !this.contextLost) {
        for (const entry of this.tileCache.values()) {
          if (entry.tex) {
            try {
              this.gl.deleteTexture(entry.tex);
            } catch {}
          }
        }
      }
      this.tileCache.clear();
      this.requestRender();
    }

    setView(raDeg, decDeg, skyFovDeg) {
      this.flyAnim = null;
      this.velRa = 0;
      this.velDec = 0;
      this.raDeg = normRaDeg(raDeg);
      this.decDeg = clamp(decDeg, -89.5, 89.5);
      if (skyFovDeg != null && Number.isFinite(skyFovDeg)) {
        this.zoom = this._zoomForSkyFov(skyFovDeg);
      }
      this.requestRender();
    }

    flyTo(raDeg, decDeg, skyFovDeg, durationMs = 520) {
      if (window.SkyUtil?.prefersReducedMotion?.() || durationMs <= 0) {
        this.setView(raDeg, decDeg, skyFovDeg);
        if (this.onViewChange) this.onViewChange(this.getViewState());
        return;
      }
      const startRa = this.raDeg;
      const targetRa = normRaDeg(raDeg);
      let deltaRa = ((targetRa - startRa + 540.0) % 360.0) - 180.0;
      const startDec = this.decDeg;
      const targetDec = clamp(decDeg, -89.5, 89.5);
      const startZoom = this.zoom;
      const targetZoom = skyFovDeg != null ? this._zoomForSkyFov(skyFovDeg) : this.zoom;
      this.velRa = 0;
      this.velDec = 0;
      this.flyAnim = {
        t0: performance.now(),
        dur: durationMs,
        startRa,
        deltaRa,
        startDec,
        targetDec,
        startZoom,
        targetZoom,
      };
      this.requestRender();
    }

    zoomBy(factor) {
      this.flyAnim = null;
      this.zoom = clamp(this.zoom * factor, MIN_ZOOM, MAX_ZOOM);
      this.requestRender();
      if (this.onViewChange) this.onViewChange(this.getViewState());
    }

    resetView() {
      this.flyTo(180.0, -20.0, this.subMode === "globe" ? 115.0 : 95.0, 480);
    }

    getApproxSkyFovDeg() {
      if (this.subMode === "dome") {
        return clamp(DOME_BASE_FOV_DEG / this.zoom, 2.2, 118.0);
      }
      // Approximate surface angular height visible on exterior globe
      const halfCamRad = (GLOBE_BASE_FOV_DEG / this.zoom) * 0.5 * DEG2RAD;
      const sinArg = GLOBE_CAM_DIST * Math.sin(halfCamRad);
      if (sinArg >= 0.995) {
        return Math.acos(1.0 / GLOBE_CAM_DIST) * 2.0 * RAD2DEG;
      }
      const psi = Math.asin(sinArg) - halfCamRad;
      return clamp(psi * 2.0 * RAD2DEG, 2.0, 138.0);
    }

    _zoomForSkyFov(skyFovDeg) {
      const fov = clamp(skyFovDeg || 75.0, 2.5, 135.0);
      if (this.subMode === "dome") {
        return clamp(DOME_BASE_FOV_DEG / fov, MIN_ZOOM, MAX_ZOOM);
      }
      // Invert psi = asin(D * sin(theta)) - theta -> tan(theta) = sin(psi) / (D - cos(psi))
      const psi = clamp(fov * 0.5, 1.0, 64.0) * DEG2RAD;
      const theta = Math.atan2(Math.sin(psi), GLOBE_CAM_DIST - Math.cos(psi));
      const camFovDeg = Math.max(1.0, theta * 2.0 * RAD2DEG);
      return clamp(GLOBE_BASE_FOV_DEG / camFovDeg, MIN_ZOOM, MAX_ZOOM);
    }

    getViewState() {
      return {
        raDeg: this.raDeg,
        decDeg: this.decDeg,
        zoom: this.zoom,
        subMode: this.subMode,
        skyFovDeg: this.getApproxSkyFovDeg(),
      };
    }

    requestRender() {
      this.needsRender = true;
    }

    resize() {
      const w = Math.max(1, this.container.clientWidth);
      const h = Math.max(1, this.container.clientHeight);
      const dpr = Math.min(window.devicePixelRatio || 1, 2);
      const cw = Math.round(w * dpr);
      const ch = Math.round(h * dpr);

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

    _getCameraBasis() {
      const w = this.cssWidth || this.container.clientWidth || 800;
      const h = this.cssHeight || this.container.clientHeight || 600;
      const aspect = w / h;
      const isGlobe = this.subMode === "globe";
      const signZ = isGlobe ? 1.0 : -1.0;

      const P0 = raDecToUnitVec(this.raDeg, this.decDeg, signZ);
      const camPos = isGlobe ? [P0[0] * GLOBE_CAM_DIST, P0[1] * GLOBE_CAM_DIST, P0[2] * GLOBE_CAM_DIST] : [0, 0, 0];
      const F = isGlobe ? [-P0[0], -P0[1], -P0[2]] : P0;
      const R = norm3(cross3(F, [0, 1, 0]));
      const U = norm3(cross3(R, F));

      const fovYDeg = isGlobe
        ? clamp(GLOBE_BASE_FOV_DEG / this.zoom, 1.2, 62.0)
        : clamp(DOME_BASE_FOV_DEG / this.zoom, 2.2, 118.0);
      const f = 1.0 / Math.tan(fovYDeg * 0.5 * DEG2RAD);

      // Column-major 4x4 ViewProj matrix for WebGL
      const near = 0.05;
      const far = 10.0;
      const nf = 1.0 / (near - far);

      const tx = -dot3(R, camPos);
      const ty = -dot3(U, camPos);
      const tz = dot3(F, camPos);

      // P * V where V rows are R, U, -F, [0,0,0,1]
      const sx = f / aspect;
      const sy = f;
      const pz = (far + near) * nf;
      const pw = 2.0 * far * near * nf;

      const viewProj = new Float32Array([
        sx * R[0], sy * U[0], -pz * F[0], F[0],
        sx * R[1], sy * U[1], -pz * F[1], F[1],
        sx * R[2], sy * U[2], -pz * F[2], F[2],
        sx * tx,   sy * ty,   pz * tz + pw, -tz,
      ]);

      return {
        w,
        h,
        aspect,
        isGlobe,
        signZ,
        P0,
        camPos,
        F,
        R,
        U,
        fovYDeg,
        f,
        viewProj,
        minDot: isGlobe ? 1.0 / GLOBE_CAM_DIST : 0.05,
      };
    }

    projectRaDec(raDeg, decDeg, cam) {
      const P = raDecToUnitVec(raDeg, decDeg, cam.signZ);
      const facing = cam.isGlobe ? dot3(P, cam.P0) : dot3(P, cam.F);
      if (facing <= cam.minDot) return null;

      const rx = P[0] - cam.camPos[0];
      const ry = P[1] - cam.camPos[1];
      const rz = P[2] - cam.camPos[2];

      const cx = rx * cam.R[0] + ry * cam.R[1] + rz * cam.R[2];
      const cy = rx * cam.U[0] + ry * cam.U[1] + rz * cam.U[2];
      const depth = rx * cam.F[0] + ry * cam.F[1] + rz * cam.F[2];
      if (depth <= 0.02) return null;

      const ndcX = (cx * cam.f) / (cam.aspect * depth);
      const ndcY = (cy * cam.f) / depth;
      return {
        x: (ndcX * 0.5 + 0.5) * cam.w,
        y: (0.5 - ndcY * 0.5) * cam.h,
        facing,
      };
    }

    screenToRaDec(sx, sy) {
      const cam = this._getCameraBasis();
      const ndcX = (sx / cam.w) * 2.0 - 1.0;
      const ndcY = 1.0 - (sy / cam.h) * 2.0;

      const dx = cam.F[0] + (ndcX * cam.aspect / cam.f) * cam.R[0] + (ndcY / cam.f) * cam.U[0];
      const dy = cam.F[1] + (ndcX * cam.aspect / cam.f) * cam.R[1] + (ndcY / cam.f) * cam.U[1];
      const dz = cam.F[2] + (ndcX * cam.aspect / cam.f) * cam.R[2] + (ndcY / cam.f) * cam.U[2];
      const ray = norm3([dx, dy, dz]);

      let hit;
      if (cam.isGlobe) {
        const b = dot3(cam.camPos, ray);
        const c = GLOBE_CAM_DIST * GLOBE_CAM_DIST - 1.0;
        const disc = b * b - c;
        if (disc < 0) return null;
        const t = -b - Math.sqrt(disc);
        hit = [
          cam.camPos[0] + t * ray[0],
          cam.camPos[1] + t * ray[1],
          cam.camPos[2] + t * ray[2],
        ];
      } else {
        hit = ray;
      }

      const dec = Math.asin(clamp(hit[1], -1.0, 1.0)) * RAD2DEG;
      const ra = normRaDeg(Math.atan2(cam.signZ * hit[2], hit[0]) * RAD2DEG);
      return { ra, dec };
    }

    _tileHasData(level, tx, ty) {
      if (!this.activeChunkSet) {
        return level <= 10;
      }
      if (this.activeChunkSet.size === 0) {
        return false;
      }
      if (level === 12) {
        return this.activeChunkSet.has(`${tx},${ty}`);
      }
      if (level === 13) {
        return this.activeChunkSet.has(`${tx >> 1},${ty >> 1}`);
      }
      if (level === 14) {
        return this.activeChunkSet.has(`${tx >> 2},${ty >> 2}`);
      }
      if (level === 11) {
        const bx = tx * 2;
        const by = ty * 2;
        for (let dy = 0; dy < 2; dy++) {
          for (let dx = 0; dx < 2; dx++) {
            if (this.activeChunkSet.has(`${bx + dx},${by + dy}`)) return true;
          }
        }
        return false;
      }
      if (level === 10) {
        const bx = tx * 4;
        const by = ty * 4;
        for (let dy = 0; dy < 4; dy++) {
          for (let dx = 0; dx < 4; dx++) {
            if (this.activeChunkSet.has(`${bx + dx},${by + dy}`)) return true;
          }
        }
        return false;
      }
      return true;
    }

    _tileVisible(level, tx, ty, cam, maxViewAngleRad) {
      const cols = 1 << (level - 8);
      const rows = 1 << (level - 9);
      const u0 = tx / cols;
      const u1 = (tx + 1) / cols;
      const v0 = ty / rows;
      const v1 = (ty + 1) / rows;
      const uMid = 0.5 * (u0 + u1);
      const vMid = 0.5 * (v0 + v1);

      const raC = (1.0 - uMid) * 360.0;
      const decC = (0.5 - vMid) * 180.0;
      const cVec = raDecToUnitVec(raC, decC, cam.signZ);

      // Compute conservative angular radius from center to tile corners
      const corners = [
        raDecToUnitVec((1.0 - u0) * 360.0, (0.5 - v0) * 180.0, cam.signZ),
        raDecToUnitVec((1.0 - u1) * 360.0, (0.5 - v0) * 180.0, cam.signZ),
        raDecToUnitVec((1.0 - u0) * 360.0, (0.5 - v1) * 180.0, cam.signZ),
        raDecToUnitVec((1.0 - u1) * 360.0, (0.5 - v1) * 180.0, cam.signZ),
      ];
      let minCornerDot = 1.0;
      for (const cv of corners) {
        const d = dot3(cVec, cv);
        if (d < minCornerDot) minCornerDot = d;
      }
      const tileRad = Math.acos(clamp(minCornerDot, -1.0, 1.0)) + 0.08;
      const refDir = cam.isGlobe ? cam.P0 : cam.F;
      const ang = Math.acos(clamp(dot3(cVec, refDir), -1.0, 1.0));
      return ang <= maxViewAngleRad + tileRad;
    }

    _requestTile(level, tx, ty) {
      const key = `${level}/${tx}_${ty}`;
      const existing = this.tileCache.get(key);
      if (existing) {
        existing.lastUsed = this.frameCounter;
        return existing;
      }

      const entry = { tex: null, state: "queued", lastUsed: this.frameCounter, level, tx, ty, key };
      this.tileCache.set(key, entry);
      this.loadQueue.push(entry);
      this._pumpTileLoads();
      return entry;
    }

    _pumpTileLoads() {
      if (!this.gl || this.contextLost) return;
      while (this.inFlight < MAX_CONCURRENT_LOADS && this.loadQueue.length > 0) {
        const entry = this.loadQueue.shift();
        if (!entry || entry.state !== "queued") continue;
        // Verify entry is still in current cache (not invalidated)
        if (this.tileCache.get(entry.key) !== entry) continue;

        entry.state = "loading";
        this.inFlight++;
        const verAtStart = this.mosaicVersion;
        const epochAtStart = this.cacheEpoch;
        const qVer = this.tileVersionQuery || (verAtStart ? String(verAtStart) : "");
        const img = new Image();
        img.crossOrigin = "anonymous";
        img.decoding = "async";
        img.onload = () => {
          this.inFlight = Math.max(0, this.inFlight - 1);
          if (
            verAtStart !== this.mosaicVersion ||
            epochAtStart !== this.cacheEpoch ||
            this.tileCache.get(entry.key) !== entry ||
            !this.gl ||
            this.contextLost
          ) {
            this._pumpTileLoads();
            return;
          }
          const gl = this.gl;
          const tex = gl.createTexture();
          gl.bindTexture(gl.TEXTURE_2D, tex);
          gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
          gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
          gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
          gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);
          gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, img);
          entry.tex = tex;
          entry.state = "ready";
          this._evictLruIfNeeded();
          this.requestRender();
          this._pumpTileLoads();
        };
        img.onerror = () => {
          this.inFlight = Math.max(0, this.inFlight - 1);
          entry.state = "error";
          this._pumpTileLoads();
        };
        const suffix = qVer ? `?v=${encodeURIComponent(qVer)}` : "";
        img.src = `/mosaic_tiles/sky_mosaic_files/${entry.level}/${entry.tx}_${entry.ty}.jpg${suffix}`;
      }
    }

    _evictLruIfNeeded() {
      if (this.tileCache.size <= MAX_CACHE_TILES || !this.gl) return;
      const entries = Array.from(this.tileCache.values())
        .filter((e) => e.level > 10 && e.state === "ready")
        .sort((a, b) => a.lastUsed - b.lastUsed);
      const excess = this.tileCache.size - MAX_CACHE_TILES + 24;
      for (let i = 0; i < Math.min(excess, entries.length); i++) {
        const e = entries[i];
        if (e.tex) this.gl.deleteTexture(e.tex);
        this.tileCache.delete(e.key);
      }
    }

    _chooseTargetLevel(skyFovDeg) {
      if (skyFovDeg >= 92.0) return 11;
      if (skyFovDeg >= 48.0) return 12;
      if (skyFovDeg >= 22.0) return 13;
      return 14;
    }

    _renderWebGL(cam) {
      const gl = this.gl;
      if (!gl || this.contextLost) return;

      gl.viewport(0, 0, this.glCanvas.width, this.glCanvas.height);
      if (this.nightMode) {
        gl.clearColor(0.0, 0.0, 0.0, 1.0);
      } else {
        gl.clearColor(0.014, 0.020, 0.036, 1.0);
      }
      gl.clear(gl.COLOR_BUFFER_BIT);

      // 1. Draw solid dark-sky celestial sphere base
      gl.useProgram(this.bgProg);
      gl.bindBuffer(gl.ARRAY_BUFFER, this.bgVbo);
      gl.enableVertexAttribArray(this.bgLoc.aPos);
      gl.vertexAttribPointer(this.bgLoc.aPos, 2, gl.FLOAT, false, 0, 0);
      gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, this.bgIbo);
      gl.uniformMatrix4fv(this.bgLoc.uViewProj, false, cam.viewProj);
      gl.uniform4f(this.bgLoc.uUvRect, 0.0, 0.0, 1.0, 1.0);
      gl.uniform1f(this.bgLoc.uSignZ, cam.signZ);
      if (this.nightMode) {
        gl.uniform3f(this.bgLoc.uColor, 0.04, 0.0, 0.0);
      } else {
        gl.uniform3f(this.bgLoc.uColor, 5 / 255, 7 / 255, 12 / 255);
      }
      gl.drawElements(gl.TRIANGLES, this.bgIndexCount, gl.UNSIGNED_SHORT, 0);

      // 2. Render LOD DeepZoom tiles onto the sphere
      const skyFov = this.getApproxSkyFovDeg();
      const targetLevel = this._chooseTargetLevel(skyFov);
      const diagFactor = Math.hypot(1.0, cam.aspect);
      const maxViewAngleRad = cam.isGlobe
        ? Math.min(Math.acos(1.0 / GLOBE_CAM_DIST), clamp(skyFov * 0.55 * diagFactor, 8.0, 72.0) * DEG2RAD)
        : clamp(cam.fovYDeg * 0.55 * diagFactor, 8.0, 88.0) * DEG2RAD;

      gl.useProgram(this.tileProg);
      gl.bindBuffer(gl.ARRAY_BUFFER, this.tileVbo);
      gl.enableVertexAttribArray(this.tileLoc.aPos);
      gl.vertexAttribPointer(this.tileLoc.aPos, 2, gl.FLOAT, false, 0, 0);
      gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, this.tileIbo);
      gl.uniformMatrix4fv(this.tileLoc.uViewProj, false, cam.viewProj);
      gl.uniform1f(this.tileLoc.uSignZ, cam.signZ);
      gl.activeTexture(gl.TEXTURE0);
      gl.uniform1i(this.tileLoc.uTex, 0);

      // Draw coarse base layer (Level 10) first, any already-cached intermediate levels for smooth zoom,
      // and then actively stream & draw the target detail level on top.
      for (let lvl = 10; lvl <= targetLevel; lvl++) {
        const shouldRequest = lvl === 10 || lvl === targetLevel;
        const cols = 1 << (lvl - 8);
        const rows = 1 << (lvl - 9);
        for (let ty = 0; ty < rows; ty++) {
          for (let tx = 0; tx < cols; tx++) {
            if (!this._tileHasData(lvl, tx, ty)) continue;
            if (!this._tileVisible(lvl, tx, ty, cam, maxViewAngleRad)) continue;
            const key = `${lvl}/${tx}_${ty}`;
            const entry = shouldRequest ? this._requestTile(lvl, tx, ty) : this.tileCache.get(key);
            if (entry && entry.state === "ready" && entry.tex) {
              entry.lastUsed = this.frameCounter;
              gl.bindTexture(gl.TEXTURE_2D, entry.tex);
              gl.uniform4f(this.tileLoc.uUvRect, tx / cols, ty / rows, (tx + 1) / cols, (ty + 1) / rows);
              gl.drawElements(gl.TRIANGLES, this.tileIndexCount, gl.UNSIGNED_SHORT, 0);
            }
          }
        }
      }
    }

    _drawSphericalArc(ctx, ra1, dec1, ra2, dec2, cam, steps = 8) {
      const v1 = raDecToUnitVec(ra1, dec1, cam.signZ);
      const v2 = raDecToUnitVec(ra2, dec2, cam.signZ);
      let drawing = false;
      ctx.beginPath();
      for (let i = 0; i <= steps; i++) {
        const t = i / steps;
        const vx = v1[0] * (1 - t) + v2[0] * t;
        const vy = v1[1] * (1 - t) + v2[1] * t;
        const vz = v1[2] * (1 - t) + v2[2] * t;
        const len = Math.hypot(vx, vy, vz);
        if (len < 1e-6) {
          drawing = false;
          continue;
        }
        const pVec = [vx / len, vy / len, vz / len];
        const facing = cam.isGlobe ? dot3(pVec, cam.P0) : dot3(pVec, cam.F);
        if (facing <= cam.minDot + 0.005) {
          drawing = false;
          continue;
        }
        const rx = pVec[0] - cam.camPos[0];
        const ry = pVec[1] - cam.camPos[1];
        const rz = pVec[2] - cam.camPos[2];
        const cx = rx * cam.R[0] + ry * cam.R[1] + rz * cam.R[2];
        const cy = rx * cam.U[0] + ry * cam.U[1] + rz * cam.U[2];
        const depth = rx * cam.F[0] + ry * cam.F[1] + rz * cam.F[2];
        if (depth <= 0.02) {
          drawing = false;
          continue;
        }
        const sx = ((cx * cam.f) / (cam.aspect * depth) * 0.5 + 0.5) * cam.w;
        const sy = (0.5 - ((cy * cam.f) / depth) * 0.5) * cam.h;
        if (!drawing) {
          ctx.moveTo(sx, sy);
          drawing = true;
        } else {
          ctx.lineTo(sx, sy);
        }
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
        fovDeg: this.getApproxSkyFovDeg(),
        mode: "sphere",
        subMode: this.subMode,
        wrapsRa: false,
        nightMode: this.nightMode,
        project: (ra, dec) => this.projectRaDec(ra, dec, cam),
        unproject: (sx, sy) => this.screenToRaDec(sx, sy),
      };

      // Software fallback base disc if WebGL is unavailable
      const globeRadiusPx = cam.isGlobe
        ? (h * 0.5) * cam.f / Math.sqrt(GLOBE_CAM_DIST * GLOBE_CAM_DIST - 1.0)
        : null;

      if (!this.gl && cam.isGlobe && globeRadiusPx) {
        ctx.save();
        ctx.beginPath();
        ctx.arc(w * 0.5, h * 0.5, globeRadiusPx, 0, TWO_PI);
        ctx.fillStyle = this.nightMode ? "#0a0000" : "#05070c";
        ctx.fill();
        ctx.restore();
      }

      // Subtle glowing outer limb ring around the 3D celestial globe (hollow ring so globe interior is never tinted)
      if (cam.isGlobe && globeRadiusPx && globeRadiusPx < Math.max(w, h) * 1.45) {
        ctx.save();
        const glowGrad = ctx.createRadialGradient(
          w * 0.5, h * 0.5, globeRadiusPx,
          w * 0.5, h * 0.5, globeRadiusPx + 22
        );
        if (this.nightMode) {
          glowGrad.addColorStop(0.0, "rgba(255, 50, 50, 0.34)");
          glowGrad.addColorStop(0.35, "rgba(255, 40, 40, 0.11)");
          glowGrad.addColorStop(1.0, "rgba(255, 40, 40, 0.0)");
        } else {
          glowGrad.addColorStop(0.0, "rgba(56, 189, 248, 0.34)");
          glowGrad.addColorStop(0.35, "rgba(56, 189, 248, 0.10)");
          glowGrad.addColorStop(1.0, "rgba(56, 189, 248, 0.0)");
        }
        ctx.beginPath();
        ctx.arc(w * 0.5, h * 0.5, globeRadiusPx + 22, 0, TWO_PI);
        ctx.arc(w * 0.5, h * 0.5, globeRadiusPx, 0, TWO_PI, true);
        ctx.fillStyle = glowGrad;
        ctx.fill("evenodd");

        ctx.beginPath();
        ctx.arc(w * 0.5, h * 0.5, globeRadiusPx, 0, TWO_PI);
        ctx.strokeStyle = this.nightMode ? "rgba(255, 70, 70, 0.55)" : "rgba(56, 189, 248, 0.48)";
        ctx.lineWidth = 1.4;
        ctx.stroke();
        ctx.restore();
      }

      const data = this.getOverlayData() || {};
      const showGrid = Boolean(data.showGrid);
      const showConst = Boolean(data.showConst);
      const showDso = Boolean(data.showDso);
      const showFoot = Boolean(data.showFoot);
      const catalog = data.catalog || { constellations: [], objects: [] };
      const footprints = data.footprints || [];
      const selectedCaptureId = data.selectedCaptureId || null;

      const gridColor = this.nightMode ? "rgba(255, 65, 65, 0.22)" : "rgba(56, 189, 248, 0.20)";
      const eqColor = this.nightMode ? "rgba(255, 95, 95, 0.36)" : "rgba(56, 189, 248, 0.34)";
      const labelColor = this.nightMode ? "rgba(255, 115, 115, 0.78)" : "rgba(148, 163, 184, 0.80)";
      const constColor = this.nightMode ? "rgba(255, 75, 75, 0.48)" : "rgba(129, 140, 248, 0.52)";
      const dsoColor = this.nightMode ? "rgba(255, 95, 95, 0.88)" : "rgba(250, 204, 21, 0.88)";
      const footColor = this.nightMode ? "rgba(255, 55, 55, 0.78)" : "rgba(56, 189, 248, 0.80)";

      if (this.onRenderOverlays) {
        this.onRenderOverlays(ctx, proj, "under");
      }

      // 1. Spherical RA/Dec Grid
      if (showGrid) {
        const skyFov = this.getApproxSkyFovDeg();
        const raStep = skyFov < 24 ? 15 : 30;
        const decStep = skyFov < 24 ? 15 : 30;

        ctx.save();
        ctx.lineWidth = 1;
        ctx.font = "11px Consolas, monospace";
        ctx.fillStyle = labelColor;

        // Meridians
        ctx.strokeStyle = gridColor;
        for (let ra = 0; ra < 360; ra += raStep) {
          let penDown = false;
          ctx.beginPath();
          for (let dec = -86; dec <= 86; dec += 4) {
            const pt = this.projectRaDec(ra, dec, cam);
            if (!pt) {
              penDown = false;
              continue;
            }
            if (!penDown) {
              ctx.moveTo(pt.x, pt.y);
              penDown = true;
            } else {
              ctx.lineTo(pt.x, pt.y);
            }
          }
          ctx.stroke();

          // RA label on equator or nearest visible latitude to camera dec
          const labelDec = Math.abs(this.decDeg) < 50 ? 0 : clamp(Math.round(this.decDeg / 30) * 30, -60, 60);
          const lp = this.projectRaDec(ra, labelDec, cam);
          if (lp && lp.x > 16 && lp.x < w - 34 && lp.y > 16 && lp.y < h - 16) {
            const hrs = ra / 15;
            const lbl = Number.isInteger(hrs) ? `${String(hrs).padStart(2, "0")}h` : `${hrs.toFixed(1)}h`;
            ctx.fillText(lbl, lp.x + 4, lp.y - 4);
          }
        }

        // Parallels
        for (let dec = -90 + decStep; dec <= 90 - decStep; dec += decStep) {
          ctx.strokeStyle = dec === 0 ? eqColor : gridColor;
          ctx.lineWidth = dec === 0 ? 1.35 : 1.0;
          let penDown = false;
          ctx.beginPath();
          for (let ra = 0; ra <= 360; ra += 4) {
            const pt = this.projectRaDec(ra, dec, cam);
            if (!pt) {
              penDown = false;
              continue;
            }
            if (!penDown) {
              ctx.moveTo(pt.x, pt.y);
              penDown = true;
            } else {
              ctx.lineTo(pt.x, pt.y);
            }
          }
          ctx.stroke();

          const lp = this.projectRaDec(this.raDeg, dec, cam);
          if (lp && lp.x > 16 && lp.x < w - 44 && lp.y > 16 && lp.y < h - 16) {
            ctx.fillText(`${dec >= 0 ? "+" : ""}${dec}°`, lp.x + 4, lp.y - 4);
          }
        }

        // Celestial Poles markers (NCP / SCP)
        for (const [poleDec, tag] of [[90, "NCP +90°"], [-90, "SCP -90°"]]) {
          const pp = this.projectRaDec(0, poleDec, cam);
          if (pp && pp.x > 0 && pp.x < w && pp.y > 0 && pp.y < h) {
            ctx.strokeStyle = eqColor;
            ctx.beginPath();
            ctx.moveTo(pp.x - 6, pp.y);
            ctx.lineTo(pp.x + 6, pp.y);
            ctx.moveTo(pp.x, pp.y - 6);
            ctx.lineTo(pp.x, pp.y + 6);
            ctx.stroke();
            ctx.fillText(tag, pp.x + 8, pp.y + 4);
          }
        }
        ctx.restore();
      }

      // 2. Constellations (great-circle arcs — seamless across RA=0/360!)
      if (showConst && catalog.constellations) {
        ctx.save();
        ctx.strokeStyle = constColor;
        ctx.fillStyle = constColor;
        ctx.lineWidth = 1.25;
        ctx.font = "12px Segoe UI, sans-serif";
        for (const con of catalog.constellations) {
          for (const seg of con.lines || []) {
            this._drawSphericalArc(ctx, seg[0], seg[1], seg[2], seg[3], cam, 8);
          }
          if (con.center) {
            const pc = this.projectRaDec(con.center[0], con.center[1], cam);
            if (pc && pc.x > -40 && pc.x < w + 40 && pc.y > -20 && pc.y < h + 20) {
              ctx.fillText(con.name, pc.x, pc.y);
            }
          }
        }
        ctx.restore();
      }

      // 3. Messier & NGC Objects
      if (showDso && catalog.objects) {
        ctx.save();
        ctx.strokeStyle = dsoColor;
        ctx.fillStyle = dsoColor;
        ctx.lineWidth = 1.4;
        ctx.font = "11px Consolas, monospace";
        for (const obj of catalog.objects) {
          const s = this.projectRaDec(obj.ra, obj.dec, cam);
          if (!s || s.x < -20 || s.x > w + 20 || s.y < -20 || s.y > h + 20) continue;
          ctx.beginPath();
          if (obj.type === "GAL") {
            ctx.ellipse(s.x, s.y, 7, 4, -0.4, 0, TWO_PI);
          } else {
            ctx.arc(s.x, s.y, 5, 0, TWO_PI);
          }
          ctx.stroke();
          ctx.fillText(obj.id, s.x + 8, s.y + 3);
        }
        ctx.restore();
      }

      // 4. Solved Capture Footprints (great-circle edges — zero pole/RA-seam distortion!)
      if (showFoot && footprints.length > 0) {
        const selectedSet = data.selectedCaptureIds instanceof Set
          ? data.selectedCaptureIds
          : new Set(Array.isArray(data.selectedCaptureIds) ? data.selectedCaptureIds : []);
        if (selectedCaptureId) selectedSet.add(selectedCaptureId);
        const candidateSet = data.candidateCaptureIds instanceof Set
          ? data.candidateCaptureIds
          : new Set(Array.isArray(data.candidateCaptureIds) ? data.candidateCaptureIds : []);
        const hoveredId = data.hoveredCaptureId || null;
        const hoveredMapSet = data.hoveredMapCaptureIds instanceof Set
          ? data.hoveredMapCaptureIds
          : new Set(Array.isArray(data.hoveredMapCaptureIds) ? data.hoveredMapCaptureIds : []);

        const rankOf = (fp) => {
          const cid = fp.captureId;
          if (cid === hoveredId || hoveredMapSet.has(cid)) return 3;
          if (selectedSet.has(cid)) return 2;
          if (candidateSet.has(cid)) return 1;
          return 0;
        };

        const orderedFootprints = [...footprints].sort((a, b) => rankOf(a) - rankOf(b));

        ctx.save();
        for (const fp of orderedFootprints) {
          let poly = fp._poly;
          if (!Array.isArray(poly)) {
            try {
              poly = JSON.parse(fp.footprintJson || "[]");
            } catch {
              poly = [];
            }
          }
          if (poly.length < 3) continue;

          const cid = fp.captureId;
          const isHov = cid === hoveredId || hoveredMapSet.has(cid);
          const isSel = selectedSet.has(cid);
          const isCand = !isSel && candidateSet.has(cid);
          const isHidden = fp.isVisible === false;

          if (isHov) {
            ctx.strokeStyle = this.nightMode ? "#ff8a8a" : "#facc15";
            ctx.lineWidth = 2.7;
            ctx.setLineDash(isHidden ? [5, 4] : []);
          } else if (isSel) {
            ctx.strokeStyle = this.nightMode ? "#ff5555" : "#22c55e";
            ctx.lineWidth = 2.4;
            ctx.setLineDash(isHidden ? [5, 4] : []);
          } else if (isCand) {
            ctx.strokeStyle = this.nightMode ? "rgba(255, 130, 80, 0.72)" : "rgba(245, 158, 11, 0.75)";
            ctx.lineWidth = 1.6;
            ctx.setLineDash([6, 4]);
          } else {
            ctx.strokeStyle = isHidden ? "rgba(148, 163, 184, 0.35)" : footColor;
            ctx.lineWidth = 1.3;
            ctx.setLineDash(isHidden ? [5, 4] : []);
          }

          // Project polygon vertices; if all visible, also draw soft translucent fill
          const projected = [];
          let allVisible = true;
          for (let i = 0; i < poly.length; i++) {
            const p = this.projectRaDec(poly[i][0], poly[i][1], cam);
            if (!p) {
              allVisible = false;
            }
            projected.push(p);
          }

          if (allVisible) {
            ctx.beginPath();
            ctx.moveTo(projected[0].x, projected[0].y);
            for (let i = 1; i < projected.length; i++) {
              ctx.lineTo(projected[i].x, projected[i].y);
            }
            ctx.closePath();
            if (isHov) {
              ctx.fillStyle = this.nightMode ? "rgba(255, 120, 120, 0.18)" : "rgba(250, 204, 21, 0.17)";
            } else if (isSel) {
              ctx.fillStyle = this.nightMode ? "rgba(255, 85, 85, 0.14)" : "rgba(34, 197, 94, 0.14)";
            } else if (isCand) {
              ctx.fillStyle = "rgba(245, 158, 11, 0.05)";
            } else if (isHidden) {
              ctx.fillStyle = "rgba(148, 163, 184, 0.03)";
            } else {
              ctx.fillStyle = "rgba(56, 189, 248, 0.05)";
            }
            ctx.fill();
            ctx.stroke();
          } else {
            for (let i = 0; i < poly.length; i++) {
              const a = poly[i];
              const b = poly[(i + 1) % poly.length];
              this._drawSphericalArc(ctx, a[0], a[1], b[0], b[1], cam, 4);
            }
          }
        }
        ctx.setLineDash([]);
        ctx.restore();
      }

      if (this.onRenderOverlays) {
        this.onRenderOverlays(ctx, proj, "over");
      }
    }

    _tick() {
      if (!this.active) return;

      // Update smooth flyTo animation
      if (this.flyAnim) {
        const now = performance.now();
        const t = clamp((now - this.flyAnim.t0) / this.flyAnim.dur, 0, 1);
        const ease = 1 - Math.pow(1 - t, 3);
        this.raDeg = normRaDeg(this.flyAnim.startRa + this.flyAnim.deltaRa * ease);
        this.decDeg = this.flyAnim.startDec + (this.flyAnim.targetDec - this.flyAnim.startDec) * ease;
        this.zoom = this.flyAnim.startZoom + (this.flyAnim.targetZoom - this.flyAnim.startZoom) * ease;
        this.needsRender = true;
        if (t >= 1) {
          this.flyAnim = null;
          if (this.onViewChange) this.onViewChange(this.getViewState());
        }
      } else if (!this.dragging && (Math.abs(this.velRa) > 0.004 || Math.abs(this.velDec) > 0.004)) {
        this.raDeg = normRaDeg(this.raDeg + this.velRa);
        this.decDeg = clamp(this.decDeg + this.velDec, -89.5, 89.5);
        this.velRa *= 0.88;
        this.velDec *= 0.88;
        this.needsRender = true;
      }

      if (this.needsRender) {
        this.needsRender = false;
        this.frameCounter++;
        const cam = this._getCameraBasis();
        this._renderWebGL(cam);
        this._renderOverlays(cam);
      }

      this.rafId = requestAnimationFrame(() => this._tick());
    }

    _applyDragDelta(dx, dy) {
      const h = this.cssHeight || this.container.clientHeight || 600;
      const degPerPx = this.getApproxSkyFovDeg() / Math.max(120, h);
      const cosDec = Math.max(0.28, Math.cos(this.decDeg * DEG2RAD));
      const dRa = (dx * degPerPx) / cosDec;
      const dDec = dy * degPerPx;

      this.raDeg = normRaDeg(this.raDeg + dRa);
      this.decDeg = clamp(this.decDeg + dDec, -89.5, 89.5);
      this.velRa = dRa * 0.45;
      this.velDec = dDec * 0.45;
      this.requestRender();
    }

    _bindEvents() {
      const el = this.glCanvas;

      el.addEventListener("mousedown", (e) => {
        if (!this.active || e.button !== 0) return;
        this.dragging = true;
        this.dragMoved = false;
        this.flyAnim = null;
        this.velRa = 0;
        this.velDec = 0;
        this.lastPtrX = e.clientX;
        this.lastPtrY = e.clientY;
        this.downPtrX = e.clientX;
        this.downPtrY = e.clientY;
        el.style.cursor = "grabbing";
      });

      window.addEventListener("mousemove", (e) => {
        if (!this.active) return;
        const rect = el.getBoundingClientRect();
        const sx = e.clientX - rect.left;
        const sy = e.clientY - rect.top;

        if (this.dragging) {
          const dx = e.clientX - this.lastPtrX;
          const dy = e.clientY - this.lastPtrY;
          this.lastPtrX = e.clientX;
          this.lastPtrY = e.clientY;
          if (Math.hypot(e.clientX - this.downPtrX, e.clientY - this.downPtrY) > 4) {
            this.dragMoved = true;
          }
          this._applyDragDelta(dx, dy);
        }

        if (sx >= 0 && sx <= rect.width && sy >= 0 && sy <= rect.height && this.onCursorMove) {
          const sky = this.screenToRaDec(sx, sy);
          this.onCursorMove(sky);
        }
      });

      window.addEventListener("mouseup", (e) => {
        if (!this.dragging) return;
        this.dragging = false;
        el.style.cursor = this.hoverPointer ? "pointer" : "grab";
        if (!this.dragMoved && this.onClickSky) {
          const rect = el.getBoundingClientRect();
          const sx = e.clientX - rect.left;
          const sy = e.clientY - rect.top;
          if (sx >= 0 && sx <= rect.width && sy >= 0 && sy <= rect.height) {
            const sky = this.screenToRaDec(sx, sy);
            if (sky) {
              this.onClickSky(sky, {
                shiftKey: Boolean(e.shiftKey),
                ctrlKey: Boolean(e.ctrlKey || e.metaKey),
              });
            }
          }
        } else if (this.onViewChange) {
          this.onViewChange(this.getViewState());
        }
      });

      el.addEventListener("mouseleave", () => {
        if (!this.active) return;
        if (this.onCursorMove) this.onCursorMove(null);
      });

      el.addEventListener("dblclick", (e) => {
        if (!this.active) return;
        const rect = el.getBoundingClientRect();
        const sky = this.screenToRaDec(e.clientX - rect.left, e.clientY - rect.top);
        if (sky) {
          const targetFov = Math.max(4.0, this.getApproxSkyFovDeg() * 0.55);
          this.flyTo(sky.ra, sky.dec, targetFov, 420);
        }
      });

      el.addEventListener(
        "wheel",
        (e) => {
          if (!this.active) return;
          e.preventDefault();
          const factor = e.deltaY < 0 ? 1.18 : 1 / 1.18;
          this.zoomBy(factor);
        },
        { passive: false }
      );

      // Touch drag + pinch zoom + tap-to-inspect
      el.addEventListener("webglcontextlost", (e) => {
        e.preventDefault();
        this.contextLost = true;
        this.loadQueue = [];
        this.tileCache.clear();
        this.gl = null;
      });
      el.addEventListener("webglcontextrestored", () => {
        this.contextLost = false;
        this.cacheEpoch++;
        this.tileCache.clear();
        this._initWebGL();
        this.resize();
        this.requestRender();
      });

      el.addEventListener(
        "touchstart",
        (e) => {
          if (!this.active) return;
          this.flyAnim = null;
          if (e.touches.length === 1) {
            this.dragging = true;
            this.dragMoved = false;
            this.lastPtrX = e.touches[0].clientX;
            this.lastPtrY = e.touches[0].clientY;
            this.downPtrX = this.lastPtrX;
            this.downPtrY = this.lastPtrY;
          } else if (e.touches.length === 2) {
            this.dragging = false;
            this.dragMoved = true;
            this.pinchStartDist = Math.hypot(
              e.touches[1].clientX - e.touches[0].clientX,
              e.touches[1].clientY - e.touches[0].clientY
            );
            this.pinchStartZoom = this.zoom;
          }
        },
        { passive: true }
      );

      el.addEventListener(
        "touchmove",
        (e) => {
          if (!this.active) return;
          if (e.touches.length === 1 && this.dragging) {
            e.preventDefault();
            const dx = e.touches[0].clientX - this.lastPtrX;
            const dy = e.touches[0].clientY - this.lastPtrY;
            this.lastPtrX = e.touches[0].clientX;
            this.lastPtrY = e.touches[0].clientY;
            if (Math.hypot(e.touches[0].clientX - this.downPtrX, e.touches[0].clientY - this.downPtrY) > 8) {
              this.dragMoved = true;
            }
            this._applyDragDelta(dx, dy);
          } else if (e.touches.length === 2 && this.pinchStartDist) {
            e.preventDefault();
            const d = Math.hypot(
              e.touches[1].clientX - e.touches[0].clientX,
              e.touches[1].clientY - e.touches[0].clientY
            );
            this.zoom = clamp(this.pinchStartZoom * (d / this.pinchStartDist), MIN_ZOOM, MAX_ZOOM);
            this.requestRender();
          }
        },
        { passive: false }
      );

      el.addEventListener("touchend", (e) => {
        const wasTap = this.dragging && !this.dragMoved && e.changedTouches && e.changedTouches.length === 1;
        this.dragging = false;
        this.pinchStartDist = null;
        if (wasTap && this.onClickSky) {
          const t = e.changedTouches[0];
          const rect = el.getBoundingClientRect();
          const sky = this.screenToRaDec(t.clientX - rect.left, t.clientY - rect.top);
          if (sky) {
            this.onClickSky(sky, { shiftKey: false, ctrlKey: false });
          }
        } else if (this.onViewChange) {
          this.onViewChange(this.getViewState());
        }
      });

      window.addEventListener("resize", () => {
        if (this.active) this.resize();
      });
    }
  }

  window.SphericalSkyViewer = SphericalSkyViewer;
})();
