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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import tr.com.kumtas.yakut.net.YakutApiClient;
import tr.com.kumtas.yakut.voice.CommandParser;
import tr.com.kumtas.yakut.voice.SpeechEngine;
import tr.com.kumtas.yakut.voice.VoiceAudioSession;
import tr.com.kumtas.yakut.voice.VoicePlayer;

/**
 * Full-duplex conversational voice controller for Yakut.
 *
 * Manages state transitions (IDLE_LISTENING, THINKING, SPEAKING, PAUSED_MUTED),
 * instant voice commands (sus, dur, devam et, konuş), mid-sentence barge-in,
 * self-echo suppression, multi-turn chat history, and sentence-pipelined Emel speech.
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
        void onError(String message);
    }

    private static final String SYSTEM_REFERENCE =
            "Sen Kumtaş İnşaat'ın sesli yapay zeka asistanı Yakut'sun. "
                    + "Kullanıcı ile telefonda konuşur gibi sıcak, samimi, akıcı ve doğal Türkçe sohbet et. "
                    + "Cevapların konuşma dilinde, net ve akıcı olsun; madde işareti veya yıldız kullanma. "
                    + "Kentsel dönüşüm, inşaat, projeler veya genel sohbet konularında yardımcı ol.";

    private static final String GREETING_TEXT =
            "Merhaba, ben Yakut. Telefonda gibi rahatça sohbet edebiliriz, sizi dinliyorum.";

    private static final String RESUME_WAKE_TEXT = "Dinliyorum, buyurun.";
    private static final String SPEAK_PROMPT_TEXT = "Sizi dinliyorum, ne hakkında konuşalım?";

    private final UiCallbacks ui;
    private final VoiceAudioSession audioSession;
    private final VoicePlayer voicePlayer;
    private final SpeechEngine speechEngine;

    private final ExecutorService chatExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "Yakut-Chat"));
    private final ExecutorService rescueExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "Yakut-WhisperRescue"));

    private final AtomicInteger turnSeq = new AtomicInteger(0);
    private final AtomicBoolean whisperRescueBusy = new AtomicBoolean(false);
    private final Object lock = new Object();

    private volatile State state = State.INITIALIZING;
    private volatile boolean greeted = false;
    private volatile long lastPlaybackEndedMs = 0;
    private volatile String lastSpokenSentence = "";
    private volatile long lastCommandAtMs = 0;
    private volatile CommandParser.Action lastCommandAction = CommandParser.Action.NONE;

    // If user says "sus" while THINKING, we hold the generated sentences here until "devam et" / "konuş".
    private List<String> heldPausedSentences = null;

    // Rolling 10-turn conversation memory.
    private final List<JSONObject> chatHistory = new ArrayList<>();

    public ConversationController(Context context, UiCallbacks ui) {
        this.ui = ui;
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
                setState(State.IDLE_LISTENING, "Türkçe ses motoru hazır");
            }

            @Override
            public void onMicStarted() {
                audioSession.reassertRouting();
                if (!greeted) {
                    greeted = true;
                    prefetchCommonClips();
                    speakAssistantMessage(GREETING_TEXT, false);
                } else if (state == State.INITIALIZING || state == State.STOPPED) {
                    setState(State.IDLE_LISTENING, "Dinliyorum — konuşabilirsiniz");
                }
            }

            @Override
            public void onMicLevel(float level01) {
                ui.onMicLevel(level01);
            }

            @Override
            public void onNearFieldSpeechBurst() {
                if (voicePlayer.isPlaying()) {
                    voicePlayer.duckTemporarily(650);
                }
            }

            @Override
            public boolean onPartial(String text) {
                ui.onPartialHeard(text);
                return handleTranscript(text, true, false);
            }

            @Override
            public void onFinal(String text) {
                ui.onPartialHeard("");
                handleTranscript(text, false, false);
            }

            @Override
            public void onMissedSpeech(short[] utterancePcm16k) {
                runWhisperRescue(utterancePcm16k);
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
        chatExecutor.shutdownNow();
        rescueExecutor.shutdownNow();
        voicePlayer.release();
        speechEngine.release();
    }

    // ---- Explicit UI / Voice Command Triggers ----

    public void triggerPauseStop() {
        synchronized (lock) {
            boolean pausedExisting = voicePlayer.pause();
            speechEngine.setPlaybackActive(false);
            if (!pausedExisting && state == State.THINKING) {
                // Keep thinking request running? Better: let it store result in heldPausedSentences
                // when it finishes if state stays PAUSED_MUTED, without speaking!
            }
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
            voicePlayer.speakSentences(held, YakutApiClient::synthesizeEmel);
        } else {
            setState(State.IDLE_LISTENING, "Dinliyorum — konuşabilirsiniz");
            speakQuickClip(RESUME_WAKE_TEXT);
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
            voicePlayer.speakSentences(held, YakutApiClient::synthesizeEmel);
        } else if (previous == State.PAUSED_MUTED) {
            setState(State.IDLE_LISTENING, "Dinliyorum — konuşabilirsiniz");
            speakQuickClip(RESUME_WAKE_TEXT);
        } else if (previous == State.IDLE_LISTENING) {
            speakQuickClip(SPEAK_PROMPT_TEXT);
        }
    }

    public void submitTextFromUi(String text) {
        if (text == null || text.trim().isEmpty()) return;
        handleTranscript(text.trim(), false, false);
    }

    // ---- Core Transcript & State Machine Logic ----

    private boolean handleTranscript(String rawText, boolean isPartial, boolean fromWhisper) {
        if (rawText == null || rawText.trim().isEmpty()) return false;
        if (fromWhisper && CommandParser.isWhisperHallucination(rawText)) return false;

        State cur = state;
        boolean speakingOrThinking = (cur == State.SPEAKING || cur == State.THINKING || voicePlayer.isPlaying());
        boolean paused = (cur == State.PAUSED_MUTED);
        String ownText = speakingOrThinking
                ? voicePlayer.getCurrentSpokenText()
                : ((SystemClock.elapsedRealtime() - lastPlaybackEndedMs < 1400) ? lastSpokenSentence : "");

        CommandParser.ParsedCommand cmd = CommandParser.parse(
                rawText, isPartial, speakingOrThinking, paused, ownText
        );

        if (cmd.action != CommandParser.Action.NONE) {
            long now = SystemClock.elapsedRealtime();
            if (cmd.action == lastCommandAction && now - lastCommandAtMs < 650) {
                return true;
            }
            lastCommandAction = cmd.action;
            lastCommandAtMs = now;
            Log.i(TAG, "Voice command [" + cmd.action + "] from: " + rawText + " (partial=" + isPartial + ")");

            if (cmd.action == CommandParser.Action.PAUSE_STOP) {
                triggerPauseStop();
                return true;
            }
            if (cmd.action == CommandParser.Action.RESUME) {
                if (paused || !speakingOrThinking) {
                    triggerResume();
                }
                return true;
            }
            if (cmd.action == CommandParser.Action.SPEAK) {
                if (paused || !speakingOrThinking || !cmd.remainder.isEmpty()) {
                    triggerSpeak(cmd.remainder);
                }
                return true;
            }
        }

        // Only control commands execute on partial results; conversational turns wait for final endpoint.
        if (isPartial) return false;

        // While PAUSED_MUTED, stay quiet and ignore ambient conversation until "devam et" or "konuş".
        if (paused) {
            Log.i(TAG, "Muted/paused - ignoring non-command speech: " + rawText);
            return false;
        }

        // Reject self-echo from speaker.
        if (!ownText.isEmpty() && CommandParser.isLikelySelfEcho(rawText, ownText)) {
            Log.i(TAG, "Ignored self-echo: " + rawText);
            return false;
        }

        String normalized = CommandParser.normalize(rawText);
        if (normalized.length() < 2) return false;

        // During SPEAKING or THINKING, allow natural conversational barge-in for real utterances!
        if (speakingOrThinking) {
            int wordCount = normalized.split(" ").length;
            if (wordCount < 2 && !isMeaningfulSingleWord(normalized)) {
                return false;
            }
            Log.i(TAG, "Conversational barge-in: " + rawText);
        }

        submitUserQuestion(rawText.trim());
        return true;
    }

    private void runWhisperRescue(short[] pcm16k) {
        if (state == State.STOPPED || state == State.INITIALIZING) return;
        if (!whisperRescueBusy.compareAndSet(false, true)) return;
        rescueExecutor.execute(() -> {
            try {
                String text = YakutApiClient.transcribeWhisper(pcm16k);
                if (!text.isEmpty() && !CommandParser.isWhisperHallucination(text)) {
                    Log.i(TAG, "Whisper rescue heard: " + text);
                    handleTranscript(text, false, true);
                }
            } catch (Exception e) {
                Log.w(TAG, "Whisper rescue failed: " + e.getMessage());
            } finally {
                whisperRescueBusy.set(false);
            }
        });
    }

    private void submitUserQuestion(String question) {
        final int ticket = turnSeq.incrementAndGet();
        synchronized (lock) {
            heldPausedSentences = null;
        }
        voicePlayer.cancel();
        speechEngine.setPlaybackActive(false);

        ui.onChatMessage(true, question);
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

                // If user said "sus" / "dur" while we were thinking, hold the answer quietly until "devam et"!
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
                voicePlayer.speakSentences(sentences, YakutApiClient::synthesizeEmel);
            } catch (Exception e) {
                Log.e(TAG, "Chat request failed", e);
                if (ticket != turnSeq.get()) return;
                if (state != State.PAUSED_MUTED) {
                    String errMsg = "Bağlantıda kısa bir sorun oldu, tekrar söyleyebilir misiniz?";
                    ui.onChatMessage(false, errMsg);
                    speakQuickClip(errMsg);
                }
            }
        });
    }

    private void speakAssistantMessage(String text, boolean skipUi) {
        if (!skipUi) {
            ui.onChatMessage(false, text);
        }
        List<String> sentences = splitIntoNaturalSentences(text);
        setState(State.SPEAKING, "Konuşuyor — \"sus\" veya \"dur\" diyebilirsiniz");
        voicePlayer.speakSentences(sentences, YakutApiClient::synthesizeEmel);
    }

    private void speakQuickClip(String text) {
        setState(State.SPEAKING, "Konuşuyor — \"sus\" veya \"dur\" diyebilirsiniz");
        voicePlayer.speakSentences(Collections.singletonList(text), YakutApiClient::synthesizeEmel);
    }

    private void prefetchCommonClips() {
        voicePlayer.prefetchPhrase(RESUME_WAKE_TEXT, YakutApiClient::synthesizeEmel);
        voicePlayer.prefetchPhrase(SPEAK_PROMPT_TEXT, YakutApiClient::synthesizeEmel);
    }

    private void setState(State next, String subtitle) {
        this.state = next;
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

    /**
     * Splits a reply into natural speakable chunks so sentence 1 plays quickly
     * while subsequent sentences prefetch smoothly without choppy 2-word fragments.
     */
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
            if (buffer.length() >= 38) {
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
