package tr.com.kumtas.yakut.voice;

/**
 * Pure-Java post-AEC3 double-talk / conversational barge-in detector.
 *
 * Evaluates each 10ms (160-sample @ 16 kHz) frame while Yakut is speaking and decides when the
 * human user has genuinely spoken over Yakut (either "dur"/"sus" or interrupting with a new
 * question), while strictly rejecting:
 * - Initial AEC3 convergence transients (first 500ms of playback),
 * - Residual steady-state echo (tracks adaptive post-AEC clean floor),
 * - Unconverged echo bursts (when AEC3 ERLE < 5 dB while speaker is loud),
 * - Sharp non-speech transients (desk taps, clicks, high-ZCR rustles).
 */
public final class BargeInDetector {
    public static final long INITIAL_GRACE_MS = 500L;
    public static final int REQUIRED_VOICED_FRAMES = 14; // 140ms of sustained human speech
    private static final float MIN_CLEAN_RMS = 0.022f;
    private static final float UNCONVERGED_MIN_CLEAN_RMS = 0.044f;
    private static final float MAX_HUMAN_ZCR = 0.36f;

    private float cleanEchoFloor = 0.005f;
    private int voicedStreak = 0;
    private int gapAllowance = 0;
    private long playbackStartMs = 0L;
    private boolean active = false;

    public void onPlaybackStarted(long nowMs) {
        active = true;
        playbackStartMs = nowMs;
        voicedStreak = 0;
        gapAllowance = 0;
        cleanEchoFloor = 0.005f;
    }

    public void onPlaybackStopped() {
        active = false;
        voicedStreak = 0;
        gapAllowance = 0;
    }

    public float getCleanEchoFloor() {
        return cleanEchoFloor;
    }

    public int getVoicedStreak() {
        return voicedStreak;
    }

    /**
     * Feeds one 10ms frame of synchronized render/raw/post-AEC3 metrics.
     *
     * @param cleanRms   post-AEC3 output RMS in [0..1]
     * @param rawRms     pre-AEC3 microphone RMS in [0..1]
     * @param renderRms  loudspeaker reference RMS in [0..1]
     * @param cleanZcr   post-AEC3 zero-crossing rate in [0..1]
     * @param aecErleDb  WebRTC AEC3 reported ERLE in dB (0 if not yet converged)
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

        boolean pastGrace = (nowMs - playbackStartMs) >= INITIAL_GRACE_MS;

        // During initial 500ms grace period, calibrate post-AEC residual echo floor only.
        if (!pastGrace) {
            if (cleanRms >= 0.0015f) {
                cleanEchoFloor = clamp(cleanEchoFloor * 0.82f + cleanRms * 0.18f, 0.003f, 0.035f);
            }
            voicedStreak = 0;
            gapAllowance = 0;
            return false;
        }

        // Determine adaptive threshold based on whether AEC3 has locked onto the echo path.
        boolean speakerLoud = renderRms >= 0.025f;
        boolean aecConverged = aecActive && (!speakerLoud || aecErleDb >= 5.0 || (rawRms > 0.02f && cleanRms < rawRms * 0.45f));

        float threshold;
        if (aecConverged) {
            threshold = Math.max(MIN_CLEAN_RMS, cleanEchoFloor * 3.0f);
        } else {
            // Safety shield when AEC3 is still re-converging (e.g., user moved the phone suddenly):
            // require strong near-field speech clearly above both floor and echo leakage.
            threshold = Math.max(UNCONVERGED_MIN_CLEAN_RMS, Math.max(cleanEchoFloor * 3.4f, rawRms * 0.52f));
        }

        boolean humanLike = cleanRms >= threshold && cleanZcr <= MAX_HUMAN_ZCR;
        if (humanLike) {
            voicedStreak++;
            gapAllowance = 2; // tolerate up to 20ms intra-word consonant dip (e.g. "dur" / "peki")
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
        // Slowly adapt residual echo floor only when no barge-in speech is active.
        if (cleanRms > cleanEchoFloor) {
            cleanEchoFloor = clamp(cleanEchoFloor * 0.92f + cleanRms * 0.08f, 0.003f, 0.035f);
        } else if (cleanRms >= 0.001f) {
            cleanEchoFloor = clamp(cleanEchoFloor * 0.985f + cleanRms * 0.015f, 0.003f, 0.035f);
        }
        return false;
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
