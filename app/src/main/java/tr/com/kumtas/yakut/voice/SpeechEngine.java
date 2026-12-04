package tr.com.kumtas.yakut.voice;

import android.content.Context;
import android.content.res.AssetManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AutomaticGainControl;
import android.os.SystemClock;
import android.util.Log;

import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineRecognizer;
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OnlineStream;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Continuous, low-latency Turkish streaming speech recognizer built on Sherpa-ONNX SEDA.
 *
 * Key audio improvements over earlier builds:
 * 1. Opens AudioRecord once with VOICE_COMMUNICATION + hardware AEC enabled and never tears it
 *    down between utterances (zero 250ms blind gaps).
 * 2. Keeps Android NoiseSuppressor OFF so short fricative commands like "sus" are not filtered out.
 * 3. Applies smooth Software AGC (up to 5.5x gain with soft limiter) so quiet/distant speech is
 *    clearly recognized.
 * 4. Monitors near-field voice bursts during playback to trigger brief volume ducking.
 * 5. Buffers voiced audio and triggers async Whisper rescue whenever clear speech produces empty
 *    streaming output.
 */
public final class SpeechEngine {
    private static final String TAG = "YakutSpeechEngine";
    private static final int SAMPLE_RATE = 16000;
    private static final int FRAME_SAMPLES = 320; // 20ms

    public interface Listener {
        void onEngineReady();
        void onMicStarted();
        void onMicLevel(float level01);
        void onNearFieldSpeechBurst();

        /**
         * Called on every streaming partial hypothesis.
         * Return true if a priority command was consumed and the stream should reset immediately.
         */
        boolean onPartial(String text);

        void onFinal(String text);
        void onMissedSpeech(short[] utterancePcm16k);
        void onError(String message);
    }

    private final Context context;
    private final Listener listener;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "Yakut-STT"));

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean released = new AtomicBoolean(false);
    private volatile boolean playbackActive = false;

    private OnlineRecognizer recognizer;

    public SpeechEngine(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    public void setPlaybackActive(boolean active) {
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

    public void release() {
        released.set(true);
        running.set(false);
        worker.execute(() -> {
            if (recognizer != null) {
                try { recognizer.release(); } catch (Exception ignored) {}
                recognizer = null;
            }
        });
        worker.shutdown();
    }

    private void ensureRecognizer() {
        if (recognizer != null) return;
        AssetManager assets = context.getAssets();
        OnlineRecognizerConfig cfg = new OnlineRecognizerConfig();
        OnlineModelConfig model = cfg.getModelConfig();
        model.getTransducer().setEncoder("seda/encoder.int8.onnx");
        model.getTransducer().setDecoder("seda/decoder.onnx");
        model.getTransducer().setJoiner("seda/joiner.int8.onnx");
        model.setTokens("seda/tokens.txt");
        model.setNumThreads(4);

        cfg.getEndpointConfig().getRule1().setMinTrailingSilence(2.4f);
        cfg.getEndpointConfig().getRule2().setMinTrailingSilence(0.55f);
        cfg.getEndpointConfig().getRule3().setMinUtteranceLength(15.0f);
        cfg.setDecodingMethod("modified_beam_search");
        cfg.setMaxActivePaths(4);

        try (InputStream hot = assets.open("seda/hotwords.txt")) {
            if (hot.read() != -1) {
                cfg.setHotwordsFile("seda/hotwords.txt");
                cfg.setHotwordsScore(2.5f);
            }
        } catch (IOException ignored) {}

        recognizer = new OnlineRecognizer(assets, cfg);
        listener.onEngineReady();
    }

    private void runLoop() {
        try {
            ensureRecognizer();
        } catch (Throwable t) {
            Log.e(TAG, "SEDA model initialization failed", t);
            running.set(false);
            listener.onError("Konuşma modeli başlatılamadı: " + t.getMessage());
            return;
        }

        while (running.get() && !released.get()) {
            AudioRecord mic = null;
            AcousticEchoCanceler aec = null;
            AutomaticGainControl hwAgc = null;
            OnlineStream stream = null;
            try {
                int minBuf = AudioRecord.getMinBufferSize(
                        SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                int bufSize = Math.max(minBuf * 2, 12800);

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

                int sessionId = mic.getAudioSessionId();
                if (AcousticEchoCanceler.isAvailable()) {
                    aec = AcousticEchoCanceler.create(sessionId);
                    if (aec != null) aec.setEnabled(true);
                }
                if (AutomaticGainControl.isAvailable()) {
                    hwAgc = AutomaticGainControl.create(sessionId);
                    if (hwAgc != null) hwAgc.setEnabled(true);
                }
                // Intentionally keep NoiseSuppressor OFF so "/s/" in "sus" is preserved.

                stream = recognizer.createStream("");
                mic.startRecording();
                if (mic.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    throw new IllegalStateException("Mikrofon kaydı başlatılamadı");
                }
                listener.onMicStarted();

                short[] raw = new short[FRAME_SAMPLES];
                float[] feed = new float[FRAME_SAMPLES];
                short[] preRoll = new short[FRAME_SAMPLES * 8]; // 160ms pre-roll
                int preRollPos = 0;
                short[] utteranceBuf = new short[SAMPLE_RATE * 4]; // up to 4s for Whisper rescue
                int utteranceLen = 0;

                double noiseFloor = 0.006;
                float softGain = 2.0f;
                int voicedFrames = 0;
                int silentFrames = 0;
                int burstFrames = 0;
                boolean inSpeechEnergy = false;
                boolean sedaHeardTextInBurst = false;

                String lastText = "";
                long lastTextChangeMs = SystemClock.elapsedRealtime();
                long lastMeterMs = 0;
                long lastBurstDuckMs = 0;

                while (running.get() && !released.get()) {
                    int n = mic.read(raw, 0, raw.length);
                    if (n <= 0) {
                        throw new IllegalStateException("Mikrofon okuma hatası: " + n);
                    }

                    // 1. Measure raw RMS
                    double sumSq = 0;
                    for (int i = 0; i < n; i++) {
                        double s = raw[i] / 32768.0;
                        sumSq += s * s;
                    }
                    double rawRms = Math.sqrt(sumSq / n);

                    // Update adaptive background noise floor when quiet
                    boolean likelyVoice = rawRms > Math.max(0.011, noiseFloor * 2.4);
                    if (!likelyVoice && !playbackActive) {
                        noiseFloor = noiseFloor * 0.985 + rawRms * 0.015;
                        if (noiseFloor < 0.002) noiseFloor = 0.002;
                        if (noiseFloor > 0.025) noiseFloor = 0.025;
                    }

                    // 2. Smooth Software AGC with soft limiter (prevents clipping while boosting quiet speech)
                    if (likelyVoice) {
                        float target = (float) Math.max(1.0, Math.min(5.5, 0.11 / Math.max(0.010, rawRms)));
                        softGain += (target - softGain) * (target < softGain ? 0.35f : 0.12f);
                    } else {
                        softGain += (2.0f - softGain) * 0.02f;
                    }

                    double boostedSumSq = 0;
                    for (int i = 0; i < n; i++) {
                        float v = (raw[i] / 32768f) * softGain;
                        if (v > 0.80f || v < -0.80f) {
                            v = (float) Math.tanh(v);
                        }
                        feed[i] = v;
                        boostedSumSq += v * v;

                        short boostedShort = (short) Math.max(-32768, Math.min(32767, Math.round(v * 32767f)));
                        preRoll[preRollPos] = boostedShort;
                        preRollPos = (preRollPos + 1) % preRoll.length;
                        if (inSpeechEnergy && utteranceLen < utteranceBuf.length) {
                            utteranceBuf[utteranceLen++] = boostedShort;
                        }
                    }

                    long now = SystemClock.elapsedRealtime();

                    // Live meter callback (~16fps)
                    if (now - lastMeterMs >= 60) {
                        lastMeterMs = now;
                        float boostedRms = (float) Math.sqrt(boostedSumSq / n);
                        float level = Math.min(1.0f, boostedRms * 5.0f);
                        listener.onMicLevel(level);
                    }

                    // 3. Near-field barge-in ducking during playback
                    if (playbackActive && rawRms > Math.max(0.032, noiseFloor * 3.8)) {
                        burstFrames++;
                        if (burstFrames >= 3 && now - lastBurstDuckMs >= 500) {
                            lastBurstDuckMs = now;
                            listener.onNearFieldSpeechBurst();
                        }
                    } else {
                        burstFrames = 0;
                    }

                    // 4. Track voiced segments for missed-speech Whisper rescue
                    boolean strongVoice = rawRms > Math.max(0.014, noiseFloor * 2.8);
                    if (strongVoice) {
                        if (!inSpeechEnergy) {
                            inSpeechEnergy = true;
                            voicedFrames = 0;
                            silentFrames = 0;
                            sedaHeardTextInBurst = !lastText.isEmpty();
                            utteranceLen = 0;
                            // Copy pre-roll ring in chronological order
                            int firstPart = preRoll.length - preRollPos;
                            System.arraycopy(preRoll, preRollPos, utteranceBuf, 0, firstPart);
                            System.arraycopy(preRoll, 0, utteranceBuf, firstPart, preRollPos);
                            utteranceLen = preRoll.length;
                        }
                        voicedFrames++;
                        silentFrames = 0;
                    } else if (inSpeechEnergy) {
                        silentFrames++;
                        if (silentFrames >= 22 || utteranceLen >= utteranceBuf.length) { // ~440ms silence
                            boolean shouldRescue = !sedaHeardTextInBurst && voicedFrames >= 12 && utteranceLen >= 6400;
                            short[] rescueClip = shouldRescue ? Arrays.copyOf(utteranceBuf, utteranceLen) : null;
                            inSpeechEnergy = false;
                            voicedFrames = 0;
                            silentFrames = 0;
                            utteranceLen = 0;
                            if (rescueClip != null) {
                                listener.onMissedSpeech(rescueClip);
                            }
                        }
                    }

                    // 5. Feed streaming SEDA recognizer
                    float[] chunk = (n == feed.length) ? feed : Arrays.copyOf(feed, n);
                    stream.acceptWaveform(chunk, SAMPLE_RATE);
                    while (recognizer.isReady(stream)) {
                        recognizer.decode(stream);
                    }

                    String text = recognizer.getResult(stream).getText().trim();
                    if (!text.isEmpty()) {
                        sedaHeardTextInBurst = true;
                    }
                    if (!text.equals(lastText)) {
                        lastTextChangeMs = now;
                    }

                    boolean endpoint = recognizer.isEndpoint(stream)
                            || (!text.isEmpty() && now - lastTextChangeMs >= 850);

                    if (!text.isEmpty() && !text.equals(lastText)) {
                        boolean consumed = listener.onPartial(text);
                        if (consumed) {
                            recognizer.reset(stream);
                            lastText = "";
                            lastTextChangeMs = now;
                            inSpeechEnergy = false;
                            voicedFrames = 0;
                            silentFrames = 0;
                            utteranceLen = 0;
                            continue;
                        }
                        lastText = text;
                    }

                    if (endpoint) {
                        if (!text.isEmpty()) {
                            listener.onFinal(text);
                        }
                        recognizer.reset(stream);
                        lastText = "";
                        lastTextChangeMs = now;
                        inSpeechEnergy = false;
                        voicedFrames = 0;
                        silentFrames = 0;
                        utteranceLen = 0;
                    }
                }
            } catch (Throwable e) {
                if (running.get() && !released.get()) {
                    Log.w(TAG, "Mic loop interrupted, recovering...", e);
                    listener.onError("Mikrofon yenileniyor...");
                    try { Thread.sleep(500); } catch (InterruptedException ie) {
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
                if (hwAgc != null) {
                    try { hwAgc.release(); } catch (Exception ignored) {}
                }
                if (stream != null) {
                    try { stream.release(); } catch (Exception ignored) {}
                }
            }
        }
    }
}
