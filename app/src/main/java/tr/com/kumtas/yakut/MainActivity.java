package tr.com.kumtas.yakut;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.LinkedHashMap;
import java.util.Map;

import tr.com.kumtas.yakut.ui.KumtasPagesView;

/**
 * Kumtaş İnşaat | Yakut — Standalone Native Multi-Page App & Full-Duplex Voice Assistant.
 */
public class MainActivity extends Activity {
    private static final int REQ_RECORD_AUDIO = 101;

    private static final int COLOR_BG = 0xFFF4F7FB;
    private static final int COLOR_NAVY = 0xFF16477E;
    private static final int COLOR_BLUE = 0xFF1E6BB8;
    private static final int COLOR_GREEN = 0xFF15803D;
    private static final int COLOR_AMBER = 0xFFB45309;
    private static final int COLOR_RED = 0xFFB91C1C;
    private static final int COLOR_MUTED = 0xFF5B6B7C;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private ConversationController controller;
    private KumtasPagesView pagesBuilder;

    private final Map<String, Button> tabButtons = new LinkedHashMap<>();
    private final Map<String, View> pageCache = new LinkedHashMap<>();
    private String activeTabId = KumtasPagesView.TAB_HOME;

    private HorizontalScrollView tabScroll;
    private TextView statusBadge;
    private TextView statusSubtitle;
    private ProgressBar micLevelBar;
    private TextView liveHeardView;
    private TextView commandBanner;
    private FrameLayout contentContainer;
    private ScrollView chatScroll;
    private LinearLayout chatContainer;
    private Button btnMicToggle;

    private boolean permissionInFlight = false;
    private boolean userStoppedMic = false;
    private Runnable clearBannerRunnable;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setVolumeControlStream(AudioManager.STREAM_VOICE_CALL);

        pagesBuilder = new KumtasPagesView(this, new KumtasPagesView.PageActionListener() {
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
                uiHandler.post(() -> micLevelBar.setProgress(progress));
            }

            @Override
            public void onPartialHeard(String partialText) {
                uiHandler.post(() -> {
                    if (partialText == null || partialText.trim().isEmpty()) {
                        liveHeardView.setText("Sesli komutlar: sus · dur · devam et · konuş");
                        liveHeardView.setTextColor(COLOR_MUTED);
                    } else {
                        liveHeardView.setText("Duyulan: " + partialText);
                        liveHeardView.setTextColor(COLOR_NAVY);
                    }
                });
            }

            @Override
            public void onCommandTriggered(String commandLabel) {
                uiHandler.post(() -> showCommandBanner("Komut algılandı: " + commandLabel));
            }

            @Override
            public void onChatMessage(boolean fromUser, String text) {
                uiHandler.post(() -> appendChatBubble(fromUser, text));
            }

            @Override
            public void onNavigateTab(String tabId) {
                uiHandler.post(() -> selectTab(tabId));
            }

            @Override
            public void onError(String message) {
                uiHandler.post(() -> statusSubtitle.setText(message));
            }
        });

        selectTab(KumtasPagesView.TAB_HOME);
        ensureMicPermissionAndStart();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COLOR_BG);
        root.setFitsSystemWindows(true);

        // ---- Kumtaş Header ----
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setBackgroundColor(COLOR_NAVY);
        header.setPadding(dp(16), dp(12), dp(16), dp(10));

        TextView title = new TextView(this);
        title.setText("KUMTAŞ İNŞAAT");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        title.setTypeface(Typeface.DEFAULT_BOLD);

        TextView sub = new TextView(this);
        sub.setText("YAKUT · Kentsel Dönüşüm & Canlı Sesli Asistan");
        sub.setTextColor(0xFFCFE4FA);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);

        header.addView(title);
        header.addView(sub);
        root.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // ---- Horizontal Kumtaş Navigation Tabs ----
        tabScroll = new HorizontalScrollView(this);
        tabScroll.setHorizontalScrollBarEnabled(false);
        tabScroll.setBackgroundColor(0xFF103763);
        LinearLayout tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        tabRow.setPadding(dp(8), dp(6), dp(8), dp(6));

        String[][] tabs = {
                {KumtasPagesView.TAB_HOME, "Ana Sayfa"},
                {KumtasPagesView.TAB_CHAT, "Sohbet"},
                {KumtasPagesView.TAB_CORPORATE, "Kurumsal"},
                {KumtasPagesView.TAB_TRANSFORMATION, "Kentsel Dönüşüm"},
                {KumtasPagesView.TAB_SERVICES, "Hizmetler"},
                {KumtasPagesView.TAB_DISTRICTS, "Bölgeler"},
                {KumtasPagesView.TAB_MATERIALS, "Malzemeler"},
                {KumtasPagesView.TAB_FAQ, "SSS"},
                {KumtasPagesView.TAB_CONTACT, "İletişim"}
        };
        for (String[] t : tabs) {
            final String id = t[0];
            Button tb = new Button(this);
            tb.setText(t[1]);
            tb.setAllCaps(false);
            tb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            tb.setTypeface(Typeface.DEFAULT_BOLD);
            tb.setPadding(dp(12), dp(6), dp(12), dp(6));
            tb.setMinHeight(0);
            tb.setMinimumHeight(dp(34));
            tb.setMinWidth(0);
            tb.setMinimumWidth(0);
            tb.setOnClickListener(v -> selectTab(id));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(dp(3), 0, dp(3), 0);
            tabRow.addView(tb, lp);
            tabButtons.put(id, tb);
        }
        tabScroll.addView(tabRow);
        root.addView(tabScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // ---- Compact Always-Visible Yakut Live Status & Mic Bar ----
        LinearLayout statusCard = new LinearLayout(this);
        statusCard.setOrientation(LinearLayout.VERTICAL);
        statusCard.setBackground(roundedRect(Color.WHITE, dp(12), dp(1), 0xFFDCE6F2));
        statusCard.setPadding(dp(12), dp(9), dp(12), dp(9));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cardLp.setMargins(dp(10), dp(8), dp(10), dp(4));

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);

        statusBadge = new TextView(this);
        statusBadge.setText("HAZIRLANIYOR");
        statusBadge.setTextColor(Color.WHITE);
        statusBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        statusBadge.setTypeface(Typeface.DEFAULT_BOLD);
        statusBadge.setPadding(dp(9), dp(3), dp(9), dp(3));
        statusBadge.setBackground(roundedRect(COLOR_BLUE, dp(10), 0, 0));

        statusSubtitle = new TextView(this);
        statusSubtitle.setText("Ses motoru başlatılıyor...");
        statusSubtitle.setTextColor(0xFF1F2937);
        statusSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        statusSubtitle.setPadding(dp(8), 0, 0, 0);

        statusRow.addView(statusBadge);
        statusRow.addView(statusSubtitle, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        statusCard.addView(statusRow);

        micLevelBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        micLevelBar.setMax(100);
        micLevelBar.setProgress(0);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(6));
        barLp.setMargins(0, dp(7), 0, dp(4));
        statusCard.addView(micLevelBar, barLp);

        liveHeardView = new TextView(this);
        liveHeardView.setText("Sesli komutlar: sus · dur · devam et · konuş");
        liveHeardView.setTextColor(COLOR_MUTED);
        liveHeardView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        statusCard.addView(liveHeardView);

        commandBanner = new TextView(this);
        commandBanner.setVisibility(View.GONE);
        commandBanner.setTextColor(Color.WHITE);
        commandBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        commandBanner.setTypeface(Typeface.DEFAULT_BOLD);
        commandBanner.setPadding(dp(9), dp(4), dp(9), dp(4));
        commandBanner.setBackground(roundedRect(COLOR_GREEN, dp(8), 0, 0));
        LinearLayout.LayoutParams bannerLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bannerLp.setMargins(0, dp(5), 0, 0);
        statusCard.addView(commandBanner, bannerLp);

        root.addView(statusCard, cardLp);

        // ---- Center Content Container (Native Kumtaş Pages + Live Chat) ----
        contentContainer = new FrameLayout(this);

        chatScroll = new ScrollView(this);
        chatScroll.setFillViewport(true);
        chatContainer = new LinearLayout(this);
        chatContainer.setOrientation(LinearLayout.VERTICAL);
        chatContainer.setPadding(dp(12), dp(6), dp(12), dp(12));
        chatScroll.addView(chatContainer, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        pageCache.put(KumtasPagesView.TAB_CHAT, chatScroll);

        root.addView(contentContainer, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // ---- Bottom Fixed Voice Control Dock ----
        LinearLayout controlsCard = new LinearLayout(this);
        controlsCard.setOrientation(LinearLayout.VERTICAL);
        controlsCard.setBackgroundColor(Color.WHITE);
        controlsCard.setPadding(dp(10), dp(8), dp(10), dp(10));
        controlsCard.setElevation(dp(4));

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        Button btnPause = createPillButton("Sus / Dur", COLOR_AMBER, Color.WHITE);
        Button btnResume = createPillButton("Devam Et", COLOR_GREEN, Color.WHITE);
        Button btnSpeak = createPillButton("Konuş", COLOR_BLUE, Color.WHITE);
        btnMicToggle = createPillButton("Mikrofon: Açık", COLOR_NAVY, Color.WHITE);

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

        row1.addView(btnPause, weightedBtnParams(0, dp(3)));
        row1.addView(btnResume, weightedBtnParams(dp(3), dp(3)));
        row1.addView(btnSpeak, weightedBtnParams(dp(3), dp(3)));
        row1.addView(btnMicToggle, weightedBtnParams(dp(3), 0));
        controlsCard.addView(row1);

        root.addView(controlsCard, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        setContentView(root);
    }

    private void selectTab(String tabId) {
        if (tabId == null) return;
        activeTabId = tabId;

        for (Map.Entry<String, Button> e : tabButtons.entrySet()) {
            boolean selected = e.getKey().equals(tabId);
            Button b = e.getValue();
            b.setTextColor(selected ? COLOR_NAVY : 0xFFE2ECF8);
            b.setBackground(roundedRect(selected ? Color.WHITE : 0xFF1B4F8A, dp(16), 0, 0));
            if (selected) {
                tabScroll.post(() -> tabScroll.smoothScrollTo(Math.max(0, b.getLeft() - dp(32)), 0));
            }
        }

        View pageView = pageCache.get(tabId);
        if (pageView == null) {
            pageView = pagesBuilder.buildPage(tabId);
            pageCache.put(tabId, pageView);
        }
        contentContainer.removeAllViews();
        contentContainer.addView(pageView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        if (KumtasPagesView.TAB_CHAT.equals(tabId)) {
            chatScroll.post(() -> chatScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private void renderState(ConversationController.State state, String subtitle) {
        statusSubtitle.setText(subtitle);
        switch (state) {
            case IDLE_LISTENING:
                statusBadge.setText("DİNLİYOR");
                statusBadge.setBackground(roundedRect(COLOR_GREEN, dp(10), 0, 0));
                btnMicToggle.setText("Mikrofon");
                btnMicToggle.setBackground(roundedRect(COLOR_NAVY, dp(10), 0, 0));
                break;
            case SPEAKING:
                statusBadge.setText("KONUŞUYOR");
                statusBadge.setBackground(roundedRect(COLOR_BLUE, dp(10), 0, 0));
                btnMicToggle.setText("Mikrofon");
                btnMicToggle.setBackground(roundedRect(COLOR_NAVY, dp(10), 0, 0));
                break;
            case PAUSED_MUTED:
                statusBadge.setText("SESSİZ / DURDU");
                statusBadge.setBackground(roundedRect(COLOR_AMBER, dp(10), 0, 0));
                btnMicToggle.setText("Mikrofon");
                btnMicToggle.setBackground(roundedRect(COLOR_NAVY, dp(10), 0, 0));
                break;
            case THINKING:
                statusBadge.setText("DÜŞÜNÜYOR");
                statusBadge.setBackground(roundedRect(0xFF475569, dp(10), 0, 0));
                break;
            case STOPPED:
                statusBadge.setText("KAPALI");
                statusBadge.setBackground(roundedRect(COLOR_RED, dp(10), 0, 0));
                micLevelBar.setProgress(0);
                btnMicToggle.setText("Başlat");
                btnMicToggle.setBackground(roundedRect(COLOR_GREEN, dp(10), 0, 0));
                break;
            default:
                statusBadge.setText("HAZIRLANIYOR");
                statusBadge.setBackground(roundedRect(COLOR_BLUE, dp(10), 0, 0));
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
        uiHandler.postDelayed(clearBannerRunnable, 2200);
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
        bubble.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        bubble.setPadding(dp(12), dp(8), dp(12), dp(8));
        bubble.setMaxWidth(Math.round(getResources().getDisplayMetrics().widthPixels * 0.84f));
        if (fromUser) {
            bubble.setTextColor(Color.WHITE);
            bubble.setBackground(roundedRect(COLOR_NAVY, dp(14), 0, 0));
        } else {
            bubble.setTextColor(0xFF102A43);
            bubble.setBackground(roundedRect(Color.WHITE, dp(14), dp(1), 0xFFD4E1F0));
        }

        row.addView(bubble);
        chatContainer.addView(row, rowLp);

        while (chatContainer.getChildCount() > 60) {
            chatContainer.removeViewAt(0);
        }
        if (KumtasPagesView.TAB_CHAT.equals(activeTabId)) {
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
        if (!permissionInFlight && !userStoppedMic
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                && controller != null && !controller.isListening()) {
            controller.startSession();
        }
    }

    @Override
    protected void onPause() {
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
        super.onDestroy();
    }

    private Button createPillButton(String text, int bgColor, int textColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(textColor);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setPadding(dp(6), dp(9), dp(6), dp(9));
        b.setMinHeight(0);
        b.setMinimumHeight(dp(40));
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

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
