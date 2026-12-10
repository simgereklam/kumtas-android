package tr.com.kumtas.yakut;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import tr.com.kumtas.yakut.ui.KumtasPagesView;

/**
 * Kumtaş İnşaat | Yakut — 100% Standalone Native Android App (ZERO WebView).
 *
 * All pages, 24 real Kumtaş WebP photos, and 198 studio Emel MP3 clips are bundled locally
 * inside the APK for 0ms navigation, zero Chromium RAM/CPU overhead, and ultra-responsive
 * full-duplex Turkish voice conversation (sus / dur / devam et / konuş).
 */
public class MainActivity extends Activity {
    private static final int REQ_RECORD_AUDIO = 101;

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
    private KumtasPagesView pagesView;

    private final Map<String, View> pageCache = new HashMap<>();
    private final Map<String, Button> tabButtons = new LinkedHashMap<>();
    private FrameLayout pageHost;
    private HorizontalScrollView tabScroll;
    private ScrollView chatScroll;
    private LinearLayout chatContainer;

    private TextView statusBadge;
    private TextView statusSubtitle;
    private ProgressBar micLevelBar;
    private TextView liveHeardView;
    private TextView diagView;
    private TextView commandBanner;
    private Button btnMicToggle;

    private String activeTab = KumtasPagesView.TAB_CHAT;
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

        pagesView = new KumtasPagesView(this, new KumtasPagesView.PageActionListener() {
            @Override
            public void onSpeakTopicKey(String topicKey) {
                if (controller != null) controller.speakTopicByKey(topicKey);
            }

            @Override
            public void onNavigateTab(String tabId) {
                selectTab(tabId);
            }
        });

        buildUi();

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
                        liveHeardView.setText("Komutlar: dur · sus · devam et · konuş");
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
                uiHandler.post(() -> showCommandBanner("Komut: " + commandLabel));
            }

            @Override
            public void onChatMessage(boolean fromUser, String text) {
                uiHandler.post(() -> appendChatBubble(fromUser, text));
            }

            @Override
            public void onNavigatePage(String pagePath) {
                uiHandler.post(() -> selectTab(mapPagePathToTab(pagePath)));
            }

            @Override
            public void onError(String message) {
                uiHandler.post(() -> statusSubtitle.setText(message));
            }
        });

        selectTab(KumtasPagesView.TAB_CHAT);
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
        root.setBackgroundColor(0xFFF3F6FA);
        root.setFitsSystemWindows(true);

        // ---- Top Native Header + Tab Bar ----
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.VERTICAL);
        topBar.setBackgroundColor(COLOR_NAVY_DARK);
        topBar.setPadding(dp(12), dp(8), dp(12), dp(8));

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView appTitle = new TextView(this);
        appTitle.setText("KUMTAŞ · YAKUT v12.0");
        appTitle.setTextColor(Color.WHITE);
        appTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        appTitle.setTypeface(Typeface.DEFAULT_BOLD);
        titleRow.addView(appTitle, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button btnWakeToggle = createPillButton("İsim: KAPALI", 0xFF334E6E, Color.WHITE);
        btnWakeToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        btnWakeToggle.setPadding(dp(8), dp(4), dp(8), dp(4));
        btnWakeToggle.setMinimumHeight(dp(28));
        btnWakeToggle.setOnClickListener(v -> {
            if (controller == null) return;
            boolean next = !controller.isWakeWordOnly();
            controller.setWakeWordOnly(next);
            btnWakeToggle.setText(next ? "İsim: AÇIK" : "İsim: KAPALI");
            btnWakeToggle.setBackground(roundedRect(next ? COLOR_GREEN : 0xFF334E6E, dp(10), 0, 0));
        });
        LinearLayout.LayoutParams wakeLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        wakeLp.setMargins(0, 0, dp(5), 0);
        titleRow.addView(btnWakeToggle, wakeLp);

        Button btnVoiceTest = createPillButton("Test", COLOR_ORANGE, Color.WHITE);
        btnVoiceTest.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        btnVoiceTest.setPadding(dp(8), dp(4), dp(8), dp(4));
        btnVoiceTest.setMinimumHeight(dp(28));
        btnVoiceTest.setOnClickListener(v -> {
            if (controller != null) controller.speakTopicByKey("kentsel-donusum");
        });
        LinearLayout.LayoutParams testLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        testLp.setMargins(0, 0, dp(5), 0);
        titleRow.addView(btnVoiceTest, testLp);

        Button btnListenTab = createPillButton("Sayfayı Dinle", COLOR_BLUE, Color.WHITE);
        btnListenTab.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        btnListenTab.setPadding(dp(9), dp(4), dp(9), dp(4));
        btnListenTab.setMinimumHeight(dp(28));
        btnListenTab.setOnClickListener(v -> {
            if (controller != null) controller.speakTopicByKey(topicKeyForTab(activeTab));
        });
        titleRow.addView(btnListenTab);
        topBar.addView(titleRow);

        // Scrollable 10-Tab Native Navigation Strip
        tabScroll = new HorizontalScrollView(this);
        tabScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        tabRow.setPadding(0, dp(8), 0, 0);

        String[][] tabs = {
                {KumtasPagesView.TAB_HOME, "Ana Sayfa"},
                {KumtasPagesView.TAB_CHAT, "Sohbet"},
                {KumtasPagesView.TAB_PROJECTS, "Projelerimiz"},
                {KumtasPagesView.TAB_TRANSFORMATION, "Kentsel Dönüşüm"},
                {KumtasPagesView.TAB_CORPORATE, "Kurumsal"},
                {KumtasPagesView.TAB_SERVICES, "Hizmetler"},
                {KumtasPagesView.TAB_DISTRICTS, "Bölgeler"},
                {KumtasPagesView.TAB_MATERIALS, "Malzemeler"},
                {KumtasPagesView.TAB_FAQ, "SSS"},
                {KumtasPagesView.TAB_CONTACT, "İletişim"}
        };
        for (String[] t : tabs) {
            final String id = t[0];
            Button tb = createPillButton(t[1], 0xFF132F52, COLOR_MUTED_LIGHT);
            tb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            tb.setPadding(dp(11), dp(5), dp(11), dp(5));
            tb.setMinimumHeight(dp(30));
            tb.setOnClickListener(v -> selectTab(id));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, dp(6), 0);
            tabRow.addView(tb, lp);
            tabButtons.put(id, tb);
        }
        tabScroll.addView(tabRow);
        topBar.addView(tabScroll);
        root.addView(topBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // ---- Main Native Content Host (0ms cached pages + Chat view) ----
        pageHost = new FrameLayout(this);
        pageHost.setBackgroundColor(0xFFF3F6FA);

        chatScroll = new ScrollView(this);
        chatScroll.setFillViewport(true);
        chatContainer = new LinearLayout(this);
        chatContainer.setOrientation(LinearLayout.VERTICAL);
        chatContainer.setPadding(dp(12), dp(10), dp(12), dp(16));
        chatScroll.addView(chatContainer, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        pageCache.put(KumtasPagesView.TAB_CHAT, chatScroll);

        root.addView(pageHost, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Subtle cyan accent line above voice dock
        View divider = new View(this);
        divider.setBackgroundColor(0x5500D9FF);
        root.addView(divider, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));

        // ---- Persistent Native Yakut Voice Dock ----
        LinearLayout dock = new LinearLayout(this);
        dock.setOrientation(LinearLayout.VERTICAL);
        dock.setBackgroundColor(COLOR_NAVY_DARK);
        dock.setPadding(dp(10), dp(7), dp(10), dp(8));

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
        statusSubtitle.setPadding(dp(7), 0, dp(4), 0);

        statusRow.addView(statusBadge);
        statusRow.addView(statusSubtitle, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button btnDspToggle = createPillButton("DSP: AÇIK", COLOR_GREEN, Color.WHITE);
        btnDspToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        btnDspToggle.setPadding(dp(7), dp(3), dp(7), dp(3));
        btnDspToggle.setMinimumHeight(dp(24));
        btnDspToggle.setOnClickListener(v -> {
            if (controller == null) return;
            boolean next = !controller.isHardwareDspMode();
            controller.setHardwareDspMode(next);
            setVolumeControlStream(next ? AudioManager.STREAM_VOICE_CALL : AudioManager.STREAM_MUSIC);
            btnDspToggle.setText(next ? "DSP: AÇIK" : "Mod: Medya");
            btnDspToggle.setBackground(roundedRect(next ? COLOR_GREEN : 0xFF334E6E, dp(8), 0, 0));
        });
        statusRow.addView(btnDspToggle, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        dock.addView(statusRow);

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

        LinearLayout heardRow = new LinearLayout(this);
        heardRow.setOrientation(LinearLayout.HORIZONTAL);
        heardRow.setGravity(Gravity.CENTER_VERTICAL);

        liveHeardView = new TextView(this);
        liveHeardView.setText("Komutlar: sus · dur · devam et · konuş");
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
        heardLp.setMargins(0, 0, 0, dp(3));
        dock.addView(heardRow, heardLp);

        diagView = new TextView(this);
        diagView.setText("Tanı: Ses motoru başlatılıyor...");
        diagView.setTextColor(0xFF7DD3FC);
        diagView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.8f);
        diagView.setTypeface(Typeface.MONOSPACE);
        diagView.setSingleLine(true);
        diagView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams diagLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        diagLp.setMargins(0, 0, 0, dp(6));
        dock.addView(diagView, diagLp);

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

    private void selectTab(String tabId) {
        if (tabId == null || !tabButtons.containsKey(tabId)) {
            tabId = KumtasPagesView.TAB_HOME;
        }
        activeTab = tabId;

        View page = pageCache.get(tabId);
        if (page == null) {
            page = pagesView.buildPage(tabId);
            pageCache.put(tabId, page);
        }
        pageHost.removeAllViews();
        pageHost.addView(page, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        for (Map.Entry<String, Button> entry : tabButtons.entrySet()) {
            boolean selected = entry.getKey().equals(tabId);
            Button b = entry.getValue();
            b.setBackground(roundedRect(selected ? COLOR_CYAN : 0xFF132F52, dp(10), 0, 0));
            b.setTextColor(selected ? COLOR_NAVY_DARK : COLOR_MUTED_LIGHT);
            if (selected) {
                tabScroll.post(() -> tabScroll.smoothScrollTo(Math.max(0, b.getLeft() - dp(36)), 0));
            }
        }
        if (KumtasPagesView.TAB_CHAT.equals(tabId)) {
            chatScroll.post(() -> chatScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private static String mapPagePathToTab(String pagePath) {
        if (pagePath == null) return KumtasPagesView.TAB_HOME;
        String p = pagePath.toLowerCase();
        if (p.contains("sohbet")) return KumtasPagesView.TAB_CHAT;
        if (p.contains("projeler")) return KumtasPagesView.TAB_PROJECTS;
        if (p.contains("kurumsal")) return KumtasPagesView.TAB_CORPORATE;
        if (p.contains("malzeme")) return KumtasPagesView.TAB_MATERIALS;
        if (p.contains("hizmet") || p.contains("imar")) return KumtasPagesView.TAB_SERVICES;
        if (p.contains("bolge") || p.contains("bahcelievler") || p.contains("bagcilar")
                || p.contains("bakirkoy") || p.contains("avcilar") || p.contains("esenler")
                || p.contains("gungoren") || p.contains("kucukcekmece")
                || p.contains("yenibosna") || p.contains("zeytinburnu")) {
            return KumtasPagesView.TAB_DISTRICTS;
        }
        if (p.contains("kentsel-donusum")) return KumtasPagesView.TAB_TRANSFORMATION;
        if (p.contains("sss")) return KumtasPagesView.TAB_FAQ;
        if (p.contains("iletisim") || p.contains("basvuru")) return KumtasPagesView.TAB_CONTACT;
        return KumtasPagesView.TAB_HOME;
    }

    private static String topicKeyForTab(String tabId) {
        switch (tabId) {
            case KumtasPagesView.TAB_PROJECTS: return "projelerimiz";
            case KumtasPagesView.TAB_TRANSFORMATION: return "kentsel-donusum";
            case KumtasPagesView.TAB_CORPORATE: return "kurumsal";
            case KumtasPagesView.TAB_SERVICES: return "hizmetlerimiz";
            case KumtasPagesView.TAB_DISTRICTS: return "bolgeler";
            case KumtasPagesView.TAB_MATERIALS: return "malzeme-listesi";
            case KumtasPagesView.TAB_FAQ: return "sss";
            case KumtasPagesView.TAB_CONTACT: return "iletisim";
            default: return "welcome";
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
        bubble.setPadding(dp(12), dp(9), dp(12), dp(9));
        bubble.setMaxWidth(Math.round(getResources().getDisplayMetrics().widthPixels * 0.85f));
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
        if (KumtasPagesView.TAB_CHAT.equals(activeTab)) {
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
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RECORD_AUDIO) {
            permissionInFlight = false;
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                controller.startSession();
            } else {
                renderState(ConversationController.State.STOPPED, "Sesli sohbet için mikrofon izni gerekli");
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!userStoppedMic && controller != null && !controller.isListening()) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                controller.startSession();
            }
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (controller != null) {
            controller.stopSession();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (controller != null) {
            controller.release();
            controller = null;
        }
    }

    private Button createPillButton(String text, int bgColor, int textColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(textColor);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(roundedRect(bgColor, dp(10), 0, 0));
        b.setPadding(dp(8), dp(7), dp(8), dp(7));
        b.setMinimumHeight(dp(36));
        b.setMinimumWidth(0);
        return b;
    }

    private LinearLayout.LayoutParams weightedBtnParams(int leftPx, int rightPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(leftPx, 0, rightPx, 0);
        return lp;
    }

    private GradientDrawable roundedRect(int fill, int radiusPx, int strokePx, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radiusPx);
        if (strokePx > 0) d.setStroke(strokePx, strokeColor);
        return d;
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }
}
