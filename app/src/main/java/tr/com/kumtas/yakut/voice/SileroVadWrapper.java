package tr.com.kumtas.yakut.voice;

import android.content.Context;
import android.util.Log;

import com.konovalov.vad.silero.Vad;
import com.konovalov.vad.silero.VadSilero;
import com.konovalov.vad.silero.config.FrameSize;
import com.konovalov.vad.silero.config.Mode;
import com.konovalov.vad.silero.config.SampleRate;

import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Ready-made neural Silero VAD wrapper (com.github.gkonovalov.android-vad:silero).
 *
 * Buffers 10ms (160-sample @ 16 kHz) audio frames into exact 512-sample (32ms) chunks
 * and runs ONNX Silero VAD on a dedicated background thread so the 10ms AEC3 audio thread
 * never blocks or jitters.
 */
public final class SileroVadWrapper implements AutoCloseable {
    private static final String TAG = "YakutSileroVAD";
    private static final int SILERO_FRAME = 512; // 32ms @ 16 kHz

    private final Context appContext;
    private final Mode vadMode;
    private final int speechDurationMs;
    private final int silenceDurationMs;
    private final ExecutorService executor;
    private final ArrayBlockingQueue<float[]> queue = new ArrayBlockingQueue<>(8);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean pendingReset = new AtomicBoolean(false);

    private final float[] accum = new float[SILERO_FRAME];
    private int accumLen = 0;

    private volatile VadSilero vad;
    private volatile boolean ready = false;
    private volatile boolean speechActive = false;
    private volatile String status = "yükleniyor";

    public SileroVadWrapper(Context context) {
        this(context, Mode.AGGRESSIVE, 90, 380, "Yakut-SileroVAD");
    }

    public SileroVadWrapper(Context context, Mode mode, int speechDurationMs, int silenceDurationMs, String threadName) {
        this.appContext = context.getApplicationContext();
        this.vadMode = mode;
        this.speechDurationMs = speechDurationMs;
        this.silenceDurationMs = silenceDurationMs;
        this.executor = Executors.newSingleThreadExecutor(r -> new Thread(r, threadName));
        executor.execute(this::initAndRunLoop);
    }

    public boolean isReady() {
        return ready && !closed.get();
    }

    public boolean isSpeechActive() {
        return speechActive;
    }

    public String getStatus() {
        return status;
    }

    public void resetState() {
        accumLen = 0;
        speechActive = false;
        queue.clear();
        pendingReset.set(true);
    }

    /**
     * Non-blocking feed from the 10ms audio loop (expects float samples in [-1, 1] @ 16 kHz).
     */
    public void feedSamples(float[] samples, int len) {
        if (!ready || closed.get() || samples == null || len <= 0) return;
        int pos = 0;
        while (pos < len) {
            int copy = Math.min(SILERO_FRAME - accumLen, len - pos);
            for (int i = 0; i < copy; i++) {
                accum[accumLen + i] = Math.max(-1f, Math.min(1f, 2f * samples[pos + i]));
            }
            accumLen += copy;
            pos += copy;
            if (accumLen >= SILERO_FRAME) {
                float[] chunk = Arrays.copyOf(accum, SILERO_FRAME);
                accumLen = 0;
                if (!queue.offer(chunk)) {
                    queue.poll();
                    queue.offer(chunk);
                }
            }
        }
    }

    private void initAndRunLoop() {
        try {
            vad = Vad.builder()
                    .setContext(appContext)
                    .setSampleRate(SampleRate.SAMPLE_RATE_16K)
                    .setFrameSize(FrameSize.FRAME_SIZE_512)
                    .setMode(vadMode)
                    .setSpeechDurationMs(speechDurationMs)
                    .setSilenceDurationMs(silenceDurationMs)
                    .build();
            ready = true;
            status = "ON";
            Log.i(TAG, "Silero VAD initialized cleanly (16kHz, 512, " + vadMode + ", speech=" + speechDurationMs + "ms, silence=" + silenceDurationMs + "ms)");
        } catch (Throwable t) {
            ready = false;
            status = "OFF";
            Log.e(TAG, "Silero VAD init failed: " + t.getMessage(), t);
            return;
        }

        final float[] silenceChunk = new float[SILERO_FRAME];
        while (!closed.get()) {
            try {
                float[] chunk = queue.take();
                if (closed.get()) break;
                VadSilero localVad = vad;
                if (localVad != null) {
                    if (pendingReset.compareAndSet(true, false)) {
                        for (int i = 0; i < 24; i++) {
                            localVad.isSpeech(silenceChunk);
                        }
                        speechActive = false;
                    }
                    speechActive = localVad.isSpeech(chunk);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable t) {
                ready = false;
                status = "OFF";
                Log.w(TAG, "Silero VAD frame error: " + t.getMessage());
                break;
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        ready = false;
        speechActive = false;
        queue.clear();
        executor.shutdownNow();
        VadSilero localVad = vad;
        vad = null;
        if (localVad != null) {
            try {
                localVad.close();
            } catch (Throwable ignored) {}
        }
    }
}
