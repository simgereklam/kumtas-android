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

/** Local Turkish speech recognition for Yakut. */
public final class SedaTurkishRecognizer implements AutoCloseable {
    private static final String TAG = "YakutSedaONNX";
    private static final int SAMPLE_RATE = 16000;
    private static final String ASSET_DIR = "seda-tr";
    // Flush the 1.28 second encoder chunk and its right context.
    private static final float[] TAIL_SILENCE_16K = new float[(int) (SAMPLE_RATE * 1.5f)];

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
            modelConfig.setNumThreads(2);
            modelConfig.setProvider("cpu");
            modelConfig.setDebug(false);

            OnlineRecognizerConfig config = new OnlineRecognizerConfig();
            config.setModelConfig(modelConfig);
            config.setEnableEndpoint(false);
            config.setDecodingMethod("modified_beam_search");
            config.setMaxActivePaths(4);
            config.getLmConfig().setModel(ASSET_DIR + "/rnnlm.int8.onnx");
            config.getLmConfig().setScale(0.6f);

            OnlineRecognizer rec = new OnlineRecognizer(appContext.getAssets(), config);
            if (closed.get()) {
                rec.release();
                return;
            }
            this.recognizer = rec;
            this.ready = true;
            this.status = "ON";
            Log.i(TAG, "Seda v0.2 (c64, sherpa-onnx) initialized cleanly @ 16 kHz");
        } catch (Throwable t) {
            this.ready = false;
            this.status = "OFF";
            Log.e(TAG, "Seda ONNX init failed: " + t.getMessage(), t);
        }
    }

    /** Apply the gain used in the Pipecat microphone trial. */
    public static float[] normalizeForSeda(float[] samples16k) {
        if (samples16k == null) return new float[0];
        float[] out = new float[samples16k.length];
        for (int i = 0; i < samples16k.length; i++) {
            float v = samples16k[i] * 2.0f;
            if (v > 1.0f) v = 1.0f;
            else if (v < -1.0f) v = -1.0f;
            out[i] = v;
        }
        return out;
    }

    /**
     * Transcribes a 16 kHz mono float[-1, 1] clip completely offline using Seda v0.2.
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
