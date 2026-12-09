package tr.com.kumtas.yakut.voice;

import android.content.res.AssetManager;
import android.util.Log;

import org.tensorflow.lite.Interpreter;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Runs the custom-trained Turkish command CNN model ({@code models/kws_tr_commands.tflite})
 * via LiteRT 2.1.0 on a sliding 1-second (98 x 64 log-mel) audio window.
 *
 * Uses incremental per-frame FFT (10ms hop), precomputed FFT twiddle tables, and sparse
 * mel filter bounds (~150x faster than recomputing all 98 frames every 100ms) so audio
 * playback is never starved by KWS CPU spikes.
 *
 * Output probabilities: [0: NONE, 1: DUR, 2: SUS, 3: DEVAM_ET, 4: YAKUT].
 */
public final class CustomKwsRecognizer implements AutoCloseable {
    private static final String TAG = "YakutCustomKWS";
    private static final String[] LABELS = {"", "dur", "sus", "devam_et", "yakut"};
    private static final int NUM_FRAMES = 98;
    private static final int NUM_MELS = 64;
    private static final int FFT_SIZE = 512;
    private static final int FRAME_LEN = 400;
    private static final int HOP_LEN = 160;

    private Interpreter interpreter;
    private String loadError = "";

    private final float[][] mel = new float[NUM_MELS][257];
    private final int[] melStart = new int[NUM_MELS];
    private final int[] melEnd = new int[NUM_MELS];
    private final float[] win = new float[FRAME_LEN];
    private final int[] bitRev = new int[FFT_SIZE];
    private final float[] fftCos = new float[FFT_SIZE / 2];
    private final float[] fftSin = new float[FFT_SIZE / 2];

    private final float[] re = new float[FFT_SIZE];
    private final float[] im = new float[FFT_SIZE];
    private final float[] power = new float[257];

    // Incremental 98-frame log-mel ring buffer + hop accumulator
    private final float[][] melRing = new float[NUM_FRAMES][NUM_MELS];
    private int melRingWrite = 0;
    private int melRingCount = 0;
    private final float[] pcmAcc = new float[2048];
    private int pcmAccLen = 0;

    private final float[][][][] input = new float[1][NUM_FRAMES][NUM_MELS][1];
    private final float[][] output = new float[1][5];

    private int streakClass = 0;
    private int streakCount = 0;
    private volatile String lastScoreSummary = "KWS: hazır";

    public String getLastScoreSummary() {
        return lastScoreSummary;
    }

    private static double hz(double m) {
        return 700.0 * Math.expm1(m * Math.log(10.0) / 2595.0);
    }

    public CustomKwsRecognizer(AssetManager assets, String assetPath) {
        for (int i = 0; i < FRAME_LEN; i++) {
            win[i] = (float) (0.5 - 0.5 * Math.cos(2.0 * Math.PI * i / 399.0));
        }
        // Precompute bit-reversal & twiddle factors for 512-point radix-2 FFT
        for (int i = 0; i < FFT_SIZE; i++) {
            int j = 0;
            for (int bit = 0; bit < 9; bit++) {
                j = (j << 1) | ((i >> bit) & 1);
            }
            bitRev[i] = j;
        }
        for (int i = 0; i < FFT_SIZE / 2; i++) {
            double angle = -2.0 * Math.PI * i / FFT_SIZE;
            fftCos[i] = (float) Math.cos(angle);
            fftSin[i] = (float) Math.sin(angle);
        }

        double lo = 2595.0 * Math.log10(1.0 + 50.0 / 700.0);
        double hi = 2595.0 * Math.log10(1.0 + 7600.0 / 700.0);
        for (int m = 0; m < NUM_MELS; m++) {
            double a = hz(lo + (hi - lo) * m / 65.0);
            double b = hz(lo + (hi - lo) * (m + 1) / 65.0);
            double c = hz(lo + (hi - lo) * (m + 2) / 65.0);
            int firstNz = 257;
            int lastNz = -1;
            for (int k = 0; k < 257; k++) {
                double f = k * 16000.0 / 512.0;
                float w = (float) (Math.max(0.0, Math.min((f - a) / (b - a), (c - f) / (c - b))) * 2.0 / (c - a));
                mel[m][k] = w;
                if (w > 0f) {
                    if (k < firstNz) firstNz = k;
                    lastNz = k;
                }
            }
            melStart[m] = firstNz <= lastNz ? firstNz : 0;
            melEnd[m] = firstNz <= lastNz ? lastNz : -1;
        }

        try (InputStream in = assets.open(assetPath); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            byte[] bytes = out.toByteArray();
            ByteBuffer direct = ByteBuffer.allocateDirect(bytes.length).order(ByteOrder.nativeOrder());
            direct.put(bytes).rewind();
            interpreter = new Interpreter(direct, new Interpreter.Options().setNumThreads(1));
            int[] inShape = interpreter.getInputTensor(0).shape();
            int[] outShape = interpreter.getOutputTensor(0).shape();
            if (!Arrays.equals(inShape, new int[]{1, NUM_FRAMES, NUM_MELS, 1}) || !Arrays.equals(outShape, new int[]{1, 5})) {
                loadError = "Unexpected tensor shapes: " + Arrays.toString(inShape) + " / " + Arrays.toString(outShape);
                interpreter.close();
                interpreter = null;
            } else {
                Log.i(TAG, "Custom Turkish KWS model loaded cleanly via LiteRT 2.1.0");
            }
        } catch (Throwable t) {
            loadError = t.toString();
            Log.e(TAG, "Custom KWS load failed: " + loadError, t);
            interpreter = null;
        }
    }

    public boolean isReady() {
        return interpreter != null;
    }

    public String getLoadError() {
        return loadError;
    }

    public synchronized void resetState() {
        melRingWrite = 0;
        melRingCount = 0;
        pcmAccLen = 0;
        streakClass = 0;
        streakCount = 0;
    }

    /**
     * Clears only the multi-frame streak without wiping the rolling 1-second mel window,
     * so KWS stays immediately responsive across play/pause transitions with zero 1-second blind gap.
     */
    public synchronized void clearStreak() {
        streakClass = 0;
        streakCount = 0;
    }

    /**
     * Incrementally ingests a 16 kHz audio chunk (e.g. 512 samples / 32ms) and computes
     * only the newly completed 10ms mel-spectrogram frames (~3 FFTs per 32ms chunk).
     */
    public synchronized void feedSamples(float[] chunk, int len) {
        if (interpreter == null || chunk == null || len <= 0) return;
        int srcPos = 0;
        while (srcPos < len) {
            int space = pcmAcc.length - pcmAccLen;
            int copy = Math.min(space, len - srcPos);
            System.arraycopy(chunk, srcPos, pcmAcc, pcmAccLen, copy);
            pcmAccLen += copy;
            srcPos += copy;

            while (pcmAccLen >= FRAME_LEN) {
                computeMelFrame(pcmAcc, 0, melRing[melRingWrite]);
                melRingWrite = (melRingWrite + 1) % NUM_FRAMES;
                if (melRingCount < NUM_FRAMES) melRingCount++;
                int rem = pcmAccLen - HOP_LEN;
                System.arraycopy(pcmAcc, HOP_LEN, pcmAcc, 0, rem);
                pcmAccLen = rem;
            }
        }
    }

    public synchronized boolean hasFullWindow() {
        return melRingCount >= NUM_FRAMES;
    }

    /**
     * Runs inference on the current 98-frame sliding mel window accumulated via {@link #feedSamples}.
     * Enforces an explicit RMS energy gate before normalizing {@code row[m] - maxDb} so silence,
     * room noise, and quiet speaker echo never trigger false positives.
     */
    public synchronized String detectCurrentWindow(
            boolean assistantSpeaking,
            boolean assistantPaused,
            float recentRms,
            float minRms
    ) {
        return detectCurrentWindow(assistantSpeaking, assistantPaused, false, recentRms, minRms);
    }

    public synchronized String detectCurrentWindow(
            boolean assistantSpeaking,
            boolean assistantPaused,
            boolean wakeWordStandby,
            float recentRms,
            float minRms
    ) {
        if (interpreter == null || melRingCount < NUM_FRAMES) return "";
        if (!assistantSpeaking && !assistantPaused && !wakeWordStandby) {
            streakClass = 0;
            streakCount = 0;
            return "";
        }
        if (recentRms < minRms) {
            streakClass = 0;
            streakCount = 0;
            return "";
        }

        float maxDb = -Float.MAX_VALUE;
        for (int t = 0; t < NUM_FRAMES; t++) {
            float[] row = melRing[(melRingWrite + t) % NUM_FRAMES];
            for (int m = 0; m < NUM_MELS; m++) {
                float db = row[m];
                if (db > maxDb) maxDb = db;
            }
        }
        if (maxDb < -44f) {
            streakClass = 0;
            streakCount = 0;
            return "";
        }
        for (int t = 0; t < NUM_FRAMES; t++) {
            float[] row = melRing[(melRingWrite + t) % NUM_FRAMES];
            float[][] outFrame = input[0][t];
            for (int m = 0; m < NUM_MELS; m++) {
                float norm = (Math.max(-60f, row[m] - maxDb) + 30f) / 15f;
                outFrame[m][0] = Math.max(-2f, Math.min(2f, norm));
            }
        }
        return runAndDecide(assistantSpeaking, assistantPaused, wakeWordStandby);
    }

    /**
     * Standalone evaluation of a full 1-second (16,000-sample) float waveform in [-1, 1].
     */
    public synchronized String detectCommand(float[] samples16k, boolean assistantSpeaking, boolean assistantPaused) {
        if (interpreter == null || samples16k == null || samples16k.length != 16000) return "";
        if (!assistantSpeaking && !assistantPaused) {
            streakClass = 0;
            streakCount = 0;
            return "";
        }
        double sumSq = 0;
        for (float s : samples16k) sumSq += s * s;
        float rms = (float) Math.sqrt(sumSq / samples16k.length);
        float minRms = assistantSpeaking ? 0.012f : 0.006f;
        if (rms < minRms) {
            streakClass = 0;
            streakCount = 0;
            return "";
        }

        float maxDb = -Float.MAX_VALUE;
        for (int t = 0; t < NUM_FRAMES; t++) {
            computeMelFrame(samples16k, t * HOP_LEN, melRing[t]);
            for (int m = 0; m < NUM_MELS; m++) {
                if (melRing[t][m] > maxDb) maxDb = melRing[t][m];
            }
        }
        if (maxDb < -44f) {
            streakClass = 0;
            streakCount = 0;
            return "";
        }
        for (int t = 0; t < NUM_FRAMES; t++) {
            float[] row = melRing[t];
            float[][] outFrame = input[0][t];
            for (int m = 0; m < NUM_MELS; m++) {
                float norm = (Math.max(-60f, row[m] - maxDb) + 30f) / 15f;
                outFrame[m][0] = Math.max(-2f, Math.min(2f, norm));
            }
        }
        return runAndDecide(assistantSpeaking, assistantPaused, false);
    }

    /** Center an echo-cancelled command clip in the one-second training window. */
    public synchronized String detectPlaybackStop(float[] clip) {
        if (!isReady() || clip.length == 0) return "";
        float[] window = new float[16000];
        int count = Math.min(window.length, clip.length);
        int start = (clip.length - count) / 2;
        int offset = (window.length - count) / 2;
        float peak = 0f;
        for (int i = 0; i < count; i++) peak = Math.max(peak, Math.abs(clip[start + i]));
        if (peak == 0f) return "";
        float gain = Math.min(12f, 0.8f / peak);
        for (int i = 0; i < count; i++) window[offset + i] = clip[start + i] * gain;
        clearStreak();
        return detectCommand(window, true, false);
    }

    private String runAndDecide(boolean assistantSpeaking, boolean assistantPaused, boolean wakeWordStandby) {
        interpreter.run(input, output);
        float[] scores = output[0];
        lastScoreSummary = wakeWordStandby
                ? String.format(java.util.Locale.US, "ykt:%.2f dur:%.2f dvm:%.2f", scores[4], scores[1], scores[3])
                : String.format(java.util.Locale.US, "dur:%.2f sus:%.2f dvm:%.2f", scores[1], scores[2], scores[3]);

        // Context-filtered decision: never let an invalid class (e.g. dvm:0.85 during playback)
        // mask valid commands or cause false self-resumes!
        if (assistantSpeaking) {
            int bestStop = (scores[1] >= scores[2]) ? 1 : 2;
            float score = scores[bestStop];
            if (score <= scores[0]) {
                streakClass = 0;
                streakCount = 0;
                return "";
            }
            if (score >= 0.84f) {
                resetState();
                Log.i(TAG, "Detected playback strong [" + LABELS[bestStop] + "] score=" + String.format("%.2f", score));
                return LABELS[bestStop];
            }
            if (score >= 0.66f) {
                if (streakClass == bestStop) {
                    streakCount++;
                } else {
                    streakClass = bestStop;
                    streakCount = 1;
                }
                if (streakCount >= 2) {
                    resetState();
                    Log.i(TAG, "Detected playback confirmed [" + LABELS[bestStop] + "] score=" + String.format("%.2f", score));
                    return LABELS[bestStop];
                }
                return "";
            }
            streakClass = 0;
            streakCount = 0;
            return "";
        }

        if (assistantPaused) {
            float dvm = scores[3];
            if (dvm <= scores[0]) {
                streakClass = 0;
                streakCount = 0;
                return "";
            }
            if (dvm >= 0.90f) {
                resetState();
                Log.i(TAG, "Detected strong [devam_et] score=" + String.format("%.2f", dvm));
                return LABELS[3];
            }
            if (dvm >= 0.76f) {
                if (streakClass == 3) {
                    streakCount++;
                } else {
                    streakClass = 3;
                    streakCount = 1;
                }
                if (streakCount >= 2) {
                    resetState();
                    Log.i(TAG, "Detected confirmed [devam_et] score=" + String.format("%.2f", dvm));
                    return LABELS[3];
                }
                return "";
            }
            streakClass = 0;
            streakCount = 0;
            return "";
        }

        if (wakeWordStandby) {
            float ykt = scores[4];
            if (ykt <= scores[0]) {
                streakClass = 0;
                streakCount = 0;
                return "";
            }
            if (ykt >= 0.86f) {
                resetState();
                Log.i(TAG, "Detected strong wake-word [yakut] score=" + String.format("%.2f", ykt));
                return LABELS[4];
            }
            if (ykt >= 0.70f) {
                if (streakClass == 4) {
                    streakCount++;
                } else {
                    streakClass = 4;
                    streakCount = 1;
                }
                if (streakCount >= 2) {
                    resetState();
                    Log.i(TAG, "Detected confirmed wake-word [yakut] score=" + String.format("%.2f", ykt));
                    return LABELS[4];
                }
                return "";
            }
        }
        streakClass = 0;
        streakCount = 0;
        return "";
    }

    private void computeMelFrame(float[] samples, int base, float[] outMelDb) {
        Arrays.fill(re, 0f);
        Arrays.fill(im, 0f);
        for (int i = 0; i < FRAME_LEN; i++) {
            re[bitRev[i]] = samples[base + i] * win[i];
        }
        fftPreReversed();
        for (int k = 0; k < 257; k++) {
            power[k] = re[k] * re[k] + im[k] * im[k];
        }
        for (int m = 0; m < NUM_MELS; m++) {
            int start = melStart[m];
            int end = melEnd[m];
            float p = 0f;
            float[] weights = mel[m];
            for (int k = start; k <= end; k++) {
                p += power[k] * weights[k];
            }
            outMelDb[m] = (float) (10.0 * Math.log10(Math.max(p, 1e-10f)));
        }
    }

    private void fftPreReversed() {
        for (int len = 2; len <= FFT_SIZE; len <<= 1) {
            int half = len >> 1;
            int step = FFT_SIZE / len;
            for (int i = 0; i < FFT_SIZE; i += len) {
                for (int j = 0, tw = 0; j < half; j++, tw += step) {
                    int u = i + j;
                    int v = u + half;
                    float wr = fftCos[tw];
                    float wi = fftSin[tw];
                    float x = re[v] * wr - im[v] * wi;
                    float y = re[v] * wi + im[v] * wr;
                    re[v] = re[u] - x;
                    im[v] = im[u] - y;
                    re[u] += x;
                    im[u] += y;
                }
            }
        }
    }

    @Override
    public synchronized void close() {
        if (interpreter != null) {
            try { interpreter.close(); } catch (Exception ignored) {}
            interpreter = null;
        }
    }
}
