package tr.com.kumtas.yakut.voice;

/**
 * Pure-Java post-AEC3 double-talk / conversational barge-in detector.
 *
 * Key properties engineered from real Xiaomi Redmi Note 10 Pro telemetry (Dly ~180ms):
 * - Tracks {@code recentRenderPeakRms} across the full ~300ms acoustic echo tail (decay 0.95/10ms)
 *   so word-end silence gaps never trick the detector into thinking the speaker is silent while
 *   delayed echo is still arriving at the microphone.
 * - Uses WebRTC AEC3's live {@code aecErleDb} (>= 10 dB) to distinguish converged vs unconverged
 *   echo cancellation without double-talk corrupting the convergence check.
 * - Rejects sharp non-speech clicks/rustles via zero-crossing rate (ZCR).
 */
public final class BargeInDetector {
    public static final long INITIAL_GRACE_UNCONVERGED_MS = 700L;
    public static final long INITIAL_GRACE_CONVERGED_MS = 300L;
    public static final int REQUIRED_VOICED_FRAMES = 14; // 140ms of sustained human speech
    public static final double CONVERGED_ERLE_DB = 10.0;

    private static final float MIN_CLEAN_RMS_CONVERGED = 0.030f;
    private static final float MIN_CLEAN_RMS_UNCONVERGED = 0.055f;
    private static final float MAX_HUMAN_ZCR = 0.36f;

    private float cleanEchoFloor = 0.006f;
    private float recentRenderPeakRms = 0f;
    private float recentRawPeakRms = 0f;
    private int voicedStreak = 0;
    private int gapAllowance = 0;
    private long playbackStartMs = 0L;
    private boolean active = false;

    public void onPlaybackStarted(long nowMs) {
        active = true;
        playbackStartMs = nowMs;
        voicedStreak = 0;
        gapAllowance = 0;
        cleanEchoFloor = 0.006f;
        recentRenderPeakRms = 0f;
        recentRawPeakRms = 0f;
    }

    public void onPlaybackStopped() {
        active = false;
        voicedStreak = 0;
        gapAllowance = 0;
        recentRenderPeakRms = 0f;
        recentRawPeakRms = 0f;
    }

    public float getCleanEchoFloor() {
        return cleanEchoFloor;
    }

    public float getRecentRawPeakRms() {
        return recentRawPeakRms;
    }

    public boolean isPastGrace(long nowMs, double aecErleDb) {
        if (!active) return false;
        long grace = (aecErleDb >= CONVERGED_ERLE_DB)
                ? INITIAL_GRACE_CONVERGED_MS
                : INITIAL_GRACE_UNCONVERGED_MS;
        return (nowMs - playbackStartMs) >= grace;
    }

    /**
     * Feeds one 10ms frame of synchronized render/raw/post-AEC3 metrics.
     *
     * @param cleanRms   post-AEC3 output RMS in [0..1]
     * @param rawRms     pre-AEC3 microphone RMS in [0..1]
     * @param renderRms  loudspeaker reference RMS in [0..1]
     * @param cleanZcr   post-AEC3 zero-crossing rate in [0..1]
     * @param aecErleDb  WebRTC AEC3 reported ERLE in dB
     * @param aecActive  true if WebRTC AEC3 C++ engine is active
     * @param nowMs      monotonic timestamp in ms
     * @return true on the exact frame where confirmed human barge-in should pause playback
     */
    public boolean processFrame(
            float cleanRms,
            float rawRms,
            float renderRms,
            float cleanZcr,
            double aecErleDb,
            boolean aecActive,
            long nowMs
    ) {
        if (!active) return false;

        // Hold render & raw peaks across ~300ms acoustic echo window (0.95^20 ≈ 0.36 at 200ms)
        recentRenderPeakRms = Math.max(renderRms, recentRenderPeakRms * 0.95f);
        recentRawPeakRms = Math.max(rawRms, recentRawPeakRms * 0.94f);

        if (!isPastGrace(nowMs, aecErleDb)) {
            if (cleanRms >= 0.0015f) {
                cleanEchoFloor = clamp(cleanEchoFloor * 0.82f + cleanRms * 0.18f, 0.004f, 0.045f);
            }
            voicedStreak = 0;
            gapAllowance = 0;
            return false;
        }

        boolean echoInAir = recentRenderPeakRms >= 0.020f;
        boolean aecConverged = aecActive && (!echoInAir || aecErleDb >= CONVERGED_ERLE_DB);

        float threshold;
        if (aecConverged) {
            threshold = Math.max(MIN_CLEAN_RMS_CONVERGED, cleanEchoFloor * 3.2f);
        } else {
            // Unconverged echo shield (e.g. first second or sudden phone movement):
            // require strong near-field user speech clearly dominating residual echo.
            threshold = Math.max(
                    MIN_CLEAN_RMS_UNCONVERGED,
                    Math.max(cleanEchoFloor * 3.8f, recentRawPeakRms * 0.68f)
            );
        }

        boolean humanLike = cleanRms >= threshold && cleanZcr <= MAX_HUMAN_ZCR;
        if (humanLike) {
            voicedStreak++;
            gapAllowance = 2; // tolerate up to 20ms intra-word consonant dip
            if (voicedStreak >= REQUIRED_VOICED_FRAMES) {
                voicedStreak = 0;
                gapAllowance = 0;
                return true;
            }
            return false;
        }

        if (gapAllowance > 0 && voicedStreak > 0) {
            gapAllowance--;
            return false;
        }

        voicedStreak = 0;
        if (cleanRms > cleanEchoFloor) {
            cleanEchoFloor = clamp(cleanEchoFloor * 0.90f + cleanRms * 0.10f, 0.004f, 0.045f);
        } else if (cleanRms >= 0.001f) {
            cleanEchoFloor = clamp(cleanEchoFloor * 0.985f + cleanRms * 0.015f, 0.004f, 0.045f);
        }
        return false;
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
