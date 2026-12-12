package tr.com.kumtas.yakut;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import tr.com.kumtas.yakut.net.YakutApiClient;
import tr.com.kumtas.yakut.voice.CommandParser;
import tr.com.kumtas.yakut.voice.FullDuplexAec3Engine;
import tr.com.kumtas.yakut.voice.KumtasKnowledgeBase;
import tr.com.kumtas.yakut.voice.SedaTurkishRecognizer;
import tr.com.kumtas.yakut.voice.VoiceAudioSession;

/**
 * Full-duplex Turkish voice controller for Kumtaş İnşaat | Yakut (v6.0 WebRTC AEC3):
 *
 * - MODE_NORMAL + USAGE_MEDIA 48 kHz low-latency loudspeaker (loud, warm, crystal-clear Emel voice).
 * - Synchronized 10ms lock-step Google WebRTC C++ AEC3 (20-30 dB echo cancellation without Xiaomi VoIP HAL).
 * - True conversational barge-in: user can say "dur"/"sus" OR jump in with a new question mid-sentence —
 *   Yakut silences itself in <15ms, listens cleanly, stays paused on "dur"/"sus" (preserving exact word
 *   cursor for "devam et"), answers new questions immediately, and auto-resumes on accidental noise bumps.
 * - Strictly Kumtaş İnşaat & kentsel dönüşüm scope (198 bundled Emel MP3s for 0ms answers + site-scoped /chat).
 */
public final class ConversationController {
    private static final String TAG = "YakutController";

    public enum State {
        INITIALIZING,
        IDLE_LISTENING,
        THINKING,
        SPEAKING,
        PAUSED_MUTED,
        STOPPED
    }

    public interface UiCallbacks {
        void onStateChanged(State state, String subtitle);
        void onMicLevel(float level01);
        default void onSpeakerLevel(float level01) {}
        void onPartialHeard(String partialText);
        void onDiagnostics(String diagLine);
        void onCommandTriggered(String commandLabel);
        void onChatMessage(boolean fromUser, String text);
        void onNavigatePage(String pagePath);
        void onError(String message);
    }

    private static final String SYSTEM_REFERENCE =
            "Kumtaş İnşaat resmi bilgileri: 2004 yılında kuruldu, merkez ofis Kocasinan Merkez Mah. Mahmutbey Cad. No:245/A Bahçelievler İstanbul, ofis telefonu 0212 955 55 99, WhatsApp 0543 181 34 85. "
                    + "Faaliyet alanları: kentsel dönüşüm, 6306 sayılı kanun, Yarısı Bizden destekleri, kat karşılığı inşaat, konut ve sanayi yapıları (Bahçelievler, Bağcılar, Bakırköy, Avcılar, Esenler, Güngören, Küçükçekmece, Yenibosna, Zeytinburnu ve Bursa Şişecam). "
                    + "Kullanıcı Kumtaş İnşaat sorarsa bu bilgilerle, hava durumu/döviz/haber/genel sohbet sorarsa da doğal, samimi ve kısa (1-2 cümle) cevap ver. Konuşma geçmişindeki kullanıcı tarafından açıkça belirtilen kişi ve ilişkileri dikkate al; tahmin etme. Kısa takip sorularını önceki konuya bağla. Kullanıcı düzeltirse son bilgiyi esas al. Güncel hava, maç skoru ve haber gibi doğrulanması gereken bilgiler için WEB_ARAMASI_GEREKLI yaz. Bilmediğin bilgiyi uydurma.";

    private static final String DEFAULT_GREETING =
            "Merhaba, hoş geldiniz. Ben Kumtaş İnşaat dijital asistanınız Yakut. Sizin için ne yapabilirim?";

    private final UiCallbacks ui;
    private final Context memoryContext;
    private final KumtasKnowledgeBase knowledgeBase;
    private final VoiceAudioSession audioSession;
    private final SedaTurkishRecognizer sedaRecognizer;
    private final FullDuplexAec3Engine duplexEngine;

    private final ExecutorService sttExecutor = Executors.newFixedThreadPool(3, r -> new Thread(r, "Yakut-WhisperSTT"));
    private final ExecutorService sedaStopExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "Yakut-SedaStop"));
    private final ExecutorService chatExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "Yakut-Chat"));

    private final AtomicInteger turnSeq = new AtomicInteger(0);
    private final AtomicInteger sttInFlight = new AtomicInteger(0);
    private final Object lock = new Object();

    private volatile State state = State.STOPPED;
    private volatile boolean greeted = false;
    private volatile boolean pendingBargeInVerify = false;
    private volatile boolean wakeWordOnly = false;
    private volatile boolean hardwareDspMode = true;
    private volatile long activeListenUntilMs = 0L;
    private volatile long standbySttBackoffUntilMs = 0L;
    private volatile int consecutiveRejectedStandby = 0;
    private volatile long lastPlaybackEndedMs = 0L;
    private volatile String lastSpokenSentence = "";
    private volatile String recentSpokenCombined = "";
    private final java.util.Deque<String> recentSpokenQueue = new java.util.ArrayDeque<>(4);
    private volatile long lastCommandAtMs = 0L;
    private volatile CommandParser.Action lastCommandAction = CommandParser.Action.NONE;

    private List<String> heldPausedSentences = null;
    private final List<JSONObject> chatHistory = new ArrayList<>();

    public ConversationController(Context context, UiCallbacks ui) {
        this.ui = ui;
        this.memoryContext = context.getApplicationContext();
        this.knowledgeBase = new KumtasKnowledgeBase(context);
        this.audioSession = new VoiceAudioSession(context);
        this.sedaRecognizer = new SedaTurkishRecognizer(context);

        this.duplexEngine = new FullDuplexAec3Engine(context, new FullDuplexAec3Engine.Listener() {
            @Override
            public void onEngineStarted(boolean aec3Ready, boolean kwsReady, String statusNote) {
                ui.onDiagnostics(statusNote
                        + " | VAD:" + (kwsReady ? "Hazır" : "Yükleniyor")
                        + " Seda:" + sedaRecognizer.getStatus());
                // Speak welcome IMMEDIATELY on high-priority fetchExecutor; warm TLS & prefetch AFTER!
                if (!greeted) {
                    greeted = true;
                    String welcome = knowledgeBase.getPhrase("welcome", DEFAULT_GREETING);
                    speakPhrasesDirectly(Collections.singletonList(welcome), false);
                } else if (state == State.INITIALIZING || state == State.STOPPED) {
                    enterIdleState();
                }
                sttExecutor.execute(YakutApiClient::warmUp);
                prefetchPopularBundledClips();
            }

            @Override
            public void onPlaybackStarted(String sentence) {
                lastSpokenSentence = sentence;
                synchronized (recentSpokenQueue) {
                    if (sentence != null && !sentence.trim().isEmpty()) {
                        if (recentSpokenQueue.size() >= 4) {
                            recentSpokenQueue.pollFirst();
                        }
                        recentSpokenQueue.offerLast(sentence.trim());
                        StringBuilder sb = new StringBuilder();
                        for (String s : recentSpokenQueue) {
                            if (sb.length() > 0) sb.append(' ');
                            sb.append(s);
                        }
                        recentSpokenCombined = sb.toString();
                    }
                }
                pendingBargeInVerify = false;
                setState(State.SPEAKING, "Konuşuyor — araya girip konuşabilir veya \"dur\" diyebilirsiniz");
            }

            @Override
            public void onPlaybackPaused(boolean triggeredByBargeIn) {
                lastPlaybackEndedMs = SystemClock.elapsedRealtime();
                if (triggeredByBargeIn) {
                    pendingBargeInVerify = true;
                    activeListenUntilMs = SystemClock.elapsedRealtime() + 20_000L;
                    ui.onCommandTriggered("Araya girildi");
                    setState(State.PAUSED_MUTED, "Araya girdiniz — sorunuzu dinliyorum...");
                } else {
                    pendingBargeInVerify = false;
                    setState(State.PAUSED_MUTED, "Duraklatıldı — soru sorabilir veya \"devam et\" diyebilirsiniz");
                }
            }

            @Override
            public void onPlaybackResumed() {
                pendingBargeInVerify = false;
                setState(State.SPEAKING, "Devam ediyor — araya girip konuşabilir veya \"dur\" diyebilirsiniz");
            }

            @Override
            public void onPlaybackFinished(boolean completedNaturally) {
                lastPlaybackEndedMs = SystemClock.elapsedRealtime();
                pendingBargeInVerify = false;
                if (state == State.SPEAKING) {
                    enterIdleState();
                }
            }

            @Override
            public void onMicLevel(float level01) {
                ui.onMicLevel(level01);
            }

            @Override
            public void onSpeakerLevel(float level01) {
                ui.onSpeakerLevel(level01);
            }

            @Override
            public void onSpeechActivity(boolean speakingNow) {
                if (speakingNow) {
                    ui.onPartialHeard("Sesiniz algılanıyor...");
                } else if (sttInFlight.get() == 0) {
                    ui.onPartialHeard("");
                }
            }

            @Override
            public void onDiagnostics(String diagLine) {
                String lh = sedaRecognizer.getLastHeard();
                String tag = (lh != null && !lh.isEmpty())
                        ? " [" + (lh.length() > 14 ? lh.substring(0, 14) : lh) + "]"
                        : "";
                ui.onDiagnostics(diagLine + " Seda:" + sedaRecognizer.getStatus() + tag);
            }

            @Override
            public boolean onKeywordSpotted(String keyword) {
                return handleInstantKeyword(keyword);
            }

            @Override
            public void onSpeechSegment(float[] samples16k, boolean triggeredByBargeIn) {
                handleCapturedSegment(samples16k, triggeredByBargeIn);
            }

            @Override
            public void onError(String message) {
                ui.onError(message);
            }
        });

        this.duplexEngine.setHardwareDspMode(this.hardwareDspMode);
        this.duplexEngine.setBeforeOpenHook(() -> {
            VoiceAudioSession.AudioMode mode = hardwareDspMode
                    ? VoiceAudioSession.AudioMode.HW_DSP_VOIP
                    : VoiceAudioSession.AudioMode.MEDIA_SW_AEC3;
            audioSession.start(mode);
        });
    }

    public State getState() {
        return state;
    }

    public boolean isListening() {
        return duplexEngine.isRunning();
    }

    public boolean isHardwareDspMode() {
        return hardwareDspMode;
    }

    public void setHardwareDspMode(boolean enabled) {
        if (this.hardwareDspMode == enabled) return;
        this.hardwareDspMode = enabled;
        duplexEngine.setHardwareDspMode(enabled);
        ui.onCommandTriggered(enabled ? "DSP Modu (Donanımsal AEC)" : "Medya Modu (WebRTC AEC3)");
        if (duplexEngine.isRunning()) {
            turnSeq.incrementAndGet();
            pendingBargeInVerify = false;
            setState(State.INITIALIZING, enabled
                    ? "Donanımsal DSP yankı iptali açılıyor..."
                    : "Medya + WebRTC AEC3 moduna geçiliyor...");
            duplexEngine.restart();
        }
    }

    public boolean isWakeWordOnly() {
        return wakeWordOnly;
    }

    public void setWakeWordOnly(boolean enabled) {
        this.wakeWordOnly = enabled;
        this.activeListenUntilMs = 0L;
        if (state == State.IDLE_LISTENING) {
            enterIdleState();
        } else if (duplexEngine != null) {
            duplexEngine.setWakeWordStandby(enabled);
        }
    }

    private boolean isActiveListenWindowOpen() {
        return !wakeWordOnly || SystemClock.elapsedRealtime() < activeListenUntilMs;
    }

    private void enterIdleState() {
        boolean active = isActiveListenWindowOpen();
        if (active) {
            setState(State.IDLE_LISTENING, "Sizi dinliyorum — sorunuzu söyleyin");
        } else {
            setState(State.IDLE_LISTENING, "Bekliyorum — \"Yakut\" diye seslenin (dış sesler kapalı)");
        }
    }

    private void openActiveListenTurn(boolean speakPrompt) {
        activeListenUntilMs = SystemClock.elapsedRealtime() + 14_000L;
        ui.onCommandTriggered("Yakut dinliyor");
        if (speakPrompt) {
            String ack = knowledgeBase.getPhrase("social-merhaba", "Merhaba, sizi dinliyorum.");
            speakPhrasesDirectly(Collections.singletonList(ack), true);
        } else {
            setState(State.IDLE_LISTENING, "Sizi dinliyorum — sorunuzu söyleyin");
        }
    }

    public void startSession() {
        audioSession.start(hardwareDspMode
                ? VoiceAudioSession.AudioMode.HW_DSP_VOIP
                : VoiceAudioSession.AudioMode.MEDIA_SW_AEC3);
        if (state == State.STOPPED || state == State.INITIALIZING) {
            setState(State.INITIALIZING, hardwareDspMode
                    ? "Donanımsal DSP yankı iptali ve mikrofon açılıyor..."
                    : "WebRTC AEC3 ve mikrofon açılıyor...");
        }
        duplexEngine.start();
    }

    public void stopSession() {
        turnSeq.incrementAndGet();
        pendingBargeInVerify = false;
        activeListenUntilMs = 0L;
        duplexEngine.stop();
        audioSession.stop();
        synchronized (lock) {
            heldPausedSentences = null;
        }
        setState(State.STOPPED, "Dinleme durduruldu");
        ui.onDiagnostics("Ses motoru durduruldu");
    }

    public void release() {
        stopSession();
        sttExecutor.shutdownNow();
        sedaStopExecutor.shutdownNow();
        chatExecutor.shutdownNow();
        sedaRecognizer.close();
        duplexEngine.release();
    }

    // ---- Command Triggers ----

    public void triggerPauseStop() {
        synchronized (lock) {
            pendingBargeInVerify = false;
            activeListenUntilMs = 0L;
            duplexEngine.pausePlayback();
            setState(State.PAUSED_MUTED, "Duraklatıldı — \"devam et\" veya \"konuş\" deyin");
        }
        ui.onCommandTriggered("Sus / Dur");
    }

    public void triggerResume() {
        List<String> held = null;
        boolean resumedTrack;
        synchronized (lock) {
            pendingBargeInVerify = false;
            resumedTrack = duplexEngine.resumePlayback();
            if (!resumedTrack && heldPausedSentences != null && !heldPausedSentences.isEmpty()) {
                held = heldPausedSentences;
                heldPausedSentences = null;
            }
        }
        ui.onCommandTriggered("Devam et");
        if (resumedTrack) {
            setState(State.SPEAKING, "Devam ediyor — araya girebilir veya \"dur\" diyebilirsiniz");
        } else if (held != null) {
            setState(State.SPEAKING, "Devam ediyor — araya girebilir veya \"dur\" diyebilirsiniz");
            duplexEngine.speakSentences(held, this::fetchBundledOrLiveMp3);
        } else {
            enterIdleState();
        }
    }

    public void triggerSpeak(String optionalFollowupQuestion) {
        if (optionalFollowupQuestion != null && !optionalFollowupQuestion.trim().isEmpty()) {
            ui.onCommandTriggered("Konuş");
            synchronized (lock) {
                heldPausedSentences = null;
                pendingBargeInVerify = false;
            }
            duplexEngine.cancelPlayback();
            submitUserQuestion(optionalFollowupQuestion.trim());
            return;
        }

        List<String> held = null;
        boolean resumedTrack;
        synchronized (lock) {
            pendingBargeInVerify = false;
            resumedTrack = duplexEngine.resumePlayback();
            if (!resumedTrack && heldPausedSentences != null && !heldPausedSentences.isEmpty()) {
                held = heldPausedSentences;
                heldPausedSentences = null;
            }
        }
        if (resumedTrack) {
            ui.onCommandTriggered("Konuş");
            setState(State.SPEAKING, "Konuşuyor — araya girebilir veya \"dur\" diyebilirsiniz");
        } else if (held != null) {
            ui.onCommandTriggered("Konuş");
            setState(State.SPEAKING, "Konuşuyor — araya girebilir veya \"dur\" diyebilirsiniz");
            duplexEngine.speakSentences(held, this::fetchBundledOrLiveMp3);
        } else {
            // Tapping "Konuş" while idle opens an immediate 1-turn active listening window without needing "Yakut"
            openActiveListenTurn(false);
        }
    }

    public static final boolean VOICE_PAGE_NAVIGATION_ENABLED = true;

    public void speakPageSummary(String currentUrl) {
        String key = topicKeyForPagePath(currentUrl);
        speakTopicByKey(key);
    }

    public void speakTopicByKey(String topicKey) {
        if (topicKey == null || topicKey.trim().isEmpty()) return;
        String phrase = knowledgeBase.getPhrase(topicKey, "");
        if (phrase.isEmpty()) return;
        turnSeq.incrementAndGet();
        synchronized (lock) {
            heldPausedSentences = null;
            pendingBargeInVerify = false;
            activeListenUntilMs = 0L;
        }
        duplexEngine.cancelPlayback();
        speakPhrasesDirectly(Collections.singletonList(phrase), false);
    }

    // ---- Instant Local Vosk Turkish Streaming Commands ----

    private boolean handleInstantKeyword(String rawKeyword) {
        String kw = CommandParser.normalize(rawKeyword);
        State cur = state;

        if (kw.equals("sus") || kw.equals("dur")) {
            if (cur != State.SPEAKING && cur != State.THINKING && !duplexEngine.isPaused()) return false;
            if (isDuplicateCommand(CommandParser.Action.PAUSE_STOP)) return true;
            Log.i(TAG, "Instant Vosk stop: " + rawKeyword);
            synchronized (lock) {
                pendingBargeInVerify = false;
                activeListenUntilMs = 0L;
                duplexEngine.pausePlayback();
                setState(State.PAUSED_MUTED, "Duraklatıldı — \"devam et\" veya \"konuş\" deyin");
            }
            ui.onPartialHeard("Komut: " + rawKeyword + " (Vosk)");
            ui.onCommandTriggered("Sus / Dur (Vosk)");
            return true;
        }
        if (kw.equals("devam et")) {
            if (cur != State.PAUSED_MUTED) return false;
            if (isDuplicateCommand(CommandParser.Action.RESUME)) return true;
            Log.i(TAG, "Instant Vosk resume: " + rawKeyword);
            triggerResume();
            return true;
        }
        if (kw.equals("yakut")) {
            if (cur == State.SPEAKING || duplexEngine.isPlaying()) {
                Log.i(TAG, "Instant Vosk playback wake-word [yakut] -> pause & listen");
                synchronized (lock) {
                    pendingBargeInVerify = false;
                    duplexEngine.pausePlayback();
                }
                ui.onPartialHeard("Komut: Yakut (Vosk)");
                openActiveListenTurn(false);
                return true;
            }
            if (cur != State.IDLE_LISTENING || isActiveListenWindowOpen()) return false;
            Log.i(TAG, "Instant Vosk wake-word [yakut]");
            openActiveListenTurn(true);
            return true;
        }
        return false;
    }

    // ---- On-Device Seda + Whisper Large v3 Turbo Hybrid STT (Supports Seamless Barge-In Q&A!) ----

    private void handleCapturedSegment(float[] samples16k, boolean triggeredByBargeIn) {
        if (state == State.STOPPED || state == State.INITIALIZING) return;
        if (samples16k == null || samples16k.length == 0) return;

        boolean isStandbyCheck = !triggeredByBargeIn && !isActiveListenWindowOpen() && state == State.IDLE_LISTENING;
        if (isStandbyCheck && SystemClock.elapsedRealtime() < standbySttBackoffUntilMs) {
            return;
        }
        if (sttInFlight.get() >= 3) {
            return;
        }

        sttInFlight.incrementAndGet();
        if (triggeredByBargeIn || isActiveListenWindowOpen() || state == State.PAUSED_MUTED) {
            ui.onPartialHeard("Anlaşılıyor...");
        }
        final boolean nearRecentPlayback = (SystemClock.elapsedRealtime() - lastPlaybackEndedMs) < 2500L;
        final String ownAtCapture = (triggeredByBargeIn || nearRecentPlayback) ? recentSpokenCombined : "";
        final long sttStartMs = SystemClock.elapsedRealtime();

        sttExecutor.execute(() -> {
            String sedaClean = "";
            float[] asrSamples = tr.com.kumtas.yakut.voice.AudioConditioner.conditionClip(samples16k);
            try {
                // 1. Run fast on-device Seda (~50ms, 100% offline) first for instant stop/resume/page/bundled answers
                boolean sedaReady = sedaRecognizer.isReady();
                if (sedaReady) {
                    String sedaRaw = sedaRecognizer.transcribeClip(asrSamples);
                    long sedaMs = SystemClock.elapsedRealtime() - sttStartMs;
                    sedaClean = repairKumtasTranscript(sedaRaw);

                    // Silent / paused / post-barge self-echo filter
                    if (!sedaClean.isEmpty() && !ownAtCapture.isEmpty()
                            && CommandParser.isLikelySelfEcho(sedaClean, ownAtCapture)) {
                        Log.i(TAG, "Seda ignored post-playback self-echo (" + sedaMs + "ms): " + sedaClean);
                        if (!triggeredByBargeIn) {
                            ui.onPartialHeard("");
                            return;
                        }
                        sedaClean = "";
                    }

                    // Instant ~50ms offline route for stop/resume, bare "Yakut", direct pages, and bundled Kumtaş knowledge
                    if (!sedaClean.isEmpty()) {
                        State cur = state;
                        boolean pausedNow = (cur == State.PAUSED_MUTED);
                        CommandParser.ParsedCommand localCmd = CommandParser.parse(
                                sedaClean, false, triggeredByBargeIn || cur == State.SPEAKING || cur == State.THINKING, pausedNow, ownAtCapture);
                        CommandParser.WakeWordResult localWake = CommandParser.extractWakeWord(sedaClean);
                        String candidate = localWake.matched ? localWake.remainder : sedaClean;
                        boolean isBareYakut = triggeredByBargeIn && localWake.matched && localWake.remainder.isEmpty();
                        boolean isDirectPage = VOICE_PAGE_NAVIGATION_ENABLED
                                && matchNavigationPage(candidate) != null && isExplicitPageCommand(candidate);
                        List<String> bundledHit = (!pausedNow && cur != State.SPEAKING) || triggeredByBargeIn
                                ? knowledgeBase.matchQuestion(candidate) : null;
                        boolean hasBundledHit = bundledHit != null && !bundledHit.isEmpty();

                        if (localCmd.action != CommandParser.Action.NONE || isBareYakut || isDirectPage || hasBundledHit) {
                            if (triggeredByBargeIn || isActiveListenWindowOpen() || pausedNow) {
                                ui.onPartialHeard(sedaClean + " (" + sedaMs + "ms · Seda)");
                            }
                            Log.i(TAG, "Seda instant local route in " + sedaMs + "ms (barge=" + triggeredByBargeIn + "): " + sedaClean);
                            handleWhisperText(sedaClean, triggeredByBargeIn, ownAtCapture);
                            return;
                        }
                    }
                }

                // 2. Full open-ended Turkish questions (including mid-speech barge-in questions!):
                //    Transcribe accurately with Whisper Large v3 Turbo, with automatic offline Seda fallback!
                String text = YakutApiClient.transcribeWhisper(asrSamples);
                long sttMs = SystemClock.elapsedRealtime() - sttStartMs;
                String clean = repairKumtasTranscript(text == null ? "" : text.trim());
                if (clean.isEmpty() && !sedaClean.isEmpty()) {
                    clean = sedaClean;
                }

                boolean isEcho = !clean.isEmpty() && !ownAtCapture.isEmpty()
                        && CommandParser.isLikelySelfEcho(clean, ownAtCapture);
                if (isEcho) {
                    Log.i(TAG, "Ignored post-playback self-echo: " + clean);
                    ui.onPartialHeard("");
                    if (triggeredByBargeIn) {
                        handleWhisperText("", true, ownAtCapture);
                    }
                    return;
                }
                boolean showHeard = (triggeredByBargeIn || isActiveListenWindowOpen() || state == State.PAUSED_MUTED)
                        && !CommandParser.isWhisperHallucination(clean);
                if (showHeard) {
                    ui.onPartialHeard(clean.isEmpty() ? "" : (clean + " (" + sttMs + "ms)"));
                }

                Log.i(TAG, "Whisper heard in " + sttMs + "ms (barge=" + triggeredByBargeIn + "): " + clean);
                handleWhisperText(clean, triggeredByBargeIn, ownAtCapture);
            } catch (Exception e) {
                String msg = e.getMessage() == null ? "" : e.getMessage();
                Log.w(TAG, "Whisper /stop-stt error: " + msg);
                if (!sedaClean.isEmpty()) {
                    long totalMs = SystemClock.elapsedRealtime() - sttStartMs;
                    if (triggeredByBargeIn || isActiveListenWindowOpen() || state == State.PAUSED_MUTED) {
                        ui.onPartialHeard(sedaClean + " (" + totalMs + "ms · Seda)");
                    }
                    Log.i(TAG, "Fell back to local Seda transcript: " + sedaClean);
                    handleWhisperText(sedaClean, triggeredByBargeIn, ownAtCapture);
                    return;
                }
                if (triggeredByBargeIn) {
                    handleWhisperText("", true, ownAtCapture);
                } else {
                    ui.onPartialHeard("");
                }
                if (msg.contains("429")) {
                    standbySttBackoffUntilMs = SystemClock.elapsedRealtime() + 8_000L;
                    ui.onDiagnostics("STT kısa bekleme (Seda yerel aktif)");
                } else {
                    ui.onDiagnostics("STT hata: " + msg);
                }
            } finally {
                sttInFlight.decrementAndGet();
            }
        });
    }

    private void prefetchPopularBundledClips() {
        String[] keys = {
                "kurumsal", "kentsel-donusum", "bilgi-1", "bilgi-2", "projelerimiz",
                "hizmetlerimiz", "iletisim", "adres", "social-merhaba", "social-nasilsin"
        };
        for (String key : keys) {
            String phrase = knowledgeBase.getPhrase(key, "");
            if (!phrase.isEmpty()) {
                duplexEngine.prefetchPhrase(phrase, this::fetchBundledOnlyMp3);
            }
        }
    }

    private byte[] fetchBundledOnlyMp3(String phrase) {
        return knowledgeBase.loadBundledMp3(phrase);
    }

    private void handleWhisperText(String rawText, boolean triggeredByBargeIn, String ownText) {
        // 1. NATURAL BARGE-IN RESULT (Yakut was already silenced in ~155ms by Silero VAD!):
        //    - "dur" / "sus" / "bekle" -> stay paused with exact cursor saved for "devam et" or new question.
        //    - Bare "Yakut" / "Pardon" -> stay SILENT in active listening waiting for the user's question!
        //    - ANY full question -> answer IMMEDIATELY (no automatic website page switching!).
        if (triggeredByBargeIn) {
            pendingBargeInVerify = false;
            if (rawText.isEmpty() || CommandParser.isWhisperHallucination(rawText)) {
                setState(State.PAUSED_MUTED, "Sizi dinliyorum — sorunuzu söyleyin veya \"devam et\" deyin");
                return;
            }

            CommandParser.ParsedCommand cmd = CommandParser.parse(rawText, false, true, true, ownText);
            if (cmd.action == CommandParser.Action.PAUSE_STOP) {
                if (!isDuplicateCommand(CommandParser.Action.PAUSE_STOP)) {
                    ui.onPartialHeard("Komut: " + rawText);
                    ui.onCommandTriggered("Sus / Dur");
                }
                setState(State.PAUSED_MUTED, "Duraklatıldı — soru sorabilir veya \"devam et\" diyebilirsiniz");
                return;
            }
            if (cmd.action == CommandParser.Action.RESUME) {
                if (!isDuplicateCommand(CommandParser.Action.RESUME)) {
                    ui.onPartialHeard("Komut: " + rawText);
                    triggerResume();
                }
                return;
            }

            CommandParser.WakeWordResult wake = CommandParser.extractWakeWord(rawText);
            String question = wake.matched ? wake.remainder : rawText;
            String normQ = CommandParser.normalize(question);

            // Bare "Yakut" / "Hey Yakut" / "Pardon" -> stay quietly paused and listen for the user's question!
            if ((wake.matched && normQ.isEmpty())
                    || normQ.equals("pardon") || normQ.equals("afedersin") || normQ.equals("affedersin")
                    || normQ.equals("alo") || normQ.equals("hey")) {
                activeListenUntilMs = SystemClock.elapsedRealtime() + 20_000L;
                ui.onCommandTriggered("Yakut dinliyor");
                ui.onPartialHeard("Yakut dinliyor — sorunuzu söyleyin");
                setState(State.PAUSED_MUTED, "Sizi dinliyorum — sorunuzu söyleyin (veya \"devam et\")");
                return;
            }

            // Full question or direct page command spoken mid-interruption -> answer / open page immediately!
            String directPage = VOICE_PAGE_NAVIGATION_ENABLED ? matchNavigationPage(question) : null;
            boolean isDirectPageCmd = directPage != null && isExplicitPageCommand(question);
            if (isDirectPageCmd || normQ.length() >= 4) {
                ui.onPartialHeard(rawText);
                submitUserQuestion(question);
                return;
            }

            // Short ambiguous utterance -> remain quietly ready for the user's question or "devam et"
            setState(State.PAUSED_MUTED, "Sizi dinliyorum — sorunuzu söyleyin (veya \"devam et\")");
            return;
        }

        // 2. Normal IDLE_LISTENING or PAUSED_MUTED speech
        if (rawText.isEmpty() || CommandParser.isWhisperHallucination(rawText)) return;

        State cur = state;
        boolean paused = (cur == State.PAUSED_MUTED);

        CommandParser.ParsedCommand cmd = CommandParser.parse(rawText, false, cur == State.SPEAKING || cur == State.THINKING, paused, ownText);
        if (cmd.action == CommandParser.Action.PAUSE_STOP) {
            if (!paused && !isDuplicateCommand(CommandParser.Action.PAUSE_STOP)) {
                ui.onPartialHeard("Komut: " + rawText);
                triggerPauseStop();
            }
            return;
        }
        // Never allow a late in-flight Whisper transcript to interrupt active SPEAKING state and cause a self-loop!
        if (cur == State.SPEAKING) {
            Log.i(TAG, "Ignored late non-stop transcript during SPEAKING: " + rawText);
            return;
        }
        if (cmd.action == CommandParser.Action.RESUME) {
            if (paused && !isDuplicateCommand(CommandParser.Action.RESUME)) {
                ui.onPartialHeard("Komut: " + rawText);
                triggerResume();
            }
            return;
        }
        if (cmd.action == CommandParser.Action.SPEAK) {
            if (!cmd.remainder.isEmpty()) {
                if (!wakeWordOnly || CommandParser.extractWakeWord(rawText).matched) {
                    if (!isDuplicateCommand(CommandParser.Action.SPEAK)) {
                        triggerSpeak(cmd.remainder);
                    }
                }
                return;
            } else if (paused) {
                if (!isDuplicateCommand(CommandParser.Action.SPEAK)) {
                    triggerSpeak("");
                }
                return;
            }
        }

        CommandParser.WakeWordResult wake = CommandParser.extractWakeWord(rawText);
        String candidateText = wake.matched ? wake.remainder : rawText;
        String directPage = VOICE_PAGE_NAVIGATION_ENABLED ? matchNavigationPage(candidateText) : null;
        boolean isDirectPageCmd = directPage != null && isExplicitPageCommand(candidateText);

        if (paused) {
            if (isDirectPageCmd) {
                ui.onPartialHeard(rawText);
                submitUserQuestion(candidateText);
                return;
            }
            if (wake.matched && !wake.remainder.isEmpty()) {
                ui.onPartialHeard(rawText);
                submitUserQuestion(wake.remainder);
                return;
            }
            if (wake.matched && wake.remainder.isEmpty()) {
                activeListenUntilMs = SystemClock.elapsedRealtime() + 20_000L;
                ui.onCommandTriggered("Yakut dinliyor");
                setState(State.PAUSED_MUTED, "Sizi dinliyorum — sorunuzu söyleyin (veya \"devam et\")");
                return;
            }
            // When paused, allow asking a fresh question directly without needing "Yakut"
            if (!wakeWordOnly && CommandParser.normalize(rawText).length() >= 4) {
                ui.onPartialHeard(rawText);
                submitUserQuestion(rawText);
                return;
            }
            Log.i(TAG, "Paused — ignored non-command: " + rawText);
            return;
        }

        if (SystemClock.elapsedRealtime() - lastPlaybackEndedMs < 2500L) {
            if (!ownText.isEmpty() && CommandParser.isLikelySelfEcho(rawText, ownText)) {
                return;
            }
        }

        if (isDirectPageCmd) {
            consecutiveRejectedStandby = 0;
            standbySttBackoffUntilMs = 0L;
            ui.onPartialHeard(rawText);
            submitUserQuestion(candidateText);
            return;
        }

        // Optional Wake-Word Gate (only active if user explicitly toggled "İsim: AÇIK")
        if (!isActiveListenWindowOpen()) {
            if (!wake.matched) {
                consecutiveRejectedStandby++;
                if (consecutiveRejectedStandby >= 3) {
                    standbySttBackoffUntilMs = SystemClock.elapsedRealtime() + 2_200L;
                }
                Log.i(TAG, "Standby — ignored outside voice without 'Yakut': " + rawText);
                ui.onPartialHeard("Dış ses yoksayıldı — \"Yakut, ...\" deyin");
                return;
            }
            consecutiveRejectedStandby = 0;
            standbySttBackoffUntilMs = 0L;
            ui.onPartialHeard(rawText);
            if (wake.remainder.isEmpty()) {
                openActiveListenTurn(true);
                return;
            }
            CommandParser.ParsedCommand subCmd = CommandParser.parse(wake.remainder, false, false, false, "");
            if (subCmd.action == CommandParser.Action.SPEAK && !subCmd.remainder.isEmpty()) {
                submitUserQuestion(subCmd.remainder);
                return;
            }
            if (subCmd.action == CommandParser.Action.PAUSE_STOP) {
                triggerPauseStop();
                return;
            }
            if (subCmd.action == CommandParser.Action.RESUME) {
                triggerResume();
                return;
            }
            submitUserQuestion(wake.remainder);
            return;
        }

        consecutiveRejectedStandby = 0;
        standbySttBackoffUntilMs = 0L;

        // Open conversation mode (default): strip optional "Yakut" prefix if present and answer naturally
        String question = wake.matched ? wake.remainder : rawText;
        if (wake.matched && question.isEmpty()) {
            openActiveListenTurn(true);
            return;
        }
        String norm = CommandParser.normalize(question);
        if (norm.length() < 4 && !norm.equals("sss") && !norm.equals("alo")) return;
        submitUserQuestion(question);
    }

    // Android ICU regex rejects Java's (?U) inline flag with PatternSyntaxException!
    // Use standard CASE_INSENSITIVE | UNICODE_CASE with explicit Unicode letter/digit boundaries.
    private static final int ANDROID_UNICODE_CI = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
    private static final Pattern KUMTAS_MISHEAR_PATTERN = Pattern.compile(
            "(?<![\\p{L}\\p{N}_])(?:komutaj|komuta[sş]|kumtaj|kumtas|kum\\s+ta[sş][ıi]?|kunta[sş]|gumta[sş]|gümta[sş]|kumta[cç]|komta[cç]|komta[sş])(?![\\p{L}\\p{N}_])",
            ANDROID_UNICODE_CI
    );
    private static final Pattern BILGI_VAR_PATTERN = Pattern.compile(
            "(?<![\\p{L}\\p{N}_])bilgi\\s+var(?![\\p{L}\\p{N}_])",
            ANDROID_UNICODE_CI
    );
    private static final Pattern HAVA_DURUMU_MISHEAR_PATTERN = Pattern.compile(
            "(?<![\\p{L}\\p{N}_])ha\\s+o\\s+duru(?![\\p{L}\\p{N}_])",
            ANDROID_UNICODE_CI
    );
    private static final Pattern KURUMSAL_SPLIT_PATTERN = Pattern.compile(
            "(?<![\\p{L}\\p{N}_])kurum\\s+sal(?![\\p{L}\\p{N}_])",
            ANDROID_UNICODE_CI
    );
    private static final Pattern PROJE_SPLIT_PATTERN = Pattern.compile(
            "(?<![\\p{L}\\p{N}_])proje\\s+ler(imiz)?(?![\\p{L}\\p{N}_])",
            ANDROID_UNICODE_CI
    );
    private static final Pattern HIZMET_SPLIT_PATTERN = Pattern.compile(
            "(?<![\\p{L}\\p{N}_])hizmet\\s+ler(imiz)?(?![\\p{L}\\p{N}_])",
            ANDROID_UNICODE_CI
    );
    private static final Pattern MALZEME_SPLIT_PATTERN = Pattern.compile(
            "(?<![\\p{L}\\p{N}_])malzeme\\s+ler(imiz)?(?![\\p{L}\\p{N}_])",
            ANDROID_UNICODE_CI
    );
    private static final Pattern BOLGE_SPLIT_PATTERN = Pattern.compile(
            "(?<![\\p{L}\\p{N}_])b[oö]lge\\s+ler(imiz)?(?![\\p{L}\\p{N}_])",
            ANDROID_UNICODE_CI
    );

    /**
     * Repairs common Whisper Turkish phonetic misspellings and word splits
     * (e.g. "Komutaj inşaat" -> "Kumtaş İnşaat", "kurum sal" -> "kurumsal") so local 0ms
     * knowledge matching and /chat recognize commands reliably.
     */
    public static String repairKumtasTranscript(String rawText) {
        if (rawText == null || rawText.isEmpty()) return "";
        try {
            String fixed = KUMTAS_MISHEAR_PATTERN.matcher(rawText).replaceAll("Kumtaş");
            fixed = BILGI_VAR_PATTERN.matcher(fixed).replaceAll("bilgi ver");
            fixed = HAVA_DURUMU_MISHEAR_PATTERN.matcher(fixed).replaceAll("hava durumu");
            fixed = KURUMSAL_SPLIT_PATTERN.matcher(fixed).replaceAll("kurumsal");
            fixed = PROJE_SPLIT_PATTERN.matcher(fixed).replaceAll("projeler$1");
            fixed = HIZMET_SPLIT_PATTERN.matcher(fixed).replaceAll("hizmetler$1");
            fixed = MALZEME_SPLIT_PATTERN.matcher(fixed).replaceAll("malzemeler$1");
            fixed = BOLGE_SPLIT_PATTERN.matcher(fixed).replaceAll("bölgeler$1");
            return fixed.trim();
        } catch (Throwable ignored) {
            return rawText.trim();
        }
    }

    public static boolean needsLiveWebResearch(String rawQuestion) {
        String n = CommandParser.normalize(rawQuestion);
        return n.contains("hava durumu") || n.contains("hava nasil") || n.contains("kac derece")
                || n.contains("yagmur") || n.contains("kar yag")
                || n.contains("dolar") || n.contains("euro") || n.contains("altin")
                || n.contains("borsa") || n.contains("haber") || n.contains("mac") || n.contains("skor")
                || n.contains("saat kac") || n.contains("bugun gunlerden");
    }

    public static JSONObject extractWeatherPayload(String rawQuestion) {
        String n = CommandParser.normalize(rawQuestion);
        if (!n.contains("hava") && !n.contains("derece") && !n.contains("yagmur")) return null;
        String city = "İstanbul";
        String[][] cities = {
                {"ankara", "Ankara"}, {"izmir", "İzmir"}, {"bursa", "Bursa"}, {"antalya", "Antalya"},
                {"adana", "Adana"}, {"konya", "Konya"}, {"trabzon", "Trabzon"}, {"gaziantep", "Gaziantep"},
                {"kayseri", "Kayseri"}, {"eskisehir", "Eskişehir"}, {"kocaeli", "Kocaeli"}, {"mersin", "Mersin"},
                {"bahcelievler", "Bahçelievler İstanbul"}, {"bakirkoy", "Bakırköy İstanbul"},
                {"bagcilar", "Bağcılar İstanbul"}, {"istanbul", "İstanbul"}
        };
        for (String[] pair : cities) {
            if (n.contains(pair[0])) {
                city = pair[1];
                break;
            }
        }
        String period = n.contains("yarin") ? "tomorrow" : (n.contains("bugun") ? "today" : "now");
        try {
            return new JSONObject().put("city", city).put("period", period);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String stripAssistantPrefix(String answer) {
        if (answer == null) return "";
        return answer.replaceFirst("(?iu)^(?:yakut|asistan)\\s*:\\s*", "").trim();
    }

    private boolean isDuplicateCommand(CommandParser.Action action) {
        long now = SystemClock.elapsedRealtime();
        if (action == lastCommandAction && (now - lastCommandAtMs) < 700L) {
            return true;
        }
        lastCommandAction = action;
        lastCommandAtMs = now;
        return false;
    }

    // ---- Question Answering (0ms Bundled Emel MP3s -> /chat + Live Web Research + /live Emel) ----

    public void submitUserQuestion(String question) {
        String command = CommandParser.normalize(question);
        if (command.equals("dur") || command.equals("sus") || command.equals("bekle") || command.equals("du r") || command.equals("s u s") || command.equals("yakut dur") || command.equals("yakut sus")) {
            triggerPauseStop();
            return;
        }
        if (command.equals("devam et") || command.equals("yakut devam et")) {
            if (state == State.PAUSED_MUTED) triggerResume();
            return;
        }
        if (command.isEmpty() || command.equals("rica ederim") || command.equals("her zaman buradayim") || command.equals("herzaman buradayim")) return;
        final int ticket = turnSeq.incrementAndGet();
        synchronized (lock) {
            heldPausedSentences = null;
            pendingBargeInVerify = false;
            activeListenUntilMs = 0L;
        }
        duplexEngine.cancelPlayback();

        ui.onChatMessage(true, question);

        String matchedPage = VOICE_PAGE_NAVIGATION_ENABLED ? matchNavigationPage(question) : null;
        boolean explicitPage = matchedPage != null && isExplicitPageCommand(question);
        if (explicitPage) {
            ui.onNavigatePage(matchedPage);
            if ("sohbet.html".equals(matchedPage)) {
                enterIdleState();
                return;
            }
        }

        // 1. Instant 0ms local match against 198 bundled Emel studio MP3 recordings
        List<String> localPhrases = knowledgeBase.matchQuestion(question);
        if (localPhrases != null && !localPhrases.isEmpty()) {
            StringBuilder joined = new StringBuilder();
            for (int i = 0; i < localPhrases.size(); i++) {
                if (i > 0) joined.append(' ');
                joined.append(localPhrases.get(i));
            }
            appendHistory(question, joined.toString());
            speakPhrasesDirectly(localPhrases, false);
            return;
        }

        if (explicitPage) {
            String pageKey = topicKeyForPagePath(matchedPage);
            String pagePhrase = knowledgeBase.getPhrase(pageKey, "");
            if (!pagePhrase.isEmpty()) {
                appendHistory(question, pagePhrase);
                speakPhrasesDirectly(Collections.singletonList(pagePhrase), false);
                return;
            }
        }

        // 2. Conversational answer -> /chat (with live web/weather research when needed!) + live Emel TTS
        final boolean directResearch = needsLiveWebResearch(question);
        final JSONObject weatherPayload = extractWeatherPayload(question);
        setState(State.THINKING, directResearch ? "Güncel bilgi araştırılıyor..." : "Yanıt hazırlanıyor...");
        final JSONArray historySnapshot = snapshotHistory();

        chatExecutor.execute(() -> {
            try {
                if (ticket != turnSeq.get()) return;
                JSONObject learned = directResearch ? null : tr.com.kumtas.yakut.net.PrivateMemory.lookupRecord(memoryContext, question);
                String answer = learned == null ? "" : learned.optString("answer", "").trim();
                if (!answer.isEmpty() && learned != null && !learned.optString("mp3_key", "").isEmpty() && state != State.PAUSED_MUTED) {
                    final String savedAnswer = answer;
                    final String mp3Key = learned.optString("mp3_key");
                    if (ticket != turnSeq.get()) return;
                    appendHistory(question, savedAnswer);
                    ui.onChatMessage(false, savedAnswer);
                    setState(State.SPEAKING, "Konuşuyor — hafızadan");
                    duplexEngine.speakSentences(Collections.singletonList(savedAnswer), phrase -> {
                        try { return tr.com.kumtas.yakut.net.PrivateMemory.download(memoryContext, mp3Key); }
                        catch (Exception e) { return fetchBundledOrLiveMp3(phrase); }
                    });
                    return;
                }
                if (ticket != turnSeq.get()) return;
                if (answer.isEmpty()) answer = stripAssistantPrefix(
                        YakutApiClient.chat(question, SYSTEM_REFERENCE, directResearch, historySnapshot, weatherPayload)
                );
                if (ticket != turnSeq.get()) return;

                if (!directResearch && (answer.isEmpty() || "WEB_ARAMASI_GEREKLI".equalsIgnoreCase(answer.trim()))) {
                    setState(State.THINKING, "Güncel bilgi araştırılıyor...");
                    answer = stripAssistantPrefix(
                            YakutApiClient.chat(question, SYSTEM_REFERENCE, true, historySnapshot, weatherPayload)
                    );
                    if (ticket != turnSeq.get()) return;
                }

                if (answer.isEmpty() || "WEB_ARAMASI_GEREKLI".equalsIgnoreCase(answer.trim())) {
                    answer = "Bu konuda şu anda güncel bilgiye ulaşamadım, tekrar sorabilir misiniz?";
                }

                appendHistory(question, answer);
                List<String> sentences = answer.length() <= 95
                        ? Collections.singletonList(answer)
                        : splitIntoNaturalSentences(answer);

                if (state == State.PAUSED_MUTED) {
                    synchronized (lock) {
                        heldPausedSentences = sentences;
                    }
                    ui.onChatMessage(false, answer);
                    return;
                }
                if (ticket != turnSeq.get()) return;
                ui.onChatMessage(false, answer);
                speakPhrasesDirectly(sentences, true);
            } catch (Exception e) {
                Log.e(TAG, "Chat request failed", e);
                if (ticket != turnSeq.get()) return;
                if (state != State.PAUSED_MUTED) {
                    String errMsg = knowledgeBase.getPhrase("dis-yanit-hatasi",
                            "Bağlantıda kısa bir sorun oldu, tekrar söyleyebilir misiniz?");
                    ui.onChatMessage(false, errMsg);
                    speakPhrasesDirectly(Collections.singletonList(errMsg), true);
                }
            }
        });
    }

    public static String matchNavigationPage(String rawQuestion) {
        String n = CommandParser.normalize(rawQuestion);
        if (n.contains("hava")) return null;

        if (n.contains("sohbet")) return "sohbet.html";
        if (n.contains("ana sayfa") || n.contains("anasayfa") || n.contains("eve don")) return "index.html";
        if (n.contains("kurumsal") || n.contains("hakkinizda") || n.contains("hakkimizda")) return "kurumsal.html";

        if (n.contains("bahcelievler")) return "bahcelievler-kentsel-donusum.html";
        if (n.contains("bagcilar")) return "bagcilar-kentsel-donusum.html";
        if (n.contains("bakirkoy")) return "bakirkoy-kentsel-donusum.html";
        if (n.contains("avcilar")) return "avcilar-kentsel-donusum.html";
        if (n.contains("esenler")) return "esenler-kentsel-donusum.html";
        if (n.contains("gungoren")) return "gungoren-kentsel-donusum.html";
        if (n.contains("kucukcekmece")) return "kucukcekmece-kentsel-donusum.html";
        if (n.contains("yenibosna")) return "yenibosna-kentsel-donusum.html";
        if (n.contains("zeytinburnu")) return "zeytinburnu-kentsel-donusum.html";

        if (n.contains("proje") || n.contains("referans")) return "projelerimiz.html";
        if (n.contains("malzeme") || n.contains("asansor") || n.contains("pimapen") || n.contains("kombi") || n.contains("demir") || n.contains("beton")) {
            return "malzeme-listesi.html";
        }
        if (n.contains("imar plan") || n.contains("taks") || n.contains("kaks") || n.contains("emsal") || n.contains("bina capi") || n.contains("e imar")) {
            return "imar-plani.html";
        }
        if (n.contains("basvuru")) return "basvuru.html";
        if (n.contains("iletisim") || n.contains("adres") || n.contains("telefon") || n.contains("whatsapp") || n.contains("kesif")) {
            return "iletisim.html";
        }
        if (n.contains("hizmet") || n.contains("karot")) return "hizmetlerimiz.html";
        if (n.contains("bolge") || n.contains("hangi ilce")) return "bolgeler.html";
        if (n.contains("sik sorulan") || n.equals("sss") || n.contains("6306") || n.contains("sorular")) {
            return "sss.html";
        }
        if (n.contains("kentsel donus") || n.contains("yarisi bizden") || n.contains("kira yardim")) {
            return "kentsel-donusum.html";
        }
        return null;
    }

    public static String topicKeyForPagePath(String urlOrPath) {
        if (urlOrPath == null || urlOrPath.trim().isEmpty()) return "index";
        String clean = urlOrPath.trim();
        int q = clean.indexOf('?');
        if (q >= 0) clean = clean.substring(0, q);
        int h = clean.indexOf('#');
        if (h >= 0) clean = clean.substring(0, h);
        int slash = clean.lastIndexOf('/');
        if (slash >= 0) clean = clean.substring(slash + 1);
        if (clean.endsWith(".html")) clean = clean.substring(0, clean.length() - 5);
        if (clean.isEmpty()) return "index";
        return clean;
    }

    private static final Pattern PAGE_ACTION_WORDS = Pattern.compile(
            "(?:^|\\s)(?:sayfa[a-z]*|ac|acin|acarmisin|acar misin|git|goster|gosterir misin|don)(?:$|\\s)"
    );

    public static boolean isExplicitPageCommand(String rawQuestion) {
        String n = CommandParser.normalize(rawQuestion);
        return PAGE_ACTION_WORDS.matcher(n).find()
                || n.equals("ana sayfa") || n.equals("anasayfa") || n.equals("sohbet")
                || n.equals("kurumsal") || n.equals("hakkimizda") || n.equals("hakkinizda")
                || n.equals("proje") || n.equals("projeler") || n.equals("projelerimiz")
                || n.equals("ornek proje") || n.equals("ornek projeler")
                || n.equals("kentsel donusum")
                || n.equals("hizmet") || n.equals("hizmetler") || n.equals("hizmetlerimiz")
                || n.equals("bolge") || n.equals("bolgeler") || n.equals("bolgelerimiz")
                || n.equals("malzeme") || n.equals("malzemeler") || n.equals("malzemelerimiz")
                || n.equals("imar plani") || n.equals("sss") || n.equals("sik sorulan sorular")
                || n.equals("iletisim") || n.equals("basvuru");
    }

    private byte[] fetchBundledOrLiveMp3(String phrase) throws Exception {
        byte[] bundled = knowledgeBase.loadBundledMp3(phrase);
        if (bundled != null && bundled.length > 0) {
            return bundled;
        }
        return YakutApiClient.synthesizeEmel(phrase);
    }

    private void speakPhrasesDirectly(List<String> phrases, boolean skipUi) {
        if (!skipUi) {
            StringBuilder joined = new StringBuilder();
            for (int i = 0; i < phrases.size(); i++) {
                if (i > 0) joined.append(' ');
                joined.append(phrases.get(i));
            }
            ui.onChatMessage(false, joined.toString());
        }
        setState(State.SPEAKING, "Konuşuyor — araya girebilir veya \"dur\" diyebilirsiniz");
        duplexEngine.speakSentences(phrases, this::fetchBundledOrLiveMp3);
    }

    private void setState(State next, String subtitle) {
        this.state = next;
        if (duplexEngine != null) {
            duplexEngine.setExternalPausedState(next == State.PAUSED_MUTED);
            duplexEngine.setWakeWordStandby(next == State.IDLE_LISTENING && !isActiveListenWindowOpen());
        }
        ui.onStateChanged(next, subtitle);
    }

    private JSONArray snapshotHistory() {
        JSONArray arr = new JSONArray();
        synchronized (chatHistory) {
            for (JSONObject item : chatHistory) arr.put(item);
        }
        return arr;
    }

    private void appendHistory(String userText, String assistantText) {
        synchronized (chatHistory) {
            try {
                chatHistory.add(new JSONObject().put("role", "user").put("text", truncate(userText, 400)));
                chatHistory.add(new JSONObject().put("role", "assistant").put("text", truncate(assistantText, 500)));
                while (chatHistory.size() > 48) chatHistory.remove(0);
            } catch (Exception ignored) {}
        }
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    public static List<String> splitIntoNaturalSentences(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        String cleaned = text.replaceAll("\\s+", " ").trim();
        if (cleaned.isEmpty()) return out;

        String[] rawParts = cleaned.split("(?<=[.!?])\\s+");
        StringBuilder buffer = new StringBuilder();
        for (String part : rawParts) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            if (buffer.length() > 0) buffer.append(' ');
            buffer.append(p);
            int minChunkLen = out.isEmpty() ? 18 : 38;
            if (buffer.length() >= minChunkLen) {
                out.add(buffer.toString());
                buffer.setLength(0);
            }
        }
        if (buffer.length() > 0) {
            if (!out.isEmpty() && buffer.length() < 22) {
                int last = out.size() - 1;
                out.set(last, out.get(last) + " " + buffer);
            } else {
                out.add(buffer.toString());
            }
        }
        return out;
    }
}
