package tr.com.kumtas.yakut;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.browser.customtabs.CustomTabsIntent;

import tr.com.kumtas.yakut.net.YakutApiClient;

/**
 * Kumtaş İnşaat | Yakut — Full-Duplex Turkish Conversational Voice Assistant.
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

    private TextView statusBadge;
    private TextView statusSubtitle;
    private ProgressBar micLevelBar;
    private TextView liveHeardView;
    private TextView commandBanner;
    private ScrollView chatScroll;
    private LinearLayout chatContainer;
    private Button btnPause;
    private Button btnResume;
    private Button btnSpeak;
    private Button btnMicToggle;

    private boolean permissionInFlight = false;
    private boolean userStoppedMic = false;
    private Runnable clearBannerRunnable;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setVolumeControlStream(AudioManager.STREAM_VOICE_CALL);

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
            public void onError(String message) {
                uiHandler.post(() -> statusSubtitle.setText(message));
            }
        });

        ensureMicPermissionAndStart();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COLOR_BG);
        root.setFitsSystemWindows(true);

        // ---- Top Header ----
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundColor(COLOR_NAVY);
        header.setPadding(dp(16), dp(14), dp(14), dp(14));

        LinearLayout titleWrap = new LinearLayout(this);
        titleWrap.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("KUMTAŞ İNŞAAT");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        TextView sub = new TextView(this);
        sub.setText("YAKUT · Canlı Sesli Asistan");
        sub.setTextColor(0xFFCFE4FA);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        titleWrap.addView(title);
        titleWrap.addView(sub);
        header.addView(titleWrap, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button webBtn = createPillButton("Web Sitesi", 0xFF235B99, Color.WHITE);
        webBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        webBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
        webBtn.setOnClickListener(v -> openWebsite());
        header.addView(webBtn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // ---- Status & Live Mic Card ----
        LinearLayout statusCard = new LinearLayout(this);
        statusCard.setOrientation(LinearLayout.VERTICAL);
        statusCard.setBackground(roundedRect(Color.WHITE, dp(14), dp(1), 0xFFDCE6F2));
        statusCard.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cardLp.setMargins(dp(12), dp(10), dp(12), dp(6));

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);

        statusBadge = new TextView(this);
        statusBadge.setText("HAZIRLANIYOR");
        statusBadge.setTextColor(Color.WHITE);
        statusBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        statusBadge.setTypeface(Typeface.DEFAULT_BOLD);
        statusBadge.setPadding(dp(10), dp(4), dp(10), dp(4));
        statusBadge.setBackground(roundedRect(COLOR_BLUE, dp(12), 0, 0));

        statusSubtitle = new TextView(this);
        statusSubtitle.setText("Ses motoru başlatılıyor...");
        statusSubtitle.setTextColor(0xFF1F2937);
        statusSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusSubtitle.setPadding(dp(10), 0, 0, 0);

        statusRow.addView(statusBadge);
        statusRow.addView(statusSubtitle, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        statusCard.addView(statusRow);

        micLevelBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        micLevelBar.setMax(100);
        micLevelBar.setProgress(0);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(8));
        barLp.setMargins(0, dp(10), 0, dp(6));
        statusCard.addView(micLevelBar, barLp);

        liveHeardView = new TextView(this);
        liveHeardView.setText("Sesli komutlar: sus · dur · devam et · konuş");
        liveHeardView.setTextColor(COLOR_MUTED);
        liveHeardView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusCard.addView(liveHeardView);

        commandBanner = new TextView(this);
        commandBanner.setVisibility(View.GONE);
        commandBanner.setTextColor(Color.WHITE);
        commandBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        commandBanner.setTypeface(Typeface.DEFAULT_BOLD);
        commandBanner.setPadding(dp(10), dp(5), dp(10), dp(5));
        commandBanner.setBackground(roundedRect(COLOR_GREEN, dp(8), 0, 0));
        LinearLayout.LayoutParams bannerLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bannerLp.setMargins(0, dp(6), 0, 0);
        statusCard.addView(commandBanner, bannerLp);

        root.addView(statusCard, cardLp);

        // ---- Chat History Area ----
        chatScroll = new ScrollView(this);
        chatScroll.setFillViewport(true);
        chatContainer = new LinearLayout(this);
        chatContainer.setOrientation(LinearLayout.VERTICAL);
        chatContainer.setPadding(dp(12), dp(6), dp(12), dp(12));
        chatScroll.addView(chatContainer, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        root.addView(chatScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // ---- Bottom Voice Control Bar ----
        LinearLayout controlsCard = new LinearLayout(this);
        controlsCard.setOrientation(LinearLayout.VERTICAL);
        controlsCard.setBackgroundColor(Color.WHITE);
        controlsCard.setPadding(dp(10), dp(10), dp(10), dp(12));
        controlsCard.setElevation(dp(4));

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        btnPause = createPillButton("Sus / Dur", COLOR_AMBER, Color.WHITE);
        btnResume = createPillButton("Devam Et", COLOR_GREEN, Color.WHITE);
        btnSpeak = createPillButton("Konuş", COLOR_BLUE, Color.WHITE);

        btnPause.setOnClickListener(v -> controller.triggerPauseStop());
        btnResume.setOnClickListener(v -> controller.triggerResume());
        btnSpeak.setOnClickListener(v -> controller.triggerSpeak(""));

        row1.addView(btnPause, weightedBtnParams(0, dp(4)));
        row1.addView(btnResume, weightedBtnParams(dp(4), dp(4)));
        row1.addView(btnSpeak, weightedBtnParams(dp(4), 0));
        controlsCard.addView(row1);

        btnMicToggle = createPillButton("Dinlemeyi Durdur", COLOR_NAVY, Color.WHITE);
        btnMicToggle.setOnClickListener(v -> {
            if (controller.isListening()) {
                userStoppedMic = true;
                controller.stopSession();
            } else {
                userStoppedMic = false;
                ensureMicPermissionAndStart();
            }
        });
        LinearLayout.LayoutParams micLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        micLp.setMargins(0, dp(8), 0, 0);
        controlsCard.addView(btnMicToggle, micLp);

        root.addView(controlsCard, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        setContentView(root);
    }

    private void renderState(ConversationController.State state, String subtitle) {
        statusSubtitle.setText(subtitle);
        switch (state) {
            case IDLE_LISTENING:
                statusBadge.setText("DİNLİYOR");
                statusBadge.setBackground(roundedRect(COLOR_GREEN, dp(12), 0, 0));
                btnMicToggle.setText("Dinlemeyi Durdur");
                btnMicToggle.setBackground(roundedRect(COLOR_NAVY, dp(12), 0, 0));
                break;
            case SPEAKING:
                statusBadge.setText("KONUŞUYOR");
                statusBadge.setBackground(roundedRect(COLOR_BLUE, dp(12), 0, 0));
                btnMicToggle.setText("Dinlemeyi Durdur");
                btnMicToggle.setBackground(roundedRect(COLOR_NAVY, dp(12), 0, 0));
                break;
            case PAUSED_MUTED:
                statusBadge.setText("SESSİZ / DURDU");
                statusBadge.setBackground(roundedRect(COLOR_AMBER, dp(12), 0, 0));
                btnMicToggle.setText("Dinlemeyi Durdur");
                btnMicToggle.setBackground(roundedRect(COLOR_NAVY, dp(12), 0, 0));
                break;
            case THINKING:
                statusBadge.setText("DÜŞÜNÜYOR");
                statusBadge.setBackground(roundedRect(0xFF475569, dp(12), 0, 0));
                break;
            case STOPPED:
                statusBadge.setText("KAPALI");
                statusBadge.setBackground(roundedRect(COLOR_RED, dp(12), 0, 0));
                micLevelBar.setProgress(0);
                btnMicToggle.setText("Dinlemeyi Başlat");
                btnMicToggle.setBackground(roundedRect(COLOR_GREEN, dp(12), 0, 0));
                break;
            default:
                statusBadge.setText("HAZIRLANIYOR");
                statusBadge.setBackground(roundedRect(COLOR_BLUE, dp(12), 0, 0));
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
        bubble.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        bubble.setPadding(dp(13), dp(9), dp(13), dp(9));
        bubble.setMaxWidth(Math.round(getResources().getDisplayMetrics().widthPixels * 0.84f));
        if (fromUser) {
            bubble.setTextColor(Color.WHITE);
            bubble.setBackground(roundedRect(COLOR_NAVY, dp(16), 0, 0));
        } else {
            bubble.setTextColor(0xFF102A43);
            bubble.setBackground(roundedRect(Color.WHITE, dp(16), dp(1), 0xFFD4E1F0));
        }

        row.addView(bubble);
        chatContainer.addView(row, rowLp);

        // Keep UI lightweight on long conversations
        while (chatContainer.getChildCount() > 60) {
            chatContainer.removeViewAt(0);
        }
        chatScroll.post(() -> chatScroll.fullScroll(View.FOCUS_DOWN));
    }

    private void openWebsite() {
        try {
            new CustomTabsIntent.Builder().build().launchUrl(this, Uri.parse(YakutApiClient.SITE_ORIGIN));
        } catch (Exception e) {
            statusSubtitle.setText("Web sitesi açılamadı");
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
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setPadding(dp(10), dp(10), dp(10), dp(10));
        b.setMinHeight(0);
        b.setMinimumHeight(dp(42));
        b.setBackground(roundedRect(bgColor, dp(12), 0, 0));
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
