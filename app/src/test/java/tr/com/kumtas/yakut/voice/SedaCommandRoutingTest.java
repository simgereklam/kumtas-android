package tr.com.kumtas.yakut.voice;

import org.junit.Test;

import tr.com.kumtas.yakut.ConversationController;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Verifies Seda v0.2-tiny lowercase spoken-form Turkish output routing & clip normalization.
 */
public class SedaCommandRoutingTest {

    @Test
    public void normalizeForSedaAmplifiesSoftPostAec3AudioWithoutClipping() {
        float[] soft = new float[1600];
        for (int i = 0; i < soft.length; i++) {
            soft[i] = (float) (0.04 * Math.sin(2.0 * Math.PI * 300.0 * i / 16000.0));
        }
        float[] norm = SedaTurkishRecognizer.normalizeForSeda(soft);
        assertEquals(soft.length, norm.length);
        float max = 0f;
        for (float v : norm) {
            if (Math.abs(v) > max) max = Math.abs(v);
        }
        assertTrue("Normalized peak should reach ~0.72 without clipping", max >= 0.65f && max <= 1.0f);
    }

    @Test
    public void sedaLowercaseTurkishCommandsRouteAccurately() {
        // Playback stop commands in Seda's lowercase spoken form
        assertEquals(CommandParser.Action.PAUSE_STOP,
                CommandParser.parse("dur", false, true, false, "merhaba hoş geldiniz").action);
        assertEquals(CommandParser.Action.PAUSE_STOP,
                CommandParser.parse("sus", false, true, false, "merhaba hoş geldiniz").action);
        assertEquals(CommandParser.Action.PAUSE_STOP,
                CommandParser.parse("süs", false, true, false, "merhaba hoş geldiniz").action);
        assertEquals(CommandParser.Action.PAUSE_STOP,
                CommandParser.parse("konuşma", false, true, false, "merhaba hoş geldiniz").action);
        assertEquals(CommandParser.Action.PAUSE_STOP,
                CommandParser.parse("hoş geldiniz dur", false, true, false, "merhaba hoş geldiniz").action);

        // Paused resume command
        assertEquals(CommandParser.Action.RESUME,
                CommandParser.parse("devam et", false, false, true, "").action);

        // Direct Turkish page opening without "Yakut" (including "örnek proje" never misparsed as DUR!)
        assertEquals("kurumsal.html", ConversationController.matchNavigationPage("kurumsal"));
        assertTrue(ConversationController.isExplicitPageCommand("kurumsal"));
        assertEquals("kurumsal.html", ConversationController.matchNavigationPage("kurumsal sayfasını aç"));
        assertTrue(ConversationController.isExplicitPageCommand("kurumsal sayfasını aç"));
        assertEquals("projelerimiz.html", ConversationController.matchNavigationPage("projelerimiz"));
        assertTrue(ConversationController.isExplicitPageCommand("projelerimiz"));
        assertEquals("projelerimiz.html", ConversationController.matchNavigationPage("örnek proje"));
        assertTrue(ConversationController.isExplicitPageCommand("örnek proje"));
        assertEquals(CommandParser.Action.NONE, CommandParser.parse("örnek proje", false, true, false, "").action);
        assertEquals("sohbet.html", ConversationController.matchNavigationPage("sohbet"));
        assertTrue(ConversationController.isExplicitPageCommand("sohbet"));

        // Transcript repair on common Seda/Whisper phonetic variants
        assertEquals("Kumtaş inşaat", ConversationController.repairKumtasTranscript("komutaş inşaat"));
        assertEquals("kurumsal", ConversationController.repairKumtasTranscript("kurum sal"));
    }

    @Test
    public void naturalSileroBargeInTrackerAndConditionerWorkCleanly() {
        AudioConditioner cond = new AudioConditioner();
        float[] quiet = new float[512];
        float[] loud = new float[512];
        for (int i = 0; i < 512; i++) {
            quiet[i] = (i % 2 == 0) ? 0.005f : -0.005f;
            loud[i] = (float) (0.28 * Math.sin(2.0 * Math.PI * i / 32.0));
        }
        cond.process(quiet, true, 1.0f);
        float[] outLoud = cond.process(loud, true, 1.0f);
        float maxLoud = 0f;
        for (float v : outLoud) maxLoud = Math.max(maxLoud, Math.abs(v));
        assertTrue("Conditioner must never clip loud vowel after quiet frame: " + maxLoud, maxLoud <= 0.86f);

        NaturalBargeInTracker tracker = new NaturalBargeInTracker();
        long t = 1000L;
        tracker.evaluateFrame(0f, 0f, true, true, 0.0025f, t);
        t += 450L; // past 380ms post-resume grace
        for (int i = 0; i < 60; i++) {
            assertTrue("Zero echo must never fire", !tracker.evaluateFrame(0.01f, 0.0003f, true, true, 0.0025f, t).triggered);
            t += 32L;
        }
        boolean fired = false;
        for (int f = 1; f <= 5; f++) {
            fired = tracker.evaluateFrame(0.92f, 0.04f, true, true, 0.0025f, t).triggered;
            t += 32L;
        }
        assertTrue("5 consecutive human-voice frames (160ms) must fire barge-in", fired);
        assertTrue("Voice page navigation must be enabled for real website", ConversationController.VOICE_PAGE_NAVIGATION_ENABLED);
    }
}
