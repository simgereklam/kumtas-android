package tr.com.kumtas.yakut.offline;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.*;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.*;
import android.widget.Toast;
import com.k2fsa.sherpa.onnx.*;
import org.json.JSONObject;
import java.io.*;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final String HOST = "appassets.androidplatform.net";
    private static final String HOME = "https://" + HOST + "/index.html";
    private static final int RATE = 16000;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private WebView web;
    private OnlineRecognizer engine;
    private volatile int generation;
    private boolean active, ready, requested, running;
    private boolean initialPermissionCheck, listening;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        web = new WebView(this);
        setContentView(web);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (local(u)) return false;
                if (req.isForMainFrame() && ("https".equals(u.getScheme()) || "tel".equals(u.getScheme()) || "mailto".equals(u.getScheme()))) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, u)); }
                    catch (android.content.ActivityNotFoundException e) { Toast.makeText(MainActivity.this,"Bağlantıyı açacak uygulama bulunamadı.",Toast.LENGTH_SHORT).show(); }
                }
                return true;
            }
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                Uri u = req.getUrl();
                String path = u.getPath();
                if (local(u) && path != null && path.matches("/[a-zA-Z0-9_./-]+") && !path.contains("..")) {
                    try {
                        String ext = android.webkit.MimeTypeMap.getFileExtensionFromUrl(path);
                        String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                        if ("js".equals(ext)) mime = "application/javascript";
                        return new WebResourceResponse(mime == null ? "application/octet-stream" : mime, null, getAssets().open("local" + path));
                    } catch (IOException ignored) {}
                }
                return new WebResourceResponse("text/plain","UTF-8",404,"Not Found",null,new ByteArrayInputStream(new byte[0]));
            }
            @Override public void onPageStarted(WebView v,String url,android.graphics.Bitmap icon) { ready = false; super.onPageStarted(v,url,icon); }
            @Override public void onPageFinished(WebView v,String url) {
                if (!local(Uri.parse(url))) return;
                ready = true;
                if (!initialPermissionCheck && active) { initialPermissionCheck=true; allowMic(); } else startIfReady();
                status(listening ? "Dinliyor" : running ? "Ses modeli açılıyor" : "Mikrofonu aç");
            }
        });
        web.addJavascriptInterface(new Object() {
            @JavascriptInterface public void listen() { runOnUiThread(() -> allowMic()); }
            @JavascriptInterface public void mute() { runOnUiThread(() -> { requested=false; stopMic(); status("Mikrofonu aç"); }); }
        },"YakutAndroid");
        web.loadUrl(HOME);
    }

    private boolean local(Uri u) { return "https".equals(u.getScheme()) && HOST.equals(u.getHost()) && u.getPort()==-1; }
    private void allowMic() {
        requested = true;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startIfReady();
        else requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},1);
    }
    @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] results) {
        super.onRequestPermissionsResult(code,permissions,results);
        if (code != 1) return;
        if (results.length>0 && results[0]==PackageManager.PERMISSION_GRANTED) startIfReady();
        else status("Mikrofon izni ver");
    }
    private void status(String text) { if (ready) web.evaluateJavascript("window.yakutStatus && yakutStatus("+JSONObject.quote(text)+")",null); }
    private void startIfReady() {
        if (!ready || !active || running || !requested || checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED) return;
        int token=++generation;
        running=true;
        status("Ses modeli açılıyor");
        worker.execute(() -> recognize(token));
    }
    private OnlineRecognizer createRecognizer() {
        OnlineRecognizerConfig cfg=new OnlineRecognizerConfig();
        OnlineModelConfig model=cfg.getModelConfig();
        model.getTransducer().setEncoder("seda/encoder.int8.onnx");
        model.getTransducer().setDecoder("seda/decoder.onnx");
        model.getTransducer().setJoiner("seda/joiner.int8.onnx");
        model.setTokens("seda/tokens.txt");
        model.setNumThreads(2);
        cfg.setDecodingMethod("modified_beam_search");
        cfg.setMaxActivePaths(4);
        cfg.setHotwordsFile("seda/hotwords.txt");
        cfg.setHotwordsScore(3.5f);
        cfg.getEndpointConfig().getRule2().setMinTrailingSilence(0.8f);
        return new OnlineRecognizer(getAssets(),cfg);
    }
    private void recognize(int token) {
        AudioRecord mic=null;
        OnlineStream stream=null;
        AcousticEchoCanceler echo=null;
        NoiseSuppressor noise=null;
        try {
            if (generation!=token) return;
            if (engine==null) engine=createRecognizer();
            if (generation!=token) return;
            int min=AudioRecord.getMinBufferSize(RATE,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT);
            mic=new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,RATE,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,Math.max(6400,min));
            if (AcousticEchoCanceler.isAvailable()) echo=AcousticEchoCanceler.create(mic.getAudioSessionId());
            if (echo!=null) echo.setEnabled(true);
            if (NoiseSuppressor.isAvailable()) noise=NoiseSuppressor.create(mic.getAudioSessionId());
            if (noise!=null) noise.setEnabled(true);
            stream=engine.createStream("");
            mic.startRecording();
            runOnUiThread(() -> { if (generation==token) { listening=true; status("Dinliyor"); } });
            short[] pcm=new short[640];
            float[] samples=new float[pcm.length];
            while (generation==token) {
                int count=mic.read(pcm,0,pcm.length);
                if (count<=0) throw new IOException("Mikrofon okunamadı");
                for(int i=0;i<count;i++) samples[i]=pcm[i]/32768f;
                stream.acceptWaveform(count==samples.length?samples:java.util.Arrays.copyOf(samples,count),RATE);
                while (engine.isReady(stream)) engine.decode(stream);
                String value=engine.getResult(stream).getText().trim().toLowerCase(new Locale("tr","TR"));
                boolean end=engine.isEndpoint(stream);
                boolean control=value.matches("(yakut )?(dur+|sus+|devam et|konuş|yakut)( lütfen)?");
                if (!end && !control) continue;
                if (!value.isEmpty()) runOnUiThread(() -> {
                    if (generation==token && ready && active) web.evaluateJavascript("window.yakutHear && yakutHear("+JSONObject.quote(value)+")",null);
                });
                stream.release(); stream=null; stream=engine.createStream("");
            }
        } catch (Exception | LinkageError e) {
            android.util.Log.e("Yakut","Ses tanıma",e);
            runOnUiThread(() -> { if(generation==token){running=false; listening=false; status("Mikrofonu yeniden aç");} });
        } finally {
            if(mic!=null){try{mic.stop();}catch(IllegalStateException ignored){} mic.release();}
            if(echo!=null) echo.release();
            if(noise!=null) noise.release();
            if(stream!=null) stream.release();
        }
    }
    private void stopMic() { generation++; running=false; listening=false; }
    @Override protected void onResume(){super.onResume();active=true;web.onResume();startIfReady();}
    @Override protected void onPause(){active=false;stopMic();web.evaluateJavascript("window.yakutPause && yakutPause()",null);web.onPause();super.onPause();}
    @Override public void onBackPressed(){if(web.canGoBack())web.goBack();else super.onBackPressed();}
    @Override protected void onDestroy(){stopMic();ready=false;worker.execute(()->{if(engine!=null)engine.release();});worker.shutdown();web.destroy();super.onDestroy();}
}
