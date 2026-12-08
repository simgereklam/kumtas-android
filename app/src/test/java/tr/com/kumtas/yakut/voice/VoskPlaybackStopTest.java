package tr.com.kumtas.yakut.voice;

import org.junit.Test;

import tr.com.kumtas.yakut.ConversationController;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class VoskPlaybackStopTest {

    @Test
    public void matchesOnlyExplicitStopCommandsSusDurKonusma() {
        String own = "Kumtaş İnşaat iki bin dört yılından bu yana kentsel dönüşüm projeleri yürütmektedir.";
        assertEquals("dur", VoskCommandRecognizer.matchPlaybackStopWord("dur", own));
        assertEquals("sus", VoskCommandRecognizer.matchPlaybackStopWord("sus", own));
        assertEquals("sus", VoskCommandRecognizer.matchPlaybackStopWord("süs", own));
        assertEquals("sussun", VoskCommandRecognizer.matchPlaybackStopWord("sussun", own));
        assertEquals("konusma", VoskCommandRecognizer.matchPlaybackStopWord("konuşma", own));
        assertEquals("durdur", VoskCommandRecognizer.matchPlaybackStopWord("durdur", own));
        assertEquals("durdu", VoskCommandRecognizer.matchPlaybackStopWord("durdu", own));
        assertTrue(VoskCommandRecognizer.isPureStopCommand("dur"));
        assertTrue(VoskCommandRecognizer.isPureStopCommand("sus"));
        assertTrue(VoskCommandRecognizer.isPureStopCommand("konuşma"));
        assertFalse(VoskCommandRecognizer.isPureStopCommand("projelerimiz dur"));
    }

    @Test
    public void neverStopsOnNonCommandWordsLikeProjeProjelerimizOrKurumsal() {
        String own = "İstanbul'da bugün hava durumu parçalı bulutlu ve on sekiz derece.";
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("proje", own).isEmpty());
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("projelerimiz", own).isEmpty());
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("kurumsal", own).isEmpty());
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("kurumsal sayfasını aç", own).isEmpty());
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("kentsel dönüşüm", own).isEmpty());
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("yakut", own).isEmpty());
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("hava durumu", own).isEmpty());
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("durum", own).isEmpty());
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("kumtaş inşaat", own).isEmpty());
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("", own).isEmpty());
    }

    @Test
    public void blocksStopWordIfEmelLiterallySaidItInCurrentSentence() {
        String own = "Burada bir saniye dur ve belgeyi kontrol et.";
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("dur", own).isEmpty());
        assertEquals("sus", VoskCommandRecognizer.matchPlaybackStopWord("sus", own));
    }

    @Test
    public void matchesOnlyExplicitPausedResumeCommandsKonusDevamEtAnlat() {
        assertEquals("konus", VoskCommandRecognizer.matchPausedResumeWord("konuş"));
        assertEquals("devam et", VoskCommandRecognizer.matchPausedResumeWord("devam et"));
        assertEquals("devam", VoskCommandRecognizer.matchPausedResumeWord("devam"));
        assertEquals("anlat", VoskCommandRecognizer.matchPausedResumeWord("anlat"));
        assertTrue(VoskCommandRecognizer.matchPausedResumeWord("projelerimiz").isEmpty());
        assertTrue(VoskCommandRecognizer.matchPausedResumeWord("kurumsal sayfasını aç").isEmpty());
        assertTrue(VoskCommandRecognizer.matchPausedResumeWord("dur").isEmpty());
    }

    @Test
    public void opensKurumsalAndProjePagesWithoutYakutPrefix() {
        assertEquals("kurumsal.html", ConversationController.matchNavigationPage("kurumsal"));
        assertTrue(ConversationController.isExplicitPageCommand("kurumsal"));
        assertEquals("kurumsal.html", ConversationController.matchNavigationPage("kurumsal sayfasını aç"));
        assertTrue(ConversationController.isExplicitPageCommand("kurumsal sayfasını aç"));
        assertEquals("projelerimiz.html", ConversationController.matchNavigationPage("proje"));
        assertTrue(ConversationController.isExplicitPageCommand("proje"));
        assertEquals("projelerimiz.html", ConversationController.matchNavigationPage("projelerimiz"));
        assertTrue(ConversationController.isExplicitPageCommand("projelerimiz"));
        assertEquals("sohbet.html", ConversationController.matchNavigationPage("sohbet"));
        assertTrue(ConversationController.isExplicitPageCommand("sohbet"));
        assertEquals("kurumsal", ConversationController.repairKumtasTranscript("kurum sal"));
        assertEquals("projelerimiz", ConversationController.repairKumtasTranscript("proje lerimiz"));
    }
}
