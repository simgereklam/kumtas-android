package tr.com.kumtas.yakut.voice;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Single-voice Emel speech player outputting exclusively on USAGE_VOICE_COMMUNICATION
 * AudioTrack so Android's hardware AcousticEchoCanceler cancels assistant speech.
 *
 * Uses ONLY Emel MP3 audio (bundled assets first, then live Emel with 1 fast retry) —
 * never switches to a second/robotic Android system TTS voice.
 */
public final class VoicePlayer {
    private static final String TAG = "YakutVoicePlayer";

    public interface AudioFetcher {
        byte[] fetchMp3(String sentence) throws Exception;
    }

    public interface PlaybackListener {
        void onPlaybackStarted(String sentence);
        void onPlaybackPaused();
        void onPlaybackResumed();
        void onPlaybackFinished(boolean completedNaturally);
    }

    private final PlaybackListener listener;
    private final ExecutorService playExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "Yakut-Play"));
    private final ExecutorService fetchExecutor = Executors.newFixedThreadPool(2, r -> new Thread(r, "Yakut-TTSFetch"));

    private final Object stateLock = new Object();
    private AudioTrack activeTrack;
    private long generation = 0;
    private boolean playing = false;
    private boolean paused = false;
    private boolean hasActiveJob = false;
    private volatile String currentSpokenText = "";
    private volatile float currentPlaybackRms = 0f;

    // In-memory LRU cache for fast repeat playback of decoded Emel clips.
    private final Map<String, Mp3Decoder.DecodedAudio> audioCache =
            Collections.synchronizedMap(new LinkedHashMap<String, Mp3Decoder.DecodedAudio>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Mp3Decoder.DecodedAudio> eldest) {
                    return size() > 28;
                }
            });

    public VoicePlayer(Context context, PlaybackListener listener) {
        this.listener = listener;
    }

    public void prefetchPhrase(String phrase, AudioFetcher fetcher) {
        if (phrase == null || phrase.trim().isEmpty() || audioCache.containsKey(phrase)) return;
        fetchExecutor.execute(() -> {
            try {
                byte[] mp3 = fetcher.fetchMp3(phrase);
                Mp3Decoder.DecodedAudio decoded = Mp3Decoder.decode(mp3);
                if (decoded != null) {
                    audioCache.put(phrase, decoded);
                }
            } catch (Exception ignored) {}
        });
    }

    public boolean isPlaying() {
        synchronized (stateLock) {
            return playing && !paused;
        }
    }

    public boolean isPaused() {
        synchronized (stateLock) {
            return paused && hasActiveJob;
        }
    }

    public boolean hasActiveJob() {
        synchronized (stateLock) {
            return hasActiveJob;
        }
    }

    public String getCurrentSpokenText() {
        return currentSpokenText;
    }

    public float getPlaybackRms() {
        return currentPlaybackRms;
    }

    public void speakSentences(List<String> sentences, AudioFetcher fetcher) {
        if (sentences == null || sentences.isEmpty()) return;
        final List<String> clean = new ArrayList<>();
        for (String s : sentences) {
            if (s != null && !s.trim().isEmpty()) clean.add(s.trim());
        }
        if (clean.isEmpty()) return;

        final long token;
        synchronized (stateLock) {
            stopTrackLocked();
            generation++;
            token = generation;
            paused = false;
            playing = false;
            hasActiveJob = true;
            currentSpokenText = clean.get(0);
        }

        final List<Future<Mp3Decoder.DecodedAudio>> futures = new ArrayList<>(clean.size());
        for (String sentence : clean) {
            futures.add(fetchExecutor.submit(() -> loadSentenceAudio(sentence, fetcher, token)));
        }

        playExecutor.execute(() -> {
            boolean completedNaturally = false;
            try {
                for (int i = 0; i < clean.size(); i++) {
                    if (!isTokenCurrent(token)) return;
                    String sentence = clean.get(i);
                    currentSpokenText = sentence;

                    Mp3Decoder.DecodedAudio audio = null;
                    try {
                        audio = futures.get(i).get(30, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        Log.w(TAG, "Sentence fetch error", e);
                    }
                    if (!isTokenCurrent(token)) return;
                    if (audio == null || audio.pcm.length == 0) continue;

                    if (!waitWhilePaused(token)) return;

                    if (listener != null) listener.onPlaybackStarted(sentence);
                    boolean ok = playPcmBlocking(audio.pcm, audio.sampleRate, token);
                    if (!ok) return;
                }
                completedNaturally = isTokenCurrent(token);
            } finally {
                for (Future<Mp3Decoder.DecodedAudio> f : futures) {
                    if (!f.isDone()) f.cancel(true);
                }
                boolean notifyEnd = false;
                synchronized (stateLock) {
                    if (token == generation) {
                        stopTrackLocked();
                        playing = false;
                        paused = false;
                        hasActiveJob = false;
                        currentPlaybackRms = 0f;
                        notifyEnd = true;
                    }
                }
                if (notifyEnd && listener != null) {
                    listener.onPlaybackFinished(completedNaturally);
                }
            }
        });
    }

    public boolean pause() {
        boolean changed;
        synchronized (stateLock) {
            if (!hasActiveJob) return false;
            changed = !paused;
            paused = true;
            playing = false;
            currentPlaybackRms = 0f;
            if (activeTrack != null) {
                try {
                    activeTrack.pause();
                    activeTrack.flush();
                } catch (Exception ignored) {}
            }
        }
        if (changed && listener != null) {
            listener.onPlaybackPaused();
        }
        return true;
    }

    public boolean resume() {
        boolean resumed;
        synchronized (stateLock) {
            if (!hasActiveJob || !paused) return false;
            paused = false;
            resumed = true;
            if (activeTrack != null) {
                try {
                    activeTrack.setVolume(1.0f);
                    activeTrack.play();
                } catch (Exception ignored) {}
            }
            stateLock.notifyAll();
        }
        if (resumed && listener != null) {
            listener.onPlaybackResumed();
        }
        return true;
    }

    public void cancel() {
        synchronized (stateLock) {
            generation++;
            paused = false;
            playing = false;
            hasActiveJob = false;
            currentSpokenText = "";
            currentPlaybackRms = 0f;
            stopTrackLocked();
            stateLock.notifyAll();
        }
    }

    public void release() {
        cancel();
        playExecutor.shutdownNow();
        fetchExecutor.shutdownNow();
    }

    private Mp3Decoder.DecodedAudio loadSentenceAudio(String sentence, AudioFetcher fetcher, long token) {
        if (!isTokenCurrent(token)) return null;
        Mp3Decoder.DecodedAudio cached = audioCache.get(sentence);
        if (cached != null) return cached;

        if (fetcher == null) return null;
        // Single-voice Emel only: retry once cleanly on transient network hiccup; never mix system TTS.
        for (int attempt = 0; attempt < 2; attempt++) {
            if (!isTokenCurrent(token)) return null;
            try {
                byte[] mp3 = fetcher.fetchMp3(sentence);
                if (!isTokenCurrent(token)) return null;
                Mp3Decoder.DecodedAudio decoded = Mp3Decoder.decode(mp3);
                if (decoded != null && decoded.pcm.length > 0) {
                    audioCache.put(sentence, decoded);
                    return decoded;
                }
            } catch (Exception e) {
                Log.w(TAG, "Emel audio fetch attempt " + (attempt + 1) + " failed: " + e.getMessage());
                if (attempt == 0) {
                    try { Thread.sleep(250); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                }
            }
        }
        return null;
    }

    private boolean playPcmBlocking(short[] pcm, int sampleRate, long token) {
        int minBuf = AudioTrack.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) return false;
        int bufBytes = Math.max(minBuf, (sampleRate / 10) * 2);

        AudioTrack track = null;
        try {
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build())
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();

            synchronized (stateLock) {
                if (token != generation) {
                    track.release();
                    return false;
                }
                activeTrack = track;
                if (!paused) {
                    track.setVolume(1.0f);
                    track.play();
                    playing = true;
                }
            }

            int frameSize = Math.max(256, sampleRate / 50); // 20ms chunks
            int rewindSamples = (sampleRate * 9) / 100;     // 90ms word-start rewind after pause
            int pos = 0;

            while (pos < pcm.length) {
                boolean justResumed = false;
                synchronized (stateLock) {
                    while (paused && token == generation) {
                        playing = false;
                        currentPlaybackRms = 0f;
                        justResumed = true;
                        stateLock.wait();
                    }
                    if (token != generation) return false;
                    playing = true;
                }

                if (justResumed) {
                    pos = Math.max(0, pos - rewindSamples);
                }

                int count = Math.min(frameSize, pcm.length - pos);
                currentPlaybackRms = computeRms(pcm, pos, count);
                int offset = 0;
                while (offset < count) {
                    if (!isTokenCurrent(token)) return false;
                    if (isPaused()) break;
                    int written = track.write(pcm, pos + offset, count - offset, AudioTrack.WRITE_NON_BLOCKING);
                    if (written < 0) {
                        if (!isTokenCurrent(token)) return false;
                        if (isPaused()) break;
                        return false;
                    }
                    if (written == 0) {
                        Thread.sleep(5);
                        continue;
                    }
                    offset += written;
                }
                pos += offset;
            }

            int drainMs = Math.min(180, (bufBytes * 1000) / Math.max(1, sampleRate * 2));
            long deadline = SystemClock.elapsedRealtime() + drainMs;
            while (SystemClock.elapsedRealtime() < deadline) {
                if (!isTokenCurrent(token)) return false;
                if (isPaused()) {
                    if (!waitWhilePaused(token)) return false;
                    break;
                }
                Thread.sleep(15);
            }
            return isTokenCurrent(token);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            Log.e(TAG, "AudioTrack playback error", e);
            return false;
        } finally {
            currentPlaybackRms = 0f;
            synchronized (stateLock) {
                if (activeTrack == track) {
                    activeTrack = null;
                }
            }
            if (track != null) {
                try { track.pause(); } catch (Exception ignored) {}
                try { track.flush(); } catch (Exception ignored) {}
                try { track.stop(); } catch (Exception ignored) {}
                try { track.release(); } catch (Exception ignored) {}
            }
        }
    }

    private boolean waitWhilePaused(long token) {
        synchronized (stateLock) {
            while (paused && token == generation) {
                playing = false;
                currentPlaybackRms = 0f;
                try {
                    stateLock.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return token == generation;
        }
    }

    private boolean isTokenCurrent(long token) {
        synchronized (stateLock) {
            return token == generation;
        }
    }

    private void stopTrackLocked() {
        AudioTrack t = activeTrack;
        activeTrack = null;
        if (t != null) {
            try { t.pause(); } catch (Exception ignored) {}
            try { t.flush(); } catch (Exception ignored) {}
        }
    }

    private static float computeRms(short[] pcm, int offset, int count) {
        if (count <= 0) return 0f;
        double sum = 0;
        for (int i = 0; i < count; i++) {
            double v = pcm[offset + i] / 32768.0;
            sum += v * v;
        }
        return (float) Math.sqrt(sum / count);
    }
}
