package tr.com.kumtas.yakut;
import android.Manifest;
import android.app.Activity;
import android.os.Bundle;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.webkit.*;
import android.speech.*;
import android.widget.*;
import android.view.*;
import androidx.webkit.*;
import org.json.*;
import java.util.Collections;
import java.util.ArrayList;

public class MainActivity extends Activity {
 private static final String HOST="xn--kentseldnm-lcb7ea99k.com.tr", BASE="https://"+HOST;
 private WebView web; private SpeechRecognizer speech; private PermissionRequest pending;
 private JavaScriptReplyProxy reply; private int active=-1, waiting=-1; private boolean permissionInFlight=false; private final android.os.Handler handler=new android.os.Handler(android.os.Looper.getMainLooper()); private int generation=0; private int requested=-1;
 private boolean trusted(Uri u){return "https".equals(u.getScheme())&&(HOST.equals(u.getHost())||("www."+HOST).equals(u.getHost()));}
 private void send(int id,String type,String value){try{if(reply!=null)reply.postMessage(new JSONObject().put("id",id).put("type",type).put("text",value).toString());}catch(Exception ignored){}}
 private volatile android.media.AudioRecord recorder;
 private volatile int captureEpoch=0;
 private void stop(){generation++;active=-1;captureEpoch++;android.media.AudioRecord rec=recorder;recorder=null;if(rec!=null){try{rec.stop();}catch(Exception ignored){}}}
 private void start(int id){
  if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){waiting=id;permissionInFlight=true;requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},101);return;}
  stop();active=id;final int epoch=captureEpoch;
  new Thread(()->{
   android.media.AudioRecord rec=null;android.media.audiofx.AcousticEchoCanceler aec=null;
   try{
    int size=Math.max(4096,android.media.AudioRecord.getMinBufferSize(16000,16,2)*2);
    rec=new android.media.AudioRecord(android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION,16000,16,2,size);
    if(rec.getState()!=android.media.AudioRecord.STATE_INITIALIZED)throw new IllegalStateException("AudioRecord");
    if(epoch!=captureEpoch)return;
    recorder=rec;
    if(android.media.audiofx.AcousticEchoCanceler.isAvailable()){aec=android.media.audiofx.AcousticEchoCanceler.create(rec.getAudioSessionId());if(aec!=null)aec.setEnabled(true);}
    rec.startRecording();handler.post(()->{if(epoch==captureEpoch)send(id,"start","");});
    short[] block=new short[320];java.io.ByteArrayOutputStream pcm=new java.io.ByteArrayOutputStream();int quiet=0,voiced=0;
    java.util.concurrent.atomic.AtomicBoolean busy=new java.util.concurrent.atomic.AtomicBoolean(false);
    while(epoch==captureEpoch){
     int n=rec.read(block,0,block.length);if(n<=0)break;
     double energy=0;for(int k=0;k<n;k++)energy+=(double)block[k]*block[k];boolean voice=Math.sqrt(energy/n)>180;
     if(pcm.size()==0&&!voice)continue;
     for(int k=0;k<n;k++){pcm.write(block[k]&255);pcm.write((block[k]>>8)&255);}
     quiet=voice?0:quiet+n;if(voice)voiced+=n;
     if(quiet<4800&&pcm.size()<108000)continue;
     byte[] data=pcm.toByteArray();pcm.reset();boolean valid=voiced>=1600;quiet=voiced=0;
     if(!valid||!busy.compareAndSet(false,true))continue;
     new Thread(()->{try{
      java.nio.ByteBuffer wav=java.nio.ByteBuffer.allocate(44+data.length).order(java.nio.ByteOrder.LITTLE_ENDIAN);
      wav.put("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(36+data.length).put("WAVEfmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(16).putShort((short)1).putShort((short)1).putInt(16000).putInt(32000).putShort((short)2).putShort((short)16).put("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(data.length).put(data);
      java.net.HttpURLConnection conn=(java.net.HttpURLConnection)new java.net.URL("https://kumtas-yakut-chat.simgereklam.workers.dev/stop-stt").openConnection();
      try{conn.setRequestMethod("POST");conn.setConnectTimeout(5000);conn.setReadTimeout(8000);conn.setDoOutput(true);conn.setRequestProperty("Origin",BASE);conn.setRequestProperty("Content-Type","application/json");
      byte[] body=new JSONObject().put("audio",android.util.Base64.encodeToString(wav.array(),android.util.Base64.NO_WRAP)).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
      try(java.io.OutputStream out=conn.getOutputStream()){out.write(body);}
      int status=conn.getResponseCode();android.util.Log.i("YakutMic","Whisper HTTP "+status);
      if(status!=200)handler.post(()->{if(epoch==captureEpoch)Toast.makeText(this,"Ses tanıma sunucusu: HTTP "+status,Toast.LENGTH_SHORT).show();});
      if(status==200){java.io.ByteArrayOutputStream response=new java.io.ByteArrayOutputStream();try(java.io.InputStream in=conn.getInputStream()){byte[] b=new byte[4096];int len;while((len=in.read(b))!=-1)response.write(b,0,len);}
      String t=new JSONObject(response.toString("UTF-8")).optString("text").trim();if(!t.isEmpty())handler.post(()->{if(epoch==captureEpoch&&requested==id){send(id,"speechstart","");send(id,"final",t);send(id,"speechend","");}});}
      }finally{conn.disconnect();}
     }catch(Exception e){android.util.Log.e("YakutMic","STT",e);handler.post(()->{if(epoch==captureEpoch)Toast.makeText(this,"Ses tanıma bağlantısı başarısız",Toast.LENGTH_SHORT).show();});}finally{busy.set(false);}},"Yakut-STT").start();
    }
   }catch(Exception e){android.util.Log.e("YakutMic","Capture",e);handler.post(()->{if(epoch==captureEpoch){send(id,"error","audio-capture");send(id,"end","");}});}
   finally{if(aec!=null)aec.release();if(rec!=null){try{rec.stop();}catch(Exception ignored){}rec.release();}if(recorder==rec)recorder=null;}
  },"Yakut-AudioRecord").start();
 }
 private void restart(int id,long delay){int ticket=generation;handler.postDelayed(()->{if(requested==id&&generation==ticket)start(id);},delay);}
 private static final String BRIDGE="(()=>{window.KumtasNativeBridge={};let seq=Math.floor(Math.random()*1000000000),current;class R{start(){this.id=++seq;this.results=[];current=this;NativeSpeech.postMessage(JSON.stringify({id:this.id,action:'start'}))}abort(){NativeSpeech.postMessage(JSON.stringify({id:this.id,action:'stop'}));let r=this;setTimeout(()=>r.onend?.(),0)}stop(){this.abort()}}NativeSpeech.onmessage=e=>{let m=JSON.parse(e.data),r=current;if(!r||r.id!==m.id)return;if(m.type==='partial'||m.type==='final'){let a=[{transcript:m.text,confidence:0.9}];a.isFinal=m.type==='final';let i=r.results.length;if(i&&!r.results[i-1].isFinal)i--;r.results[i]=a;r.onresult?.({resultIndex:i,results:r.results.slice()})}else if(m.type==='error')r.onerror?.({error:m.text});else if(m.type==='start'){if(!r.started){r.started=true;r.onstart?.()}}else r['on'+m.type]?.()};window.SpeechRecognition=window.webkitSpeechRecognition=R;})();";
 private void style(){web.evaluateJavascript("(()=>{if(document.getElementById('apk-style'))return;let s=document.createElement('style');s.id='apk-style';s.textContent='.footer,.float-wa{display:none!important}.header .menu{position:relative!important;z-index:10000!important;pointer-events:auto!important}.header .menu a{pointer-events:auto!important}.header-preview-videos{pointer-events:none!important}';document.head.append(s);})()",null);}
 private void page(String p){requested=-1;stop();web.loadUrl(BASE+"/"+p+"?yakutapk=1");}
 @Override public void onCreate(Bundle b){super.onCreate(b);getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
 LinearLayout root=new LinearLayout(this);root.setOrientation(1);root.setBackgroundColor(0xfff5f8fc);
 TextView title=new TextView(this);title.setText("KUMTAŞ İNŞAAT  |  YAKUT");title.setTextColor(0xff16477e);title.setTextSize(21);title.setGravity(Gravity.CENTER);title.setPadding(8,22,8,16);/* Original site header and typography are retained. */
 web=new WebView(this);root.addView(web,new LinearLayout.LayoutParams(-1,0,1));web.getSettings().setCacheMode(WebSettings.LOAD_NO_CACHE);web.getSettings().setJavaScriptEnabled(true);web.getSettings().setDomStorageEnabled(true);web.getSettings().setMediaPlaybackRequiresUserGesture(false);
 if(WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)&&WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)){
 WebViewCompat.addWebMessageListener(web,"NativeSpeech",new java.util.HashSet<>(java.util.Arrays.asList(BASE,"https://www."+HOST)),(v,m,o,main,r)->{if(!main||!trusted(o))return;try{JSONObject j=new JSONObject(m.getData());reply=r;int id=j.getInt("id");String action=j.getString("action");runOnUiThread(()->{if("start".equals(action)){requested=id;stop();restart(id,250);}else if(requested==id){requested=-1;stop();}});}catch(Exception ignored){}});
 WebViewCompat.addDocumentStartJavaScript(web,BRIDGE,new java.util.HashSet<>(java.util.Arrays.asList(BASE,"https://www."+HOST)));}
 web.setWebViewClient(new WebViewClient(){public boolean shouldOverrideUrlLoading(WebView v,WebResourceRequest r){if(trusted(r.getUrl())){if(r.isForMainFrame()){requested=-1;stop();}return false;}try{startActivity(new Intent(Intent.ACTION_VIEW,r.getUrl()));}catch(Exception ignored){}return true;}public WebResourceResponse shouldInterceptRequest(WebView v,WebResourceRequest req){
 Uri u=req.getUrl();if(!trusted(u)||!"/yakut-v9.js".equals(u.getPath()))return null;
 try{java.net.HttpURLConnection c=(java.net.HttpURLConnection)new java.net.URL(u.toString()).openConnection();c.setConnectTimeout(8000);c.setReadTimeout(8000);c.setUseCaches(false);
 String js;try(java.io.InputStream in=c.getInputStream()){java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream();byte[] b=new byte[8192];int n;while((n=in.read(b))!=-1)out.write(b,0,n);js=out.toString("UTF-8");}finally{c.disconnect();}
 js=js.replace("if(persistentMobileTest){if(ready&&listenEnabled&&!hidden&&!document.hidden)startPersistentMobile();return;}","").replace("if(persistentMobileTest){startPersistentMobile();return;}","return;").replace("if(Date.now()-lastRecognitionActivity<(/Android/i.test(navigator.userAgent)?30000:10000))return;","if(window.KumtasNativeBridge)return; if(Date.now()-lastRecognitionActivity<30000)return;");
 return new WebResourceResponse("application/javascript","UTF-8",new java.io.ByteArrayInputStream(js.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
 }catch(Exception e){android.util.Log.e("YakutMic","APK script adaptation",e);return null;}
 }public void onPageFinished(WebView v,String url){if(trusted(Uri.parse(url)))style();}});
 web.setWebChromeClient(new WebChromeClient(){public void onPermissionRequest(PermissionRequest r){runOnUiThread(()->{if(!trusted(r.getOrigin())){r.deny();return;}if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)r.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});else{pending=r;permissionInFlight=true;requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},102);}});}});
 HorizontalScrollView scroll=new HorizontalScrollView(this);LinearLayout nav=new LinearLayout(this);scroll.addView(nav);String[] labels={"Ana Sayfa","Kurumsal","Hizmetler","Projeler","Bölgeler","İletişim","Başvuru"};String[] paths={"index.html","kurumsal.html","hizmetlerimiz.html","projelerimiz.html","bolgelerimiz.html","iletisim.html","basvuru.html"};for(int k=0;k<labels.length;k++){final String p=paths[k];Button btn=new Button(this);btn.setText(labels[k]);btn.setOnClickListener(v->page(p));nav.addView(btn);}scroll.setFillViewport(true);root.addView(scroll,new LinearLayout.LayoutParams(-1,-2));/* Native backup menu remains clickable independently of WebView. */setContentView(root);if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){permissionInFlight=true;requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},103);}else page("index.html");}
 @Override public void onRequestPermissionsResult(int c,String[] p,int[] g){super.onRequestPermissionsResult(c,p,g);boolean ok=g.length>0&&g[0]==PackageManager.PERMISSION_GRANTED;if(c==103){permissionInFlight=false;page("index.html");return;}if(c==101&&waiting!=-1){permissionInFlight=false;int id=waiting;waiting=-1;if(ok){web.reload();}else{send(id,"error","not-allowed");send(id,"end","");}}if(c==102&&pending!=null){permissionInFlight=false;if(ok)pending.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});else pending.deny();pending=null;}}
 @Override protected void onPause(){if(!permissionInFlight){requested=-1;stop();web.onPause();}super.onPause();}
 @Override protected void onResume(){super.onResume();if(web!=null)web.onResume();}
 @Override public void onBackPressed(){if(web.canGoBack())web.goBack();else super.onBackPressed();}
 @Override protected void onDestroy(){requested=-1;stop();web.destroy();super.onDestroy();}
}
