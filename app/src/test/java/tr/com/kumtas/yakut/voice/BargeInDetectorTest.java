package tr.com.kumtas.yakut.voice;

import org.junit.Test;

import tr.com.kumtas.yakut.ConversationController;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class BargeInDetectorTest {

    @Test
    public void pureEchoNeverTriggersWhenAecConverged() {
        BargeInDetector det = new BargeInDetector();
        det.onPlaybackStarted(1000L);

        // Simulate 4 seconds (400 frames) of loud Emel speaker output cancelled by AEC3 (ERLE 22 dB)
        for (int f = 0; f < 400; f++) {
            long t = 1000L + f * 10L;
            boolean triggered = det.processFrame(
                    0.006f, // post-AEC residual clean RMS
                    0.180f, // raw mic RMS (loud speaker echo)
                    0.220f, // render RMS
                    0.16f,  // speech-like ZCR
                    22.0,   // ERLE 22 dB
                    true,
                    t
            );
            assertFalse("Pure echo must never trigger barge-in at frame " + f, triggered);
        }
    }

    @Test
    public void delayedWordEndEchoAtLowErleDoesNotSelfStop() {
        BargeInDetector det = new BargeInDetector();
        det.onPlaybackStarted(1000L);

        // 800ms of Emel speech at ERLE=5dB (Redmi Note 10 Pro initial phase)
        for (int f = 0; f < 80; f++) {
            assertFalse(det.processFrame(0.032f, 0.140f, 0.180f, 0.14f, 5.0, true, 1000L + f * 10L));
        }

        // Emel pauses between words (renderRms drops to 0), while 180ms delayed acoustic echo
        // is STILL arriving at the microphone for 18 frames (180ms)!
        for (int f = 80; f < 98; f++) {
            boolean triggered = det.processFrame(
                    0.035f, // leaked echo at ERLE=5dB
                    0.110f,
                    0.000f, // speaker currently between words!
                    0.15f,
                    5.0,
                    true,
                    1000L + f * 10L
            );
            assertFalse("Delayed 180ms word-end echo must never self-stop at frame " + f, triggered);
        }
    }

    @Test
    public void realUserSpeechOverConvergedAecTriggersIn140Ms() {
        BargeInDetector det = new BargeInDetector();
        det.onPlaybackStarted(1000L);

        // 800ms of clean AEC3 playback
        for (int f = 0; f < 80; f++) {
            assertFalse(det.processFrame(0.005f, 0.16f, 0.20f, 0.14f, 22.0, true, 1000L + f * 10L));
        }

        // User starts speaking ("dur" / "peki kira yardımı...") -> post-AEC jumps to 0.065f
        boolean fired = false;
        int fireFrame = -1;
        for (int f = 0; f < 25; f++) {
            long t = 1800L + f * 10L;
            if (det.processFrame(0.065f, 0.21f, 0.20f, 0.14f, 20.0, true, t)) {
                fired = true;
                fireFrame = f + 1;
                break;
            }
        }
        assertTrue("Sustained human voice over AEC3 must trigger barge-in", fired);
        assertEquals(BargeInDetector.REQUIRED_VOICED_FRAMES, fireFrame);
    }

    @Test
    public void highZcrRustleOrDeskClickIsRejected() {
        BargeInDetector det = new BargeInDetector();
        det.onPlaybackStarted(1000L);

        for (int f = 0; f < 60; f++) {
            assertFalse(det.processFrame(0.004f, 0.12f, 0.16f, 0.12f, 22.0, true, 1000L + f * 10L));
        }

        // High-ZCR paper rustle / hiss (ZCR 0.55 > MAX_HUMAN_ZCR)
        for (int f = 60; f < 100; f++) {
            assertFalse(det.processFrame(0.080f, 0.18f, 0.16f, 0.55f, 22.0, true, 1000L + f * 10L));
        }
    }

    @Test
    public void gracePeriodBlocksEarlyFalseTriggers() {
        BargeInDetector det = new BargeInDetector();
        det.onPlaybackStarted(5000L);

        // Loud transient during first 650ms unconverged grace window
        for (int f = 0; f < 65; f++) {
            assertFalse(det.processFrame(0.12f, 0.22f, 0.20f, 0.14f, 5.0, true, 5000L + f * 10L));
        }
    }

    @Test
    public void repairsWhisperKumtasMishearings() {
        assertEquals(
                "Kumtaş inşaat hakkında bilgi ver.",
                ConversationController.repairKumtasTranscript("Komutaj inşaat hakkında bilgi var.")
        );
        assertEquals(
                "Kumtaş projeleri neler?",
                ConversationController.repairKumtasTranscript("Kumtas projeleri neler?")
        );
    }
}
