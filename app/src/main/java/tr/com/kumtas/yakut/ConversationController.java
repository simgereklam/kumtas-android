package tr.com.kumtas.yakut;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import tr.com.kumtas.yakut.net.YakutApiClient;
import tr.com.kumtas.yakut.ui.KumtasPagesView;
import tr.com.kumtas.yakut.voice.CommandParser;
import tr.com.kumtas.yakut.voice.KumtasKnowledgeBase;
import tr.com.kumtas.yakut.voice.SpeechEngine;
import tr.com.kumtas.yakut.voice.VoiceAudioSession;
import tr.com.kumtas.yakut.voice.VoicePlayer;

/**
 * Full-duplex conversational voice controller for Yakut.
 *
 * Uses:
 * - Custom-trained Turkish CNN KWS (kws_tr_commands.tflite via LiteRT 2.1.0, every 100ms).
 * - Instant local Sherpa KeywordSpotter (~100ms) for sus / dur / devam et / konuş.
 * - 640ms Playback Barge-In Slicer + Silero VAD -> OpenAI whisper-large-v3-turbo (/stop-stt).
 * - Bundled studio Emel MP3 recordings (198 official Kumtaş site clips) for 0ms local answers,
 *   plus live Emel TTS (/live) for open-ended conversation — single Emel voice only.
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
        void onPartialHeard(String partialText);
        void onCommandTriggered(String commandLabel);
        void onChatMessage(boolean fromUser, String text);
        void onNavigateTab(String tabId);
        void onError(String message);
    }

    private static final String SYSTEM_REFERENCE =
            "Sen Kumtaş İnşaat'ın sesli asistanı Yakut'sun (2004 kuruluş, merkez Kocasinan Merkez Mah. Mahmutbey Cad. No:245/A Bahçelievler İstanbul, tel 0212 955 55 99, WhatsApp 0543 181 34 85). "
                    + "Telefonda konuşur gibi çok doğal, akıcı ve kısa yanıt ver (en fazla 1-2 kısa cümle). "
                    + "Doğrudan kullanıcının en son sorusuna odaklan, önceki konuyu gereksiz tekrar etme. "
                    + "Madde işareti veya yıldız kullanma; doğrudan konuşma dilinde cevap ver.";

    private static final String DEFAULT_GREETING =
            "Merhaba, hoş geldiniz. Ben Kumtaş İnşaat dijital asistanınız Yakut. Sizin için ne yapabilirim?";

    private static final String DEFAULT_WAKE = "Efendim, dinliyorum.";
    private static final String SPEAK_PROMPT_TEXT = "Sizi dinliyorum, ne hakkında konuşalım?";

    private final UiCallbacks ui;
    private final KumtasKnowledgeBase knowledgeBase;
    private final VoiceAudioSession audioSession;
    private final VoicePlayer voicePlayer;
    private final SpeechEngine speechEngine;

    private final ExecutorService sttExecutor = Executors.newFixedThreadPool(2, r -> new Thread(r, "Yakut-WhisperSTT"));
    private final ExecutorService chatExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "Yakut-Chat"));

    private final AtomicInteger turnSeq = new AtomicInteger(0);
    private final AtomicInteger sttInFlight = new AtomicInteger(0);
    private final Object lock = new Object();

    private volatile State state = State.INITIALIZING;
    private volatile boolean greeted = false;
    private volatile long lastPlaybackEndedMs = 0;
    private volatile String lastSpokenSentence = "";
    private volatile long lastCommandAtMs = 0;
    private volatile CommandParser.Action lastCommandAction = CommandParser.Action.NONE;

    private List<String> heldPausedSentences = null;
    private final List<JSONObject> chatHistory = new ArrayList<>();

    public ConversationController(Context context, UiCallbacks ui) {
        this.ui = ui;
        this.knowledgeBase = new KumtasKnowledgeBase(context);
        this.audioSession = new VoiceAudioSession(context);
        this.voicePlayer = new VoicePlayer(context, new VoicePlayer.PlaybackListener() {
            @Override
            public void onPlaybackStarted(String sentence) {
                lastSpokenSentence = sentence;
                speechEngine.setPlaybackActive(true);
                setState(State.SPEAKING, "Konuşuyor — \"sus\" veya \"dur\" diyebilirsiniz");
            }

            @Override
            public void onPlaybackPaused() {
                speechEngine.setPlaybackActive(false);
                lastPlaybackEndedMs = SystemClock.elapsedRealtime();
                setState(State.PAUSED_MUTED, "Duraklatıldı — \"devam et\" veya \"konuş\" deyin");
            }

            @Override
            public void onPlaybackResumed() {
                speechEngine.setPlaybackActive(true);
                setState(State.SPEAKING, "Devam ediyor — \"sus\" veya \"dur\" diyebilirsiniz");
            }

            @Override
            public void onPlaybackFinished(boolean completedNaturally) {
                speechEngine.setPlaybackActive(false);
                lastPlaybackEndedMs = SystemClock.elapsedRealtime();
                if (state == State.SPEAKING) {
                    setState(State.IDLE_LISTENING, "Dinliyorum — konuşabilirsiniz");
                }
            }
        });

        this.speechEngine = new SpeechEngine(context, new SpeechEngine.Listener() {
            @Override
            public void onEngineReady() {
                String label = speechEngine.isCustomKwsReady()
                        ? "Türkçe ses motoru + KWS hazır"
                        : "Türkçe ses motoru hazır";
                setState(State.IDLE_LISTENING, label);
            }

            @Override
            public void onMicStarted() {
                audioSession.reassertRouting();
                if (!greeted) {
                    greeted = true;
                    prefetchCommonClips();
                    String welcome = knowledgeBase.getPhrase("welcome", DEFAULT_GREETING);
                    speakPhrasesDirectly(Collections.singletonList(welcome), false);
                } else if (state == State.INITIALIZING || state == State.STOPPED) {
                    setState(State.IDLE_LISTENING, "Dinliyorum — konuşabilirsiniz");
                }
            }

            @Override
            public void onMicLevel(float level01) {
                ui.onMicLevel(level01);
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
            public boolean onKeywordSpotted(String keyword) {
                return handleInstantKeyword(keyword);
            }

            @Override
            public void onSpeechSegment(float[] samples16k, boolean duringPlayback) {
                transcribeSegment(samples16k, duringPlayback);
            }

            @Override
            public void onError(String message) {
                ui.onError(message);
            }
        });
    }

    public State getState() {
        return state;
    }

    public boolean isListening() {
        return speechEngine.isRunning();
    }

    public void startSession() {
        audioSession.start();
        if (state == State.STOPPED || state == State.INITIALIZING) {
            setState(State.INITIALIZING, "Ses motoru ve mikrofon açılıyor...");
        }
        speechEngine.start();
    }

    public void stopSession() {
        turnSeq.incrementAndGet();
        voicePlayer.cancel();
        speechEngine.setPlaybackActive(false);
        speechEngine.stop();
        audioSession.stop();
        synchronized (lock) {
            heldPausedSentences = null;
        }
        setState(State.STOPPED, "Dinleme durduruldu");
    }

    public void release() {
        stopSession();
        sttExecutor.shutdownNow();
        chatExecutor.shutdownNow();
        voicePlayer.release();
        speechEngine.release();
    }

    // ---- Explicit UI / Voice Command Triggers ----

    public void triggerPauseStop() {
        synchronized (lock) {
            voicePlayer.pause();
            speechEngine.setPlaybackActive(false);
            setState(State.PAUSED_MUTED, "Duraklatıldı — \"devam et\" veya \"konuş\" deyin");
        }
        ui.onCommandTriggered("Sus / Dur");
    }

    public void triggerResume() {
        List<String> held = null;
        boolean resumedTrack;
        synchronized (lock) {
            resumedTrack = voicePlayer.resume();
            if (!resumedTrack && heldPausedSentences != null && !heldPausedSentences.isEmpty()) {
                held = heldPausedSentences;
                heldPausedSentences = null;
            }
        }
        ui.onCommandTriggered("Devam et");
        if (resumedTrack) {
            speechEngine.setPlaybackActive(true);
            setState(State.SPEAKING, "Devam ediyor — \"sus\" veya \"dur\" diyebilirsiniz");
        } else if (held != null) {
            setState(State.SPEAKING, "Devam ediyor — \"sus\" veya \"dur\" diyebilirsiniz");
            voicePlayer.speakSentences(held, this::fetchBundledOrLiveMp3);
        } else {
            setState(State.IDLE_LISTENING, "Dinliyorum — konuşabilirsiniz");
            speakQuickClip(knowledgeBase.getPhrase("dinliyorum", DEFAULT_WAKE));
        }
    }

    public void triggerSpeak(String optionalFollowupQuestion) {
        if (optionalFollowupQuestion != null && !optionalFollowupQuestion.trim().isEmpty()) {
            ui.onCommandTriggered("Konuş");
            synchronized (lock) {
                heldPausedSentences = null;
            }
            voicePlayer.cancel();
            submitUserQuestion(optionalFollowupQuestion.trim());
            return;
        }

        List<String> held = null;
        boolean resumedTrack;
        State previous = state;
        synchronized (lock) {
            resumedTrack = voicePlayer.resume();
            if (!resumedTrack && heldPausedSentences != null && !heldPausedSentences.isEmpty()) {
                held = heldPausedSentences;
                heldPausedSentences = null;
            }
        }
        ui.onCommandTriggered("Konuş");
        if (resumedTrack) {
            speechEngine.setPlaybackActive(true);
            setState(State.SPEAKING, "Konuşuyor — \"sus\" veya \"dur\" diyebilirsiniz");
        } else if (held != null) {
            setState(State.SPEAKING, "Konuşuyor — \"sus\" veya \"dur\" diyebilirsiniz");
            voicePlayer.speakSentences(held, this::fetchBundledOrLiveMp3);
        } else if (previous == State.PAUSED_MUTED) {
            setState(State.IDLE_LISTENING, "Dinliyorum — konuşabilirsiniz");
            speakQuickClip(knowledgeBase.getPhrase("dinliyorum", DEFAULT_WAKE));
        } else if (previous == State.IDLE_LISTENING) {
            speakQuickClip(knowledgeBase.getPhrase("dinliyorum", SPEAK_PROMPT_TEXT));
        }
    }

    // ---- Instant Local KeywordSpotter Handler (~120ms) ----

    private boolean handleInstantKeyword(String rawKeyword) {
        String kw = CommandParser.normalize(rawKeyword);
        State cur = state;
        long now = SystemClock.elapsedRealtime();

        if (kw.equals("sus playback")) {
            // Triggered by "▁su" ONLY while assistant is actively speaking/thinking
            // (because Xiaomi DSP / SEDA often trims the trailing /s/ of "sus").
            if (cur != State.SPEAKING && cur != State.THINKING) return false;
            String own = CommandParser.normalize(voicePlayer.getCurrentSpokenText());
            if ((" " + own + " ").contains(" su ")) return false;
            if (lastCommandAction == CommandParser.Action.PAUSE_STOP && now - lastCommandAtMs < 650) return true;
            lastCommandAction = CommandParser.Action.PAUSE_STOP;
            lastCommandAtMs = now;
            Log.i(TAG, "Instant KWS playback sus-stem: " + rawKeyword);
            triggerPauseStop();
            return true;
        }
        if (kw.equals("sus") || kw.equals("dur")) {
            if (cur == State.PAUSED_MUTED) return true;
            if (lastCommandAction == CommandParser.Action.PAUSE_STOP && now - lastCommandAtMs < 650) return true;
            lastCommandAction = CommandParser.Action.PAUSE_STOP;
            lastCommandAtMs = now;
            Log.i(TAG, "Instant KWS stop: " + rawKeyword);
            triggerPauseStop();
            return true;
        }
        if (kw.equals("devam et") || kw.equals("devam")) {
            if (cur != State.PAUSED_MUTED) return false;
            if (lastCommandAction == CommandParser.Action.RESUME && now - lastCommandAtMs < 650) return true;
            lastCommandAction = CommandParser.Action.RESUME;
            lastCommandAtMs = now;
            Log.i(TAG, "Instant KWS resume: " + rawKeyword);
            triggerResume();
            return true;
        }
        if (kw.equals("konus")) {
            // Only instant-fire bare "konuş" when muted so "konuşma" while speaking is never hijacked.
            if (cur != State.PAUSED_MUTED) return false;
            if (lastCommandAction == CommandParser.Action.SPEAK && now - lastCommandAtMs < 650) return true;
            lastCommandAction = CommandParser.Action.SPEAK;
            lastCommandAtMs = now;
            Log.i(TAG, "Instant KWS speak: " + rawKeyword);
            triggerSpeak("");
            return true;
        }
        return false;
    }

    // ---- Primary Silero VAD -> Whisper Large v3 Turbo (+ SEDA Offline Fallback) ----

    private void transcribeSegment(float[] samples16k, boolean duringPlayback) {
        if (state == State.STOPPED || state == State.INITIALIZING) return;
        if (sttInFlight.get() >= 2) return;

        sttInFlight.incrementAndGet();
        ui.onPartialHeard("Anlaşılıyor...");
        final String spokenAtCapture = duringPlayback
                ? voicePlayer.getCurrentSpokenText()
                : ((SystemClock.elapsedRealtime() - lastPlaybackEndedMs < 1400) ? lastSpokenSentence : "");

        sttExecutor.execute(() -> {
            try {
                String text = "";
                boolean fromWhisper = false;
                try {
                    text = YakutApiClient.transcribeWhisper(samples16k);
                    fromWhisper = true;
                } catch (Exception e) {
                    Log.w(TAG, "Whisper /stop-stt unavailable (" + e.getMessage() + "), falling back to offline SEDA");
                    text = speechEngine.decodeOffline(samples16k);
                }

                if (sttInFlight.decrementAndGet() == 0) {
                    ui.onPartialHeard(text == null ? "" : text.trim());
                }

                if (text == null || text.trim().isEmpty()) return;
                Log.i(TAG, (fromWhisper ? "Whisper" : "SEDA-fallback") + " heard: " + text);
                handleRecognizedText(text.trim(), fromWhisper, duringPlayback, spokenAtCapture);
            } catch (Throwable t) {
                sttInFlight.decrementAndGet();
                Log.w(TAG, "Transcribe segment failed", t);
            }
        });
    }

    private void handleRecognizedText(String rawText, boolean fromWhisper, boolean duringPlayback, String ownText) {
        if (fromWhisper && CommandParser.isWhisperHallucination(rawText)) return;

        State cur = state;
        boolean speakingOrThinking = duringPlayback || cur == State.SPEAKING || cur == State.THINKING || voicePlayer.isPlaying();
        boolean paused = (cur == State.PAUSED_MUTED);

        CommandParser.ParsedCommand cmd = CommandParser.parse(
                rawText, false, speakingOrThinking, paused, ownText
        );

        if (cmd.action != CommandParser.Action.NONE) {
            long now = SystemClock.elapsedRealtime();
            if (cmd.action == lastCommandAction && now - lastCommandAtMs < 650) {
                return;
            }
            lastCommandAction = cmd.action;
            lastCommandAtMs = now;
            Log.i(TAG, "STT command [" + cmd.action + "] from: " + rawText);

            if (cmd.action == CommandParser.Action.PAUSE_STOP) {
                triggerPauseStop();
                return;
            }
            if (cmd.action == CommandParser.Action.RESUME) {
                if (paused || !speakingOrThinking) {
                    triggerResume();
                }
                return;
            }
            if (cmd.action == CommandParser.Action.SPEAK) {
                if (paused || !speakingOrThinking || !cmd.remainder.isEmpty()) {
                    triggerSpeak(cmd.remainder);
                }
                return;
            }
        }

        // While PAUSED_MUTED, stay silent until "devam et" or "konuş".
        if (paused) {
            Log.i(TAG, "Muted/paused - ignoring non-command speech: " + rawText);
            return;
        }

        // Reject residual self-echo from loudspeaker.
        if (!ownText.isEmpty() && CommandParser.isLikelySelfEcho(rawText, ownText)) {
            Log.i(TAG, "Ignored self-echo: " + rawText);
            return;
        }

        String normalized = CommandParser.normalize(rawText);
        if (normalized.length() < 2) return;

        // During SPEAKING/THINKING, require a real conversational utterance (>=2 words or greeting) for barge-in.
        if (speakingOrThinking) {
            int wordCount = normalized.split(" ").length;
            if (wordCount < 2 && !isMeaningfulSingleWord(normalized)) {
                return;
            }
            Log.i(TAG, "Conversational barge-in: " + rawText);
        }

        submitUserQuestion(rawText);
    }

    public void speakTopicByKey(String topicKey) {
        if (topicKey == null || topicKey.trim().isEmpty()) return;
        String phrase = knowledgeBase.getPhrase(topicKey, "");
        if (phrase.isEmpty()) return;
        turnSeq.incrementAndGet();
        synchronized (lock) {
            heldPausedSentences = null;
        }
        voicePlayer.cancel();
        speechEngine.setPlaybackActive(false);
        speakPhrasesDirectly(Collections.singletonList(phrase), false);
    }

    private void submitUserQuestion(String question) {
        final int ticket = turnSeq.incrementAndGet();
        synchronized (lock) {
            heldPausedSentences = null;
        }
        voicePlayer.cancel();
        speechEngine.setPlaybackActive(false);

        ui.onChatMessage(true, question);

        // Switch native Kumtaş tab automatically when user asks about a site page/section
        String matchedTab = matchNavigationTab(question);
        if (matchedTab != null) {
            ui.onNavigateTab(matchedTab);
        }

        // 1. Instant 0ms local match against bundled Emel studio MP3 recordings!
        List<String> localPhrases = knowledgeBase.matchQuestion(question);
        if (localPhrases != null && !localPhrases.isEmpty()) {
            StringBuilder joined = new StringBuilder();
            for (int i = 0; i < localPhrases.size(); i++) {
                if (i > 0) joined.append(' ');
                joined.append(localPhrases.get(i));
            }
            appendHistory(question, joined.toString());
            Log.i(TAG, "Instant bundled Emel MP3 answer (" + localPhrases.size() + " clips)");
            speakPhrasesDirectly(localPhrases, false);
            return;
        }

        // If user explicitly asked to open a page (like "Ana sayfa" or "Sohbet") with no separate FAQ match
        if (matchedTab != null && isExplicitPageCommand(question)) {
            if (KumtasPagesView.TAB_HOME.equals(matchedTab)) {
                speakTopicByKey("index");
            } else if (KumtasPagesView.TAB_CHAT.equals(matchedTab)) {
                speakQuickClip(knowledgeBase.getPhrase("dinliyorum", DEFAULT_WAKE));
            }
            return;
        }

        // 2. Dynamic conversational question -> switch to Chat view and call /chat + live Emel TTS
        if (matchedTab == null) {
            ui.onNavigateTab(KumtasPagesView.TAB_CHAT);
        }
        setState(State.THINKING, "Yanıt hazırlanıyor...");

        final JSONArray historySnapshot = snapshotHistory();
        final boolean explicitResearch = needsWebResearch(question);

        chatExecutor.execute(() -> {
            try {
                if (ticket != turnSeq.get()) return;
                String answer = YakutApiClient.chat(question, SYSTEM_REFERENCE, explicitResearch, historySnapshot);
                if (ticket != turnSeq.get()) return;
                if (!explicitResearch && "WEB_ARAMASI_GEREKLI".equalsIgnoreCase(answer.trim())) {
                    answer = YakutApiClient.chat(question, SYSTEM_REFERENCE, true, historySnapshot);
                }
                if (ticket != turnSeq.get()) return;

                if (answer.isEmpty() || "WEB_ARAMASI_GEREKLI".equalsIgnoreCase(answer.trim())) {
                    answer = "Bu konuda şu an net bir yanıt alamadım, soruyu biraz daha açabilir misiniz?";
                }

                appendHistory(question, answer);
                List<String> sentences = splitIntoNaturalSentences(answer);

                if (state == State.PAUSED_MUTED) {
                    synchronized (lock) {
                        heldPausedSentences = sentences;
                    }
                    ui.onChatMessage(false, answer);
                    return;
                }

                if (ticket != turnSeq.get()) return;
                ui.onChatMessage(false, answer);
                setState(State.SPEAKING, "Konuşuyor — \"sus\" veya \"dur\" diyebilirsiniz");
                voicePlayer.speakSentences(sentences, this::fetchBundledOrLiveMp3);
            } catch (Exception e) {
                Log.e(TAG, "Chat request failed", e);
                if (ticket != turnSeq.get()) return;
                if (state != State.PAUSED_MUTED) {
                    String errMsg = knowledgeBase.getPhrase("dis-yanit-hatasi",
                            "Bağlantıda kısa bir sorun oldu, tekrar söyleyebilir misiniz?");
                    ui.onChatMessage(false, errMsg);
                    speakQuickClip(errMsg);
                }
            }
        });
    }

    private static String matchNavigationTab(String rawQuestion) {
        String n = CommandParser.normalize(rawQuestion);
        if (n.contains("ana sayfa") || n.contains("anasayfa")) return KumtasPagesView.TAB_HOME;
        if (n.contains("sohbet") && (n.contains("ac") || n.contains("git") || n.equals("sohbet") || n.equals("canli sohbet"))) return KumtasPagesView.TAB_CHAT;
        if (n.contains("kurumsal") || n.contains("hakkinizda") || n.contains("hakkimizda")) return KumtasPagesView.TAB_CORPORATE;
        if (n.contains("bahcelievler") || n.contains("bagcilar") || n.contains("bakirkoy")
                || n.contains("avcilar") || n.contains("esenler") || n.contains("gungoren")
                || n.contains("kucukcekmece") || n.contains("yenibosna") || n.contains("zeytinburnu")
                || n.contains("bolgeler") || n.contains("hangi ilce")) {
            if (!n.contains("hava")) return KumtasPagesView.TAB_DISTRICTS;
        }
        if (n.contains("malzeme") || n.contains("asansor") || n.contains("pimapen") || n.contains("kombi") || n.contains("demir") || n.contains("beton")) {
            return KumtasPagesView.TAB_MATERIALS;
        }
        if (n.contains("iletisim") || n.contains("adres") || n.contains("telefon") || n.contains("whatsapp")) {
            return KumtasPagesView.TAB_CONTACT;
        }
        if (n.contains("hizmetler") || n.contains("karot")) return KumtasPagesView.TAB_SERVICES;
        if (n.contains("sik sorulan") || n.equals("sss") || n.contains("6306") || n.contains("taks") || n.contains("kaks") || n.contains("emsal")) {
            return KumtasPagesView.TAB_FAQ;
        }
        if (n.contains("kentsel donusum") || n.contains("kentsel donusme") || n.contains("yarisi bizden") || n.contains("kira yardim")) {
            return KumtasPagesView.TAB_TRANSFORMATION;
        }
        return null;
    }

    private static boolean isExplicitPageCommand(String rawQuestion) {
        String n = CommandParser.normalize(rawQuestion);
        return n.contains("sayfa") || n.contains("ac") || n.contains("git")
                || n.equals("ana sayfa") || n.equals("anasayfa") || n.equals("sohbet") || n.equals("canli sohbet");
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
        setState(State.SPEAKING, "Konuşuyor — \"sus\" veya \"dur\" diyebilirsiniz");
        voicePlayer.speakSentences(phrases, this::fetchBundledOrLiveMp3);
    }

    private void speakQuickClip(String text) {
        setState(State.SPEAKING, "Konuşuyor — \"sus\" veya \"dur\" diyebilirsiniz");
        voicePlayer.speakSentences(Collections.singletonList(text), this::fetchBundledOrLiveMp3);
    }

    private void prefetchCommonClips() {
        voicePlayer.prefetchPhrase(knowledgeBase.getPhrase("dinliyorum", DEFAULT_WAKE), this::fetchBundledOrLiveMp3);
        voicePlayer.prefetchPhrase(SPEAK_PROMPT_TEXT, this::fetchBundledOrLiveMp3);
    }

    private void setState(State next, String subtitle) {
        this.state = next;
        if (speechEngine != null) {
            speechEngine.setPausedState(next == State.PAUSED_MUTED);
        }
        ui.onStateChanged(next, subtitle);
    }

    private JSONArray snapshotHistory() {
        JSONArray arr = new JSONArray();
        synchronized (chatHistory) {
            for (JSONObject item : chatHistory) {
                arr.put(item);
            }
        }
        return arr;
    }

    private void appendHistory(String userText, String assistantText) {
        synchronized (chatHistory) {
            try {
                chatHistory.add(new JSONObject().put("role", "user").put("text", truncate(userText, 400)));
                chatHistory.add(new JSONObject().put("role", "assistant").put("text", truncate(assistantText, 500)));
                while (chatHistory.size() > 16) {
                    chatHistory.remove(0);
                }
            } catch (Exception ignored) {}
        }
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static boolean isMeaningfulSingleWord(String norm) {
        return Arrays.asList("merhaba", "selam", "gunaydin", "nasilsin", "naber", "adres", "telefon", "iletisim", "tesekkurler", "sagol")
                .contains(norm);
    }

    private static boolean needsWebResearch(String question) {
        String n = CommandParser.normalize(question);
        return n.contains("arastir")
                || n.contains("internette")
                || n.contains("guncel")
                || n.contains("son dakika")
                || n.contains("dolar")
                || n.contains("euro")
                || n.contains("altin")
                || n.contains("borsa")
                || n.contains("haber")
                || n.contains("mac")
                || n.contains("skor")
                || n.contains("hava durumu")
                || n.contains("kira yardimi");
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
