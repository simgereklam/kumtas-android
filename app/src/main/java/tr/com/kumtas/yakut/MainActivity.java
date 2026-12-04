package tr.com.kumtas.yakut;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import tr.com.kumtas.yakut.net.YakutApiClient;

/**
 * Kumtaş İnşaat | Yakut — Real Website UI (WebView) + Glitch-Free Native Full-Duplex Voice Assistant.
 *
 * Displays the authentic https://xn--kentseldnm-lcb7ea99k.com.tr/ website in full-screen WebView
 * while intercepting web-side Yakut scripts so native Android AEC, KWS, Whisper STT, and 48 kHz
 * Emel playback run with zero conflict and zero audio dropouts.
 */
public class MainActivity extends Activity {
    private static final int REQ_RECORD_AUDIO = 101;
    private static final String SITE_HOST = "xn--kentseldnm-lcb7ea99k.com.tr";
    private static final String SITE_BASE = YakutApiClient.SITE_ORIGIN + "/";

    // Kumtaş website palette
    private static final int COLOR_NAVY_DARK = 0xFF06182C;
    private static final int COLOR_NAVY = 0xFF092340;
    private static final int COLOR_BLUE = 0xFF0755A6;
    private static final int COLOR_CYAN = 0xFF00D9FF;
    private static final int COLOR_ORANGE = 0xFFFF6B00;
    private static final int COLOR_GREEN = 0xFF18B75F;
    private static final int COLOR_RED = 0xFFDC2626;
    private static final int COLOR_MUTED_LIGHT = 0xFFB8CCE0;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private ConversationController controller;

    private WebView webView;
    private ProgressBar webProgress;
    private LinearLayout offlineBanner;
    private LinearLayout chatDrawer;
    private ScrollView chatScroll;
    private LinearLayout chatContainer;

    private TextView statusBadge;
    private TextView statusSubtitle;
    private ProgressBar micLevelBar;
    private TextView liveHeardView;
    private TextView commandBanner;
    private Button btnChatToggle;
    private Button btnMicToggle;

    private String currentPageUrl = SITE_BASE;
    private boolean chatDrawerOpen = false;
    private boolean permissionInFlight = false;
    private boolean userStoppedMic = false;
    private Runnable clearBannerRunnable;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setVolumeControlStream(AudioManager.STREAM_VOICE_CALL);
        styleSystemBars();

        buildUi();
        setupWebView();

        controller = new ConversationController(this, new ConversationController.UiCallbacks() {
            @Override
            public void onStateChanged(ConversationController.State state, String subtitle) {
                uiHandler.post(() -> renderState(state, subtitle));
            }

            @Override
            public void onMicLevel(float level01) {
                int progress = Math.max(0, Math.min(100, Math.round(level01 * 100f)));
                uiHandler.post(() -> micLevelBar.setProgress(progress));
            }

            @Override
            public void onPartialHeard(String partialText) {
                uiHandler.post(() -> {
                    if (partialText == null || partialText.trim().isEmpty()) {
                        liveHeardView.setText("Sesli komutlar: sus · dur · devam et · konuş");
                        liveHeardView.setTextColor(COLOR_MUTED_LIGHT);
                    } else {
                        liveHeardView.setText("Duyulan: " + partialText);
                        liveHeardView.setTextColor(Color.WHITE);
                    }
                });
            }

            @Override
            public void onCommandTriggered(String commandLabel) {
                uiHandler.post(() -> showCommandBanner("Komut: " + commandLabel));
            }

            @Override
            public void onChatMessage(boolean fromUser, String text) {
                uiHandler.post(() -> appendChatBubble(fromUser, text));
            }

            @Override
            public void onNavigatePage(String pagePath) {
                uiHandler.post(() -> navigateWebsitePage(pagePath));
            }

            @Override
            public void onError(String message) {
                uiHandler.post(() -> statusSubtitle.setText(message));
            }
        });

        webView.loadUrl(SITE_BASE);
        ensureMicPermissionAndStart();
    }

    private void styleSystemBars() {
        Window w = getWindow();
        if (w != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.setStatusBarColor(COLOR_NAVY_DARK);
            w.setNavigationBarColor(COLOR_NAVY_DARK);
        }
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COLOR_NAVY_DARK);
        root.setFitsSystemWindows(true);

        // ---- Main Area: Real Kumtaş Website WebView + Expandable Chat Drawer ----
        FrameLayout webArea = new FrameLayout(this);
        webArea.setBackgroundColor(Color.WHITE);

        webView = new WebView(this);
        webArea.addView(webView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Thin cyan page-load progress indicator at top of WebView
        webProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        webProgress.setMax(100);
        webProgress.setProgress(0);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            webProgress.setProgressTintList(ColorStateList.valueOf(COLOR_CYAN));
            webProgress.setProgressBackgroundTintList(ColorStateList.valueOf(0x330755A6));
        }
        webProgress.setVisibility(View.GONE);
        webArea.addView(webProgress, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(3), Gravity.TOP));

        // Offline / network error retry banner
        offlineBanner = new LinearLayout(this);
        offlineBanner.setOrientation(LinearLayout.HORIZONTAL);
        offlineBanner.setGravity(Gravity.CENTER_VERTICAL);
        offlineBanner.setBackgroundColor(0xEE092340);
        offlineBanner.setPadding(dp(12), dp(8), dp(12), dp(8));
        offlineBanner.setVisibility(View.GONE);

        TextView offlineText = new TextView(this);
        offlineText.setText("Web sayfası yüklenemedi. Yakut çevrimdışı sesli yanıt vermeye devam eder.");
        offlineText.setTextColor(Color.WHITE);
        offlineText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        offlineBanner.addView(offlineText, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button retryBtn = createPillButton("Tekrar Dene", COLOR_ORANGE, Color.WHITE);
        retryBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        retryBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        retryBtn.setMinimumHeight(dp(32));
        retryBtn.setOnClickListener(v -> {
            offlineBanner.setVisibility(View.GONE);
            webView.loadUrl(currentPageUrl != null ? currentPageUrl : SITE_BASE);
        });
        offlineBanner.addView(retryBtn);
        webArea.addView(offlineBanner, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        // Expandable Yakut Chat Drawer Overlay (hidden by default so full website is unobstructed)
        chatDrawer = new LinearLayout(this);
        chatDrawer.setOrientation(LinearLayout.VERTICAL);
        chatDrawer.setBackground(topRoundedRect(0xF5F4F7FB, dp(16)));
        chatDrawer.setElevation(dp(8));
        chatDrawer.setVisibility(View.GONE);

        LinearLayout drawerHeader = new LinearLayout(this);
        drawerHeader.setOrientation(LinearLayout.HORIZONTAL);
        drawerHeader.setGravity(Gravity.CENTER_VERTICAL);
        drawerHeader.setBackgroundColor(COLOR_NAVY);
        drawerHeader.setPadding(dp(14), dp(9), dp(10), dp(9));

        TextView drawerTitle = new TextView(this);
        drawerTitle.setText("Yakut Canlı Sohbet");
        drawerTitle.setTextColor(Color.WHITE);
        drawerTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        drawerTitle.setTypeface(Typeface.DEFAULT_BOLD);
        drawerHeader.addView(drawerTitle, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button closeDrawerBtn = createPillButton("Kapat", COLOR_BLUE, Color.WHITE);
        closeDrawerBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        closeDrawerBtn.setPadding(dp(10), dp(4), dp(10), dp(4));
        closeDrawerBtn.setMinimumHeight(dp(30));
        closeDrawerBtn.setOnClickListener(v -> setChatDrawerOpen(false));
        drawerHeader.addView(closeDrawerBtn);
        chatDrawer.addView(drawerHeader);

        chatScroll = new ScrollView(this);
        chatScroll.setFillViewport(true);
        chatContainer = new LinearLayout(this);
        chatContainer.setOrientation(LinearLayout.VERTICAL);
        chatContainer.setPadding(dp(12), dp(8), dp(12), dp(12));
        chatScroll.addView(chatContainer, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        chatDrawer.addView(chatScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        int drawerHeight = Math.round(getResources().getDisplayMetrics().heightPixels * 0.46f);
        webArea.addView(chatDrawer, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, drawerHeight, Gravity.BOTTOM));

        root.addView(webArea, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // ---- Bottom Compact Native Yakut Voice Dock (Kumtaş Website Theme) ----
        LinearLayout dock = new LinearLayout(this);
        dock.setOrientation(LinearLayout.VERTICAL);
        dock.setBackgroundColor(COLOR_NAVY_DARK);
        dock.setPadding(dp(10), dp(7), dp(10), dp(8));
        dock.setElevation(dp(8));

        // Top subtle cyan accent hairline
        View divider = new View(this);
        divider.setBackgroundColor(0x5500D9FF);
        root.addView(divider, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));

        // Row 1: Status pill + subtitle + Listen Page + Chat toggle
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);

        statusBadge = new TextView(this);
        statusBadge.setText("HAZIRLANIYOR");
        statusBadge.setTextColor(Color.WHITE);
        statusBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        statusBadge.setTypeface(Typeface.DEFAULT_BOLD);
        statusBadge.setPadding(dp(7), dp(3), dp(7), dp(3));
        statusBadge.setBackground(roundedRect(COLOR_BLUE, dp(8), 0, 0));

        statusSubtitle = new TextView(this);
        statusSubtitle.setText("Yakut ses motoru başlatılıyor...");
        statusSubtitle.setTextColor(Color.WHITE);
        statusSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        statusSubtitle.setSingleLine(true);
        statusSubtitle.setEllipsize(TextUtils.TruncateAt.END);
        statusSubtitle.setPadding(dp(7), 0, dp(6), 0);

        Button btnListenPage = createPillButton("Dinle", COLOR_BLUE, Color.WHITE);
        btnListenPage.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        btnListenPage.setPadding(dp(9), dp(4), dp(9), dp(4));
        btnListenPage.setMinimumHeight(dp(28));
        btnListenPage.setOnClickListener(v -> {
            if (controller != null) controller.speakPageSummary(currentPageUrl);
        });

        btnChatToggle = createPillButton("Sohbet", 0xFF153860, COLOR_CYAN);
        btnChatToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        btnChatToggle.setPadding(dp(9), dp(4), dp(9), dp(4));
        btnChatToggle.setMinimumHeight(dp(28));
        btnChatToggle.setOnClickListener(v -> setChatDrawerOpen(!chatDrawerOpen));

        statusRow.addView(statusBadge);
        statusRow.addView(statusSubtitle, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams miniLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        miniLp.setMargins(dp(4), 0, 0, 0);
        statusRow.addView(btnListenPage, miniLp);
        statusRow.addView(btnChatToggle, miniLp);
        dock.addView(statusRow);

        // Thin mic level meter
        micLevelBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        micLevelBar.setMax(100);
        micLevelBar.setProgress(0);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            micLevelBar.setProgressTintList(ColorStateList.valueOf(COLOR_CYAN));
            micLevelBar.setProgressBackgroundTintList(ColorStateList.valueOf(0xFF132F52));
        }
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(4));
        barLp.setMargins(0, dp(5), 0, dp(4));
        dock.addView(micLevelBar, barLp);

        // Live heard / command row
        LinearLayout heardRow = new LinearLayout(this);
        heardRow.setOrientation(LinearLayout.HORIZONTAL);
        heardRow.setGravity(Gravity.CENTER_VERTICAL);

        liveHeardView = new TextView(this);
        liveHeardView.setText("Sesli komutlar: sus · dur · devam et · konuş");
        liveHeardView.setTextColor(COLOR_MUTED_LIGHT);
        liveHeardView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        liveHeardView.setSingleLine(true);
        liveHeardView.setEllipsize(TextUtils.TruncateAt.END);
        heardRow.addView(liveHeardView, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        commandBanner = new TextView(this);
        commandBanner.setVisibility(View.GONE);
        commandBanner.setTextColor(Color.WHITE);
        commandBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        commandBanner.setTypeface(Typeface.DEFAULT_BOLD);
        commandBanner.setPadding(dp(7), dp(2), dp(7), dp(2));
        commandBanner.setBackground(roundedRect(COLOR_GREEN, dp(6), 0, 0));
        heardRow.addView(commandBanner);

        LinearLayout.LayoutParams heardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        heardLp.setMargins(0, 0, 0, dp(6));
        dock.addView(heardRow, heardLp);

        // Row 2: 4 compact voice control buttons
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        Button btnPause = createPillButton("Sus / Dur", COLOR_ORANGE, Color.WHITE);
        Button btnResume = createPillButton("Devam Et", COLOR_GREEN, Color.WHITE);
        Button btnSpeak = createPillButton("Konuş", COLOR_BLUE, Color.WHITE);
        btnMicToggle = createPillButton("Mikrofon", 0xFF153860, Color.WHITE);

        btnPause.setOnClickListener(v -> controller.triggerPauseStop());
        btnResume.setOnClickListener(v -> controller.triggerResume());
        btnSpeak.setOnClickListener(v -> controller.triggerSpeak(""));
        btnMicToggle.setOnClickListener(v -> {
            if (controller.isListening()) {
                userStoppedMic = true;
                controller.stopSession();
            } else {
                userStoppedMic = false;
                ensureMicPermissionAndStart();
            }
        });

        btnRow.addView(btnPause, weightedBtnParams(0, dp(3)));
        btnRow.addView(btnResume, weightedBtnParams(dp(3), dp(3)));
        btnRow.addView(btnSpeak, weightedBtnParams(dp(3), dp(3)));
        btnRow.addView(btnMicToggle, weightedBtnParams(dp(3), 0));
        dock.addView(btnRow);

        root.addView(dock, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        setContentView(root);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void setupWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setSupportMultipleWindows(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        }

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request != null ? request.getUrl() : null;
                if (uri != null && isSiteHost(uri.getHost())) {
                    String path = uri.getPath();
                    if (path != null && (path.endsWith("/yakut-v9.js")
                            || path.endsWith("/yakut-gemini-voice.js")
                            || path.endsWith("/yakut-site-voice.js"))) {
                        // Native Android Yakut handles all voice, KWS, and Emel audio; never load web voice scripts.
                        return new WebResourceResponse(
                                "application/javascript",
                                "utf-8",
                                new ByteArrayInputStream("/* handled natively by Kumtas Yakut APK */\n".getBytes(StandardCharsets.UTF_8))
                        );
                    }
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request != null ? request.getUrl() : null;
                return handleUriNavigation(uri);
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                if (url != null) currentPageUrl = url;
                offlineBanner.setVisibility(View.GONE);
                webProgress.setVisibility(View.VISIBLE);
                webProgress.setProgress(15);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (url != null) currentPageUrl = url;
                webProgress.setVisibility(View.GONE);
                injectMobilePolish(view);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request != null && request.isForMainFrame()) {
                    webProgress.setVisibility(View.GONE);
                    offlineBanner.setVisibility(View.VISIBLE);
                }
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (newProgress >= 100) {
                    webProgress.setVisibility(View.GONE);
                } else {
                    webProgress.setVisibility(View.VISIBLE);
                    webProgress.setProgress(Math.max(10, newProgress));
                }
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                // Keep microphone exclusively owned by native AudioRecord + hardware AEC.
                if (request != null) {
                    request.deny();
                }
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
                // Handle window.open(..., '_blank') such as the website's WhatsApp quote form cleanly.
                WebView temp = new WebView(MainActivity.this);
                temp.setWebViewClient(new WebViewClient() {
                    @Override
                    public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                        Uri u = req != null ? req.getUrl() : null;
                        if (u != null) {
                            if (isTrustedSiteUri(u)) {
                                webView.loadUrl(u.toString());
                            } else {
                                openExternalUri(u);
                            }
                        }
                        v.destroy();
                        return true;
                    }
                });
                WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
                transport.setWebView(temp);
                resultMsg.sendToTarget();
                return true;
            }
        });
    }

    private void injectMobilePolish(WebView view) {
        String js = "(function(){"
                + "document.documentElement.classList.add('kumtas-android-web');"
                + "document.querySelectorAll('video').forEach(function(v){v.muted=true;v.defaultMuted=true;});"
                + "})();";
        view.evaluateJavascript(js, null);
    }

    private boolean handleUriNavigation(Uri uri) {
        if (uri == null) return false;
        if (isTrustedSiteUri(uri)) {
            return false; // load inside WebView
        }
        openExternalUri(uri);
        return true;
    }

    private void navigateWebsitePage(String pagePath) {
        if (pagePath == null || pagePath.trim().isEmpty()) return;
        String clean = pagePath.trim();
        while (clean.startsWith("/")) clean = clean.substring(1);
        String targetUrl = SITE_BASE + clean;
        if (currentPageUrl != null && currentPageUrl.startsWith(targetUrl)) {
            return;
        }
        currentPageUrl = targetUrl;
        setChatDrawerOpen(false);
        webView.loadUrl(targetUrl);
    }

    private boolean isTrustedSiteUri(Uri uri) {
        if (uri == null) return false;
        String scheme = uri.getScheme();
        if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) return false;
        return isSiteHost(uri.getHost());
    }

    private boolean isSiteHost(String host) {
        if (host == null) return false;
        return SITE_HOST.equalsIgnoreCase(host) || ("www." + SITE_HOST).equalsIgnoreCase(host);
    }

    private void openExternalUri(Uri uri) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception ignored) {}
    }

    private void setChatDrawerOpen(boolean open) {
        chatDrawerOpen = open;
        chatDrawer.setVisibility(open ? View.VISIBLE : View.GONE);
        btnChatToggle.setText(open ? "Siteye Dön" : "Sohbet");
        btnChatToggle.setBackground(roundedRect(open ? COLOR_ORANGE : 0xFF153860, dp(8), 0, 0));
        btnChatToggle.setTextColor(open ? Color.WHITE : COLOR_CYAN);
        if (open) {
            chatScroll.post(() -> chatScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private void renderState(ConversationController.State state, String subtitle) {
        statusSubtitle.setText(subtitle);
        switch (state) {
            case IDLE_LISTENING:
                statusBadge.setText("DİNLİYOR");
                statusBadge.setBackground(roundedRect(COLOR_GREEN, dp(8), 0, 0));
                btnMicToggle.setText("Mikrofon");
                btnMicToggle.setBackground(roundedRect(0xFF153860, dp(10), 0, 0));
                break;
            case SPEAKING:
                statusBadge.setText("KONUŞUYOR");
                statusBadge.setBackground(roundedRect(COLOR_BLUE, dp(8), 0, 0));
                btnMicToggle.setText("Mikrofon");
                btnMicToggle.setBackground(roundedRect(0xFF153860, dp(10), 0, 0));
                break;
            case PAUSED_MUTED:
                statusBadge.setText("DURDU");
                statusBadge.setBackground(roundedRect(COLOR_ORANGE, dp(8), 0, 0));
                btnMicToggle.setText("Mikrofon");
                btnMicToggle.setBackground(roundedRect(0xFF153860, dp(10), 0, 0));
                break;
            case THINKING:
                statusBadge.setText("DÜŞÜNÜYOR");
                statusBadge.setBackground(roundedRect(0xFF475569, dp(8), 0, 0));
                break;
            case STOPPED:
                statusBadge.setText("KAPALI");
                statusBadge.setBackground(roundedRect(COLOR_RED, dp(8), 0, 0));
                micLevelBar.setProgress(0);
                btnMicToggle.setText("Başlat");
                btnMicToggle.setBackground(roundedRect(COLOR_GREEN, dp(10), 0, 0));
                break;
            default:
                statusBadge.setText("HAZIRLANIYOR");
                statusBadge.setBackground(roundedRect(COLOR_BLUE, dp(8), 0, 0));
                break;
        }
    }

    private void showCommandBanner(String message) {
        if (clearBannerRunnable != null) {
            uiHandler.removeCallbacks(clearBannerRunnable);
        }
        commandBanner.setText(message);
        commandBanner.setVisibility(View.VISIBLE);
        clearBannerRunnable = () -> commandBanner.setVisibility(View.GONE);
        uiHandler.postDelayed(clearBannerRunnable, 2000);
    }

    private void appendChatBubble(boolean fromUser, String text) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(fromUser ? Gravity.END : Gravity.START);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.setMargins(0, dp(4), 0, dp(4));

        TextView bubble = new TextView(this);
        bubble.setText((fromUser ? "Siz: " : "Yakut: ") + text);
        bubble.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        bubble.setPadding(dp(11), dp(8), dp(11), dp(8));
        bubble.setMaxWidth(Math.round(getResources().getDisplayMetrics().widthPixels * 0.84f));
        if (fromUser) {
            bubble.setTextColor(Color.WHITE);
            bubble.setBackground(roundedRect(COLOR_BLUE, dp(14), 0, 0));
        } else {
            bubble.setTextColor(0xFF06182C);
            bubble.setBackground(roundedRect(Color.WHITE, dp(14), dp(1), 0xFFD4E1F0));
        }

        row.addView(bubble);
        chatContainer.addView(row, rowLp);

        while (chatContainer.getChildCount() > 60) {
            chatContainer.removeViewAt(0);
        }
        if (chatDrawerOpen) {
            chatScroll.post(() -> chatScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private void ensureMicPermissionAndStart() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            controller.startSession();
        } else if (!permissionInFlight) {
            permissionInFlight = true;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO);
        }
    }

    @Override
    public void onBackPressed() {
        if (chatDrawerOpen) {
            setChatDrawerOpen(false);
            return;
        }
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
            return;
        }
        super.onBackPressed();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RECORD_AUDIO) {
            permissionInFlight = false;
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                userStoppedMic = false;
                controller.startSession();
            } else {
                renderState(ConversationController.State.STOPPED, "Sesli sohbet için mikrofon izni gerekli");
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) webView.onResume();
        if (!permissionInFlight && !userStoppedMic
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                && controller != null && !controller.isListening()) {
            controller.startSession();
        }
    }

    @Override
    protected void onPause() {
        if (webView != null) webView.onPause();
        if (!permissionInFlight && controller != null) {
            controller.stopSession();
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (controller != null) {
            controller.release();
        }
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    private Button createPillButton(String text, int bgColor, int textColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(textColor);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setPadding(dp(6), dp(8), dp(6), dp(8));
        b.setMinHeight(0);
        b.setMinimumHeight(dp(38));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setBackground(roundedRect(bgColor, dp(10), 0, 0));
        return b;
    }

    private LinearLayout.LayoutParams weightedBtnParams(int leftMargin, int rightMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(leftMargin, 0, rightMargin, 0);
        return lp;
    }

    private GradientDrawable roundedRect(int fillColor, int radiusPx, int strokeWidthPx, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(radiusPx);
        if (strokeWidthPx > 0) {
            d.setStroke(strokeWidthPx, strokeColor);
        }
        return d;
    }

    private GradientDrawable topRoundedRect(int fillColor, int radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadii(new float[]{radiusPx, radiusPx, radiusPx, radiusPx, 0, 0, 0, 0});
        return d;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
