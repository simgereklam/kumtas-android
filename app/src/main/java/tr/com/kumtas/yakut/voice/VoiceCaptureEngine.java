package tr.com.kumtas.yakut.voice;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Unified, single-stream full-duplex Turkish voice capture engine.
 *
 * - Keeps ONE steady AudioRecord(VOICE_COMMUNICATION, 16 kHz) open continuously (zero mic blinking!).
 * - Enables hardware AcousticEchoCanceler (AEC) paired with VoicePlayer's USAGE_VOICE_COMMUNICATION
 *   so Yakut's own loudspeaker output is cancelled in hardware DSP before reaching Java.
 * - Feeds our custom-trained Turkish command CNN ({@code models/kws_tr_commands.tflite}, 33 KB LiteRT)
 *   continuously with clean linear PCM for ~120ms local detection of "dur", "sus", and "devam et".
 * - Runs a clean adaptive noise-floor speech segmenter (256ms pre-roll, 512ms end-of-speech silence)
 *   so complete Turkish sentences go cleanly to Whisper (/stop-stt) without chopping or rate-limit spam.
 */
public final class VoiceCaptureEngine {
    private static final String TAG = "YakutCapture";
    private static final int SAMPLE_RATE = 16000;
    private static final int WINDOW_SAMPLES = 512; // 32ms
    private static final long BARGE_IN_GRACE_MS = 450L;

    public interface Listener {
        void onMicStarted(boolean aecActive, boolean kwsReady);
        void onMicLevel(float level01);
        void onSpeechActivity(boolean speakingNow);
        void onDiagnostics(String diagLine);
        boolean onKeywordSpotted(String keyword);
        void onSpeechSegment(float[] samples16k, boolean duringPlayback);
        void onError(String message);
    }

    private final Context appContext;
    private final Listener listener;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(() -> {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        } catch (Throwable ignored) {}
        r.run();
    }, "Yakut-AudioIn"));

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean released = new AtomicBoolean(false);
    private volatile boolean playbackActive = false;
    private volatile boolean pausedState = false;
    private volatile long playbackStartedAtMs = 0L;

    private CustomKwsRecognizer customKws;

    public VoiceCaptureEngine(Context context, Listener listener) {
        this.appContext = context.getApplicationContext();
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
            if (customKws != null) {
                try { customKws.close(); } catch (Exception ignored) {}
                customKws = null;
            }
        });
        worker.shutdown();
    }

    private void ensureKwsLoaded() {
        if (customKws == null && !released.get()) {
            customKws = new CustomKwsRecognizer(appContext.getAssets(), "models/kws_tr_commands.tflite");
            Log.i(TAG, "Custom KWS loaded=" + customKws.isReady() + " err=" + customKws.getLoadError());
        }
    }

    private void runLoop() {
        ensureKwsLoaded();

        while (running.get() && !released.get()) {
            AudioRecord mic = null;
            AcousticEchoCanceler aec = null;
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

                boolean aecActive = false;
                if (AcousticEchoCanceler.isAvailable()) {
                    aec = AcousticEchoCanceler.create(mic.getAudioSessionId());
                    if (aec != null) {
                        aec.setEnabled(true);
                        aecActive = aec.getEnabled();
                    }
                }
                // Keep NoiseSuppressor and hardware AGC OFF so "/s/" in "sus" is preserved and volume never pumps.

                if (customKws != null) {
                    customKws.resetState();
                }

                mic.startRecording();
                if (mic.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    throw new IllegalStateException("Mikrofon kaydı başlatılamadı");
                }
                listener.onMicStarted(aecActive, customKws != null && customKws.isReady());

                short[] raw = new short[WINDOW_SAMPLES];
                float[] lin = new float[WINDOW_SAMPLES];

                // 256ms pre-roll (8 x 512 samples) for clean speech onset
                float[] preRoll = new float[WINDOW_SAMPLES * 8];
                int preRollWrite = 0;

                // Idle / paused full-sentence buffer (max 6.5s = 104,000 samples)
                float[] uttBuf = new float[SAMPLE_RATE * 6 + SAMPLE_RATE / 2];
                int uttLen = 0;
                boolean inUtterance = false;
                int speechStartFrames = 0;
                int trailingSilenceFrames = 0;

                // Playback fast 640ms barge-in clip buffer (192ms pre-roll + 448ms post)
                float[] bargeBuf = new float[WINDOW_SAMPLES * 20];
                int bargeLen = 0;
                boolean inBargeCapture = false;
                int bargeSpikeFrames = 0;
                long lastBargeSentMs = 0L;

                float idleNoiseFloor = 0.004f;
                float playbackEchoFloor = 0.010f;
                float recentPeakRms = 0f;

                boolean prevPlayingNow = false;
                boolean prevPausedNow = false;
                long nextKwsMs = 0L;
                long lastKwsFireMs = 0L;
                long suppressSpeechUntilMs = 0L;
                long lastMeterMs = 0L;
                long lastDiagMs = 0L;
                int filled = 0;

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
                        if (customKws != null) {
                            customKws.clearStreak();
                        }
                        if (inUtterance) {
                            inUtterance = false;
                            listener.onSpeechActivity(false);
                        }
                        uttLen = 0;
                        speechStartFrames = 0;
                        trailingSilenceFrames = 0;
                        inBargeCapture = false;
                        bargeLen = 0;
                        bargeSpikeFrames = 0;
                        playbackEchoFloor = 0.010f;
                        recentPeakRms = 0f;
                        nextKwsMs = now + 80L;
                        if (playbackJustEnded) {
                            suppressSpeechUntilMs = Math.max(suppressSpeechUntilMs, now + 220L);
                        }
                    }

                    double sumSq = 0;
                    for (int i = 0; i < WINDOW_SAMPLES; i++) {
                        float s = raw[i] / 32768f;
                        lin[i] = s;
                        sumSq += s * s;
                        preRoll[preRollWrite] = s;
                        preRollWrite = (preRollWrite + 1) % preRoll.length;
                    }
                    float rms = (float) Math.sqrt(sumSq / WINDOW_SAMPLES);
                    recentPeakRms = Math.max(rms, recentPeakRms * 0.88f);

                    if (now - lastMeterMs >= 90L) {
                        lastMeterMs = now;
                        listener.onMicLevel(Math.min(1.0f, rms * 14.0f));
                    }

                    // Always feed clean linear PCM to our trained Turkish KWS CNN (~0.15ms per 32ms chunk)
                    if (customKws != null && customKws.isReady()) {
                        customKws.feedSamples(lin, WINDOW_SAMPLES);
                    }

                    boolean pastGrace = !playingNow || (now - playbackStartedAtMs >= BARGE_IN_GRACE_MS);

                    // Calibrate residual post-AEC echo floor during initial 450ms of playback
                    if (playingNow && !pastGrace && rms >= 0.002f) {
                        playbackEchoFloor = playbackEchoFloor * 0.80f + rms * 0.20f;
                        if (playbackEchoFloor > 0.06f) playbackEchoFloor = 0.06f;
                    }

                    // 1. Instant local Turkish KWS CNN (dur / sus during playback, devam_et when paused)
                    boolean needInstantKws = playingNow || pausedNow;
                    float kwsMinRms = playingNow
                            ? Math.max(0.010f, playbackEchoFloor * 1.40f)
                            : Math.max(0.006f, idleNoiseFloor * 2.0f);

                    if (needInstantKws && customKws != null && customKws.isReady() && customKws.hasFullWindow()
                            && pastGrace && recentPeakRms >= kwsMinRms
                            && now >= nextKwsMs && (now - lastKwsFireMs) >= 600L) {
                        nextKwsMs = now + 80L;
                        String cmd = customKws.detectCurrentWindow(playingNow, pausedNow, recentPeakRms, kwsMinRms);
                        if (!cmd.isEmpty()) {
                            lastKwsFireMs = now;
                            boolean consumed = listener.onKeywordSpotted(cmd);
                            if (consumed) {
                                customKws.resetState();
                                if (inUtterance) {
                                    inUtterance = false;
                                    listener.onSpeechActivity(false);
                                }
                                uttLen = 0;
                                speechStartFrames = 0;
                                trailingSilenceFrames = 0;
                                inBargeCapture = false;
                                bargeLen = 0;
                                bargeSpikeFrames = 0;
                                suppressSpeechUntilMs = now + 400L;
                                continue;
                            }
                        }
                    }

                    if (now - lastDiagMs >= 260L) {
                        lastDiagMs = now;
                        float floorShown = playingNow ? playbackEchoFloor : idleNoiseFloor;
                        String kwsInfo = customKws != null ? customKws.getLastScoreSummary() : "KWS:off";
                        listener.onDiagnostics(String.format(Locale.US,
                                "AEC:%s | Mic:%.3f Flr:%.3f | %s",
                                aecActive ? "ON" : "OFF", rms, floorShown, kwsInfo));
                    }

                    if (now < suppressSpeechUntilMs) {
                        continue;
                    }

                    // 2A. During PLAYBACK: Quota-safe 640ms barge-in clip if near-field speech beats residual AEC echo
                    if (playingNow) {
                        if (pastGrace) {
                            float spikeThresh = Math.max(0.018f, playbackEchoFloor * 1.75f);
                            boolean spike = rms >= spikeThresh;
                            if (!inBargeCapture) {
                                if (!spike) {
                                    bargeSpikeFrames = 0;
                                    if (rms > playbackEchoFloor) {
                                        playbackEchoFloor = playbackEchoFloor * 0.86f + rms * 0.14f;
                                    } else if (rms >= 0.002f) {
                                        playbackEchoFloor = playbackEchoFloor * 0.985f + rms * 0.015f;
                                    }
                                    if (playbackEchoFloor < 0.005f) playbackEchoFloor = 0.005f;
                                    if (playbackEchoFloor > 0.06f) playbackEchoFloor = 0.06f;
                                } else {
                                    bargeSpikeFrames++;
                                    if (bargeSpikeFrames >= 3 && (now - lastBargeSentMs) >= 1800L) {
                                        bargeSpikeFrames = 0;
                                        inBargeCapture = true;
                                        // Copy last 192ms (6 frames) of preRoll into bargeBuf
                                        int preSamples = WINDOW_SAMPLES * 6;
                                        int startIdx = (preRollWrite - preSamples + preRoll.length) % preRoll.length;
                                        int first = Math.min(preSamples, preRoll.length - startIdx);
                                        System.arraycopy(preRoll, startIdx, bargeBuf, 0, first);
                                        if (first < preSamples) {
                                            System.arraycopy(preRoll, 0, bargeBuf, first, preSamples - first);
                                        }
                                        bargeLen = preSamples;
                                        listener.onSpeechActivity(true);
                                    }
                                }
                            } else {
                                int copy = Math.min(WINDOW_SAMPLES, bargeBuf.length - bargeLen);
                                System.arraycopy(lin, 0, bargeBuf, bargeLen, copy);
                                bargeLen += copy;
                                if (bargeLen >= bargeBuf.length) {
                                    float[] clip = Arrays.copyOf(bargeBuf, bargeLen);
                                    inBargeCapture = false;
                                    bargeLen = 0;
                                    lastBargeSentMs = now;
                                    listener.onSpeechActivity(false);
                                    listener.onSpeechSegment(clip, true);
                                }
                            }
                        }
                        continue;
                    }

                    // 2B. When SILENT (IDLE_LISTENING or PAUSED_MUTED): Clean adaptive speech segmenter -> Whisper
                    float startThresh = Math.max(0.010f, idleNoiseFloor * 2.8f);
                    float keepThresh = Math.max(0.006f, idleNoiseFloor * 1.9f);

                    if (!inUtterance) {
                        if (rms >= startThresh) {
                            speechStartFrames++;
                            if (speechStartFrames >= 3) { // 96ms confirmed speech onset
                                inUtterance = true;
                                speechStartFrames = 0;
                                trailingSilenceFrames = 0;
                                // Copy 256ms preRoll so first consonant is never clipped
                                int first = preRoll.length - preRollWrite;
                                System.arraycopy(preRoll, preRollWrite, uttBuf, 0, first);
                                System.arraycopy(preRoll, 0, uttBuf, first, preRollWrite);
                                uttLen = preRoll.length;
                                listener.onSpeechActivity(true);
                            }
                        } else {
                            speechStartFrames = 0;
                            // Track ambient room noise floor smoothly
                            idleNoiseFloor = idleNoiseFloor * 0.96f + rms * 0.04f;
                            if (idleNoiseFloor < 0.0015f) idleNoiseFloor = 0.0015f;
                            if (idleNoiseFloor > 0.025f) idleNoiseFloor = 0.025f;
                        }
                    } else {
                        int copy = Math.min(WINDOW_SAMPLES, uttBuf.length - uttLen);
                        if (copy > 0) {
                            System.arraycopy(lin, 0, uttBuf, uttLen, copy);
                            uttLen += copy;
                        }
                        if (rms >= keepThresh) {
                            trailingSilenceFrames = 0;
                        } else {
                            trailingSilenceFrames++;
                        }
                        // Finish utterance after 512ms (16 frames) of silence or buffer full (6.5s)
                        if (trailingSilenceFrames >= 16 || uttLen >= uttBuf.length) {
                            inUtterance = false;
                            listener.onSpeechActivity(false);
                            // Trim excess trailing silence (keep 160ms tail)
                            int trimTail = Math.max(0, (trailingSilenceFrames - 5) * WINDOW_SAMPLES);
                            int finalLen = Math.max(0, uttLen - trimTail);
                            uttLen = 0;
                            trailingSilenceFrames = 0;
                            if (finalLen >= 3840) { // >= 240ms of real speech
                                float[] clip = Arrays.copyOf(uttBuf, finalLen);
                                listener.onSpeechSegment(clip, false);
                            }
                        }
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
            }
        }
    }
}
