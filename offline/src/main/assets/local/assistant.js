(() => {
'use strict';
const clips = window.yakutRecordings;
const page = location.pathname.split('/').pop().replace('.html','') || 'index';
const names = {'ana sayfa':'index','anasayfa':'index','kurumsal':'kurumsal','kurumsa':'kurumsal','hakkımızda':'kurumsal','kentsel dönüşüm':'kentsel-donusum','hizmetlerimiz':'hizmetlerimiz','projelerimiz':'projelerimiz','bölgelerimiz':'bolgelerimiz','bölgeler':'bolgeler','iletişim':'iletisim','ücretsiz keşif al':'basvuru','ücretsiz keşif':'basvuru','başvuru':'basvuru','sık sorulan sorular':'sss'};
for(const name of ['Avcılar','Bağcılar','Bahçelievler','Bakırköy','Esenler','Güngören','Küçükçekmece','Yenibosna','Zeytinburnu']){
    names[name.toLocaleLowerCase('tr')]=fold(name)+'-kentsel-donusum';
}
function clean(text){return text.toLocaleLowerCase('tr').normalize('NFKC').replace(/[^\p{L}\p{N}]+/gu,' ').trim();}
function fold(text){return clean(text).normalize('NFD').replace(/[\u0300-\u036f]/g,'').replace(/ı/g,'i');}
const button = document.createElement('button');
button.style.cssText='position:fixed;z-index:220;bottom:12px;left:12px;padding:8px 14px;background:#095983;border:1px solid #4fb3e9;border-radius:20px;color:white;font:600 13px Arial';
document.body.append(button);
let micState='';
window.yakutStatus = state => {
    micState=state;button.textContent=state;
    if(state==='Dinliyor'||state==='Mikrofon izni ver'||state==='Mikrofonu yeniden aç') greetOnce();
};
yakutStatus('Mikrofonu aç');
button.onclick=()=>{
    if(micState==='Dinliyor'){window.YakutAndroid?.mute();}
    else window.YakutAndroid?.listen();
};
let audio=null, objectUrl=null, playback=0, paused=false, preparing=false, echoUntil=0, turn=0;
function animate(name){window.dispatchEvent(new CustomEvent('yakut-motion',{detail:name}));}
function clearAudio(){
    if(audio){audio.onended=null;audio.pause();audio=null;}
    if(objectUrl){URL.revokeObjectURL(objectUrl);objectUrl=null;}
}
async function speak(key){
    const filename=clips[key];
    if(!filename)return;
    const id=++playback;
    clearAudio();preparing=true;paused=false;
    try{
        const response=await fetch('audio/'+filename);
        if(!response.ok)throw Error('audio');
        const blob=await response.blob();
        if(id!==playback)return;
        objectUrl=URL.createObjectURL(new Blob([blob],{type:'audio/mpeg'}));
        audio=new Audio(objectUrl);
        audio.onended=()=>{if(id!==playback)return;clearAudio();paused=false;echoUntil=performance.now()+500;animate('idle');};
        preparing=false;
        if(!paused){await audio.play();animate(key==='welcome'?'greeting':'speaking');}
    }catch(e){if(id===playback){clearAudio();preparing=false;paused=false;animate('idle');}}
}
function pause(){
    ++turn;
    if(audio || preparing){paused=true;if(audio)audio.pause();}
    animate('pause');
}
window.yakutPause=pause;
function resume(){
    if(!paused)return;
    paused=false;
    if(audio){audio.play().then(()=>animate('speaking')).catch(()=>{paused=true;});}
}
function navigate(dest){
    if(dest===page){speak(clips['nav-'+dest]?'nav-'+dest:dest);return;}
    sessionStorage.setItem('yakutNav',dest);location.assign(dest+'.html');
}
function destination(t){
    if(/^(?:başvuru yapmak|ücretsiz keşif almak) istiyorum$/.test(t))return 'basvuru';
    let n=t.replace(/^(?:lütfen |beni )/,'').replace(/ (?:açar mısın|aç|git|geç|göster|götür)$/,'').replace(/ sayfa(?:sını|sına|sı)?$/,'').trim();
    if(names[n])return names[n];
    const alias=Object.keys(names).find(k=>fold(k)===fold(n));
    return alias ? names[alias] : null;
}
async function loadIntentModel(){
    const [vocab,weights,intents]=await Promise.all([fetch('vocab.json').then(r=>r.json()),fetch('vectors.bin').then(r=>r.arrayBuffer()),fetch('intent.json').then(r=>r.json())]);
    const rows=new Int8Array(weights),table=new Map(vocab.map(([word,score,scale],i)=>[word,{i,score,scale}]));
    const maxLen=Math.max(...vocab.map(v=>v[0].length));
    function encode(text){
        const vec=new Float32Array(256);
        for(const word of clean(text).split(' ')){
            const part='▁'+word;
            const scores=Array(part.length+1).fill(-Infinity),back=[];
            scores[0]=0;
            for(let start=0;start<part.length;start++){
                if(!Number.isFinite(scores[start]))continue;
                for(let end=start+1;end<=Math.min(start+maxLen,part.length);end++){
                    const token=table.get(part.slice(start,end));
                    if(!token)continue;
                    const value=scores[start]+token.score;
                    if(value>scores[end]){scores[end]=value;back[end]=[start,token];}
                }
            }
            let pos=part.length;
            while(pos && back[pos]){
                const [start,token]=back[pos];
                for(let j=0;j<256;j++)vec[j]+=rows[token.i*256+j]*token.scale;
                pos=start;
            }
        }
        const norm=Math.hypot(...vec)||1;
        return vec.map(v=>v/norm);
    }
    const examples=Object.entries(intents).flatMap(([key,phrases])=>phrases.map(p=>[key,encode(p)]));
    return text=>{
        const vector=encode(text),scores={};
        for(const [key,row] of examples){
            let score=0;for(let i=0;i<256;i++)score+=row[i]*vector[i];
            scores[key]=Math.max(score,scores[key]||0);
        }
        const best=Object.entries(scores).sort((a,b)=>b[1]-a[1]);
        return best[0][1]>=0.60 && best[0][1]-best[1][1]>0.055 ? best[0][0] : null;
    };
}
const model=loadIntentModel().catch(()=>null);
function directAnswer(t){
    if(/^(?:bu |bulunduğumuz )?sayfa(yı|yı bana)? (hakkında bilgi ver|hakkında bilgi verir misin|anlat|özetle)$/.test(t)||t==='sayfa hakkında bilgi'||t==='bu sayfada ne var')return page;
    if(/^(neredeyiz|hangi sayfadayız|hangi sayfadayım)$/.test(t))return clips['nav-'+page]?'nav-'+page:page;
    if(/(?:kaç yılında|hangi yıl|ne zaman).*kurul|kuruluş (?:yılı|tarihi)/.test(t))return 'kurulus';
    if(/^(teşekkür.*|sağ ol|sağol)$/.test(t))return 'tesekkur';
    if(/^(merhaba|selam|günaydın|iyi akşamlar)$/.test(t))return 'selam';
    if(t==='nasılsın')return 'nasilsin';
    if(/\bmail\b|e posta|eposta/.test(t))return 'e-posta';
    if(/whats?app|vatsap|cep telefon/.test(t))return 'whatsapp';
    if(/\badres(?:iniz|i|imiz)?\b|ofisiniz nerede/.test(t))return 'adres';
    if(/telefon|sabit hat/.test(t))return 'ofis';
    return null;
}
window.yakutHear=async raw=>{
    const t=clean(raw).replace(/^yakut (?=.)/,'').replace(/ lütfen$/,'');
    if(/^(sus+|dur+)$/.test(t)){pause();return;}
    if(t==='devam et'){resume();return;}
    if(t==='konuş'||t==='yakut'){++turn;speak('dinliyorum');return;}
    if(preparing || (audio&&!paused) || performance.now()<echoUntil)return;
    const id=++turn,dest=destination(t);
    if(dest){navigate(dest);return;}
    const known=directAnswer(t);
    if(known){speak(known);return;}
    const infer=await model;
    if(id===turn)speak(infer?.(t)||'dis-arama-hatasi');
};
const pending=sessionStorage.getItem('yakutNav');
sessionStorage.removeItem('yakutNav');
if(pending===page)speak(clips['nav-'+page]?'nav-'+page:page);
else if(!window.YakutAndroid) greetOnce();
function greetOnce(){
    if(!sessionStorage.getItem('yakutWelcomed') && !sessionStorage.getItem('yakutNav')){
        sessionStorage.setItem('yakutWelcomed','1');speak('welcome');
    }
}
})();
