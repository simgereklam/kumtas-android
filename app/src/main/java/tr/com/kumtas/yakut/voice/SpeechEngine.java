package tr.com.kumtas.yakut.voice;

import android.content.Context;
import android.content.res.AssetManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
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
 * 2. Native C++ Silero VAD v5 (inside Sherpa-ONNX) for clean speech segmentation
 *    sent to Whisper Large v3 Turbo (/stop-stt).
 * 3. Native Sherpa-ONNX KeywordSpotter for ~120ms local detection of
 *    "sus", "dur", "devam et", and "konuş" even mid-playback.
 * 4. Lazy offline SEDA OnlineRecognizer fallback when cloud STT is unavailable.
 */
public final class SpeechEngine {
    private static final String TAG = "YakutSpeechEngine";
    private static final int SAMPLE_RATE = 16000;
    private static final int WINDOW_SAMPLES = 512; // 32ms (required by Silero VAD v5)
    private static final long BARGE_IN_GRACE_MS = 320L;

    public interface Listener {
        void onEngineReady();
        void onMicStarted();
        void onMicLevel(float level01);
        void onSpeechActivity(boolean speakingNow);

        /**
         * Called immediately (~120ms) when KeywordSpotter detects sus/dur/devam et/konuş.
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
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "Yakut-AudioIn"));
    private final Object offlineLock = new Object();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean released = new AtomicBoolean(false);
    private volatile boolean playbackActive = false;
    private volatile long playbackStartedAtMs = 0L;

    private Vad vad;
    private KeywordSpotter kws;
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

    public boolean isRunning() {
        return running.get();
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
            silero.setThreshold(0.42f);
            silero.setMinSilenceDuration(0.42f);
            silero.setMinSpeechDuration(0.16f);
            silero.setWindowSize(WINDOW_SAMPLES);
            silero.setMaxSpeechDuration(6.8f);

            VadModelConfig vadCfg = new VadModelConfig();
            vadCfg.setSileroVadModelConfig(silero);
            vadCfg.setSampleRate(SAMPLE_RATE);
            vadCfg.setNumThreads(1);
            vad = new Vad(assets, vadCfg);
            Log.i(TAG, "Silero VAD ready");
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
                    model.setNumThreads(2);
                    kwsCfg.setMaxActivePaths(4);
                    kwsCfg.setKeywordsFile("seda/keywords.txt");
                    kwsCfg.setKeywordsScore(2.2f);
                    kwsCfg.setKeywordsThreshold(0.20f);
                    kwsCfg.setNumTrailingBlanks(1);
                    kws = new KeywordSpotter(assets, kwsCfg);
                    Log.i(TAG, "Sherpa KeywordSpotter ready");
                }
            } catch (Throwable t) {
                Log.w(TAG, "KeywordSpotter unavailable, continuing with Silero VAD + Whisper", t);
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
                int bufSize = Math.max(minBuf * 2, 16384);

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
                if (kws != null) {
                    kwsStream = kws.createStream("");
                }

                mic.startRecording();
                if (mic.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    throw new IllegalStateException("Mikrofon kaydı başlatılamadı");
                }
                listener.onMicStarted();

                short[] raw = new short[WINDOW_SAMPLES];
                float[] frame = new float[WINDOW_SAMPLES];
                int filled = 0;
                boolean prevSpeechActive = false;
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

                    boolean playingNow = playbackActive;
                    // Clean, steady gain (no pumping!): gentle boost when quiet, conservative during playback.
                    float gain = playingNow ? 1.35f : 2.10f;
                    double sumSq = 0;
                    for (int i = 0; i < WINDOW_SAMPLES; i++) {
                        float v = (raw[i] / 32768f) * gain;
                        if (v > 0.85f || v < -0.85f) {
                            v = (float) Math.tanh(v);
                        }
                        frame[i] = v;
                        sumSq += v * v;
                    }
                    float rms = (float) Math.sqrt(sumSq / WINDOW_SAMPLES);
                    long now = SystemClock.elapsedRealtime();

                    if (now - lastMeterMs >= 60) {
                        lastMeterMs = now;
                        listener.onMicLevel(Math.min(1.0f, rms * 4.5f));
                    }

                    boolean pastGrace = !playingNow || (now - playbackStartedAtMs >= BARGE_IN_GRACE_MS);

                    // 1. Instant local KeywordSpotter (~120ms for sus / dur / devam et / konuş)
                    if (kws != null && kwsStream != null) {
                        kwsStream.acceptWaveform(frame, SAMPLE_RATE);
                        while (kws.isReady(kwsStream)) {
                            kws.decode(kwsStream);
                        }
                        String kw = kws.getResult(kwsStream).getKeyword().trim();
                        if (!kw.isEmpty()) {
                            kws.reset(kwsStream);
                            if (pastGrace) {
                                boolean consumed = listener.onKeywordSpotted(kw);
                                if (consumed) {
                                    vad.clear();
                                    vad.reset();
                                    suppressVadUntilMs = now + 450L;
                                    if (prevSpeechActive) {
                                        prevSpeechActive = false;
                                        listener.onSpeechActivity(false);
                                    }
                                    continue;
                                }
                            }
                        }
                    }

                    // 2. Silero VAD segmentation for Whisper Large v3 Turbo
                    if (now < suppressVadUntilMs) {
                        continue;
                    }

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

                        if (samples == null || samples.length < 2560) continue; // < 160ms
                        float segRms = computeRms(samples);
                        float minRms = playingNow ? 0.020f : 0.010f;
                        if (segRms < minRms) continue;
                        if (playingNow && !pastGrace) continue;

                        if (kws != null && kwsStream != null) {
                            kws.reset(kwsStream);
                        }
                        listener.onSpeechSegment(Arrays.copyOf(samples, samples.length), playingNow);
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
