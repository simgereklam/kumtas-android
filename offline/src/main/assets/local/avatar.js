import * as THREE from './three/three.js';
import {GLTFLoader} from './three/GLTFLoader.js';
const canvas=document.createElement('canvas');
canvas.setAttribute('aria-label','Yakut');
canvas.style.cssText='position:fixed;z-index:115;pointer-events:none;bottom:35px;left:0;width:min(52vw,290px);height:min(54vh,420px);transition:transform 1.4s ease';
document.body.append(canvas);
let mode='idle',mixer,actions={},action,face,hasGreeted=false,walking=false,walkTimer;
function play(name){
    const next=actions[name];
    if(!next||next===action)return;
    next.reset().play();if(action)action.crossFadeTo(next,.16,false);action=next;
}
window.addEventListener('yakut-motion',e=>{
    mode=e.detail;
    if(mode==='greeting')hasGreeted=true;
    if(mode==='idle'&&hasGreeted){
        hasGreeted=false;walking=true;play('walk');
        canvas.style.transform='translateX(calc(100vw - 100%))';
        walkTimer=setTimeout(()=>{walking=false;play('wait');},1400);
    }else if(mode==='pause'){
        clearTimeout(walkTimer);walking=false;
        const current=getComputedStyle(canvas).transform;
        canvas.style.transition='none';canvas.style.transform=current;
        play('wait');
    }else if(!walking)play(mode==='greeting'?'greet_01':'wait');
});
try{
    const renderer=new THREE.WebGLRenderer({canvas,alpha:true,antialias:true});
    renderer.setPixelRatio(Math.min(devicePixelRatio,1.6));
    renderer.toneMapping=THREE.ACESFilmicToneMapping;renderer.toneMappingExposure=1.3;
    const scene=new THREE.Scene(),camera=new THREE.PerspectiveCamera(36,1,.1,50);
    camera.position.z=3.1;
    scene.add(new THREE.HemisphereLight(0xe7f8ff,0x273c57,2.6));
    const light=new THREE.DirectionalLight(0xffffff,3);light.position.set(-4,5,6);scene.add(light);
    new GLTFLoader().load('yakut_v10.glb',gltf=>{
        const obj=gltf.scene,box=new THREE.Box3().setFromObject(obj);
        const scale=1.75/box.getSize(new THREE.Vector3()).y;
        obj.scale.setScalar(scale);obj.position.copy(box.getCenter(new THREE.Vector3())).multiplyScalar(-scale);
        obj.traverse(o=>{if(o.isSkinnedMesh)o.frustumCulled=false;if(o.morphTargetDictionary&&'jawOpen' in o.morphTargetDictionary)face=o;});
        scene.add(obj);mixer=new THREE.AnimationMixer(obj);
        for(const clip of gltf.animations)actions[clip.name]=mixer.clipAction(clip);
        play(walking?'walk':mode==='greeting'?'greet_01':'wait');
        let last=performance.now(),w=0,h=0;
        function frame(now){
            requestAnimationFrame(frame);if(document.hidden)return;
            const width=canvas.clientWidth,height=canvas.clientHeight;
            if(width!==w||height!==h){w=width;h=height;renderer.setSize(w,h,false);camera.aspect=w/h;camera.updateProjectionMatrix();}
            mixer.update(Math.min(.08,(now-last)/1000));last=now;
            if(face){face.morphTargetInfluences[face.morphTargetDictionary.jawOpen]=/speaking|greeting/.test(mode)?.08+.06*Math.sin(now*.018):0;}
            renderer.render(scene,camera);
        }
        requestAnimationFrame(frame);
    },undefined,()=>canvas.remove());
}catch(e){canvas.remove();}
