package tr.com.kumtas.yakut.voice;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class VoskPlaybackStopTest {

    @Test
    public void matchesImmediateDurAndSusEvenWithStrayEchoPrefixOrSuffix() {
        String own = "Kumtaş İnşaat iki bin dört yılından bu yana kentsel dönüşüm projeleri yürütmektedir.";
        assertEquals("dur", VoskCommandRecognizer.matchPlaybackStopWord("dur", own));
        assertEquals("sus", VoskCommandRecognizer.matchPlaybackStopWord("sus", own));
        assertEquals("dur", VoskCommandRecognizer.matchPlaybackStopWord("bir şey dur", own));
        assertEquals("dur", VoskCommandRecognizer.matchPlaybackStopWord("dur ne", own));
        assertEquals("sus", VoskCommandRecognizer.matchPlaybackStopWord("inşaat sus ya", own));
        assertEquals("durdur", VoskCommandRecognizer.matchPlaybackStopWord("durdur", own));
        assertEquals("durdu", VoskCommandRecognizer.matchPlaybackStopWord("durdu", own));
        assertEquals("sus", VoskCommandRecognizer.matchPlaybackStopWord("süs", own));
        assertEquals("sussun", VoskCommandRecognizer.matchPlaybackStopWord("sussun", own));
        assertEquals("bekle", VoskCommandRecognizer.matchPlaybackStopWord("bekle", own));
        assertEquals("konusma", VoskCommandRecognizer.matchPlaybackStopWord("konuşma", own));
    }

    @Test
    public void neverFalseMatchesNormalEmelWordsOrDurum() {
        String own = "İstanbul'da bugün hava durumu parçalı bulutlu ve on sekiz derece.";
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("hava durumu", own).isEmpty());
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("durum", own).isEmpty());
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("durak", own).isEmpty());
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("kumtaş inşaat", own).isEmpty());
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("", own).isEmpty());
    }

    @Test
    public void blocksStopWordIfEmelLiterallySaidItInCurrentSentence() {
        String own = "Lütfen bir dakika bekle ve belgeyi kontrol et.";
        assertTrue(VoskCommandRecognizer.matchPlaybackStopWord("bekle", own).isEmpty());
        assertEquals("dur", VoskCommandRecognizer.matchPlaybackStopWord("dur", own));
    }

    @Test
    public void matchesPlaybackWakeWordOnlyWhenEmelIsNotSayingYakut() {
        String greeting = "Merhaba, hoş geldiniz. Ben Kumtaş İnşaat dijital asistanınız Yakut.";
        String normal = "Kentsel dönüşümde kira ve taşınma destekleri sağlanmaktadır.";
        assertTrue(!VoskCommandRecognizer.matchPlaybackWakeWord("yakut", greeting));
        assertTrue(VoskCommandRecognizer.matchPlaybackWakeWord("yakut", normal));
    }
}
