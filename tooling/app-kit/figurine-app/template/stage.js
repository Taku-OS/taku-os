import {
  Box3, Color, DataTexture, DirectionalLight, DoubleSide, Group, HemisphereLight, LatheGeometry, MathUtils,
  LinearFilter, Matrix4, Mesh, MeshBasicMaterial, MeshPhysicalMaterial, MeshStandardMaterial, NeutralToneMapping,
  PerspectiveCamera, PlaneGeometry, PMREMGenerator, Raycaster, Scene, ShaderMaterial, Spherical, TOUCH, Vector2, Vector3,
  WebGLRenderer,
} from 'three';
import { OrbitControls } from 'three/addons/controls/OrbitControls.js';
import { GLTFLoader } from 'three/addons/loaders/GLTFLoader.js';
import { RoomEnvironment } from 'three/addons/environments/RoomEnvironment.js';
import { STLExporter } from 'three/addons/exporters/STLExporter.js';
import { t } from './strings.js';

// Every model is normalised to one display height, so lights and shadows stay tuned.
const TOTAL_HEIGHT = 3.44;
const FOV = 24;
const DISTANCE = 11.2;
const HOME = { azimuth: 0.42, polar: 1.2 };
// Framing before the model arrives: a figure of display height on its saucer.
const EMPTY_FRAME = { radius: 1.9, top: TOTAL_HEIGHT };
const FINISHES = {
  matte: { rough: 1.9, coat: 0, coatRough: 0.6, env: 0.6 },
  satin: { rough: 1, coat: 0.16, coatRough: 0.42, env: 1 },
  gloss: { rough: 0.36, coat: 0.92, coatRough: 0.06, env: 1.5 },
};
const reduceMotion = matchMedia('(prefers-reduced-motion: reduce)');

// Frame-rate independent critically damped approach toward a target.
const approach = (value, target, dt, ms) => target + (value - target) * Math.exp(-dt / ms);

function softDisc(radius, opacity, core, hex) {
  const size = 128, data = new Uint8Array(size * size * 4), tint = new Color(hex);
  for (let i = 0; i < size * size; i++) {
    const d = Math.hypot(i % size - 63.5, Math.floor(i / size) - 63.5) / 64;
    const a = Math.exp(-(Math.max(0, d - core) ** 2) / (1 - core) ** 2 * 4.5);
    data.set([255 * tint.r, 255 * tint.g, 255 * tint.b, 255 * opacity * a], i * 4);
  }
  const map = new DataTexture(data, size, size);
  map.magFilter = map.minFilter = LinearFilter;
  map.needsUpdate = true;
  const disc = new Mesh(new PlaneGeometry(2 * radius, 2 * radius),
    new MeshBasicMaterial({ map, transparent: true, toneMapped: false, depthWrite: false }));
  disc.rotation.x = -Math.PI / 2;
  disc.renderOrder = -1;
  return disc;
}

// The saucer's upper surface from the centre out, in units of its radius; the lathe profile and
// the seating test below both read this one curve.
const DISH_SURFACE = [[0, 0.068], [0.4, 0.068], [0.72, 0.075], [0.9, 0.1], [0.95, 0.12], [0.985, 0.118], [1, 0.1]];

// A glazed ceramic saucer for models that arrive without their own DishBase. It is elliptical,
// its radii given along x and z, and its lip height stays modest on wide figures.
function ceramicDish(rx, rz) {
  const radius = Math.max(rx, rz), lip = Math.min(radius, 1.6) * 1.4;
  const ring = (points) => new LatheGeometry(points.map(([r, y]) => new Vector2(r * radius, y * lip)), 96);
  const underside = [[0, 0], [0.9, 0], [0.94, 0.012], [0.955, 0.04], [0.99, 0.075]];
  const glaze = new MeshPhysicalMaterial({ color: 0xf7efe4, roughness: 0.32, clearcoat: 0.7, clearcoatRoughness: 0.12 });
  const dish = new Group();
  dish.name = 'DishBase';
  dish.add(new Mesh(ring([...underside, ...[...DISH_SURFACE].reverse()]), glaze));
  dish.add(new Mesh(ring([[0.968, 0.112], [1.002, 0.106], [0.99, 0.121], [0.96, 0.121]]),
    new MeshStandardMaterial({ color: 0xe48a4c, roughness: 0.45 })));
  dish.scale.set(rx / radius, 1, rz / radius);
  // Height of the glaze above a point (x, z), or -Infinity beyond the rim.
  dish.userData.surface = (x, z) => {
    const r = Math.hypot(x / rx, z / rz);
    if (r > 1) return -Infinity;
    let i = 1;
    while (DISH_SURFACE[i][0] < r) i++;
    const [r0, y0] = DISH_SURFACE[i - 1], [r1, y1] = DISH_SURFACE[i];
    return (y0 + (y1 - y0) * (r - r0) / (r1 - r0)) * lip;
  };
  return dish;
}

// The laser scan plate that rides the print cut.
function scanPlate() {
  const material = new ShaderMaterial({
    uniforms: { laser: { value: new Color(0xff7a2c) } },
    transparent: true,
    depthWrite: false,
    side: DoubleSide,
    vertexShader: 'varying vec2 pos; void main(){ pos = position.xy; gl_Position = projectionMatrix * modelViewMatrix * vec4(position, 1.); }',
    fragmentShader: /* glsl */ `
      varying vec2 pos;
      uniform vec3 laser;
      void main() {
        float rr = length(pos * vec2(.596, .831));
        vec2 p = abs(fract(pos * 9.5 + .5) - .5);
        float lines = 1. - smoothstep(0., .032, min(p.x, p.y));
        float ring = 1. - smoothstep(.004, .014, abs(rr - 1.346));
        float halo = .34 * exp(-abs(rr - 1.346) * 28.);
        float disc = 1. - smoothstep(1.34, 1.36, rr);
        gl_FragColor = vec4(laser + vec3(.85, .24, .13) * ring, (.055 + .19 * lines) * disc + ring * .74 + halo);
        #include <colorspace_fragment>
      }`,
  });
  const plate = new Mesh(new PlaneGeometry(4.8, 3.7), material);
  plate.rotation.x = -Math.PI / 2;
  plate.visible = false;
  return plate;
}

export function createStage(host) {
  const renderer = new WebGLRenderer({ antialias: true, alpha: true, powerPreference: 'high-performance' });
  renderer.toneMapping = NeutralToneMapping;
  renderer.toneMappingExposure = 1.1;
  renderer.setClearColor(0x000000, 0);
  const canvas = renderer.domElement;
  canvas.setAttribute('aria-label', t.canvas);
  host.append(canvas);

  const scene = new Scene();
  const pmrem = new PMREMGenerator(renderer);
  const room = new RoomEnvironment();
  scene.environment = pmrem.fromScene(room, 0.031).texture;
  scene.environmentIntensity = 0.52;
  room.dispose();
  pmrem.dispose();

  // Warm three-point light that turns with the viewer, like a turntable under fixed studio lamps.
  const lights = new Group();
  const lamp = (hex, intensity, x, y, z) => {
    const light = new DirectionalLight(hex, intensity);
    light.position.set(x, y, z);
    lights.add(light);
    return light;
  };
  lamp(0xfff9f7, 2.27, -4, 6, 3.8);
  lamp(0xfff4d4, 4.11, 3, 3, -4);
  lamp(0xffefc3, 0.32, 2, -1, 4);
  lights.add(new HemisphereLight(0xfffbff, 0xffefce, 0.445));
  scene.add(lights);

  const camera = new PerspectiveCamera(FOV, 1, 0.1, 80);
  const controls = new OrbitControls(camera, canvas);
  Object.assign(controls, {
    enableDamping: true, dampingFactor: 0.075, enablePan: false, rotateSpeed: 0.82, zoomSpeed: 0.9,
    minPolarAngle: 0.3, maxPolarAngle: 1.5, minDistance: DISTANCE * 0.5, maxDistance: DISTANCE * 1.55,
  });
  controls.touches = { ONE: TOUCH.ROTATE, TWO: TOUCH.DOLLY_PAN };
  controls.target.set(0, EMPTY_FRAME.top * 0.5, 0);

  const turntable = new Group();
  scene.add(turntable);
  const shadowUnderDish = new Group(), shadowUnderFigure = new Group();
  turntable.add(shadowUnderDish, shadowUnderFigure);
  const plate = scanPlate();
  turntable.add(plate);
  const cut = { value: 1e3 }, scanColor = { value: new Color(0xff7a2c) };

  let model = null;
  let size = { w: 0, h: 0 }, frame = { top: 0, bottom: 0 };
  const view = { shift: 0, zoom: 1, shiftTo: 0, zoomTo: 1 };
  const state = { dish: true, dishMix: 1, dishVelocity: 0, scale: 1, scaleTo: 1, sway: 0, yaw: 0, yawTo: 0 };
  let finishName = 'satin';
  let tween = null, reveal = null, idleSince = performance.now(), dirty = true, running = true;
  let lastTime = performance.now(), raf = 0, onFrame = null;

  function resize() {
    const w = host.clientWidth, h = host.clientHeight;
    if (!w || !h) return;
    size = { w, h };
    renderer.setPixelRatio(Math.min(devicePixelRatio || 1, 2.5, 2200 / Math.max(w, h)));
    renderer.setSize(w, h, false);
    camera.aspect = w / h;
    fitView(true);
  }

  // Frame the whole model in the strip between the app bar and the bottom sheet. The radius is
  // the widest reach from the turntable axis, so no turn or sway can push the model off screen;
  // vertically the model is seen from the home elevation.
  function fitView(snap) {
    const { w, h } = size;
    if (!w || !h) return;
    const visible = Math.max(120, h - frame.top - frame.bottom);
    const { radius, top } = model ? model.frame : EMPTY_FRAME;
    const half = Math.tan(MathUtils.degToRad(FOV / 2)) * DISTANCE;
    const tall = top / 2 * Math.sin(HOME.polar) + radius * Math.cos(HOME.polar);
    view.zoomTo = Math.min(visible / h * half / (tall * 1.1), w / h * half / (radius * 1.3), 1.15);
    view.shiftTo = (frame.bottom - frame.top) / 2;
    if (snap) Object.assign(view, { zoom: view.zoomTo, shift: view.shiftTo });
    applyView();
  }

  function applyView() {
    camera.zoom = view.zoom;
    camera.setViewOffset(size.w, size.h, 0, view.shift, size.w, size.h);
    camera.updateProjectionMatrix();
    dirty = true;
  }

  function sphericalNow() {
    return new Spherical().setFromVector3(camera.position.clone().sub(controls.target));
  }

  function placeCamera(s) {
    camera.position.setFromSpherical(s).add(controls.target);
    camera.lookAt(controls.target);
  }

  function stopMomentum() {
    controls.enableDamping = false;
    controls.update();
    controls.enableDamping = true;
  }

  function reset(animated = true) {
    stopMomentum();
    const from = sphericalNow();
    const to = new Spherical(DISTANCE, HOME.polar, HOME.azimuth);
    let delta = (to.theta - from.theta) % (2 * Math.PI);
    if (delta > Math.PI) delta -= 2 * Math.PI;
    if (delta < -Math.PI) delta += 2 * Math.PI;
    if (!animated || reduceMotion.matches) {
      placeCamera(to);
      tween = null;
    } else {
      tween = { from, theta: from.theta + delta, to, start: performance.now(), ms: 520 };
    }
    idleSince = performance.now();
    dirty = true;
  }

  function stepTween(now) {
    const t = Math.min(1, (now - tween.start) / tween.ms), e = 1 - Math.pow(1 - t, 3.2);
    placeCamera(new Spherical(
      MathUtils.lerp(tween.from.radius, tween.to.radius, e),
      MathUtils.lerp(tween.from.phi, tween.to.phi, e),
      MathUtils.lerp(tween.from.theta, tween.theta, e)));
    if (t === 1) tween = null;
  }

  // Interrupting any motion hands control straight back to the finger.
  canvas.addEventListener('pointerdown', () => {
    tween = null;
    idleSince = performance.now();
  });
  controls.addEventListener('change', () => { dirty = true; idleSince = performance.now(); });

  let lastTap = null;
  canvas.addEventListener('pointerup', (event) => {
    const now = performance.now();
    if (!event.isPrimary) return;
    const tap = { x: event.clientX, y: event.clientY, t: now };
    if (lastTap && now - lastTap.t < 320 && Math.hypot(tap.x - lastTap.x, tap.y - lastTap.y) < 28) {
      lastTap = null;
      host.dispatchEvent(new CustomEvent('doubletap'));
    } else lastTap = tap;
  });
  canvas.addEventListener('pointermove', (event) => {
    if (lastTap && Math.hypot(event.clientX - lastTap.x, event.clientY - lastTap.y) > 8) lastTap = null;
  });

  function printable(material) {
    material.side = DoubleSide;
    material.onBeforeCompile = (shader) => {
      shader.uniforms.cut = cut;
      shader.uniforms.scanColor = scanColor;
      shader.vertexShader = 'varying float worldHeight;\n' + shader.vertexShader.replace('#include <project_vertex>',
        '#include <project_vertex>\nworldHeight = (modelMatrix * vec4(transformed, 1.)).y;');
      shader.fragmentShader = 'uniform float cut;\nuniform vec3 scanColor;\nvarying float worldHeight;\n'
        + shader.fragmentShader
          .replace('#include <clipping_planes_fragment>', '#include <clipping_planes_fragment>\nif (worldHeight > cut) discard;')
          .replace('#include <opaque_fragment>', `
            if (!gl_FrontFacing && cut < 100.) outgoingLight = vec3(1., .217, .037);
            outgoingLight += scanColor * (3.25 * exp(-110. * (cut - worldHeight)) + .53 * exp(-16. * (cut - worldHeight)));
            #include <opaque_fragment>`);
    };
    material.customProgramCacheKey = () => 'taku-print';
  }

  // Swap glTF materials for physical ones so the finish control can add a clear coat.
  function upgrade(material) {
    const physical = new MeshPhysicalMaterial();
    MeshStandardMaterial.prototype.copy.call(physical, material);
    physical.defines = { STANDARD: '', PHYSICAL: '' };
    physical.userData = { baseRough: material.roughness, dish: false };
    printable(physical);
    material.dispose();
    return physical;
  }

  function bounds(object, skip) {
    const box = new Box3();
    object.updateMatrixWorld(true);
    object.traverse((node) => {
      if (!node.isMesh || skip?.(node)) return;
      box.expandByObject(node, true);
    });
    return box;
  }

  function within(node, ancestor) {
    for (let n = node; n; n = n.parent) if (n === ancestor) return true;
    return false;
  }

  // Every vertex of every solid mesh under root, in root's space.
  function eachVertex(root, visit) {
    root.updateMatrixWorld(true);
    const toRoot = root.matrixWorld.clone().invert(), p = new Vector3(), m = new Matrix4();
    root.traverse((node) => {
      if (!node.isMesh) return;
      m.multiplyMatrices(toRoot, node.matrixWorld);
      const position = node.geometry.attributes.position;
      for (let i = 0; i < position.count; i++) visit(p.fromBufferAttribute(position, i).applyMatrix4(m));
    });
  }

  // Scene graph of the mounted model: two siblings under the turntable holder.
  //   FigurineBody  the normalised model, its lowest point at local y = 0, lifted by `lift`
  //   DishBase      always resting on the stage floor (y = 0); squashes and fades when removed
  // Display, contact shadow and STL export all read these same nodes and lifts.
  function mount(gltf, facing) {
    const source = gltf.scene;
    let dish = null;
    source.traverse((node) => {
      if (!dish && /^dish[_ ]?base/i.test(node.name || '')) dish = node;
    });
    const materials = new Map();
    source.traverse((node) => {
      if (!node.isMesh) return;
      node.frustumCulled = true;
      const swap = (m) => {
        if (!materials.has(m)) materials.set(m, upgrade(m));
        return materials.get(m);
      };
      node.material = Array.isArray(node.material) ? node.material.map(swap) : swap(node.material);
    });
    // Normalise: centred on the body, its lowest point on y = 0. Wide figures are sized by their
    // footprint too, so a long, low model stays in the same scale band as an upright one.
    const own = !!dish;
    const body = bounds(source, own ? (node) => within(node, dish) : null);
    const all = own ? bounds(source) : body;
    const extent = all.getSize(new Vector3());
    const span = Math.max(extent.y, Math.max(extent.x, extent.z) * 0.62) || 1;
    const scale = (own ? TOTAL_HEIGHT : TOTAL_HEIGHT * 0.94) / span;
    const centre = body.getCenter(new Vector3());
    source.scale.setScalar(scale);
    source.position.set(-centre.x * scale, -body.min.y * scale, -centre.z * scale);
    const figure = new Group();
    figure.name = 'FigurineBody';
    figure.add(source);
    figure.updateMatrixWorld(true);
    const holder = new Group(), dishMount = new Group();
    holder.add(figure, dishMount);
    let lift;
    if (own) {
      // An authored dish keeps its exact fit: it moves out of the body with its transform, and
      // both shift up together until the dish rests on the floor.
      dishMount.attach(dish);
      const under = bounds(dish).min.y;
      dish.position.y -= under;
      lift = -under;
    } else {
      let reachX = 0, reachZ = 0;
      eachVertex(figure, (p) => {
        reachX = Math.max(reachX, Math.abs(p.x));
        reachZ = Math.max(reachZ, Math.abs(p.z));
      });
      const major = Math.max(reachX, reachZ, 0.9);
      const rx = Math.max(reachX * 1.08, major * 0.74), rz = Math.max(reachZ * 1.08, major * 0.74);
      // Grow the saucer until the whole silhouette stands inside its glaze, clear of the rim.
      let reach = 0;
      eachVertex(figure, (p) => { reach = Math.max(reach, Math.hypot(p.x / rx, p.z / rz)); });
      const grow = Math.max(1, reach / 0.93);
      dish = ceramicDish(rx * grow, rz * grow);
      dishMount.add(dish);
      // Seat the body on the glaze: the lowest lift at which no vertex dips below the surface.
      const { surface } = dish.userData;
      lift = 0;
      eachVertex(figure, (p) => { lift = Math.max(lift, surface(p.x, p.z) - p.y); });
      for (const node of dish.children) printable(node.material);
    }
    dish.traverse((node) => {
      if (!node.isMesh) return;
      const list = Array.isArray(node.material) ? node.material : [node.material];
      for (const m of list) m.userData.dish = true;
    });
    turntable.add(holder);
    figure.position.y = lift;
    holder.updateMatrixWorld(true);
    // The figure's own shadow lands on the dish right under its centre.
    const hit = new Raycaster(new Vector3(0, 1e3, 0), new Vector3(0, -1, 0)).intersectObject(dishMount, true)[0];
    const dishBox = bounds(dishMount), bodyBox = bounds(figure);
    let radius = 0, top = 0;
    eachVertex(holder, (p) => {
      radius = Math.max(radius, Math.hypot(p.x, p.z));
      top = Math.max(top, p.y);
    });
    const next = {
      holder, figure, source, dish: dishMount, own, materials: [...materials.values()],
      lift: { with: lift, without: 0 },
      contact: (hit ? hit.point.y : 0) + 0.013,
      footprint: Math.max(bodyBox.max.x - bodyBox.min.x, bodyBox.max.z - bodyBox.min.z) * 0.5,
      dishRadius: Math.max(dishBox.max.x - dishBox.min.x, dishBox.max.z - dishBox.min.z) * 0.5,
      frame: { radius, top },
      facing: ((facing | 0) % 4 + 4) % 4,
    };
    if (model) unmount(model);
    model = next;
    state.yaw = state.yawTo = model.facing * Math.PI / 2;
    turnTo(state.yaw + state.sway);
    controls.target.set(0, top / 2, 0);
    shadows();
    applyDish(true);
    applyFinish(true);
    fitView(true);
    reset(false);
    dirty = true;
    return { ownDish: own };
  }

  function unmount(old) {
    turntable.remove(old.holder);
    old.holder.traverse((node) => {
      if (node.geometry) node.geometry.dispose();
      if (node.material) {
        for (const m of Array.isArray(node.material) ? node.material : [node.material]) {
          for (const key of ['map', 'normalMap', 'roughnessMap', 'metalnessMap', 'aoMap', 'emissiveMap']) m[key]?.dispose();
          m.dispose();
        }
      }
    });
  }

  // The elliptical dish and its soft shadows turn together.
  function turnTo(angle) {
    model.holder.rotation.y = shadowUnderDish.rotation.y = shadowUnderFigure.rotation.y = angle;
    dirty = true;
  }

  function shadows() {
    for (const group of [shadowUnderDish, shadowUnderFigure]) {
      for (const child of [...group.children]) {
        child.geometry.dispose();
        child.material.map.dispose();
        child.material.dispose();
        group.remove(child);
      }
    }
    const r = model.dishRadius / 1.62;
    shadowUnderDish.scale.set(r, 1, r * 0.76);
    const wide = softDisc(2.15, 0.53, 0.548, 0x8d4827);
    wide.position.y = 0.001;
    const soft = softDisc(3.11, 0.274, 0.255, 0x9a5625);
    soft.position.set(0.316, 0, -0.215);
    shadowUnderDish.add(wide, soft);
    const f = model.footprint / 1.3;
    const tight = softDisc(1.39, 0.49, 0.29, 0x6b341a);
    tight.position.set(0.33 * f, 0.001, 0.195 * f);
    tight.scale.set(f, f * 0.73, 1);
    shadowUnderFigure.add(tight);
  }

  function applyDish(snap) {
    if (!model) return;
    if (snap) {
      state.dishMix = state.dish ? 1 : 0;
      state.dishVelocity = 0;
    }
    const mix = state.dishMix;
    const visible = mix > 0.02;
    model.dish.visible = visible;
    model.dish.traverse((node) => {
      if (!node.isMesh) return;
      for (const m of Array.isArray(node.material) ? node.material : [node.material]) {
        const fading = mix < 0.995;
        if (m.transparent !== fading) {
          m.transparent = fading;
          m.needsUpdate = true;
        }
        m.opacity = MathUtils.clamp(mix, 0, 1);
      }
    });
    const settle = 0.96 + 0.04 * MathUtils.clamp(mix, 0, 1.05);
    model.dish.scale.set(settle, MathUtils.clamp(mix, 0.2, 1.05), settle);
    model.figure.position.y = MathUtils.lerp(model.lift.without, model.lift.with, mix);
    shadowUnderDish.visible = visible;
    shadowUnderDish.children.forEach((disc) => { disc.material.opacity = MathUtils.clamp(mix, 0, 1); });
    shadowUnderFigure.position.y = MathUtils.clamp(mix, 0, 1) * model.contact;
    dirty = true;
  }

  function applyFinish(snap, dt = 16) {
    if (!model) return false;
    const finish = FINISHES[finishName];
    let moving = false;
    for (const m of model.materials) {
      const base = m.userData.baseRough;
      // Glassy eyes and fabric keep their character; the printable shell changes most.
      const keep = base < 0.25 || base > 0.86;
      const roughTo = keep ? base : MathUtils.clamp(base * finish.rough, 0.04, 1);
      const coatTo = finish.coat, envTo = finish.env;
      if (snap) {
        Object.assign(m, { roughness: roughTo, clearcoat: coatTo, clearcoatRoughness: finish.coatRough, envMapIntensity: envTo });
        continue;
      }
      m.roughness = approach(m.roughness, roughTo, dt, 70);
      m.clearcoat = approach(m.clearcoat, coatTo, dt, 70);
      m.clearcoatRoughness = approach(m.clearcoatRoughness, finish.coatRough, dt, 70);
      m.envMapIntensity = approach(m.envMapIntensity, envTo, dt, 70);
      if (Math.abs(m.roughness - roughTo) > 0.002 || Math.abs(m.clearcoat - coatTo) > 0.002
          || Math.abs(m.envMapIntensity - envTo) > 0.004) moving = true;
    }
    return moving;
  }

  let finishMoving = false;
  let print = -1;

  function printBounds() {
    model.holder.updateMatrixWorld(true);
    return bounds(model.holder, (node) => !node.visible || (within(node, model.dish) && state.dishMix < 0.5));
  }

  function setCut(progress) {
    if (!model || progress < 0 || progress >= 1) {
      cut.value = 1e3;
      plate.visible = false;
    } else {
      const box = printBounds();
      cut.value = box.min.y + progress * (box.max.y - box.min.y);
      plate.visible = true;
      plate.position.y = cut.value + 0.005;
      const r = Math.max(model.dishRadius * state.dishMix, model.footprint) * 0.5;
      plate.scale.set(r, r, 1);
    }
    dirty = true;
  }

  function loop(now) {
    raf = requestAnimationFrame(loop);
    if (!running || !size.w) return;
    const dt = Math.min(48, now - lastTime);
    lastTime = now;
    if (tween) stepTween(now);
    if (controls.update(dt / 1000)) dirty = true;
    // Spring the dish with a light overshoot, then settle exactly on the rest state.
    if (model) {
      const target = state.dish ? 1 : 0;
      const reshaping = state.dishMix !== target || Math.abs(state.scale - state.scaleTo) > 0.0004;
      if (Math.abs(state.dishMix - target) > 0.0005 || Math.abs(state.dishVelocity) > 0.0005) {
        const k = 170, c = 2 * Math.sqrt(k) * 0.78, s = dt / 1000;
        state.dishVelocity += (k * (target - state.dishMix) - c * state.dishVelocity) * s;
        state.dishMix += state.dishVelocity * s;
        if (reduceMotion.matches) state.dishMix = target;
        applyDish(false);
      } else if (state.dishMix !== target) {
        state.dishMix = target;
        applyDish(true);
      }
      if (Math.abs(state.scale - state.scaleTo) > 0.0004) {
        state.scale = approach(state.scale, state.scaleTo, dt, 90);
        model.holder.scale.setScalar(state.scale);
        dirty = true;
      }
      // The print cut sits at a share of the printable height. When the size or the base changes,
      // including while the print is paused, it moves with the new bounds at the same progress.
      if (reshaping && print >= 0) setCut(print);
      if (finishMoving) {
        finishMoving = applyFinish(false, dt);
        dirty = true;
      }
      if (reveal) {
        const t = Math.min(1, (now - reveal.start) / reveal.ms);
        setCut(t < 1 ? 1 - Math.pow(1 - t, 2.2) : -1);
        if (t === 1) reveal = null;
      }
      // A slow idle sway keeps the figure alive without stealing the user's chosen angle.
      const idle = !reduceMotion.matches && print < 0 && !tween && now - idleSince > 2600
        && Math.abs(state.yaw - state.yawTo) < 1e-3;
      const swayTo = idle ? 0.085 * Math.sin((now - idleSince - 2600) / 1900) : 0;
      const sway = approach(state.sway, swayTo, dt, idle ? 400 : 120);
      // Facing turns ride the same holder rotation as the sway, so the two never fight.
      const yaw = reduceMotion.matches ? state.yawTo : approach(state.yaw, state.yawTo, dt, 110);
      if (Math.abs(sway - state.sway) > 1e-5 || Math.abs(yaw - state.yaw) > 1e-5) {
        state.sway = sway;
        state.yaw = yaw;
        turnTo(yaw + sway);
      }
    }
    if (Math.abs(view.zoom - view.zoomTo) > 1e-4 || Math.abs(view.shift - view.shiftTo) > 0.05) {
      const ms = reduceMotion.matches ? 1 : 85;
      view.zoom = approach(view.zoom, view.zoomTo, dt, ms);
      view.shift = approach(view.shift, view.shiftTo, dt, ms);
      applyView();
    }
    lights.rotation.y = controls.getAzimuthalAngle();
    if (onFrame) dirty = onFrame(now) || dirty;
    if (!dirty) return;
    dirty = false;
    renderer.render(scene, camera);
  }

  const observer = new ResizeObserver(resize);
  observer.observe(host);
  resize();
  reset(false);
  raf = requestAnimationFrame(loop);

  const loader = new GLTFLoader();

  return {
    canvas,
    // Mounts the .glb at url, turned by `facing` quarter turns so its face looks at the viewer.
    async load(url, facing = 0) {
      const response = await fetch(url, { cache: 'no-store' });
      if (!response.ok) throw new Error('HTTP ' + response.status);
      const gltf = await loader.parseAsync(await response.arrayBuffer(), '');
      return mount(gltf, facing);
    },
    // Turns the figure to `facing` quarter turns about the vertical axis, the short way round.
    setFacing(facing) {
      if (!model || facing === model.facing) return;
      const quarters = ((facing - model.facing) % 4 + 4) % 4;
      state.yawTo += (quarters === 3 ? -1 : quarters) * Math.PI / 2;
      model.facing = facing;
      idleSince = performance.now();
      dirty = true;
    },
    reveal() {
      if (!model || reduceMotion.matches) return;
      scanColor.value.setHex(0xff7a2c);
      reveal = { start: performance.now(), ms: 1250 };
    },
    reset,
    setDish(on) {
      state.dish = !!on;
      idleSince = performance.now();
      if (!model) return;
      dirty = true;
    },
    setHeight(mm) {
      state.scaleTo = 1 + (mm - 90) * 0.0028;
      dirty = true;
    },
    setFinish(name) {
      finishName = name;
      finishMoving = !reduceMotion.matches;
      if (!finishMoving) applyFinish(true);
      dirty = true;
    },
    setFrame(top, bottom, snap = false) {
      frame = { top, bottom };
      fitView(snap || reduceMotion.matches);
    },
    setPrint(progress) {
      print = progress;
      reveal = null;
      scanColor.value.setHex(0xff6409);
      setCut(progress);
    },
    setRunning(on) {
      running = on;
      lastTime = performance.now();
      dirty = true;
    },
    setOnFrame(fn) { onFrame = fn; },
    // On-screen silhouette of the printable figure, sampled from its vertices, for the height ruler.
    measure() {
      if (!model) return null;
      const p = new Vector3();
      let left = Infinity, right = -Infinity, top = Infinity, bottom = -Infinity;
      model.holder.traverse((node) => {
        if (!node.isMesh || !node.visible) return;
        if (within(node, model.dish) && state.dishMix < 0.5) return;
        const position = node.geometry.attributes.position;
        const step = Math.max(1, Math.floor(position.count / 400));
        for (let i = 0; i < position.count; i += step) {
          p.fromBufferAttribute(position, i).applyMatrix4(node.matrixWorld).project(camera);
          const x = (p.x + 1) / 2 * size.w, y = (1 - p.y) / 2 * size.h;
          left = Math.min(left, x);
          right = Math.max(right, x);
          top = Math.min(top, y);
          bottom = Math.max(bottom, y);
        }
      });
      return Number.isFinite(top) ? { left, right, top, bottom } : null;
    },
    // Binary STL in millimetres, Z up, resting on the bed and centred on the origin. It is cut
    // from the rest pose of the chosen dish state (not a frame of the spring), with the same
    // lifts the stage shows, and refuses meshes beyond triangleLimit before allocating anything.
    exportStl({ height: mm, dish: withDish }, triangleLimit) {
      if (!model) throw new Error(t.modelNotLoaded);
      model.holder.updateMatrixWorld(true);
      const lift = new Matrix4().makeTranslation(0, withDish ? model.lift.with : model.lift.without, 0);
      const parts = [];
      let triangles = 0;
      const collect = (root, rest) => {
        const fromRoot = root.matrixWorld.clone().invert();
        root.traverse((node) => {
          if (!node.isMesh) return;
          const geometry = node.geometry;
          triangles += (geometry.index ? geometry.index.count : geometry.attributes.position.count) / 3;
          parts.push({ geometry, matrix: rest.clone().multiply(fromRoot).multiply(node.matrixWorld) });
        });
      };
      collect(model.figure, lift);
      if (withDish) collect(model.dish, new Matrix4());
      if (triangles > triangleLimit) {
        // Reported by code, the same failure as a file that outgrows the limit while it is saved.
        throw Object.assign(new Error('too_large'), { code: 'too_large' });
      }
      const box = new Box3(), p = new Vector3();
      for (const { geometry, matrix } of parts) {
        const position = geometry.attributes.position;
        for (let i = 0; i < position.count; i++) box.expandByPoint(p.fromBufferAttribute(position, i).applyMatrix4(matrix));
      }
      const height = box.max.y - box.min.y, centre = box.getCenter(new Vector3());
      const toBed = new Matrix4().makeScale(mm / height, mm / height, mm / height)
        .multiply(new Matrix4().makeRotationX(Math.PI / 2))
        .multiply(new Matrix4().makeTranslation(-centre.x, -box.min.y, -centre.z));
      const solid = new Group();
      for (const { geometry, matrix } of parts) {
        const copy = new Mesh(geometry);
        copy.matrixAutoUpdate = false;
        copy.matrix.multiplyMatrices(toBed, matrix);
        solid.add(copy);
      }
      solid.updateMatrixWorld(true);
      return new STLExporter().parse(solid, { binary: true });
    },
    dispose() {
      cancelAnimationFrame(raf);
      observer.disconnect();
      controls.dispose();
      if (model) unmount(model);
      renderer.dispose();
      canvas.remove();
    },
  };
}
