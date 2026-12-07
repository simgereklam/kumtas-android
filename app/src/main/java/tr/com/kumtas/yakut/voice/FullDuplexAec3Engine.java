package tr.com.kumtas.yakut.voice;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import cn.enaium.webrtc.aec3.Aec3AudioBuffer;
import cn.enaium.webrtc.aec3.Aec3Config;
import cn.enaium.webrtc.aec3.Aec3EchoControl;
import cn.enaium.webrtc.aec3.Aec3Environment;
import cn.enaium.webrtc.aec3.Aec3Factory;
import cn.enaium.webrtc.aec3.Aec3Metrics;
import cn.enaium.webrtc.aec3.Aec3_jvmKt;

/**
 * Synchronized 10ms Lock-Step Full-Duplex Voice Engine powered by Google WebRTC C++ AEC3.
 *
 * Architecture:
 * - Single URGENT_AUDIO thread drives AudioRecord (16 kHz, VOICE_RECOGNITION, 160 samples / 10ms)
 *   and continuous low-latency AudioTrack (48 kHz, USAGE_MEDIA, 480 samples / 10ms) in exact 1:1
 *   10ms frame lock-step (zero clock drift, constant acoustic delay, zero mic blinking).
 * - Every 10ms render frame (16 kHz, PCM16 float scale [-32768..32767]) feeds WebRTC AEC3
 *   analyzeRender() before analyzeCapture() + processCapture(), cancelling Emel's loudspeaker
 *   echo by 20-30 dB ERLE directly in C++ without relying on broken OEM VoIP hardware AEC.
 * - Post-AEC3 clean audio feeds:
 *   1) Custom Turkish command CNN (kws_tr_commands.tflite) for ~120ms local dur / sus / devam et.
 *   2) BargeInDetector for 140ms conversational interruption: immediately pauses Emel (<15ms),
 *      preserves exact paused word cursor for "devam et", and keeps recording the user's speech
 *      (including 280ms pre-roll) cleanly in silence for Whisper /stop-stt.
 *   3) Adaptive noise-floor speech segmenter for natural full-sentence Turkish Q&A.
 */
public final class FullDuplexAec3Engine {
    private static final String TAG = "YakutDuplexAEC3";

    private static final int CAPTURE_RATE = 16000;
    private static final int PLAYBACK_RATE = 48000;
    private static final int FRAME_16K = 160;   // 10.0 ms @ 16 kHz
    private static final int FRAME_48K = 480;   // 10.0 ms @ 48 kHz
    private static final int PREFILL_FRAMES = 8; // 80 ms rock-solid cushion -> zero AudioTrack underruns!
    private static final int PRE_ROLL_FRAMES = 32; // 320 ms rolling clean pre-roll
    private static final int BARGE_PREROLL_FRAMES = 28; // 280 ms pre-roll for barge-in onset
    private static final int FADE_SAMPLES_16K = 80; // 5 ms click-free fade-in
    private static final int SENTENCE_GAP_TICKS = 10; // 100 ms natural breath between sentences
    private static final int TAIL_FLUSH_TICKS = 6; // 60 ms tail before notifying natural end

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
        void onError(String message);
    }

    private static final class PlaybackJob {
        final long token;
        final List<String> sentences;
        final List<Future<Mp3Decoder.DecodedAudio>> futures;
        int sentenceIdx = 0;
        short[] currentPcm = null;
        int samplePos16k = 0;
        int gapTicksRemaining = 0;
        int tailTicksRemaining = 0;
        boolean startedAny = false;

        PlaybackJob(long token, List<String> sentences, List<Future<Mp3Decoder.DecodedAudio>> futures) {
            this.token = token;
            this.sentences = sentences;
            this.futures = futures;
        }

        void cancelFutures() {
            for (Future<Mp3Decoder.DecodedAudio> f : futures) {
                if (!f.isDone()) f.cancel(true);
            }
        }
    }

    private final Context appContext;
    private final Listener listener;

    private final ExecutorService audioThread = Executors.newSingleThreadExecutor(r -> new Thread(() -> {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        } catch (Throwable ignored) {}
        r.run();
    }, "Yakut-DuplexAudio"));

    private final ExecutorService fetchExecutor = Executors.newFixedThreadPool(3, r -> new Thread(r, "Yakut-TTSFetch"));
    private final ExecutorService prefetchExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Yakut-Prefetch");
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    private final ExecutorService eventExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "Yakut-Events"));

    private final Map<String, Mp3Decoder.DecodedAudio> audioCache =
            Collections.synchronizedMap(new LinkedHashMap<String, Mp3Decoder.DecodedAudio>(36, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Mp3Decoder.DecodedAudio> eldest) {
                    return size() > 32;
                }
            });

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean released = new AtomicBoolean(false);

    // Playback state guarded by playLock (acquired only for nanoseconds inside 10ms audio loop)
    private final Object playLock = new Object();
    private long generation = 0L;
    private PlaybackJob activeJob = null;
    private boolean paused = false;
    private boolean pendingRewindOnPause = false;
    private int fadeInRemaining = 0;
    private volatile String currentSpokenText = "";
    private volatile boolean externalPausedFlag = false;
    private volatile boolean wakeWordStandby = true;
    private volatile long suppressSpeechUntilMs = 0L;

    private SileroVadWrapper sileroVad;
    private VoskCommandRecognizer voskRecognizer;
    private volatile String pendingVoskCommand = null;
    private volatile String pendingVoskRaw = "";

    public FullDuplexAec3Engine(Context context, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
    }

    public boolean isRunning() {
        return running.get();
    }

    public boolean isPlaying() {
        synchronized (playLock) {
            return activeJob != null && !paused;
        }
    }

    public boolean isPaused() {
        synchronized (playLock) {
            return activeJob != null && paused;
        }
    }

    public String getCurrentSpokenText() {
        return currentSpokenText;
    }

    public void setExternalPausedState(boolean isPausedState) {
        this.externalPausedFlag = isPausedState;
    }

    public void setWakeWordStandby(boolean standby) {
        this.wakeWordStandby = standby;
    }

    public void start() {
        if (released.get()) return;
        if (!running.compareAndSet(false, true)) return;
        audioThread.execute(this::runDuplexLoop);
    }

    public void stop() {
        running.set(false);
        cancelPlayback();
    }

    public void release() {
        released.set(true);
        running.set(false);
        cancelPlayback();
        audioThread.execute(() -> {
            if (sileroVad != null) {
                try { sileroVad.close(); } catch (Exception ignored) {}
                sileroVad = null;
            }
            if (voskRecognizer != null) {
                try { voskRecognizer.close(); } catch (Exception ignored) {}
                voskRecognizer = null;
            }
        });
        audioThread.shutdown();
        fetchExecutor.shutdownNow();
        prefetchExecutor.shutdownNow();
        eventExecutor.shutdownNow();
    }

    public void prefetchPhrase(String phrase, AudioFetcher fetcher) {
        if (phrase == null || phrase.trim().isEmpty() || audioCache.containsKey(phrase) || fetcher == null) return;
        prefetchExecutor.execute(() -> {
            if (released.get() || audioCache.containsKey(phrase)) return;
            try {
                byte[] mp3 = fetcher.fetchMp3(phrase);
                Mp3Decoder.DecodedAudio decoded = Mp3Decoder.decode(mp3);
                if (decoded != null && decoded.pcm.length > 0) {
                    audioCache.put(phrase, decoded);
                }
            } catch (Exception ignored) {}
        });
    }

    public void speakSentences(List<String> sentences, AudioFetcher fetcher) {
        if (sentences == null || sentences.isEmpty()) return;
        final List<String> clean = new ArrayList<>();
        for (String s : sentences) {
            if (s != null && !s.trim().isEmpty()) clean.add(s.trim());
        }
        if (clean.isEmpty()) return;

        final long token;
        synchronized (playLock) {
            if (activeJob != null) {
                activeJob.cancelFutures();
            }
            generation++;
            token = generation;
            List<Future<Mp3Decoder.DecodedAudio>> futures = new ArrayList<>(clean.size());
            for (String sentence : clean) {
                futures.add(fetchExecutor.submit(() -> loadSentenceAudio(sentence, fetcher, token)));
            }
            activeJob = new PlaybackJob(token, clean, futures);
            paused = false;
            pendingRewindOnPause = false;
            fadeInRemaining = FADE_SAMPLES_16K;
            currentSpokenText = clean.get(0);
        }
    }

    public boolean pausePlayback() {
        return pauseInternal(false);
    }

    private boolean pauseInternal(boolean triggeredByBargeIn) {
        boolean changed;
        boolean hadJob;
        synchronized (playLock) {
            hadJob = (activeJob != null);
            if (!hadJob) return false;
            changed = !paused;
            paused = true;
            if (changed) {
                pendingRewindOnPause = true;
            }
        }
        if (changed) {
            final boolean barge = triggeredByBargeIn;
            eventExecutor.execute(() -> listener.onPlaybackPaused(barge));
        }
        return true;
    }

    public boolean resumePlayback() {
        boolean resumed;
        synchronized (playLock) {
            if (activeJob == null || !paused) return false;
            paused = false;
            fadeInRemaining = FADE_SAMPLES_16K;
            resumed = true;
        }
        if (resumed) {
            eventExecutor.execute(listener::onPlaybackResumed);
        }
        return true;
    }

    public void cancelPlayback() {
        synchronized (playLock) {
            if (activeJob != null) {
                activeJob.cancelFutures();
                activeJob = null;
            }
            generation++;
            paused = false;
            pendingRewindOnPause = false;
            currentSpokenText = "";
        }
    }

    private void ensureVoiceEnginesLoaded() {
        if (released.get()) return;
        if (sileroVad == null) {
            sileroVad = new SileroVadWrapper(appContext);
        }
        if (voskRecognizer == null) {
            voskRecognizer = new VoskCommandRecognizer(appContext, (command, rawText) -> {
                pendingVoskRaw = rawText == null ? "" : rawText;
                pendingVoskCommand = command;
            });
        }
    }

    private Mp3Decoder.DecodedAudio loadSentenceAudio(String sentence, AudioFetcher fetcher, long token) {
        if (!isTokenCurrent(token)) return null;
        Mp3Decoder.DecodedAudio cached = audioCache.get(sentence);
        if (cached != null) return cached;
        if (fetcher == null) return null;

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
                Log.w(TAG, "Emel fetch attempt " + (attempt + 1) + " failed: " + e.getMessage());
                if (attempt == 0) {
                    try {
                        Thread.sleep(220);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                }
            }
        }
        return null;
    }

    private boolean isTokenCurrent(long token) {
        synchronized (playLock) {
            return token == generation;
        }
    }

    // =========================================================================
    // Synchronized 10ms Lock-Step Render + Google WebRTC AEC3 + Capture Loop
    // =========================================================================

    private void runDuplexLoop() {
        ensureVoiceEnginesLoaded();

        while (running.get() && !released.get()) {
            AudioRecord mic = null;
            AudioTrack speaker = null;

            Aec3Config aecConfig = null;
            Aec3Environment aecEnv = null;
            Aec3Factory aecFactory = null;
            Aec3EchoControl aecControl = null;
            Aec3AudioBuffer aecRenderBuf = null;
            Aec3AudioBuffer aecCaptureBuf = null;
            boolean aec3Ready = false;
            String aecNote = "OK";

            try {
                // 1. Initialize Google WebRTC C++ AEC3 (16 kHz, mono, 10ms = 160 samples)
                // Default delay = 65 blocks (260ms) matching real Android USAGE_MEDIA speakerphone latency;
                // let AEC3's internal matched-filter delay estimator track freely without forcing resets.
                try {
                    aecConfig = Aec3_jvmKt.createAec3Config();
                    aecConfig.setDelayDefaultDelay(65);
                    aecConfig.setFilterInitialStateSeconds(0.5f);
                    aecConfig.setFilterConservativeInitialPhase(false);
                    aecEnv = Aec3_jvmKt.createAec3Environment();
                    aecFactory = Aec3_jvmKt.createAec3FactoryWithConfig(aecConfig);
                    aecControl = Aec3_jvmKt.createAec3EchoControl(aecFactory, aecEnv, CAPTURE_RATE, 1, 1);
                    aecRenderBuf = Aec3_jvmKt.createAec3AudioBuffer(CAPTURE_RATE, 1);
                    aecCaptureBuf = Aec3_jvmKt.createAec3AudioBuffer(CAPTURE_RATE, 1);
                    aec3Ready = true;
                    Log.i(TAG, "Google WebRTC C++ AEC3 initialized cleanly @ 16 kHz mono (defaultDelay=260ms)");
                } catch (Throwable t) {
                    aec3Ready = false;
                    aecNote = t.getClass().getSimpleName() + ": " + t.getMessage();
                    Log.e(TAG, "WebRTC AEC3 init failed: " + aecNote, t);
                }

                // 2. Initialize AudioRecord (VOICE_RECOGNITION = clean linear gain, zero Xiaomi VoIP muting)
                int minRecBuf = AudioRecord.getMinBufferSize(
                        CAPTURE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                int recBufBytes = Math.max(minRecBuf * 2, FRAME_16K * 2 * 12);
                mic = new AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        CAPTURE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        recBufBytes
                );
                if (mic.getState() != AudioRecord.STATE_INITIALIZED) {
                    throw new IllegalStateException("Mikrofon başlatılamadı");
                }

                // 3. Initialize ONE unbroken continuous low-latency 48 kHz USAGE_MEDIA AudioTrack (200ms ring)
                int minTrackBuf = AudioTrack.getMinBufferSize(
                        PLAYBACK_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
                int trackBufBytes = Math.max(minTrackBuf, FRAME_48K * 2 * 20); // ~200ms ring
                AudioTrack.Builder tb = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setSampleRate(PLAYBACK_RATE)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .build())
                        .setBufferSizeInBytes(trackBufBytes)
                        .setTransferMode(AudioTrack.MODE_STREAM);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    tb.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
                }
                speaker = tb.build();
                if (speaker.getState() != AudioTrack.STATE_INITIALIZED) {
                    throw new IllegalStateException("Hoparlör başlatılamadı");
                }

                if (sileroVad != null) {
                    sileroVad.resetState();
                }
                if (voskRecognizer != null) {
                    voskRecognizer.requestReset();
                }
                pendingVoskCommand = null;

                // Start microphone FIRST and discard 3 warm-up frames (~30ms) so ADC DMA is streaming steadily,
                // THEN pre-fill 80ms silence and start speaker — prevents cold-start AudioTrack underrun stutters!
                mic.startRecording();
                if (mic.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    throw new IllegalStateException("Mikrofon kaydı başlatılamadı");
                }
                short[] warmupMic = new short[FRAME_16K];
                for (int wIdx = 0; wIdx < 3 && running.get(); wIdx++) {
                    mic.read(warmupMic, 0, FRAME_16K);
                }
                short[] silencePrefill = new short[FRAME_48K * PREFILL_FRAMES];
                long totalWritten48k = Math.max(0, speaker.write(silencePrefill, 0, silencePrefill.length));
                speaker.play();

                final boolean fAecReady = aec3Ready;
                final boolean fVoskVadReady = (sileroVad != null && sileroVad.isReady())
                        || (voskRecognizer != null && voskRecognizer.isReady());
                final String fNote = aecNote;
                eventExecutor.execute(() -> listener.onEngineStarted(fAecReady, fVoskVadReady, fNote));

                // Reusable real-time buffers (zero per-frame heap churn!)
                short[] micRaw16k = new short[FRAME_16K];
                short[] render16k = new short[FRAME_16K];
                short[] play48k = new short[FRAME_48K];
                float[] renderFloat = new float[FRAME_16K];
                float[] capFloat = new float[FRAME_16K];
                float[] rawNorm = new float[FRAME_16K];
                float[] cleanNorm = new float[FRAME_16K];

                // 320ms rolling pre-roll ring buffer
                float[] preRoll = new float[FRAME_16K * PRE_ROLL_FRAMES];
                int preRollWrite = 0;

                // Vosk playback voice-gate + 140ms pre-roll + adaptive AGC buffers (zero per-frame allocations)
                float[] voskPreBuf = new float[FRAME_16K * 14];
                float[] voskBoostBuf = new float[FRAME_16K];
                float[] voskZeroFrame = new float[FRAME_16K];
                boolean voskGateOpen = false;
                int voskGateHoldFrames = 0;
                int voskSilenceResetFrames = 0;
                float voskAgcGain = 4.5f;

                // Utterance buffer (up to 4.5s for full Turkish questions with snappy turn-taking)
                float[] uttBuf = new float[CAPTURE_RATE * 4 + CAPTURE_RATE / 2];
                int uttLen = 0;
                boolean inUtterance = false;
                boolean uttFromBargeIn = false;
                float uttPeakRms = 0f;
                int speechStartFrames = 0;
                int trailingSilenceFrames = 0;

                BargeInDetector bargeIn = new BargeInDetector();
                float idleNoiseFloor = 0.004f;
                float recentCleanPeakRms = 0f;
                float dcPrevX = 0f;
                float dcPrevY = 0f;
                short prevRenderSample = 0;

                boolean prevAudioPlaying = false;
                boolean prevAecLocked = false;
                long lastAudioActiveMs = 0L;
                long pausedAtMs = 0L;
                long lastPlaybackSttMs = 0L;
                long lastVoskFireMs = 0L;
                int playbackClipsSent = 0;
                double aecErleDb = 0.0;
                double aecErlDb = 0.0;
                int aecDelayMs = 0;

                long frameCounter = 0L;
                long lastMeterMs = 0L;
                long lastDiagMs = 0L;
                int filled = 0;

                while (running.get() && !released.get()) {
                    int n = mic.read(micRaw16k, filled, FRAME_16K - filled);
                    if (n < 0) {
                        throw new IllegalStateException("Mikrofon okuma hatası: " + n);
                    }
                    if (n == 0) continue;
                    filled += n;
                    if (filled < FRAME_16K) continue;
                    filled = 0;

                    frameCounter++;
                    long now = SystemClock.elapsedRealtime();

                    // ---- A. Pull next 10ms (160 samples @ 16 kHz) of Emel render audio ----
                    long head48k = speaker.getPlaybackHeadPosition() & 0xFFFFFFFFL;
                    long queued48k = Math.max(0L, totalWritten48k - head48k);
                    int queued16k = (int) (queued48k / 3L);

                    synchronized (playLock) {
                        if (pendingRewindOnPause) {
                            pendingRewindOnPause = false;
                            if (activeJob != null && activeJob.currentPcm != null) {
                                int rewindSamples = queued16k + 1600; // unplayed track buffer + 100ms word onset
                                activeJob.samplePos16k = Math.max(0, activeJob.samplePos16k - rewindSamples);
                            }
                        }
                    }

                    boolean audioPlayingNow = pullRenderFrame16k(render16k);
                    if (audioPlayingNow) {
                        lastAudioActiveMs = now;
                    }

                    // Smooth 4ms click-free fade-out when transitioning from audio to silence without flushing AudioTrack
                    if (!audioPlayingNow && prevRenderSample != 0) {
                        for (int i = 0; i < 64; i++) {
                            float w = (float) (64 - i) / 64.0f;
                            render16k[i] = (short) Math.round(prevRenderSample * w);
                        }
                    }

                    // Upsample exact 160 @ 16 kHz -> exact 480 @ 48 kHz (zero phase jumps -> rock-solid AEC3 lock!)
                    prevRenderSample = upsample3x(render16k, play48k, prevRenderSample);

                    int w = speaker.write(play48k, 0, FRAME_48K, AudioTrack.WRITE_NON_BLOCKING);
                    if (w > 0) {
                        totalWritten48k += w;
                    }

                    // ---- B. Run Google WebRTC C++ AEC3 (160 samples @ 16 kHz, PCM16 float scale) ----
                    double sumSqRender = 0.0;
                    double sumSqRaw = 0.0;
                    for (int i = 0; i < FRAME_16K; i++) {
                        float r = render16k[i];
                        float c = micRaw16k[i];
                        renderFloat[i] = r;
                        capFloat[i] = c;
                        // 1-pole DC blocker (~12 Hz) keeps raw mic zero-mean with zero distortion to human voice
                        float rn = c / 32768f;
                        float hp = rn - dcPrevX + 0.995f * dcPrevY;
                        dcPrevX = rn;
                        dcPrevY = hp;
                        if (hp > 1f) hp = 1f;
                        else if (hp < -1f) hp = -1f;
                        rawNorm[i] = hp;
                        sumSqRender += (r / 32768.0) * (r / 32768.0);
                        sumSqRaw += hp * hp;
                    }
                    float renderRms = (float) Math.sqrt(sumSqRender / FRAME_16K);
                    float rawRms = (float) Math.sqrt(sumSqRaw / FRAME_16K);

                    if (aec3Ready && aecControl != null) {
                        aecRenderBuf.writeChannel(0, renderFloat);
                        aecControl.analyzeRender(aecRenderBuf);

                        aecCaptureBuf.writeChannel(0, capFloat);
                        aecControl.analyzeCapture(aecCaptureBuf);
                        aecControl.processCapture(aecCaptureBuf, false);

                        float[] processed = aecCaptureBuf.readChannel(0);
                        for (int i = 0; i < FRAME_16K; i++) {
                            float v = processed[i] / 32768f;
                            if (v > 1f) v = 1f;
                            else if (v < -1f) v = -1f;
                            cleanNorm[i] = v;
                        }

                        if (frameCounter % 25 == 0) {
                            Aec3Metrics m = aecControl.getMetrics();
                            aecErlDb = m.getEchoReturnLoss();
                            aecErleDb = m.getEchoReturnLossEnhancement();
                            aecDelayMs = m.getDelayMs();
                        }
                    } else {
                        System.arraycopy(rawNorm, 0, cleanNorm, 0, FRAME_16K);
                    }

                    // Use post-AEC3 audio during active playback + dynamic acoustic echo tail (covers real Dly:316ms!);
                    // when Yakut is completely silent, use PURE untouched raw mic PCM so Whisper never suffers AEC distortion!
                    long echoTailMs = Math.max(500L, aecDelayMs + 180L);
                    boolean useAecSignal = audioPlayingNow || (now - lastAudioActiveMs) < echoTailMs;
                    float[] activeSig = useAecSignal ? cleanNorm : rawNorm;

                    double sumSqClean = 0.0;
                    int zeroCrossings = 0;
                    float prevClean = activeSig[0];
                    for (int i = 0; i < FRAME_16K; i++) {
                        float s = activeSig[i];
                        sumSqClean += s * s;
                        if (i > 0 && ((prevClean >= 0f && s < 0f) || (prevClean < 0f && s >= 0f))) {
                            zeroCrossings++;
                        }
                        prevClean = s;
                        preRoll[preRollWrite] = s;
                        preRollWrite = (preRollWrite + 1) % preRoll.length;
                    }
                    float cleanRms = (float) Math.sqrt(sumSqClean / FRAME_16K);
                    float cleanZcr = (float) zeroCrossings / (float) FRAME_16K;

                    boolean aecLockedNow = bargeIn.isAecSessionLocked();
                    if (aecLockedNow && !prevAecLocked) {
                        prevAecLocked = true;
                        recentCleanPeakRms = 0f;
                    }

                    if (now - lastMeterMs >= 90L) {
                        lastMeterMs = now;
                        final float lvl = Math.min(1.0f, cleanRms * 14.0f);
                        eventExecutor.execute(() -> listener.onMicLevel(lvl));
                    }

                    // Track playback start/stop transitions
                    boolean pausedNow = isPaused() || externalPausedFlag;
                    if (audioPlayingNow != prevAudioPlaying) {
                        prevAudioPlaying = audioPlayingNow;
                        pendingVoskCommand = null;
                        voskGateOpen = false;
                        voskGateHoldFrames = 0;
                        voskSilenceResetFrames = 0;
                        voskAgcGain = 4.5f;
                        if (sileroVad != null) sileroVad.resetState();
                        if (voskRecognizer != null) voskRecognizer.requestReset();
                        if (audioPlayingNow) {
                            recentCleanPeakRms = 0f;
                            bargeIn.onPlaybackStarted(now);
                            if (inUtterance) {
                                inUtterance = false;
                                uttFromBargeIn = false;
                                eventExecutor.execute(() -> listener.onSpeechActivity(false));
                            }
                            uttLen = 0;
                            uttPeakRms = 0f;
                            speechStartFrames = 0;
                            trailingSilenceFrames = 0;
                        } else {
                            pausedAtMs = now;
                            recentCleanPeakRms = 0f;
                            bargeIn.onPlaybackStopped();
                            if (!uttFromBargeIn) {
                                suppressSpeechUntilMs = Math.max(suppressSpeechUntilMs, now + echoTailMs);
                            }
                        }
                    }

                    // ---- C1. Ready-Made Vosk Turkish Streaming Commands ("dur" / "sus" / "devam et" / "konuş") ----
                    String voskCmd = pendingVoskCommand;
                    if (voskCmd != null) {
                        pendingVoskCommand = null;
                        final String heardRaw = pendingVoskRaw;
                        if ("dur".equals(voskCmd) && audioPlayingNow && (now - lastVoskFireMs) >= 600L) {
                            lastVoskFireMs = now;
                            pauseInternal(false);
                            pausedAtMs = now;
                            voskGateOpen = false;
                            voskGateHoldFrames = 0;
                            voskSilenceResetFrames = 0;
                            inUtterance = false;
                            uttFromBargeIn = false;
                            uttLen = 0;
                            uttPeakRms = 0f;
                            speechStartFrames = 0;
                            trailingSilenceFrames = 0;
                            suppressSpeechUntilMs = Math.max(suppressSpeechUntilMs, now + 500L);
                            if (voskRecognizer != null) voskRecognizer.requestReset();
                            if (sileroVad != null) sileroVad.resetState();
                            Log.i(TAG, "Vosk instant STOP executed (raw='" + heardRaw + "')");
                            eventExecutor.execute(() -> listener.onKeywordSpotted("dur"));
                            continue;
                        } else if ("devam et".equals(voskCmd) && pausedNow && !audioPlayingNow
                                && (now - pausedAtMs) >= 550L && (now - lastVoskFireMs) >= 600L) {
                            lastVoskFireMs = now;
                            voskGateOpen = false;
                            voskGateHoldFrames = 0;
                            voskSilenceResetFrames = 0;
                            inUtterance = false;
                            uttFromBargeIn = false;
                            uttLen = 0;
                            uttPeakRms = 0f;
                            speechStartFrames = 0;
                            trailingSilenceFrames = 0;
                            suppressSpeechUntilMs = Math.max(suppressSpeechUntilMs, now + 400L);
                            if (voskRecognizer != null) voskRecognizer.requestReset();
                            if (sileroVad != null) sileroVad.resetState();
                            Log.i(TAG, "Vosk instant RESUME executed (raw='" + heardRaw + "')");
                            eventExecutor.execute(() -> listener.onKeywordSpotted("devam et"));
                            continue;
                        }
                    }

                    // Stream clean audio to Vosk off-thread:
                    // - During playback (after AEC3 lock + grace): AEC3 voice-gated 140ms pre-roll + adaptive tanh AGC
                    //   so quiet post-AEC3 double-talk ("dur"/"sus") reaches Vosk at studio level on 1st try,
                    //   while pure Emel residual echo stays gated to zeros (zero accumulated garbage, auto-reset!).
                    // - While paused (after 550ms echo tail): untouched raw mic with gentle 1.6x boost for "devam et"/"konuş".
                    if (voskRecognizer != null && voskRecognizer.isReady()) {
                        if (audioPlayingNow && aecLockedNow && bargeIn.isPastGrace(now, aecErleDb)) {
                            float gateOpenThresh = Math.max(0.0065f, bargeIn.getCleanEchoFloor() * 2.0f);
                            float gateKeepThresh = Math.max(0.0045f, bargeIn.getCleanEchoFloor() * 1.4f);

                            if (!voskGateOpen) {
                                if (cleanRms >= gateOpenThresh) {
                                    voskGateOpen = true;
                                    voskGateHoldFrames = 32; // 320ms hangover
                                    voskSilenceResetFrames = 0;
                                    float targetGain = 0.25f / Math.max(0.012f, cleanRms);
                                    voskAgcGain = Math.max(3.0f, Math.min(10.0f, targetGain));
                                    // Flush 140ms pre-roll (includes current frame at the end) so /d/ and /s/ never clip
                                    copyFromRing(preRoll, preRollWrite, voskPreBuf.length, voskPreBuf);
                                    for (int i = 0; i < voskPreBuf.length; i++) {
                                        voskPreBuf[i] = (float) Math.tanh(voskPreBuf[i] * voskAgcGain);
                                    }
                                    voskRecognizer.feedSamples(voskPreBuf, voskPreBuf.length, 1.0f, true, false, currentSpokenText);
                                } else if (voskSilenceResetFrames > 0) {
                                    // Feed 280ms of clean zeros so Kaldi finalizes any just-spoken word, then reset cleanly
                                    voskRecognizer.feedSamples(voskZeroFrame, FRAME_16K, 1.0f, true, false, currentSpokenText);
                                    voskSilenceResetFrames++;
                                    if (voskSilenceResetFrames > 28) {
                                        voskSilenceResetFrames = 0;
                                        voskRecognizer.requestReset();
                                    }
                                }
                            } else {
                                if (cleanRms >= gateKeepThresh) {
                                    voskGateHoldFrames = 32;
                                    float targetGain = Math.max(3.0f, Math.min(10.0f, 0.25f / Math.max(0.012f, cleanRms)));
                                    voskAgcGain = voskAgcGain * 0.80f + targetGain * 0.20f;
                                } else {
                                    voskGateHoldFrames--;
                                }
                                for (int i = 0; i < FRAME_16K; i++) {
                                    voskBoostBuf[i] = (float) Math.tanh(activeSig[i] * voskAgcGain);
                                }
                                voskRecognizer.feedSamples(voskBoostBuf, FRAME_16K, 1.0f, true, false, currentSpokenText);
                                if (voskGateHoldFrames <= 0) {
                                    voskGateOpen = false;
                                    voskSilenceResetFrames = 1;
                                }
                            }
                        } else if (pausedNow && !audioPlayingNow && (now - pausedAtMs) >= 550L) {
                            voskRecognizer.feedSamples(activeSig, FRAME_16K, 1.6f, false, true, "");
                        }
                    }

                    // Stream pure raw mic audio to ready-made ONNX Silero VAD when Yakut is silent / paused
                    boolean sileroReady = sileroVad != null && sileroVad.isReady();
                    if (!audioPlayingNow && now >= suppressSpeechUntilMs && sileroReady) {
                        sileroVad.feedSamples(activeSig, FRAME_16K);
                    }

                    // ---- Live WebRTC AEC3 + Silero VAD + Vosk TR Telemetry ----
                    if (now - lastDiagMs >= 260L) {
                        lastDiagMs = now;
                        String vadSt = (sileroVad != null) ? sileroVad.getStatus() : "OFF";
                        String voskSt = (voskRecognizer != null) ? voskRecognizer.getStatus() : "OFF";
                        String gateTag = voskGateOpen ? "*" : "";
                        final String diag = aec3Ready
                                ? String.format(Locale.US,
                                "AEC3:ON ERLE:%.0fdB Dly:%dms | Ham:%.3f Tmz:%.3f | VAD:%s Vosk:%s%s",
                                aecErleDb, aecDelayMs, rawRms, cleanRms, vadSt, voskSt, gateTag)
                                : String.format(Locale.US,
                                "AEC3:OFF (%s) | Mic:%.3f | VAD:%s Vosk:%s%s", aecNote, cleanRms, vadSt, voskSt, gateTag);
                        eventExecutor.execute(() -> listener.onDiagnostics(diag));
                    }

                    // ---- C2. During PLAYBACK: Zero-Ducking Background Post-AEC3 Capture -> Whisper ----
                    // Keeps Emel at crisp 100% volume (no ducking!). Vosk handles instant "dur"/"sus" above,
                    // while Whisper handles full conversational barge-in questions ("Yakut, <yeni soru>").
                    if (audioPlayingNow) {
                        if (!inUtterance) {
                            if (bargeIn.processFrame(cleanRms, rawRms, renderRms, cleanZcr, aecErleDb, aec3Ready, now)) {
                                int preSamples = FRAME_16K * BARGE_PREROLL_FRAMES;
                                copyFromRing(preRoll, preRollWrite, preSamples, uttBuf);
                                uttLen = preSamples;
                                uttPeakRms = cleanRms;
                                inUtterance = true;
                                uttFromBargeIn = true;
                                speechStartFrames = 0;
                                trailingSilenceFrames = 0;
                            }
                        } else {
                            int maxPlaybackSamples = CAPTURE_RATE * 3 + CAPTURE_RATE / 2; // 3.5s
                            int copy = Math.min(FRAME_16K, Math.min(uttBuf.length, maxPlaybackSamples) - uttLen);
                            if (copy > 0) {
                                System.arraycopy(activeSig, 0, uttBuf, uttLen, copy);
                                uttLen += copy;
                            }
                            if (cleanRms > uttPeakRms) uttPeakRms = cleanRms;

                            // Peak-relative keep threshold so short clips end promptly in 180ms
                            float pbPeakKeep = Math.min(0.016f, uttPeakRms * 0.20f);
                            float pbKeepThresh = Math.max(Math.max(0.0065f, bargeIn.getCleanEchoFloor() * 2.2f), pbPeakKeep);
                            if (cleanRms >= pbKeepThresh) {
                                trailingSilenceFrames = 0;
                            } else {
                                trailingSilenceFrames++;
                            }

                            if (trailingSilenceFrames >= 18 || uttLen >= maxPlaybackSamples) {
                                inUtterance = false;
                                uttFromBargeIn = false;
                                int trimTail = Math.max(0, (trailingSilenceFrames - 8) * FRAME_16K);
                                int finalLen = Math.max(0, uttLen - trimTail);
                                float peak = uttPeakRms;
                                uttLen = 0;
                                uttPeakRms = 0f;
                                trailingSilenceFrames = 0;

                                if (finalLen >= 2560 && peak >= 0.0085f && (now - lastPlaybackSttMs) >= 650L) {
                                    lastPlaybackSttMs = now;
                                    playbackClipsSent++;
                                    final float[] clip = Arrays.copyOf(uttBuf, finalLen);
                                    eventExecutor.execute(() -> listener.onSpeechSegment(clip, true));
                                }
                            }
                        }
                        continue;
                    }

                    if (!inUtterance && now < suppressSpeechUntilMs) {
                        continue;
                    }

                    // ---- C3. Silent / Paused Neural Silero VAD Speech Segmenter -> Whisper ----
                    boolean strictStandby = !pausedNow && wakeWordStandby;
                    if (sileroReady) {
                        boolean vadSpeech = sileroVad.isSpeechActive();
                        float vadMinRms = strictStandby ? 0.008f : 0.005f;
                        if (!inUtterance) {
                            if (vadSpeech && cleanRms >= vadMinRms) {
                                inUtterance = true;
                                uttFromBargeIn = false;
                                speechStartFrames = 0;
                                trailingSilenceFrames = 0;
                                uttPeakRms = cleanRms;
                                int preSamples = FRAME_16K * 28; // 280ms pre-roll so first syllable never clips
                                copyFromRing(preRoll, preRollWrite, preSamples, uttBuf);
                                uttLen = preSamples;
                                if (!strictStandby) {
                                    eventExecutor.execute(() -> listener.onSpeechActivity(true));
                                }
                            }
                        } else {
                            int copy = Math.min(FRAME_16K, uttBuf.length - uttLen);
                            if (copy > 0) {
                                System.arraycopy(activeSig, 0, uttBuf, uttLen, copy);
                                uttLen += copy;
                            }
                            if (cleanRms > uttPeakRms) uttPeakRms = cleanRms;

                            if (vadSpeech) {
                                trailingSilenceFrames = 0;
                            } else {
                                trailingSilenceFrames++;
                            }

                            // Silero VAD already enforces 320ms silence hangover before flipping vadSpeech=false
                            if ((!vadSpeech && trailingSilenceFrames >= 6) || uttLen >= uttBuf.length) {
                                boolean wasBarge = uttFromBargeIn;
                                inUtterance = false;
                                uttFromBargeIn = false;
                                eventExecutor.execute(() -> listener.onSpeechActivity(false));

                                int trimTail = Math.max(0, Math.min(uttLen - 3520, 12 * FRAME_16K));
                                int finalLen = Math.max(0, uttLen - trimTail);
                                float peak = uttPeakRms;
                                uttLen = 0;
                                uttPeakRms = 0f;
                                trailingSilenceFrames = 0;

                                float minPeak = strictStandby ? 0.010f : 0.007f;
                                if (finalLen >= 3520 && peak >= minPeak) {
                                    final float[] clip = Arrays.copyOf(uttBuf, finalLen);
                                    eventExecutor.execute(() -> listener.onSpeechSegment(clip, wasBarge));
                                }
                            }
                        }
                    } else {
                        // Safe fallback while Silero ONNX initializes during the first ~200ms of startup
                        float startThresh = strictStandby
                                ? Math.max(0.014f, idleNoiseFloor * 2.8f)
                                : Math.max(0.009f, idleNoiseFloor * 2.4f);
                        float peakKeep = Math.min(0.018f, uttPeakRms * 0.12f);
                        float keepThresh = Math.max(Math.max(0.009f, idleNoiseFloor * 2.1f), peakKeep);

                        if (!inUtterance) {
                            if (cleanRms >= startThresh && cleanZcr <= 0.60f) {
                                speechStartFrames++;
                                if (speechStartFrames >= 5) {
                                    inUtterance = true;
                                    uttFromBargeIn = false;
                                    speechStartFrames = 0;
                                    trailingSilenceFrames = 0;
                                    uttPeakRms = cleanRms;
                                    int preSamples = FRAME_16K * 28;
                                    copyFromRing(preRoll, preRollWrite, preSamples, uttBuf);
                                    uttLen = preSamples;
                                    if (!strictStandby) {
                                        eventExecutor.execute(() -> listener.onSpeechActivity(true));
                                    }
                                }
                            } else {
                                speechStartFrames = 0;
                                idleNoiseFloor = idleNoiseFloor * 0.96f + cleanRms * 0.04f;
                                if (idleNoiseFloor < 0.0015f) idleNoiseFloor = 0.0015f;
                                if (idleNoiseFloor > 0.025f) idleNoiseFloor = 0.025f;
                            }
                        } else {
                            int copy = Math.min(FRAME_16K, uttBuf.length - uttLen);
                            if (copy > 0) {
                                System.arraycopy(activeSig, 0, uttBuf, uttLen, copy);
                                uttLen += copy;
                            }
                            if (cleanRms > uttPeakRms) uttPeakRms = cleanRms;

                            if (cleanRms >= keepThresh) {
                                trailingSilenceFrames = 0;
                            } else {
                                trailingSilenceFrames++;
                            }

                            int endSilenceFrames = uttFromBargeIn ? 26 : 32;
                            if (trailingSilenceFrames >= endSilenceFrames || uttLen >= uttBuf.length) {
                                boolean wasBarge = uttFromBargeIn;
                                inUtterance = false;
                                uttFromBargeIn = false;
                                eventExecutor.execute(() -> listener.onSpeechActivity(false));

                                int trimTail = Math.max(0, (trailingSilenceFrames - 10) * FRAME_16K);
                                int finalLen = Math.max(0, uttLen - trimTail);
                                float peak = uttPeakRms;
                                uttLen = 0;
                                uttPeakRms = 0f;
                                trailingSilenceFrames = 0;

                                float minPeak = strictStandby ? 0.014f : 0.010f;
                                if (finalLen >= 3520 && peak >= minPeak) {
                                    final float[] clip = Arrays.copyOf(uttBuf, finalLen);
                                    eventExecutor.execute(() -> listener.onSpeechSegment(clip, wasBarge));
                                }
                            }
                        }
                    }
                }
            } catch (Throwable e) {
                if (running.get() && !released.get()) {
                    Log.w(TAG, "Duplex audio loop interrupted, recovering...", e);
                    eventExecutor.execute(() -> listener.onError("Ses motoru yenileniyor..."));
                    try {
                        Thread.sleep(450);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            } finally {
                if (mic != null) {
                    try { mic.stop(); } catch (Exception ignored) {}
                    try { mic.release(); } catch (Exception ignored) {}
                }
                if (speaker != null) {
                    try { speaker.pause(); } catch (Exception ignored) {}
                    try { speaker.flush(); } catch (Exception ignored) {}
                    try { speaker.stop(); } catch (Exception ignored) {}
                    try { speaker.release(); } catch (Exception ignored) {}
                }
                closeQuietly(aecRenderBuf);
                closeQuietly(aecCaptureBuf);
                closeQuietly(aecControl);
                closeQuietly(aecFactory);
                closeQuietly(aecEnv);
                closeQuietly(aecConfig);
            }
        }
    }

    /**
     * Pulls the next 10ms (160 samples @ 16 kHz) of active Emel speech (or zeros when idle/paused).
     * Runs strictly non-blocking inside the 10ms URGENT_AUDIO loop.
     *
     * @return true if active Emel speech audio is currently playing out of the speaker
     */
    private boolean pullRenderFrame16k(short[] out16k) {
        Arrays.fill(out16k, (short) 0);
        String startedSentence = null;
        boolean finishedNaturally = false;
        boolean activelySpeaking = false;

        synchronized (playLock) {
            PlaybackJob job = activeJob;
            if (job == null || paused) {
                return false;
            }

            if (job.tailTicksRemaining > 0) {
                job.tailTicksRemaining--;
                if (job.tailTicksRemaining == 0) {
                    activeJob = null;
                    finishedNaturally = true;
                } else {
                    activelySpeaking = true;
                }
            } else if (job.gapTicksRemaining > 0) {
                job.gapTicksRemaining--;
                activelySpeaking = true;
            } else {
                // Ensure current sentence PCM is ready (non-blocking check!)
                while (job.currentPcm == null) {
                    if (job.sentenceIdx >= job.sentences.size()) {
                        if (job.startedAny) {
                            job.tailTicksRemaining = TAIL_FLUSH_TICKS;
                            activelySpeaking = true;
                        } else {
                            activeJob = null;
                            finishedNaturally = true;
                        }
                        break;
                    }
                    Future<Mp3Decoder.DecodedAudio> fut = job.futures.get(job.sentenceIdx);
                    if (!fut.isDone()) {
                        // Still fetching/decoding next sentence asynchronously — output silence this tick
                        activelySpeaking = job.startedAny;
                        break;
                    }
                    Mp3Decoder.DecodedAudio decoded = null;
                    try {
                        decoded = fut.get();
                    } catch (Exception e) {
                        Log.w(TAG, "Sentence future failed", e);
                    }
                    if (decoded == null || decoded.pcm == null || decoded.pcm.length == 0) {
                        job.sentenceIdx++;
                        continue;
                    }
                    job.currentPcm = decoded.pcm;
                    job.samplePos16k = 0;
                    job.startedAny = true;
                    fadeInRemaining = FADE_SAMPLES_16K;
                    startedSentence = job.sentences.get(job.sentenceIdx);
                    currentSpokenText = startedSentence;
                }

                if (job.currentPcm != null) {
                    short[] pcm = job.currentPcm;
                    int avail = Math.min(FRAME_16K, pcm.length - job.samplePos16k);
                    for (int i = 0; i < avail; i++) {
                        short s = pcm[job.samplePos16k + i];
                        if (fadeInRemaining > 0) {
                            float w = (float) (FADE_SAMPLES_16K - fadeInRemaining) / (float) FADE_SAMPLES_16K;
                            s = (short) Math.round(s * w);
                            fadeInRemaining--;
                        }
                        out16k[i] = s;
                    }
                    job.samplePos16k += avail;
                    activelySpeaking = true;

                    if (job.samplePos16k >= pcm.length) {
                        job.currentPcm = null;
                        job.samplePos16k = 0;
                        job.sentenceIdx++;
                        if (job.sentenceIdx < job.sentences.size()) {
                            job.gapTicksRemaining = SENTENCE_GAP_TICKS;
                        } else {
                            job.tailTicksRemaining = TAIL_FLUSH_TICKS;
                        }
                    }
                }
            }
        }

        if (startedSentence != null) {
            final String s = startedSentence;
            eventExecutor.execute(() -> listener.onPlaybackStarted(s));
        }
        if (finishedNaturally) {
            eventExecutor.execute(() -> listener.onPlaybackFinished(true));
        }
        return activelySpeaking;
    }

    /**
     * Click-free 3x linear upsampler from 160 samples @ 16 kHz to 480 samples @ 48 kHz.
     */
    private static short upsample3x(short[] src16k, short[] dst48k, short prev) {
        short p = prev;
        for (int i = 0; i < FRAME_16K; i++) {
            short cur = src16k[i];
            int o = i * 3;
            dst48k[o] = (short) ((2 * p + cur) / 3);
            dst48k[o + 1] = (short) ((p + 2 * cur) / 3);
            dst48k[o + 2] = cur;
            p = cur;
        }
        return p;
    }

    private static void copyFromRing(float[] ring, int writePos, int count, float[] dst) {
        int start = (writePos - count + ring.length) % ring.length;
        int first = Math.min(count, ring.length - start);
        System.arraycopy(ring, start, dst, 0, first);
        if (first < count) {
            System.arraycopy(ring, 0, dst, first, count - first);
        }
    }

    private static void closeQuietly(AutoCloseable c) {
        if (c != null) {
            try { c.close(); } catch (Exception ignored) {}
        }
    }
}
