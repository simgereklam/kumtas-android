package tr.com.kumtas.yakut;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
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
import android.os.SystemClock;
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
import java.util.regex.Pattern;

/**
 * Kumtaş İnşaat | Yakut v12.1 — Exact Original Kumtaş Website + Native Full-Duplex Voice Dock.
 *
 * - Renders the exact live Kumtaş website (https://xn--kentseldnm-lcb7ea99k.com.tr/) inside a
 *   full-screen WebView while blocking only competing web voice scripts (/yakut-*.js) so the
 *   microphone stays 100% owned by native Android HW-DSP AEC + 154ms Silero VAD barge-in.
 * - Voice page navigation is disabled: the website stays on whichever page the user navigates to,
 *   while Yakut answers any question naturally (with instant mid-speech interruption & resume).
 */
public class MainActivity extends Activity {
    private static final int REQ_RECORD_AUDIO = 101;

    private static final String SITE_HOST = "xn--kentseldnm-lcb7ea99k.com.tr";
    private static final String SITE_BASE = "https://" + SITE_HOST + "/";
    private static final Pattern WEB_YAKUT_JS = Pattern.compile(".*/yakut-[^/]+\\.js$", Pattern.CASE_INSENSITIVE);

    private static final int COLOR_NAVY_DARK = 0xFF06182C;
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
    private TextView diagView;
    private TextView commandBanner;
    private Button btnChatToggle;
    private Button btnMicToggle;

    private String currentPageUrl = SITE_BASE;
    private boolean chatDrawerOpen = false;
    private boolean permissionInFlight = false;
    private boolean userStoppedMic = false;
    private Runnable clearBannerRunnable;

    private int lastMeterProgress = -1;
    private long lastMeterUiMs = 0L;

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
                long now = SystemClock.elapsedRealtime();
                if (Math.abs(progress - lastMeterProgress) < 3 && (now - lastMeterUiMs) < 120L) {
                    return;
                }
                lastMeterProgress = progress;
                lastMeterUiMs = now;
                uiHandler.post(() -> micLevelBar.setProgress(progress));
            }

            @Override
            public void onPartialHeard(String partialText) {
                uiHandler.post(() -> {
                    if (partialText == null || partialText.trim().isEmpty()) {
                        liveHeardView.setText("Yakut v12.1 · Konuşarak araya girin, soru sorun veya \"devam et\" deyin");
                        liveHeardView.setTextColor(COLOR_MUTED_LIGHT);
                    } else {
                        liveHeardView.setText("Duyulan: " + partialText);
                        liveHeardView.setTextColor(Color.WHITE);
                    }
                });
            }

            @Override
            public void onDiagnostics(String diagLine) {
                if (diagLine == null) return;
                uiHandler.post(() -> diagView.setText(diagLine));
            }

            @Override
            public void onCommandTriggered(String commandLabel) {
                uiHandler.post(() -> showCommandBanner(commandLabel));
            }

            @Override
            public void onChatMessage(boolean fromUser, String text) {
                uiHandler.post(() -> appendChatBubble(fromUser, text));
            }

            @Override
            public void onNavigatePage(String pagePath) {
                // Intentionally disabled: user navigates the original website manually.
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
        root.setBackgroundColor(Color.WHITE);
        root.setFitsSystemWindows(true);

        // ---- Main Area: 100% Original Live Kumtaş Website + Optional Slide-Up Chat Transcript ----
        FrameLayout contentHost = new FrameLayout(this);

        webView = new WebView(this);
        contentHost.addView(webView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        webProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        webProgress.setMax(100);
        webProgress.setProgress(0);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            webProgress.setProgressTintList(ColorStateList.valueOf(COLOR_CYAN));
            webProgress.setProgressBackgroundTintList(ColorStateList.valueOf(0x22000000));
        }
        contentHost.addView(webProgress, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(3), Gravity.TOP));

        // Offline retry banner (only shown if website fails to load)
        offlineBanner = new LinearLayout(this);
        offlineBanner.setOrientation(LinearLayout.VERTICAL);
        offlineBanner.setGravity(Gravity.CENTER);
        offlineBanner.setBackgroundColor(0xF506182C);
        offlineBanner.setPadding(dp(24), dp(24), dp(24), dp(24));
        offlineBanner.setVisibility(View.GONE);

        TextView offlineMsg = new TextView(this);
        offlineMsg.setText("Kumtaş web sitesine bağlanılamadı.\nİnternet bağlantınızı kontrol edip tekrar deneyin.");
        offlineMsg.setTextColor(Color.WHITE);
        offlineMsg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        offlineMsg.setGravity(Gravity.CENTER);
        offlineBanner.addView(offlineMsg);

        Button btnRetry = createPillButton("Tekrar Yükle", COLOR_BLUE, Color.WHITE);
        btnRetry.setPadding(dp(18), dp(10), dp(18), dp(10));
        btnRetry.setOnClickListener(v -> {
            offlineBanner.setVisibility(View.GONE);
            webView.loadUrl(currentPageUrl != null ? currentPageUrl : SITE_BASE);
        });
        LinearLayout.LayoutParams retryLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        retryLp.setMargins(0, dp(14), 0, 0);
        offlineBanner.addView(btnRetry, retryLp);
        contentHost.addView(offlineBanner, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Optional collapsible Chat Transcript Drawer over the website
        chatDrawer = new LinearLayout(this);
        chatDrawer.setOrientation(LinearLayout.VERTICAL);
        chatDrawer.setBackground(topRoundedRect(0xF6F3F6FA, dp(16)));
        chatDrawer.setVisibility(View.GONE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            chatDrawer.setElevation(dp(10));
        }

        LinearLayout drawerHead = new LinearLayout(this);
        drawerHead.setOrientation(LinearLayout.HORIZONTAL);
        drawerHead.setGravity(Gravity.CENTER_VERTICAL);
        drawerHead.setBackgroundColor(COLOR_NAVY_DARK);
        drawerHead.setPadding(dp(12), dp(8), dp(12), dp(8));

        TextView drawerTitle = new TextView(this);
        drawerTitle.setText("Yakut Sohbet Geçmişi");
        drawerTitle.setTextColor(Color.WHITE);
        drawerTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        drawerTitle.setTypeface(Typeface.DEFAULT_BOLD);
        drawerHead.addView(drawerTitle, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button btnCloseDrawer = createPillButton("Siteye Dön", COLOR_ORANGE, Color.WHITE);
        btnCloseDrawer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        btnCloseDrawer.setPadding(dp(10), dp(4), dp(10), dp(4));
        btnCloseDrawer.setMinimumHeight(dp(28));
        btnCloseDrawer.setOnClickListener(v -> setChatDrawerOpen(false));
        drawerHead.addView(btnCloseDrawer);
        chatDrawer.addView(drawerHead);

        chatScroll = new ScrollView(this);
        chatScroll.setFillViewport(true);
        chatContainer = new LinearLayout(this);
        chatContainer.setOrientation(LinearLayout.VERTICAL);
        chatContainer.setPadding(dp(12), dp(10), dp(12), dp(14));
        chatScroll.addView(chatContainer, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        chatDrawer.addView(chatScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        FrameLayout.LayoutParams drawerLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        drawerLp.topMargin = dp(64);
        contentHost.addView(chatDrawer, drawerLp);

        root.addView(contentHost, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Subtle cyan accent line above native voice dock
        View divider = new View(this);
        divider.setBackgroundColor(0x5500D9FF);
        root.addView(divider, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));

        // ---- Compact Persistent Native Yakut v12.1 Voice Dock ----
        LinearLayout dock = new LinearLayout(this);
        dock.setOrientation(LinearLayout.VERTICAL);
        dock.setBackgroundColor(COLOR_NAVY_DARK);
        dock.setPadding(dp(10), dp(6), dp(10), dp(7));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            dock.setElevation(dp(8));
        }

        // Row 1: Status badge + subtitle + Dinle + Sohbet + DSP toggle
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
        statusSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        statusSubtitle.setSingleLine(true);
        statusSubtitle.setEllipsize(TextUtils.TruncateAt.END);
        statusSubtitle.setPadding(dp(6), 0, dp(4), 0);

        Button btnListenPage = createPillButton("Dinle", COLOR_BLUE, Color.WHITE);
        btnListenPage.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        btnListenPage.setPadding(dp(8), dp(3), dp(8), dp(3));
        btnListenPage.setMinimumHeight(dp(26));
        btnListenPage.setOnClickListener(v -> {
            if (controller != null) controller.speakPageSummary(currentPageUrl);
        });

        btnChatToggle = createPillButton("Sohbet", 0xFF153860, COLOR_CYAN);
        btnChatToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        btnChatToggle.setPadding(dp(8), dp(3), dp(8), dp(3));
        btnChatToggle.setMinimumHeight(dp(26));
        btnChatToggle.setOnClickListener(v -> setChatDrawerOpen(!chatDrawerOpen));

        Button btnDspToggle = createPillButton("DSP", COLOR_GREEN, Color.WHITE);
        btnDspToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        btnDspToggle.setPadding(dp(7), dp(3), dp(7), dp(3));
        btnDspToggle.setMinimumHeight(dp(26));
        btnDspToggle.setOnClickListener(v -> {
            if (controller == null) return;
            boolean next = !controller.isHardwareDspMode();
            controller.setHardwareDspMode(next);
            setVolumeControlStream(next ? AudioManager.STREAM_VOICE_CALL : AudioManager.STREAM_MUSIC);
            btnDspToggle.setText(next ? "DSP" : "Medya");
            btnDspToggle.setBackground(roundedRect(next ? COLOR_GREEN : 0xFF334E6E, dp(8), 0, 0));
        });

        statusRow.addView(statusBadge);
        statusRow.addView(statusSubtitle, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams miniLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        miniLp.setMargins(dp(4), 0, 0, 0);
        statusRow.addView(btnListenPage, miniLp);
        statusRow.addView(btnChatToggle, miniLp);
        statusRow.addView(btnDspToggle, miniLp);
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
                LinearLayout.LayoutParams.MATCH_PARENT, dp(3));
        barLp.setMargins(0, dp(4), 0, dp(3));
        dock.addView(micLevelBar, barLp);

        // Live heard / command banner row
        LinearLayout heardRow = new LinearLayout(this);
        heardRow.setOrientation(LinearLayout.HORIZONTAL);
        heardRow.setGravity(Gravity.CENTER_VERTICAL);

        liveHeardView = new TextView(this);
        liveHeardView.setText("Yakut v12.1 · Konuşarak araya girin, soru sorun veya \"devam et\" deyin");
        liveHeardView.setTextColor(COLOR_MUTED_LIGHT);
        liveHeardView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        liveHeardView.setSingleLine(true);
        liveHeardView.setEllipsize(TextUtils.TruncateAt.END);
        heardRow.addView(liveHeardView, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        commandBanner = new TextView(this);
        commandBanner.setVisibility(View.GONE);
        commandBanner.setTextColor(Color.WHITE);
        commandBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        commandBanner.setTypeface(Typeface.DEFAULT_BOLD);
        commandBanner.setPadding(dp(7), dp(2), dp(7), dp(2));
        commandBanner.setBackground(roundedRect(COLOR_GREEN, dp(6), 0, 0));
        heardRow.addView(commandBanner);

        LinearLayout.LayoutParams heardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        heardLp.setMargins(0, 0, 0, dp(2));
        dock.addView(heardRow, heardLp);

        diagView = new TextView(this);
        diagView.setText("Tanı: Ses motoru başlatılıyor...");
        diagView.setTextColor(0xFF7DD3FC);
        diagView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        diagView.setTypeface(Typeface.MONOSPACE);
        diagView.setSingleLine(true);
        diagView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams diagLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        diagLp.setMargins(0, 0, 0, dp(5));
        dock.addView(diagView, diagLp);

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
                    if (path != null && WEB_YAKUT_JS.matcher(path).matches()) {
                        // Native Android Yakut owns microphone, HW-DSP AEC, Silero VAD, and Emel audio exclusively.
                        return new WebResourceResponse(
                                "application/javascript",
                                "utf-8",
                                new ByteArrayInputStream("/* handled natively by Kumtas Yakut v12.1 APK */\n".getBytes(StandardCharsets.UTF_8))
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
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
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
                // Keep microphone exclusively owned by native AudioRecord + Qualcomm HW-AEC.
                if (request != null) {
                    request.deny();
                }
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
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
        btnChatToggle.setText(open ? "Site" : "Sohbet");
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
                boolean standby = subtitle != null && subtitle.startsWith("Bekliyorum");
                statusBadge.setText(standby ? "BEKLİYOR" : "DİNLİYOR");
                statusBadge.setBackground(roundedRect(standby ? 0xFF0E6BA8 : COLOR_GREEN, dp(8), 0, 0));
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
            bubble.setTextColor(COLOR_NAVY_DARK);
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
            controller = null;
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
        b.setPadding(dp(6), dp(7), dp(6), dp(7));
        b.setMinHeight(0);
        b.setMinimumHeight(dp(36));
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
