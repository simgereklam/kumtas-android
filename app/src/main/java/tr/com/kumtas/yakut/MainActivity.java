package tr.com.kumtas.yakut;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ServiceWorkerClient;
import android.webkit.ServiceWorkerController;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Kumtaş İnşaat | Yakut v14.0 — Native 60fps Hardware Hero Video + Persistent App Shell + Exact v12.9 Voice Engine.
 *
 * - Native Android TextureView + MediaPlayer plays bundled assets/yakut-3d/hero-video.mp4 at 60fps silent
 *   hardware acceleration directly behind a transparent WebView (100% immune to WebView <video> bugs!).
 * - Loads app-shell.html via loadDataWithBaseURL (100% immune to stale ServiceWorkers) + blocks kumtas-fresh-sw.js.
 * - Keeps 3D animated Yakut loaded ONCE across every page; restores exact user-confirmed v12.9 voice engine.
 */
public class MainActivity extends Activity {
    private static final int REQ_RECORD_AUDIO = 101;

    private static final String SITE_HOST = "xn--kentseldnm-lcb7ea99k.com.tr";
    private static final String SITE_BASE = "https://" + SITE_HOST + "/";
    private static final String APK_ASSET_PREFIX = "/__kumtas_apk_assets/";
    private static final Pattern WEB_YAKUT_JS = Pattern.compile(".*/(?:yakut-[^/]+|kumtas-fresh-sw)\\.js$", Pattern.CASE_INSENSITIVE);

    private static final int COLOR_NAVY_DARK = 0xFF06182C;
    private static final int COLOR_NAVY_GLASS = 0xEE06182C;
    private static final int COLOR_BLUE = 0xFF0755A6;
    private static final int COLOR_CYAN = 0xFF00D9FF;
    private static final int COLOR_ORANGE = 0xFFFF6B00;
    private static final int COLOR_GREEN = 0xFF18B75F;
    private static final int COLOR_RED = 0xFFDC2626;
    private static final int COLOR_SLATE = 0xFF475569;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private ConversationController controller;

    private ImageView heroPosterView;
    private TextureView heroVideoView;
    private ImageView heroNativeLogoView;
    private boolean webShellCommitted = false;
    private MediaPlayer heroVideoPlayer;
    private Surface heroVideoSurface;
    private int heroVideoW = 0;
    private int heroVideoH = 0;

    private WebView webView;
    private ProgressBar webProgress;
    private LinearLayout offlineBanner;

    // Floating mobile Yakut UI (bottom-left pill + auto-hiding caption + collapsible chat sheet)
    private LinearLayout floatingYakutPill;
    private View yakutStatusDot;
    private TextView yakutPillLabel;
    private TextView floatingCaption;

    private LinearLayout chatSheet;
    private ScrollView chatScroll;
    private LinearLayout chatContainer;
    private TextView sheetSubtitle;
    private TextView sheetDiag;
    private Button btnSheetMic;

    private String currentPageUrl = SITE_BASE;
    private boolean shellOnHome = true;
    private boolean chatSheetOpen = false;
    private boolean webMenuOpen = false;
    private boolean permissionInFlight = false;
    private boolean userStoppedMic = false;
    private Runnable hideCaptionRunnable;
    private String lastYakut3dState = "listening";
    private long lastYakut3dAmpPushMs = 0L;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setVolumeControlStream(AudioManager.STREAM_VOICE_CALL);
        styleSystemBars();
        buildUi();
        setupWebView();

        // Load persistent UI shell + 3D Yakut FIRST so frame 1 paints with zero voice-init stall!
        loadPersistentShell();
        uiHandler.post(this::initVoiceControllerAndStart);
    }

    private void initVoiceControllerAndStart() {
        if (isFinishing() || isDestroyed() || controller != null) return;
        controller = new ConversationController(this, new ConversationController.UiCallbacks() {
            @Override
            public void onStateChanged(ConversationController.State state, String subtitle) {
                uiHandler.post(() -> renderState(state, subtitle));
            }

            @Override
            public void onMicLevel(float level01) {
                float scale = 1.0f + Math.min(0.35f, level01 * 0.45f);
                uiHandler.post(() -> {
                    if (yakutStatusDot != null) {
                        yakutStatusDot.setScaleX(scale);
                        yakutStatusDot.setScaleY(scale);
                    }
                });
            }

            @Override
            public void onSpeakerLevel(float level01) {
                long now = SystemClock.elapsedRealtime();
                if (level01 <= 0.001f || now - lastYakut3dAmpPushMs >= 55L) {
                    lastYakut3dAmpPushMs = now;
                    uiHandler.post(() -> pushNativeYakut3d(null, level01));
                }
            }

            @Override
            public void onPartialHeard(String partialText) {
                uiHandler.post(() -> {
                    if (partialText != null && !partialText.trim().isEmpty()) {
                        showFloatingCaption(partialText.trim(), 2800L);
                    }
                });
            }

            @Override
            public void onDiagnostics(String diagLine) {
                uiHandler.post(() -> {
                    if (sheetDiag != null && diagLine != null) {
                        sheetDiag.setText(diagLine);
                    }
                });
            }

            @Override
            public void onCommandTriggered(String commandLabel) {
                uiHandler.post(() -> showFloatingCaption(commandLabel, 2000L));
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
                uiHandler.post(() -> showFloatingCaption(message, 3200L));
            }
        });
        ensureMicPermissionAndStart();
    }

    private void loadPersistentShell() {
        try (InputStream is = getAssets().open("yakut-3d/app-shell.html");
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            String html = bos.toString("UTF-8");
            shellOnHome = true;
            webShellCommitted = false;
            updateHeroVideoVisibility();
            webView.loadDataWithBaseURL(SITE_BASE, html, "text/html", "utf-8", null);
        } catch (IOException e) {
            Log.e("YakutWebView", "Failed to load app-shell.html from assets: " + e.getMessage(), e);
        }
    }

    private void startNativeHeroVideo(SurfaceTexture surfaceTexture, int viewW, int viewH) {
        releaseNativeHeroVideo();
        try {
            heroVideoSurface = new Surface(surfaceTexture);
            AssetFileDescriptor afd = getAssets().openFd("yakut-3d/hero-video.mp4");
            MediaPlayer mp = new MediaPlayer();
            mp.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
            afd.close();
            mp.setSurface(heroVideoSurface);
            mp.setVolume(0f, 0f);
            mp.setLooping(true);
            mp.setOnVideoSizeChangedListener((player, width, height) -> {
                heroVideoW = width;
                heroVideoH = height;
                uiHandler.post(() -> applyHeroVideoCenterCrop(
                        heroVideoView != null ? heroVideoView.getWidth() : viewW,
                        heroVideoView != null ? heroVideoView.getHeight() : viewH));
            });
            mp.setOnPreparedListener(player -> {
                heroVideoW = player.getVideoWidth();
                heroVideoH = player.getVideoHeight();
                uiHandler.post(() -> {
                    applyHeroVideoCenterCrop(
                            heroVideoView != null ? heroVideoView.getWidth() : viewW,
                            heroVideoView != null ? heroVideoView.getHeight() : viewH);
                    if (shellOnHome) {
                        try { player.start(); } catch (Throwable ignored) {}
                    }
                });
            });
            mp.setOnErrorListener((player, what, extra) -> {
                Log.w("YakutHeroVideo", "MediaPlayer error what=" + what + " extra=" + extra);
                return true;
            });
            mp.prepareAsync();
            heroVideoPlayer = mp;
        } catch (Throwable t) {
            Log.e("YakutHeroVideo", "startNativeHeroVideo failed: " + t.getMessage(), t);
        }
    }

    private void applyHeroVideoCenterCrop(int viewW, int viewH) {
        if (heroVideoView == null || viewW <= 0 || viewH <= 0 || heroVideoW <= 0 || heroVideoH <= 0) return;
        float viewRatio = (float) viewW / (float) viewH;
        float videoRatio = (float) heroVideoW / (float) heroVideoH;
        float scaleX = 1f;
        float scaleY = 1f;
        if (videoRatio > viewRatio) {
            scaleX = videoRatio / viewRatio;
        } else {
            scaleY = viewRatio / videoRatio;
        }
        Matrix m = new Matrix();
        m.setScale(scaleX, scaleY, viewW * 0.5f, viewH * 0.5f);
        heroVideoView.setTransform(m);
    }

    private void updateHeroVideoVisibility() {
        int vis = shellOnHome ? View.VISIBLE : View.GONE;
        if (heroPosterView != null) heroPosterView.setVisibility(vis);
        if (heroVideoView != null) heroVideoView.setVisibility(vis);
        if (heroNativeLogoView != null) {
            heroNativeLogoView.setVisibility((shellOnHome && !webShellCommitted) ? View.VISIBLE : View.GONE);
        }
        if (heroVideoPlayer != null) {
            try {
                if (shellOnHome) {
                    if (!heroVideoPlayer.isPlaying()) heroVideoPlayer.start();
                } else {
                    if (heroVideoPlayer.isPlaying()) heroVideoPlayer.pause();
                }
            } catch (Throwable ignored) {}
        }
    }

    private void releaseNativeHeroVideo() {
        if (heroVideoPlayer != null) {
            try { heroVideoPlayer.stop(); } catch (Throwable ignored) {}
            try { heroVideoPlayer.release(); } catch (Throwable ignored) {}
            heroVideoPlayer = null;
        }
        if (heroVideoSurface != null) {
            try { heroVideoSurface.release(); } catch (Throwable ignored) {}
            heroVideoSurface = null;
        }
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
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF041936);
        root.setFitsSystemWindows(true);

        // 0A. Instant Native Hero Video Poster (never blank while MediaPlayer prepares frame 1)
        heroPosterView = new ImageView(this);
        heroPosterView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        try (InputStream pis = getAssets().open("yakut-3d/hero-poster.jpg")) {
            Bitmap posterBmp = BitmapFactory.decodeStream(pis);
            if (posterBmp != null) {
                heroPosterView.setImageBitmap(posterBmp);
            }
        } catch (Throwable ignored) {}
        FrameLayout.LayoutParams heroBgLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        heroBgLp.topMargin = dp(66);
        root.addView(heroPosterView, heroBgLp);

        // 0B. 100% Native 60fps Hardware TextureView + MediaPlayer Hero Video (zero WebView <video> bugs!)
        heroVideoView = new TextureView(this);
        heroVideoView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
                startNativeHeroVideo(surface, width, height);
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
                applyHeroVideoCenterCrop(width, height);
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
                releaseNativeHeroVideo();
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture surface) {}
        });
        FrameLayout.LayoutParams heroVidLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        heroVidLp.topMargin = dp(66);
        root.addView(heroVideoView, heroVidLp);

        // 0C. 0ms Frame-1 Native Homepage Logo (rendered from unchanged SVG, auto-hidden on WebView commit)
        try (InputStream lis = getAssets().open("yakut-3d/native-logo.png")) {
            Bitmap logoBmp = BitmapFactory.decodeStream(lis);
            if (logoBmp != null) {
                heroNativeLogoView = new ImageView(this);
                heroNativeLogoView.setScaleType(ImageView.ScaleType.FIT_CENTER);
                heroNativeLogoView.setImageBitmap(logoBmp);
                int screenW = getResources().getDisplayMetrics().widthPixels;
                int screenH = getResources().getDisplayMetrics().heightPixels;
                int logoW = Math.min(Math.round(screenW * 0.78f), dp(358));
                int logoH = Math.min(Math.round(logoW * (790f / 852f)), Math.round(screenH * 0.41f));
                FrameLayout.LayoutParams logoLp = new FrameLayout.LayoutParams(
                        logoW, logoH, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
                logoLp.topMargin = dp(66) + Math.round(screenH * 0.055f) + dp(14);
                root.addView(heroNativeLogoView, logoLp);
            }
        } catch (Throwable ignored) {}

        // 1. Transparent Persistent Shell WebView (header + centered big logo + 3D Yakut + subpages)
        webView = new WebView(this);
        webView.setBackgroundColor(Color.TRANSPARENT);
        root.addView(webView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Subtle 2dp top loading progress line
        webProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        webProgress.setMax(100);
        webProgress.setProgress(0);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            webProgress.setProgressTintList(ColorStateList.valueOf(COLOR_CYAN));
            webProgress.setProgressBackgroundTintList(ColorStateList.valueOf(0x18000000));
        }
        root.addView(webProgress, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(2), Gravity.TOP));

        // 2. Offline retry screen (hidden unless website fails to load)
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
        btnRetry.setPadding(dp(20), dp(10), dp(20), dp(10));
        btnRetry.setOnClickListener(v -> {
            offlineBanner.setVisibility(View.GONE);
            loadPersistentShell();
        });
        LinearLayout.LayoutParams retryLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        retryLp.setMargins(0, dp(14), 0, 0);
        offlineBanner.addView(btnRetry, retryLp);
        root.addView(offlineBanner, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 3. Auto-fading floating caption toast (bottom-right above WhatsApp so top header & 3D Yakut stay unobstructed)
        floatingCaption = new TextView(this);
        floatingCaption.setTextColor(Color.WHITE);
        floatingCaption.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        floatingCaption.setTypeface(Typeface.DEFAULT_BOLD);
        floatingCaption.setPadding(dp(11), dp(6), dp(11), dp(6));
        floatingCaption.setMaxWidth(Math.round(getResources().getDisplayMetrics().widthPixels * 0.54f));
        floatingCaption.setSingleLine(true);
        floatingCaption.setEllipsize(TextUtils.TruncateAt.END);
        floatingCaption.setBackground(roundedRect(0xE806182C, dp(16), dp(1), 0x6600D9FF));
        floatingCaption.setVisibility(View.GONE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            floatingCaption.setElevation(dp(8));
        }
        FrameLayout.LayoutParams capLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.END);
        capLp.setMargins(dp(16), 0, dp(16), dp(72));
        root.addView(floatingCaption, capLp);

        // 4. Sleek Floating Yakut Pill (bottom-left — symmetrical opposite of website's bottom-right WhatsApp button!)
        floatingYakutPill = new LinearLayout(this);
        floatingYakutPill.setOrientation(LinearLayout.HORIZONTAL);
        floatingYakutPill.setGravity(Gravity.CENTER_VERTICAL);
        floatingYakutPill.setPadding(dp(14), dp(11), dp(16), dp(11));
        floatingYakutPill.setBackground(roundedRect(COLOR_NAVY_GLASS, dp(28), dp(2), COLOR_CYAN));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            floatingYakutPill.setElevation(dp(10));
        }

        yakutStatusDot = new View(this);
        yakutStatusDot.setBackground(circle(COLOR_CYAN));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(11), dp(11));
        dotLp.setMargins(0, 0, dp(9), 0);
        floatingYakutPill.addView(yakutStatusDot, dotLp);

        yakutPillLabel = new TextView(this);
        yakutPillLabel.setText("Yakut");
        yakutPillLabel.setTextColor(Color.WHITE);
        yakutPillLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        yakutPillLabel.setTypeface(Typeface.DEFAULT_BOLD);
        floatingYakutPill.addView(yakutPillLabel);

        floatingYakutPill.setOnClickListener(v -> setChatSheetOpen(true));

        FrameLayout.LayoutParams pillLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.START);
        pillLp.setMargins(dp(16), 0, 0, dp(18));
        root.addView(floatingYakutPill, pillLp);

        // 5. Sleek Floating Yakut Sohbet Bottom Sheet (opened only when user taps Yakut pill or says "Sohbet")
        chatSheet = new LinearLayout(this);
        chatSheet.setOrientation(LinearLayout.VERTICAL);
        chatSheet.setBackground(topRoundedRect(0xFAF3F6FA, dp(20)));
        chatSheet.setVisibility(View.GONE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            chatSheet.setElevation(dp(16));
        }

        LinearLayout sheetHead = new LinearLayout(this);
        sheetHead.setOrientation(LinearLayout.HORIZONTAL);
        sheetHead.setGravity(Gravity.CENTER_VERTICAL);
        sheetHead.setBackground(topRoundedRect(COLOR_NAVY_DARK, dp(20)));
        sheetHead.setPadding(dp(14), dp(11), dp(12), dp(11));

        LinearLayout headTitles = new LinearLayout(this);
        headTitles.setOrientation(LinearLayout.VERTICAL);

        TextView sheetTitle = new TextView(this);
        sheetTitle.setText("Yakut Sesli Asistan · v14.3 (v1.3 Ses)");
        sheetTitle.setTextColor(Color.WHITE);
        sheetTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        sheetTitle.setTypeface(Typeface.DEFAULT_BOLD);
        headTitles.addView(sheetTitle);

        sheetSubtitle = new TextView(this);
        sheetSubtitle.setText("Sizi dinliyorum — konuşarak araya girebilirsiniz");
        sheetSubtitle.setTextColor(0xFFB8CCE0);
        sheetSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        sheetSubtitle.setSingleLine(true);
        sheetSubtitle.setEllipsize(TextUtils.TruncateAt.END);
        headTitles.addView(sheetSubtitle);

        sheetDiag = new TextView(this);
        sheetDiag.setText("v1.3 DSP (HW-AEC) + Silero VAD hazırlanıyor...");
        sheetDiag.setTextColor(0xFF7DD3FC);
        sheetDiag.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        sheetDiag.setSingleLine(true);
        sheetDiag.setEllipsize(TextUtils.TruncateAt.END);
        headTitles.addView(sheetDiag);

        sheetHead.addView(headTitles, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        btnSheetMic = createPillButton("Mikrofon Açık", COLOR_GREEN, Color.WHITE);
        btnSheetMic.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        btnSheetMic.setPadding(dp(10), dp(5), dp(10), dp(5));
        btnSheetMic.setMinimumHeight(dp(30));
        btnSheetMic.setOnClickListener(v -> {
            if (controller == null) return;
            if (controller.isListening()) {
                userStoppedMic = true;
                controller.stopSession();
            } else {
                userStoppedMic = false;
                ensureMicPermissionAndStart();
            }
        });
        LinearLayout.LayoutParams micLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        micLp.setMargins(dp(6), 0, dp(6), 0);
        sheetHead.addView(btnSheetMic, micLp);

        Button btnCloseSheet = createPillButton("✕", 0xFF1E3A5F, Color.WHITE);
        btnCloseSheet.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        btnCloseSheet.setPadding(dp(10), dp(4), dp(10), dp(4));
        btnCloseSheet.setMinimumHeight(dp(30));
        btnCloseSheet.setOnClickListener(v -> setChatSheetOpen(false));
        sheetHead.addView(btnCloseSheet);

        chatSheet.addView(sheetHead);

        chatScroll = new ScrollView(this);
        chatScroll.setFillViewport(true);
        chatContainer = new LinearLayout(this);
        chatContainer.setOrientation(LinearLayout.VERTICAL);
        chatContainer.setPadding(dp(14), dp(12), dp(14), dp(18));
        chatScroll.addView(chatContainer, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        chatSheet.addView(chatScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        FrameLayout.LayoutParams sheetLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                Math.round(getResources().getDisplayMetrics().heightPixels * 0.56f),
                Gravity.BOTTOM);
        root.addView(chatSheet, sheetLp);

        setContentView(root);
    }

    private WebResourceResponse interceptCommonRequest(WebResourceRequest request) {
        Uri uri = request != null ? request.getUrl() : null;
        if (uri == null) return null;
        String path = uri.getPath();
        if (path == null) return null;
        if (path.startsWith(APK_ASSET_PREFIX)) {
            WebResourceResponse localResp = serveApk3dAsset(
                    path.substring(APK_ASSET_PREFIX.length()),
                    request.getRequestHeaders()
            );
            if (localResp != null) {
                return localResp;
            }
        }
        if (isSiteHost(uri.getHost())) {
            if (WEB_YAKUT_JS.matcher(path).matches() || path.endsWith("/kumtas-analytics.js")) {
                return new WebResourceResponse(
                        "application/javascript",
                        "utf-8",
                        new ByteArrayInputStream("/* handled natively by Kumtas Yakut v14.3 APK */\n".getBytes(StandardCharsets.UTF_8))
                );
            }
            if (request.getMethod() == null || "GET".equalsIgnoreCase(request.getMethod())) {
                return serveOfflineSiteAsset(path, request.getRequestHeaders());
            }
        }
        return null;
    }

    /**
     * Serves all Kumtaş website pages, CSS, JS, WebP photos, and +faststart MP4 videos 100% locally
     * from bundled assets/offline-site/ — zero dependency on the live website server!
     */
    private WebResourceResponse serveOfflineSiteAsset(String rawPath, Map<String, String> requestHeaders) {
        String rel = rawPath;
        while (rel.startsWith("/")) {
            rel = rel.substring(1);
        }
        if (rel.isEmpty()) {
            rel = "index.html";
        }
        String decoded = Uri.decode(rel);
        String[] candidates = decoded.equals(rel) ? new String[]{rel} : new String[]{rel, decoded};

        Map<String, String> cacheHeaders = new HashMap<>();
        cacheHeaders.put("Access-Control-Allow-Origin", "*");
        cacheHeaders.put("Cache-Control", "public, max-age=86400");

        for (String cand : candidates) {
            if (cand.isEmpty() || cand.contains("..") || cand.contains("\\")) {
                continue;
            }
            String assetPath = "offline-site/" + cand;
            String lower = cand.toLowerCase(Locale.ROOT);

            if (lower.endsWith(".mp4") || lower.endsWith(".m4v") || lower.endsWith(".webm")) {
                String vMime = lower.endsWith(".webm") ? "video/webm" : "video/mp4";
                WebResourceResponse videoResp = serveRangeAsset(assetPath, vMime, requestHeaders);
                if (videoResp != null) {
                    return videoResp;
                }
                continue;
            }

            if (lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
                try {
                    InputStream webpStream = getAssets().open(assetPath + ".webp");
                    return new WebResourceResponse("image/webp", null, 200, "OK", cacheHeaders, webpStream);
                } catch (IOException ignored) {}
            }

            try {
                InputStream in = getAssets().open(assetPath);
                String mime;
                String encoding = null;
                if (lower.endsWith(".html")) {
                    mime = "text/html";
                    encoding = "utf-8";
                } else if (lower.endsWith(".css")) {
                    mime = "text/css";
                    encoding = "utf-8";
                } else if (lower.endsWith(".js")) {
                    mime = "application/javascript";
                    encoding = "utf-8";
                } else if (lower.endsWith(".json")) {
                    mime = "application/json";
                    encoding = "utf-8";
                } else if (lower.endsWith(".svg")) {
                    mime = "image/svg+xml";
                    encoding = "utf-8";
                } else if (lower.endsWith(".webp")) {
                    mime = "image/webp";
                } else if (lower.endsWith(".png")) {
                    mime = "image/png";
                } else if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
                    mime = "image/jpeg";
                } else if (lower.endsWith(".ico")) {
                    mime = "image/x-icon";
                } else {
                    mime = "application/octet-stream";
                }
                return new WebResourceResponse(mime, encoding, 200, "OK", cacheHeaders, in);
            } catch (IOException ignored) {}
        }

        return new WebResourceResponse(
                "text/plain",
                "utf-8",
                404,
                "Not Found",
                cacheHeaders,
                new ByteArrayInputStream(new byte[0])
        );
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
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

        // Intercept any ServiceWorker fetches on Android 7+ so everything resolves offline!
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                ServiceWorkerController.getInstance().setServiceWorkerClient(new ServiceWorkerClient() {
                    @Override
                    public WebResourceResponse shouldInterceptRequest(WebResourceRequest request) {
                        return interceptCommonRequest(request);
                    }
                });
            } catch (Throwable ignored) {}
        }

        webView.addJavascriptInterface(new Object() {
            @JavascriptInterface
            public void setMenuOpen(boolean open) {
                uiHandler.post(() -> {
                    webMenuOpen = open;
                    updateAvatarOverlayVisibility();
                });
            }

            @JavascriptInterface
            public void openExternal(String url) {
                if (url == null || url.trim().isEmpty()) return;
                uiHandler.post(() -> openExternalUri(Uri.parse(url.trim())));
            }

            @JavascriptInterface
            public void onRouteChanged(boolean isHome, String pagePath) {
                uiHandler.post(() -> {
                    shellOnHome = isHome;
                    currentPageUrl = isHome ? SITE_BASE : (SITE_BASE + (pagePath != null ? pagePath : ""));
                    webProgress.setVisibility(View.GONE);
                    updateHeroVideoVisibility();
                });
            }
        }, "KumtasApkUi");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                WebResourceResponse localResp = interceptCommonRequest(request);
                if (localResp != null) return localResp;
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
                webMenuOpen = false;
                offlineBanner.setVisibility(View.GONE);
                webProgress.setVisibility(View.GONE);
            }

            @Override
            public void onPageCommitVisible(WebView view, String url) {
                webShellCommitted = true;
                if (heroNativeLogoView != null) {
                    heroNativeLogoView.setVisibility(View.GONE);
                }
                super.onPageCommitVisible(view, url);
                pushNativeYakut3d(lastYakut3dState, 0f);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                webShellCommitted = true;
                if (heroNativeLogoView != null) {
                    heroNativeLogoView.setVisibility(View.GONE);
                }
                super.onPageFinished(view, url);
                webMenuOpen = false;
                webProgress.setVisibility(View.GONE);
                updateHeroVideoVisibility();
                updateAvatarOverlayVisibility();
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage consoleMessage) {
                if (consoleMessage != null && consoleMessage.message() != null) {
                    Log.d("YakutWebView", consoleMessage.messageLevel() + ": " + consoleMessage.message());
                }
                return super.onConsoleMessage(consoleMessage);
            }

            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                webProgress.setVisibility(View.GONE);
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
                                String p = u.getPath();
                                navigateWebsitePage(p != null ? p : "index.html");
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

    private WebResourceResponse serveApk3dAsset(String assetName, Map<String, String> requestHeaders) {
        String assetPath;
        String mimeType;
        String encoding;
        if ("app-shell.html".equals(assetName)) {
            assetPath = "yakut-3d/app-shell.html";
            mimeType = "text/html";
            encoding = "utf-8";
        } else if ("hero-video.mp4".equals(assetName)) {
            return serveRangeAsset("yakut-3d/hero-video.mp4", "video/mp4", requestHeaders);
        } else if ("hero-poster.jpg".equals(assetName)) {
            assetPath = "yakut-3d/hero-poster.jpg";
            mimeType = "image/jpeg";
            encoding = null;
        } else if ("native-logo.png".equals(assetName)) {
            assetPath = "yakut-3d/native-logo.png";
            mimeType = "image/png";
            encoding = null;
        } else if ("yakut-3d-stage.js".equals(assetName)
                || "three.module.min.js".equals(assetName)
                || "GLTFLoader.js".equals(assetName)
                || "BufferGeometryUtils.js".equals(assetName)) {
            assetPath = "yakut-3d/" + assetName;
            mimeType = "application/javascript";
            encoding = "utf-8";
        } else if ("yakut_v10.glb".equals(assetName)) {
            assetPath = "yakut-3d/yakut_v10.glb";
            mimeType = "model/gltf-binary";
            encoding = null;
        } else {
            return null;
        }
        try {
            InputStream is = getAssets().open(assetPath);
            Map<String, String> headers = new HashMap<>();
            headers.put("Access-Control-Allow-Origin", "*");
            headers.put("Cache-Control", "public, max-age=86400");
            return new WebResourceResponse(mimeType, encoding, 200, "OK", headers, is);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Streams uncompressed APK video assets with full HTTP 206 Partial Content / Accept-Ranges support
     * so Chromium WebView <video> loops smoothly with zero stalls.
     */
    private WebResourceResponse serveRangeAsset(String assetPath, String mimeType, Map<String, String> requestHeaders) {
        try {
            AssetFileDescriptor afd = getAssets().openFd(assetPath);
            long totalLen = afd.getLength();
            long start = 0L;
            long end = totalLen - 1L;
            boolean isPartial = false;

            if (requestHeaders != null) {
                String rangeHeader = null;
                for (Map.Entry<String, String> e : requestHeaders.entrySet()) {
                    if ("range".equalsIgnoreCase(e.getKey())) {
                        rangeHeader = e.getValue();
                        break;
                    }
                }
                if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                    String spec = rangeHeader.substring("bytes=".length()).trim();
                    int comma = spec.indexOf(',');
                    if (comma >= 0) spec = spec.substring(0, comma).trim();
                    int dash = spec.indexOf('-');
                    if (dash >= 0) {
                        String sPart = spec.substring(0, dash).trim();
                        String ePart = spec.substring(dash + 1).trim();
                        if (!sPart.isEmpty()) {
                            start = Long.parseLong(sPart);
                        }
                        if (!ePart.isEmpty()) {
                            end = Long.parseLong(ePart);
                        }
                        if (start < 0L) start = 0L;
                        if (end >= totalLen) end = totalLen - 1L;
                        if (start <= end) {
                            isPartial = true;
                        }
                    }
                }
            }

            long contentLen = Math.max(0L, (end - start) + 1L);
            FileInputStream fis = afd.createInputStream();
            if (start > 0L) {
                long remainingSkip = start;
                while (remainingSkip > 0L) {
                    long skipped = fis.skip(remainingSkip);
                    if (skipped <= 0L) break;
                    remainingSkip -= skipped;
                }
            }
            InputStream bounded = new BoundedAssetStream(fis, afd, contentLen);

            Map<String, String> headers = new HashMap<>();
            headers.put("Access-Control-Allow-Origin", "*");
            headers.put("Accept-Ranges", "bytes");
            headers.put("Content-Length", String.valueOf(contentLen));
            headers.put("Cache-Control", "public, max-age=3600");
            if (isPartial) {
                headers.put("Content-Range", "bytes " + start + "-" + end + "/" + totalLen);
                return new WebResourceResponse(mimeType, null, 206, "Partial Content", headers, bounded);
            }
            return new WebResourceResponse(mimeType, null, 200, "OK", headers, bounded);
        } catch (Exception e) {
            Log.w("YakutWebView", "serveRangeAsset fallback for " + assetPath + ": " + e.getMessage());
            try {
                InputStream is = getAssets().open(assetPath);
                Map<String, String> headers = new HashMap<>();
                headers.put("Access-Control-Allow-Origin", "*");
                return new WebResourceResponse(mimeType, null, 200, "OK", headers, is);
            } catch (IOException ioe) {
                return null;
            }
        }
    }

    private static final class BoundedAssetStream extends InputStream {
        private final FileInputStream delegate;
        private final AssetFileDescriptor afd;
        private long remaining;

        BoundedAssetStream(FileInputStream delegate, AssetFileDescriptor afd, long maxBytes) {
            this.delegate = delegate;
            this.afd = afd;
            this.remaining = maxBytes;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0L) return -1;
            int b = delegate.read();
            if (b >= 0) remaining--;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0L) return -1;
            int toRead = (int) Math.min(len, remaining);
            int n = delegate.read(b, off, toRead);
            if (n > 0) remaining -= n;
            return n;
        }

        @Override
        public void close() throws IOException {
            try {
                delegate.close();
            } finally {
                try {
                    afd.close();
                } catch (IOException ignored) {}
            }
        }
    }

    /**
     * Mobile-first layout & 100% offline 3D Yakut injection for Kumtaş website inside Android WebView (v12.8):
     * - Removes top header preview videos (.header-preview-videos).
     * - Replaces cramped inline mobile links with a sleek compact top header + BIG "☰ Menü" button
     *   that opens a large thumb-friendly 2-column menu drawer on every page.
     * - Removes fixed SVG width/height attributes and crops viewBox so the homepage KUMTAŞ İNŞAAT
     *   logo renders HUGE (92vw edge-to-edge) with zero bottom gap underneath.
     * - Cleanly injects offline /__kumtas_apk_assets/yakut-3d-stage.js?v=128 on EVERY page after DOM ready.
     */
    private void injectMobilePolish(WebView view, boolean load3dAvatar) {
        String safeState = lastYakut3dState != null ? lastYakut3dState : "listening";
        boolean avatarVisible = !chatSheetOpen && !webMenuOpen;
        String css = ""
                + "html,body{overflow-x:hidden!important;max-width:100vw!important;-webkit-tap-highlight-color:transparent;}"
                + "body{padding-bottom:76px!important;}"
                + "#yakut-v9,.yakut-widget,.yakut-fab{display:none!important;}"
                + "html.kumtas-android-web body .header .header-preview-videos{display:none!important;}"
                + "html.kumtas-android-web body .header{padding:0!important;background:linear-gradient(125deg,#eafaff 0%,#bde9ff 52%,#168bd3 100%)!important;box-shadow:0 4px 14px rgba(7,85,166,0.22)!important;}"
                + "html.kumtas-android-web body .header .navwrap{width:100%!important;max-width:100%!important;padding:8px 12px!important;display:flex!important;flex-direction:row!important;align-items:center!important;justify-content:space-between!important;gap:8px!important;height:auto!important;}"
                + "html.kumtas-android-web body .header .brand-company{margin:0!important;width:auto!important;min-width:0!important;flex:1 1 auto!important;justify-content:flex-start!important;gap:8px!important;}"
                + "html.kumtas-android-web body .header .brand-emblem{width:34px!important;height:44px!important;flex:none!important;}"
                + "html.kumtas-android-web body .header .brand-company .brand-text strong{font-size:18px!important;line-height:1.08!important;}"
                + "html.kumtas-android-web body .header .brand-company .brand-text em{font-size:9px!important;line-height:1.15!important;margin-top:2px!important;}"
                + "html.kumtas-android-web body .header .navwrap .menu{display:none!important;}"
                + "#kumtas-apk-burger{flex:none!important;display:inline-flex!important;align-items:center!important;justify-content:center!important;gap:6px!important;min-height:44px!important;padding:8px 14px!important;border-radius:12px!important;border:1.5px solid rgba(255,255,255,0.45)!important;background:linear-gradient(180deg,#167dd3,#063d87 60%,#05265f)!important;color:#fff!important;font-size:15.5px!important;font-weight:800!important;letter-spacing:0.2px!important;box-shadow:0 3px 10px rgba(5,38,95,0.35)!important;cursor:pointer!important;}"
                + "#kumtas-apk-drawer{position:fixed;inset:0;z-index:99999;display:none;background:rgba(4,20,42,0.72);backdrop-filter:blur(4px);-webkit-backdrop-filter:blur(4px);}"
                + "#kumtas-apk-drawer.open{display:flex;flex-direction:column;}"
                + ".kumtas-apk-drawer-panel{width:100%;max-height:88dvh;overflow-y:auto;background:linear-gradient(180deg,#082d60 0%,#051b3b 100%);border-bottom-left-radius:22px;border-bottom-right-radius:22px;padding:14px 14px 20px;box-shadow:0 16px 36px rgba(0,0,0,0.48);}"
                + ".kumtas-apk-drawer-head{display:flex;align-items:center;justify-content:space-between;padding-bottom:12px;margin-bottom:12px;border-bottom:1px solid rgba(255,255,255,0.16);}"
                + ".kumtas-apk-drawer-title{color:#fff;font-size:18px;font-weight:900;letter-spacing:0.2px;}"
                + "#kumtas-apk-drawer-close{min-height:42px;padding:8px 16px;border-radius:11px;border:1px solid rgba(255,255,255,0.3);background:rgba(255,255,255,0.14);color:#fff;font-size:15px;font-weight:800;cursor:pointer;}"
                + ".kumtas-apk-drawer-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:10px;}"
                + ".kumtas-apk-drawer-grid a{display:flex!important;align-items:center!important;justify-content:center!important;text-align:center!important;min-height:52px!important;padding:12px 10px!important;border-radius:13px!important;background:rgba(255,255,255,0.12)!important;border:1px solid rgba(255,255,255,0.22)!important;color:#fff!important;-webkit-text-fill-color:#fff!important;text-decoration:none!important;font-size:15.5px!important;font-weight:800!important;line-height:1.2!important;}"
                + ".kumtas-apk-drawer-grid a.active{background:linear-gradient(180deg,#167dd3,#0a57ad)!important;border-color:#53d8ff!important;box-shadow:0 4px 12px rgba(0,217,255,0.25)!important;}"
                + ".kumtas-apk-drawer-grid a.nav-cta{grid-column:1/-1!important;min-height:56px!important;background:#00d9ff!important;border-color:#8ff1ff!important;color:#05265f!important;-webkit-text-fill-color:#05265f!important;font-size:17px!important;font-weight:900!important;}"
                + "html.kumtas-android-web body .hero{display:flex!important;flex-direction:column!important;justify-content:space-between!important;align-items:center!important;min-height:calc(100dvh - var(--apk-header-h,64px))!important;padding:12px 0 74px!important;margin:0!important;background:linear-gradient(180deg,#ffffff 0%,#f5faff 76%,#e7f4ff 100%)!important;border-bottom:0!important;box-sizing:border-box!important;}"
                + "html.kumtas-android-web body .hero .hero-banner{flex:0 0 auto!important;width:100%!important;height:auto!important;min-height:0!important;padding:10px 10px 4px!important;margin:0!important;display:flex!important;align-items:center!important;justify-content:center!important;background:transparent!important;overflow:visible!important;}"
                + "html.kumtas-android-web body .hero .hero-company-logo{width:92vw!important;max-width:420px!important;height:auto!important;max-height:50dvh!important;flex:none!important;display:block!important;margin:0 auto!important;background:transparent!important;animation:none!important;transform:none!important;}"
                + "html.kumtas-android-web body .hero>.container{width:100%!important;flex:1 1 auto!important;display:flex!important;align-items:center!important;justify-content:flex-end!important;padding:0!important;margin:0!important;}"
                + "html.kumtas-android-web body .hero .hero-bottom-area{width:100%!important;padding:6px 16px 8px 47vw!important;margin:0!important;gap:0!important;align-items:flex-start!important;text-align:left!important;justify-content:center!important;}"
                + "html.kumtas-android-web body .hero .hero-bottom-area h1{font-size:clamp(19px,5.2vw,24px)!important;line-height:1.25!important;font-weight:900!important;color:#064583!important;margin:0!important;padding:0!important;text-align:left!important;}"
                + "html.kumtas-android-web body .section{padding:22px 0!important;}"
                + ".float-wa{right:16px!important;bottom:18px!important;padding:11px 16px!important;font-size:13.5px!important;}";

        String avatarInject = load3dAvatar
                ? ("window.__kumtasNativeYakutPending={state:'" + safeState + "',amp:0,visible:" + avatarVisible + "};"
                + "var oldSc=document.getElementById('kumtas-native-yakut-3d-script');"
                + "if(!oldSc||!window.__kumtasNativeYakutBooted){"
                + "if(oldSc)oldSc.remove();"
                + "var sc=document.createElement('script');"
                + "sc.id='kumtas-native-yakut-3d-script';"
                + "sc.src='" + APK_ASSET_PREFIX + "yakut-3d-stage.js?v=1211';"
                + "document.body.appendChild(sc);"
                + "}else if(window.__kumtasNativeYakut){"
                + "window.__kumtasNativeYakut('" + (avatarVisible ? "show" : "hide") + "',0);"
                + "window.__kumtasNativeYakut('" + safeState + "',0);"
                + "}")
                : "";

        String js = "(function(){"
                + "if(!document.body)return;"
                + "document.documentElement.classList.add('kumtas-android-web');"
                + "document.querySelectorAll('.header-preview-videos').forEach(function(el){"
                + "el.querySelectorAll('video').forEach(function(v){try{v.pause();v.removeAttribute('src');}catch(_){}});"
                + "el.remove();"
                + "});"
                + "var st=document.getElementById('kumtas-mobile-apk-css');"
                + "if(!st){st=document.createElement('style');st.id='kumtas-mobile-apk-css';(document.head||document.documentElement).appendChild(st);}"
                + "st.textContent='" + css.replace("\\", "\\\\").replace("'", "\\'") + "';"
                + "var heroSvg=document.querySelector('.hero-company-logo');"
                + "if(heroSvg){heroSvg.removeAttribute('width');heroSvg.removeAttribute('height');heroSvg.setAttribute('viewBox','410 56 852 790');}"
                + "var navwrap=document.querySelector('.header .navwrap');"
                + "var origMenu=document.querySelector('.header .navwrap .menu');"
                + "if(navwrap&&origMenu&&!document.getElementById('kumtas-apk-burger')){"
                + "var btn=document.createElement('button');btn.type='button';btn.id='kumtas-apk-burger';btn.textContent='\\u2630 Men\\u00fc';navwrap.appendChild(btn);"
                + "var drawer=document.createElement('div');drawer.id='kumtas-apk-drawer';"
                + "var panel=document.createElement('div');panel.className='kumtas-apk-drawer-panel';"
                + "var head=document.createElement('div');head.className='kumtas-apk-drawer-head';"
                + "var title=document.createElement('span');title.className='kumtas-apk-drawer-title';title.textContent='Kumta\\u015f \\u0130n\\u015faat \\u00b7 Men\\u00fc';"
                + "var closeBtn=document.createElement('button');closeBtn.type='button';closeBtn.id='kumtas-apk-drawer-close';closeBtn.textContent='\\u2715 Kapat';"
                + "head.appendChild(title);head.appendChild(closeBtn);"
                + "var grid=document.createElement('div');grid.className='kumtas-apk-drawer-grid';"
                + "origMenu.querySelectorAll('a').forEach(function(a){"
                + "var clone=a.cloneNode(true);"
                + "clone.addEventListener('click',function(){if(window.__kumtasCloseMenu)window.__kumtasCloseMenu();});"
                + "grid.appendChild(clone);"
                + "});"
                + "panel.appendChild(head);panel.appendChild(grid);drawer.appendChild(panel);document.body.appendChild(drawer);"
                + "window.__kumtasOpenMenu=function(){drawer.classList.add('open');if(window.KumtasApkUi)window.KumtasApkUi.setMenuOpen(true);};"
                + "window.__kumtasCloseMenu=function(){drawer.classList.remove('open');if(window.KumtasApkUi)window.KumtasApkUi.setMenuOpen(false);};"
                + "btn.addEventListener('click',window.__kumtasOpenMenu);"
                + "closeBtn.addEventListener('click',window.__kumtasCloseMenu);"
                + "drawer.addEventListener('click',function(ev){if(ev.target===drawer)window.__kumtasCloseMenu();});"
                + "}"
                + "function syncHeaderHeight(){"
                + "var hdr=document.querySelector('.header');"
                + "if(hdr){document.documentElement.style.setProperty('--apk-header-h',Math.ceil(hdr.getBoundingClientRect().height)+'px');}"
                + "}"
                + "syncHeaderHeight();setTimeout(syncHeaderHeight,180);"
                + "if(!window.__kumtasApkHdrBound){window.__kumtasApkHdrBound=true;window.addEventListener('resize',syncHeaderHeight);}"
                + "document.querySelectorAll('video').forEach(function(v){v.muted=true;v.defaultMuted=true;});"
                + avatarInject
                + "})();";
        view.evaluateJavascript(js, null);
    }

    private void updateAvatarOverlayVisibility() {
        boolean show = !chatSheetOpen && !webMenuOpen;
        pushNativeYakut3d(show ? "show" : "hide", 0f);
        if (show) {
            pushNativeYakut3d(lastYakut3dState, 0f);
        }
    }

    private void pushNativeYakut3d(String stateName, float amp) {
        if (webView == null) return;
        String ampStr = String.format(Locale.US, "%.3f", Math.max(0f, Math.min(1f, amp)));
        String js;
        if (stateName != null) {
            if ("hide".equals(stateName) || "show".equals(stateName)) {
                boolean vis = "show".equals(stateName);
                js = "window.__kumtasNativeYakutPending=Object.assign(window.__kumtasNativeYakutPending||{},{visible:" + vis + "});"
                        + "if(window.__kumtasNativeYakut)window.__kumtasNativeYakut('" + stateName + "',0);";
            } else {
                js = "window.__kumtasNativeYakutPending=Object.assign(window.__kumtasNativeYakutPending||{},{state:'" + stateName + "',amp:" + ampStr + "});"
                        + "if(window.__kumtasNativeYakut)window.__kumtasNativeYakut('" + stateName + "'," + ampStr + ");";
            }
        } else {
            js = "if(window.__kumtasNativeYakut)window.__kumtasNativeYakut(null," + ampStr + ");";
        }
        webView.evaluateJavascript(js, null);
    }

    private void navigateWebsitePage(String pagePath) {
        if (pagePath == null || pagePath.trim().isEmpty()) return;
        String clean = pagePath.trim();
        while (clean.startsWith("/")) clean = clean.substring(1);

        if ("sohbet.html".equalsIgnoreCase(clean)) {
            setChatSheetOpen(true);
            return;
        }

        setChatSheetOpen(false);
        showFloatingCaption("Sayfa açılıyor: " + friendlyPageName(clean), 2200L);
        String safeJsPage = clean.replace("\\", "").replace("'", "").replace("\"", "");
        if (webView != null) {
            webView.evaluateJavascript(
                    "if(window.__kumtasNavigate){window.__kumtasNavigate('" + safeJsPage + "');}"
                            + "else{location.href='" + SITE_BASE + safeJsPage + "';}",
                    null
            );
        }
    }

    private static String friendlyPageName(String pageFile) {
        String p = pageFile.toLowerCase();
        if (p.startsWith("kurumsal")) return "Kurumsal";
        if (p.startsWith("projeler")) return "Projelerimiz";
        if (p.startsWith("kentsel-donusum")) return "Kentsel Dönüşüm";
        if (p.startsWith("hizmet")) return "Hizmetlerimiz";
        if (p.startsWith("malzeme")) return "Malzeme Listesi";
        if (p.startsWith("imar")) return "İmar Planı";
        if (p.startsWith("bolge")) return "Bölgeler";
        if (p.startsWith("sss")) return "Sık Sorulan Sorular";
        if (p.startsWith("iletisim")) return "İletişim";
        if (p.startsWith("basvuru")) return "Başvuru";
        if (p.startsWith("index")) return "Ana Sayfa";
        return pageFile.replace(".html", "").replace("-", " ");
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
        String h = host.toLowerCase(Locale.ROOT);
        return SITE_HOST.equals(h)
                || ("www." + SITE_HOST).equals(h)
                || "kentseldönüşüm.com.tr".equals(h)
                || "www.kentseldönüşüm.com.tr".equals(h)
                || "kumtasinsaat.com.tr".equals(h)
                || "www.kumtasinsaat.com.tr".equals(h);
    }

    private void openExternalUri(Uri uri) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception ignored) {}
    }

    private void setChatSheetOpen(boolean open) {
        chatSheetOpen = open;
        chatSheet.setVisibility(open ? View.VISIBLE : View.GONE);
        floatingYakutPill.setVisibility(open ? View.GONE : View.VISIBLE);
        if (open) {
            floatingCaption.setVisibility(View.GONE);
            chatScroll.post(() -> chatScroll.fullScroll(View.FOCUS_DOWN));
        }
        updateAvatarOverlayVisibility();
    }

    private void showFloatingCaption(String text, long durationMs) {
        if (chatSheetOpen || text == null || text.trim().isEmpty()) return;
        if (hideCaptionRunnable != null) {
            uiHandler.removeCallbacks(hideCaptionRunnable);
        }
        floatingCaption.setText(text);
        floatingCaption.setVisibility(View.VISIBLE);
        hideCaptionRunnable = () -> floatingCaption.setVisibility(View.GONE);
        uiHandler.postDelayed(hideCaptionRunnable, durationMs);
    }

    private void renderState(ConversationController.State state, String subtitle) {
        if (sheetSubtitle != null && subtitle != null) {
            sheetSubtitle.setText(subtitle);
        }
        int accent;
        String label;
        String avatarState;
        boolean micActive = (state != ConversationController.State.STOPPED);

        switch (state) {
            case IDLE_LISTENING:
                accent = COLOR_GREEN;
                label = "Yakut · Dinliyor";
                avatarState = "listening";
                break;
            case SPEAKING:
                accent = COLOR_BLUE;
                label = "Yakut · Konuşuyor";
                avatarState = "speaking";
                break;
            case PAUSED_MUTED:
                accent = COLOR_ORANGE;
                label = "Yakut · Dinliyor";
                avatarState = "paused";
                break;
            case THINKING:
                accent = COLOR_SLATE;
                label = "Yakut · Yanıtlıyor";
                avatarState = "thinking";
                break;
            case STOPPED:
                accent = COLOR_RED;
                label = "Yakut · Kapalı";
                avatarState = "stopped";
                break;
            default:
                accent = COLOR_CYAN;
                label = "Yakut · Hazırlanıyor";
                avatarState = "listening";
                break;
        }

        lastYakut3dState = avatarState;
        pushNativeYakut3d(avatarState, 0f);

        yakutPillLabel.setText(label);
        yakutStatusDot.setBackground(circle(accent));
        floatingYakutPill.setBackground(roundedRect(COLOR_NAVY_GLASS, dp(28), dp(2), accent));

        if (btnSheetMic != null) {
            btnSheetMic.setText(micActive ? "Mikrofon Açık" : "Mikrofon Kapalı");
            btnSheetMic.setBackground(roundedRect(micActive ? COLOR_GREEN : COLOR_RED, dp(10), 0, 0));
        }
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
        bubble.setPadding(dp(12), dp(9), dp(12), dp(9));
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
        if (chatSheetOpen) {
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
        if (webMenuOpen) {
            webMenuOpen = false;
            if (webView != null) {
                webView.evaluateJavascript("if(window.__kumtasCloseMenu)window.__kumtasCloseMenu();", null);
            }
            updateAvatarOverlayVisibility();
            return;
        }
        if (chatSheetOpen) {
            setChatSheetOpen(false);
            return;
        }
        if (!shellOnHome && webView != null) {
            shellOnHome = true;
            updateHeroVideoVisibility();
            webView.evaluateJavascript("if(window.__kumtasGoHome)window.__kumtasGoHome();", null);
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
        updateHeroVideoVisibility();
        if (!permissionInFlight && !userStoppedMic
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                && controller != null && !controller.isListening()) {
            controller.startSession();
        }
    }

    @Override
    protected void onPause() {
        if (heroVideoPlayer != null) {
            try {
                if (heroVideoPlayer.isPlaying()) heroVideoPlayer.pause();
            } catch (Throwable ignored) {}
        }
        if (webView != null) webView.onPause();
        if (!permissionInFlight && controller != null) {
            controller.stopSession();
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        releaseNativeHeroVideo();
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
        b.setPadding(dp(8), dp(6), dp(8), dp(6));
        b.setMinHeight(0);
        b.setMinimumHeight(dp(34));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setBackground(roundedRect(bgColor, dp(10), 0, 0));
        return b;
    }

    private GradientDrawable circle(int fillColor) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(fillColor);
        return d;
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
