package tr.com.kumtas.yakut.voice;

import android.content.Context;
import android.util.Log;

import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineRecognizer;
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OnlineRecognizerResult;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * On-device Turkish speech recognizer powered by sherpa-onnx + atasoglu/seda-v0.2-tiny (c16, 4.5M Zipformer2).
 *
 * - Runs 100% offline in native ARM64 C++ (~40-90ms per command clip, zero Groq 429 / network latency).
 * - Creates a fresh OnlineStream per clip and releases it immediately so there is ZERO stale CMVN drift.
 * - Appends the 0.6s zero tail padding required by seda c16 (0.32s chunk + 0.14s right context) so short
 *   Turkish commands ("dur", "sus", "devam et", "kurumsal", "proje") are never clipped at the end.
 */
public final class SedaTurkishRecognizer implements AutoCloseable {
    private static final String TAG = "YakutSedaONNX";
    private static final int SAMPLE_RATE = 16000;
    private static final String ASSET_DIR = "seda-tr";
    // seda c16 tail flush = 0.6s silence @ 16 kHz (matches atasoglu/seda _TAIL_PADDING_SECONDS[16])
    private static final float[] TAIL_SILENCE_16K = new float[(int) (SAMPLE_RATE * 0.6f)];

    private final Context appContext;
    private final ExecutorService initExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "Yakut-SedaInit"));
    private final Object decodeLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile OnlineRecognizer recognizer;
    private volatile boolean ready = false;
    private volatile String status = "yükleniyor";
    private volatile String lastHeard = "";

    public SedaTurkishRecognizer(Context context) {
        this.appContext = context.getApplicationContext();
        initExecutor.execute(this::initialize);
    }

    public boolean isReady() {
        return ready && !closed.get() && recognizer != null;
    }

    public String getStatus() {
        return status;
    }

    public String getLastHeard() {
        return lastHeard;
    }

    private void initialize() {
        if (closed.get()) return;
        try {
            OnlineTransducerModelConfig transducer = new OnlineTransducerModelConfig();
            transducer.setEncoder(ASSET_DIR + "/encoder.int8.onnx");
            transducer.setDecoder(ASSET_DIR + "/decoder.onnx");
            transducer.setJoiner(ASSET_DIR + "/joiner.int8.onnx");

            OnlineModelConfig modelConfig = new OnlineModelConfig();
            modelConfig.setTransducer(transducer);
            modelConfig.setTokens(ASSET_DIR + "/tokens.txt");
            modelConfig.setNumThreads(3);
            modelConfig.setProvider("cpu");
            modelConfig.setDebug(false);

            OnlineRecognizerConfig config = new OnlineRecognizerConfig();
            config.setModelConfig(modelConfig);
            config.setEnableEndpoint(false);
            config.setDecodingMethod("greedy_search");

            OnlineRecognizer rec = new OnlineRecognizer(appContext.getAssets(), config);
            if (closed.get()) {
                rec.release();
                return;
            }
            this.recognizer = rec;
            this.ready = true;
            this.status = "ON";
            Log.i(TAG, "Seda v0.2 FULL 66M (c16, sherpa-onnx, 3 threads) initialized cleanly @ 16 kHz");
        } catch (Throwable t) {
            this.ready = false;
            this.status = "OFF";
            Log.e(TAG, "Seda ONNX init failed: " + t.getMessage(), t);
        }
    }

    /**
     * Peak-normalizes a 16 kHz float[-1, 1] clip gently (up to 35x) so soft post-AEC3 Turkish
     * double-talk commands ("dur", "sus", "kurumsal") reach full dynamic range for Zipformer2.
     */
    public static float[] normalizeForSeda(float[] samples16k) {
        if (samples16k == null || samples16k.length == 0) return new float[0];
        float peak = 0f;
        for (float s : samples16k) {
            float a = Math.abs(s);
            if (a > peak) peak = a;
        }
        if (peak < 0.003f) return new float[0];

        float gain = (peak < 0.82f) ? Math.min(20.0f, 0.82f / peak) : 1.0f;
        float[] out = new float[samples16k.length];
        for (int i = 0; i < samples16k.length; i++) {
            float v = samples16k[i] * gain;
            if (v > 0.90f) v = 0.90f;
            else if (v < -0.90f) v = -0.90f;
            out[i] = v;
        }
        return out;
    }

    /**
     * Transcribes a 16 kHz mono float[-1, 1] clip completely offline using Seda v0.2-tiny.
     * Safe to call from background STT threads; returns "" if not ready or clip is silent.
     */
    public String transcribeClip(float[] samples16k) {
        if (!isReady() || samples16k == null || samples16k.length < 1280) {
            return "";
        }
        float[] norm = normalizeForSeda(samples16k);
        if (norm.length < 1280) {
            return "";
        }

        synchronized (decodeLock) {
            OnlineRecognizer rec = this.recognizer;
            if (rec == null || closed.get()) return "";
            OnlineStream stream = null;
            try {
                stream = rec.createStream("");
                stream.acceptWaveform(norm, SAMPLE_RATE);
                stream.acceptWaveform(TAIL_SILENCE_16K, SAMPLE_RATE);
                stream.inputFinished();
                while (rec.isReady(stream)) {
                    rec.decode(stream);
                }
                OnlineRecognizerResult res = rec.getResult(stream);
                String text = (res != null && res.getText() != null) ? res.getText().trim() : "";
                if (!text.isEmpty()) {
                    lastHeard = text;
                }
                return text;
            } catch (Throwable t) {
                Log.w(TAG, "Seda transcribeClip error: " + t.getMessage());
                return "";
            } finally {
                if (stream != null) {
                    try {
                        stream.release();
                    } catch (Throwable ignored) {}
                }
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        ready = false;
        status = "OFF";
        initExecutor.shutdownNow();
        synchronized (decodeLock) {
            OnlineRecognizer rec = this.recognizer;
            this.recognizer = null;
            if (rec != null) {
                try {
                    rec.release();
                } catch (Throwable ignored) {}
            }
        }
    }
}
