package tr.com.kumtas.yakut.voice;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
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
    }

    @Test
    public void neverStopsOnNonCommandWordsLikeProjelerimizOrDurum() {
        String own = "İstanbul'da bugün hava durumu parçalı bulutlu ve on sekiz derece.";
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("projelerimiz", own).isEmpty());
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("kentsel dönüşüm", own).isEmpty());
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("yakut", own).isEmpty());
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("bekle", own).isEmpty());
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("yeter", own).isEmpty());
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("hava durumu", own).isEmpty());
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("durum", own).isEmpty());
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("durak", own).isEmpty());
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
        assertTrue(VoskCommandRecognizer.matchPausedResumeWord("dur").isEmpty());
    }
}
