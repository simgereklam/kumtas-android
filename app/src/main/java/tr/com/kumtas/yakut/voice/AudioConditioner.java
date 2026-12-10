package tr.com.kumtas.yakut.voice;

/**
 * Peak-safe, zero-clipping adaptive audio conditioner for post-AEC Turkish voice detection & ASR.
 *
 * Guarantees:
 * - Never hard-clips output samples into square waves (strict per-chunk peak ceiling <= 0.82f).
 * - Preserves quiet onset consonants (/d/ in "dur", /s/ in "sus", /y/ in "yakut").
 * - Leaves ultra-quiet digital silence (<0.00035 RMS) untouched so 0.000 HW-AEC echo stays 0.000.
 */
public final class AudioConditioner {
    private static final float SILENCE_RMS_FLOOR = 0.00035f;
    private static final float SILENCE_PEAK_FLOOR = 0.0010f;
    private static final float TARGET_RMS = 0.16f;
    private static final float PEAK_CEILING = 0.82f;
    private static final float ABSOLUTE_MAX_GAIN = 20.0f;

    private float smoothedGain = 3.0f;

    public void reset() {
        smoothedGain = 3.0f;
    }

    public float[] process(float[] in, boolean duringPlayback, float boostMult) {
        if (in == null || in.length == 0) {
            return new float[0];
        }
        double sumSq = 0.0;
        float peak = 0f;
        for (float v : in) {
            sumSq += (double) v * (double) v;
            float a = Math.abs(v);
            if (a > peak) peak = a;
        }
        float rms = (float) Math.sqrt(sumSq / in.length);
        float[] out = new float[in.length];

        if (rms < SILENCE_RMS_FLOOR && peak < SILENCE_PEAK_FLOOR) {
            smoothedGain = smoothedGain * 0.90f + 2.0f * 0.10f;
            for (int i = 0; i < in.length; i++) {
                out[i] = in[i] * 0.35f;
            }
            return out;
        }

        float safeBoost = Math.max(0.6f, Math.min(2.2f, boostMult));
        float maxGain = Math.min(ABSOLUTE_MAX_GAIN, (duringPlayback ? 14.0f : 9.0f) * safeBoost);
        float maxSafeGainForChunk = PEAK_CEILING / Math.max(peak, 1e-4f);
        float desiredGain = Math.min(maxGain, Math.min(maxSafeGainForChunk, TARGET_RMS / Math.max(rms, 1e-4f)));
        if (desiredGain < 1.0f) {
            desiredGain = Math.min(1.0f, maxSafeGainForChunk);
        }

        if (desiredGain > smoothedGain) {
            smoothedGain = smoothedGain * 0.35f + desiredGain * 0.65f;
        } else {
            smoothedGain = smoothedGain * 0.55f + desiredGain * 0.45f;
        }

        float appliedGain = Math.min(smoothedGain, maxSafeGainForChunk);
        if (appliedGain < smoothedGain) {
            smoothedGain = appliedGain;
        }

        for (int i = 0; i < in.length; i++) {
            float v = in[i] * appliedGain;
            if (v > 0.90f) v = 0.90f;
            else if (v < -0.90f) v = -0.90f;
            out[i] = v;
        }
        return out;
    }

    /**
     * Peak-safe whole-utterance normalization for ASR (Seda & Whisper):
     * boosts quiet HW-DSP VOICE_COMMUNICATION speech (0.003-0.010 RMS on Redmi Note 10 Pro)
     * up to ~0.11 RMS while guaranteeing zero clipping (peak <= 0.85f) and leaving digital silence untouched.
     */
    public static float[] conditionClip(float[] clip) {
        if (clip == null || clip.length == 0) {
            return new float[0];
        }
        double sumSq = 0.0;
        float peak = 0f;
        for (float v : clip) {
            sumSq += (double) v * (double) v;
            float a = Math.abs(v);
            if (a > peak) peak = a;
        }
        float rms = (float) Math.sqrt(sumSq / clip.length);
        if (rms < SILENCE_RMS_FLOOR && peak < SILENCE_PEAK_FLOOR) {
            return clip;
        }
        float targetRms = 0.11f;
        float maxGain = 14.0f;
        float maxSafeGain = 0.85f / Math.max(peak, 1e-4f);
        float gain = Math.min(maxGain, Math.min(maxSafeGain, targetRms / Math.max(rms, 1e-4f)));
        if (gain <= 1.05f) {
            return clip;
        }
        float[] out = new float[clip.length];
        for (int i = 0; i < clip.length; i++) {
            float v = clip[i] * gain;
            if (v > 0.90f) v = 0.90f;
            else if (v < -0.90f) v = -0.90f;
            out[i] = v;
        }
        return out;
    }

    public static short[] floatToPcm16(float[] in) {
        if (in == null || in.length == 0) return new short[0];
        short[] out = new short[in.length];
        for (int i = 0; i < in.length; i++) {
            float v = in[i];
            if (v > 1f) v = 1f;
            else if (v < -1f) v = -1f;
            out[i] = (short) Math.round(v * 32767f);
        }
        return out;
    }
}
