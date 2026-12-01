
package tr.com.kumtas.yakut;

import android.Manifest;
import android.app.Activity;
import android.os.Bundle;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.media.AudioManager;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.PermissionRequest;
import android.webkit.JavascriptInterface;
import android.view.WindowManager;
import android.media.AudioRecord;
import android.media.AudioFormat;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import androidx.webkit.JavaScriptReplyProxy;
import com.k2fsa.sherpa.onnx.*;
import org.json.JSONObject;
import java.util.Arrays;
import java.util.HashSet;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

public class MainActivity extends Activity {

    private WebView webView;
    private final ExecutorService speechWorker = Executors.newSingleThreadExecutor();
    private volatile int speechId = -1;
    private volatile boolean foreground = true;
    private OnlineRecognizer engine;
    private int permissionId = -1;
    private JavaScriptReplyProxy permissionReply;

    private void sendSpeech(JavaScriptReplyProxy reply, int id, String type, String value, boolean fin) {
        runOnUiThread(() -> {
            try {
                JSONObject m = new JSONObject();
                m.put("id", id); m.put("type", type);
                m.put("text", value); m.put("final", fin);
                reply.postMessage(m.toString());
            } catch (Exception e) { android.util.Log.w("YakutSpeech","Reply failed: "+type,e); }
        });
    }

    private void startNative(int id, JavaScriptReplyProxy reply) {
        if (!foreground) { sendSpeech(reply,id,"end","",false); return; }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissionId=id; permissionReply=reply;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},101);
            return;
        }
        speechId=id;
        speechWorker.execute(() -> {
            AudioRecord mic=null;
            AcousticEchoCanceler aec=null;
            android.media.audiofx.NoiseSuppressor ns=null;
            OnlineStream stream=null;
            try {
                if (speechId!=id || !foreground) return;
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
                mic=new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,Math.max(min,6400));
                if (AcousticEchoCanceler.isAvailable()) {
                    aec=AcousticEchoCanceler.create(mic.getAudioSessionId());
                    if(aec!=null) aec.setEnabled(true);
                }
                if(android.media.audiofx.NoiseSuppressor.isAvailable()) {
                    ns=android.media.audiofx.NoiseSuppressor.create(mic.getAudioSessionId());
                    if(ns!=null)ns.setEnabled(true);
                }
                stream=engine.createStream("");
                mic.startRecording();
                sendSpeech(reply,id,"start","",false);
                short[] pcm=new short[320];
                String last="";
                while(speechId==id && foreground) {
                    int n=mic.read(pcm,0,pcm.length);
                    if(n<=0) throw new IllegalStateException("microphone read");
                    float[] samples=new float[n];
                    double energy=0; for(int i=0;i<n;i++){double v=pcm[i]/32768.0; energy+=v*v;}
                    double rms=Math.sqrt(energy/n);
                    double gain=Math.max(1.0,Math.min(8.0,0.045/Math.max(rms,0.004)));
                    for(int i=0;i<n;i++) samples[i]=(float)Math.max(-1.0,Math.min(1.0,pcm[i]/32768.0*gain));
                    stream.acceptWaveform(samples,16000);
                    while(engine.isReady(stream)) engine.decode(stream);
                    String value=engine.getResult(stream).getText().trim();
                    boolean endpoint=engine.isEndpoint(stream);
                    if(!value.isEmpty() && (!value.equals(last)||endpoint)) {
                        if(last.isEmpty()) sendSpeech(reply,id,"speechstart","",false);
                        if(endpoint) android.util.Log.i("YakutSpeech","Final: "+value);
                        String normalized=value.toLowerCase(new java.util.Locale("tr","TR")).replaceAll("[\\p{Punct}]+"," ").trim();
                        java.util.regex.Matcher control=java.util.regex.Pattern.compile("(?:^|\\s)(sus+|dur+|devam et)(?:\\s+lütfen)?$").matcher(normalized);
                        if(control.find()) {
                            String command=control.group(1).startsWith("dur")?"dur":control.group(1).startsWith("sus")?"sus":"devam et";
                            sendSpeech(reply,id,"result",command,true);
                            sendSpeech(reply,id,"speechend","",false);
                            android.util.Log.i("YakutSpeech","Priority control: "+control.group(1));
                            stream.release();
                            stream=engine.createStream("");
                            last="";
                            continue;
                        }
                        if(endpoint) sendSpeech(reply,id,"result",value,true);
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

    private PermissionRequest pendingRequest;
    private AudioManager audioManager;
    private int previousAudioMode;
    private boolean audioModeChanged = false;

    private static final String HOST =
        "xn--kentseldnm-lcb7ea99k.com.tr";

    private boolean trusted(Uri uri) {
        return "https".equalsIgnoreCase(uri.getScheme())
            && (HOST.equalsIgnoreCase(uri.getHost())
            || ("www." + HOST).equalsIgnoreCase(uri.getHost()));
    }

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);

        getWindow().setFlags(
            WindowManager.LayoutParams.FLAG_FULLSCREEN,
            WindowManager.LayoutParams.FLAG_FULLSCREEN
        );

        getWindow().addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        );

        webView = new WebView(this);
        setContentView(webView);

        webView.getSettings().setJavaScriptEnabled(true);
        webView.getSettings().setDomStorageEnabled(true);
        webView.getSettings().setUseWideViewPort(true);
        webView.getSettings().setLoadWithOverviewMode(false);
        webView.getSettings().setTextZoom(100);

        audioManager =
            (AudioManager) getSystemService(AUDIO_SERVICE);

        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        enableNormalAudioMode();

        webView.getSettings()
            .setMediaPlaybackRequiresUserGesture(false);

        webView.getSettings().setAllowFileAccess(false);
        webView.getSettings().setAllowContentAccess(false);

        webView.setWebViewClient(new WebViewClient() {

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if(trusted(Uri.parse(url))) view.evaluateJavascript("(()=>{if(document.getElementById('apk-layout-fix'))return;const s=document.createElement('style');s.id='apk-layout-fix';s.textContent=\"html body .header .navwrap{display:flex!important;flex-direction:column!important;align-items:center!important;width:100%!important;min-width:0!important;gap:10px!important}html body .header .brand-company{position:static!important;transform:none!important;margin:0!important;width:100%!important;min-width:0!important;max-width:100%!important;justify-content:center!important;overflow:visible!important}html body .header .brand-text{min-width:0!important}html body .header .brand-text strong{font-size:clamp(16px,5vw,24px)!important;white-space:normal!important}html body .header .brand-text em{white-space:normal!important}html body .header .brand-emblem{width:40px!important;height:57px!important}html body .header .navwrap .menu{display:flex!important;flex-wrap:wrap!important;justify-content:center!important;width:100%!important;min-width:0!important;overflow:visible!important;gap:8px 12px!important}html body .header .menu a{font-size:13px!important;position:static!important;transform:none!important;margin:0!important;padding:4px 0!important}\";document.head.appendChild(s);})();", null);
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap icon) {
                speechId=-1;
                super.onPageStarted(view,url,icon);
            }

            @Override
            public boolean shouldOverrideUrlLoading(
                WebView view, WebResourceRequest request) {

                Uri uri = request.getUrl();

                if (trusted(uri)) {
                    if(request.isForMainFrame() && uri.getQueryParameter("yakutapk")==null) {
                        view.loadUrl(uri.buildUpon().appendQueryParameter("yakutapk","1").build().toString());
                        return true;
                    }
                    return false;
                }

                try {
                    startActivity(new Intent(
                        Intent.ACTION_VIEW, uri));
                } catch (Exception ignored) {}

                return true;
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {

            @Override
            public void onPermissionRequest(
                PermissionRequest request) {

                runOnUiThread(() -> {

                    if (!trusted(request.getOrigin())) {
                        request.deny();
                        return;
                    }

                    boolean audio = false;

                    for (String resource : request.getResources()) {
                        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE
                            .equals(resource)) {
                            audio = true;
                        }
                    }

                    if (!audio) {
                        request.deny();
                        return;
                    }

                    if (checkSelfPermission(
                        Manifest.permission.RECORD_AUDIO)
                        == PackageManager.PERMISSION_GRANTED) {

                        request.grant(new String[]{
                            PermissionRequest.RESOURCE_AUDIO_CAPTURE
                        });

                    } else {
                        pendingRequest = request;

                        requestPermissions(new String[]{
                            Manifest.permission.RECORD_AUDIO
                        }, 100);
                    }
                });
            }

            @Override
            public void onPermissionRequestCanceled(
                PermissionRequest request) {

                if (pendingRequest == request) {
                    pendingRequest = null;
                }
            }
        });

        webView.addJavascriptInterface(new Object() {

            @JavascriptInterface
            public boolean isAndroidApp() {
                return true;
            }

        }, "KumtasNativeBridge");

        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
            && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            HashSet<String> origins=new HashSet<>(Arrays.asList("https://"+HOST,"https://www."+HOST));
            WebViewCompat.addWebMessageListener(webView,"YakutMic",origins,
                (view,message,origin,mainFrame,reply)-> {
                    if(!mainFrame || !trusted(origin))return;
                    String data=message.getData();
                    if(data==null)return;
                    try {
                        int id=Integer.parseInt(data.substring(data.indexOf(':')+1));
                        if(data.startsWith("start:"))startNative(id,reply);
                        else if(data.startsWith("stop:") && speechId==id)speechId=-1;
                    }catch(Exception ignored){}
                });
            WebViewCompat.addDocumentStartJavaScript(webView,"(()=>{if(window.top!==window||!window.YakutMic)return;let current=null,seq=Math.floor(Math.random()*1000000000);class Recognition{constructor(){this.continuous=true;this.interimResults=true;}start(){if(current)throw new Error('recognition active');this.id=++seq;this.finals=[];current=this;YakutMic.postMessage('start:'+this.id);}stop(){if(current===this)YakutMic.postMessage('stop:'+this.id);}abort(){this.stop();if(current===this){current=null;queueMicrotask(()=>this.onend?.({}));}}}YakutMic.onmessage=e=>{let m=JSON.parse(e.data),r=current;if(!r||r.id!==m.id)return;if(m.type==='end')current=null;if(m.type==='result'){let t=m.text;let n=t.toLocaleLowerCase('tr-TR').normalize('NFD').replace(/[\\u0300-\\u036f]/g,'').replace(/ı/g,'i').replace(/[^a-z ]/g,' ').replace(/\\s+/g,' ').trim();if(m.final&&/^(?:(?:yakut|bana|lutfen) )*(?:(?:bu |bulundugumuz )?sayfa(?:yi| hakkinda|daki bilgileri|yi bana)? )?(?:anlat|anlatir misin|bilgi ver|bilgi verir misin|bilgi verebilir misin|ozetle)(?: lutfen)?$/.test(n))t='sayfa hakkında bilgi ver';let a=[{transcript:t,confidence:0.9}];a.isFinal=m.final;let index=r.finals.length;let results=r.finals.concat([a]);if(m.final)r.finals.push(a);r.onresult?.({results:results,resultIndex:index});}else if(m.type==='error')r.onerror?.({error:m.text});else r['on'+m.type]?.({});};window.SpeechRecognition=window.webkitSpeechRecognition=Recognition;})();",origins);
        }
        webView.loadUrl("https://" + HOST + "/?yakutapk=1");
    }

    private void enableNormalAudioMode() {
        if (audioManager != null && !audioModeChanged) {
            try {
                previousAudioMode = audioManager.getMode();

                audioManager.setMode(
                    AudioManager.MODE_NORMAL
                );

                audioModeChanged = true;
            } catch (Exception ignored) {}
        }
    }

    private void restoreAudioMode() {
        if (audioManager != null && audioModeChanged) {
            try {
                audioManager.setMode(previousAudioMode);
            } catch (Exception ignored) {}

            audioModeChanged = false;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        foreground=true;
        enableNormalAudioMode();
    }

    @Override
    protected void onPause() {
        foreground=false;
        speechId=-1;
        restoreAudioMode();
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(
        int requestCode, String[] permissions,
        int[] grantResults) {

        super.onRequestPermissionsResult(
            requestCode, permissions, grantResults);

        if(requestCode==101 && permissionReply!=null) {
            JavaScriptReplyProxy reply=permissionReply;
            int id=permissionId;
            permissionReply=null;
            if(grantResults.length>0 && grantResults[0]==PackageManager.PERMISSION_GRANTED)startNative(id,reply);
            else {sendSpeech(reply,id,"error","not-allowed",false);sendSpeech(reply,id,"end","",false);}
        }
        if (requestCode == 100 && pendingRequest != null) {

            if (grantResults.length > 0
                && grantResults[0]
                == PackageManager.PERMISSION_GRANTED) {

                pendingRequest.grant(new String[]{
                    PermissionRequest.RESOURCE_AUDIO_CAPTURE
                });

            } else {
                pendingRequest.deny();
            }

            pendingRequest = null;
        }
    }

    @Override
    public void onBackPressed() {
        if (webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        foreground=false; speechId=-1;
        speechWorker.execute(()->{if(engine!=null)engine.release();});
        speechWorker.shutdown();
        restoreAudioMode();

        if (webView != null) {
            webView.removeJavascriptInterface(
                "KumtasNativeBridge"
            );
            webView.stopLoading();
            webView.destroy();
        }

        super.onDestroy();
    }
}
