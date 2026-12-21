package tr.com.kumtas.yakut.voice;

import android.content.Context;
import android.content.res.AssetManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Local Kumtaş İnşaat knowledge base backed by the bundled studio Emel MP3 recordings
 * under {@code assets/yakut-sesler/}.
 *
 * Provides 0ms offline-capable playback for all official Kumtaş website content
 * (company profile, urban transformation stages, Yarısı Bizden, rental support,
 * zoning/TAKS/KAKS, 27 material standards, 9 districts, contact details, FAQs).
 */
public final class KumtasKnowledgeBase {
    private static final String TAG = "YakutKnowledge";
    private static final String ASSET_DIR = "yakut-sesler";

    private final AssetManager assets;
    // exact phrase -> mp3 filename
    private final Map<String, String> exactPhraseToMp3 = new HashMap<>();
    // normalized phrase -> mp3 filename
    private final Map<String, String> normalizedPhraseToMp3 = new HashMap<>();
    // logical key (e.g. "adres", "bilgi-1", "malzeme-23") -> exact phrase
    private final Map<String, String> keyToPhrase = new HashMap<>();
    // Structured Turkish Q&A content bundled locally in app/src/main/assets.
    private final List<JSONObject> structuredEntries = new ArrayList<>();

    public KumtasKnowledgeBase(Context context) {
        this.assets = context.getApplicationContext().getAssets();
        loadFromAssets();
    }

    // Package-private constructor for pure JVM unit tests.
    KumtasKnowledgeBase(Map<String, String> keyMap, Map<String, String> manifestMap) {
        this.assets = null;
        if (keyMap != null) keyToPhrase.putAll(keyMap);
        if (manifestMap != null) {
            for (Map.Entry<String, String> e : manifestMap.entrySet()) {
                exactPhraseToMp3.put(e.getKey(), e.getValue());
                normalizedPhraseToMp3.put(CommandParser.normalize(e.getKey()), e.getValue());
            }
        }
    }

    private void loadFromAssets() {
        try {
            String manifestStr = readAssetText(ASSET_DIR + "/manifest.json");
            if (manifestStr != null) {
                JSONObject manifest = new JSONObject(manifestStr);
                Iterator<String> it = manifest.keys();
                while (it.hasNext()) {
                    String phrase = it.next();
                    String file = manifest.optString(phrase, "");
                    if (!file.isEmpty()) {
                        exactPhraseToMp3.put(phrase, file);
                        normalizedPhraseToMp3.put(CommandParser.normalize(phrase), file);
                    }
                }
            }
            String voiceStr = readAssetText(ASSET_DIR + "/site-voice.json");
            if (voiceStr != null) {
                JSONObject voice = new JSONObject(voiceStr);
                Iterator<String> it = voice.keys();
                while (it.hasNext()) {
                    String key = it.next();
                    String phrase = voice.optString(key, "");
                    if (!phrase.isEmpty()) {
                        keyToPhrase.put(key, phrase);
                    }
                }
            }
            // Load the full offline question/answer catalogue. Answers are text-first;
            // an existing bundled MP3 is used when its manifest contains the exact phrase,
            // otherwise the current Emel synthesis fallback speaks the local answer text.
            String bankStr = readAssetText("yakut-bilgi-bankasi.json");
            if (bankStr != null) {
                JSONObject bank = new JSONObject(bankStr);
                JSONArray entries = bank.optJSONArray("entries");
                if (entries != null) {
                    for (int i = 0; i < entries.length(); i++) {
                        JSONObject entry = entries.optJSONObject(i);
                        if (entry != null && !entry.optString("answer", "").isEmpty()) {
                            structuredEntries.add(entry);
                        }
                    }
                }
            }
            // Ensure approved full Kurumsal & Kentsel Dönüşüm studio scripts are keyed cleanly.
            for (String phrase : exactPhraseToMp3.keySet()) {
                if (phrase.startsWith("2004 yılında kurulan Kumtaş İnşaat") && !keyToPhrase.containsKey("kurumsal")) {
                    keyToPhrase.put("kurumsal", phrase);
                } else if (phrase.startsWith("Binanızı yıkmadan önce haklarınızı netleştirin") && !keyToPhrase.containsKey("kentsel-donusum")) {
                    keyToPhrase.put("kentsel-donusum", phrase);
                } else if (phrase.equals("Merhaba, sizi dinliyorum.") && !keyToPhrase.containsKey("social-merhaba")) {
                    keyToPhrase.put("social-merhaba", phrase);
                } else if (phrase.equals("İyiyim, teşekkür ederim. Siz nasılsınız?") && !keyToPhrase.containsKey("social-nasilsin")) {
                    keyToPhrase.put("social-nasilsin", phrase);
                } else if (phrase.equals("Rica ederim, her zaman buradayım.") && !keyToPhrase.containsKey("social-tesekkur")) {
                    keyToPhrase.put("social-tesekkur", phrase);
                }
            }
            Log.i(TAG, "Loaded bundled Emel recordings: " + exactPhraseToMp3.size() + " MP3s, " + keyToPhrase.size() + " topics");
        } catch (Exception e) {
            Log.w(TAG, "Failed to load bundled Emel assets", e);
        }
    }

    public int getRecordingCount() {
        return exactPhraseToMp3.size();
    }

    public String getPhrase(String key, String fallback) {
        String p = keyToPhrase.get(key);
        return (p != null && !p.isEmpty()) ? p : fallback;
    }

    /**
     * Loads the bundled studio Emel MP3 bytes for {@code phrase}, or returns null if not bundled.
     */
    public byte[] loadBundledMp3(String phrase) {
        if (assets == null || phrase == null || phrase.trim().isEmpty()) return null;
        String file = exactPhraseToMp3.get(phrase.trim());
        if (file == null) {
            file = normalizedPhraseToMp3.get(CommandParser.normalize(phrase));
        }
        if (file == null || file.isEmpty()) return null;
        return readAssetBytes(ASSET_DIR + "/" + file);
    }

    /**
     * Matches official Kumtaş website questions to bundled Emel recording phrases for
     * instant 0ms playback. Returns null for open-ended chat/weather/news questions
     * so they route to the live LLM (/chat).
     */
    public List<String> matchQuestion(String rawQuestion) {
        String n = CommandParser.normalize(rawQuestion);
        if (n.isEmpty()) return null;

        // Always return the matched local Q&A answer phrase. Its exact manifest mapping
        // selects either an existing studio recording or the generated offline Emel MP3.
        // Returning the phrase is required so newly generated Q&A recordings are reachable.
        List<String> structuredAnswer = matchStructuredQuestion(n);
        if (structuredAnswer != null) {
            return structuredAnswer;
        }

        // Never intercept explicit weather / web search / dynamic queries
        if (n.contains("hava durumu") || n.contains("hava nasil") || n.contains("kac derece")
                || n.contains("dolar") || n.contains("euro") || n.contains("altin")
                || n.contains("borsa") || n.contains("haber") || n.contains("mac") || n.contains("skor")) {
            return null;
        }

        // ---- Social & identity ----
        if (n.matches("^(?:yakut )?(?:merhaba|merhabalar|selam|selamlar|alo)$")) {
            return single("social-merhaba", "dinliyorum");
        }
        if (n.matches("^(?:yakut )?(?:nasilsin|nasilsiniz|ne haber|naber)$")) {
            return single("social-nasilsin");
        }
        if (n.matches("^(?:cok )?(?:tesekkur|tesekkurler|tesekkur ederim|sag ol|sagol|sag olun|eyvallah)$")) {
            return single("social-tesekkur");
        }
        if (n.contains("sen kimsin") || n.contains("kendini tanit") || n.contains("yakut kim") || n.contains("kimsin")) {
            return single("bilgi-15");
        }

        // ---- Contact & company basics ----
        if ((n.contains("adres") || n.contains("neredesiniz") || n.contains("nerede bulunuyorsunuz"))
                && !n.contains("mail") && !n.contains("eposta") && !n.contains("e posta") && !n.contains("nasil gider")) {
            return single("adres");
        }
        if (n.contains("e posta") || n.contains("eposta") || n.contains("mail")) {
            return single("e-posta");
        }
        if (n.contains("whatsapp") || n.contains("cep numara") || n.contains("cep telefon")) {
            return single("whatsapp");
        }
        if (n.contains("ofis telefon") || n.contains("sabit telefon") || n.contains("sabit hat")) {
            return single("ofis");
        }
        if (n.contains("telefon") || n.contains("numaraniz") || n.contains("numaralar") || n.contains("iletisim bilgi")) {
            return pair("ofis", "whatsapp");
        }
        if ((n.contains("ne zaman") || n.contains("hangi yil") || n.contains("kac yil")) && n.contains("kurul")) {
            return single("kurulus");
        }

        // ---- Company profile & pages ----
        if (n.contains("kurumsal") || n.contains("hakkinizda") || n.contains("hakkimizda")
                || n.equals("kumtas") || n.equals("kumtas insaat")
                || ((n.contains("kumtas") || n.contains("sirket") || n.contains("firma"))
                && (n.contains("bilgi") || n.contains("hakkinda") || n.contains("anlat") || n.contains("tanit") || n.contains("ne is")))) {
            return single("kurumsal", "bilgi-14");
        }
        if (n.contains("kentsel donusum") || n.contains("kentsel donusme")) {
            // Check district-specific kentsel dönüşüm first
            List<String> district = matchDistrict(n);
            if (district != null) return district;
            if (n.contains("sure") || n.contains("ne kadar surer")) return single("sure");
            if (n.contains("malik hak")) return single("malik-haklari");
            if (n.contains("yarisi bizden") || n.contains("hibe") || n.contains("destek")) return single("bilgi-1");
            if (n.contains("kira")) return single("bilgi-2");
            if (n.contains("asama") || n.contains("nasil") || n.contains("bilgi") || n.contains("anlat") || n.contains("nedir") || n.equals("kentsel donusum")) {
                return single("kentsel-donusum");
            }
        }
        if (n.contains("hizmetler") && (n.contains("neler") || n.contains("bilgi") || n.contains("anlat") || n.contains("veriyorsunuz") || n.equals("hizmetlerimiz"))) {
            return single("hizmetlerimiz");
        }
        if (n.contains("projeler") && (n.contains("neler") || n.contains("bilgi") || n.contains("anlat") || n.equals("projelerimiz"))) {
            return single("projelerimiz");
        }
        if (n.contains("hangi ilce") || n.contains("hangi bolge") || n.contains("nerelerde calis") || n.contains("nerelerde hizmet") || n.equals("bolgeler") || n.equals("bolgelerimiz")) {
            return single("bolgeler");
        }

        // ---- Yarısı Bizden / Destek / Kira Yardımı ----
        if (n.contains("tasinma destek") || n.contains("tasinma yardim") || n.contains("tasinma")) {
            return single("bilgi-0");
        }
        if ((n.contains("is yeri") || n.contains("isyeri") || n.contains("dukkan"))
                && (n.contains("hibe") || n.contains("kredi") || n.contains("destek") || n.contains("yarisi bizden"))) {
            return single("sss-isyeri");
        }
        if (n.contains("geri odeme") || n.contains("taksit") || n.contains("faiz") || n.contains("vade") || n.contains("tufe")) {
            return single("sss-odeme");
        }
        if (n.contains("gelir sart") || n.contains("kredi puan")) {
            return single("sss-gelir");
        }
        if (n.contains("yarisi bizden") && (n.contains("ne zaman") || n.contains("uzatil") || n.contains("son tarih") || n.contains("bitiyor"))) {
            return single("bilgi-13");
        }
        if (n.contains("yarisi bizden") || (n.contains("hibe") && (n.contains("kredi") || n.contains("ne kadar") || n.contains("destek")))) {
            return single("bilgi-1");
        }
        if (n.contains("kira yardim") || n.contains("kira destek")) {
            if (n.contains("kac ay") || n.contains("ne kadar sure") || n.contains("sure")) {
                return single("bilgi-12");
            }
            return single("bilgi-2");
        }

        // ---- İmar / Hukuk / Süreç ----
        if (n.contains("6306") || (n.contains("kanun") && n.contains("riskli"))) return single("sss-kanun");
        if (n.contains("karot")) return single("sss-karot");
        if (n.contains("bina capi") || n.contains("imar durumu")) return single("bilgi-3");
        if (n.contains("e imar")) return single("bilgi-4");
        if (n.contains("taks") || n.contains("taban alani kat")) return single("bilgi-5");
        if (n.contains("kaks") || n.contains("emsal") || n.contains("kat alani kat")) return single("bilgi-6");
        if (n.contains("cekme mesafe") || n.contains("bahce mesafe")) return single("bilgi-7");
        if (n.contains("plan not")) return single("bilgi-8");
        if (n.contains("riskli yapi tespit") || n.contains("riskli bina tespit")) return single("bilgi-9");
        if (n.contains("iskan") || n.contains("yapi kullanma izin")) return single("bilgi-10");
        if (n.contains("yapi ruhsat")) return single("bilgi-11");
        if (n.contains("riskli yapi") || n.contains("riskli bina")) return single("riskli-yapi");
        if (n.contains("malik hak")) return single("malik-haklari");
        if (n.contains("malik onay") || n.contains("maliklerin onay") || n.contains("cogunluk")) return single("malik-onay");
        if (n.contains("teminat")) return single("teminat");
        if (n.contains("ucretsiz") || n.contains("ucretli mi") || n.contains("kesif ucret")) return single("ucretsiz");
        if (n.contains("ada parsel") || n.contains("ada ve parsel")) return single("ada-parsel");
        if (n.contains("metrekare") && (n.contains("korunur") || n.contains("dus") || n.contains("kayb"))) return single("metrekare-koruma");
        if (n.contains("metrekare") && (n.contains("nasil") || n.contains("belirlen") || n.contains("degerlendir"))) return single("metrekare-degeri");
        if (n.contains("on degerlendirme")) return single("on-degerlendirme");
        if (n.contains("kat karsiligi")) return single("kat-karsiligi");
        if (n.contains("sozlesme")) return single("sozlesme");
        if (n.contains("anahtar teslim")) return single("anahtar-teslim");
        if (n.contains("kat irtifak") || n.contains("nereye basvur")) return single("sss-basvuru");
        if (n.contains("basvuru") && (n.contains("nasil") || n.contains("hangi bilgi") || n.contains("yap"))) return single("basvuru");

        // ---- 27 Material Standards ----
        if (n.contains("malzeme listesi") || n.contains("hangi malzeme") || n.contains("malzemeleriniz") || n.contains("kullanilan malzeme")) {
            return single("malzeme-listesi");
        }
        if (n.contains("demir")) return single("malzeme-0");
        if (n.contains("beton")) return single("malzeme-1");
        if (n.contains("tugla yapistirici")) return single("malzeme-3");
        if (n.contains("tugla")) return single("malzeme-2");
        if (n.contains("mantolama") || n.contains("tas yunu") || n.contains("yalitim")) return single("malzeme-4");
        if (n.contains("alci")) return single("malzeme-5");
        if (n.contains("tavan boya")) return single("malzeme-7");
        if (n.contains("dis cephe boya")) return single("malzeme-9");
        if (n.contains("ic cephe boya") || n.contains("boya marka") || n.contains("hangi boya")) return single("malzeme-6");
        if (n.contains("dis cephe")) return single("malzeme-8");
        if (n.contains("pimapen") || n.contains("pvc") || n.contains("dograma") || n.contains("pencere")) return single("malzeme-10");
        if (n.contains("seramik yapistirici")) return single("malzeme-12");
        if (n.contains("seramik") || n.contains("fayans")) return single("malzeme-11");
        if (n.contains("parke")) return single("malzeme-13");
        if (n.contains("kombi")) return single("malzeme-14");
        if (n.contains("yerden isitma") || n.contains("isitma sistem")) return single("malzeme-15");
        if (n.contains("klima") || n.contains("ankastre") || n.contains("davlumbaz") || n.contains("firin")) return single("malzeme-16");
        if (n.contains("ic kapi") || n.contains("oda kapi")) return single("malzeme-17");
        if (n.contains("armatur") || n.contains("lavabo") || n.contains("klozet") || n.contains("musluk") || n.contains("banyo")) return single("malzeme-18");
        if (n.contains("elektrik malzeme") || n.contains("elektrik tesisat")) return single("malzeme-19");
        if (n.contains("sihhi tesisat") || n.contains("sessiz boru") || n.contains("su tesisat")) return single("malzeme-20");
        if (n.contains("diafon") || n.contains("diyafon")) return single("malzeme-21");
        if (n.contains("celik kapi")) return single("malzeme-22");
        if (n.contains("asansor")) return single("malzeme-23");
        if (n.contains("merdiven") || n.contains("sahanlik") || n.contains("mermer")) return single("malzeme-24");
        if (n.contains("aydinlatma")) return single("malzeme-25");
        if (n.contains("mutfak") && (n.contains("dolap") || n.contains("kapak") || n.contains("malzeme") || n.contains("nasil"))) return single("malzeme-26");

        // ---- Standalone district queries ----
        List<String> districtOnly = matchDistrict(n);
        if (districtOnly != null && (n.contains("bilgi") || n.contains("anlat") || n.contains("hizmet") || n.contains("bina") || n.split(" ").length <= 2)) {
            return districtOnly;
        }

        return null;
    }

    private List<String> matchDistrict(String n) {
        if (n.contains("bahcelievler")) return single("bahcelievler-kentsel-donusum");
        if (n.contains("bagcilar")) return single("bagcilar-kentsel-donusum");
        if (n.contains("bakirkoy")) return single("bakirkoy-kentsel-donusum");
        if (n.contains("avcilar")) return single("avcilar-kentsel-donusum");
        if (n.contains("esenler")) return single("esenler-kentsel-donusum");
        if (n.contains("gungoren")) return single("gungoren-kentsel-donusum");
        if (n.contains("kucukcekmece")) return single("kucukcekmece-kentsel-donusum");
        if (n.contains("yenibosna")) return single("yenibosna-kentsel-donusum");
        if (n.contains("zeytinburnu")) return single("zeytinburnu-kentsel-donusum");
        return null;
    }

    private boolean hasBundledMapping(String phrase) {
        if (phrase == null) return false;
        String p = phrase.trim();
        return exactPhraseToMp3.containsKey(p)
                || normalizedPhraseToMp3.containsKey(CommandParser.normalize(p));
    }

    /**
     * High-confidence matching against the bundled question bank.
     * Exact question/alias matches win; keyword matching requires multiple signals
     * to avoid answering unrelated questions from a single generic word.
     */
    private List<String> matchStructuredQuestion(String normalizedQuestion) {
        if (normalizedQuestion == null || normalizedQuestion.isEmpty() || structuredEntries.isEmpty()) return null;
        JSONObject best = null;
        double bestScore = 0.0;
        for (JSONObject entry : structuredEntries) {
            double score = 0.0;
            String question = CommandParser.normalize(entry.optString("question", ""));
            if (!question.isEmpty()) {
                if (normalizedQuestion.equals(question)) score = Math.max(score, 14.0);
                else if (normalizedQuestion.contains(question) || question.contains(normalizedQuestion)) score = Math.max(score, 8.0);
            }
            JSONArray aliases = entry.optJSONArray("aliases");
            if (aliases != null) {
                for (int i = 0; i < aliases.length(); i++) {
                    String alias = CommandParser.normalize(aliases.optString(i, ""));
                    if (alias.isEmpty()) continue;
                    if (normalizedQuestion.equals(alias)) score = Math.max(score, 15.0);
                    else if (alias.length() >= 7 && normalizedQuestion.contains(alias)) score = Math.max(score, 10.0);
                    else if (normalizedQuestion.length() >= 8 && alias.contains(normalizedQuestion)) score = Math.max(score, 7.0);
                }
            }
            JSONArray keywords = entry.optJSONArray("keywords");
            int keywordHits = 0;
            if (keywords != null) {
                for (int i = 0; i < keywords.length(); i++) {
                    String keyword = CommandParser.normalize(keywords.optString(i, ""));
                    if (!keyword.isEmpty() && normalizedQuestion.contains(keyword)) {
                        keywordHits++;
                        score += keyword.length() >= 7 ? 2.4 : 1.5;
                    }
                }
            }
            // Require either an explicit question/alias match or at least two topic signals.
            if (score > bestScore && (score >= 7.0 || keywordHits >= 2)) {
                bestScore = score;
                best = entry;
            }
        }
        if (best == null) return null;
        String answer = best.optString("answer", "").trim();
        if (answer.isEmpty()) return null;
        return Collections.singletonList(answer);
    }

    private List<String> single(String... keys) {
        for (String k : keys) {
            String p = keyToPhrase.get(k);
            if (p != null && !p.isEmpty()) {
                return Collections.singletonList(p);
            }
        }
        return null;
    }

    private List<String> pair(String key1, String key2) {
        String p1 = keyToPhrase.get(key1);
        String p2 = keyToPhrase.get(key2);
        if (p1 != null && p2 != null) return Arrays.asList(p1, p2);
        if (p1 != null) return Collections.singletonList(p1);
        if (p2 != null) return Collections.singletonList(p2);
        return null;
    }

    private String readAssetText(String path) {
        byte[] bytes = readAssetBytes(path);
        return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
    }

    private byte[] readAssetBytes(String path) {
        try (InputStream in = assets.open(path); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }
}
