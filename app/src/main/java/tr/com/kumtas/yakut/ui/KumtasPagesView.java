package tr.com.kumtas.yakut.ui;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Native Kumtaş İnşaat multi-page UI (100% standalone, zero WebView).
 * Every section card and "Dinle" button plays the corresponding bundled studio Emel MP3.
 */
public final class KumtasPagesView {

    public interface PageActionListener {
        void onSpeakTopicKey(String topicKey);
        void onNavigateTab(String tabId);
    }

    public static final String TAB_HOME = "ana_sayfa";
    public static final String TAB_CORPORATE = "kurumsal";
    public static final String TAB_TRANSFORMATION = "kentsel_donusum";
    public static final String TAB_SERVICES = "hizmetler";
    public static final String TAB_DISTRICTS = "bolgeler";
    public static final String TAB_MATERIALS = "malzemeler";
    public static final String TAB_FAQ = "sss";
    public static final String TAB_CONTACT = "iletisim";
    public static final String TAB_CHAT = "sohbet";

    private static final int COLOR_NAVY = 0xFF16477E;
    private static final int COLOR_BLUE = 0xFF1E6BB8;
    private static final int COLOR_SOFT_BLUE = 0xFFEBF3FC;
    private static final int COLOR_BORDER = 0xFFD6E2F0;
    private static final int COLOR_TEXT = 0xFF102A43;
    private static final int COLOR_MUTED = 0xFF486581;
    private static final int COLOR_GREEN = 0xFF15803D;

    private final Context ctx;
    private final PageActionListener listener;

    public KumtasPagesView(Context context, PageActionListener listener) {
        this.ctx = context;
        this.listener = listener;
    }

    public View buildPage(String tabId) {
        ScrollView scroll = new ScrollView(ctx);
        scroll.setFillViewport(true);
        LinearLayout body = new LinearLayout(ctx);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(12), dp(8), dp(12), dp(16));

        switch (tabId) {
            case TAB_CORPORATE:
                populateCorporate(body);
                break;
            case TAB_TRANSFORMATION:
                populateTransformation(body);
                break;
            case TAB_SERVICES:
                populateServices(body);
                break;
            case TAB_DISTRICTS:
                populateDistricts(body);
                break;
            case TAB_MATERIALS:
                populateMaterials(body);
                break;
            case TAB_FAQ:
                populateFaq(body);
                break;
            case TAB_CONTACT:
                populateContact(body);
                break;
            case TAB_HOME:
            default:
                populateHome(body);
                break;
        }

        scroll.addView(body, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    private void populateHome(LinearLayout root) {
        LinearLayout hero = new LinearLayout(ctx);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setBackground(rounded(COLOR_NAVY, dp(16), 0, 0));
        hero.setPadding(dp(16), dp(16), dp(16), dp(16));

        TextView badge = new TextView(ctx);
        badge.setText("2004'TEN BU YANA · 22 YILLIK GÜVEN");
        badge.setTextColor(0xFF93C5FD);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        badge.setTypeface(Typeface.DEFAULT_BOLD);

        TextView h1 = new TextView(ctx);
        h1.setText("Binanızı Yıkmadan Önce\nHaklarınızı Netleştirin");
        h1.setTextColor(Color.WHITE);
        h1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        h1.setTypeface(Typeface.DEFAULT_BOLD);
        h1.setPadding(0, dp(6), 0, dp(6));

        TextView desc = new TextView(ctx);
        desc.setText("İstanbul Avrupa Yakası'nda kat karşılığı kentsel dönüşüm, ücretsiz ön değerlendirme ve anahtar teslim bina yenileme. Yakut ile sesli sohbet edebilir veya kartlara dokunarak dinleyebilirsiniz.");
        desc.setTextColor(0xFFE0ECFA);
        desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);

        hero.addView(badge);
        hero.addView(h1);
        hero.addView(desc);

        LinearLayout heroBtns = new LinearLayout(ctx);
        heroBtns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams hbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hbLp.setMargins(0, dp(12), 0, 0);

        Button listenBtn = pillButton("Yakut'tan Dinle", 0xFF2563EB, Color.WHITE);
        listenBtn.setOnClickListener(v -> listener.onSpeakTopicKey("welcome"));
        Button chatBtn = pillButton("Canlı Sohbet", COLOR_GREEN, Color.WHITE);
        chatBtn.setOnClickListener(v -> listener.onNavigateTab(TAB_CHAT));
        heroBtns.addView(listenBtn, weighted(0, dp(4)));
        heroBtns.addView(chatBtn, weighted(dp(4), 0));
        hero.addView(heroBtns, hbLp);
        root.addView(hero, marginBottom(dp(10)));

        addSectionTitle(root, "Hızlı Erişim");
        addNavRow(root, "Kentsel Dönüşüm", "6 aşamalı süreç & Yarısı Bizden", TAB_TRANSFORMATION,
                "Kurumsal", "22 yıllık Kumtaş İnşaat", TAB_CORPORATE);
        addNavRow(root, "Malzeme Listesi", "27 resmi marka & standart", TAB_MATERIALS,
                "Hizmet Bölgeleri", "9 ilçe özel inceleme", TAB_DISTRICTS);
        addNavRow(root, "Sık Sorulanlar", "Hibe, kira, imar & 6306", TAB_FAQ,
                "İletişim & Keşif", "Bahçelievler merkez ofis", TAB_CONTACT);
    }

    private void populateCorporate(LinearLayout root) {
        addListenHeader(root, "Kurumsal · Kumtaş İnşaat", "Kurumsal Bilgiyi Dinle", "kurumsal");
        addSpeakCard(root, "2004'ten Bu Yana 22 Yıllık Tecrübe",
                "Türkiye'nin farklı bölgelerinde inşaat, taahhüt, madencilik, hafriyat, konut, ticari ve sanayi yapıları, soğuk hava depoları ve antrepolar inşa ediyoruz.",
                "kurumsal");
        addSpeakCard(root, "Bursa Şişecam Fabrikası İş Ortaklığı",
                "2004 yılından bu yana aralıksız sürekli taahhüt işleri yürütmekte olup, aynı sahada yerleşik şube ofisi ve makine parkuru bulundurmaktayız.",
                "kurumsal");
        addSpeakCard(root, "50+ Konut ve Ticari Proje",
                "50'den fazla konut ve ticari alan projesi başarıyla tamamlanmış ve hak sahiplerine teslim edilmiştir.",
                "projelerimiz");
        addSpeakCard(root, "Faaliyet Alanlarımız",
                "İnşaat taahhüt, madencilik, hafriyat, konut, ticari ve sanayi yapıları.",
                "bilgi-14");
    }

    private void populateTransformation(LinearLayout root) {
        addListenHeader(root, "Kentsel Dönüşüm Süreci", "Tüm Aşamaları Dinle", "kentsel-donusum");
        addSpeakCard(root, "Yarısı Bizden Kampanyası (2026–2027)",
                "Bir konut için 875.000 TL hibe + 875.000 TL kredi + 125.000 TL taşınma desteği. Kampanya 31 Aralık 2027'ye kadar uzatılmıştır.",
                "bilgi-1");
        addSpeakCard(root, "Kira Yardımı & İBB Ek Destekleri",
                "Bakanlık kira yardımı (riskli yapılarda 18 aya kadar) + İBB ek destekleri (oturan malik 10.000 TL, emekli 12.000 TL, oturmayan 6.500 TL).",
                "bilgi-2");
        addSpeakCard(root, "1. Aşama · Ön Görüşme",
                "İlçe, mahalle, ada parsel, daire metrekare ve bina bilgileri alınır.",
                "on-degerlendirme");
        addSpeakCard(root, "2. Aşama · İmar ve Fizibilite",
                "Arsa alanı, mevcut ruhsat, kat adedi ve yapılabilir proje modeli incelenir.",
                "imar-inceleme");
        addSpeakCard(root, "3. Aşama · Malik Bilgilendirme",
                "Kat karşılığı model, metrekare dengesi ve teslim şartları anlatılır.",
                "kat-karsiligi");
        addSpeakCard(root, "4. Aşama · Sözleşme ve Teminat",
                "Noter onaylı sözleşme, teminat ve malzeme standardı netleştirilir.",
                "sozlesme");
        addSpeakCard(root, "5. & 6. Aşama · Yıkım, Ruhsat ve Anahtar Teslim",
                "Yasal süreçler, ruhsat hazırlığı, kontrollü yıkım, kaba ve ince işler ile anahtar teslim tamamlanır.",
                "anahtar-teslim");
    }

    private void populateServices(LinearLayout root) {
        addListenHeader(root, "Hizmetlerimiz", "Hizmetleri Dinle", "hizmetlerimiz");
        addSpeakCard(root, "Ücretsiz Ön Değerlendirme", "Bina, ilçe, ada/parsel ve daire bilgileriyle ilk dönüşüm modeli ücretsiz çıkarılır.", "ucretsiz");
        addSpeakCard(root, "İmar ve Ada/Parsel İncelemesi", "Arsa alanı, imar hakkı, mevcut ruhsat ve yapılabilir proje kabaca analiz edilir.", "imar-inceleme");
        addSpeakCard(root, "Kat Karşılığı İnşaat", "Maliklerin hak kaybı yaşamaması için adil daire metrekare dengesi kurulur.", "kat-karsiligi");
        addSpeakCard(root, "Noter Onaylı Sözleşme & Teminat", "Teslim süresi, malzeme standardı, teminat ve yükümlülükler yazılı güvenceye alınır.", "teminat");
        addSpeakCard(root, "Anahtar Teslim Bina Yenileme", "Yıkım, temel, kaba inşaat, dış cephe, ince işler ve teslim tek elden yürütülür.", "anahtar-teslim");
        addSpeakCard(root, "Karot Alımı & Riskli Yapı", "Kumtaş İnşaat karot alımı hizmeti sunar; resmi tespit yetkili kuruluşla yürütülür.", "sss-karot");
    }

    private void populateDistricts(LinearLayout root) {
        addListenHeader(root, "Hizmet Bölgelerimiz (9 İlçe)", "Bölgeleri Dinle", "bolgeler");
        String[][] districts = {
                {"Bahçelievler", "Siyavuşpaşa, Çobançeşme, Hürriyet ve çevresi", "bahcelievler-kentsel-donusum"},
                {"Yenibosna", "Çobançeşme, Zafer, Hürriyet çevresi", "yenibosna-kentsel-donusum"},
                {"Bağcılar", "Güneşli, Mahmutbey, Bağlar, Demirkapı, Kirazlı", "bagcilar-kentsel-donusum"},
                {"Bakırköy", "İncirli, Osmaniye, Kartaltepe ve çevresi", "bakirkoy-kentsel-donusum"},
                {"Güngören", "Merkez, Sanayi, Tozkoparan ve çevresi", "gungoren-kentsel-donusum"},
                {"Avcılar", "Merkez, Cihangir, Denizköşkler ve çevresi", "avcilar-kentsel-donusum"},
                {"Esenler", "Menderes, Nenehatun, Fevzi Çakmak ve çevresi", "esenler-kentsel-donusum"},
                {"Küçükçekmece", "Sefaköy, Halkalı, Kanarya ve çevresi", "kucukcekmece-kentsel-donusum"},
                {"Zeytinburnu", "Merkezefendi, Sümer, Telsiz ve çevresi", "zeytinburnu-kentsel-donusum"}
        };
        for (String[] d : districts) {
            addSpeakCard(root, d[0] + " Kentsel Dönüşüm", d[1] + " — dinlemek için dokunun.", d[2]);
        }
    }

    private void populateMaterials(LinearLayout root) {
        addListenHeader(root, "Malzeme Standartları (27 Kalem)", "Tüm Listeyi Dinle", "malzeme-listesi");
        String[][] items = {
                {"İnşaat Demiri", "S420 nervürlü; Kardemir, İçtaş, Habaş veya Diler (İzmir/İran demiri kullanılmaz)", "malzeme-0"},
                {"Hazır Beton", "Bakanlık onaylı firmadan tedarik", "malzeme-1"},
                {"Tuğla & Yapıştırıcı", "Ülkü veya Kilsan delikli kırmızı tuğla · Kalekim", "malzeme-2"},
                {"Mantolama", "Filli Boya veya İzocam, 5 cm taş yünü", "malzeme-4"},
                {"Alçı & Boya", "ABS/Dalsan perlitli alçı · Marshall iç boya · Permolit tavan", "malzeme-5"},
                {"Dış Cephe & Boya", "Asaş Naturalbond kompozit · Jotun dış cephe boyası", "malzeme-8"},
                {"PVC Doğrama", "Pimapen Nirvana Premium serisi, üç camlı", "malzeme-10"},
                {"Seramik & Parke", "Bien seramik (Kalekim) · Vario Terraclick 31. sınıf 8 mm parke", "malzeme-11"},
                {"Kombi & Isıtma", "Demirdöküm Nitromix P24 yoğuşmalı kombi · Folyolu yerden ısıtma", "malzeme-14"},
                {"Klima & Ankastre", "Arçelik 12.000 BTU klima · davlumbaz, ocak ve fırın", "malzeme-16"},
                {"İç Kapı & Çelik Kapı", "Vario MDF iç kapılar · tam güvenlikli çelik kapı", "malzeme-17"},
                {"Armatür & Banyo", "ECA Bocchi veya Vitra armatür, lavabo ve klozet", "malzeme-18"},
                {"Asansör", "Schindler asansör", "malzeme-23"},
                {"Tesisat & Diafon", "TSE elektrik · 1. kalite sessiz boru · Audio görüntülü diafon", "malzeme-20"},
                {"Mutfak & Ortak Alan", "MDF High Gloss mutfak · Mermer merdiven · A sınıfı aydınlatma", "malzeme-26"}
        };
        for (String[] item : items) {
            addSpeakCard(root, item[0], item[1], item[2]);
        }
    }

    private void populateFaq(LinearLayout root) {
        addListenHeader(root, "Sık Sorulan Sorular", "Özet Dinle", "sss");
        String[][] faqs = {
                {"Yarısı Bizden Hibe & Kredi Ne Kadar?", "Konut başına 875.000 TL hibe, 875.000 TL kredi ve 125.000 TL taşınma desteği.", "bilgi-1"},
                {"İş Yeri Desteği Var mı?", "İlk iş yeri için 437.500 TL hibe, 437.500 TL kredi ve 125.000 TL taşınma desteği.", "sss-isyeri"},
                {"Kredi Geri Ödemesi Nasıl?", "Ruhsattan 2 yıl sonra başlar, 10 yıla kadar vade, ilk yıl faizsiz, sonrası yarım TÜFE.", "sss-odeme"},
                {"Gelir ve Kredi Puanı Şartı Var mı?", "Bakanlık açıklamasına göre gelir ve kredi puanı değerlendirmesi aranmaz.", "sss-gelir"},
                {"Taşınma Desteği Kime Ödenir?", "Tek seferde 125.000 TL; kiracı oturuyorsa kiracıya, aksi halde malike ödenir.", "bilgi-0"},
                {"6306 Sayılı Kanun Nedir?", "Afet riski altındaki alanların ve riskli yapıların dönüşüm hukuk çerçevesi.", "sss-kanun"},
                {"Bina Çapı (İmar Durumu) Nasıl Alınır?", "İlçe belediyesine tapu, kimlik ve dilekçeyle başvurulur.", "bilgi-3"},
                {"TAKS ve KAKS (Emsal) Nedir?", "Taban alanı ve toplam kat alanı kat sayıları — dinlemek için dokunun.", "bilgi-5"},
                {"Malik Hakları & Onay Oranı", "Arsa payı, metrekare dengesi, yasal oranlar ve sözleşme güvencesi.", "malik-haklari"},
                {"Süreç Ne Kadar Sürer?", "Malik anlaşması, proje, ruhsat ve inşaat şartlarına göre sözleşmede netleştirilir.", "sure"}
        };
        for (String[] f : faqs) {
            addSpeakCard(root, f[0], f[1], f[2]);
        }
    }

    private void populateContact(LinearLayout root) {
        addListenHeader(root, "İletişim & Ücretsiz Keşif", "İletişimi Dinle", "iletisim");

        addSpeakCard(root, "Merkez Ofis Adresi",
                "Kocasinan Merkez Mahallesi, Mahmutbey Caddesi No: 245/A, Bahçelievler / İstanbul",
                "adres");

        LinearLayout actions = new LinearLayout(ctx);
        actions.setOrientation(LinearLayout.VERTICAL);

        Button callBtn = pillButton("Ofisi Ara: 0212 955 55 99", COLOR_NAVY, Color.WHITE);
        callBtn.setOnClickListener(v -> startAction(Intent.ACTION_DIAL, "tel:02129555599"));
        actions.addView(callBtn, marginBottom(dp(8)));

        Button waBtn = pillButton("WhatsApp: 0543 181 34 85", COLOR_GREEN, Color.WHITE);
        waBtn.setOnClickListener(v -> startAction(Intent.ACTION_VIEW, "https://wa.me/905431813485"));
        actions.addView(waBtn, marginBottom(dp(8)));

        Button mailBtn = pillButton("E-posta: info@kumtas.com.tr", COLOR_BLUE, Color.WHITE);
        mailBtn.setOnClickListener(v -> startAction(Intent.ACTION_SENDTO, "mailto:info@kumtas.com.tr"));
        actions.addView(mailBtn, marginBottom(dp(8)));

        Button mapBtn = pillButton("Haritada Aç (Bahçelievler)", 0xFF334155, Color.WHITE);
        mapBtn.setOnClickListener(v -> startAction(Intent.ACTION_VIEW,
                "geo:0,0?q=Kocasinan+Merkez+Mahallesi+Mahmutbey+Caddesi+No+245A+Bahcelievler+Istanbul"));
        actions.addView(mapBtn, marginBottom(dp(8)));

        root.addView(actions);
    }

    // ---- Helpers ----

    private void addListenHeader(LinearLayout root, String titleText, String btnText, String topicKey) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView tv = new TextView(ctx);
        tv.setText(titleText);
        tv.setTextColor(COLOR_NAVY);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        tv.setTypeface(Typeface.DEFAULT_BOLD);

        Button btn = pillButton(btnText, COLOR_BLUE, Color.WHITE);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        btn.setPadding(dp(12), dp(6), dp(12), dp(6));
        btn.setOnClickListener(v -> listener.onSpeakTopicKey(topicKey));

        row.addView(tv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(btn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(row, marginBottom(dp(10)));
    }

    private void addSectionTitle(LinearLayout root, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(COLOR_NAVY);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(2), dp(4), 0, dp(6));
        root.addView(tv);
    }

    private void addSpeakCard(LinearLayout root, String heading, String body, String topicKey) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(Color.WHITE, dp(12), dp(1), COLOR_BORDER));
        card.setPadding(dp(13), dp(11), dp(13), dp(11));

        TextView h = new TextView(ctx);
        h.setText(heading);
        h.setTextColor(COLOR_NAVY);
        h.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        h.setTypeface(Typeface.DEFAULT_BOLD);

        TextView b = new TextView(ctx);
        b.setText(body);
        b.setTextColor(COLOR_TEXT);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setPadding(0, dp(4), 0, 0);

        TextView hint = new TextView(ctx);
        hint.setText("Dinlemek için dokunun");
        hint.setTextColor(COLOR_BLUE);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        hint.setPadding(0, dp(5), 0, 0);

        card.addView(h);
        card.addView(b);
        card.addView(hint);
        card.setOnClickListener(v -> listener.onSpeakTopicKey(topicKey));
        root.addView(card, marginBottom(dp(8)));
    }

    private void addNavRow(LinearLayout root, String t1, String s1, String tab1,
                           String t2, String s2, String tab2) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(navTile(t1, s1, tab1), weighted(0, dp(4)));
        row.addView(navTile(t2, s2, tab2), weighted(dp(4), 0));
        root.addView(row, marginBottom(dp(8)));
    }

    private View navTile(String title, String sub, String tabId) {
        LinearLayout tile = new LinearLayout(ctx);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setBackground(rounded(Color.WHITE, dp(12), dp(1), COLOR_BORDER));
        tile.setPadding(dp(12), dp(12), dp(12), dp(12));

        TextView t = new TextView(ctx);
        t.setText(title);
        t.setTextColor(COLOR_NAVY);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        t.setTypeface(Typeface.DEFAULT_BOLD);

        TextView s = new TextView(ctx);
        s.setText(sub);
        s.setTextColor(COLOR_MUTED);
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        s.setPadding(0, dp(3), 0, 0);

        tile.addView(t);
        tile.addView(s);
        tile.setOnClickListener(v -> listener.onNavigateTab(tabId));
        return tile;
    }

    private void startAction(String action, String uri) {
        try {
            Intent i = new Intent(action, Uri.parse(uri));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Exception ignored) {}
    }

    private Button pillButton(String text, int bg, int fg) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(fg);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setPadding(dp(12), dp(10), dp(12), dp(10));
        b.setMinHeight(0);
        b.setMinimumHeight(dp(40));
        b.setBackground(rounded(bg, dp(10), 0, 0));
        return b;
    }

    private LinearLayout.LayoutParams weighted(int l, int r) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(l, 0, r, 0);
        return lp;
    }

    private LinearLayout.LayoutParams marginBottom(int px) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, px);
        return lp;
    }

    private GradientDrawable rounded(int fill, int radius, int strokeW, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radius);
        if (strokeW > 0) d.setStroke(strokeW, strokeColor);
        return d;
    }

    private int dp(int value) {
        return Math.round(value * ctx.getResources().getDisplayMetrics().density);
    }
}
