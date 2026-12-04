package tr.com.kumtas.yakut.voice;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Process;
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
 * Designed for zero audio dropouts/stuttering:
 * - Plays on THREAD_PRIORITY_URGENT_AUDIO so ONNX/TFLite/WebView never starve audio writes.
 * - Uses a generous 600ms ring buffer at 48 kHz mono with pre-fill before play() and WRITE_BLOCKING.
 * - Reuses a single AudioTrack across consecutive sentences to avoid HAL teardown/reopen clicks.
 * - Tracks hardware playback head position so pause/resume is instant (<10ms) and resumes at the exact word,
 *   and end-of-clip draining never truncates sentence endings.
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
    private final ExecutorService playExecutor = Executors.newSingleThreadExecutor(r -> new Thread(() -> {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        } catch (Throwable ignored) {}
        r.run();
    }, "Yakut-Play"));
    private final ExecutorService fetchExecutor = Executors.newFixedThreadPool(2, r -> new Thread(r, "Yakut-TTSFetch"));

    private final Object stateLock = new Object();
    private AudioTrack activeTrack;
    private long generation = 0;
    private boolean playing = false;
    private boolean paused = false;
    private boolean hasActiveJob = false;
    private long pausedHeadAtFlush = 0L;
    private boolean trackFlushedOnPause = false;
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
            pausedHeadAtFlush = 0L;
            trackFlushedOnPause = false;
            currentSpokenText = clean.get(0);
        }

        final List<Future<Mp3Decoder.DecodedAudio>> futures = new ArrayList<>(clean.size());
        for (String sentence : clean) {
            futures.add(fetchExecutor.submit(() -> loadSentenceAudio(sentence, fetcher, token)));
        }

        playExecutor.execute(() -> {
            boolean completedNaturally = false;
            AudioTrack track = null;
            int trackSampleRate = 0;
            int trackBufBytes = 0;
            long streamFramesSinceFlush = 0L;
            boolean trackPlaying = false;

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

                    // Create or reuse AudioTrack when sample rate matches (normally always 48 kHz).
                    if (track == null || trackSampleRate != audio.sampleRate) {
                        if (track != null) {
                            drainTrack(track, streamFramesSinceFlush, trackSampleRate, token);
                            releaseTrack(track);
                            track = null;
                            trackPlaying = false;
                            streamFramesSinceFlush = 0L;
                        }
                        int minBuf = AudioTrack.getMinBufferSize(
                                audio.sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
                        if (minBuf <= 0) return;
                        // Generous 600ms ring buffer eliminates underruns under CPU/UI load.
                        trackBufBytes = Math.max(minBuf * 4, (audio.sampleRate * 6 / 10) * 2);
                        track = buildAudioTrack(audio.sampleRate, trackBufBytes);
                        trackSampleRate = audio.sampleRate;
                        streamFramesSinceFlush = 0L;
                        trackPlaying = false;
                        synchronized (stateLock) {
                            if (token != generation) {
                                releaseTrack(track);
                                track = null;
                                return;
                            }
                            activeTrack = track;
                        }
                    } else if (i > 0 && trackPlaying) {
                        // Insert a smooth 120ms silence gap between consecutive sentences on the same track.
                        short[] gap = new short[(audio.sampleRate * 12) / 100];
                        int gapWritten = writeChunkBlocking(track, gap, 0, gap.length, token);
                        if (gapWritten > 0) {
                            streamFramesSinceFlush += gapWritten;
                        }
                        if (!isTokenCurrent(token)) return;
                    }

                    if (listener != null) listener.onPlaybackStarted(sentence);

                    short[] pcm = audio.pcm;
                    int sampleRate = audio.sampleRate;
                    int frameSize = Math.max(512, (sampleRate * 40) / 1000); // 40ms smooth writes
                    int prefillFrames = Math.min(pcm.length, (sampleRate * 160) / 1000); // 160ms pre-fill before play()
                    int rewindSamples = (sampleRate * 120) / 1000; // 120ms word-start rewind after pause
                    int pos = 0;

                    while (pos < pcm.length) {
                        boolean justResumed = false;
                        long headAtPause = 0L;
                        boolean wasFlushed = false;
                        synchronized (stateLock) {
                            while (paused && token == generation) {
                                playing = false;
                                currentPlaybackRms = 0f;
                                justResumed = true;
                                stateLock.wait();
                            }
                            if (token != generation) return;
                            if (trackFlushedOnPause) {
                                headAtPause = pausedHeadAtFlush;
                                wasFlushed = true;
                                trackFlushedOnPause = false;
                                justResumed = true;
                            }
                            playing = true;
                        }

                        if (justResumed && wasFlushed) {
                            long unplayed = Math.max(0L, streamFramesSinceFlush - headAtPause);
                            int rewind = (int) Math.min(pos, unplayed + rewindSamples);
                            pos = Math.max(0, pos - rewind);
                            streamFramesSinceFlush = 0L;
                            trackPlaying = false;
                        }

                        // Pre-fill buffer before starting AudioTrack so playback never starts in underrun.
                        if (!trackPlaying) {
                            int pre = Math.min(prefillFrames, pcm.length - pos);
                            if (pre > 0) {
                                int w = writeChunkBlocking(track, pcm, pos, pre, token);
                                if (w < 0) return;
                                pos += w;
                                streamFramesSinceFlush += w;
                            }
                            synchronized (stateLock) {
                                if (token != generation) return;
                                if (!paused) {
                                    track.setVolume(1.0f);
                                    track.play();
                                    trackPlaying = true;
                                    playing = true;
                                }
                            }
                            if (pos >= pcm.length) break;
                            continue;
                        }

                        int count = Math.min(frameSize, pcm.length - pos);
                        currentPlaybackRms = computeRms(pcm, pos, count);
                        int written = writeChunkBlocking(track, pcm, pos, count, token);
                        if (written < 0) return;
                        if (written == 0 && isPaused()) {
                            continue;
                        }
                        pos += written;
                        streamFramesSinceFlush += written;
                    }
                }

                if (track != null && trackPlaying && isTokenCurrent(token)) {
                    // Append 80ms of silence and wait for hardware playback head to finish cleanly.
                    short[] tail = new short[(trackSampleRate * 8) / 100];
                    int tailW = writeChunkBlocking(track, tail, 0, tail.length, token);
                    if (tailW > 0) streamFramesSinceFlush += tailW;
                    drainTrack(track, streamFramesSinceFlush, trackSampleRate, token);
                }

                completedNaturally = isTokenCurrent(token);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                Log.e(TAG, "AudioTrack playback error", e);
            } finally {
                for (Future<Mp3Decoder.DecodedAudio> f : futures) {
                    if (!f.isDone()) f.cancel(true);
                }
                currentPlaybackRms = 0f;
                if (track != null) {
                    releaseTrack(track);
                }
                boolean notifyEnd = false;
                synchronized (stateLock) {
                    if (activeTrack == track) {
                        activeTrack = null;
                    }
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
                    pausedHeadAtFlush = activeTrack.getPlaybackHeadPosition() & 0xFFFFFFFFL;
                    trackFlushedOnPause = true;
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

    private AudioTrack buildAudioTrack(int sampleRate, int bufBytes) {
        return new AudioTrack.Builder()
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
    }

    /**
     * Writes samples using WRITE_BLOCKING. Returns frames written (>= 0), or -1 if token was cancelled/errored.
     */
    private int writeChunkBlocking(AudioTrack track, short[] pcm, int offset, int count, long token) {
        int writtenTotal = 0;
        while (writtenTotal < count) {
            if (!isTokenCurrent(token)) return -1;
            if (isPaused()) return writtenTotal;
            int w = track.write(pcm, offset + writtenTotal, count - writtenTotal, AudioTrack.WRITE_BLOCKING);
            if (w < 0) {
                if (!isTokenCurrent(token)) return -1;
                if (isPaused()) return writtenTotal;
                return -1;
            }
            if (w == 0) {
                if (!isTokenCurrent(token)) return -1;
                if (isPaused()) return writtenTotal;
                try {
                    Thread.sleep(5);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return -1;
                }
                continue;
            }
            writtenTotal += w;
        }
        return writtenTotal;
    }

    private void drainTrack(AudioTrack track, long targetFrames, int sampleRate, long token) throws InterruptedException {
        if (sampleRate <= 0 || targetFrames <= 0) return;
        long head = track.getPlaybackHeadPosition() & 0xFFFFFFFFL;
        long remainingFrames = Math.max(0L, targetFrames - head);
        long maxWaitMs = Math.min(1200L, (remainingFrames * 1000L) / sampleRate + 260L);
        long deadline = SystemClock.elapsedRealtime() + maxWaitMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (!isTokenCurrent(token)) return;
            if (isPaused()) {
                if (!waitWhilePaused(token)) return;
                return;
            }
            long curHead = track.getPlaybackHeadPosition() & 0xFFFFFFFFL;
            if (curHead >= targetFrames) return;
            Thread.sleep(15);
        }
    }

    private void releaseTrack(AudioTrack track) {
        synchronized (stateLock) {
            if (activeTrack == track) {
                activeTrack = null;
            }
        }
        try { track.pause(); } catch (Exception ignored) {}
        try { track.flush(); } catch (Exception ignored) {}
        try { track.stop(); } catch (Exception ignored) {}
        try { track.release(); } catch (Exception ignored) {}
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
