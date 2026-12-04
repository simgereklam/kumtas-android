package tr.com.kumtas.yakut.voice;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Bundle;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Full-duplex speech player outputting exclusively on USAGE_VOICE_COMMUNICATION
 * AudioTrack so Android's hardware AcousticEchoCanceler cancels assistant speech.
 *
 * Supports sentence-by-sentence pipelined Emel MP3 prefetching, offline Android TTS
 * fallback through the same AudioTrack, millisecond-accurate pause/resume with word-start
 * rewind, and temporary barge-in ducking.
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

    private final Context context;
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
    private volatile long duckUntilMs = 0;
    private volatile float currentPlaybackRms = 0f;

    // Small LRU cache for quick phrases like greetings & "Dinliyorum, buyurun."
    private final Map<String, Mp3Decoder.DecodedAudio> audioCache =
            Collections.synchronizedMap(new LinkedHashMap<String, Mp3Decoder.DecodedAudio>(24, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Mp3Decoder.DecodedAudio> eldest) {
                    return size() > 20;
                }
            });

    // Offline Android TTS fallback (synthesizes to WAV -> played on USAGE_VOICE_COMMUNICATION AudioTrack)
    private TextToSpeech fallbackTts;
    private volatile boolean ttsReady = false;
    private final AtomicInteger ttsSeq = new AtomicInteger(0);
    private final Map<String, CountDownLatch> ttsLatches = Collections.synchronizedMap(new LinkedHashMap<>());

    public VoicePlayer(Context context, PlaybackListener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        initFallbackTts();
    }

    private void initFallbackTts() {
        try {
            fallbackTts = new TextToSpeech(context, status -> {
                if (status != TextToSpeech.SUCCESS || fallbackTts == null) return;
                int res = fallbackTts.setLanguage(new Locale("tr", "TR"));
                if (res >= TextToSpeech.LANG_AVAILABLE) {
                    ttsReady = true;
                    fallbackTts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                        @Override public void onStart(String utteranceId) {}
                        @Override public void onDone(String utteranceId) {
                            CountDownLatch latch = ttsLatches.remove(utteranceId);
                            if (latch != null) latch.countDown();
                        }
                        @Override public void onError(String utteranceId) {
                            CountDownLatch latch = ttsLatches.remove(utteranceId);
                            if (latch != null) latch.countDown();
                        }
                    });
                }
            });
        } catch (Exception e) {
            Log.w(TAG, "Fallback TTS unavailable", e);
        }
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

    /**
     * Briefly ducks assistant speech volume when near-field user speech is detected,
     * making barge-in commands ("sus", "dur") dramatically cleaner for STT.
     */
    public void duckTemporarily(long durationMs) {
        long until = SystemClock.elapsedRealtime() + durationMs;
        if (until > duckUntilMs) {
            duckUntilMs = until;
        }
        synchronized (stateLock) {
            if (activeTrack != null && playing && !paused) {
                try { activeTrack.setVolume(0.22f); } catch (Exception ignored) {}
            }
        }
    }

    /**
     * Speaks a list of sentences seamlessly using pipelined prefetching.
     */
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

        // Start fetching all sentences concurrently in order via futures (sentence 0 plays ASAP).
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

                    // Wait here if user paused while sentence was still fetching!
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

    /**
     * Immediately pauses playback (< 10ms latency) while preserving exact position
     * and all remaining queued sentences.
     */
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

    /**
     * Resumes paused playback from just before the interrupted word.
     */
    public boolean resume() {
        boolean resumed;
        synchronized (stateLock) {
            if (!hasActiveJob || !paused) return false;
            paused = false;
            resumed = true;
            duckUntilMs = 0;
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

    /**
     * Cancels current and queued speech completely.
     */
    public void cancel() {
        synchronized (stateLock) {
            generation++;
            paused = false;
            playing = false;
            hasActiveJob = false;
            currentSpokenText = "";
            currentPlaybackRms = 0f;
            duckUntilMs = 0;
            stopTrackLocked();
            stateLock.notifyAll();
        }
    }

    public void release() {
        cancel();
        playExecutor.shutdownNow();
        fetchExecutor.shutdownNow();
        if (fallbackTts != null) {
            try {
                fallbackTts.stop();
                fallbackTts.shutdown();
            } catch (Exception ignored) {}
            fallbackTts = null;
        }
    }

    private Mp3Decoder.DecodedAudio loadSentenceAudio(String sentence, AudioFetcher fetcher, long token) {
        if (!isTokenCurrent(token)) return null;
        Mp3Decoder.DecodedAudio cached = audioCache.get(sentence);
        if (cached != null) return cached;

        if (fetcher != null) {
            try {
                byte[] mp3 = fetcher.fetchMp3(sentence);
                if (!isTokenCurrent(token)) return null;
                Mp3Decoder.DecodedAudio decoded = Mp3Decoder.decode(mp3);
                if (decoded != null && decoded.pcm.length > 0) {
                    audioCache.put(sentence, decoded);
                    return decoded;
                }
            } catch (Exception e) {
                Log.w(TAG, "Emel TTS failed, using offline Android TTS fallback: " + e.getMessage());
            }
        }
        if (!isTokenCurrent(token)) return null;
        return synthesizeFallbackTts(sentence);
    }

    private Mp3Decoder.DecodedAudio synthesizeFallbackTts(String sentence) {
        if (!ttsReady || fallbackTts == null) return null;
        String id = "yakut_tts_" + ttsSeq.incrementAndGet();
        File wavFile = new File(context.getCacheDir(), id + ".wav");
        CountDownLatch latch = new CountDownLatch(1);
        ttsLatches.put(id, latch);
        try {
            int res = fallbackTts.synthesizeToFile(sentence, new Bundle(), wavFile, id);
            if (res != TextToSpeech.SUCCESS) {
                ttsLatches.remove(id);
                return null;
            }
            if (!latch.await(10, TimeUnit.SECONDS)) {
                ttsLatches.remove(id);
                return null;
            }
            return readWavFile(wavFile);
        } catch (Exception e) {
            Log.w(TAG, "Fallback TTS synth error", e);
            return null;
        } finally {
            ttsLatches.remove(id);
            //noinspection ResultOfMethodCallIgnored
            wavFile.delete();
        }
    }

    private Mp3Decoder.DecodedAudio readWavFile(File file) {
        if (!file.isFile() || file.length() < 44) return null;
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            byte[] header = new byte[12];
            raf.readFully(header);
            if (!new String(header, 0, 4, StandardCharsets.US_ASCII).equals("RIFF")) return null;
            int channels = 1;
            int sampleRate = 22050;
            int bits = 16;
            while (raf.getFilePointer() + 8 <= raf.length()) {
                byte[] tagBytes = new byte[4];
                raf.readFully(tagBytes);
                String tag = new String(tagBytes, StandardCharsets.US_ASCII);
                int size = Integer.reverseBytes(raf.readInt());
                long next = raf.getFilePointer() + size + (size & 1);
                if (size < 0 || next > raf.length() + 1) break;
                if ("fmt ".equals(tag) && size >= 16) {
                    raf.skipBytes(2); // format
                    channels = Short.reverseBytes(raf.readShort()) & 0xFFFF;
                    sampleRate = Integer.reverseBytes(raf.readInt());
                    raf.skipBytes(6);
                    bits = Short.reverseBytes(raf.readShort()) & 0xFFFF;
                } else if ("data".equals(tag) && bits == 16 && sampleRate > 0) {
                    byte[] pcmBytes = new byte[size];
                    raf.readFully(pcmBytes);
                    short[] mono = Mp3Decoder.toMonoAndNormalize(pcmBytes, Math.max(1, channels), sampleRate);
                    return mono.length > 0 ? new Mp3Decoder.DecodedAudio(mono, sampleRate) : null;
                }
                raf.seek(next);
            }
        } catch (Exception e) {
            Log.w(TAG, "readWavFile failed", e);
        }
        return null;
    }

    private boolean playPcmBlocking(short[] pcm, int sampleRate, long token) {
        int minBuf = AudioTrack.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) return false;
        // Keep buffer compact (~100ms) so pause/stop/ducking are ultra-responsive.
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
            boolean wasDucked = false;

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

                long now = SystemClock.elapsedRealtime();
                boolean shouldDuck = now < duckUntilMs;
                if (shouldDuck != wasDucked) {
                    wasDucked = shouldDuck;
                    try { track.setVolume(shouldDuck ? 0.22f : 1.0f); } catch (Exception ignored) {}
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

            // Wait briefly for the compact hardware buffer to drain unless paused/cancelled.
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
