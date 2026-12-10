// Persistent Offline 3D Animated YAKUT Stage for Kumtaş Native Android APK (v12.5)
// Runs inside dedicated transparent overlay WebView using 100% local APK Three.js r164 + GLTFLoader + yakut_v10.glb.
// ZERO CDN dependency, ZERO page-navigation reload, ZERO web audio/mic — stays alive on EVERY page!

import * as THREE from './three.module.min.js';
import { GLTFLoader } from './GLTFLoader.js';

const pending = window.__kumtasNativeYakutPending || {};
let nativeState = (typeof pending.state === 'string' && pending.state) ? pending.state : 'listening';
let nativeAmp = (typeof pending.amp === 'number' && isFinite(pending.amp)) ? pending.amp : 0;
let renderActive = true;

window.__kumtasNativeYakut = function (state, amp) {
  if (state === 'hide') {
    renderActive = false;
    return;
  }
  if (state === 'show') {
    renderActive = true;
    return;
  }
  if (typeof state === 'string' && state.length > 0) {
    nativeState = state;
  }
  if (typeof amp === 'number' && isFinite(amp)) {
    nativeAmp = Math.max(0, Math.min(1, amp));
  } else if (nativeState !== 'speaking') {
    nativeAmp = 0;
  }
};

async function boot3D() {
  const stage = document.getElementById('yakut-stage');
  const canvas = document.getElementById('yakut-canvas');
  if (!stage || !canvas) return;

  canvas.addEventListener('webglcontextlost', (e) => {
    e.preventDefault();
  }, false);

  const renderer = new THREE.WebGLRenderer({
    canvas,
    alpha: true,
    antialias: true,
    premultipliedAlpha: true,
    powerPreference: 'high-performance'
  });
  renderer.setClearColor(0x000000, 0);
  renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 1.75));
  renderer.outputColorSpace = THREE.SRGBColorSpace;
  renderer.toneMapping = THREE.ACESFilmicToneMapping;
  renderer.toneMappingExposure = 1.3;

  const scene = new THREE.Scene();
  const camera = new THREE.PerspectiveCamera(36, 1, 0.1, 50);
  camera.position.set(0, 0, 3.3);
  camera.lookAt(0, 0, 0);

  scene.add(new THREE.HemisphereLight(0xe7f8ff, 0x273c57, 2.6));
  const keyLight = new THREE.DirectionalLight(0xffffff, 3.0);
  keyLight.position.set(-4, 5, 6);
  scene.add(keyLight);
  const fillLight = new THREE.DirectionalLight(0x46bbff, 1.6);
  fillLight.position.set(4, 4, -2);
  scene.add(fillLight);

  const resp = await fetch('./yakut_v10.glb', { priority: 'high' });
  if (!resp.ok) {
    throw new Error('yakut_v10.glb HTTP ' + resp.status);
  }
  const modelData = await resp.arrayBuffer();
  const gltf = await new GLTFLoader().parseAsync(modelData, './');
  const model = gltf.scene;

  const bbox = new THREE.Box3().setFromObject(model);
  const size = bbox.getSize(new THREE.Vector3());
  const center = bbox.getCenter(new THREE.Vector3());
  const normalScale = 1.76 / Math.max(size.y, 0.01);
  model.scale.setScalar(normalScale);
  model.position.set(-center.x * normalScale, -center.y * normalScale - 0.06, -center.z * normalScale);

  // Curved Kumtaş İnşaat chest emblem onto Spine02
  try {
    const chest = model.getObjectByName('Spine02') || model.getObjectByName('mixamorigSpine2');
    if (chest) {
      const artwork = document.createElement('canvas');
      artwork.width = 400;
      artwork.height = 350;
      const paint = artwork.getContext('2d', { willReadFrequently: true });
      if (paint) {
        const tex = new THREE.CanvasTexture(artwork);
        tex.colorSpace = THREE.SRGBColorSpace;
        tex.anisotropy = 4;
        const centerDepth = [0.0788, 0.0916, 0.0998, 0.1051, 0.1085, 0.1109, 0.1118, 0.1114, 0.1087];
        const sideDepth = [0.0696, 0.0850, 0.0930, 0.0991, 0.1028, 0.1036, 0.1024, 0.1001, 0.0958];
        const geo = new THREE.PlaneGeometry(0.105, 0.092, 12, centerDepth.length - 1);
        const verts = geo.attributes.position;
        for (let vi = 0; vi < verts.count; vi++) {
          const vx = verts.getX(vi);
          const vy = verts.getY(vi);
          const row = Math.floor(vi / 13);
          const edgeW = Math.pow(vx / 0.0525, 2);
          const depth = THREE.MathUtils.lerp(centerDepth[row], sideDepth[row], edgeW);
          verts.setXYZ(vi, vx, 0.648 + vy, depth + 0.0035);
        }
        const mat = new THREE.MeshBasicMaterial({ map: tex, alphaTest: 0.35, toneMapped: false });
        const logo = new THREE.Mesh(geo, mat);
        logo.frustumCulled = false;
        model.add(logo);
        chest.attach(logo);

        const emblem = new Path2D('M0 68 29 49V175H0ZM37 27 75 0V99L84 92V42L124 68 75 109V140L105 175H37ZM92 124 123 99V161Z');
        paint.fillStyle = '#0755a6';
        paint.save();
        paint.translate(144, 8);
        paint.scale(0.9, 0.9);
        paint.fill(emblem);
        paint.restore();
        paint.font = 'bold 78px Arial, sans-serif';
        paint.textAlign = 'center';
        paint.fillText('KUMTAŞ', 200, 246, 376);
        paint.fillText('İNŞAAT', 200, 326, 376);
        tex.needsUpdate = true;
      }
    }
  } catch (_) {}

  let face = null;
  const speakingArms = [];
  model.traverse((o) => {
    if (o.isSkinnedMesh) o.frustumCulled = false;
    if (o.morphTargetDictionary && !face && Object.keys(o.morphTargetDictionary).some((n) => /jawOpen|viseme|blink/i.test(n))) {
      face = o;
    }
    if (o.isBone && /^(?:L_Upperarm|R_Upperarm|(?:mixamorig:?)?(?:Left|Right)Arm)$/.test(o.name)) {
      speakingArms.push({
        bone: o,
        pose: o.quaternion.clone(),
        side: /^(?:L_|(?:mixamorig:?)?Left)/.test(o.name) ? 1 : -1
      });
    }
  });

  scene.add(model);
  const mixer = new THREE.AnimationMixer(model);
  const clips = {};
  gltf.animations.forEach((c) => { clips[c.name] = mixer.clipAction(c); });

  let current = null;
  function playClip(name, once, speed) {
    if (!clips[name]) return false;
    const next = clips[name];
    if (current === next && next.isRunning() && !once) return true;
    if (current && current !== next) current.fadeOut(0.18);
    next.reset()
      .setLoop(once ? THREE.LoopOnce : THREE.LoopRepeat, once ? 1 : Infinity)
      .setEffectiveTimeScale(speed || 1)
      .setEffectiveWeight(1)
      .fadeIn(0.22)
      .play();
    next.clampWhenFinished = !!once;
    current = next;
    return true;
  }

  mixer.addEventListener('finished', (ev) => {
    if (ev.action === current) {
      playClip('wait', false, 1);
    }
  });

  if (clips.bow) {
    playClip('bow', true, 1);
  } else {
    playClip('wait', false, 1);
  }

  const clock = new THREE.Clock();
  let lastW = 0;
  let lastH = 0;
  let blinkTime = 0;
  let blinkAt = 2.5;
  let blinkPhase = 0;
  let gestureTime = 0;
  let gestureLevel = 0;
  const gestureTurn = new THREE.Quaternion();
  const headBone = model.getObjectByName('Head');
  const headPose = new THREE.Quaternion();
  const headTilt = new THREE.Quaternion();
  const headAxis = new THREE.Vector3(1, 0, 0);

  function renderLoop() {
    requestAnimationFrame(renderLoop);
    if (!renderActive) return;

    const dt = Math.min(clock.getDelta(), 0.06);
    const cw = Math.max(Math.round(window.innerWidth || stage.clientWidth || 1), 1);
    const ch = Math.max(Math.round(window.innerHeight || stage.clientHeight || 1), 1);
    if (cw !== lastW || ch !== lastH) {
      lastW = cw;
      lastH = ch;
      renderer.setSize(cw, ch, false);
      camera.aspect = cw / ch;
      camera.updateProjectionMatrix();
    }

    mixer.update(dt);
    if (headBone) {
      headPose.copy(headBone.quaternion);
      const tilt = (current === clips.bow) ? 35 : 5;
      headBone.quaternion.multiply(headTilt.setFromAxisAngle(headAxis, THREE.MathUtils.degToRad(tilt)));
    }

    const isSpeaking = (nativeState === 'speaking');
    gestureTime += dt;
    gestureLevel = THREE.MathUtils.damp(gestureLevel, isSpeaking ? 1 : 0, 5, dt);

    for (let ai = 0; ai < speakingArms.length; ai++) {
      const item = speakingArms[ai];
      item.pose.copy(item.bone.quaternion);
      if (gestureLevel < 0.001 || !item.bone.parent) continue;
      const left = item.side === 1;
      const child = model.getObjectByName(left ? 'L_Forearm' : 'R_Forearm')
        || model.getObjectByName(left ? 'mixamorig:LeftForeArm' : 'mixamorig:RightForeArm')
        || model.getObjectByName(left ? 'LeftForeArm' : 'RightForeArm');
      if (!child) continue;
      const from = child.getWorldPosition(new THREE.Vector3()).sub(item.bone.getWorldPosition(new THREE.Vector3())).normalize();
      const mq = model.getWorldQuaternion(new THREE.Quaternion());
      const right = new THREE.Vector3(1, 0, 0).applyQuaternion(mq);
      const other = model.getObjectByName(left ? 'R_Upperarm' : 'L_Upperarm')
        || model.getObjectByName(left ? 'mixamorig:RightArm' : 'mixamorig:LeftArm');
      if (other && item.bone.getWorldPosition(new THREE.Vector3()).sub(other.getWorldPosition(new THREE.Vector3())).dot(right) < 0) {
        right.negate();
      }
      const down = new THREE.Vector3(0, -1, 0).applyQuaternion(mq);
      const target = right.multiplyScalar(0.82).addScaledVector(down, 0.57).normalize();
      const amount = gestureLevel * (0.85 + 0.15 * Math.sin(gestureTime * 1.8));
      const to = from.clone().lerp(target, amount).normalize();
      const parentInv = item.bone.parent.getWorldQuaternion(new THREE.Quaternion()).invert();
      from.applyQuaternion(parentInv);
      to.applyQuaternion(parentInv);
      item.bone.quaternion.premultiply(gestureTurn.setFromUnitVectors(from, to));
    }

    if (face) {
      blinkTime += dt;
      if (blinkTime >= blinkAt) {
        blinkTime = 0;
        blinkAt = 2.6 + Math.random() * 3.9;
        blinkPhase = 0.17;
      }
      const blink = blinkPhase > 0 ? Math.sin(Math.PI * (1 - Math.max(0, blinkPhase) / 0.17)) : 0;
      blinkPhase = Math.max(0, blinkPhase - dt);

      const amp = isSpeaking ? Math.max(0.22, Math.min(1.0, nativeAmp * 1.35)) : 0;
      const vowel = ['A', 'O', 'U', 'E', 'MBP'][Math.floor(gestureTime * 9) % 5];
      const entries = Object.entries(face.morphTargetDictionary);
      for (let fi = 0; fi < entries.length; fi++) {
        const mName = entries[fi][0];
        const mIdx = entries[fi][1];
        const isMouth = /jawOpen|viseme_/i.test(mName);
        const isBlink = /eyeBlink|blinkLeft|blinkRight|eyesClosed|blink/i.test(mName);
        if (!isMouth && !isBlink) continue;
        const inf = isBlink ? blink
          : /jawOpen/i.test(mName) ? Math.min(1, amp * 0.85)
          : mName.toUpperCase() === ('VISEME_' + vowel) ? Math.min(1, amp * 0.62) : 0;
        face.morphTargetInfluences[mIdx] = THREE.MathUtils.damp(face.morphTargetInfluences[mIdx], inf, 48, dt);
      }
    }

    renderer.render(scene, camera);

    if (headBone) headBone.quaternion.copy(headPose);
    for (let ri = 0; ri < speakingArms.length; ri++) {
      speakingArms[ri].bone.quaternion.copy(speakingArms[ri].pose);
    }
  }
  renderLoop();
}

boot3D().catch((err) => {
  console.error('Kumtas offline 3D Yakut error:', err);
});
