/**
 * Planetary Observatory 3D Globe Viewer (100% Offline Three.js)
 * Renders Moon, Mars, Jupiter, and Saturn (with procedural 3D rings) viewed from outside.
 * Supports Albedo, 3D Solar Simulation (with bump relief), Collector Coverage Mode,
 * 3D back-face-culled IAU crater labels, temporal layers, and batch photo import.
 */

import * as THREE from '/lib/three/three.module.min.js';
import { OrbitControls } from '/lib/three/OrbitControls.js';

const BODY_FLATTENING = {
  moon: 0.0012,
  mars: 0.0059,
  jupiter: 0.0649,
  saturn: 0.0980,
};

const state = {
  bodies: [],
  currentBodyId: 'moon',
  visualMode: 'solar', // 'albedo' | 'solar' | 'coverage'
  solarLonDeg: 35,
  bumpScale: 0.035,
  showLabels: true,
  showReference: true,
  autoRotate: false,
  activeLayerId: null, // null = global mosaic
  features: [],
  layers: [],
  selectedFiles: [],
  pollTimer: null,
  lastCompletedCount: 0,
  cameraAnim: null,
};

// DOM references
const canvas = document.getElementById('globeCanvas');
const viewport = document.getElementById('globeViewport');
const labelsLayer = document.getElementById('labelsLayer');
const globeSummaryPill = document.getElementById('globeSummaryPill');
const hudBodyName = document.getElementById('hudBodyName');
const hudBodyType = document.getElementById('hudBodyType');
const hudRadius = document.getElementById('hudRadius');
const hudCoverage = document.getElementById('hudCoverage');
const hudCaptures = document.getElementById('hudCaptures');
const hudCursorCoords = document.getElementById('hudCursorCoords');
const layersCountBadge = document.getElementById('layersCountBadge');
const solarControls = document.getElementById('solarControls');
const coverageLegend = document.getElementById('coverageLegend');
const legendLibration = document.getElementById('legendLibration');
const sliderSolarLon = document.getElementById('sliderSolarLon');
const solarLonVal = document.getElementById('solarLonVal');
const sliderBumpScale = document.getElementById('sliderBumpScale');
const bumpScaleVal = document.getElementById('bumpScaleVal');
const chkShowLabels = document.getElementById('chkShowLabels');
const chkShowReference = document.getElementById('chkShowReference');
const globeToast = document.getElementById('globeToast');

// Drawers
const layersDrawer = document.getElementById('layersDrawer');
const importDrawer = document.getElementById('importDrawer');
const layersList = document.getElementById('layersList');
const layersSubtitle = document.getElementById('layersSubtitle');
const btnUseGlobalMosaic = document.getElementById('btnUseGlobalMosaic');

// Import DOM
const importBodySelect = document.getElementById('importBodySelect');
const dropZone = document.getElementById('dropZone');
const fileInput = document.getElementById('fileInput');
const btnPickFiles = document.getElementById('btnPickFiles');
const importDateUtc = document.getElementById('importDateUtc');
const importOptics = document.getElementById('importOptics');
const selectedFilesWrap = document.getElementById('selectedFilesWrap');
const selectedFilesCount = document.getElementById('selectedFilesCount');
const selectedFilesList = document.getElementById('selectedFilesList');
const btnClearFiles = document.getElementById('btnClearFiles');
const btnStartImport = document.getElementById('btnStartImport');
const importQueueBox = document.getElementById('importQueueBox');
const importQueueSummary = document.getElementById('importQueueSummary');
const importQueueList = document.getElementById('importQueueList');

// --- Three.js Scene Setup ---
const renderer = new THREE.WebGLRenderer({ canvas, antialias: true, alpha: true, powerPreference: 'high-performance' });
renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 2));
renderer.outputColorSpace = THREE.SRGBColorSpace;
renderer.toneMapping = THREE.ACESFilmicToneMapping;
renderer.toneMappingExposure = 1.05;

const scene = new THREE.Scene();

const camera = new THREE.PerspectiveCamera(42, 1, 0.05, 200);
camera.position.set(0, 0.35, 3.15);

const controls = new OrbitControls(camera, renderer.domElement);
controls.enableDamping = true;
controls.dampingFactor = 0.065;
controls.enablePan = false;
controls.minDistance = 1.16;
controls.maxDistance = 6.8;
controls.rotateSpeed = 0.65;
controls.zoomSpeed = 0.9;

// Lights
const ambientLight = new THREE.AmbientLight(0xffffff, 0.14);
scene.add(ambientLight);

const sunLight = new THREE.DirectionalLight(0xfffaf0, 2.35);
sunLight.position.set(5, 1.2, 4);
scene.add(sunLight);

// Subtle 3D starfield background
function buildStarfield() {
  const count = 2400;
  const positions = new Float32Array(count * 3);
  const colors = new Float32Array(count * 3);
  for (let i = 0; i < count; i++) {
    const r = 45 + Math.random() * 60;
    const u = Math.random();
    const v = Math.random();
    const theta = u * 2.0 * Math.PI;
    const phi = Math.acos(2.0 * v - 1.0);
    positions[i * 3] = r * Math.sin(phi) * Math.cos(theta);
    positions[i * 3 + 1] = r * Math.cos(phi);
    positions[i * 3 + 2] = r * Math.sin(phi) * Math.sin(theta);

    const tint = 0.72 + Math.random() * 0.28;
    const warm = Math.random();
    colors[i * 3] = tint * (warm > 0.7 ? 1.0 : 0.88);
    colors[i * 3 + 1] = tint * 0.92;
    colors[i * 3 + 2] = tint * (warm < 0.3 ? 1.0 : 0.85);
  }
  const geo = new THREE.BufferGeometry();
  geo.setAttribute('position', new THREE.BufferAttribute(positions, 3));
  geo.setAttribute('color', new THREE.BufferAttribute(colors, 3));
  const mat = new THREE.PointsMaterial({
    size: 0.18,
    vertexColors: true,
    transparent: true,
    opacity: 0.78,
    depthWrite: false,
  });
  return new THREE.Points(geo, mat);
}
scene.add(buildStarfield());

// Root group for the active celestial body
const bodyGroup = new THREE.Group();
scene.add(bodyGroup);

const sphereGeo = new THREE.SphereGeometry(1, 96, 64);
const sphereMat = new THREE.MeshStandardMaterial({
  color: 0xffffff,
  roughness: 0.92,
  metalness: 0.02,
  bumpScale: state.bumpScale,
});
const planetMesh = new THREE.Mesh(sphereGeo, sphereMat);
bodyGroup.add(planetMesh);

// Collector / Coverage Overlay Sphere
const coverageGeo = new THREE.SphereGeometry(1.004, 96, 64);
const coverageMat = new THREE.MeshBasicMaterial({
  transparent: true,
  opacity: 0.72,
  depthWrite: false,
  visible: false,
});
const coverageMesh = new THREE.Mesh(coverageGeo, coverageMat);
bodyGroup.add(coverageMesh);

// Saturn 3D Rings (procedural radial canvas texture with Cassini & Encke gaps)
function buildSaturnRings() {
  const innerR = 1.24;
  const outerR = 2.34;
  const ringGeo = new THREE.RingGeometry(innerR, outerR, 128, 1);

  // Remap UVs radially so u=0 is inner edge and u=1 is outer edge
  const pos = ringGeo.attributes.position;
  const uv = ringGeo.attributes.uv;
  const v3 = new THREE.Vector3();
  for (let i = 0; i < pos.count; i++) {
    v3.fromBufferAttribute(pos, i);
    const radius = v3.length();
    const u = (radius - innerR) / (outerR - innerR);
    uv.setXY(i, u, 0.5);
  }

  const c = document.createElement('canvas');
  c.width = 512;
  c.height = 16;
  const ctx = c.getContext('2d');
  for (let x = 0; x < 512; x++) {
    const t = x / 511;
    let alpha = 0.0;
    let r = 216, g = 198, b = 164;
    if (t < 0.16) {
      // C Ring (faint inner ring)
      alpha = 0.18 + 0.12 * Math.sin(t * 90);
      r = 165; g = 152; b = 132;
    } else if (t < 0.58) {
      // B Ring (bright dense ring)
      alpha = 0.76 + 0.14 * Math.sin(t * 140) + 0.06 * Math.cos(t * 310);
      r = 228; g = 210; b = 175;
    } else if (t < 0.65) {
      // Cassini Division (dark gap)
      alpha = 0.04;
    } else if (t < 0.94) {
      // A Ring
      alpha = 0.55 + 0.10 * Math.sin(t * 170);
      if (t > 0.85 && t < 0.87) alpha = 0.06; // Encke Gap
      r = 205; g = 190; b = 162;
    } else {
      // F Ring edge fade
      alpha = Math.max(0, (1.0 - t) / 0.06) * 0.25;
    }
    ctx.fillStyle = `rgba(${r}, ${g}, ${b}, ${Math.max(0, Math.min(1, alpha)).toFixed(3)})`;
    ctx.fillRect(x, 0, 1, 16);
  }

  const ringTex = new THREE.CanvasTexture(c);
  ringTex.colorSpace = THREE.SRGBColorSpace;
  const ringMat = new THREE.MeshStandardMaterial({
    map: ringTex,
    side: THREE.DoubleSide,
    transparent: true,
    roughness: 0.85,
    metalness: 0.0,
    depthWrite: false,
  });

  const mesh = new THREE.Mesh(ringGeo, ringMat);
  mesh.rotation.x = Math.PI / 2;
  mesh.visible = false;
  return mesh;
}
const saturnRings = buildSaturnRings();
bodyGroup.add(saturnRings);

// Texture loader helper
const texLoader = new THREE.TextureLoader();

function loadTextureAsync(url) {
  return new Promise((resolve) => {
    if (!url) {
      resolve(null);
      return;
    }
    const bust = url.includes('?') ? '&' : '?';
    texLoader.load(
      `${url}${bust}t=${Date.now()}`,
      (tex) => {
        tex.colorSpace = THREE.SRGBColorSpace;
        tex.anisotropy = Math.min(8, renderer.capabilities.getMaxAnisotropy());
        tex.wrapS = THREE.RepeatWrapping;
        tex.wrapT = THREE.ClampToEdgeWrapping;
        resolve(tex);
      },
      undefined,
      () => resolve(null)
    );
  });
}

function loadLinearTextureAsync(url) {
  return new Promise((resolve) => {
    if (!url) {
      resolve(null);
      return;
    }
    const bust = url.includes('?') ? '&' : '?';
    texLoader.load(
      `${url}${bust}t=${Date.now()}`,
      (tex) => {
        tex.colorSpace = THREE.NoColorSpace;
        tex.wrapS = THREE.RepeatWrapping;
        tex.wrapT = THREE.ClampToEdgeWrapping;
        resolve(tex);
      },
      undefined,
      () => resolve(null)
    );
  });
}

/**
 * Converts planetographic (latDeg, lonDeg) to Three.js SphereGeometry 3D point.
 * Equirectangular UV mapping in Three.js SphereGeometry:
 *   u = (lon + 180) / 360 -> phi = u * 2*PI
 *   x = -R * cos(phi) * cos(lat)
 *   y =  R * sin(lat)
 *   z =  R * sin(phi) * cos(lat)
 * With lon = 0° at u = 0.5 => phi = PI => x = +R, z = 0.
 * We rotate planetMesh.rotation.y = -Math.PI / 2 so lon = 0° faces +Z (toward camera)!
 */
function latLonToLocalVector3(latDeg, lonDeg, radius = 1.0, bodyId = state.currentBodyId) {
  const lat = THREE.MathUtils.degToRad(latDeg);
  const u = (lonDeg + 180.0) / 360.0;
  const phi = u * Math.PI * 2.0;
  const cosLat = Math.cos(lat);
  const flat = BODY_FLATTENING[bodyId] || 0.0;

  // SphereGeometry local vertex before planetMesh rotation.y = -PI/2
  const sx = -radius * Math.cos(phi) * cosLat;
  const sy = radius * (1.0 - flat) * Math.sin(lat);
  const sz = radius * Math.sin(phi) * cosLat;

  // Apply -PI/2 Y rotation so prime meridian (lon=0) faces +Z
  return new THREE.Vector3(sz, sy, -sx);
}

planetMesh.rotation.y = -Math.PI / 2;
coverageMesh.rotation.y = -Math.PI / 2;

function localVector3ToLatLon(vec, bodyId = state.currentBodyId) {
  const flat = BODY_FLATTENING[bodyId] || 0.0;
  const v = vec.clone();
  v.y /= Math.max(0.5, 1.0 - flat);
  v.normalize();
  // Undo -PI/2 Y rotation: sx = -v.z, sz = v.x
  const lat = THREE.MathUtils.radToDeg(Math.asin(THREE.MathUtils.clamp(v.y, -1, 1)));
  let phi = Math.atan2(v.x, v.z); // lon=0 at +Z -> phi=0
  let lon = THREE.MathUtils.radToDeg(phi);
  if (lon > 180) lon -= 360;
  if (lon < -180) lon += 360;
  return { lat, lon };
}

// --- Coverage ("Collector Mode") Overlay Texture Builder ---
function buildCoverageOverlayTexture(maskUrl, bodyId) {
  return new Promise((resolve) => {
    const w = 1024;
    const h = 512;
    const c = document.createElement('canvas');
    c.width = w;
    c.height = h;
    const ctx = c.getContext('2d');

    const drawGridAndLibration = () => {
      // Subtle lat/lon graticule
      ctx.strokeStyle = 'rgba(148, 163, 184, 0.20)';
      ctx.lineWidth = 1;
      for (let lon = -150; lon <= 180; lon += 30) {
        const x = ((lon + 180) / 360) * w;
        ctx.beginPath();
        ctx.moveTo(x, 0);
        ctx.lineTo(x, h);
        ctx.stroke();
      }
      for (let lat = -60; lat <= 60; lat += 30) {
        const y = ((90 - lat) / 180) * h;
        ctx.beginPath();
        ctx.moveTo(0, y);
        ctx.lineTo(w, y);
        ctx.stroke();
      }

      // Highlight lunar libration zones around +-90 deg longitude
      if (bodyId === 'moon') {
        ctx.fillStyle = 'rgba(56, 189, 248, 0.22)';
        const zones = [[-98, -82], [82, 98]];
        for (const [l0, l1] of zones) {
          const x0 = ((l0 + 180) / 360) * w;
          const x1 = ((l1 + 180) / 360) * w;
          ctx.fillRect(x0, 0, x1 - x0, h);
          ctx.strokeStyle = 'rgba(56, 189, 248, 0.65)';
          ctx.setLineDash([6, 4]);
          ctx.strokeRect(x0, 0, x1 - x0, h);
          ctx.setLineDash([]);
        }
      }
    };

    if (!maskUrl) {
      // Uncaptured whole sphere tinted softly amber
      ctx.fillStyle = 'rgba(245, 158, 11, 0.16)';
      ctx.fillRect(0, 0, w, h);
      drawGridAndLibration();
      const tex = new THREE.CanvasTexture(c);
      tex.colorSpace = THREE.SRGBColorSpace;
      resolve(tex);
      return;
    }

    const img = new Image();
    img.crossOrigin = 'anonymous';
    img.onload = () => {
      const tmp = document.createElement('canvas');
      tmp.width = w;
      tmp.height = h;
      const tctx = tmp.getContext('2d');
      tctx.drawImage(img, 0, 0, w, h);
      const srcData = tctx.getImageData(0, 0, w, h).data;
      const out = ctx.createImageData(w, h);
      const dst = out.data;

      for (let i = 0; i < srcData.length; i += 4) {
        const cov = srcData[i] / 255.0;
        if (cov > 0.08) {
          // Captured region: emerald/cyan glow
          dst[i] = 34;
          dst[i + 1] = 197;
          dst[i + 2] = 94;
          dst[i + 3] = Math.round(70 + Math.min(1, cov) * 110);
        } else {
          // Missing region: subtle dark-amber tint
          dst[i] = 245;
          dst[i + 1] = 158;
          dst[i + 2] = 11;
          dst[i + 3] = 42;
        }
      }
      ctx.putImageData(out, 0, 0);
      drawGridAndLibration();
      const tex = new THREE.CanvasTexture(c);
      tex.colorSpace = THREE.SRGBColorSpace;
      resolve(tex);
    };
    img.onerror = () => {
      ctx.fillStyle = 'rgba(245, 158, 11, 0.16)';
      ctx.fillRect(0, 0, w, h);
      drawGridAndLibration();
      const tex = new THREE.CanvasTexture(c);
      tex.colorSpace = THREE.SRGBColorSpace;
      resolve(tex);
    };
    img.src = `${maskUrl}?t=${Date.now()}`;
  });
}

// --- Lighting & Visual Modes ---
function applyLightingMode() {
  const mode = state.visualMode;
  solarControls.classList.toggle('hidden', mode !== 'solar');
  coverageLegend.classList.toggle('hidden', mode !== 'coverage');
  legendLibration.classList.toggle('hidden', state.currentBodyId !== 'moon');

  document.querySelectorAll('.mode-pill').forEach((btn) => {
    btn.classList.toggle('active', btn.dataset.mode === mode);
  });

  if (mode === 'albedo') {
    ambientLight.intensity = 2.15;
    sunLight.intensity = 0.0;
    sphereMat.bumpScale = 0.0;
    coverageMat.visible = false;
  } else if (mode === 'solar') {
    ambientLight.intensity = 0.13;
    sunLight.intensity = 2.45;
    sphereMat.bumpScale = state.bumpScale;
    coverageMat.visible = false;
    updateSunDirection();
  } else if (mode === 'coverage') {
    ambientLight.intensity = 1.65;
    sunLight.intensity = 0.45;
    sphereMat.bumpScale = 0.01;
    coverageMat.visible = true;
    updateSunDirection();
  }
  sphereMat.needsUpdate = true;
}

function updateSunDirection() {
  const rad = THREE.MathUtils.degToRad(state.solarLonDeg);
  const dist = 8.0;
  sunLight.position.set(Math.sin(rad) * dist, 1.35, Math.cos(rad) * dist);
}

// --- Feature Labels (3D Projection + Backface Culling + Zoom Filtering) ---
let labelNodes = [];

function rebuildFeatureLabelElements() {
  labelsLayer.innerHTML = '';
  labelNodes = state.features.map((f) => {
    const el = document.createElement('button');
    el.type = 'button';
    const typeSlug = (f.featureType || 'crater').toLowerCase().replace(/[^a-z]/g, '');
    el.className = `feature-label type-${typeSlug}`;
    el.innerHTML = `<span class="f-dot"></span><span>${escapeHtml(f.name)}</span>`;
    el.title = `${f.name} (${f.featureType}) • ${f.latitude.toFixed(1)}°, ${f.longitude.toFixed(1)}° • Ø ${Math.round(f.diameterKm)} km`;
    el.addEventListener('click', () => focusCameraOnLatLon(f.latitude, f.longitude));
    labelsLayer.appendChild(el);
    return {
      feature: f,
      el,
      localPos: latLonToLocalVector3(f.latitude, f.longitude, 1.006, state.currentBodyId),
    };
  });
}

const _tmpWorld = new THREE.Vector3();
const _tmpNormal = new THREE.Vector3();
const _tmpToCam = new THREE.Vector3();
const _tmpProj = new THREE.Vector3();

function updateLabelsProjection() {
  if (!state.showLabels || labelNodes.length === 0) {
    labelsLayer.style.display = 'none';
    return;
  }
  labelsLayer.style.display = 'block';

  const width = viewport.clientWidth;
  const height = viewport.clientHeight;
  const camDist = camera.position.length();

  // Dynamic zoom-based minimum feature diameter threshold
  let minDiamKm = 0;
  if (state.currentBodyId === 'moon') {
    if (camDist > 3.6) minDiamKm = 450;
    else if (camDist > 2.7) minDiamKm = 130;
    else if (camDist > 2.0) minDiamKm = 75;
    else minDiamKm = 0;
  } else if (state.currentBodyId === 'mars') {
    minDiamKm = camDist > 3.0 ? 800 : 0;
  }

  for (const item of labelNodes) {
    const f = item.feature;
    const isHero = f.name === 'Tycho' || f.name === 'Copernicus' || f.name === 'Plato' || f.name === 'Clavius';
    if (!isHero && f.diameterKm < minDiamKm) {
      item.el.style.display = 'none';
      continue;
    }

    _tmpWorld.copy(item.localPos).applyMatrix4(bodyGroup.matrixWorld);
    _tmpNormal.copy(_tmpWorld).normalize();
    _tmpToCam.copy(camera.position).sub(_tmpWorld).normalize();

    // Hide labels on the far side of the sphere (dot product <= 0.14)
    const dot = _tmpNormal.dot(_tmpToCam);
    if (dot <= 0.14) {
      item.el.style.display = 'none';
      continue;
    }

    _tmpProj.copy(_tmpWorld).project(camera);
    if (_tmpProj.z > 1.0) {
      item.el.style.display = 'none';
      continue;
    }

    const x = (_tmpProj.x * 0.5 + 0.5) * width;
    const y = (-_tmpProj.y * 0.5 + 0.5) * height;

    if (x < -40 || x > width + 40 || y < -30 || y > height + 30) {
      item.el.style.display = 'none';
      continue;
    }

    item.el.style.display = 'inline-flex';
    item.el.style.left = `${x.toFixed(1)}px`;
    item.el.style.top = `${y.toFixed(1)}px`;
    item.el.style.opacity = Math.min(1, (dot - 0.14) * 3.0).toFixed(2);
  }
}

function focusCameraOnLatLon(latDeg, lonDeg) {
  const targetDir = latLonToLocalVector3(latDeg, lonDeg, 1.0, state.currentBodyId).normalize();
  const targetDist = Math.max(1.55, Math.min(2.2, camera.position.length() * 0.78));
  state.cameraAnim = {
    startPos: camera.position.clone(),
    endPos: targetDir.multiplyScalar(targetDist),
    t: 0,
  };
}

// --- Raycasting for Lat/Lon Cursor Readout ---
const raycaster = new THREE.Raycaster();
const pointerNdc = new THREE.Vector2();

canvas.addEventListener('pointermove', (ev) => {
  const rect = canvas.getBoundingClientRect();
  pointerNdc.x = ((ev.clientX - rect.left) / rect.width) * 2 - 1;
  pointerNdc.y = -((ev.clientY - rect.top) / rect.height) * 2 + 1;
  raycaster.setFromCamera(pointerNdc, camera);
  const hits = raycaster.intersectObject(planetMesh, false);
  if (hits.length > 0) {
    const localPt = bodyGroup.worldToLocal(hits[0].point.clone());
    const { lat, lon } = localVector3ToLatLon(localPt, state.currentBodyId);
    const ns = lat >= 0 ? 'N' : 'S';
    const ew = lon >= 0 ? 'E' : 'W';
    hudCursorCoords.textContent = `Lat ${Math.abs(lat).toFixed(2)}° ${ns} • Lon ${Math.abs(lon).toFixed(2)}° ${ew}`;
  } else {
    hudCursorCoords.textContent = 'Lat --° • Lon --°';
  }
});

// --- Data Loading & Body Switching ---
async function fetchBodies() {
  const resp = await fetch('/api/bodies');
  if (!resp.ok) throw new Error('Falha ao carregar astros.');
  state.bodies = await resp.json();
  return state.bodies;
}

function getCurrentBody() {
  return state.bodies.find((b) => b.id === state.currentBodyId) || state.bodies[0] || null;
}

async function applyBodyTextures(body, overrideLayerUrl = null) {
  if (!body) return;
  const flat = BODY_FLATTENING[body.id] || 0.0;
  planetMesh.scale.set(1, 1 - flat, 1);
  coverageMesh.scale.set(1, 1 - flat, 1);

  // Show Saturn rings only for Saturn, with realistic 26.7° axial tilt feel
  saturnRings.visible = body.id === 'saturn';
  bodyGroup.rotation.z = body.id === 'saturn' ? THREE.MathUtils.degToRad(16) : 0;

  let albedoUrl = overrideLayerUrl;
  if (!albedoUrl) {
    if (body.mosaicTextureUrl) {
      albedoUrl = body.mosaicTextureUrl;
    } else if (state.showReference && body.referenceTextureUrl) {
      albedoUrl = body.referenceTextureUrl;
    }
  }

  const [albedoTex, bumpTex, covTex] = await Promise.all([
    loadTextureAsync(albedoUrl),
    loadLinearTextureAsync(body.bumpTextureUrl),
    buildCoverageOverlayTexture(body.coverageMaskUrl, body.id),
  ]);

  if (sphereMat.map) sphereMat.map.dispose();
  if (sphereMat.bumpMap) sphereMat.bumpMap.dispose();
  if (coverageMat.map) coverageMat.map.dispose();

  sphereMat.map = albedoTex;
  sphereMat.bumpMap = bumpTex;
  sphereMat.color.set(albedoTex ? 0xffffff : 0x334155);
  sphereMat.needsUpdate = true;

  coverageMat.map = covTex;
  coverageMat.needsUpdate = true;
}

function updateHud(body) {
  if (!body) return;
  hudBodyName.textContent = body.name;
  hudBodyType.textContent = body.type === 'GasGiant' ? 'Gigante Gasoso' : 'Corpo Sólido';
  hudRadius.textContent = `${Math.round(body.radiusKm).toLocaleString('pt-BR')} km`;
  hudCoverage.textContent = `${Number(body.coveragePercent || 0).toFixed(2)}%`;
  hudCaptures.textContent = String(body.completedCaptures || 0);
  globeSummaryPill.textContent = `${body.name} • ${Number(body.coveragePercent || 0).toFixed(1)}% coberto • ${body.completedCaptures || 0} capturas`;
  layersCountBadge.textContent = String(body.totalCaptures || 0);
}

async function selectBody(bodyId) {
  state.currentBodyId = bodyId;
  state.activeLayerId = null;
  importBodySelect.value = bodyId;

  document.querySelectorAll('.body-tab').forEach((btn) => {
    const active = btn.dataset.body === bodyId;
    btn.classList.toggle('active', active);
    btn.setAttribute('aria-selected', active ? 'true' : 'false');
  });

  const body = getCurrentBody();
  updateHud(body);
  applyLightingMode();

  const [featuresResp, layersResp] = await Promise.all([
    fetch(`/api/bodies/${encodeURIComponent(bodyId)}/features`),
    fetch(`/api/bodies/${encodeURIComponent(bodyId)}/layers`),
  ]);

  state.features = featuresResp.ok ? await featuresResp.json() : [];
  state.layers = layersResp.ok ? await layersResp.json() : [];
  state.lastCompletedCount = state.layers.filter((l) => l.status === 'Completed').length;

  rebuildFeatureLabelElements();
  renderLayersList();
  await applyBodyTextures(body);
}

function renderLayersList() {
  const body = getCurrentBody();
  if (body) {
    layersSubtitle.textContent =
      body.type === 'GasGiant'
        ? 'Camadas temporais separadas por data (nuvens dinâmicas)'
        : 'Mosaico contínuo + histórico de sessões capturadas';
  }

  btnUseGlobalMosaic.classList.toggle('active', state.activeLayerId === null);
  layersList.innerHTML = '';

  if (state.layers.length === 0) {
    layersList.innerHTML = `<div class="layer-item-meta" style="padding:10px 4px;">Nenhuma captura importada para ${body ? escapeHtml(body.name) : 'este astro'} ainda. Clique em "+ Importar Fotos" para começar.</div>`;
    return;
  }

  for (const layer of state.layers) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = `layer-item ${state.activeLayerId === layer.id ? 'active' : ''}`;
    const stClass = layer.status === 'Completed' ? 'ok' : layer.status === 'Failed' ? 'err' : 'warn';
    const dt = formatUtcShort(layer.capturedAtUtc);
    const libStr =
      layer.librationLat != null && layer.librationLon != null && state.currentBodyId === 'moon'
        ? ` • Libração (${layer.librationLat.toFixed(1)}°, ${layer.librationLon.toFixed(1)}°)`
        : '';
    const sunStr =
      layer.subsolarLat != null && layer.subsolarLon != null
        ? ` • Sol (${layer.subsolarLat.toFixed(1)}°, ${layer.subsolarLon.toFixed(1)}°)`
        : '';

    btn.innerHTML = `
      <div class="layer-item-top">
        <strong>${escapeHtml(layer.fileName)}</strong>
        <span class="status-badge ${stClass}">${escapeHtml(layer.status)}</span>
      </div>
      <div class="layer-item-meta">
        ${escapeHtml(dt)}${layer.telescopeOptics ? ` • ${escapeHtml(layer.telescopeOptics)}` : ''}${sunStr}${libStr}
        ${layer.errorMessage ? `<div class="queue-item-err">${escapeHtml(layer.errorMessage)}</div>` : ''}
      </div>
    `;
    btn.addEventListener('click', async () => {
      if (layer.status !== 'Completed' || !layer.layerTextureUrl) {
        showToast('Esta captura ainda não possui textura reprojetada.');
        return;
      }
      state.activeLayerId = layer.id;
      renderLayersList();
      await applyBodyTextures(getCurrentBody(), layer.layerTextureUrl);
      showToast(`Exibindo camada temporal: ${layer.fileName}`);
    });
    layersList.appendChild(btn);
  }
}

// --- Batch Import Drawer ---
function updateSelectedFilesUI() {
  const n = state.selectedFiles.length;
  selectedFilesWrap.classList.toggle('hidden', n === 0);
  btnStartImport.disabled = n === 0;
  selectedFilesCount.textContent = `${n} ${n === 1 ? 'arquivo selecionado' : 'arquivos selecionados'}`;
  selectedFilesList.innerHTML = '';
  for (const f of state.selectedFiles) {
    const li = document.createElement('li');
    const kb = Math.max(1, Math.round(f.size / 1024));
    li.innerHTML = `<span>${escapeHtml(f.name)}</span><span style="color:var(--muted)">${kb >= 1024 ? (kb / 1024).toFixed(1) + ' MB' : kb + ' KB'}</span>`;
    selectedFilesList.appendChild(li);
  }
}

function addFiles(fileList) {
  const incoming = Array.from(fileList || []);
  for (const f of incoming) {
    if (!state.selectedFiles.some((x) => x.name === f.name && x.size === f.size)) {
      state.selectedFiles.push(f);
    }
  }
  updateSelectedFilesUI();
}

async function submitBatchImport() {
  if (state.selectedFiles.length === 0) return;
  const targetBody = importBodySelect.value;
  btnStartImport.disabled = true;
  btnStartImport.textContent = '⏳ Enviando...';

  try {
    const form = new FormData();
    for (const f of state.selectedFiles) {
      form.append('files', f, f.name);
    }
    if (importDateUtc.value) {
      const iso = new Date(importDateUtc.value + 'Z').toISOString();
      form.append('capturedAtUtc', iso);
    }
    if (importOptics.value.trim()) {
      form.append('telescopeOptics', importOptics.value.trim());
    }

    const resp = await fetch(`/api/bodies/${encodeURIComponent(targetBody)}/import`, {
      method: 'POST',
      body: form,
    });
    const data = await resp.json().catch(() => ({}));
    if (!resp.ok) {
      showToast(data.error || 'Erro ao importar fotos planetárias.');
      return;
    }

    showToast(`${data.importedCount} foto(s) enfileirada(s) para projeção 3D!`);
    state.selectedFiles = [];
    fileInput.value = '';
    updateSelectedFilesUI();

    if (targetBody !== state.currentBodyId) {
      await fetchBodies();
      await selectBody(targetBody);
    }
    startQueuePolling(targetBody);
  } catch (err) {
    showToast(`Falha no envio: ${err.message}`);
  } finally {
    btnStartImport.textContent = '🚀 Enviar e Projetar no Globo 3D';
    btnStartImport.disabled = state.selectedFiles.length === 0;
  }
}

function startQueuePolling(bodyId) {
  if (state.pollTimer) clearInterval(state.pollTimer);
  importQueueBox.classList.remove('hidden');

  const pollOnce = async () => {
    try {
      const [bodies, layersResp] = await Promise.all([
        fetchBodies(),
        fetch(`/api/bodies/${encodeURIComponent(bodyId)}/layers`),
      ]);
      const layers = layersResp.ok ? await layersResp.json() : [];
      if (bodyId === state.currentBodyId) {
        state.layers = layers;
        updateHud(getCurrentBody());
        renderLayersList();
      }

      const pending = layers.filter((l) => l.status === 'Pending' || l.status === 'Processing');
      const completed = layers.filter((l) => l.status === 'Completed');
      importQueueSummary.textContent = `${completed.length} OK • ${pending.length} na fila`;

      importQueueList.innerHTML = layers.slice(0, 12).map((l) => {
        const stClass = l.status === 'Completed' ? 'ok' : l.status === 'Failed' ? 'err' : 'warn';
        return `
          <div class="queue-item">
            <div class="queue-item-top">
              <span>${escapeHtml(l.fileName)}</span>
              <span class="status-badge ${stClass}">${escapeHtml(l.status)}</span>
            </div>
            ${l.errorMessage ? `<div class="queue-item-err">${escapeHtml(l.errorMessage)}</div>` : ''}
          </div>
        `;
      }).join('');

      // Reload 3D globe textures automatically whenever a new capture finishes
      if (bodyId === state.currentBodyId && completed.length > state.lastCompletedCount) {
        state.lastCompletedCount = completed.length;
        state.activeLayerId = null;
        await applyBodyTextures(getCurrentBody());
        showToast('Globo 3D atualizado com o novo mosaico!');
      }

      if (pending.length === 0 && state.pollTimer) {
        clearInterval(state.pollTimer);
        state.pollTimer = null;
      }
    } catch {
      // Ignore transient poll errors
    }
  };

  pollOnce();
  state.pollTimer = setInterval(pollOnce, 2000);
}

// --- Utilities ---
let toastTimer = null;
function showToast(msg) {
  globeToast.textContent = msg;
  globeToast.classList.remove('hidden');
  if (toastTimer) clearTimeout(toastTimer);
  toastTimer = setTimeout(() => globeToast.classList.add('hidden'), 3600);
}

function escapeHtml(str) {
  return String(str ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

function formatUtcShort(iso) {
  if (!iso) return '--';
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return String(iso);
  return d.toISOString().replace('T', ' ').slice(0, 19) + ' UTC';
}

// --- Event Listeners ---
document.querySelectorAll('.body-tab').forEach((btn) => {
  btn.addEventListener('click', () => selectBody(btn.dataset.body));
});

document.querySelectorAll('.mode-pill').forEach((btn) => {
  btn.addEventListener('click', () => {
    state.visualMode = btn.dataset.mode;
    applyLightingMode();
  });
});

sliderSolarLon.addEventListener('input', () => {
  state.solarLonDeg = Number(sliderSolarLon.value);
  solarLonVal.textContent = `${state.solarLonDeg}°`;
  updateSunDirection();
});

sliderBumpScale.addEventListener('input', () => {
  state.bumpScale = Number(sliderBumpScale.value);
  bumpScaleVal.textContent = state.bumpScale.toFixed(3);
  if (state.visualMode === 'solar') {
    sphereMat.bumpScale = state.bumpScale;
  }
});

chkShowLabels.addEventListener('change', () => {
  state.showLabels = chkShowLabels.checked;
});

chkShowReference.addEventListener('change', () => {
  state.showReference = chkShowReference.checked;
  if (state.activeLayerId === null) {
    applyBodyTextures(getCurrentBody());
  }
});

document.getElementById('btnCamZoomIn').addEventListener('click', () => {
  const dist = Math.max(controls.minDistance, camera.position.length() * 0.78);
  camera.position.setLength(dist);
});

document.getElementById('btnCamZoomOut').addEventListener('click', () => {
  const dist = Math.min(controls.maxDistance, camera.position.length() * 1.28);
  camera.position.setLength(dist);
});

document.getElementById('btnCamReset').addEventListener('click', () => {
  state.cameraAnim = {
    startPos: camera.position.clone(),
    endPos: new THREE.Vector3(0, 0.35, 3.15),
    t: 0,
  };
});

const btnAutoRotate = document.getElementById('btnAutoRotate');
btnAutoRotate.addEventListener('click', () => {
  state.autoRotate = !state.autoRotate;
  controls.autoRotate = state.autoRotate;
  controls.autoRotateSpeed = 0.85;
  btnAutoRotate.classList.toggle('active', state.autoRotate);
});

document.getElementById('btnNightMode').addEventListener('click', () => {
  document.body.classList.toggle('night-mode');
});

// Drawers open/close
document.getElementById('btnToggleLayers').addEventListener('click', () => {
  importDrawer.classList.add('hidden');
  layersDrawer.classList.toggle('hidden');
  handleResize();
});
document.getElementById('btnCloseLayers').addEventListener('click', () => {
  layersDrawer.classList.add('hidden');
  handleResize();
});
document.getElementById('btnOpenImport').addEventListener('click', () => {
  layersDrawer.classList.add('hidden');
  importDrawer.classList.toggle('hidden');
  handleResize();
});
document.getElementById('btnCloseImport').addEventListener('click', () => {
  importDrawer.classList.add('hidden');
  handleResize();
});

btnUseGlobalMosaic.addEventListener('click', async () => {
  state.activeLayerId = null;
  renderLayersList();
  await applyBodyTextures(getCurrentBody());
  showToast('Exibindo mosaico global do astro.');
});

// Dropzone & file input
btnPickFiles.addEventListener('click', () => fileInput.click());
fileInput.addEventListener('change', () => addFiles(fileInput.files));
btnClearFiles.addEventListener('click', () => {
  state.selectedFiles = [];
  fileInput.value = '';
  updateSelectedFilesUI();
});
dropZone.addEventListener('dragover', (e) => {
  e.preventDefault();
  dropZone.classList.add('drag-over');
});
dropZone.addEventListener('dragleave', () => dropZone.classList.remove('drag-over'));
dropZone.addEventListener('drop', (e) => {
  e.preventDefault();
  dropZone.classList.remove('drag-over');
  addFiles(e.dataTransfer.files);
});
btnStartImport.addEventListener('click', submitBatchImport);

// Resize handler
function handleResize() {
  const w = Math.max(1, viewport.clientWidth);
  const h = Math.max(1, viewport.clientHeight);
  camera.aspect = w / h;
  camera.updateProjectionMatrix();
  renderer.setSize(w, h, false);
}
window.addEventListener('resize', handleResize);
new ResizeObserver(handleResize).observe(viewport);

// Main animation loop
function animate() {
  requestAnimationFrame(animate);

  if (state.cameraAnim) {
    state.cameraAnim.t = Math.min(1, state.cameraAnim.t + 0.06);
    const ease = 1 - Math.pow(1 - state.cameraAnim.t, 3);
    camera.position.lerpVectors(state.cameraAnim.startPos, state.cameraAnim.endPos, ease);
    if (state.cameraAnim.t >= 1) state.cameraAnim = null;
  }

  controls.update();
  renderer.render(scene, camera);
  updateLabelsProjection();
}

// Bootstrap
async function init() {
  handleResize();
  applyLightingMode();
  animate();
  try {
    await fetchBodies();
    await selectBody('moon');
  } catch (err) {
    showToast(`Erro ao inicializar Observatório Planetário: ${err.message}`);
  }
}

init();
