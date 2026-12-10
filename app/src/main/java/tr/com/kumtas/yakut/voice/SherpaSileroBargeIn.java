package tr.com.kumtas.yakut.voice;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import com.k2fsa.sherpa.onnx.SileroVadModelConfig;
import com.k2fsa.sherpa.onnx.Vad;
import com.k2fsa.sherpa.onnx.VadModelConfig;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Neural Silero VAD Barge-In Detector using bundled sherpa-onnx static ONNX runtime + silero_vad.onnx (643 KB).
 *
 * Processes 32 ms (512-sample @ 16 kHz) post-AEC frames on a dedicated thread (<0.5 ms per frame)
 * and fires onNaturalBargeIn() within ~160 ms whenever the user starts speaking ANY Turkish word
 * ("Yakut", "Dur", "Sus", "Kurumsal", or directly asking a new question mid-sentence!).
 */
public final class SherpaSileroBargeIn implements AutoCloseable {
    private static final String TAG = "YakutSherpaVAD";
    private static final int SAMPLE_RATE = 16000;
    private static final int WINDOW_SAMPLES = 512; // 32.0 ms @ 16 kHz
    private static final String MODEL_ASSET_PATH = "vad/silero_vad.onnx";

    public interface Callback {
        void onNaturalBargeIn(float vadProb, long speechOnsetMs, long detectedMs);
    }

    private static final class VadWindow {
        final float[] samples512;
        final float cleanRms;
        final boolean speakingNow;
        final boolean aecProtected;
        final float minRmsOverride;

        VadWindow(float[] samples512, float cleanRms, boolean speakingNow, boolean aecProtected, float minRmsOverride) {
            this.samples512 = samples512;
            this.cleanRms = cleanRms;
            this.speakingNow = speakingNow;
            this.aecProtected = aecProtected;
            this.minRmsOverride = minRmsOverride;
        }
    }

    private final Context appContext;
    private final Callback callback;
    private final NaturalBargeInTracker tracker = new NaturalBargeInTracker();
    private final AudioConditioner conditioner = new AudioConditioner();
    private final ArrayBlockingQueue<VadWindow> queue = new ArrayBlockingQueue<>(32);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean enabled = new AtomicBoolean(true);
    private final AtomicBoolean pendingReset = new AtomicBoolean(false);

    // Accumulator touched only from audio thread
    private final float[] accum512 = new float[WINDOW_SAMPLES];
    private int accumPos = 0;

    private volatile boolean ready = false;
    private volatile float lastVadProb = 0f;
    private final Thread workerThread;

    public SherpaSileroBargeIn(Context context, Callback callback) {
        this.appContext = context.getApplicationContext();
        this.callback = callback;
        this.workerThread = new Thread(this::runWorker, "Yakut-SherpaBargeVAD");
        this.workerThread.setPriority(Thread.NORM_PRIORITY + 1);
        this.workerThread.start();
    }

    public boolean isReady() {
        return ready && !closed.get();
    }

    public boolean isEnabled() {
        return enabled.get();
    }

    public void setEnabled(boolean isEnabled) {
        enabled.set(isEnabled);
        if (!isEnabled) {
            queue.clear();
            pendingReset.set(true);
            lastVadProb = 0f;
        }
    }

    public float getLastVadProb() {
        return lastVadProb;
    }

    public void resetState() {
        accumPos = 0;
        tracker.reset();
        queue.clear();
        pendingReset.set(true);
        lastVadProb = 0f;
    }

    public void offerFrame10ms(float[] clean160, boolean speakingNow, boolean aecProtected, float minRmsOverride) {
        if (closed.get() || !ready || clean160 == null || clean160.length == 0) {
            return;
        }
        int srcPos = 0;
        while (srcPos < clean160.length) {
            int copy = Math.min(WINDOW_SAMPLES - accumPos, clean160.length - srcPos);
            System.arraycopy(clean160, srcPos, accum512, accumPos, copy);
            accumPos += copy;
            srcPos += copy;

            if (accumPos >= WINDOW_SAMPLES) {
                float[] win = new float[WINDOW_SAMPLES];
                double sumSq = 0.0;
                for (int i = 0; i < WINDOW_SAMPLES; i++) {
                    float v = accum512[i];
                    win[i] = v;
                    sumSq += (double) v * (double) v;
                }
                float rms = (float) Math.sqrt(sumSq / WINDOW_SAMPLES);
                accumPos = 0;

                VadWindow item = new VadWindow(win, rms, speakingNow, aecProtected, minRmsOverride);
                if (!queue.offer(item)) {
                    queue.poll();
                    queue.offer(item);
                }
            }
        }
    }

    private void runWorker() {
        Vad vad = null;
        try {
            SileroVadModelConfig silero = new SileroVadModelConfig();
            silero.setModel(MODEL_ASSET_PATH);
            silero.setThreshold(NaturalBargeInTracker.DEFAULT_PROB_THRESHOLD);
            silero.setMinSilenceDuration(0.25f);
            silero.setMinSpeechDuration(0.16f);
            silero.setWindowSize(WINDOW_SAMPLES);
            silero.setMaxSpeechDuration(8.0f);

            VadModelConfig cfg = new VadModelConfig();
            cfg.setSileroVadModelConfig(silero);
            cfg.setSampleRate(SAMPLE_RATE);
            cfg.setNumThreads(1);
            cfg.setProvider("cpu");
            cfg.setDebug(false);

            vad = new Vad(appContext.getAssets(), cfg);
            if (closed.get()) return;

            ready = true;
            Log.i(TAG, "Sherpa Silero VAD barge-in ready (16kHz, 512-sample / 32ms window).");

            while (!closed.get()) {
                if (pendingReset.compareAndSet(true, false)) {
                    vad.reset();
                    tracker.reset();
                    conditioner.reset();
                    lastVadProb = 0f;
                }

                VadWindow win = queue.poll(35, TimeUnit.MILLISECONDS);
                if (win == null) continue;

                float prob;
                if (win.cleanRms < 0.0005f) {
                    prob = 0f;
                } else {
                    float[] conditioned = conditioner.process(win.samples512, win.speakingNow, 1.0f);
                    prob = vad.compute(conditioned);
                    if (Float.isNaN(prob) || prob < 0f) prob = 0f;
                    else if (prob > 1f) prob = 1f;
                }

                lastVadProb = prob;
                if (!enabled.get()) continue;

                long now = SystemClock.elapsedRealtime();
                NaturalBargeInTracker.Decision dec = tracker.evaluateFrame(
                        prob, win.cleanRms, win.speakingNow, win.aecProtected, win.minRmsOverride, now
                );
                if (dec.triggered) {
                    callback.onNaturalBargeIn(dec.vadProb, dec.speechOnsetMs, now);
                    vad.reset();
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            ready = false;
            Log.e(TAG, "SherpaSileroBargeIn error: " + t.getMessage(), t);
        } finally {
            ready = false;
            if (vad != null) {
                try { vad.release(); } catch (Throwable ignored) {}
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        ready = false;
        queue.clear();
        workerThread.interrupt();
        try {
            workerThread.join(1200);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
