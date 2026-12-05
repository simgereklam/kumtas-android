package tr.com.kumtas.yakut.voice;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Dedicated playback-only barge-in monitor.
 *
 * Active ONLY while {@link VoicePlayer} is speaking out of the loudspeaker:
 * 1. Captures clean 16 kHz mono audio from the main high-sensitivity VOICE_RECOGNITION mic.
 * 2. Compares live mic RMS against {@link VoicePlayer#getActiveSpeakerRms()} multiplied by an
 *    auto-calibrated echo coupling ratio so Emel's loud syllables never self-trigger, while
 *    inter-word pauses or near-field human speech ("dur" / "sus") trigger immediately.
 * 3. Runs our 33 KB LiteRT Turkish command CNN ({@code models/kws_tr_commands.tflite}) every 64ms
 *    when voice excess is detected (~120ms local stop with zero network latency).
 * 4. Also slices a fast 640ms audio clip for Whisper (/stop-stt) verification if KWS hasn't
 *    already stopped playback, so natural interruptions ("bekle", "konuşma", "yeter") also work.
 */
public final class PlaybackBargeInMonitor {
    private static final String TAG = "YakutBargeIn";
    private static final int SAMPLE_RATE = 16000;
    private static final int WINDOW_SAMPLES = 512; // 32ms
    private static final long STARTUP_HANDOFF_MS = 140L;
    private static final long CALIBRATION_GRACE_MS = 600L;

    public interface SpeakerRmsProvider {
        float getActiveSpeakerRms();
    }

    public interface Listener {
        void onMicLevel(float level01);
        void onDiagnostics(String diagLine);
        boolean onInstantStopDetected(String keyword);
        void onBargeInAudioClip(float[] samples16k);
    }

    private final Context appContext;
    private final SpeakerRmsProvider speakerRmsProvider;
    private final Listener listener;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> new Thread(() -> {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        } catch (Throwable ignored) {}
        r.run();
    }, "Yakut-BargeIn"));

    private final AtomicBoolean active = new AtomicBoolean(false);
    private final AtomicBoolean released = new AtomicBoolean(false);
    private final Object lifecycleLock = new Object();
    private CustomKwsRecognizer customKws;

    public PlaybackBargeInMonitor(Context context, SpeakerRmsProvider speakerRmsProvider, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.speakerRmsProvider = speakerRmsProvider;
        this.listener = listener;
        // Preload 33 KB LiteRT model on worker thread once at startup (~20ms).
        executor.execute(this::ensureKwsLoaded);
    }

    public boolean isKwsReady() {
        return customKws != null && customKws.isReady();
    }

    public void startMonitoring() {
        if (released.get()) return;
        if (active.compareAndSet(false, true)) {
            executor.execute(this::runCaptureLoop);
        }
    }

    /**
     * Stops AudioRecord immediately so Android SpeechRecognizer can reclaim the mic cleanly.
     */
    public void stopMonitoring() {
        active.set(false);
    }

    public void release() {
        released.set(true);
        active.set(false);
        executor.execute(() -> {
            if (customKws != null) {
                try { customKws.close(); } catch (Exception ignored) {}
                customKws = null;
            }
        });
        executor.shutdown();
    }

    private void ensureKwsLoaded() {
        if (customKws == null && !released.get()) {
            customKws = new CustomKwsRecognizer(appContext.getAssets(), "models/kws_tr_commands.tflite");
            Log.i(TAG, "Barge-in KWS ready=" + customKws.isReady() + " err=" + customKws.getLoadError());
        }
    }

    private void runCaptureLoop() {
        ensureKwsLoaded();
        // Wait briefly so Google RecognitionService fully releases the microphone before AudioRecord opens.
        long handoffEnd = SystemClock.elapsedRealtime() + STARTUP_HANDOFF_MS;
        while (active.get() && !released.get() && SystemClock.elapsedRealtime() < handoffEnd) {
            try { Thread.sleep(20); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        if (!active.get() || released.get()) return;

        AudioRecord mic = null;
        try {
            int minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(minBuf * 3, 16384);

            mic = new AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize
            );
            if (mic.getState() != AudioRecord.STATE_INITIALIZED) {
                listener.onDiagnostics("Barge-In: Mikrofon açılamadı");
                return;
            }

            if (customKws != null) {
                customKws.resetState();
            }

            mic.startRecording();
            if (mic.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                listener.onDiagnostics("Barge-In: Kayıt başlatılamadı");
                return;
            }

            short[] raw = new short[WINDOW_SAMPLES];
            float[] lin = new float[WINDOW_SAMPLES];
            float[] preRoll = new float[WINDOW_SAMPLES * 6]; // 192ms pre-roll
            int preWrite = 0;
            float[] clipBuf = new float[WINDOW_SAMPLES * 20]; // 640ms total barge-in clip
            int clipLen = 0;
            boolean capturingClip = false;

            // 8-frame (256ms) peak-hold history of speaker RMS to cover HAL + room acoustic reverb lag
            // so Emel's word endings NEVER false-trigger as a quiet gap.
            float[] spkHistory = new float[8];
            int spkHistWrite = 0;

            long startedAt = SystemClock.elapsedRealtime();
            long nextKwsMs = startedAt + 120L;
            long lastClipSentMs = 0L;
            long lastDiagMs = 0L;
            long lastMeterMs = 0L;

            // Peak echo coupling ratio (micRms / heldSpkRms) calibrated during the first 600ms of playback.
            float echoCoupling = 0.45f;
            float ambientFloor = 0.012f;
            float recentExcessPeak = 0f;
            int excessFrames = 0;
            int filled = 0;

            while (active.get() && !released.get()) {
                int n = mic.read(raw, filled, WINDOW_SAMPLES - filled);
                if (n <= 0) {
                    if (n < 0) break;
                    continue;
                }
                filled += n;
                if (filled < WINDOW_SAMPLES) continue;
                filled = 0;

                double sumSq = 0;
                for (int i = 0; i < WINDOW_SAMPLES; i++) {
                    float s = raw[i] / 32768f;
                    lin[i] = s;
                    sumSq += s * s;
                    preRoll[preWrite] = s;
                    preWrite = (preWrite + 1) % preRoll.length;
                }
                float micRms = (float) Math.sqrt(sumSq / WINDOW_SAMPLES);
                float spkRms = speakerRmsProvider.getActiveSpeakerRms();
                spkHistory[spkHistWrite] = spkRms;
                spkHistWrite = (spkHistWrite + 1) % spkHistory.length;
                float heldSpkRms = 0f;
                for (float h : spkHistory) {
                    if (h > heldSpkRms) heldSpkRms = h;
                }
                long now = SystemClock.elapsedRealtime();

                if (customKws != null && customKws.isReady()) {
                    customKws.feedSamples(lin, WINDOW_SAMPLES);
                }

                if (now - lastMeterMs >= 90) {
                    lastMeterMs = now;
                    listener.onMicLevel(Math.min(1.0f, micRms * 5.0f));
                }

                boolean pastGrace = (now - startedAt) >= CALIBRATION_GRACE_MS;

                // Expected loudspeaker echo at the mic including 256ms room/HAL reverb tail.
                float expectedEcho = Math.max(ambientFloor, heldSpkRms * echoCoupling);

                if (!pastGrace) {
                    // Learn true upper-envelope coupling ratio during first 600ms of Emel's voice.
                    if (heldSpkRms >= 0.04f) {
                        float ratio = Math.min(2.0f, Math.max(0.10f, micRms / heldSpkRms));
                        if (ratio > echoCoupling) {
                            echoCoupling = echoCoupling * 0.55f + ratio * 0.45f;
                        } else {
                            echoCoupling = echoCoupling * 0.94f + ratio * 0.06f;
                        }
                    } else if (micRms < 0.04f) {
                        ambientFloor = ambientFloor * 0.85f + micRms * 0.15f;
                    }
                    continue;
                }

                // True near-field human voice must clearly exceed loudspeaker + room reverb tail.
                boolean trueSilentGap = heldSpkRms < 0.015f;
                float voiceThresh = trueSilentGap
                        ? Math.max(0.032f, ambientFloor * 2.5f)
                        : Math.max(0.055f, expectedEcho * 1.85f);
                boolean voiceExcess = micRms >= voiceThresh;

                if (!voiceExcess && !capturingClip) {
                    excessFrames = 0;
                    if (heldSpkRms >= 0.05f) {
                        float ratio = Math.min(2.0f, Math.max(0.10f, micRms / heldSpkRms));
                        if (ratio > echoCoupling) {
                            echoCoupling = echoCoupling * 0.80f + ratio * 0.20f;
                        } else {
                            echoCoupling = echoCoupling * 0.99f + ratio * 0.01f;
                        }
                    } else if (micRms < 0.03f) {
                        ambientFloor = ambientFloor * 0.96f + micRms * 0.04f;
                        if (ambientFloor < 0.008f) ambientFloor = 0.008f;
                        if (ambientFloor > 0.030f) ambientFloor = 0.030f;
                    }
                } else {
                    recentExcessPeak = Math.max(micRms, recentExcessPeak * 0.84f);
                }

                if (now - lastDiagMs >= 250L) {
                    lastDiagMs = now;
                    String kwsInfo = customKws != null ? customKws.getLastScoreSummary() : "off";
                    listener.onDiagnostics(String.format(Locale.US,
                            "Konuşma | Mic:%.3f Echo:%.3f Spk:%.2f | %s",
                            micRms, expectedEcho, heldSpkRms, kwsInfo));
                }

                // 1. Instant local LiteRT Turkish command CNN (dur / sus) ONLY on clear voice excess
                if (customKws != null && customKws.isReady() && customKws.hasFullWindow()
                        && voiceExcess
                        && now >= nextKwsMs) {
                    nextKwsMs = now + 64L;
                    String cmd = customKws.detectCurrentWindow(true, false, micRms, voiceThresh);
                    if ("dur".equals(cmd) || "sus".equals(cmd)) {
                        if (listener.onInstantStopDetected(cmd)) {
                            active.set(false);
                            return;
                        }
                    }
                }

                // 2. Fast 640ms Whisper stop-command verification clip for sustained near-field voice (>= 96ms)
                if (!capturingClip) {
                    if (voiceExcess) {
                        excessFrames++;
                        if (excessFrames >= 3 && (now - lastClipSentMs) >= 1800L) {
                            excessFrames = 0;
                            capturingClip = true;
                            int first = preRoll.length - preWrite;
                            System.arraycopy(preRoll, preWrite, clipBuf, 0, first);
                            System.arraycopy(preRoll, 0, clipBuf, first, preWrite);
                            clipLen = preRoll.length;
                        }
                    }
                } else {
                    int copy = Math.min(WINDOW_SAMPLES, clipBuf.length - clipLen);
                    System.arraycopy(lin, 0, clipBuf, clipLen, copy);
                    clipLen += copy;
                    if (clipLen >= clipBuf.length) {
                        float[] clip = Arrays.copyOf(clipBuf, clipLen);
                        capturingClip = false;
                        clipLen = 0;
                        lastClipSentMs = now;
                        listener.onBargeInAudioClip(clip);
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Barge-in capture stopped", t);
        } finally {
            if (mic != null) {
                try { mic.stop(); } catch (Exception ignored) {}
                try { mic.release(); } catch (Exception ignored) {}
            }
        }
    }
}
