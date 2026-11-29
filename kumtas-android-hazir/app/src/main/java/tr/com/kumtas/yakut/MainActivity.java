package tr.com.kumtas.yakut;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.view.WindowManager;
import android.util.Log;

import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.ArrayList;

public class MainActivity extends Activity {
    private static final String HOST = "xn--kentseldnm-lcb7ea99k.com.tr";
    private static final int MIC_REQUEST = 101;
    private WebView webView;
    private SpeechRecognizer recognizer;
    private String activeSession;
    private String pendingSession;
    private String pendingLanguage;
    private boolean pendingInterim;
    private int pendingAlternatives;
    private PermissionRequest pendingWebPermission;
    private boolean finishedSession;
    private boolean nativeScriptAtStart;
    private String nativeScript;

    private boolean trusted(Uri uri) {
        if (uri == null || !"https".equalsIgnoreCase(uri.getScheme())) return false;
        String host = uri.getHost();
        return HOST.equalsIgnoreCase(host) || ("www." + HOST).equalsIgnoreCase(host);
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        webView = new WebView(this);
        setContentView(webView);
        webView.getSettings().setJavaScriptEnabled(true);
        webView.getSettings().setDomStorageEnabled(true);
        webView.getSettings().setMediaPlaybackRequiresUserGesture(false);
        webView.getSettings().setAllowFileAccess(false);
        webView.getSettings().setAllowContentAccess(false);
        webView.getSettings().setMixedContentMode(android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        webView.addJavascriptInterface(new NativeBridge(), "KumtasNativeBridge");
        nativeScript = loadAsset("native-speech.js");
        Set<String> domains = new HashSet<>(Arrays.asList("https://" + HOST, "https://www." + HOST));
        // The shim must precede yakut-v9.js, otherwise WebView has no SpeechRecognition constructor.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(webView, nativeScript, domains);
            nativeScriptAtStart = true;
        } else {
            Log.w("Kumtas", "Document-start unavailable; using onPageStarted fallback");
        }
        webView.setWebViewClient(new WebViewClient() {
            @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                endNativeRecognition();
                if (!nativeScriptAtStart && trusted(Uri.parse(url))) view.evaluateJavascript(nativeScript, null);
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (trusted(uri)) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, uri)); } catch (Exception e) { Log.w("Kumtas", "External link", e); }
                return true;
            }
            @Override public void onPageFinished(WebView view, String url) {
                if (!nativeScriptAtStart && trusted(Uri.parse(url))) view.evaluateJavascript(nativeScript, null);
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> {
                    if (!trusted(request.getOrigin())) { request.deny(); return; }
                    boolean audio = false;
                    for (String resource : request.getResources()) if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)) audio = true;
                    if (!audio) { request.deny(); return; }
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                        request.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
                    else {
                        pendingWebPermission = request;
                        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MIC_REQUEST);
                    }
                });
            }
            @Override public void onPermissionRequestCanceled(PermissionRequest request) {
                if (pendingWebPermission == request) pendingWebPermission = null;
            }
        });
        // Android APK opt-in: mobile browser is unaffected, and other pages see the native bridge.
        webView.loadUrl("https://" + HOST + "/?yakutapk=1");
    }

    private String loadAsset(String name) {
        try (InputStream in = getAssets().open(name); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] b = new byte[4096]; int n;
            while ((n = in.read(b)) != -1) output.write(b, 0, n);
            return output.toString(StandardCharsets.UTF_8.name());
        } catch (Exception e) { throw new RuntimeException("Native speech asset missing", e); }
    }

    private class NativeBridge {
        @JavascriptInterface public void start(String session, String language, boolean interim, int alternatives) {
            runOnUiThread(() -> startNativeRecognition(session, language, interim, alternatives));
        }
        @JavascriptInterface public void stop(String session) {
            runOnUiThread(() -> { if (session.equals(activeSession) && recognizer != null) recognizer.stopListening(); });
        }
        @JavascriptInterface public void abort(String session) {
            runOnUiThread(() -> { if (session.equals(activeSession)) endNativeRecognition(); });
        }
    }

    private void event(String session, String kind, ArrayList<String> values, boolean isFinal) {
        if (webView == null || session == null) return;
        JSONArray arr = new JSONArray();
        if (values != null) for (String value : values) arr.put(value);
        String js = "window.__kumtasNativeSpeechEvent&&window.__kumtasNativeSpeechEvent(" +
            JSONObject.quote(session) + "," + JSONObject.quote(kind) + "," + arr + "," + isFinal + ");";
        webView.evaluateJavascript(js, null);
    }

    private void endNativeRecognition() {
        String prior = activeSession;
        activeSession = null;
        if (recognizer != null) {
            recognizer.cancel();
            recognizer.destroy();
            recognizer = null;
        }
        if (prior != null && !finishedSession) event(prior, "end", null, false);
        finishedSession = true;
    }

    private void startNativeRecognition(String session, String language, boolean interim, int alternatives) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            endNativeRecognition();
            pendingSession = session;
            pendingLanguage = language;
            pendingInterim = interim;
            pendingAlternatives = alternatives;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MIC_REQUEST);
            return;
        }
        endNativeRecognition();
        finishedSession = false;
        activeSession = session;
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            event(session, "error", one("service-not-allowed"), false);
            event(session, "end", null, false);
            activeSession = null;
            finishedSession = true;
            return;
        }
        try {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this);
            final String id = session;
            recognizer.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle b) { if (id.equals(activeSession)) event(id, "start", null, false); }
                @Override public void onBeginningOfSpeech() { if (id.equals(activeSession)) event(id, "speechstart", null, false); }
                @Override public void onRmsChanged(float rms) {}
                @Override public void onBufferReceived(byte[] buffer) {}
                @Override public void onEndOfSpeech() { if (id.equals(activeSession)) event(id, "speechend", null, false); }
                @Override public void onError(int code) {
                    if (!id.equals(activeSession)) return;
                    String reason = code == SpeechRecognizer.ERROR_NO_MATCH || code == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ? "no-speech" :
                        code == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ? "not-allowed" :
                        code == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ? "aborted" :
                        code == SpeechRecognizer.ERROR_NETWORK || code == SpeechRecognizer.ERROR_NETWORK_TIMEOUT ? "network" : "audio-capture";
                    event(id, "error", one(reason), false);
                    endNativeRecognition();
                }
                @Override public void onResults(Bundle bundle) {
                    if (!id.equals(activeSession)) return;
                    event(id, "result", bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION), true);
                    endNativeRecognition();
                }
                @Override public void onPartialResults(Bundle bundle) {
                    if (!id.equals(activeSession)) return;
                    event(id, "result", bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION), false);
                }
                @Override public void onEvent(int type, Bundle bundle) {}
            });
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, language == null ? "tr-TR" : language);
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, interim);
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, Math.max(1, Math.min(5, alternatives)));
            recognizer.startListening(intent);
        } catch (Exception e) {
            Log.e("Kumtas", "SpeechRecognizer failed", e);
            event(session, "error", one("audio-capture"), false);
            endNativeRecognition();
        }
    }
    private static ArrayList<String> one(String s) { ArrayList<String> a = new ArrayList<>(); a.add(s); return a; }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(requestCode, permissions, grants);
        if (requestCode != MIC_REQUEST) return;
        boolean granted = grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED;
        if (pendingWebPermission != null) {
            if (granted) pendingWebPermission.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
            else pendingWebPermission.deny();
            pendingWebPermission = null;
        }
        if (pendingSession != null) {
            String id = pendingSession;
            pendingSession = null;
            if (granted) startNativeRecognition(id, pendingLanguage, pendingInterim, pendingAlternatives);
            else {
                event(id, "error", one("not-allowed"), false);
                event(id, "end", null, false);
                activeSession = null;
                finishedSession = true;
            }
        }
    }
    @Override protected void onPause() { super.onPause(); endNativeRecognition(); }
    @Override protected void onDestroy() {
        endNativeRecognition();
        if (webView != null) { webView.removeJavascriptInterface("KumtasNativeBridge"); webView.destroy(); webView = null; }
        super.onDestroy();
    }
    @Override public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }
}
