package tr.com.kumtas.yakut.voice;

import android.content.Context;
import android.content.res.AssetManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import com.k2fsa.sherpa.onnx.KeywordSpotter;
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig;
import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineRecognizer;
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.SileroVadModelConfig;
import com.k2fsa.sherpa.onnx.SpeechSegment;
import com.k2fsa.sherpa.onnx.Vad;
import com.k2fsa.sherpa.onnx.VadModelConfig;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Full-duplex Turkish speech capture engine combining:
 * 1. Continuous VOICE_COMMUNICATION AudioRecord with hardware AEC enabled
 *    and NoiseSuppressor disabled (preserving /s/ in "sus").
 * 2. Incremental Custom TFLite Turkish CNN KWS (~100ms, ultra-low CPU).
 * 3. Native C++ Silero VAD v5 (inside Sherpa-ONNX) for clean speech segmentation
 *    sent to Whisper Large v3 Turbo (/stop-stt).
 * 4. Native Sherpa-ONNX KeywordSpotter (1 thread) for fast local detection of
 *    "sus", "dur", "devam et", and "konuş", echo-floor gated during playback so
 *    Yakut's own speaker output never cuts itself off.
 * 5. Lazy offline SEDA OnlineRecognizer fallback when cloud STT is unavailable.
 */
public final class SpeechEngine {
    private static final String TAG = "YakutSpeechEngine";
    private static final int SAMPLE_RATE = 16000;
    private static final int WINDOW_SAMPLES = 512; // 32ms (required by Silero VAD v5)
    private static final long BARGE_IN_GRACE_MS = 400L;

    public interface Listener {
        void onEngineReady();
        void onMicStarted();
        void onMicLevel(float level01);
        void onSpeechActivity(boolean speakingNow);

        /**
         * Called immediately when KWS detects sus/dur/devam et/konuş.
         * Return true if the command was consumed so VAD discards the same clip.
         */
        boolean onKeywordSpotted(String keyword);

        /**
         * Called whenever Silero VAD completes a clean human speech segment.
         */
        void onSpeechSegment(float[] samples16k, boolean duringPlayback);

        void onError(String message);
    }

    private final Context context;
    private final Listener listener;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(() -> {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        } catch (Throwable ignored) {}
        r.run();
    }, "Yakut-AudioIn"));
    private final Object offlineLock = new Object();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean released = new AtomicBoolean(false);
    private volatile boolean playbackActive = false;
    private volatile boolean pausedState = false;
    private volatile long playbackStartedAtMs = 0L;

    private Vad vad;
    private KeywordSpotter kws;
    private CustomKwsRecognizer customKws;
    private OnlineRecognizer offlineFallback;

    public SpeechEngine(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    public void setPlaybackActive(boolean active) {
        if (active && !this.playbackActive) {
            this.playbackStartedAtMs = SystemClock.elapsedRealtime();
        }
        this.playbackActive = active;
    }

    public void setPausedState(boolean paused) {
        this.pausedState = paused;
    }

    public boolean isRunning() {
        return running.get();
    }

    public boolean isCustomKwsReady() {
        return customKws != null && customKws.isReady();
    }

    public void start() {
        if (released.get()) return;
        if (!running.compareAndSet(false, true)) return;
        worker.execute(this::runLoop);
    }

    public void stop() {
        running.set(false);
    }

    /**
     * Offline SEDA fallback decoder used only if /stop-stt (Whisper Large v3 Turbo)
     * fails or hits a rate limit.
     */
    public String decodeOffline(float[] samples16k) {
        if (released.get() || samples16k == null || samples16k.length < 1600) return "";
        synchronized (offlineLock) {
            if (released.get()) return "";
            OnlineStream stream = null;
            try {
                if (offlineFallback == null) {
                    AssetManager assets = context.getAssets();
                    OnlineRecognizerConfig cfg = new OnlineRecognizerConfig();
                    OnlineModelConfig model = cfg.getModelConfig();
                    model.getTransducer().setEncoder("seda/encoder.int8.onnx");
                    model.getTransducer().setDecoder("seda/decoder.onnx");
                    model.getTransducer().setJoiner("seda/joiner.int8.onnx");
                    model.setTokens("seda/tokens.txt");
                    model.setNumThreads(2);
                    cfg.setDecodingMethod("modified_beam_search");
                    cfg.setMaxActivePaths(4);
                    try (InputStream hot = assets.open("seda/hotwords.txt")) {
                        if (hot.read() != -1) {
                            cfg.setHotwordsFile("seda/hotwords.txt");
                            cfg.setHotwordsScore(2.5f);
                        }
                    } catch (IOException ignored) {}
                    offlineFallback = new OnlineRecognizer(assets, cfg);
                }
                stream = offlineFallback.createStream("");
                stream.acceptWaveform(samples16k, SAMPLE_RATE);
                // Append 0.4s silence tail so transducer flushes final tokens.
                stream.acceptWaveform(new float[SAMPLE_RATE * 2 / 5], SAMPLE_RATE);
                stream.inputFinished();
                while (offlineFallback.isReady(stream)) {
                    offlineFallback.decode(stream);
                }
                return offlineFallback.getResult(stream).getText().trim();
            } catch (Throwable t) {
                Log.w(TAG, "Offline SEDA fallback failed", t);
                return "";
            } finally {
                if (stream != null) {
                    try { stream.release(); } catch (Exception ignored) {}
                }
            }
        }
    }

    public void release() {
        released.set(true);
        running.set(false);
        worker.execute(() -> {
            if (vad != null) {
                try { vad.release(); } catch (Exception ignored) {}
                vad = null;
            }
            if (kws != null) {
                try { kws.release(); } catch (Exception ignored) {}
                kws = null;
            }
            if (customKws != null) {
                try { customKws.close(); } catch (Exception ignored) {}
                customKws = null;
            }
            synchronized (offlineLock) {
                if (offlineFallback != null) {
                    try { offlineFallback.release(); } catch (Exception ignored) {}
                    offlineFallback = null;
                }
            }
        });
        worker.shutdown();
    }

    private void ensureModels() {
        AssetManager assets = context.getAssets();
        if (vad == null) {
            SileroVadModelConfig silero = new SileroVadModelConfig();
            silero.setModel("seda/silero_vad.onnx");
            silero.setThreshold(0.38f);
            silero.setMinSilenceDuration(0.45f);
            silero.setMinSpeechDuration(0.14f);
            silero.setWindowSize(WINDOW_SAMPLES);
            silero.setMaxSpeechDuration(6.8f);

            VadModelConfig vadCfg = new VadModelConfig();
            vadCfg.setSileroVadModelConfig(silero);
            vadCfg.setSampleRate(SAMPLE_RATE);
            vadCfg.setNumThreads(1);
            vad = new Vad(assets, vadCfg);
            Log.i(TAG, "Silero VAD ready");
        }
        if (customKws == null) {
            customKws = new CustomKwsRecognizer(assets, "models/kws_tr_commands.tflite");
            Log.i(TAG, "Custom TFLite KWS status: " + (customKws.isReady() ? "OK" : customKws.getLoadError()));
        }
        if (kws == null) {
            try (InputStream kwCheck = assets.open("seda/keywords.txt")) {
                if (kwCheck.read() != -1) {
                    KeywordSpotterConfig kwsCfg = new KeywordSpotterConfig();
                    OnlineModelConfig model = kwsCfg.getModelConfig();
                    model.getTransducer().setEncoder("seda/encoder.int8.onnx");
                    model.getTransducer().setDecoder("seda/decoder.onnx");
                    model.getTransducer().setJoiner("seda/joiner.int8.onnx");
                    model.setTokens("seda/tokens.txt");
                    model.setNumThreads(1);
                    kwsCfg.setMaxActivePaths(4);
                    kwsCfg.setKeywordsFile("seda/keywords.txt");
                    kwsCfg.setKeywordsScore(2.6f);
                    kwsCfg.setKeywordsThreshold(0.20f);
                    kwsCfg.setNumTrailingBlanks(1);
                    kws = new KeywordSpotter(assets, kwsCfg);
                    Log.i(TAG, "Sherpa KeywordSpotter ready");
                }
            } catch (Throwable t) {
                Log.w(TAG, "KeywordSpotter unavailable, continuing with Custom KWS + Silero VAD + Whisper", t);
                kws = null;
            }
        }
        listener.onEngineReady();
    }

    private void runLoop() {
        try {
            ensureModels();
        } catch (Throwable t) {
            Log.e(TAG, "Speech models failed to initialize", t);
            running.set(false);
            listener.onError("Ses motoru başlatılamadı: " + t.getMessage());
            return;
        }

        while (running.get() && !released.get()) {
            AudioRecord mic = null;
            AcousticEchoCanceler aec = null;
            OnlineStream kwsStream = null;
            try {
                int minBuf = AudioRecord.getMinBufferSize(
                        SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                int bufSize = Math.max(minBuf * 4, 24576);

                mic = new AudioRecord(
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufSize
                );
                if (mic.getState() != AudioRecord.STATE_INITIALIZED) {
                    throw new IllegalStateException("Mikrofon başlatılamadı");
                }

                if (AcousticEchoCanceler.isAvailable()) {
                    aec = AcousticEchoCanceler.create(mic.getAudioSessionId());
                    if (aec != null) aec.setEnabled(true);
                }
                // Keep NoiseSuppressor and hardware AGC OFF:
                // - NoiseSuppressor suppresses "/s/" fricatives in "sus".
                // - Hardware AGC pumps speaker echo and causes volume artifacts.

                vad.reset();
                if (customKws != null) {
                    customKws.resetState();
                }
                if (kws != null) {
                    kwsStream = kws.createStream("");
                }

                mic.startRecording();
                if (mic.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    throw new IllegalStateException("Mikrofon kaydı başlatılamadı");
                }
                listener.onMicStarted();

                short[] raw = new short[WINDOW_SAMPLES];
                float[] linearFrame = new float[WINDOW_SAMPLES];
                float[] frame = new float[WINDOW_SAMPLES];
                long nextCustomKwsMs = 0L;
                long lastCustomKwsFireMs = 0L;

                // 192ms pre-roll (6 x 512 samples) + 448ms post-trigger = 640ms fast playback barge-in clip
                float[] playbackPreRoll = new float[WINDOW_SAMPLES * 6];
                int preRollWrite = 0;
                float[] bargeInBuf = new float[WINDOW_SAMPLES * 20];
                int bargeInLen = 0;
                boolean capturingBargeIn = false;
                float playbackEchoFloor = 0.010f;
                float recentPeakRms = 0f;
                int spikeConsecutive = 0;
                long lastBargeInSentMs = 0L;

                int filled = 0;
                boolean prevSpeechActive = false;
                boolean prevPlayingNow = false;
                boolean prevPausedNow = false;
                long lastMeterMs = 0L;
                long suppressVadUntilMs = 0L;

                while (running.get() && !released.get()) {
                    int n = mic.read(raw, filled, WINDOW_SAMPLES - filled);
                    if (n < 0) {
                        throw new IllegalStateException("Mikrofon okuma hatası: " + n);
                    }
                    if (n == 0) continue;
                    filled += n;
                    if (filled < WINDOW_SAMPLES) continue;
                    filled = 0;

                    long now = SystemClock.elapsedRealtime();
                    boolean playingNow = playbackActive;
                    boolean pausedNow = pausedState;
                    if (playingNow != prevPlayingNow || pausedNow != prevPausedNow) {
                        boolean playbackJustEnded = prevPlayingNow && !playingNow;
                        prevPlayingNow = playingNow;
                        prevPausedNow = pausedNow;
                        vad.clear();
                        vad.reset();
                        // Clear streak only — keep the rolling 1-second mel window warm so there is
                        // ZERO 1-second blind gap right after playback starts or pauses!
                        if (customKws != null) {
                            customKws.clearStreak();
                        }
                        if (kws != null && kwsStream != null) {
                            kws.reset(kwsStream);
                        }
                        capturingBargeIn = false;
                        bargeInLen = 0;
                        spikeConsecutive = 0;
                        playbackEchoFloor = 0.010f;
                        recentPeakRms = 0f;
                        nextCustomKwsMs = now + 80L;
                        if (playbackJustEnded) {
                            // Suppress speaker tail acoustic decay so it never triggers a ghost VAD clip.
                            suppressVadUntilMs = Math.max(suppressVadUntilMs, now + 180L);
                        }
                    }

                    // Continuous C-infinity tanh soft-clipping (zero waveform discontinuity at any amplitude).
                    float gain = playingNow ? 2.15f : 2.65f;
                    double sumSq = 0;
                    int zeroCrossings = 0;
                    float prevSample = 0f;
                    for (int i = 0; i < WINDOW_SAMPLES; i++) {
                        float lin = raw[i] / 32768f;
                        linearFrame[i] = lin;
                        float v = (float) Math.tanh(lin * gain);
                        frame[i] = v;
                        sumSq += v * v;
                        if (i > 0 && ((v >= 0f && prevSample < 0f) || (v < 0f && prevSample >= 0f))) {
                            zeroCrossings++;
                        }
                        prevSample = v;

                        playbackPreRoll[preRollWrite] = v;
                        preRollWrite = (preRollWrite + 1) % playbackPreRoll.length;
                    }
                    float rms = (float) Math.sqrt(sumSq / WINDOW_SAMPLES);
                    float zcr = (float) zeroCrossings / WINDOW_SAMPLES;
                    recentPeakRms = Math.max(rms, recentPeakRms * 0.88f);

                    if (now - lastMeterMs >= 90) {
                        lastMeterMs = now;
                        listener.onMicLevel(Math.min(1.0f, rms * 8.5f));
                    }

                    // Always feed incremental linear PCM to CustomKwsRecognizer (~0.15ms/chunk)
                    // so it stays 100% warm across state transitions and matches training PCM exactly.
                    if (customKws != null && customKws.isReady()) {
                        customKws.feedSamples(linearFrame, WINDOW_SAMPLES);
                    }

                    boolean pastGrace = !playingNow || (now - playbackStartedAtMs >= BARGE_IN_GRACE_MS);

                    // Calibrate smoothed playback echo floor during the initial grace window.
                    if (playingNow && !pastGrace && rms >= 0.004f) {
                        playbackEchoFloor = playbackEchoFloor * 0.85f + rms * 0.15f;
                        if (playbackEchoFloor > 0.075f) playbackEchoFloor = 0.075f;
                    }

                    // Instant KWS is active during SPEAKING (sus/dur) and PAUSED_MUTED (devam et/konuş).
                    // During IDLE_LISTENING, Silero VAD + Whisper handles full sentences cleanly.
                    boolean needInstantKws = playingNow || pausedNow;

                    // Calibrated for Android VOICE_COMMUNICATION mics (e.g. Redmi/Xiaomi quiet raw PCM):
                    // dead silence is ~0.001-0.003, normal voice is 0.008-0.040.
                    float kwsMinRms = playingNow
                            ? Math.max(0.012f, playbackEchoFloor * 1.25f)
                            : 0.006f;
                    boolean kwsEnergyOk = needInstantKws && recentPeakRms >= kwsMinRms;

                    // 1A. Custom-trained Turkish CNN KWS (incremental mel window, every 80ms, RMS-gated)
                    if (needInstantKws && customKws != null && customKws.isReady() && customKws.hasFullWindow()
                            && pastGrace && kwsEnergyOk
                            && now >= nextCustomKwsMs && now - lastCustomKwsFireMs >= 550L) {
                        nextCustomKwsMs = now + 80L;
                        String customCmd = customKws.detectCurrentWindow(playingNow, pausedNow, recentPeakRms, kwsMinRms);
                        if (!customCmd.isEmpty()) {
                            lastCustomKwsFireMs = now;
                            boolean consumed = listener.onKeywordSpotted(customCmd);
                            if (consumed) {
                                vad.clear();
                                vad.reset();
                                customKws.resetState();
                                if (kws != null && kwsStream != null) kws.reset(kwsStream);
                                capturingBargeIn = false;
                                bargeInLen = 0;
                                spikeConsecutive = 0;
                                suppressVadUntilMs = now + 350L;
                                if (prevSpeechActive) {
                                    prevSpeechActive = false;
                                    listener.onSpeechActivity(false);
                                }
                                continue;
                            }
                        }
                    }

                    // 1B. Instant local Sherpa KeywordSpotter (strictly state-scoped and RMS-gated)
                    if (needInstantKws && kws != null && kwsStream != null) {
                        kwsStream.acceptWaveform(frame, SAMPLE_RATE);
                        while (kws.isReady(kwsStream)) {
                            kws.decode(kwsStream);
                        }
                        String kw = kws.getResult(kwsStream).getKeyword().trim();
                        if (!kw.isEmpty()) {
                            kws.reset(kwsStream);
                            if (pastGrace && kwsEnergyOk) {
                                boolean consumed = listener.onKeywordSpotted(kw);
                                if (consumed) {
                                    vad.clear();
                                    vad.reset();
                                    if (customKws != null) customKws.resetState();
                                    capturingBargeIn = false;
                                    bargeInLen = 0;
                                    spikeConsecutive = 0;
                                    suppressVadUntilMs = now + 350L;
                                    if (prevSpeechActive) {
                                        prevSpeechActive = false;
                                        listener.onSpeechActivity(false);
                                    }
                                    continue;
                                }
                            }
                        }
                    }

                    if (now < suppressVadUntilMs) {
                        continue;
                    }

                    // 2A. During PLAYBACK: Fast 640ms Barge-In Slicer safety net (1.5s cooldown keeps /stop-stt quota safe)
                    if (playingNow) {
                        if (pastGrace) {
                            boolean strongSibilant = zcr >= 0.27f && rms >= Math.max(0.014f, playbackEchoFloor * 1.45f);
                            boolean voiceSpike = rms >= Math.max(0.018f, playbackEchoFloor * 1.55f);
                            if (!capturingBargeIn) {
                                if (!voiceSpike && !strongSibilant) {
                                    spikeConsecutive = 0;
                                    if (rms > playbackEchoFloor) {
                                        playbackEchoFloor = playbackEchoFloor * 0.86f + rms * 0.14f;
                                    } else if (rms >= 0.004f) {
                                        playbackEchoFloor = playbackEchoFloor * 0.99f + rms * 0.01f;
                                    }
                                    if (playbackEchoFloor < 0.008f) playbackEchoFloor = 0.008f;
                                    if (playbackEchoFloor > 0.075f) playbackEchoFloor = 0.075f;
                                } else {
                                    spikeConsecutive++;
                                    if (spikeConsecutive >= 2 && now - lastBargeInSentMs >= 1500L) {
                                        spikeConsecutive = 0;
                                        capturingBargeIn = true;
                                        int first = playbackPreRoll.length - preRollWrite;
                                        System.arraycopy(playbackPreRoll, preRollWrite, bargeInBuf, 0, first);
                                        System.arraycopy(playbackPreRoll, 0, bargeInBuf, first, preRollWrite);
                                        bargeInLen = playbackPreRoll.length;
                                        listener.onSpeechActivity(true);
                                    }
                                }
                            } else {
                                int copy = Math.min(WINDOW_SAMPLES, bargeInBuf.length - bargeInLen);
                                System.arraycopy(frame, 0, bargeInBuf, bargeInLen, copy);
                                bargeInLen += copy;
                                if (bargeInLen >= bargeInBuf.length) {
                                    float[] clip = Arrays.copyOf(bargeInBuf, bargeInLen);
                                    capturingBargeIn = false;
                                    bargeInLen = 0;
                                    lastBargeInSentMs = now;
                                    listener.onSpeechActivity(false);
                                    if (kws != null && kwsStream != null) kws.reset(kwsStream);
                                    listener.onSpeechSegment(clip, true);
                                }
                            }
                        }
                        continue;
                    }

                    // 2B. When NOT speaking: Clean sentence-level Silero VAD -> Whisper Large v3 Turbo
                    vad.acceptWaveform(frame);
                    boolean speechNow = vad.isSpeechDetected();
                    if (speechNow != prevSpeechActive) {
                        prevSpeechActive = speechNow;
                        listener.onSpeechActivity(speechNow);
                    }

                    while (!vad.empty()) {
                        SpeechSegment seg = vad.front();
                        float[] samples = seg.getSamples();
                        vad.pop();

                        if (samples == null || samples.length < 2400) continue; // < 150ms
                        float segRms = computeRms(samples);
                        if (segRms < 0.008f) continue;

                        if (kws != null && kwsStream != null) {
                            kws.reset(kwsStream);
                        }
                        listener.onSpeechSegment(Arrays.copyOf(samples, samples.length), false);
                    }
                }
            } catch (Throwable e) {
                if (running.get() && !released.get()) {
                    Log.w(TAG, "Audio capture interrupted, recovering...", e);
                    listener.onError("Mikrofon yenileniyor...");
                    try { Thread.sleep(450); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            } finally {
                if (mic != null) {
                    try { mic.stop(); } catch (Exception ignored) {}
                    try { mic.release(); } catch (Exception ignored) {}
                }
                if (aec != null) {
                    try { aec.release(); } catch (Exception ignored) {}
                }
                if (kwsStream != null) {
                    try { kwsStream.release(); } catch (Exception ignored) {}
                }
            }
        }
    }

    private static float computeRms(float[] samples) {
        double sum = 0;
        for (float s : samples) sum += s * s;
        return (float) Math.sqrt(sum / Math.max(1, samples.length));
    }
}
