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
import org.json.*; import android.media.*; import android.media.audiofx.AcousticEchoCanceler; import com.k2fsa.sherpa.onnx.*;
import java.util.Collections;
import java.util.ArrayList;

public class MainActivity extends Activity {
 private static final String HOST="xn--kentseldnm-lcb7ea99k.com.tr", BASE="https://"+HOST;
 private WebView web; private SpeechRecognizer speech; private PermissionRequest pending;
 private JavaScriptReplyProxy reply; private volatile int active=-1; private int waiting=-1; private boolean permissionInFlight=false; private final android.os.Handler handler=new android.os.Handler(android.os.Looper.getMainLooper()); private int generation=0; private int requested=-1;
 private boolean trusted(Uri u){return "https".equals(u.getScheme())&&(HOST.equals(u.getHost())||("www."+HOST).equals(u.getHost()));}
 private void send(int id,String type,String value){try{if(reply!=null)reply.postMessage(new JSONObject().put("id",id).put("type",type).put("text",value).toString());}catch(Exception ignored){}}
 private volatile boolean foreground=true;
 private final java.util.concurrent.ExecutorService speechWorker=java.util.concurrent.Executors.newSingleThreadExecutor();
 private com.k2fsa.sherpa.onnx.OnlineRecognizer engine;
 private void stop(){generation++;active=-1;}
 private void start(int id){startNative(id);}
 private void sendSpeech(int id,String type,String value,boolean fin){handler.post(()->{if(requested==id)send(id,type.equals("result")?(fin?"final":"partial"):type,value);});}
    private String norm(String s){return java.text.Normalizer.normalize(s.toLowerCase(new java.util.Locale("tr","TR")),java.text.Normalizer.Form.NFD).replaceAll("\\p{M}","").replace('ı','i').replaceAll("[^a-z0-9 ]"," ").trim();}
    private void startNative(int id) {
        if (!foreground) { sendSpeech(id,"end","",false); return; }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            waiting=id;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},101);
            return;
        }
        active=id;
        speechWorker.execute(() -> {
            AudioRecord mic=null;
            AcousticEchoCanceler aec=null;
            android.media.audiofx.NoiseSuppressor ns=null;
            OnlineStream stream=null;
            try {
                if (active!=id || !foreground) return;
                if (engine==null) {
                    OnlineRecognizerConfig cfg=new OnlineRecognizerConfig();
                    OnlineModelConfig model=cfg.getModelConfig();
                    model.getTransducer().setEncoder("seda/encoder.int8.onnx");
                    model.getTransducer().setDecoder("seda/decoder.onnx");
                    model.getTransducer().setJoiner("seda/joiner.int8.onnx");
                    model.setTokens("seda/tokens.txt");
                    model.setNumThreads(2);
                    cfg.getEndpointConfig().getRule2().setMinTrailingSilence(0.35f);
                    cfg.setDecodingMethod("modified_beam_search");
                    cfg.setMaxActivePaths(4);
                    try(java.io.InputStream hot=getAssets().open("seda/hotwords.txt")){
                        if(hot.read()!=-1){
                            cfg.setHotwordsFile("seda/hotwords.txt");
                            cfg.setHotwordsScore(1.5f);
                        }
                    }catch(java.io.IOException ignored){}
                    engine=new OnlineRecognizer(getAssets(),cfg);
                }
                int min=AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT);
                mic=new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,Math.max(min,6400));
                if (AcousticEchoCanceler.isAvailable()) {
                    aec=AcousticEchoCanceler.create(mic.getAudioSessionId());
                    if(aec!=null) aec.setEnabled(true);
                }
                if(android.media.audiofx.NoiseSuppressor.isAvailable()) {
                    ns=android.media.audiofx.NoiseSuppressor.create(mic.getAudioSessionId());
                    if(ns!=null)ns.setEnabled(true);
                }
                stream=engine.createStream("");
                if(mic.getState()!=AudioRecord.STATE_INITIALIZED)throw new IllegalStateException("microphone init");
                mic.startRecording();
                if(mic.getRecordingState()!=AudioRecord.RECORDSTATE_RECORDING)throw new IllegalStateException("microphone start");
                sendSpeech(reply,id,"start","",false);
                short[] pcm=new short[320];
                String last="";
                long lastChange=android.os.SystemClock.elapsedRealtime();
                while(active==id && foreground) {
                    int n=mic.read(pcm,0,pcm.length);
                    if(n<=0) throw new IllegalStateException("microphone read");
                    float[] samples=new float[n];
                    for(int i=0;i<n;i++) samples[i]=pcm[i]/32768f;
                    stream.acceptWaveform(samples,16000);
                    while(engine.isReady(stream)) engine.decode(stream);
                    String value=engine.getResult(stream).getText().trim();
                    long now=android.os.SystemClock.elapsedRealtime();
                    if(!value.equals(last))lastChange=now;
                    boolean endpoint=engine.isEndpoint(stream)||(!value.isEmpty() && now-lastChange>1100);
                    if(!value.isEmpty() && (!value.equals(last)||endpoint)) {
                        if(last.isEmpty()) sendSpeech(reply,id,"speechstart","",false);
                        if(endpoint) android.util.Log.i("YakutSpeech","Final: "+value);
                        String normalized=norm(value).replaceAll(" +"," ");
                        java.util.regex.Matcher control=java.util.regex.Pattern.compile("(?:^|\\s)(sus+|suz|dur+|devam ?et|devam edin|de vam et)(?:\\s+lutfen)?$").matcher(normalized);
                        if(control.find()) {
                            String command=control.group(1).startsWith("dur")?"dur":(control.group(1).startsWith("sus")||control.group(1).equals("suz"))?"sus":"devam et";
                            sendSpeech(reply,id,"result",command,true);
                            sendSpeech(reply,id,"speechend","",false);
                            android.util.Log.i("YakutSpeech","Priority control: "+control.group(1));
                            engine.reset(stream);
                            last="";
                            lastChange=now;
                            continue;
                        }
                        sendSpeech(reply,id,"result",value,endpoint);
                        last=value;
                    }
                    if(endpoint) {
                        if(!last.isEmpty()) sendSpeech(reply,id,"speechend","",false);
                        engine.reset(stream); last="";
                    }
                }
            } catch(Throwable e) {
                android.util.Log.e("YakutSpeech","Native recognition failed",e);
                sendSpeech(reply,id,"error","audio-capture",false);
            } finally {
                if(mic!=null){try{mic.stop();}catch(Exception ignored){} mic.release();}
                if(aec!=null)aec.release();
                if(ns!=null)ns.release();
                if(stream!=null)stream.release();
                sendSpeech(reply,id,"end","",false);
            }
        });
    }

 private void restart(int id,long delay){int ticket=generation;handler.postDelayed(()->{if(requested==id&&generation==ticket)start(id);},delay);}
 private static final String BRIDGE="(()=>{window.KumtasNativeBridge={};let seq=Math.floor(Math.random()*1000000000),current;class R{start(){this.id=++seq;this.results=[];current=this;NativeSpeech.postMessage(JSON.stringify({id:this.id,action:'start'}))}abort(){NativeSpeech.postMessage(JSON.stringify({id:this.id,action:'stop'}));let r=this;setTimeout(()=>r.onend?.(),0)}stop(){this.abort()}}NativeSpeech.onmessage=e=>{let m=JSON.parse(e.data),r=current;if(!r||r.id!==m.id)return;if(m.type==='partial'||m.type==='final'){let a=[{transcript:m.text,confidence:0.9}];a.isFinal=m.type==='final';let i=r.results.length;if(i&&!r.results[i-1].isFinal)i--;r.results[i]=a;r.onresult?.({resultIndex:i,results:r.results.slice()})}else if(m.type==='error')r.onerror?.({error:m.text});else if(m.type==='start'){if(!r.started){r.started=true;r.onstart?.()}}else r['on'+m.type]?.()};window.SpeechRecognition=window.webkitSpeechRecognition=R;})();";
 private void style(){web.evaluateJavascript("(()=>{if(document.getElementById('apk-style'))return;let s=document.createElement('style');s.id='apk-style';s.textContent='.footer,.float-wa{display:none!important}.header .menu{position:relative!important;z-index:10000!important;pointer-events:auto!important}.header .menu a{pointer-events:auto!important}.header-preview-videos{pointer-events:none!important}';document.head.append(s);})()",null);}
 private void page(String p){requested=-1;stop();web.loadUrl(BASE+"/"+p+"?yakutapk=1");}
 @Override public void onCreate(Bundle b){super.onCreate(b);getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
 LinearLayout root=new LinearLayout(this);root.setOrientation(1);root.setBackgroundColor(0xfff5f8fc);
 TextView title=new TextView(this);title.setText("KUMTAŞ İNŞAAT  |  YAKUT");title.setTextColor(0xff16477e);title.setTextSize(21);title.setGravity(Gravity.CENTER);title.setPadding(8,22,8,16);/* Original site header and typography are retained. */
 web=new WebView(this);root.addView(web,new LinearLayout.LayoutParams(-1,0,1));web.getSettings().setCacheMode(WebSettings.LOAD_DEFAULT);web.getSettings().setJavaScriptEnabled(true);web.getSettings().setDomStorageEnabled(true);web.getSettings().setMediaPlaybackRequiresUserGesture(false);
 if(WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)&&WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)){
 WebViewCompat.addWebMessageListener(web,"NativeSpeech",new java.util.HashSet<>(java.util.Arrays.asList(BASE,"https://www."+HOST)),(v,m,o,main,r)->{if(!main||!trusted(o))return;try{JSONObject j=new JSONObject(m.getData());reply=r;int id=j.getInt("id");String action=j.getString("action");runOnUiThread(()->{if("start".equals(action)){requested=id;stop();restart(id,250);}else if(requested==id){requested=-1;stop();}});}catch(Exception ignored){}});
 WebViewCompat.addDocumentStartJavaScript(web,BRIDGE,new java.util.HashSet<>(java.util.Arrays.asList(BASE,"https://www."+HOST)));}
 web.setWebViewClient(new WebViewClient(){public boolean shouldOverrideUrlLoading(WebView v,WebResourceRequest r){if(trusted(r.getUrl())){if(r.isForMainFrame()){requested=-1;stop();}return false;}try{startActivity(new Intent(Intent.ACTION_VIEW,r.getUrl()));}catch(Exception ignored){}return true;}public WebResourceResponse shouldInterceptRequest(WebView v,WebResourceRequest req){
 Uri u=req.getUrl();if(!trusted(u)||!"/yakut-v9.js".equals(u.getPath()))return null;
 try{java.net.HttpURLConnection c=(java.net.HttpURLConnection)new java.net.URL(u.toString()).openConnection();c.setConnectTimeout(8000);c.setReadTimeout(8000);c.setUseCaches(true);
 String js;try(java.io.InputStream in=c.getInputStream()){java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream();byte[] b=new byte[8192];int n;while((n=in.read(b))!=-1)out.write(b,0,n);js=out.toString("UTF-8");}finally{c.disconnect();}
 js=js.replace("if(persistentMobileTest){if(ready&&listenEnabled&&!hidden&&!document.hidden)startPersistentMobile();return;}","").replace("if(persistentMobileTest){startPersistentMobile();return;}","return;").replace("if(Date.now()-lastRecognitionActivity<(/Android/i.test(navigator.userAgent)?30000:10000))return;","if(window.KumtasNativeBridge)return; if(Date.now()-lastRecognitionActivity<30000)return;");
 return new WebResourceResponse("application/javascript","UTF-8",new java.io.ByteArrayInputStream(js.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
 }catch(Exception e){android.util.Log.e("YakutMic","APK script adaptation",e);return null;}
 }public void onPageFinished(WebView v,String url){if(trusted(Uri.parse(url)))style();}});
 web.setWebChromeClient(new WebChromeClient(){public void onPermissionRequest(PermissionRequest r){runOnUiThread(()->{if(!trusted(r.getOrigin())){r.deny();return;}if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)r.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});else{pending=r;permissionInFlight=true;requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},102);}});}});
 setContentView(root);if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){permissionInFlight=true;requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},103);}else page("index.html");}
 @Override public void onRequestPermissionsResult(int c,String[] p,int[] g){super.onRequestPermissionsResult(c,p,g);boolean ok=g.length>0&&g[0]==PackageManager.PERMISSION_GRANTED;if(c==103){permissionInFlight=false;page("index.html");return;}if(c==101&&waiting!=-1){permissionInFlight=false;int id=waiting;waiting=-1;if(ok){web.reload();}else{send(id,"error","not-allowed");send(id,"end","");}}if(c==102&&pending!=null){permissionInFlight=false;if(ok)pending.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});else pending.deny();pending=null;}}
 @Override protected void onPause(){if(!permissionInFlight){foreground=false;requested=-1;stop();web.onPause();}super.onPause();}
 @Override protected void onResume(){super.onResume();foreground=true;if(web!=null)web.onResume();}
 @Override public void onBackPressed(){if(web.canGoBack())web.goBack();else super.onBackPressed();}
 @Override protected void onDestroy(){requested=-1;stop();speechWorker.execute(()->{if(engine!=null)engine.release();});speechWorker.shutdown();web.destroy();super.onDestroy();}
}
