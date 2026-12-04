package tr.com.kumtas.yakut.voice;

import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class KumtasKnowledgeBaseTest {

    private KumtasKnowledgeBase sampleKb() {
        Map<String, String> keys = new HashMap<>();
        keys.put("adres", "Merkez adresimiz Kocasinan Merkez Mahallesi, Mahmutbey Caddesi, numara iki yüz kırk beş bölü A, Bahçelievler, İstanbul.");
        keys.put("malzeme-23", "Asansör: Schindler.");
        keys.put("bilgi-1", "Bakanlığın Şubat iki bin yirmi altı açıklamasına göre bir konut için sekiz yüz yetmiş beş bin lira hibe.");
        keys.put("bahcelievler-kentsel-donusum", "Bahçelievler Kentsel Dönüşüm sayfasındayız.");
        keys.put("kentsel-donusum", "Binanızı yıkmadan önce haklarınızı netleştirin.");
        keys.put("kurumsal", "2004 yılında kurulan Kumtaş İnşaat.");
        return new KumtasKnowledgeBase(keys, new HashMap<>());
    }

    @Test
    public void matchesOfficialKumtasTopicsLocally() {
        KumtasKnowledgeBase kb = sampleKb();
        List<String> addr = kb.matchQuestion("Ofis adresiniz nerede?");
        assertNotNull(addr);
        assertTrue(addr.get(0).contains("Kocasinan"));

        List<String> elevator = kb.matchQuestion("Asansör hangi marka kullanıyorsunuz?");
        assertNotNull(elevator);
        assertEquals("Asansör: Schindler.", elevator.get(0));

        List<String> yari = kb.matchQuestion("Yarısı bizden hibe desteği ne kadar?");
        assertNotNull(yari);
        assertTrue(yari.get(0).contains("hibe"));

        List<String> district = kb.matchQuestion("Bahçelievler kentsel dönüşüm hakkında bilgi ver.");
        assertNotNull(district);
        assertTrue(district.get(0).contains("Bahçelievler"));

        List<String> kd = kb.matchQuestion("Kentsel dönüşüm hakkında bilgi ver.");
        assertNotNull(kd);
        assertTrue(kd.get(0).contains("Binanızı yıkmadan"));
    }

    @Test
    public void routesDynamicQuestionsToLiveChat() {
        KumtasKnowledgeBase kb = sampleKb();
        assertNull(kb.matchQuestion("Bugün İstanbul'da hava durumu nasıl?"));
        assertNull(kb.matchQuestion("Dolar bugün kaç lira oldu?"));
    }
}
