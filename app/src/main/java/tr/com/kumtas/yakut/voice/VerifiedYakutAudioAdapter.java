package tr.com.kumtas.yakut.voice;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import tr.com.kumtas.yakut.aectest.audio.CommandDetector;
import tr.com.kumtas.yakut.aectest.audio.FullDuplexAecTestEngine;

/**
 * One microphone, one AudioTrack: the verified Yakut voice-test engine is
 * the only audio device owner. This adapter preserves the existing Kumtas
 * conversation + 198 Emel MP3 + native pages APIs.
 */
public final class VerifiedYakutAudioAdapter {
    public interface AudioFetcher {
        byte[] fetchMp3(String sentence) throws Exception;
    }
    public interface Listener {
        void onEngineStarted(boolean aec3Ready, boolean kwsReady, String statusNote);
        void onPlaybackStarted(String sentence);
        void onPlaybackPaused(boolean triggeredByBargeIn);
        void onPlaybackResumed();
        void onPlaybackFinished(boolean completedNaturally);
        void onMicLevel(float level01);
        void onSpeechActivity(boolean speakingNow);
        void onDiagnostics(String diagLine);
        boolean onKeywordSpotted(String keyword);
        void onSpeechSegment(float[] samples16k, boolean triggeredByBargeIn);
        void onRecognizedQuestion(String text);
        void onError(String message);
    }

    private final FullDuplexAecTestEngine stable;
    private final Listener listener;
    private final ExecutorService playbackWorker = Executors.newSingleThreadExecutor(r -> new Thread(r, "Yakut-EmelMP3"));
    private final ExecutorService prefetchWorker = Executors.newSingleThreadExecutor(r -> new Thread(r, "Yakut-MP3Prefetch"));
    private final AtomicLong playbackVersion = new AtomicLong();
    private final Object queueLock = new Object();
    private final List<String> pending = new ArrayList<>();
    private AudioFetcher activeFetcher;
    private volatile String currentSpokenText = "";
    private volatile boolean active = false;
    private volatile boolean playingBatch = false;
    private volatile boolean pausedExternally = false;

    public VerifiedYakutAudioAdapter(Context context, Listener listener) {
        this.listener = listener;
        this.stable = new FullDuplexAecTestEngine(context, new FullDuplexAecTestEngine.Listener() {
            @Override public void onTelemetry(FullDuplexAecTestEngine.TelemetrySnapshot snapshot) {
                listener.onMicLevel(Math.min(1f, Math.max(0f, snapshot.cleanMicRms * 14f)));
            }
            @Override public void onRecognizerStatus(boolean ready, String status) {
                listener.onDiagnostics("Çalışan Vosk komut motoru: " + status);
            }
            @Override public void onLiveTranscript(String text) {
                if (text != null && !text.isEmpty()) listener.onDiagnostics("Duyulan: " + text);
            }
            @Override public void onCommandAction(CommandDetector.Command c, String label, String text, long acousticMs, long execMs, boolean affected) {
                if (c == CommandDetector.Command.STOP_DUR || c == CommandDetector.Command.STOP_SUS) {
                    listener.onKeywordSpotted(c == CommandDetector.Command.STOP_SUS ? "sus" : "dur");
                } else if (c == CommandDetector.Command.RESUME_DEVAM) {
                    listener.onKeywordSpotted("devam et");
                }
            }
            @Override public void onNaturalBargeIn(float p, long acousticMs, long execMs) {
                pausedExternally = true;
                listener.onPlaybackPaused(true);
            }
            @Override public void onEchoRejected(String text) { listener.onDiagnostics("Yankı reddedildi"); }
            @Override public void onLogEvent(String message) { Log.d("YakutStable", message); }
            @Override public void onAudioPlaybackFinished() { onClipFinished(); }
            @Override public void onSpeechSegment(float[] samples16k, boolean interruptedPlayback) {
                listener.onSpeechSegment(samples16k, interruptedPlayback);
            }
            @Override public void onRecognizedQuestion(String text) { listener.onRecognizedQuestion(text); }
        });
    }

    public boolean isRunning() { return stable.isMicRunning(); }
    public boolean isPlaying() { return stable.isSpeaking(); }
    public boolean isPaused() { return stable.isPaused(); }
    public String getCurrentSpokenText() { return currentSpokenText; }
    public void setExternalPausedState(boolean paused) { pausedExternally = paused; }
    public void setWakeWordStandby(boolean standby) { /* preserve tested command model mode */ }
    public void start() {
        if (active) return;
        active = true;
        stable.startMic();
        listener.onEngineStarted(true, true, "Yerel Vosk + Silero VAD");
    }
    public void stop() {
        cancelPlayback();
        stable.stopMic();
        active = false;
    }
    public void release() {
        stop();
        playbackWorker.shutdownNow();
        prefetchWorker.shutdownNow();
        stable.release();
    }
    public void prefetchPhrase(String phrase, AudioFetcher fetcher) {
        if (phrase != null && fetcher != null) {
            prefetchWorker.execute(() -> {
                try { fetcher.fetchMp3(phrase); } catch (Exception ignored) {}
            });
        }
    }
    public void speakSentences(List<String> sentences, AudioFetcher fetcher) {
        if (sentences == null || sentences.isEmpty() || fetcher == null) return;
        long version = playbackVersion.incrementAndGet();
        stable.cancelExternalSpeech();
        synchronized (queueLock) {
            pending.clear();
            for (String sentence : sentences) {
                if (sentence != null && !sentence.trim().isEmpty()) pending.add(sentence);
            }
            activeFetcher = fetcher;
            playingBatch = true;
            pausedExternally = false;
        }
        playNext(version);
    }
    private void playNext(long version) {
        final String sentence;
        final AudioFetcher fetcher;
        synchronized (queueLock) {
            if (version != playbackVersion.get() || !playingBatch) return;
            if (pending.isEmpty()) {
                playingBatch = false;
                currentSpokenText = "";
                listener.onPlaybackFinished(true);
                return;
            }
            sentence = pending.remove(0);
            fetcher = activeFetcher;
        }
        playbackWorker.execute(() -> {
            try {
                byte[] mp3 = fetcher.fetchMp3(sentence);
                Mp3Decoder.DecodedAudio decoded = Mp3Decoder.decode(mp3);
                if (decoded == null || decoded.pcm == null || decoded.pcm.length == 0) throw new IllegalStateException("MP3 decoding failed");
                if (version != playbackVersion.get()) return;
                currentSpokenText = sentence;
                stable.startExternalSpeech(decoded.pcm);
                listener.onPlaybackStarted(sentence);
            } catch (Exception e) {
                Log.w("YakutStable", "MP3 playback skipped: " + sentence, e);
                listener.onError("Emel ses kaydı açılamadı: " + e.getMessage());
                if (version == playbackVersion.get()) playNext(version);
            }
        });
    }
    private void onClipFinished() {
        if (playingBatch) playNext(playbackVersion.get());
    }
    public boolean pausePlayback() {
        boolean paused = stable.pauseSpeaking(null);
        if (paused) listener.onPlaybackPaused(false);
        return paused;
    }
    public boolean resumePlayback() {
        boolean resumed = stable.resumeSpeaking(null);
        if (resumed) listener.onPlaybackResumed();
        return resumed;
    }
    public void cancelPlayback() {
        playbackVersion.incrementAndGet();
        synchronized (queueLock) {
            playingBatch = false;
            pending.clear();
            activeFetcher = null;
            currentSpokenText = "";
            pausedExternally = false;
        }
        stable.cancelExternalSpeech();
    }
}
