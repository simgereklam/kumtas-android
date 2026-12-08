package tr.com.kumtas.yakut.voice;

import org.junit.Test;

import tr.com.kumtas.yakut.ConversationController;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Verifies Seda v0.2 lowercase spoken-form Turkish output routing & clip normalization.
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
        assertEquals(0.08f, max, 0.001f);
        float[] loud = SedaTurkishRecognizer.normalizeForSeda(new float[]{-0.9f, 0.9f});
        assertEquals(-1f, loud[0], 0f);
        assertEquals(1f, loud[1], 0f);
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

        // Direct Turkish page opening without "Yakut"
        assertEquals("kurumsal.html", ConversationController.matchNavigationPage("kurumsal"));
        assertTrue(ConversationController.isExplicitPageCommand("kurumsal"));
        assertEquals("kurumsal.html", ConversationController.matchNavigationPage("kurumsal sayfasını aç"));
        assertTrue(ConversationController.isExplicitPageCommand("kurumsal sayfasını aç"));
        assertEquals("projelerimiz.html", ConversationController.matchNavigationPage("projelerimiz"));
        assertTrue(ConversationController.isExplicitPageCommand("projelerimiz"));
        assertEquals("sohbet.html", ConversationController.matchNavigationPage("sohbet"));
        assertTrue(ConversationController.isExplicitPageCommand("sohbet"));

        // Transcript repair on common Seda/Whisper phonetic variants
        assertEquals("Kumtaş inşaat", ConversationController.repairKumtasTranscript("komutaş inşaat"));
        assertEquals("kurumsal", ConversationController.repairKumtasTranscript("kurum sal"));
    }
}
