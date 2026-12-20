// Visual-only Offline 3D Animated YAKUT Stage for Kumtaş Native Android APK (v12.6)
// Loads 100% local APK Three.js r164 + GLTFLoader + yakut_v10.glb directly inside the proven main WebView.
// ZERO CDN stall, ZERO web microphone/audio — appears instantaneously on EVERY page with real-time lip-sync!

(function () {
  if (window.__kumtasNativeYakutBooted) return;
  window.__kumtasNativeYakutBooted = true;

  var pending = window.__kumtasNativeYakutPending || {};
  var nativeState = (typeof pending.state === 'string' && pending.state) ? pending.state : 'listening';
  var nativeAmp = (typeof pending.amp === 'number' && isFinite(pending.amp)) ? pending.amp : 0;
  var stageVisible = pending.visible !== false;
  var stage = null;

  window.__kumtasNativeYakut = function (state, amp) {
    if (state === 'hide') {
      stageVisible = false;
      if (stage) stage.style.display = 'none';
      return;
    }
    if (state === 'show') {
      stageVisible = true;
      if (stage) stage.style.display = 'block';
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

  function ensureStyleAndStage() {
    if (!document.getElementById('kumtas-native-yakut-3d-css')) {
      var st = document.createElement('style');
      st.id = 'kumtas-native-yakut-3d-css';
      st.textContent =
        '#kumtas-native-yakut-3d{' +
        'position:fixed!important;left:auto!important;right:-10px!important;bottom:0!important;' +
        'width:clamp(185px,49vw,250px)!important;height:clamp(285px,43dvh,385px)!important;' +
        'z-index:99990!important;pointer-events:none!important;will-change:transform;' +
        'opacity:1!important;visibility:visible!important;' +
        'filter:drop-shadow(0 8px 14px rgba(0,28,50,0.44));' +
        '}' +
        '#kumtas-native-yakut-3d canvas{display:block!important;width:100%!important;height:100%!important;background:transparent!important;}';
      (document.head || document.documentElement).appendChild(st);
    }
    stage = document.getElementById('kumtas-native-yakut-3d');
    if (!stage) {
      stage = document.createElement('div');
      stage.id = 'kumtas-native-yakut-3d';
      stage.setAttribute('aria-label', 'Hareketli 3D YAKUT asistanı');
      stage.appendChild(document.createElement('canvas'));
      document.body.appendChild(stage);
    }
    stage.style.display = stageVisible ? 'block' : 'none';
  }

  async function loadThreeModules() {
    try {
      return await Promise.all([
        import('/__kumtas_apk_assets/three.module.min.js'),
        import('/__kumtas_apk_assets/GLTFLoader.js')
      ]);
    } catch (localErr) {
      console.warn('Local offline Three.js import fallback:', localErr);
      try {
        return await Promise.all([
          import('https://esm.sh/three@0.164.1'),
          import('https://esm.sh/three@0.164.1/examples/jsm/loaders/GLTFLoader.js')
        ]);
      } catch (_) {
        return await Promise.all([
          import('https://cdn.jsdelivr.net/npm/three@0.164.1/+esm'),
          import('https://cdn.jsdelivr.net/npm/three@0.164.1/examples/jsm/loaders/GLTFLoader.js/+esm')
        ]);
      }
    }
  }

  async function fetchModelBuffer() {
    var urls = ['/__kumtas_apk_assets/yakut_v10.glb?v=1211', '/yakut_v10.glb'];
    for (var i = 0; i < urls.length; i++) {
      try {
        var r = await fetch(urls[i], { priority: 'high', cache: 'no-store' });
        if (r.ok) return await r.arrayBuffer();
      } catch (_) {}
    }
    throw new Error('yakut_v10.glb load failed');
  }

  async function boot3D(attempt) {
    if (!document.body) {
      setTimeout(function () { boot3D(attempt); }, 60);
      return;
    }
    try {
      ensureStyleAndStage();
      var results = await Promise.all([loadThreeModules(), fetchModelBuffer()]);
      var THREE = results[0][0];
      var GLTFLoader = results[0][1].GLTFLoader;
      var modelData = results[1];

      if (!stage || !stage.isConnected) return;
      var canvas = stage.querySelector('canvas');
      var renderer = new THREE.WebGLRenderer({ canvas: canvas, alpha: true, antialias: true });
      renderer.setClearColor(0x000000, 0);
      renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 1.5));
      renderer.outputColorSpace = THREE.SRGBColorSpace;
      renderer.toneMapping = THREE.ACESFilmicToneMapping;
      renderer.toneMappingExposure = 1.3;

      var disposed = false;
      function cleanupWebGl() {
        if (disposed) return;
        disposed = true;
        try {
          renderer.dispose();
          renderer.forceContextLoss();
        } catch (_) {}
      }
      window.__kumtasCleanup3d = cleanupWebGl;
      window.addEventListener('pagehide', cleanupWebGl, { once: true });
      window.addEventListener('beforeunload', cleanupWebGl, { once: true });

      canvas.addEventListener('webglcontextlost', function (ev) {
        ev.preventDefault();
      }, false);

      var scene = new THREE.Scene();
      var camera = new THREE.PerspectiveCamera(36, 1, 0.1, 50);
      camera.position.set(0, 0, 3.3);
      camera.lookAt(0, 0, 0);

      scene.add(new THREE.HemisphereLight(0xe7f8ff, 0x273c57, 2.6));
      var keyLight = new THREE.DirectionalLight(0xffffff, 3.0);
      keyLight.position.set(-4, 5, 6);
      scene.add(keyLight);
      var fillLight = new THREE.DirectionalLight(0x46bbff, 1.6);
      fillLight.position.set(4, 4, -2);
      scene.add(fillLight);

      var gltf = await new GLTFLoader().parseAsync(modelData, location.origin + '/');
      var model = gltf.scene;
      var bbox = new THREE.Box3().setFromObject(model);
      var size = bbox.getSize(new THREE.Vector3());
      var center = bbox.getCenter(new THREE.Vector3());
      var normalScale = 1.74 / Math.max(size.y, 0.01);
      model.scale.setScalar(normalScale);
      model.position.set(-center.x * normalScale, -center.y * normalScale - 0.05, -center.z * normalScale);

      // Curved Kumtaş İnşaat chest emblem onto Spine02
      try {
        var chest = model.getObjectByName('Spine02') || model.getObjectByName('mixamorigSpine2');
        if (chest) {
          var artwork = document.createElement('canvas');
          artwork.width = 400;
          artwork.height = 350;
          var paint = artwork.getContext('2d', { willReadFrequently: true });
          if (paint) {
            var tex = new THREE.CanvasTexture(artwork);
            tex.colorSpace = THREE.SRGBColorSpace;
            tex.anisotropy = 4;
            var centerDepth = [0.0788, 0.0916, 0.0998, 0.1051, 0.1085, 0.1109, 0.1118, 0.1114, 0.1087];
            var sideDepth = [0.0696, 0.0850, 0.0930, 0.0991, 0.1028, 0.1036, 0.1024, 0.1001, 0.0958];
            var geo = new THREE.PlaneGeometry(0.105, 0.092, 12, centerDepth.length - 1);
            var verts = geo.attributes.position;
            for (var vi = 0; vi < verts.count; vi++) {
              var vx = verts.getX(vi);
              var vy = verts.getY(vi);
              var row = Math.floor(vi / 13);
              var edgeW = Math.pow(vx / 0.0525, 2);
              var depth = THREE.MathUtils.lerp(centerDepth[row], sideDepth[row], edgeW);
              verts.setXYZ(vi, vx, 0.648 + vy, depth + 0.0035);
            }
            var mat = new THREE.MeshBasicMaterial({ map: tex, alphaTest: 0.35, toneMapped: false });
            var logo = new THREE.Mesh(geo, mat);
            logo.frustumCulled = false;
            model.add(logo);
            chest.attach(logo);

            var emblem = new Path2D('M0 68 29 49V175H0ZM37 27 75 0V99L84 92V42L124 68 75 109V140L105 175H37ZM92 124 123 99V161Z');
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

      var face = null;
      var speakingArms = [];
      model.traverse(function (o) {
        if (o.isSkinnedMesh) o.frustumCulled = false;
        if (o.morphTargetDictionary && !face && Object.keys(o.morphTargetDictionary).some(function (n) {
          return /jawOpen|viseme|blink/i.test(n);
        })) {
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
      var mixer = new THREE.AnimationMixer(model);
      var clips = {};
      gltf.animations.forEach(function (c) { clips[c.name] = mixer.clipAction(c); });

      var current = null;
      function playClip(name, once, speed) {
        if (!clips[name]) return false;
        var next = clips[name];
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

      mixer.addEventListener('finished', function (ev) {
        if (ev.action === current) {
          playClip('wait', false, 1);
        }
      });

      if (!sessionStorage.getItem('kumtasNative3dGreeted') && clips.bow) {
        try { sessionStorage.setItem('kumtasNative3dGreeted', '1'); } catch (_) {}
        playClip('bow', true, 1);
      } else {
        playClip('wait', false, 1);
      }

      var clock = new THREE.Clock();
      var lastW = 0, lastH = 0;
      var blinkTime = 0, blinkAt = 2.5, blinkPhase = 0;
      var gestureTime = 0, gestureLevel = 0;
      var gestureTurn = new THREE.Quaternion();
      var headBone = model.getObjectByName('Head');
      var headPose = new THREE.Quaternion();
      var headTilt = new THREE.Quaternion();
      var headAxis = new THREE.Vector3(1, 0, 0);

      function renderLoop() {
        if (!stage || !stage.isConnected) return;
        requestAnimationFrame(renderLoop);
        if (!stageVisible) return;

        var dt = Math.min(clock.getDelta(), 0.06);
        var rect = stage.getBoundingClientRect();
        var cw = Math.max(Math.round(rect.width), 1);
        var ch = Math.max(Math.round(rect.height), 1);
        if (cw !== lastW || ch !== lastH) {
          lastW = cw; lastH = ch;
          renderer.setSize(cw, ch, false);
          camera.aspect = cw / ch;
          camera.updateProjectionMatrix();
        }

        mixer.update(dt);
        if (headBone) {
          headPose.copy(headBone.quaternion);
          var tilt = (current === clips.bow) ? 35 : 5;
          headBone.quaternion.multiply(headTilt.setFromAxisAngle(headAxis, THREE.MathUtils.degToRad(tilt)));
        }

        var isSpeaking = (nativeState === 'speaking');
        gestureTime += dt;
        gestureLevel = THREE.MathUtils.damp(gestureLevel, isSpeaking ? 1 : 0, 5, dt);

        for (var ai = 0; ai < speakingArms.length; ai++) {
          var item = speakingArms[ai];
          item.pose.copy(item.bone.quaternion);
          if (gestureLevel < 0.001 || !item.bone.parent) continue;
          var left = item.side === 1;
          var child = model.getObjectByName(left ? 'L_Forearm' : 'R_Forearm')
            || model.getObjectByName(left ? 'mixamorig:LeftForeArm' : 'mixamorig:RightForeArm')
            || model.getObjectByName(left ? 'LeftForeArm' : 'RightForeArm');
          if (!child) continue;
          var from = child.getWorldPosition(new THREE.Vector3()).sub(item.bone.getWorldPosition(new THREE.Vector3())).normalize();
          var mq = model.getWorldQuaternion(new THREE.Quaternion());
          var right = new THREE.Vector3(1, 0, 0).applyQuaternion(mq);
          var other = model.getObjectByName(left ? 'R_Upperarm' : 'L_Upperarm')
            || model.getObjectByName(left ? 'mixamorig:RightArm' : 'mixamorig:LeftArm');
          if (other && item.bone.getWorldPosition(new THREE.Vector3()).sub(other.getWorldPosition(new THREE.Vector3())).dot(right) < 0) {
            right.negate();
          }
          var down = new THREE.Vector3(0, -1, 0).applyQuaternion(mq);
          var target = right.multiplyScalar(0.82).addScaledVector(down, 0.57).normalize();
          var amount = gestureLevel * (0.85 + 0.15 * Math.sin(gestureTime * 1.8));
          var to = from.clone().lerp(target, amount).normalize();
          var parentInv = item.bone.parent.getWorldQuaternion(new THREE.Quaternion()).invert();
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
          var blink = blinkPhase > 0 ? Math.sin(Math.PI * (1 - Math.max(0, blinkPhase) / 0.17)) : 0;
          blinkPhase = Math.max(0, blinkPhase - dt);

          var amp = isSpeaking ? Math.max(0.22, Math.min(1.0, nativeAmp * 1.35)) : 0;
          var vowel = ['A', 'O', 'U', 'E', 'MBP'][Math.floor(gestureTime * 9) % 5];
          var entries = Object.entries(face.morphTargetDictionary);
          for (var fi = 0; fi < entries.length; fi++) {
            var mName = entries[fi][0];
            var mIdx = entries[fi][1];
            var isMouth = /jawOpen|viseme_/i.test(mName);
            var isBlink = /eyeBlink|blinkLeft|blinkRight|eyesClosed|blink/i.test(mName);
            if (!isMouth && !isBlink) continue;
            var inf = isBlink ? blink
              : /jawOpen/i.test(mName) ? Math.min(1, amp * 0.85)
              : mName.toUpperCase() === ('VISEME_' + vowel) ? Math.min(1, amp * 0.62) : 0;
            face.morphTargetInfluences[mIdx] = THREE.MathUtils.damp(face.morphTargetInfluences[mIdx], inf, 48, dt);
          }
        }

        renderer.render(scene, camera);

        if (headBone) headBone.quaternion.copy(headPose);
        for (var ri = 0; ri < speakingArms.length; ri++) {
          speakingArms[ri].bone.quaternion.copy(speakingArms[ri].pose);
        }
      }
      renderLoop();
    } catch (err) {
      console.error('Kumtas 3D Yakut boot error (attempt ' + attempt + '):', err);
      if (attempt < 4) {
        setTimeout(function () { boot3D(attempt + 1); }, 450);
      }
    }
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', function () { boot3D(1); }, { once: true });
  } else {
    boot3D(1);
  }
})();
