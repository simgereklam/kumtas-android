package tr.com.kumtas.yakut;

import android.Manifest;
import android.app.Activity;
import android.os.Bundle;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.PermissionRequest;
import android.view.WindowManager;

public class MainActivity extends Activity {

    private WebView webView;
    private PermissionRequest pendingRequest;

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
        webView.getSettings()
            .setMediaPlaybackRequiresUserGesture(false);

        webView.getSettings().setAllowFileAccess(false);
        webView.getSettings().setAllowContentAccess(false);

        webView.setWebViewClient(new WebViewClient() {

            @Override
            public boolean shouldOverrideUrlLoading(
                WebView view, WebResourceRequest request) {

                Uri uri = request.getUrl();

                if (trusted(uri)) {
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
    @android.webkit.JavascriptInterface
    public boolean isAndroidApp() {
        return true;
    }
}, "KumtasNativeBridge");

webView.loadUrl("https://" + HOST + "/?yakutapk=1");
    }

    @Override
    public void onRequestPermissionsResult(
        int requestCode, String[] permissions,
        int[] grantResults) {

        super.onRequestPermissionsResult(
            requestCode, permissions, grantResults);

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
}
