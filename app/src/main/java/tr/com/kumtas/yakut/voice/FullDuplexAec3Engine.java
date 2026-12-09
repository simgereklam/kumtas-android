package tr.com.kumtas.yakut.voice;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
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
import java.util.concurrent.atomic.AtomicInteger;

import com.konovalov.vad.silero.config.Mode;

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
    private static final int PRE_ROLL_FRAMES = 54; // 540 ms rolling clean pre-roll
    private static final int BARGE_PREROLL_FRAMES = 50; // 500 ms pre-roll preserves full onset of "dur"/"sus"/"kurumsal"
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
    private final AtomicInteger loopGeneration = new AtomicInteger(0);

    // Default ON: Android Hardware DSP VoIP Full-Duplex (WhatsApp / ChatGPT Voice / Gemini Live)
    private volatile boolean hardwareDspMode = true;
    private volatile Runnable beforeOpenHook = null;

    // Playback state guarded by playLock (acquired only for nanoseconds inside 10ms audio loop)
    private final Object playLock = new Object();
    private long generation = 0L;
    private PlaybackJob activeJob = null;
    private boolean paused = false;
    private boolean pendingRewindOnPause = false;
    private int fadeInRemaining = 0;
    private volatile String currentSpokenText = "";
    private volatile boolean externalPausedFlag = false;
    private volatile boolean wakeWordStandby = false;
    private volatile long suppressSpeechUntilMs = 0L;

    private SileroVadWrapper sileroVad;
    private SileroVadWrapper playbackSileroVad;

    public FullDuplexAec3Engine(Context context, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
    }

    public boolean isRunning() {
        return running.get();
    }

    public boolean isHardwareDspMode() {
        return hardwareDspMode;
    }

    public void setHardwareDspMode(boolean enabled) {
        this.hardwareDspMode = enabled;
    }

    public void setBeforeOpenHook(Runnable hook) {
        this.beforeOpenHook = hook;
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
        final int myGen = loopGeneration.incrementAndGet();
        audioThread.execute(() -> runDuplexLoop(myGen));
    }

    /**
     * Seamlessly tears down the active audio loop on the single URGENT_AUDIO thread and opens
     * a fresh AudioRecord/AudioTrack pair with the updated audio mode (zero resource collision).
     */
    public void restart() {
        if (released.get()) return;
        cancelPlayback();
        running.set(true);
        final int myGen = loopGeneration.incrementAndGet();
        audioThread.execute(() -> runDuplexLoop(myGen));
    }

    public void stop() {
        loopGeneration.incrementAndGet();
        running.set(false);
        cancelPlayback();
    }

    public void release() {
        loopGeneration.incrementAndGet();
        released.set(true);
        running.set(false);
        cancelPlayback();
        audioThread.execute(() -> {
            if (sileroVad != null) {
                try { sileroVad.close(); } catch (Exception ignored) {}
                sileroVad = null;
            }
            if (playbackSileroVad != null) {
                try { playbackSileroVad.close(); } catch (Exception ignored) {}
                playbackSileroVad = null;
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
            sileroVad = new SileroVadWrapper(appContext, Mode.AGGRESSIVE, 90, 380, "Yakut-SileroVAD");
        }
        if (playbackSileroVad == null) {
            playbackSileroVad = new SileroVadWrapper(appContext, Mode.AGGRESSIVE, 60, 200, "Yakut-PlaybackVAD");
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

    private void runDuplexLoop(int myGen) {
        ensureVoiceEnginesLoaded();

        while (running.get() && !released.get() && loopGeneration.get() == myGen) {
            final boolean useHwDsp = hardwareDspMode;
            AudioRecord mic = null;
            AudioTrack speaker = null;
            AcousticEchoCanceler hwAec = null;
            NoiseSuppressor hwNs = null;
            boolean hwAecActive = false;
            boolean hwNsActive = false;
            boolean trackIs16k = false;

            Aec3Config aecConfig = null;
            Aec3Environment aecEnv = null;
            Aec3Factory aecFactory = null;
            Aec3EchoControl aecControl = null;
            Aec3AudioBuffer aecRenderBuf = null;
            Aec3AudioBuffer aecCaptureBuf = null;
            boolean aec3Ready = false;
            String aecNote = "OK";

            try {
                // 0. Configure AudioManager routing (MODE_IN_COMMUNICATION vs MODE_NORMAL) cleanly before opening HAL streams
                Runnable hook = beforeOpenHook;
                if (hook != null) {
                    hook.run();
                }

                // 1. Initialize AudioRecord:
                //    - HW_DSP_VOIP: AudioSource.VOICE_COMMUNICATION -> activates Qualcomm Hexagon DSP hardware AEC/Fluence
                //    - MEDIA_SW_AEC3: AudioSource.VOICE_RECOGNITION -> raw linear gain for software WebRTC AEC3
                int audioSource = useHwDsp
                        ? MediaRecorder.AudioSource.VOICE_COMMUNICATION
                        : MediaRecorder.AudioSource.VOICE_RECOGNITION;
                int minRecBuf = AudioRecord.getMinBufferSize(
                        CAPTURE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                int recBufBytes = Math.max(minRecBuf * 2, FRAME_16K * 2 * 12);
                mic = new AudioRecord(
                        audioSource,
                        CAPTURE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        recBufBytes
                );
                if (mic.getState() != AudioRecord.STATE_INITIALIZED) {
                    throw new IllegalStateException("Mikrofon başlatılamadı");
                }

                // 2. Attach Android Hardware DSP AcousticEchoCanceler + NoiseSuppressor in HW_DSP_VOIP mode
                //    (Deliberately leaves AGC OFF so residual speaker floor is never amplified between words!)
                if (useHwDsp) {
                    int sessionId = mic.getAudioSessionId();
                    try {
                        if (AcousticEchoCanceler.isAvailable()) {
                            hwAec = AcousticEchoCanceler.create(sessionId);
                            if (hwAec != null) {
                                hwAec.setEnabled(true);
                                hwAecActive = hwAec.getEnabled();
                            }
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "Hardware AcousticEchoCanceler attach warning: " + t.getMessage());
                    }
                    try {
                        if (NoiseSuppressor.isAvailable()) {
                            hwNs = NoiseSuppressor.create(sessionId);
                            if (hwNs != null) {
                                hwNs.setEnabled(true);
                                hwNsActive = hwNs.getEnabled();
                            }
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "Hardware NoiseSuppressor attach warning: " + t.getMessage());
                    }
                    Log.i(TAG, "HW_DSP_VOIP initialized: hwAec=" + hwAecActive + " hwNs=" + hwNsActive);
                }

                // 3. Software Google WebRTC C++ AEC3:
                //    - Always active in MEDIA_SW_AEC3 mode.
                //    - In HW_DSP_VOIP mode, only engaged as automatic safety net if device lacks Hardware AEC,
                //      so software nonlinear suppression never crushes human double-talk on top of Qualcomm DSP!
                final boolean runSwAec3 = !useHwDsp || !hwAecActive;
                if (runSwAec3) {
                    try {
                        aecConfig = Aec3_jvmKt.createAec3Config();
                        aecConfig.setDelayDefaultDelay(useHwDsp ? 20 : 65);
                        aecConfig.setFilterInitialStateSeconds(0.5f);
                        aecConfig.setFilterConservativeInitialPhase(false);
                        aecEnv = Aec3_jvmKt.createAec3Environment();
                        aecFactory = Aec3_jvmKt.createAec3FactoryWithConfig(aecConfig);
                        aecControl = Aec3_jvmKt.createAec3EchoControl(aecFactory, aecEnv, CAPTURE_RATE, 1, 1);
                        aecRenderBuf = Aec3_jvmKt.createAec3AudioBuffer(CAPTURE_RATE, 1);
                        aecCaptureBuf = Aec3_jvmKt.createAec3AudioBuffer(CAPTURE_RATE, 1);
                        aec3Ready = true;
                        Log.i(TAG, "Google WebRTC C++ AEC3 initialized @ 16 kHz mono (hwDsp=" + useHwDsp + ")");
                    } catch (Throwable t) {
                        aec3Ready = false;
                        aecNote = t.getClass().getSimpleName() + ": " + t.getMessage();
                        Log.e(TAG, "WebRTC AEC3 init failed: " + aecNote, t);
                    }
                } else {
                    aecNote = hwNsActive ? "HW-DSP+NS" : "HW-DSP";
                }

                // 4. Initialize ONE unbroken continuous low-latency AudioTrack matched to the active audio path:
                //    - HW_DSP_VOIP: USAGE_VOICE_COMMUNICATION (routes through Qualcomm ADSP echo reference!)
                //    - MEDIA_SW_AEC3: USAGE_MEDIA (full-range loudspeaker)
                int trackUsage = useHwDsp
                        ? AudioAttributes.USAGE_VOICE_COMMUNICATION
                        : AudioAttributes.USAGE_MEDIA;
                speaker = createLowLatencyTrack(trackUsage, PLAYBACK_RATE, FRAME_48K);
                if (speaker == null || speaker.getState() != AudioTrack.STATE_INITIALIZED) {
                    if (speaker != null) {
                        try { speaker.release(); } catch (Exception ignored) {}
                    }
                    trackIs16k = true;
                    speaker = createLowLatencyTrack(trackUsage, CAPTURE_RATE, FRAME_16K);
                }
                if (speaker == null || speaker.getState() != AudioTrack.STATE_INITIALIZED) {
                    throw new IllegalStateException("Hoparlör başlatılamadı");
                }

                if (sileroVad != null) {
                    sileroVad.resetState();
                }
                if (playbackSileroVad != null) {
                    playbackSileroVad.resetState();
                }

                // Start microphone FIRST and discard 3 warm-up frames (~30ms) so ADC DMA is streaming steadily,
                // THEN pre-fill 80ms silence and start speaker — prevents cold-start AudioTrack underrun stutters!
                mic.startRecording();
                if (mic.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    throw new IllegalStateException("Mikrofon kaydı başlatılamadı");
                }
                short[] warmupMic = new short[FRAME_16K];
                for (int wIdx = 0; wIdx < 3 && running.get() && loopGeneration.get() == myGen; wIdx++) {
                    mic.read(warmupMic, 0, FRAME_16K);
                }
                int prefillFrameLen = trackIs16k ? FRAME_16K : FRAME_48K;
                short[] silencePrefill = new short[prefillFrameLen * PREFILL_FRAMES];
                long totalWrittenTrack = Math.max(0, speaker.write(silencePrefill, 0, silencePrefill.length));
                speaker.play();

                final boolean fAecReady = hwAecActive || aec3Ready;
                final boolean fVadReady = sileroVad != null && sileroVad.isReady();
                final String fNote = hwAecActive
                        ? (hwNsActive ? "DSP:HW-AEC+NS" : "DSP:HW-AEC")
                        : (useHwDsp ? "DSP:SW-AEC3" : ("MEDYA:AEC3" + (aec3Ready ? "" : " (" + aecNote + ")")));
                eventExecutor.execute(() -> listener.onEngineStarted(fAecReady, fVadReady, fNote));

                // Reusable real-time buffers (zero per-frame heap churn!)
                short[] micRaw16k = new short[FRAME_16K];
                short[] render16k = new short[FRAME_16K];
                short[] play48k = new short[FRAME_48K];
                float[] renderFloat = new float[FRAME_16K];
                float[] capFloat = new float[FRAME_16K];
                float[] rawNorm = new float[FRAME_16K];
                float[] cleanNorm = new float[FRAME_16K];

                // 540ms rolling pre-roll ring buffer
                float[] preRoll = new float[FRAME_16K * PRE_ROLL_FRAMES];
                int preRollWrite = 0;

                // Silent/paused utterance buffer (up to 6.5s for full natural Turkish questions)
                float[] uttBuf = new float[CAPTURE_RATE * 6 + CAPTURE_RATE / 2];
                int uttLen = 0;
                boolean inUtterance = false;
                float uttPeakRms = 0f;
                int speechStartFrames = 0;
                int trailingSilenceFrames = 0;

                // Stop-only playback clip buffer (1.2s @ 16 kHz for ultra-fast local Seda dur/sus decoding)
                float[] playbackUttBuf = new float[CAPTURE_RATE + CAPTURE_RATE / 5];
                int playbackUttLen = 0;
                boolean inPlaybackSpeech = false;
                float playbackPeakRms = 0f;
                int playbackStartFrames = 0;
                int playbackSilenceFrames = 0;
                int playbackActiveFrames = 0;
                float playbackEchoFloor = 0.003f;
                long playbackSpeechStartMs = 0L;
                long lastPlaybackDispatchMs = 0L;

                // Production 4-gate room-adaptive LiveBargeInDetector (30ms frame accumulator = 3 x 10ms)
                LiveBargeInDetector liveBargeIn = new LiveBargeInDetector();
                int bargeSubCount = 0;
                double bargeSumSqClean = 0.0;
                double bargeSumSqRef = 0.0;
                double bargeSumSqRaw = 0.0;

                float idleNoiseFloor = 0.004f;
                float dcPrevX = 0f;
                float dcPrevY = 0f;
                short prevRenderSample = 0;

                boolean prevAudioPlaying = false;
                boolean wasSuppressed = false;
                long lastAudioActiveMs = 0L;
                double aecErleDb = 0.0;
                int aecDelayMs = 0;

                long frameCounter = 0L;
                long lastMeterMs = 0L;
                long lastDiagMs = 0L;
                int filled = 0;

                while (running.get() && !released.get() && loopGeneration.get() == myGen) {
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
                    long headTrack = speaker.getPlaybackHeadPosition() & 0xFFFFFFFFL;
                    long queuedTrack = Math.max(0L, totalWrittenTrack - headTrack);
                    int queued16k = trackIs16k ? (int) queuedTrack : (int) (queuedTrack / 3L);

                    synchronized (playLock) {
                        if (pendingRewindOnPause) {
                            pendingRewindOnPause = false;
                            if (activeJob != null && activeJob.currentPcm != null) {
                                int rewindSamples = queued16k + 2400; // unplayed track buffer + 150ms word onset
                                activeJob.samplePos16k = Math.max(0, activeJob.samplePos16k - rewindSamples);
                            }
                        }
                    }

                    boolean audioPlayingNow = pullRenderFrame16k(render16k);
                    if (audioPlayingNow) {
                        lastAudioActiveMs = now;
                        // Keep speaker out of nonlinear clipping: 0.85x in HW DSP call path, 0.72x in Media SW AEC3
                        float headroom = useHwDsp ? 0.85f : 0.72f;
                        for (int i = 0; i < FRAME_16K; i++) {
                            render16k[i] = (short) Math.round(render16k[i] * headroom);
                        }
                    }

                    // Smooth 4ms click-free fade-out when transitioning from audio to silence without flushing AudioTrack
                    if (!audioPlayingNow && prevRenderSample != 0) {
                        for (int i = 0; i < 64; i++) {
                            float w = (float) (64 - i) / 64.0f;
                            render16k[i] = (short) Math.round(prevRenderSample * w);
                        }
                    }

                    int w;
                    if (trackIs16k) {
                        prevRenderSample = render16k[FRAME_16K - 1];
                        w = speaker.write(render16k, 0, FRAME_16K, AudioTrack.WRITE_NON_BLOCKING);
                    } else {
                        // Upsample exact 160 @ 16 kHz -> exact 480 @ 48 kHz (zero phase jumps -> rock-solid AEC lock!)
                        prevRenderSample = upsample3x(render16k, play48k, prevRenderSample);
                        w = speaker.write(play48k, 0, FRAME_48K, AudioTrack.WRITE_NON_BLOCKING);
                    }
                    if (w > 0) {
                        totalWrittenTrack += w;
                    }

                    // ---- B. Process Capture: Qualcomm Hardware DSP AEC (HW_DSP_VOIP) OR WebRTC C++ AEC3 ----
                    double sumSqRender = 0.0;
                    double sumSqRaw = 0.0;
                    for (int i = 0; i < FRAME_16K; i++) {
                        float r = render16k[i];
                        float c = micRaw16k[i];
                        renderFloat[i] = r;
                        capFloat[i] = c;
                        // 1-pole DC blocker (~12 Hz) keeps mic zero-mean with zero distortion to human voice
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
                    float rawRms = (float) Math.sqrt(sumSqRaw / FRAME_16K);

                    if (runSwAec3 && aec3Ready && aecControl != null) {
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
                            aecErleDb = m.getEchoReturnLossEnhancement();
                            aecDelayMs = m.getDelayMs();
                        }
                    } else {
                        // In HW_DSP_VOIP mode with hwAecActive=true, rawNorm is ALREADY hardware-echo-cancelled
                        // by Qualcomm Hexagon DSP without software nonlinear attenuation crushing double-talk!
                        System.arraycopy(rawNorm, 0, cleanNorm, 0, FRAME_16K);
                    }

                    // Hardware DSP has ~20-50ms loop latency -> 550ms tail is plenty to wipe room reverb;
                    // Software Media AEC3 has ~316ms loop latency -> keep 1150ms+ tail for zero self-echo.
                    long echoTailMs = (useHwDsp && hwAecActive)
                            ? 550L
                            : Math.max(1150L, aecDelayMs + 700L);
                    boolean useAecSignal = runSwAec3 && (audioPlayingNow || (now - lastAudioActiveMs) < echoTailMs);
                    float[] activeSig = useAecSignal ? cleanNorm : rawNorm;
                    boolean suppressedEchoTail = !audioPlayingNow && now < suppressSpeechUntilMs;
                    if (wasSuppressed && !suppressedEchoTail) {
                        if (sileroVad != null) sileroVad.resetState();
                    }
                    wasSuppressed = suppressedEchoTail;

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
                        // NEVER write Emel's decaying echo tail into preRoll!
                        preRoll[preRollWrite] = suppressedEchoTail ? 0f : s;
                        preRollWrite = (preRollWrite + 1) % preRoll.length;
                    }
                    float cleanRms = (float) Math.sqrt(sumSqClean / FRAME_16K);
                    float cleanZcr = (float) zeroCrossings / (float) FRAME_16K;

                    if (now - lastMeterMs >= 90L) {
                        lastMeterMs = now;
                        final float lvl = Math.min(1.0f, cleanRms * 14.0f);
                        eventExecutor.execute(() -> listener.onMicLevel(lvl));
                    }

                    // Track playback start/stop transitions
                    boolean pausedNow = isPaused() || externalPausedFlag;
                    if (audioPlayingNow != prevAudioPlaying) {
                        prevAudioPlaying = audioPlayingNow;
                        bargeSubCount = 0;
                        bargeSumSqClean = 0.0;
                        bargeSumSqRef = 0.0;
                        bargeSumSqRaw = 0.0;
                        if (audioPlayingNow) {
                            liveBargeIn.newReply();
                            if (sileroVad != null) sileroVad.resetState();
                            if (playbackSileroVad != null) playbackSileroVad.resetState();
                            if (inUtterance) {
                                inUtterance = false;
                                eventExecutor.execute(() -> listener.onSpeechActivity(false));
                            }
                            uttLen = 0;
                            uttPeakRms = 0f;
                            speechStartFrames = 0;
                            trailingSilenceFrames = 0;
                            inPlaybackSpeech = false;
                            playbackUttLen = 0;
                            playbackPeakRms = 0f;
                            playbackStartFrames = 0;
                            playbackSilenceFrames = 0;
                            playbackActiveFrames = 0;
                        } else {
                            inPlaybackSpeech = false;
                            playbackUttLen = 0;
                            playbackPeakRms = 0f;
                            playbackStartFrames = 0;
                            playbackSilenceFrames = 0;
                            playbackActiveFrames = 0;
                            if (sileroVad != null) sileroVad.resetState();
                            if (playbackSileroVad != null) playbackSileroVad.resetState();
                            // Wipe rolling preRoll and suppress C3 through full room echo tail so Emel NEVER hears herself!
                            Arrays.fill(preRoll, 0f);
                            suppressSpeechUntilMs = Math.max(suppressSpeechUntilMs, now + echoTailMs);
                        }
                    }

                    // ---- C1. Telemetry ERLE tracker (30ms frames = 3 x 10ms) ----
                    bargeSumSqClean += sumSqClean;
                    bargeSumSqRef += sumSqRender;
                    bargeSumSqRaw += sumSqRaw;
                    bargeSubCount++;
                    if (bargeSubCount >= 3) {
                        double cleanDb30 = LiveBargeInDetector.rmsToDb(Math.sqrt(bargeSumSqClean / 480.0));
                        double refDb30 = LiveBargeInDetector.rmsToDb(Math.sqrt(bargeSumSqRef / 480.0));
                        double rawDb30 = LiveBargeInDetector.rmsToDb(Math.sqrt(bargeSumSqRaw / 480.0));
                        bargeSubCount = 0;
                        bargeSumSqClean = 0.0;
                        bargeSumSqRef = 0.0;
                        bargeSumSqRaw = 0.0;

                        if (!audioPlayingNow && !inUtterance && now >= suppressSpeechUntilMs) {
                            liveBargeIn.observeQuiet(cleanDb30);
                        } else if (audioPlayingNow && runSwAec3 && aec3Ready) {
                            liveBargeIn.feed(cleanDb30, refDb30, rawDb30);
                        }
                    }

                    // Stream clean mic audio to idle Silero VAD when silent/paused
                    boolean sileroReady = sileroVad != null && sileroVad.isReady();
                    if (!audioPlayingNow && !useAecSignal && (inUtterance || now >= suppressSpeechUntilMs) && sileroReady) {
                        sileroVad.feedSamples(activeSig, FRAME_16K);
                    }

                    // ---- Live HW-DSP / WebRTC AEC3 + Silero VAD + Adaptive Floor Telemetry ----
                    if (now - lastDiagMs >= 260L) {
                        lastDiagMs = now;
                        String vadSt = (sileroVad != null) ? sileroVad.getStatus() : "OFF";
                        float gateOpenDisp = Math.max(0.0045f, playbackEchoFloor * 2.1f);
                        final String diag;
                        if (useHwDsp && hwAecActive) {
                            diag = String.format(Locale.US,
                                    "DSP:HW-AEC%s | Mic:%.3f (E:%.3f) | VAD:%s",
                                    hwNsActive ? "+NS" : "", cleanRms, gateOpenDisp, vadSt);
                        } else if (aec3Ready) {
                            double dispErle = liveBargeIn.getMeasuredErleDb() > 0.0
                                    ? liveBargeIn.getMeasuredErleDb() : aecErleDb;
                            diag = String.format(Locale.US,
                                    "%s ERLE:%.0fdB Dly:%dms | Ham:%.3f Tmz:%.3f (E:%.3f) | VAD:%s",
                                    useHwDsp ? "DSP:SW-AEC3" : "MEDYA:AEC3",
                                    dispErle, aecDelayMs, rawRms, cleanRms, gateOpenDisp, vadSt);
                        } else {
                            diag = String.format(Locale.US,
                                    "AEC:OFF (%s) | Mic:%.3f | VAD:%s", aecNote, cleanRms, vadSt);
                        }
                        eventExecutor.execute(() -> listener.onDiagnostics(diag));
                    }

                    // ---- C2. During PLAYBACK: ADAPTIVE POST-AEC3 GATE -> LOCAL OFFLINE SEDA (~35ms!) ----
                    // Runs 100% locally via Seda v0.2-tiny (zero internet, zero 429, zero blind-pause, stop-only!).
                    // Adapts to the real post-AEC3 leftover floor so even soft double-talk "dur"/"sus" (0.005..0.015)
                    // reaches Seda immediately regardless of phone volume or room ERLE.
                    if (audioPlayingNow) {
                        playbackActiveFrames++;
                        if (!inPlaybackSpeech) {
                            if (cleanRms < playbackEchoFloor) {
                                playbackEchoFloor = playbackEchoFloor * 0.78f + cleanRms * 0.22f;
                            } else if (cleanRms < playbackEchoFloor * 2.0f) {
                                playbackEchoFloor = playbackEchoFloor * 0.985f + cleanRms * 0.015f;
                            }
                            if (playbackEchoFloor < 0.0012f) playbackEchoFloor = 0.0012f;
                            if (playbackEchoFloor > 0.018f) playbackEchoFloor = 0.018f;
                        }

                        float gateOpen = Math.max(0.0045f, playbackEchoFloor * 2.1f);
                        float gateClose = Math.max(0.0032f, playbackEchoFloor * 1.55f);

                        if (!inPlaybackSpeech) {
                            if (playbackActiveFrames >= 25 && (now - lastPlaybackDispatchMs) >= 350L && cleanRms >= gateOpen) {
                                playbackStartFrames++;
                                if (playbackStartFrames >= 3) {
                                    int preSamples = FRAME_16K * 34; // 340ms pre-roll preserves full /d/ and /s/ onset
                                    copyFromRing(preRoll, preRollWrite, preSamples, playbackUttBuf);
                                    playbackUttLen = preSamples;
                                    inPlaybackSpeech = true;
                                    playbackStartFrames = 0;
                                    playbackPeakRms = cleanRms;
                                    playbackSilenceFrames = 0;
                                    playbackSpeechStartMs = now;
                                }
                            } else {
                                playbackStartFrames = 0;
                            }
                        } else {
                            int copy = Math.min(FRAME_16K, playbackUttBuf.length - playbackUttLen);
                            if (copy > 0) {
                                System.arraycopy(cleanNorm, 0, playbackUttBuf, playbackUttLen, copy);
                                playbackUttLen += copy;
                            }
                            if (cleanRms > playbackPeakRms) playbackPeakRms = cleanRms;

                            if (cleanRms >= gateClose) {
                                playbackSilenceFrames = 0;
                            } else {
                                playbackSilenceFrames++;
                            }

                            if (((now - playbackSpeechStartMs) >= 140L && playbackSilenceFrames >= 14)
                                    || playbackUttLen >= playbackUttBuf.length) {
                                inPlaybackSpeech = false;
                                int trimTail = Math.max(0, (playbackSilenceFrames - 5) * FRAME_16K);
                                int finalLen = Math.max(0, playbackUttLen - trimTail);
                                float peak = playbackPeakRms;
                                playbackUttLen = 0;
                                playbackPeakRms = 0f;
                                playbackSilenceFrames = 0;

                                if (finalLen >= 2400 && peak >= Math.max(0.005f, playbackEchoFloor * 2.0f)) {
                                    lastPlaybackDispatchMs = now;
                                    final float[] clip = Arrays.copyOf(playbackUttBuf, finalLen);
                                    Log.i(TAG, String.format(Locale.US,
                                            "Playback clip -> local Seda len=%dms peak=%.3f floor=%.3f",
                                            finalLen / 16, peak, playbackEchoFloor));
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
                        float vadMinRms = Math.max(strictStandby ? 0.015f : 0.012f, idleNoiseFloor * 2.5f);
                        if (!inUtterance) {
                            if (vadSpeech && cleanRms >= vadMinRms) {
                                inUtterance = true;
                                speechStartFrames = 0;
                                trailingSilenceFrames = 0;
                                uttPeakRms = cleanRms;
                                int preSamples = FRAME_16K * 28; // 280ms pre-roll so first syllable never clips
                                copyFromRing(preRoll, preRollWrite, preSamples, uttBuf);
                                uttLen = preSamples;
                                if (!strictStandby) {
                                    eventExecutor.execute(() -> listener.onSpeechActivity(true));
                                }
                            } else if (!vadSpeech) {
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

                            if (vadSpeech) {
                                trailingSilenceFrames = 0;
                            } else {
                                trailingSilenceFrames++;
                            }

                            // Silero VAD already enforces 380ms silence hangover before flipping vadSpeech=false
                            if ((!vadSpeech && trailingSilenceFrames >= 6) || uttLen >= uttBuf.length) {
                                inUtterance = false;
                                eventExecutor.execute(() -> listener.onSpeechActivity(false));

                                int trimTail = Math.max(0, Math.min(uttLen - 3520, 12 * FRAME_16K));
                                int finalLen = Math.max(0, uttLen - trimTail);
                                float peak = uttPeakRms;
                                uttLen = 0;
                                uttPeakRms = 0f;
                                trailingSilenceFrames = 0;

                                float minPeak = Math.max(strictStandby ? 0.018f : 0.015f, idleNoiseFloor * 2.8f);
                                if (finalLen >= 3520 && peak >= minPeak) {
                                    final float[] clip = Arrays.copyOf(uttBuf, finalLen);
                                    eventExecutor.execute(() -> listener.onSpeechSegment(clip, false));
                                }
                            }
                        }
                    } else {
                        // Safe fallback while Silero ONNX initializes during the first ~200ms of startup
                        float startThresh = strictStandby
                                ? Math.max(0.016f, idleNoiseFloor * 2.8f)
                                : Math.max(0.013f, idleNoiseFloor * 2.5f);
                        float peakKeep = Math.min(0.018f, uttPeakRms * 0.12f);
                        float keepThresh = Math.max(Math.max(0.010f, idleNoiseFloor * 2.1f), peakKeep);

                        if (!inUtterance) {
                            if (cleanRms >= startThresh && cleanZcr <= 0.60f) {
                                speechStartFrames++;
                                if (speechStartFrames >= 5) {
                                    inUtterance = true;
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

                            if (trailingSilenceFrames >= 32 || uttLen >= uttBuf.length) {
                                inUtterance = false;
                                eventExecutor.execute(() -> listener.onSpeechActivity(false));

                                int trimTail = Math.max(0, (trailingSilenceFrames - 10) * FRAME_16K);
                                int finalLen = Math.max(0, uttLen - trimTail);
                                float peak = uttPeakRms;
                                uttLen = 0;
                                uttPeakRms = 0f;
                                trailingSilenceFrames = 0;

                                float minPeak = Math.max(strictStandby ? 0.018f : 0.015f, idleNoiseFloor * 2.8f);
                                if (finalLen >= 3520 && peak >= minPeak) {
                                    final float[] clip = Arrays.copyOf(uttBuf, finalLen);
                                    eventExecutor.execute(() -> listener.onSpeechSegment(clip, false));
                                }
                            }
                        }
                    }
                }
            } catch (Throwable e) {
                if (running.get() && !released.get() && loopGeneration.get() == myGen) {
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
                if (hwAec != null) {
                    try { hwAec.release(); } catch (Exception ignored) {}
                }
                if (hwNs != null) {
                    try { hwNs.release(); } catch (Exception ignored) {}
                }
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

    private static AudioTrack createLowLatencyTrack(int usage, int sampleRate, int frameSamples) {
        try {
            int minTrackBuf = AudioTrack.getMinBufferSize(
                    sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minTrackBuf <= 0) return null;
            int trackBufBytes = Math.max(minTrackBuf, frameSamples * 2 * 20); // ~200ms ring
            AudioTrack.Builder tb = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(usage)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build())
                    .setBufferSizeInBytes(trackBufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                tb.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
            }
            return tb.build();
        } catch (Throwable t) {
            Log.w(TAG, "createLowLatencyTrack failed (usage=" + usage + ", sr=" + sampleRate + "): " + t.getMessage());
            return null;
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
