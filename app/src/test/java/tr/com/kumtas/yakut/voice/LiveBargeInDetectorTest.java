package tr.com.kumtas.yakut.voice;

import org.junit.Test;

import tr.com.kumtas.yakut.ConversationController;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class LiveBargeInDetectorTest {

    @Test
    public void neverFalseTriggersOnLoudEmelEchoWithRedmiTelemetry() {
        LiveBargeInDetector det = new LiveBargeInDetector();
        // 300ms quiet room learning (~0.002 RMS = -54 dBFS)
        for (int i = 0; i < 10; i++) {
            det.observeQuiet(LiveBargeInDetector.rmsToDb(0.002));
        }

        // 3 seconds of loud Emel speech (render=-17 dBFS, raw=-15 dBFS, post-AEC3=-52..-46 dBFS)
        for (int i = 0; i < 100; i++) {
            double cleanRms = (i % 7 == 0) ? 0.005 : 0.002;
            boolean hit = det.feed(
                    LiveBargeInDetector.rmsToDb(cleanRms),
                    LiveBargeInDetector.rmsToDb(0.14),
                    LiveBargeInDetector.rmsToDb(0.18)
            );
            assertFalse("Emel echo frame " + i + " must never self-trigger barge-in", hit);
        }
        assertTrue(det.isCancelling());
    }

    @Test
    public void triggersWithin120msWhenUserSaysDurOrSusOverEmel() {
        LiveBargeInDetector det = new LiveBargeInDetector();
        for (int i = 0; i < 10; i++) {
            det.observeQuiet(LiveBargeInDetector.rmsToDb(0.002));
        }
        // 600ms normal Emel speech so AEC3 coupling & ERLE settle
        for (int i = 0; i < 20; i++) {
            assertFalse(det.feed(
                    LiveBargeInDetector.rmsToDb(0.0025),
                    LiveBargeInDetector.rmsToDb(0.14),
                    LiveBargeInDetector.rmsToDb(0.18)
            ));
        }

        // User says "dur" or "sus" over Emel (post-AEC3 jumps to 0.030 = -30.5 dBFS)
        boolean fired = false;
        int framesUntilFire = 0;
        for (int i = 1; i <= 6; i++) {
            boolean hit = det.feed(
                    LiveBargeInDetector.rmsToDb(0.030),
                    LiveBargeInDetector.rmsToDb(0.14),
                    LiveBargeInDetector.rmsToDb(0.20)
            );
            if (hit) {
                fired = true;
                framesUntilFire = i;
                break;
            }
        }
        assertTrue("User voice over Emel must trigger barge-in", fired);
        assertEquals("Should trigger right at 3 x 30ms = 90ms", 3, framesUntilFire);
    }

    @Test
    public void failSafeBlocksBargeInWhenAec3IsNotCancelling() {
        LiveBargeInDetector det = new LiveBargeInDetector();
        for (int i = 0; i < 10; i++) {
            det.observeQuiet(LiveBargeInDetector.rmsToDb(0.002));
        }
        // Unconverged AEC3 (raw=-16 dBFS, clean=-18 dBFS -> ERLE only 2 dB < 10 dB!)
        for (int i = 0; i < 40; i++) {
            boolean hit = det.feed(
                    LiveBargeInDetector.rmsToDb(0.12),
                    LiveBargeInDetector.rmsToDb(0.14),
                    LiveBargeInDetector.rmsToDb(0.16)
            );
            assertFalse("Must never fire when AEC3 ERLE < 10 dB", hit);
        }
        assertFalse(det.isCancelling());
    }

    @Test
    public void coldStartWith316msDelayNeverFalseTriggersThenDetectsBargeIn() {
        LiveBargeInDetector det = new LiveBargeInDetector();
        for (int i = 0; i < 10; i++) {
            det.observeQuiet(LiveBargeInDetector.rmsToDb(0.002));
        }
        // Frames 1..10 (0..300ms): Emel starts speaking, sound hasn't arrived at mic yet (316ms delay)
        for (int i = 0; i < 10; i++) {
            assertFalse(det.feed(
                    LiveBargeInDetector.rmsToDb(0.002),
                    LiveBargeInDetector.rmsToDb(0.14),
                    LiveBargeInDetector.rmsToDb(0.002)
            ));
        }
        // Frames 11..18 (330..540ms): Sound arrives, AEC3 still converging (ERLE ~ 2 dB) -> must NOT false-trigger!
        for (int i = 0; i < 8; i++) {
            assertFalse(det.feed(
                    LiveBargeInDetector.rmsToDb(0.12),
                    LiveBargeInDetector.rmsToDb(0.14),
                    LiveBargeInDetector.rmsToDb(0.16)
            ));
        }
        // Frames 19..35: AEC3 locks (post-AEC3 drops to 0.002) -> ERLE learned, zero false trigger
        for (int i = 0; i < 17; i++) {
            assertFalse(det.feed(
                    LiveBargeInDetector.rmsToDb(0.002),
                    LiveBargeInDetector.rmsToDb(0.14),
                    LiveBargeInDetector.rmsToDb(0.18)
            ));
        }
        assertTrue(det.isCancelling());

        // Now user says "sus" -> triggers in 120ms (4 frames)!
        boolean hit = false;
        for (int i = 1; i <= 4; i++) {
            hit = det.feed(
                    LiveBargeInDetector.rmsToDb(0.032),
                    LiveBargeInDetector.rmsToDb(0.14),
                    LiveBargeInDetector.rmsToDb(0.20)
            );
        }
        assertTrue(hit);
    }

    @Test
    public void rejectsAmbientRoomSoundsAndEchoTransientsBelowHumanVoiceFloor() {
        LiveBargeInDetector det = new LiveBargeInDetector();
        for (int i = 0; i < 10; i++) {
            det.observeQuiet(LiveBargeInDetector.rmsToDb(0.002));
        }
        // Settle AEC3 for 20 frames (600ms)
        for (int i = 0; i < 20; i++) {
            assertFalse(det.feed(
                    LiveBargeInDetector.rmsToDb(0.0025),
                    LiveBargeInDetector.rmsToDb(0.14),
                    LiveBargeInDetector.rmsToDb(0.18)
            ));
        }
        assertTrue(det.isCancelling());
        // Ambient room noises / breathing / minor echo leaks (~0.012 RMS = -38.4 dBFS) must NEVER fire!
        for (int i = 0; i < 30; i++) {
            assertFalse("Ambient noise 0.012 RMS must never trigger barge-in",
                    det.feed(
                            LiveBargeInDetector.rmsToDb(0.012),
                            LiveBargeInDetector.rmsToDb(0.14),
                            LiveBargeInDetector.rmsToDb(0.18)
                    ));
        }
    }

    @Test
    public void directPageNavigationAndRepairWorkWithoutYakut() {
        assertEquals("kurumsal.html", ConversationController.matchNavigationPage("kurumsal"));
        assertTrue(ConversationController.isExplicitPageCommand("kurumsal"));
        assertEquals("kurumsal.html", ConversationController.matchNavigationPage("kurumsal sayfasını aç"));
        assertTrue(ConversationController.isExplicitPageCommand("kurumsal sayfasını aç"));
        assertEquals("projelerimiz.html", ConversationController.matchNavigationPage("proje"));
        assertTrue(ConversationController.isExplicitPageCommand("proje"));
        assertEquals("sohbet.html", ConversationController.matchNavigationPage("sohbet"));
        assertTrue(ConversationController.isExplicitPageCommand("sohbet"));
        assertEquals("kurumsal", ConversationController.repairKumtasTranscript("kurum sal"));
        assertEquals("projelerimiz", ConversationController.repairKumtasTranscript("proje lerimiz"));
    }
    @Test
    public void quietConfirmedSpeechIsCapturedEvenAboveTheOldNoiseFloor() {
        assertTrue(FullDuplexAec3Engine.shouldCapturePlayback(0.004f, 0.02f, true, false));
        assertTrue(FullDuplexAec3Engine.shouldCapturePlayback(0.004f, 0.02f, false, true));
        assertFalse(FullDuplexAec3Engine.shouldCapturePlayback(0.004f, 0.02f, false, false));
    }

    @Test
    public void loudUnconfirmedClipCanReachSedaButCannotStopOnKeywordScoreAlone() {
        assertTrue(FullDuplexAec3Engine.shouldCapturePlayback(0.03f, 0.02f, false, false));
        assertFalse(FullDuplexAec3Engine.allowPlaybackKeyword(false, true));
        assertFalse(FullDuplexAec3Engine.allowPlaybackKeyword(true, false));
        assertTrue(FullDuplexAec3Engine.allowPlaybackKeyword(true, true));
    }
    @Test
    public void pausedListeningUsesMeasuredTailAfterEveryStop() {
        for (int turn = 0; turn < 8; turn++) {
            assertEquals(432L, FullDuplexAec3Engine.listenDelayAfterPlayback(true, true, 1150, 1280, 312));
        }
        assertEquals(1150L, FullDuplexAec3Engine.listenDelayAfterPlayback(false, true, 1150, 1280, 312));
        assertEquals(1150L, FullDuplexAec3Engine.listenDelayAfterPlayback(true, false, 1150, 1280, 312));
    }
    @Test
    public void shortSpeakerWritesPreserveEverySampleInOrder() {
        short[] frame = new short[480];
        for (short i = 0; i < frame.length; i++) frame[i] = i;
        short[] received = new short[480];
        int[] count = {0};
        FullDuplexAec3Engine.writeCompleteFrame((samples, offset, remaining) -> {
            int written = Math.min(73, remaining);
            System.arraycopy(samples, offset, received, count[0], written);
            count[0] += written;
            return written;
        }, frame);
        assertEquals(frame.length, count[0]);
        org.junit.Assert.assertArrayEquals(frame, received);
    }

    @Test(expected = IllegalStateException.class)
    public void incompleteSpeakerFrameCannotAdvanceEchoReference() {
        FullDuplexAec3Engine.writeCompleteFrame((samples, offset, remaining) ->
                offset == 0 ? 80 : 0, new short[480]);
    }
    @Test
    public void microphoneGainRaisesQuietSpeechAndPreservesPeakHeadroom() {
        assertEquals(0.01408f, FullDuplexAec3Engine.boostMicrophone(0.01f), 0.00001f);
        assertEquals(-0.01408f, FullDuplexAec3Engine.boostMicrophone(-0.01f), 0.00001f);
        assertEquals(0f, FullDuplexAec3Engine.boostMicrophone(0f), 0f);
        assertEquals(1f, FullDuplexAec3Engine.boostMicrophone(1f), 0f);
        assertEquals(-1f, FullDuplexAec3Engine.boostMicrophone(-1f), 0f);
        for (int i = 1; i < 1000; i++) {
            float sample = i / 1000f;
            float boosted = FullDuplexAec3Engine.boostMicrophone(sample);
            assertTrue(boosted > sample && boosted < 1f);
        }
    }
}
