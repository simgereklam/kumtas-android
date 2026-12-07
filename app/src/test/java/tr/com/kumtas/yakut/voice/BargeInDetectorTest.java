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

        // Simulate 4 seconds (400 frames) of loud Emel speaker output cancelled by AEC3 (Ham 0.22 -> Tmz 0.004)
        for (int f = 0; f < 400; f++) {
            long t = 1000L + f * 10L;
            boolean triggered = det.processFrame(
                    0.004f, // post-AEC residual clean RMS
                    0.220f, // raw mic RMS (loud speaker echo)
                    0.220f, // render RMS
                    0.16f,  // speech-like ZCR
                    12.0,   // ERLE 12 dB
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

        // 800ms of Emel speech at low ERLE=4dB (poorly converged echo leakage)
        for (int f = 0; f < 80; f++) {
            assertFalse(det.processFrame(0.032f, 0.090f, 0.180f, 0.14f, 4.0, true, 1000L + f * 10L));
        }

        // Emel pauses between words (renderRms drops to 0), while 180ms delayed acoustic echo
        // is STILL arriving at the microphone for 18 frames (180ms)!
        for (int f = 80; f < 98; f++) {
            boolean triggered = det.processFrame(
                    0.035f, // leaked echo at ERLE=4dB
                    0.090f,
                    0.000f, // speaker currently between words!
                    0.15f,
                    4.0,
                    true,
                    1000L + f * 10L
            );
            assertFalse("Delayed 180ms word-end echo must never self-stop at frame " + f, triggered);
        }
    }

    @Test
    public void shortNormalVolumeDurAndSusTriggerIn80Ms() {
        BargeInDetector det = new BargeInDetector();
        det.onPlaybackStarted(1000L);

        // 500ms of clean AEC3 playback (Ham 0.22 -> Tmz 0.003)
        for (int f = 0; f < 50; f++) {
            assertFalse(det.processFrame(0.003f, 0.22f, 0.20f, 0.14f, 12.0, true, 1000L + f * 10L));
        }

        // User says normal-volume "dur" (0.024f) or sibilant "sus" (ZCR 0.56f) for just 100ms
        boolean fired = false;
        int fireFrame = -1;
        for (int f = 0; f < 15; f++) {
            long t = 1500L + f * 10L;
            if (det.processFrame(0.024f, 0.23f, 0.20f, 0.56f, 12.0, true, t)) {
                fired = true;
                fireFrame = f + 1;
                break;
            }
        }
        assertTrue("Short normal-volume dur/sus over AEC3 must trigger barge-in", fired);
        assertEquals(BargeInDetector.REQUIRED_VOICED_FRAMES, fireFrame);
    }

    @Test
    public void extremeUltrasonicStaticIsRejected() {
        BargeInDetector det = new BargeInDetector();
        det.onPlaybackStarted(1000L);

        for (int f = 0; f < 50; f++) {
            assertFalse(det.processFrame(0.004f, 0.12f, 0.16f, 0.12f, 12.0, true, 1000L + f * 10L));
        }

        // Extreme Nyquist static / scratch (ZCR 0.94 > MAX_HUMAN_ZCR 0.88)
        for (int f = 50; f < 90; f++) {
            assertFalse(det.processFrame(0.080f, 0.18f, 0.16f, 0.94f, 12.0, true, 1000L + f * 10L));
        }
    }

    @Test
    public void sibilantSusTriggersIn40MsOverAec3() {
        BargeInDetector det = new BargeInDetector();
        det.onPlaybackStarted(1000L);

        // Normal converged AEC3 playback (Ham 0.14 -> Tmz 0.002)
        for (int f = 0; f < 50; f++) {
            assertFalse(det.processFrame(0.002f, 0.14f, 0.16f, 0.14f, 10.0, true, 1000L + f * 10L));
        }

        // Crisp sibilant "sus" (ZCR 0.78, RMS 0.0095 over Tmz 0.002) must trigger in 40ms!
        boolean susFired = false;
        for (int f = 50; f < 58; f++) {
            if (det.processFrame(0.0095f, 0.14f, 0.16f, 0.78f, 10.0, true, 1000L + f * 10L)) {
                susFired = true;
                break;
            }
        }
        assertTrue("Sibilant 'sus' over AEC3 must trigger capture cleanly", susFired);
    }

    @Test
    public void gracePeriodBlocksEarlyFalseTriggers() {
        BargeInDetector det = new BargeInDetector();
        det.onPlaybackStarted(5000L);

        // Loud transient during first 480ms unconverged grace window
        for (int f = 0; f < 48; f++) {
            assertFalse(det.processFrame(0.12f, 0.22f, 0.20f, 0.14f, 4.0, true, 5000L + f * 10L));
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
        assertEquals(
                "Kumtaş inşaat hakkında",
                ConversationController.repairKumtasTranscript("kum taşı inşaat hakkında")
        );
        assertEquals(
                "bugün hava durumu nasıl ?",
                ConversationController.repairKumtasTranscript("bugün ha o duru nasıl ?")
        );
        assertEquals(
                "Kumtaş inşaat",
                ConversationController.repairKumtasTranscript("KUM TAŞI inşaat")
        );
        assertEquals(
                "Kumtaş hakkında bilgi ver",
                ConversationController.repairKumtasTranscript("Gümtaş hakkında bilgi var")
        );
    }

    @Test
    public void detectsLiveWeatherAndWebResearch() {
        assertTrue(ConversationController.needsLiveWebResearch("Hava durumu nasıl?"));
        assertTrue(ConversationController.needsLiveWebResearch("İstanbul'da bugün hava nasıl?"));
        assertTrue(ConversationController.needsLiveWebResearch("Dolar kaç lira?"));
        assertFalse(ConversationController.needsLiveWebResearch("Kumtaş inşaat hakkında bilgi ver."));
    }

    @Test
    public void latchesAecLockAtZeroErleAndCatchesRepeatDurAcrossResumes() {
        BargeInDetector det = new BargeInDetector();
        det.onPlaybackStarted(1000L);
        assertFalse(det.isAecSessionLocked());

        // Real Redmi Note 10 Pro telemetry: ERLE:0dB Dly:312ms | Ham:0.093 Tmz:0.001
        for (int f = 0; f < 40; f++) {
            assertFalse(det.processFrame(0.001f, 0.093f, 0.140f, 0.15f, 0.0, true, 1000L + f * 10L));
        }
        assertTrue("AEC3 session lock must latch once Ham->Tmz suppression proves convergence", det.isAecSessionLocked());

        // Pause & resume ("devam et"), then user says soft-normal "dur" (0.015f) even when Emel is quieter (Ham:0.04)
        det.onPlaybackStopped();
        det.onPlaybackStarted(3000L);
        for (int f = 0; f < 30; f++) {
            assertFalse(det.processFrame(0.001f, 0.040f, 0.080f, 0.14f, 0.0, true, 3000L + f * 10L));
        }
        boolean fired = false;
        for (int f = 0; f < 10; f++) {
            if (det.processFrame(0.015f, 0.055f, 0.080f, 0.22f, 0.0, true, 3300L + f * 10L)) {
                fired = true;
                break;
            }
        }
        assertTrue("Repeat dur after pause/resume must reliably trigger capture", fired);
    }
}
