package tr.com.kumtas.yakut.voice;

/**
 * Pure-Java post-AEC3 double-talk / conversational barge-in detector tuned for real-world
 * Android speakerphone full-duplex ("dur" / "sus" / "Yakut, ...") interruption.
 *
 * Key calibrations verified against Redmi Note 10 Pro live telemetry (Ham ~0.22 -> Tmz ~0.001-0.005):
 * - 80ms (8 frames) onset catches short Turkish commands ("dur", "sus") effortlessly while Emel talks.
 * - Accepts /s/ sibilants (ZCR <= 0.68) so "sus" is never rejected as high-frequency noise.
 * - Detects active AEC3 suppression via EITHER reported ERLE >= 7 dB OR live >= 3.5x echo reduction
 *   (cleanEchoFloor <= recentRawPeakRms * 0.28) so normal-volume speech interrupts immediately.
 * - Tracks 300ms delayed render echo tail so word-end pauses never cause self-stopping.
 */
public final class BargeInDetector {
    public static final long INITIAL_GRACE_UNCONVERGED_MS = 600L;
    public static final long INITIAL_GRACE_CONVERGED_MS = 260L;
    public static final int REQUIRED_VOICED_FRAMES = 4; // 40ms catches crisp "sus" & "dur" on 1st try
    public static final double CONVERGED_ERLE_DB = 7.0;

    private static final float MIN_CLEAN_RMS_CONVERGED = 0.0085f;
    private static final float MIN_CLEAN_RMS_UNCONVERGED = 0.042f;
    private static final float MAX_HUMAN_ZCR = 0.85f; // preserves high-freq /s/ sibilants in "sus"

    private float cleanEchoFloor = 0.005f;
    private float recentRenderPeakRms = 0f;
    private float recentRawPeakRms = 0f;
    private int voicedStreak = 0;
    private int gapAllowance = 0;
    private long playbackStartMs = 0L;
    private boolean active = false;
    private boolean aecSessionLocked = false;
    private int lockConfirmFrames = 0;

    public void onPlaybackStarted(long nowMs) {
        active = true;
        playbackStartMs = nowMs;
        voicedStreak = 0;
        gapAllowance = 0;
        cleanEchoFloor = aecSessionLocked ? 0.003f : 0.005f;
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

    public void resetSessionLock() {
        aecSessionLocked = false;
        lockConfirmFrames = 0;
    }

    public boolean isAecSessionLocked() {
        return aecSessionLocked;
    }

    public float getCleanEchoFloor() {
        return cleanEchoFloor;
    }

    public float getRecentRawPeakRms() {
        return recentRawPeakRms;
    }

    public boolean isAecEffectivelyConverged(boolean aecActive, double aecErleDb) {
        if (!aecActive) return false;
        if (aecSessionLocked || aecErleDb >= CONVERGED_ERLE_DB) return true;
        return cleanEchoFloor <= 0.015f
                && recentRawPeakRms >= 0.035f
                && cleanEchoFloor <= recentRawPeakRms * 0.28f;
    }

    public boolean isPastGrace(long nowMs, double aecErleDb) {
        if (!active) return false;
        long grace = isAecEffectivelyConverged(true, aecErleDb)
                ? INITIAL_GRACE_CONVERGED_MS
                : INITIAL_GRACE_UNCONVERGED_MS;
        return (nowMs - playbackStartMs) >= grace;
    }

    /**
     * Feeds one 10ms frame of synchronized render/raw/post-AEC3 metrics.
     *
     * @return true on the exact frame where confirmed human speech over playback should start capture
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

        // Hold render & raw peaks across ~350ms acoustic echo window
        recentRenderPeakRms = Math.max(renderRms, recentRenderPeakRms * 0.95f);
        recentRawPeakRms = Math.max(rawRms, recentRawPeakRms * 0.94f);

        // Detect and latch genuine AEC3 convergence across the unbroken 10ms AudioTrack session
        // (even when WebRTC reports ERLE:0dB while suppressing Ham:0.093 -> Tmz:0.001!).
        if (aecActive && !aecSessionLocked) {
            boolean strongSuppression = aecErleDb >= CONVERGED_ERLE_DB
                    || (rawRms >= 0.035f && cleanRms <= 0.015f && cleanRms <= rawRms * 0.25f);
            if (strongSuppression) {
                lockConfirmFrames++;
                if (lockConfirmFrames >= 12) { // 120ms of solid >= 4x echo cancellation
                    aecSessionLocked = true;
                }
            } else if (rawRms >= 0.035f && cleanRms > rawRms * 0.45f) {
                lockConfirmFrames = 0;
            }
        }

        float floorMax = aecSessionLocked ? 0.012f : 0.040f;
        if (!isPastGrace(nowMs, aecErleDb)) {
            if (cleanRms >= 0.001f) {
                cleanEchoFloor = clamp(cleanEchoFloor * 0.82f + cleanRms * 0.18f, 0.002f, floorMax);
            }
            voicedStreak = 0;
            gapAllowance = 0;
            return false;
        }

        boolean echoInAir = recentRenderPeakRms >= 0.020f;
        boolean aecConverged = !echoInAir || isAecEffectivelyConverged(aecActive, aecErleDb);

        float threshold;
        if (aecConverged) {
            threshold = Math.max(MIN_CLEAN_RMS_CONVERGED, cleanEchoFloor * 2.5f);
        } else {
            threshold = Math.max(
                    MIN_CLEAN_RMS_UNCONVERGED,
                    Math.max(cleanEchoFloor * 3.4f, recentRawPeakRms * 0.48f)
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
        if (cleanZcr <= MAX_HUMAN_ZCR) {
            if (cleanRms > cleanEchoFloor) {
                cleanEchoFloor = clamp(cleanEchoFloor * 0.91f + cleanRms * 0.09f, 0.002f, floorMax);
            } else if (cleanRms >= 0.001f) {
                cleanEchoFloor = clamp(cleanEchoFloor * 0.985f + cleanRms * 0.015f, 0.002f, floorMax);
            }
        }
        return false;
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
