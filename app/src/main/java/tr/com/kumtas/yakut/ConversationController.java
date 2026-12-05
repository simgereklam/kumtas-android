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
import tr.com.kumtas.yakut.voice.AndroidSpeechListener;
import tr.com.kumtas.yakut.voice.CommandParser;
import tr.com.kumtas.yakut.voice.KumtasKnowledgeBase;
import tr.com.kumtas.yakut.voice.PlaybackBargeInMonitor;
import tr.com.kumtas.yakut.voice.VoiceAudioSession;
import tr.com.kumtas.yakut.voice.VoicePlayer;

/**
 * Clean, zero-conflict full-duplex voice controller for Yakut:
 *
 * - When SILENT (IDLE_LISTENING / PAUSED_MUTED):
 *     Android's native SpeechRecognizer (tr-TR) owns the mic with unlimited, 99%-accurate
 *     Turkish recognition and instant (~150ms) partial command matching ("devam et", "konuş").
 * - When SPEAKING:
 *     SpeechRecognizer releases the mic cleanly, VoicePlayer outputs loud crystal-clear Emel
 *     speech on USAGE_MEDIA 48 kHz AudioTrack, and PlaybackBargeInMonitor tracks real-time
 *     speaker-referenced echo + LiteRT Turkish CNN KWS + 640ms Whisper barge-in for "dur"/"sus".
 * - Single Emel voice only (198 bundled studio MP3s for 0ms local answers + /live Emel TTS).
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
        void onDiagnostics(String diagLine);
        void onCommandTriggered(String commandLabel);
        void onChatMessage(boolean fromUser, String text);
        void onNavigatePage(String pagePath);
        void onError(String message);
    }

    private static final String SYSTEM_REFERENCE =
            "Sen yalnızca Kumtaş İnşaat'ın resmi sesli asistanı Yakut'sun (2004 kuruluş, merkez Kocasinan Merkez Mah. Mahmutbey Cad. No:245/A Bahçelievler İstanbul, tel 0212 955 55 99, WhatsApp 0543 181 34 85). "
                    + "SADECE Kumtaş İnşaat, kentsel dönüşüm, 6306 sayılı kanun, Yarısı Bizden, kira/taşınma yardımı, kat karşılığı inşaat, imar/TAKS/KAKS, malzeme listesi, projeler, hizmet bölgeleri, keşif/iletişim ve kısa selamlaşma konularında cevap ver. "
                    + "Site ve Kumtaş İnşaat dışı (spor, hava durumu, borsa, siyaset, magazin, alakasız genel konular) sorulursa dışarıdan bilgi verme; tek kısa cümleyle sadece Kumtaş İnşaat ve kentsel dönüşüm konularında yardımcı olabildiğini söyle. "
                    + "Çok doğal, akıcı ve kısa yanıt ver (en fazla 1-2 kısa cümle). Madde işareti veya yıldız kullanma.";

    private static final String DEFAULT_GREETING =
            "Merhaba, hoş geldiniz. Ben Kumtaş İnşaat dijital asistanınız Yakut. Sizin için ne yapabilirim?";

    private final UiCallbacks ui;
    private final KumtasKnowledgeBase knowledgeBase;
    private final VoiceAudioSession audioSession;
    private final VoicePlayer voicePlayer;
    private final AndroidSpeechListener androidStt;
    private final PlaybackBargeInMonitor bargeInMonitor;

    private final ExecutorService bargeInSttExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "Yakut-BargeInSTT"));
    private final ExecutorService chatExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "Yakut-Chat"));

    private final AtomicInteger turnSeq = new AtomicInteger(0);
    private final AtomicInteger bargeInInFlight = new AtomicInteger(0);
    private final Object lock = new Object();

    private volatile State state = State.STOPPED;
    private volatile boolean sessionActive = false;
    private volatile boolean greeted = false;
    private volatile long lastCommandAtMs = 0L;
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
                enterSpeakingAudioMode("Konuşuyor — \"dur\" veya \"sus\" diyebilirsiniz");
            }

            @Override
            public void onPlaybackPaused() {
                enterSilentListeningMode(State.PAUSED_MUTED, "Duraklatıldı — \"devam et\" veya \"konuş\" deyin", 180L);
            }

            @Override
            public void onPlaybackResumed() {
                enterSpeakingAudioMode("Devam ediyor — \"dur\" veya \"sus\" diyebilirsiniz");
            }

            @Override
            public void onPlaybackFinished(boolean completedNaturally) {
                if (!sessionActive) return;
                if (state == State.SPEAKING) {
                    enterSilentListeningMode(State.IDLE_LISTENING, "Dinliyorum — konuşabilirsiniz", 220L);
                }
            }
        });

        this.androidStt = new AndroidSpeechListener(context, new AndroidSpeechListener.Listener() {
            @Override
            public void onReadyForSpeech() {
                if (!sessionActive) return;
                if (state == State.INITIALIZING) {
                    setState(State.IDLE_LISTENING, "Dinliyorum — konuşabilirsiniz");
                }
            }

            @Override
            public void onRmsLevel(float level01) {
                if (state == State.IDLE_LISTENING || state == State.PAUSED_MUTED) {
                    ui.onMicLevel(level01);
                }
            }

            @Override
            public void onPartialTranscript(String text) {
                if (!sessionActive) return;
                ui.onPartialHeard(text);
                handleLivePartialFromAndroidStt(text);
            }

            @Override
            public void onFinalTranscript(String text, ArrayList<String> alternatives) {
                if (!sessionActive) return;
                ui.onPartialHeard(text);
                ui.onDiagnostics("STT (Google tr-TR): \"" + text + "\"");
                handleFinalFromAndroidStt(text, alternatives);
            }

            @Override
            public void onRecognizerStatus(String statusLine) {
                if (state == State.IDLE_LISTENING || state == State.PAUSED_MUTED) {
                    ui.onDiagnostics(statusLine);
                }
            }

            @Override
            public void onUnavailable(String reason) {
                ui.onError(reason);
                ui.onDiagnostics("STT HATA: " + reason);
            }
        });

        this.bargeInMonitor = new PlaybackBargeInMonitor(
                context,
                voicePlayer::getActiveSpeakerRms,
                new PlaybackBargeInMonitor.Listener() {
                    @Override
                    public void onMicLevel(float level01) {
                        if (state == State.SPEAKING) {
                            ui.onMicLevel(level01);
                        }
                    }

                    @Override
                    public void onDiagnostics(String diagLine) {
                        if (state == State.SPEAKING) {
                            ui.onDiagnostics(diagLine);
                        }
                    }

                    @Override
                    public boolean onInstantStopDetected(String keyword) {
                        return handlePlaybackKwsStop(keyword);
                    }

                    @Override
                    public void onBargeInAudioClip(float[] samples16k) {
                        verifyPlaybackBargeInClip(samples16k);
                    }
                }
        );
    }

    public State getState() {
        return state;
    }

    public boolean isListening() {
        return sessionActive;
    }

    public void startSession() {
        sessionActive = true;
        audioSession.start();
        if (!greeted) {
            greeted = true;
            String welcome = knowledgeBase.getPhrase("welcome", DEFAULT_GREETING);
            speakPhrasesDirectly(Collections.singletonList(welcome), false);
        } else if (state == State.PAUSED_MUTED) {
            enterSilentListeningMode(State.PAUSED_MUTED, "Duraklatıldı — \"devam et\" veya \"konuş\" deyin", 80L);
        } else {
            enterSilentListeningMode(State.IDLE_LISTENING, "Dinliyorum — konuşabilirsiniz", 80L);
        }
    }

    public void stopSession() {
        sessionActive = false;
        turnSeq.incrementAndGet();
        bargeInMonitor.stopMonitoring();
        androidStt.stopListening();
        voicePlayer.cancel();
        audioSession.stop();
        synchronized (lock) {
            heldPausedSentences = null;
        }
        setState(State.STOPPED, "Dinleme durduruldu");
        ui.onDiagnostics("Ses motoru durduruldu");
    }

    public void release() {
        stopSession();
        bargeInSttExecutor.shutdownNow();
        chatExecutor.shutdownNow();
        bargeInMonitor.release();
        androidStt.release();
        voicePlayer.release();
    }

    // ---- Audio Mode Switching (Mutually Exclusive Mic Ownership — Zero Contention) ----

    private void enterSpeakingAudioMode(String subtitle) {
        if (!sessionActive) return;
        androidStt.stopListening();
        setState(State.SPEAKING, subtitle);
        bargeInMonitor.startMonitoring();
    }

    private void enterSilentListeningMode(State nextState, String subtitle, long startDelayMs) {
        bargeInMonitor.stopMonitoring();
        setState(nextState, subtitle);
        if (sessionActive) {
            androidStt.startListening(startDelayMs);
        }
    }

    // ---- Explicit UI / Voice Command Triggers ----

    public void triggerPauseStop() {
        synchronized (lock) {
            voicePlayer.pause();
        }
        ui.onCommandTriggered("Sus / Dur");
        enterSilentListeningMode(State.PAUSED_MUTED, "Duraklatıldı — \"devam et\" veya \"konuş\" deyin", 180L);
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
            enterSpeakingAudioMode("Devam ediyor — \"dur\" veya \"sus\" diyebilirsiniz");
        } else if (held != null) {
            enterSpeakingAudioMode("Devam ediyor — \"dur\" veya \"sus\" diyebilirsiniz");
            voicePlayer.speakSentences(held, this::fetchBundledOrLiveMp3);
        } else {
            enterSilentListeningMode(State.IDLE_LISTENING, "Dinliyorum — konuşabilirsiniz", 100L);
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
        synchronized (lock) {
            resumedTrack = voicePlayer.resume();
            if (!resumedTrack && heldPausedSentences != null && !heldPausedSentences.isEmpty()) {
                held = heldPausedSentences;
                heldPausedSentences = null;
            }
        }
        ui.onCommandTriggered("Konuş");
        if (resumedTrack) {
            enterSpeakingAudioMode("Konuşuyor — \"dur\" veya \"sus\" diyebilirsiniz");
        } else if (held != null) {
            enterSpeakingAudioMode("Konuşuyor — \"dur\" veya \"sus\" diyebilirsiniz");
            voicePlayer.speakSentences(held, this::fetchBundledOrLiveMp3);
        } else {
            enterSilentListeningMode(State.IDLE_LISTENING, "Dinliyorum — konuşabilirsiniz", 100L);
        }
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
        speakPhrasesDirectly(Collections.singletonList(phrase), false);
    }

    // ---- Android SpeechRecognizer (Silent / Paused Mode) Handlers ----

    private void handleLivePartialFromAndroidStt(String partial) {
        if (state != State.PAUSED_MUTED) return;
        CommandParser.ParsedCommand cmd = CommandParser.parse(partial, true, false, true, "");
        if (cmd.action == CommandParser.Action.RESUME) {
            if (isDuplicateCommand(CommandParser.Action.RESUME)) return;
            Log.i(TAG, "Instant partial resume from Android STT: " + partial);
            ui.onDiagnostics("Anlık Devam Et (STT): \"" + partial + "\"");
            triggerResume();
        } else if (cmd.action == CommandParser.Action.SPEAK) {
            if (isDuplicateCommand(CommandParser.Action.SPEAK)) return;
            Log.i(TAG, "Instant partial speak from Android STT: " + partial);
            ui.onDiagnostics("Anlık Konuş (STT): \"" + partial + "\"");
            triggerSpeak("");
        }
    }

    private void handleFinalFromAndroidStt(String topText, ArrayList<String> alternatives) {
        State cur = state;
        if (cur == State.SPEAKING || cur == State.STOPPED) return;
        boolean paused = (cur == State.PAUSED_MUTED);

        // Check all recognition hypotheses for control commands first (makes "devam et" / "konuş" rock-solid).
        List<String> candidates = (alternatives != null && !alternatives.isEmpty())
                ? alternatives
                : Collections.singletonList(topText);

        for (String cand : candidates) {
            if (cand == null || cand.trim().isEmpty()) continue;
            CommandParser.ParsedCommand cmd = CommandParser.parse(cand, false, cur == State.THINKING, paused, "");
            if (cmd.action == CommandParser.Action.PAUSE_STOP) {
                if (!paused && !isDuplicateCommand(CommandParser.Action.PAUSE_STOP)) {
                    triggerPauseStop();
                }
                return;
            }
            if (cmd.action == CommandParser.Action.RESUME) {
                if (paused && !isDuplicateCommand(CommandParser.Action.RESUME)) {
                    triggerResume();
                }
                return;
            }
            if (cmd.action == CommandParser.Action.SPEAK) {
                if (!cmd.remainder.isEmpty()) {
                    if (!isDuplicateCommand(CommandParser.Action.SPEAK)) {
                        triggerSpeak(cmd.remainder);
                    }
                    return;
                } else if (paused) {
                    if (!isDuplicateCommand(CommandParser.Action.SPEAK)) {
                        triggerSpeak("");
                    }
                    return;
                }
            }
        }

        if (paused) {
            Log.i(TAG, "Paused — ignored non-command: " + topText);
            return;
        }

        String norm = CommandParser.normalize(topText);
        if (norm.length() < 2) return;
        submitUserQuestion(topText);
    }

    // ---- Playback Barge-In (Speaking Mode) Handlers ----

    private boolean handlePlaybackKwsStop(String keyword) {
        if (state != State.SPEAKING && state != State.THINKING) return false;
        if (isDuplicateCommand(CommandParser.Action.PAUSE_STOP)) return true;
        Log.i(TAG, "Instant playback KWS stop: " + keyword);
        ui.onDiagnostics("Anlık Durdurma (KWS): " + keyword);
        triggerPauseStop();
        return true;
    }

    private void verifyPlaybackBargeInClip(float[] samples16k) {
        if (state != State.SPEAKING) return;
        if (bargeInInFlight.get() >= 1) return;
        final String ownAtCapture = voicePlayer.getCurrentSpokenText();
        bargeInInFlight.incrementAndGet();

        bargeInSttExecutor.execute(() -> {
            try {
                String text = YakutApiClient.transcribeWhisper(samples16k);
                if (text == null || text.trim().isEmpty()) return;
                if (CommandParser.isWhisperHallucination(text)) return;
                String clean = text.trim();
                Log.i(TAG, "Playback barge-in Whisper heard: " + clean);
                ui.onDiagnostics("Konuşurken duyulan: \"" + clean + "\"");

                if (state != State.SPEAKING) return;
                // During playback, ONLY accept explicit stop commands (never fire off-topic questions from room/echo audio).
                String norm = CommandParser.normalize(clean);
                boolean explicitStop = norm.equals("dur") || norm.equals("durun") || norm.equals("dursana")
                        || norm.equals("sus") || norm.equals("susun") || norm.equals("sussana")
                        || norm.equals("konusma") || norm.equals("bekle") || norm.equals("yeter")
                        || norm.endsWith(" dur") || norm.endsWith(" sus") || norm.endsWith(" konusma");
                if (explicitStop && !CommandParser.isLikelySelfEcho(clean, ownAtCapture)) {
                    if (!isDuplicateCommand(CommandParser.Action.PAUSE_STOP)) {
                        triggerPauseStop();
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Playback barge-in STT skipped: " + e.getMessage());
            } finally {
                bargeInInFlight.decrementAndGet();
            }
        });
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

    // ---- Question Answering (0ms Bundled Emel MP3s -> /chat + /live Emel) ----

    public void submitUserQuestion(String question) {
        final int ticket = turnSeq.incrementAndGet();
        synchronized (lock) {
            heldPausedSentences = null;
        }
        bargeInMonitor.stopMonitoring();
        androidStt.stopListening();
        voicePlayer.cancel();

        ui.onChatMessage(true, question);

        String matchedPage = matchNavigationPage(question);
        if (matchedPage != null && isExplicitPageCommand(question)) {
            ui.onNavigatePage(matchedPage);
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

        if (matchedPage != null && isExplicitPageCommand(question)) {
            String pageKey = topicKeyForPagePath(matchedPage);
            String pagePhrase = knowledgeBase.getPhrase(pageKey, "");
            if (!pagePhrase.isEmpty()) {
                appendHistory(question, pagePhrase);
                speakPhrasesDirectly(Collections.singletonList(pagePhrase), false);
                return;
            }
        }

        // 2. Site-scoped conversational answer -> /chat (no external web search) + live Emel TTS
        setState(State.THINKING, "Yanıt hazırlanıyor...");
        final JSONArray historySnapshot = snapshotHistory();

        chatExecutor.execute(() -> {
            try {
                if (ticket != turnSeq.get()) return;
                String answer = YakutApiClient.chat(question, SYSTEM_REFERENCE, false, historySnapshot);
                if (ticket != turnSeq.get()) return;

                if (answer.isEmpty() || "WEB_ARAMASI_GEREKLI".equalsIgnoreCase(answer.trim())) {
                    answer = "Ben yalnızca Kumtaş İnşaat ve kentsel dönüşüm konularında yardımcı olabiliyorum. Binanız, projelerimiz veya destekler hakkında sorabilirsiniz.";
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

        if (n.contains("projeler") || n.contains("referans")) return "projelerimiz.html";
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
        if (n.contains("hizmetler") || n.contains("karot")) return "hizmetlerimiz.html";
        if (n.contains("bolgeler") || n.contains("hangi ilce")) return "bolgeler.html";
        if (n.contains("sik sorulan") || n.equals("sss") || n.contains("6306") || n.contains("sorular")) {
            return "sss.html";
        }
        if (n.contains("kentsel donusum") || n.contains("kentsel donusme") || n.contains("yarisi bizden") || n.contains("kira yardim")) {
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

    private static boolean isExplicitPageCommand(String rawQuestion) {
        String n = CommandParser.normalize(rawQuestion);
        return n.contains("sayfa") || n.contains("ac") || n.contains("git") || n.contains("goster")
                || n.equals("ana sayfa") || n.equals("anasayfa")
                || n.equals("kurumsal") || n.equals("projelerimiz") || n.equals("hizmetlerimiz")
                || n.equals("bolgeler") || n.equals("bolgelerimiz") || n.equals("malzemeler")
                || n.equals("imar plani") || n.equals("sss") || n.equals("iletisim") || n.equals("basvuru");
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
        androidStt.stopListening();
        setState(State.SPEAKING, "Konuşuyor — \"dur\" veya \"sus\" diyebilirsiniz");
        voicePlayer.speakSentences(phrases, this::fetchBundledOrLiveMp3);
    }

    private void setState(State next, String subtitle) {
        this.state = next;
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
                while (chatHistory.size() > 16) chatHistory.remove(0);
            } catch (Exception ignored) {}
        }
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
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
