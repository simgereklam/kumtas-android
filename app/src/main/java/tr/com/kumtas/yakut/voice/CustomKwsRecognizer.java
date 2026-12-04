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
 * via LiteRT 2.1.0 on a sliding 1-second (16,000 sample) audio window.
 *
 * Output logits/probabilities: [0: NONE, 1: DUR, 2: SUS, 3: DEVAM_ET, 4: YAKUT].
 */
public final class CustomKwsRecognizer implements AutoCloseable {
    private static final String TAG = "YakutCustomKWS";
    private static final String[] LABELS = {"", "dur", "sus", "devam_et", "yakut"};

    private Interpreter interpreter;
    private String loadError = "";

    private final float[][] mel = new float[64][257];
    private final double[] re = new double[512];
    private final double[] im = new double[512];
    private final double[] win = new double[400];
    private final float[][][][] input = new float[1][98][64][1];
    private final float[][] output = new float[1][5];

    private static double hz(double m) {
        return 700.0 * Math.expm1(m * Math.log(10.0) / 2595.0);
    }

    public CustomKwsRecognizer(AssetManager assets, String assetPath) {
        for (int i = 0; i < 400; i++) {
            win[i] = 0.5 - 0.5 * Math.cos(2.0 * Math.PI * i / 399.0);
        }
        double lo = 2595.0 * Math.log10(1.0 + 50.0 / 700.0);
        double hi = 2595.0 * Math.log10(1.0 + 7600.0 / 700.0);
        for (int m = 0; m < 64; m++) {
            double a = hz(lo + (hi - lo) * m / 65.0);
            double b = hz(lo + (hi - lo) * (m + 1) / 65.0);
            double c = hz(lo + (hi - lo) * (m + 2) / 65.0);
            for (int k = 0; k < 257; k++) {
                double f = k * 16000.0 / 512.0;
                mel[m][k] = (float) (Math.max(0.0, Math.min((f - a) / (b - a), (c - f) / (c - b))) * 2.0 / (c - a));
            }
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
            if (!Arrays.equals(inShape, new int[]{1, 98, 64, 1}) || !Arrays.equals(outShape, new int[]{1, 5})) {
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

    /**
     * Evaluates a 1-second (16,000-sample) float waveform in [-1, 1] and returns
     * the detected command label ("sus", "dur", "devam_et") or "" if below threshold.
     */
    public synchronized String detectCommand(float[] samples16k, boolean assistantSpeaking) {
        if (interpreter == null || samples16k == null || samples16k.length != 16000) return "";
        float maxDb = -Float.MAX_VALUE;
        for (int t = 0; t < 98; t++) {
            Arrays.fill(re, 0.0);
            Arrays.fill(im, 0.0);
            int base = t * 160;
            for (int i = 0; i < 400; i++) {
                re[i] = samples16k[base + i] * win[i];
            }
            fft();
            for (int m = 0; m < 64; m++) {
                double p = 0.0;
                for (int k = 0; k < 257; k++) {
                    p += (re[k] * re[k] + im[k] * im[k]) * mel[m][k];
                }
                float db = (float) (10.0 * Math.log10(Math.max(p, 1e-10)));
                input[0][t][m][0] = db;
                if (db > maxDb) maxDb = db;
            }
        }
        for (int t = 0; t < 98; t++) {
            for (int m = 0; m < 64; m++) {
                input[0][t][m][0] = Math.max(-2f, Math.min(2f, (Math.max(-60f, input[0][t][m][0] - maxDb) + 30f) / 15f));
            }
        }
        interpreter.run(input, output);
        float[] scores = output[0];

        int best = 0;
        for (int i = 1; i < scores.length; i++) {
            if (scores[i] > scores[best]) best = i;
        }
        if (best == 0 || best == 4) return ""; // ignore NONE and bare YAKUT wake word

        // Sensitive threshold for SUS (index 2) and DUR (index 1) during playback
        float threshold;
        if (best == 2) { // SUS
            threshold = assistantSpeaking ? 0.55f : 0.68f;
        } else if (best == 1) { // DUR
            threshold = assistantSpeaking ? 0.70f : 0.80f;
        } else { // DEVAM_ET (index 3)
            threshold = 0.78f;
        }

        if (scores[best] >= threshold) {
            Log.i(TAG, "Detected [" + LABELS[best] + "] score=" + String.format("%.2f", scores[best]));
            return LABELS[best];
        }
        return "";
    }

    private void fft() {
        for (int i = 1, j = 0; i < 512; i++) {
            int bit = 256;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                double t = re[i];
                re[i] = re[j];
                re[j] = t;
            }
        }
        for (int len = 2; len <= 512; len <<= 1) {
            double angle = -2.0 * Math.PI / len;
            double cr = Math.cos(angle);
            double ci = Math.sin(angle);
            for (int i = 0; i < 512; i += len) {
                double wr = 1.0;
                double wi = 0.0;
                for (int j = 0; j < len / 2; j++) {
                    int u = i + j;
                    int v = u + len / 2;
                    double x = re[v] * wr - im[v] * wi;
                    double y = re[v] * wi + im[v] * wr;
                    re[v] = re[u] - x;
                    im[v] = im[u] - y;
                    re[u] += x;
                    im[u] += y;
                    double w = wr * cr - wi * ci;
                    wi = wr * ci + wi * cr;
                    wr = w;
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
