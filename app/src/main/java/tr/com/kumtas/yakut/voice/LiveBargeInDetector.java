package tr.com.kumtas.yakut.voice;

import java.util.Arrays;

/**
 * Production room-adaptive 4-gate post-AEC3 barge-in detector, ported from the proven
 * LiveBargeIn / NarrateClaude WebRTC AEC3 algorithm.
 *
 * Operates on 30ms frames (480 samples @ 16 kHz) so RMS dB estimates are smooth and immune
 * to single-sample transients. A frame counts as genuine human speech over loudspeaker playback
 * ONLY when post-AEC3 dB exceeds ALL FOUR learned bounds simultaneously:
 *   1. Absolute minimum floor (default -58 dBFS)
 *   2. Learned quiet room noise floor + NOISE_MARGIN (+12 dB)
 *   3. Smoothed post-AEC3 leftover echo + MARGIN (+10 dB)
 *   4. Peak render level over the last 600ms (covers ~316ms Android speaker->mic delay!)
 *      + learned worst-case echo leak + LEAK_MARGIN (+3 dB)
 *
 * Fail-safe: NEVER fires if measured real acoustic ERLE (rawDb - cleanDb) is below MIN_ERLE (10 dB).
 * Fires when {@code needed} (4) loud 30ms frames occur within the last {@code window} (10) frames (~120ms).
 */
public final class LiveBargeInDetector {
    private static final double NOISE_MARGIN_DB = 14.0;
    private static final double LEAK_MARGIN_DB = 6.0;
    private static final double LEAK_UNDER_COUPLING_DB = 10.0;
    private static final double NOISE_START_MAX_DB = -36.0;
    private static final double LEAK_MAX_UNDER_COUPLING_DB = 4.0;
    private static final double MIN_ERLE_DB = 10.0;
    private static final int COUPLING_FRAMES = 30;
    private static final double REF_ACTIVE_DB = -40.0;
    private static final double NOISE_RISE_MAX_DB = 0.08;
    private static final double LEAK_RISE_MAX_DB = 1.0;

    private final double floorDb;
    private final double marginDb;
    private final int needed;
    private final int window;
    private final int holdoffFrames;

    private final boolean[] recent;
    private int recentIdx = 0;
    private int recentCount = 0;

    private final double[] refs = new double[20]; // 20 x 30ms = 600ms covers speaker->mic delay
    private int refsIdx = 0;
    private int refsCount = 0;

    private final double[] couplingSamples = new double[COUPLING_FRAMES];
    private int couplingLen = 0;
    private boolean couplingDone = false;

    private double echoDb = -90.0;
    private double noiseDb = Double.NaN;
    private double couplingDb = Double.NaN;
    private double leakDb = Double.NaN;
    private double erleDb = Double.NaN;
    private int replyFrames = 0;

    public LiveBargeInDetector() {
        this(-36.0, 13.0, 3, 10, 420);
    }

    public LiveBargeInDetector(double floorDb, double marginDb, int needed, int window, int holdoffMs) {
        this.floorDb = floorDb;
        this.marginDb = marginDb;
        this.needed = needed;
        this.window = window;
        this.holdoffFrames = Math.max(1, holdoffMs / 30);
        this.recent = new boolean[window];
        reset();
    }

    public static double rmsToDb(double rms) {
        return 20.0 * Math.log10(Math.max(rms, 1e-9));
    }

    /**
     * Full session reset (call when audio loop restarts).
     */
    public void reset() {
        echoDb = -90.0;
        noiseDb = Double.NaN;
        couplingDb = Double.NaN;
        leakDb = Double.NaN;
        erleDb = Double.NaN;
        newReply();
    }

    /**
     * Call whenever a new assistant playback starts or resumes: resets per-reply warm-up
     * while keeping the learned room noise, speaker coupling, and AEC3 ERLE.
     */
    public void newReply() {
        Arrays.fill(recent, false);
        recentIdx = 0;
        recentCount = 0;
        Arrays.fill(refs, -120.0);
        refsIdx = 0;
        refsCount = 0;
        couplingLen = 0;
        couplingDone = false;
        replyFrames = 0;
        if (!Double.isNaN(leakDb) && !Double.isNaN(couplingDb)) {
            leakDb = Math.max(couplingDb - 36.0, leakDb - 2.0);
        }
    }

    /**
     * Learns the quiet room noise floor between replies (call on 30ms frames while silent).
     */
    public void observeQuiet(double levelDb) {
        if (Double.isNaN(noiseDb)) {
            if (levelDb < NOISE_START_MAX_DB) {
                noiseDb = levelDb;
            }
        } else if (levelDb < noiseDb) {
            noiseDb += 0.3 * (levelDb - noiseDb);
        } else if (levelDb < noiseDb + NOISE_MARGIN_DB) {
            noiseDb += Math.min(NOISE_RISE_MAX_DB, 0.002 * (levelDb - noiseDb));
        }
    }

    public double getThresholdDb() {
        return thresholdDb(maxRefEnv());
    }

    public double getMeasuredErleDb() {
        return Double.isNaN(erleDb) ? 0.0 : erleDb;
    }

    public boolean isCancelling() {
        return !Double.isNaN(erleDb) && erleDb >= MIN_ERLE_DB;
    }

    private double maxRefEnv() {
        if (refsCount == 0) return -120.0;
        double m = -120.0;
        for (int i = 0; i < refsCount; i++) {
            if (refs[i] > m) m = refs[i];
        }
        return m;
    }

    private double thresholdDb(double refEnv) {
        double t = Math.max(floorDb, echoDb + marginDb);
        if (!Double.isNaN(leakDb)) {
            t = Math.max(t, refEnv + leakDb + LEAK_MARGIN_DB);
        }
        if (!Double.isNaN(noiseDb)) {
            t = Math.max(t, noiseDb + NOISE_MARGIN_DB);
        }
        return t;
    }

    private boolean anyRecentLoud() {
        for (int i = 0; i < recentCount; i++) {
            if (recent[i]) return true;
        }
        return false;
    }

    private int countRecentLoud() {
        int c = 0;
        for (int i = 0; i < recentCount; i++) {
            if (recent[i]) c++;
        }
        return c;
    }

    private void pushRecent(boolean loud) {
        recent[recentIdx] = loud;
        recentIdx = (recentIdx + 1) % window;
        if (recentCount < window) recentCount++;
    }

    private void pushRef(double refDb) {
        refs[refsIdx] = refDb;
        refsIdx = (refsIdx + 1) % refs.length;
        if (refsCount < refs.length) refsCount++;
    }

    private void learnCoupling(boolean isFinal) {
        double[] sorted = Arrays.copyOf(couplingSamples, couplingLen);
        Arrays.sort(sorted);
        int p90 = Math.min(couplingLen - 1, Math.max(0, (int) (0.9 * (couplingLen - 1))));
        double c = sorted[p90];
        if (Double.isNaN(couplingDb)) {
            couplingDb = c;
            double effectiveErle = Double.isNaN(erleDb)
                    ? LEAK_UNDER_COUPLING_DB
                    : Math.max(LEAK_UNDER_COUPLING_DB, Math.min(34.0, erleDb));
            leakDb = c - effectiveErle;
        } else if (isFinal) {
            couplingDb = 0.7 * couplingDb + 0.3 * c;
            if (Double.isNaN(leakDb)) {
                double effectiveErle = Double.isNaN(erleDb)
                        ? LEAK_UNDER_COUPLING_DB
                        : Math.max(LEAK_UNDER_COUPLING_DB, Math.min(34.0, erleDb));
                leakDb = couplingDb - effectiveErle;
            }
        }
        if (isFinal) {
            couplingDone = true;
        }
    }

    /**
     * Feeds one 30ms frame during active loudspeaker playback.
     *
     * @param cleanDb post-AEC3 capture RMS in dBFS
     * @param refDb   render (loudspeaker) RMS in dBFS
     * @param rawDb   pre-AEC3 raw microphone RMS in dBFS
     * @return true when confirmed human barge-in should immediately pause playback
     */
    public boolean feed(double cleanDb, double refDb, double rawDb) {
        replyFrames++;
        boolean warm = replyFrames <= holdoffFrames;
        pushRef(refDb);
        double refEnv = maxRefEnv();
        boolean playing = refEnv > -60.0;
        boolean loud = cleanDb > thresholdDb(refEnv);
        boolean active = loud || anyRecentLoud();
        boolean micHasEcho = refEnv > REF_ACTIVE_DB && (Double.isNaN(noiseDb) || rawDb > noiseDb + 6.0);

        if (micHasEcho && !active && !couplingDone && couplingLen < COUPLING_FRAMES) {
            couplingSamples[couplingLen++] = rawDb - refEnv;
            if (couplingLen == 8 || couplingLen == COUPLING_FRAMES) {
                learnCoupling(couplingLen == COUPLING_FRAMES);
            }
        }

        if ((!playing || warm) && !active) {
            observeQuiet(cleanDb);
        }

        if (!active || warm) {
            double a = (cleanDb > echoDb) ? 0.3 : 0.05;
            echoDb = echoDb * (1.0 - a) + cleanDb * a;
        }

        if (!active && !warm) {
            if (micHasEcho) {
                double e = rawDb - cleanDb;
                erleDb = Double.isNaN(erleDb) ? e : (erleDb + 0.08 * (e - erleDb));
            }
            if (playing && !Double.isNaN(leakDb) && !Double.isNaN(couplingDb) && isCancelling()) {
                double rel = cleanDb - refEnv;
                if (rel > leakDb) {
                    leakDb += Math.min(LEAK_RISE_MAX_DB, 0.3 * (rel - leakDb));
                } else {
                    // Adapt downward to WebRTC AEC3's real 25-35 dB cancellation so threshold tracks actual leftover echo
                    leakDb += 0.35 * (rel - leakDb);
                }
                leakDb = Math.min(leakDb, couplingDb - LEAK_MAX_UNDER_COUPLING_DB);
            }
        }

        if (warm) {
            double baseCap = floorDb - marginDb;
            double cap = Double.isNaN(noiseDb) ? baseCap : Math.max(baseCap, noiseDb + 4.0);
            echoDb = Math.min(echoDb, cap);
            return false;
        }

        pushRecent(loud);
        return countRecentLoud() >= needed && isCancelling();
    }
}
