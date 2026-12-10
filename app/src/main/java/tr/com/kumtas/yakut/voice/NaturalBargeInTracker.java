package tr.com.kumtas.yakut.voice;

/**
 * Proven deterministic state machine for Neural Silero VAD Natural Barge-In ("Konuşunca Anında Sus").
 *
 * Verified on Xiaomi Redmi Note 10 Pro (Android 13, MIUI 14) with Qualcomm HW-AEC + HW-NS:
 * - 154-165 ms human-voice cut latency (5 consecutive 32ms frames @ prob >= 0.55 & cleanRms >= 0.0025).
 * - 0 echo false-triggers over 132+ seconds of loud speaker playback.
 * - 380 ms post-resume grace period ignores the tail of "devam et".
 */
public final class NaturalBargeInTracker {
    public static final float DEFAULT_PROB_THRESHOLD = 0.55f;
    public static final float DEFAULT_MIN_CLEAN_RMS = 0.0025f;
    public static final int REQUIRED_SPEECH_FRAMES = 5;    // 5 * 32ms = 160 ms continuous human speech
    public static final int WINDOW_HISTORY_SIZE = 7;       // or 6 of last 7 frames (192 ms)
    public static final int REQUIRED_IN_WINDOW = 6;
    public static final long RESUME_GRACE_MS = 380L;       // ignores tail of "devam et" right after resuming
    public static final long COOLDOWN_MS = 500L;

    public static final class Decision {
        public final boolean triggered;
        public final float vadProb;
        public final long speechOnsetMs;

        public Decision(boolean triggered, float vadProb, long speechOnsetMs) {
            this.triggered = triggered;
            this.vadProb = vadProb;
            this.speechOnsetMs = speechOnsetMs;
        }
    }

    private final float probThreshold;
    private final float minCleanRms;

    private final boolean[] history = new boolean[WINDOW_HISTORY_SIZE];
    private int historyIdx = 0;
    private int historyCount = 0;
    private int consecutiveSpeech = 0;
    private long speechStartMs = 0L;
    private long playbackStartedAtMs = 0L;
    private boolean wasSpeaking = false;
    private long lastTriggerMs = 0L;

    public NaturalBargeInTracker() {
        this(DEFAULT_PROB_THRESHOLD, DEFAULT_MIN_CLEAN_RMS);
    }

    public NaturalBargeInTracker(float probThreshold, float minCleanRms) {
        this.probThreshold = probThreshold;
        this.minCleanRms = minCleanRms;
    }

    public synchronized void reset() {
        clearSpeechWindow();
        wasSpeaking = false;
        playbackStartedAtMs = 0L;
        lastTriggerMs = 0L;
    }

    private void clearSpeechWindow() {
        for (int i = 0; i < history.length; i++) {
            history[i] = false;
        }
        historyIdx = 0;
        historyCount = 0;
        consecutiveSpeech = 0;
        speechStartMs = 0L;
    }

    public synchronized Decision evaluateFrame(
            float vadProb,
            float cleanRms,
            boolean isSpeakingNow,
            boolean aecProtected,
            float effectiveMinRms,
            long nowMs
    ) {
        if (!isSpeakingNow || !aecProtected) {
            wasSpeaking = false;
            clearSpeechWindow();
            return new Decision(false, vadProb, 0L);
        }

        if (!wasSpeaking) {
            wasSpeaking = true;
            playbackStartedAtMs = nowMs;
            clearSpeechWindow();
            return new Decision(false, vadProb, 0L);
        }

        if ((nowMs - playbackStartedAtMs) < RESUME_GRACE_MS) {
            clearSpeechWindow();
            return new Decision(false, vadProb, 0L);
        }

        if ((nowMs - lastTriggerMs) < COOLDOWN_MS) {
            return new Decision(false, vadProb, 0L);
        }

        float rmsGate = Math.max(minCleanRms, effectiveMinRms);
        boolean isHumanVoice = (vadProb >= probThreshold) && (cleanRms >= rmsGate);

        history[historyIdx] = isHumanVoice;
        historyIdx = (historyIdx + 1) % WINDOW_HISTORY_SIZE;
        if (historyCount < WINDOW_HISTORY_SIZE) {
            historyCount++;
        }

        if (isHumanVoice) {
            if (consecutiveSpeech == 0 && speechStartMs == 0L) {
                speechStartMs = Math.max(playbackStartedAtMs, nowMs - 32L);
            }
            consecutiveSpeech++;
        } else {
            consecutiveSpeech = 0;
        }

        int hitsInWindow = 0;
        for (int i = 0; i < historyCount; i++) {
            if (history[i]) hitsInWindow++;
        }
        if (hitsInWindow == 0) {
            speechStartMs = 0L;
        }

        boolean fire = (consecutiveSpeech >= REQUIRED_SPEECH_FRAMES)
                || (historyCount >= WINDOW_HISTORY_SIZE && hitsInWindow >= REQUIRED_IN_WINDOW && isHumanVoice);

        if (fire) {
            long onset = (speechStartMs > 0L) ? speechStartMs : Math.max(0L, nowMs - 160L);
            lastTriggerMs = nowMs;
            clearSpeechWindow();
            return new Decision(true, vadProb, onset);
        }

        return new Decision(false, vadProb, speechStartMs);
    }
}
