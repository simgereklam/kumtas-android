package tr.com.kumtas.yakut.ui;

import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 100% standalone native Kumtaş İnşaat multi-page UI (zero WebView, zero internet dependency).
 * Renders real bundled Kumtaş project & kentsel dönüşüm WebP photos locally (<10ms decode)
 * and plays bundled studio Emel MP3 narration on every section card.
 */
public final class KumtasPagesView {

    public interface PageActionListener {
        void onSpeakTopicKey(String topicKey);
        void onNavigateTab(String tabId);
    }

    public static final String TAB_HOME = "ana_sayfa";
    public static final String TAB_CHAT = "sohbet";
    public static final String TAB_PROJECTS = "projelerimiz";
    public static final String TAB_TRANSFORMATION = "kentsel_donusum";
    public static final String TAB_CORPORATE = "kurumsal";
    public static final String TAB_SERVICES = "hizmetler";
    public static final String TAB_DISTRICTS = "bolgeler";
    public static final String TAB_MATERIALS = "malzemeler";
    public static final String TAB_FAQ = "sss";
    public static final String TAB_CONTACT = "iletisim";

    private static final int COLOR_NAVY = 0xFF092340;
    private static final int COLOR_BLUE = 0xFF0755A6;
    private static final int COLOR_CYAN = 0xFF00B4D8;
    private static final int COLOR_SOFT_BLUE = 0xFFEAF4FF;
    private static final int COLOR_BORDER = 0xFFD4E2F0;
    private static final int COLOR_TEXT = 0xFF102A43;
    private static final int COLOR_MUTED = 0xFF486581;
    private static final int COLOR_GREEN = 0xFF15803D;
    private static final int COLOR_ORANGE = 0xFFFF6B00;

    private static final String ASSET_IMG_DIR = "kumtas-images/";

    private static final ExecutorService IMG_EXECUTOR = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "Yakut-ImgDecode");
        t.setPriority(Thread.MIN_PRIORITY + 1);
        return t;
    });
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final LruCache<String, Bitmap> BITMAP_CACHE = new LruCache<String, Bitmap>(24 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return Math.max(1, value.getByteCount() / 1024);
        }
    };

    private final Context ctx;
    private final PageActionListener listener;

    public KumtasPagesView(Context context, PageActionListener listener) {
        this.ctx = context;
        this.listener = listener;
    }

    public View buildPage(String tabId) {
        ScrollView scroll = new ScrollView(ctx);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(0xFFF3F6FA);
        LinearLayout body = new LinearLayout(ctx);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(12), dp(8), dp(12), dp(20));

        switch (tabId) {
            case TAB_PROJECTS:
                populateProjects(body);
                break;
            case TAB_TRANSFORMATION:
                populateTransformation(body);
                break;
            case TAB_CORPORATE:
                populateCorporate(body);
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

    // ---- 1. ANA SAYFA (Hero + Gerçek Aşama Vitrini + Proje Fotoğrafları + Daire Hesaplayıcı) ----

    private void populateHome(LinearLayout root) {
        // Hero Banner with Kumtaş Vector Emblem
        LinearLayout hero = new LinearLayout(ctx);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setBackground(roundedRect(COLOR_NAVY, dp(16), 0, 0));
        hero.setPadding(dp(16), dp(16), dp(16), dp(16));

        LinearLayout brandRow = new LinearLayout(ctx);
        brandRow.setOrientation(LinearLayout.HORIZONTAL);
        brandRow.setGravity(Gravity.CENTER_VERTICAL);

        KumtasEmblemView emblem = new KumtasEmblemView(ctx);
        LinearLayout.LayoutParams embLp = new LinearLayout.LayoutParams(dp(42), dp(54));
        embLp.setMargins(0, 0, dp(12), 0);
        brandRow.addView(emblem, embLp);

        LinearLayout brandCol = new LinearLayout(ctx);
        brandCol.setOrientation(LinearLayout.VERTICAL);
        TextView brandTitle = text("KUMTAŞ İNŞAAT", 20, Color.WHITE, true);
        TextView brandSub = text("GÜVENLE YÜKSELEN YAŞAM ALANLARI · 2004'TEN BERİ", 10.5f, 0xFF8BE8FF, true);
        brandCol.addView(brandTitle);
        brandCol.addView(brandSub);
        brandRow.addView(brandCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        hero.addView(brandRow);

        TextView heroHeadline = text("Geç Kalmadan Riskli Binanızı Birlikte Yenileyelim", 17.5f, Color.WHITE, true);
        heroHeadline.setPadding(0, dp(10), 0, dp(4));
        hero.addView(heroHeadline);

        TextView heroDesc = text(
                "İstanbul genelinde 22 yıllık tecrübe, kat karşılığı şeffaf sözleşme, %100 güvenilir malzeme standardı ve ücretsiz yerinde keşif.",
                12.5f, 0xFFD9EAFF, false);
        hero.addView(heroDesc);

        // Quick Action Buttons Row
        LinearLayout heroBtns = new LinearLayout(ctx);
        heroBtns.setOrientation(LinearLayout.HORIZONTAL);
        heroBtns.setPadding(0, dp(12), 0, 0);

        Button listenIntro = pillButton("Sesli Dinle", COLOR_CYAN, COLOR_NAVY);
        listenIntro.setOnClickListener(v -> listener.onSpeakTopicKey("welcome"));

        Button gotoProjects = pillButton("Projelerimiz", COLOR_BLUE, Color.WHITE);
        gotoProjects.setOnClickListener(v -> listener.onNavigateTab(TAB_PROJECTS));

        Button gotoContact = pillButton("Ücretsiz Keşif", COLOR_ORANGE, Color.WHITE);
        gotoContact.setOnClickListener(v -> listener.onNavigateTab(TAB_CONTACT));

        heroBtns.addView(listenIntro, weightedLp(0, dp(4)));
        heroBtns.addView(gotoProjects, weightedLp(dp(4), dp(4)));
        heroBtns.addView(gotoContact, weightedLp(dp(4), 0));
        hero.addView(heroBtns);

        addWithMargin(root, hero, dp(12));

        // 6-Stage Real Kentsel Dönüşüm Visual Strip
        addSectionHeader(root, "Kentsel Dönüşüm Aşamaları", "Tümünü Gör", () -> listener.onNavigateTab(TAB_TRANSFORMATION));
        String[][] stages = {
                {"kentsel_1.webp", "1. Eski Bina"},
                {"kentsel_3.webp", "2. Yıkım"},
                {"kentsel_5.webp", "3. Temel"},
                {"kentsel_6.webp", "4. Kaba İnşaat"},
                {"kentsel_8.webp", "5. Dış Cephe"},
                {"kentsel_9.webp", "6. Anahtar Teslim"}
        };
        addHorizontalPhotoStrip(root, stages, dp(164), dp(110));

        // Featured Real Kumtaş Completed & Ongoing Projects Strip
        addSectionHeader(root, "Projelerimizden Kareler", "Galeri (18)", () -> listener.onNavigateTab(TAB_PROJECTS));
        String[][] featured = {
                {"tamam_4.webp", "Tamamlanan Proje"},
                {"proje_2.webp", "Konut Projesi"},
                {"tamam_10.webp", "Anahtar Teslim"},
                {"proje_6.webp", "Modern Cephe"},
                {"tamam_15.webp", "Biten Proje"},
                {"kaba_1.webp", "Devam Eden Şantiye"}
        };
        addHorizontalPhotoStrip(root, featured, dp(192), dp(124));

        // Interactive Apartment Potential Calculator (WhatsApp Handoff)
        addPotentialCalculatorCard(root);

        // Quick Voice Topic Cards
        addSectionHeader(root, "Hızlı Sesli Bilgi", "Sohbete Geç", () -> listener.onNavigateTab(TAB_CHAT));
        addInfoCard(root, "Yarısı Bizden Kampanyası",
                "Konut başına 875.000 TL hibe, 875.000 TL kredi ve 125.000 TL taşınma desteği ile toplam 1.875.000 TL devlet desteği.",
                "bilgi-1", "Dinle");
        addInfoCard(root, "6306 Sayılı Kentsel Dönüşüm Süreci",
                "Karot risk tespiti, %50+1 salt çoğunluk kararı, noter onaylı kat karşılığı sözleşme ve anahtar teslim süreçleri.",
                "kentsel-donusum", "Süreci Dinle");
        addInfoCard(root, "27 Kalem 1. Sınıf Malzeme Standardı",
                "C35/C40 hazır beton, B420C nervürlü demir, Egepen PVC, Buderus/Vaillant kombi, Kale/Vitra seramik ve Schindler/Otis asansör.",
                "malzeme-listesi", "Malzemeleri Dinle");
    }

    // ---- 2. PROJELERİMİZ (Gerçek 18 Fotoğraflık 2 Sütunlu Galeri) ----

    private void populateProjects(LinearLayout root) {
        addPageTitleCard(root, "Projelerimiz",
                "İstanbul ve Bursa'da tamamladığımız, öne çıkan ve yapımı devam eden projelerimiz. Fotoğraflara dokunarak büyütebilirsiniz.",
                "projelerimiz");

        addSectionHeader(root, "Tamamlanan Projeler", null, null);
        addPhotoGrid(root, new String[][]{
                {"tamam_4.webp", "Tamamlanan Proje 1"},
                {"tamam_5.webp", "Tamamlanan Proje 2"},
                {"tamam_6.webp", "Tamamlanan Proje 3"},
                {"tamam_10.webp", "Tamamlanan Proje 4"},
                {"tamam_11.webp", "Tamamlanan Proje 5"},
                {"tamam_15.webp", "Tamamlanan Proje 6"},
                {"tamam_16.webp", "Tamamlanan Proje 7"},
                {"tamam_17.webp", "Tamamlanan Proje 8"}
        });

        addSectionHeader(root, "Öne Çıkan Konut & Cephe Projeleri", null, null);
        addPhotoGrid(root, new String[][]{
                {"proje_2.webp", "Konut Projesi A"},
                {"proje_6.webp", "Konut Projesi B"},
                {"proje_7.webp", "Konut Projesi C"},
                {"proje_8.webp", "Konut Projesi D"},
                {"proje_11.webp", "Konut Projesi E"},
                {"proje_12.webp", "Konut Projesi F"}
        });

        addSectionHeader(root, "Devam Eden Kaba İnşaat & Şantiyeler", null, null);
        addPhotoGrid(root, new String[][]{
                {"kaba_1.webp", "Şantiye 1"},
                {"kaba_2.webp", "Şantiye 2"},
                {"kaba_5.webp", "Şantiye 3"},
                {"kaba_6.webp", "Şantiye 4"}
        });
    }

    // ---- 3. KENTSEL DÖNÜŞÜM (6 Gerçek Aşama Fotoğrafı + Devlet Destekleri) ----

    private void populateTransformation(LinearLayout root) {
        addPageTitleCard(root, "Kentsel Dönüşüm Süreci",
                "Binanızı yıkmadan önce haklarınızı netleştirin. 6 şeffaf adımda güvenli yeni binanıza kavuşun.",
                "kentsel-donusum");

        String[][] stages = {
                {"kentsel_1.webp", "1. Eski Bina & Risk Tespiti", "Bakanlık lisanslı kurumlarca karot ve demir tespiti yapılır, ön fizibilite çıkarılır."},
                {"kentsel_3.webp", "2. Kontrollü Yıkım & Ruhsat", "Yasal süreçler, noter onaylı sözleşme ve belediye ruhsatı sonrası kontrollü yıkım yapılır."},
                {"kentsel_5.webp", "3. Radye Temel & Zemin İyileştirme", "Zemin etüdüne uygun yüksek dayanımlı radye temel ve su yalıtımı uygulanır."},
                {"kentsel_6.webp", "4. Kaba İnşaat & Taşıyıcı Sistem", "Deprem yönetmeliğine tam uyumlu C35/C40 beton ve B420C nervürlü demir ile yükselir."},
                {"kentsel_8.webp", "5. Dış Cephe & İnce İşçilik", "Taş yünü mantolama, kompozit dış cephe, PVC doğrama ve 1. sınıf iç mekan uygulamaları."},
                {"kentsel_9.webp", "6. İskan & Anahtar Teslim", "Yapı kullanım izni (iskan) alınarak daireleriniz sözleşme standartlarında teslim edilir."}
        };
        for (String[] s : stages) {
            addPhotoFeatureCard(root, s[0], s[1], s[2]);
        }

        addInfoCard(root, "Fore kazık ve jetgrout zemin güçlendirmesi fiyata dahil",
                "Projenin zemin koşullarına ve teknik gerekliliklerine uygun fore kazık ve jetgrout zemin güçlendirmesi, teklif edilen fiyata dahildir.",
                "kentsel-donusum", "Detayları Dinle");

        addInfoCard(root, "Yarısı Bizden Devlet Desteği",
                "Konut başına 875.000 TL hibe + 875.000 TL kredi + 125.000 TL taşınma yardımı (toplam 1.875.000 TL). Dükkan/iş yeri desteği de mevcuttur.",
                "bilgi-1", "Desteği Dinle");
        addInfoCard(root, "Kira Yardımı & Taşınma Desteği",
                "İstanbul'da güncel kira yardımı ve tahliye/taşınma desteği şartlarını sesli dinleyebilirsiniz.",
                "bilgi-2", "Kira Yardımını Dinle");
    }

    // ---- 4. KURUMSAL ----

    private void populateCorporate(LinearLayout root) {
        addPageTitleCard(root, "Kurumsal",
                "2004 yılında kurulan Kumtaş İnşaat; 22 yıllık tecrübesiyle inşaat, taahhüt, madencilik, hafriyat ve konut üretimi alanlarında faaliyet gösterir.",
                "kurumsal");

        addPhotoGrid(root, new String[][]{
                {"tamam_11.webp", "Tamamlanan Konut Projesi"},
                {"proje_11.webp", "Modern Mimari"}
        });

        addInfoCard(root, "Bursa Şişecam Fabrikası İş Ortaklığı",
                "2004 yılından bu yana kesintisiz taahhüt iş ortaklığı; fabrika sahasında yerleşik şube ofisi ve güçlü makine parkuru.",
                "bilgi-14", "Referansları Dinle");
        addInfoCard(root, "50+ Tamamlanan Konut & Ticari Proje",
                "Deprem yönetmeliğine tam uyumlu, iskanlı, yüksek malzeme standartlı ve sözleşme güvenceli projeler.",
                "kurumsal", "Kurumsalı Dinle");
    }

    // ---- 5. HİZMETLER ----

    private void populateServices(LinearLayout root) {
        addPageTitleCard(root, "Hizmetlerimiz",
                "Kat karşılığı inşaat, riskli yapı kentsel dönüşüm, anahtar teslim konut ve ticari yapılar.",
                "hizmetlerimiz");

        addInfoCard(root, "Kat Karşılığı İnşaat & Proje Geliştirme",
                "Mevcut arsa ve bina potansiyelinize göre en yüksek daire verimliliği ve şeffaf metrekare paylaşımı.",
                "hizmetlerimiz", "Dinle");
        addInfoCard(root, "İmar Durumu, TAKS / KAKS & Fizibilite",
                "Parsel bazlı bina çapı, çekme mesafesi ve emsal hesabı ile ön değerlendirme raporu.",
                "imar-plani", "İmar Bilgisini Dinle");
        addInfoCard(root, "Riskli Yapı Tespiti & Karot Süreci",
                "6306 sayılı kanun kapsamında yetkili kuruluşlarla riskli yapı tespiti ve tahliye/yıkım danışmanlığı.",
                "bilgi-9", "Karot Sürecini Dinle");
    }

    // ---- 6. BÖLGELER ----

    private void populateDistricts(LinearLayout root) {
        addPageTitleCard(root, "Hizmet Bölgelerimiz",
                "İstanbul Avrupa Yakası başta olmak üzere tüm ilçelerde ücretsiz ön keşif ve kentsel dönüşüm hizmeti.",
                "bolgeler");

        String[][] districts = {
                {"Bahçelievler", "bahcelievler-kentsel-donusum", "Merkez ofisimiz Bahçelievler Kocasinan'dadır. Hızlı yerinde keşif."},
                {"Yenibosna", "yenibosna-kentsel-donusum", "Yenibosna ve çevresinde yoğun kentsel dönüşüm projeleri."},
                {"Bakırköy", "bakirkoy-kentsel-donusum", "Bakırköy imar planı ve ada bazlı dönüşüm uzmanlığı."},
                {"Bağcılar", "bagcilar-kentsel-donusum", "Bağcılar bölgesinde kat karşılığı ve Yarısı Bizden destekli projeler."},
                {"Güngören", "gungoren-kentsel-donusum", "Güngören'de riskli bina yenileme ve şeffaf sözleşme."},
                {"Küçükçekmece", "kucukcekmece-kentsel-donusum", "Küçükçekmece'de güvenli zemin etütlü yeni yapılar."},
                {"Avcılar", "avcilar-kentsel-donusum", "Avcılar deprem odaklı yüksek dayanımlı kentsel dönüşüm."},
                {"Esenler", "esenler-kentsel-donusum", "Esenler genelinde hızlı ruhsat ve anahtar teslim konutlar."},
                {"Zeytinburnu", "zeytinburnu-kentsel-donusum", "Zeytinburnu'nda modern cepheli yeni yaşam alanları."}
        };
        for (String[] d : districts) {
            addInfoCard(root, d[0] + " Kentsel Dönüşüm", d[2], d[1], "Bölgeyi Dinle");
        }
    }

    // ---- 7. MALZEMELER (27 Kalem) ----

    private void populateMaterials(LinearLayout root) {
        addPageTitleCard(root, "Malzeme Standartlarımız (27 Kalem)",
                "Tüm projelerimizde TSE belgeli 1. sınıf yapı malzemeleri sözleşme güvencesiyle kullanılır.",
                "malzeme-listesi");

        String[][] items = {
                {"İnşaat Demiri", "malzeme-0"}, {"Hazır Beton", "malzeme-1"}, {"Tuğla", "malzeme-2"},
                {"Tuğla Yapıştırıcı", "malzeme-3"}, {"Mantolama & Taş Yünü", "malzeme-4"}, {"Saten & Kaba Alçı", "malzeme-5"},
                {"İç Cephe Boya", "malzeme-6"}, {"Tavan Boya", "malzeme-7"}, {"Dış Cephe Kompozit", "malzeme-8"},
                {"Dış Cephe Boya", "malzeme-9"}, {"PVC & Pimapen Pencere", "malzeme-10"}, {"Seramik", "malzeme-11"},
                {"Seramik Yapıştırıcı", "malzeme-12"}, {"Laminat Parke", "malzeme-13"}, {"Kombi", "malzeme-14"},
                {"Yerden Isıtma", "malzeme-15"}, {"Klima & Ankastre Altyapısı", "malzeme-16"}, {"İç Kapılar", "malzeme-17"},
                {"Armatür, Lavabo & Klozet", "malzeme-18"}, {"Elektrik Malzemeleri", "malzeme-19"}, {"Sıhhi Tesisat & Sessiz Boru", "malzeme-20"},
                {"Görüntülü Diafon", "malzeme-21"}, {"Çelik Kapı", "malzeme-22"}, {"Asansör", "malzeme-23"},
                {"Merdiven & Sahanlık", "malzeme-24"}, {"Cephe Aydınlatma", "malzeme-25"}, {"Mutfak Dolap & Tezgah", "malzeme-26"}
        };
        for (int i = 0; i < items.length; i++) {
            final String key = items[i][1];
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(roundedRect(Color.WHITE, dp(10), dp(1), COLOR_BORDER));
            row.setPadding(dp(12), dp(9), dp(10), dp(9));

            TextView label = text((i + 1) + ". " + items[i][0], 13.5f, COLOR_TEXT, true);
            row.addView(label, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            Button btn = miniButton("Dinle", COLOR_SOFT_BLUE, COLOR_BLUE);
            btn.setOnClickListener(v -> listener.onSpeakTopicKey(key));
            row.addView(btn);
            row.setOnClickListener(v -> listener.onSpeakTopicKey(key));
            addWithMargin(root, row, dp(6));
        }
    }

    // ---- 8. SSS ----

    private void populateFaq(LinearLayout root) {
        addPageTitleCard(root, "Sık Sorulan Sorular",
                "Kentsel dönüşüm, Yarısı Bizden destekleri, kira yardımı ve sözleşme süreçleri hakkında net cevaplar.",
                "sss");

        String[][] faqs = {
                {"Yarısı Bizden desteği ne kadar?", "bilgi-1"},
                {"Kira yardımı ne kadar ve kaç ay sürer?", "bilgi-12"},
                {"Taşınma (tahliye) desteği var mı?", "bilgi-0"},
                {"İş yeri / dükkan için destek var mı?", "sss-isyeri"},
                {"Kredi geri ödemesi ve vadesi nasıl?", "sss-odeme"},
                {"Gelir veya kredi notu şartı aranıyor mu?", "sss-gelir"},
                {"Karot testi nasıl yapılır, siz yapıyor musunuz?", "sss-karot"},
                {"6306 sayılı kentsel dönüşüm kanunu nedir?", "sss-kanun"},
                {"Yarısı Bizden başvurusu nereye yapılır?", "sss-basvuru"},
                {"TAKS ve KAKS (Emsal) nedir?", "bilgi-5"},
                {"İskan ve yapı ruhsatı süreçleri nasıl işler?", "bilgi-10"}
        };
        for (String[] f : faqs) {
            addInfoCard(root, f[0], "Resmi stüdyo Emel sesli anlatımı için dokunun.", f[1], "Cevabı Dinle");
        }
    }

    // ---- 9. İLETİŞİM ----

    private void populateContact(LinearLayout root) {
        addPageTitleCard(root, "İletişim & Ücretsiz Keşif",
                "Merkez Ofis: Kocasinan Merkez Mah. Mahmutbey Cad. No:245/A Bahçelievler / İstanbul",
                "iletisim");

        addActionButtonCard(root, "Sabit Telefon: 0212 955 55 99", "Hemen Ara", COLOR_BLUE, () ->
                openIntent(new Intent(Intent.ACTION_DIAL, Uri.parse("tel:02129555599"))));
        addActionButtonCard(root, "WhatsApp Hattı: 0543 181 34 85", "WhatsApp'tan Yaz", COLOR_GREEN, () ->
                openIntent(new Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/905431813485?text=Merhaba%2C%20kentsel%20d%C3%B6n%C3%BC%C5%9F%C3%BCm%20hakk%C4%B1nda%20bilgi%20almak%20istiyorum."))));
        addActionButtonCard(root, "E-posta: info@kumtas.com.tr", "E-posta Gönder", COLOR_NAVY, () ->
                openIntent(new Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:info@kumtas.com.tr"))));
        addActionButtonCard(root, "Konum: Bahçelievler Merkez Ofis", "Haritada Aç", COLOR_ORANGE, () ->
                openIntent(new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=Kocasinan+Merkez+Mah.+Mahmutbey+Cad.+No:245/A+Bahcelievler+Istanbul"))));
    }

    // ---- Native Daire Potansiyel Hesaplayıcı ----

    private void addPotentialCalculatorCard(LinearLayout root) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundedRect(Color.WHITE, dp(14), dp(1), COLOR_BORDER));
        card.setPadding(dp(14), dp(14), dp(14), dp(14));

        card.addView(text("HIZLI POTANSİYEL ANALİZİ", 10.5f, COLOR_BLUE, true));
        TextView title = text("Binanızdan Kaç Daire Çıkar?", 16, COLOR_TEXT, true);
        title.setPadding(0, dp(2), 0, dp(4));
        card.addView(title);
        card.addView(text("Arsa alanı, kat sayısı ve ilçenizi girin; ücretsiz ön fizibilite için tek tıkla WhatsApp'tan iletin.", 12, COLOR_MUTED, false));

        LinearLayout inputsRow = new LinearLayout(ctx);
        inputsRow.setOrientation(LinearLayout.HORIZONTAL);
        inputsRow.setPadding(0, dp(10), 0, dp(8));

        EditText etArsa = styledInput("Arsa (m²) örn: 450", InputType.TYPE_CLASS_NUMBER);
        EditText etKat = styledInput("Kat Sayısı örn: 5", InputType.TYPE_CLASS_NUMBER);
        inputsRow.addView(etArsa, weightedLp(0, dp(4)));
        inputsRow.addView(etKat, weightedLp(dp(4), 0));
        card.addView(inputsRow);

        String[] districts = {
                "İlçe Seçin", "Bahçelievler", "Yenibosna", "Bakırköy", "Bağcılar",
                "Güngören", "Avcılar", "Esenler", "Küçükçekmece", "Zeytinburnu", "Diğer İstanbul"
        };
        Spinner spDistrict = new Spinner(ctx);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(ctx, android.R.layout.simple_spinner_dropdown_item, districts);
        spDistrict.setAdapter(adapter);
        spDistrict.setBackground(roundedRect(0xFFF6F9FC, dp(10), dp(1), COLOR_BORDER));
        spDistrict.setPadding(dp(8), dp(4), dp(8), dp(4));
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(42));
        spLp.setMargins(0, 0, 0, dp(10));
        card.addView(spDistrict, spLp);

        Button submit = pillButton("WhatsApp ile Ücretsiz Analiz İste", COLOR_GREEN, Color.WHITE);
        submit.setOnClickListener(v -> {
            String arsa = etArsa.getText().toString().trim();
            String kat = etKat.getText().toString().trim();
            String ilce = spDistrict.getSelectedItemPosition() > 0
                    ? String.valueOf(spDistrict.getSelectedItem()) : "Belirtilmedi";
            String msg = "Merhaba, Kumtaş Yakut uygulamasından kentsel dönüşüm potansiyel analizi istiyorum:\n"
                    + "- Arsa Alanı: " + (arsa.isEmpty() ? "Belirtilmedi" : arsa + " m²") + "\n"
                    + "- Mevcut Kat Sayısı: " + (kat.isEmpty() ? "Belirtilmedi" : kat) + "\n"
                    + "- İlçe: " + ilce;
            openIntent(new Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/905431813485?text=" + Uri.encode(msg))));
        });
        card.addView(submit, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        addWithMargin(root, card, dp(12));
    }

    // ---- Bundled WebP Photo Widgets ----

    private void addHorizontalPhotoStrip(LinearLayout root, String[][] items, int cardW, int imgH) {
        HorizontalScrollView hsv = new HorizontalScrollView(ctx);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);

        for (int i = 0; i < items.length; i++) {
            final String file = items[i][0];
            final String caption = items[i][1];

            LinearLayout card = new LinearLayout(ctx);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(roundedRect(Color.WHITE, dp(12), dp(1), COLOR_BORDER));
            card.setClipToOutline(true);

            ImageView iv = new ImageView(ctx);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setBackgroundColor(0xFFDCE7F3);
            card.addView(iv, new LinearLayout.LayoutParams(cardW, imgH));
            loadBundledImage(iv, file, cardW);

            TextView cap = text(caption, 11.5f, COLOR_TEXT, true);
            cap.setPadding(dp(8), dp(6), dp(8), dp(7));
            cap.setSingleLine(true);
            card.addView(cap);

            card.setOnClickListener(v -> showFullScreenImage(file, caption));

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(cardW, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, i == items.length - 1 ? 0 : dp(8), 0);
            row.addView(card, lp);
        }

        hsv.addView(row);
        addWithMargin(root, hsv, dp(12));
    }

    private void addPhotoGrid(LinearLayout root, String[][] items) {
        int screenW = ctx.getResources().getDisplayMetrics().widthPixels;
        int cellW = Math.max(dp(120), (screenW - dp(32)) / 2);
        int imgH = Math.round(cellW * 0.72f);

        for (int i = 0; i < items.length; i += 2) {
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int col = 0; col < 2; col++) {
                int idx = i + col;
                if (idx < items.length) {
                    final String file = items[idx][0];
                    final String caption = items[idx][1];
                    LinearLayout card = new LinearLayout(ctx);
                    card.setOrientation(LinearLayout.VERTICAL);
                    card.setBackground(roundedRect(Color.WHITE, dp(12), dp(1), COLOR_BORDER));
                    card.setClipToOutline(true);

                    ImageView iv = new ImageView(ctx);
                    iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    iv.setBackgroundColor(0xFFDCE7F3);
                    card.addView(iv, new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, imgH));
                    loadBundledImage(iv, file, cellW);

                    TextView cap = text(caption, 11.5f, COLOR_TEXT, true);
                    cap.setPadding(dp(8), dp(6), dp(8), dp(7));
                    cap.setSingleLine(true);
                    card.addView(cap);
                    card.setOnClickListener(v -> showFullScreenImage(file, caption));

                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                    lp.setMargins(col == 0 ? 0 : dp(4), 0, col == 0 ? dp(4) : 0, 0);
                    row.addView(card, lp);
                } else {
                    row.addView(new View(ctx), new LinearLayout.LayoutParams(0, 1, 1f));
                }
            }
            addWithMargin(root, row, dp(8));
        }
    }

    private void addPhotoFeatureCard(LinearLayout root, String file, String title, String desc) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundedRect(Color.WHITE, dp(14), dp(1), COLOR_BORDER));
        card.setClipToOutline(true);

        ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setBackgroundColor(0xFFDCE7F3);
        int imgH = dp(170);
        card.addView(iv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, imgH));
        loadBundledImage(iv, file, 720);

        LinearLayout info = new LinearLayout(ctx);
        info.setOrientation(LinearLayout.VERTICAL);
        info.setPadding(dp(12), dp(10), dp(12), dp(12));
        info.addView(text(title, 14.5f, COLOR_TEXT, true));
        TextView d = text(desc, 12.5f, COLOR_MUTED, false);
        d.setPadding(0, dp(4), 0, 0);
        info.addView(d);
        card.addView(info);

        card.setOnClickListener(v -> showFullScreenImage(file, title));
        addWithMargin(root, card, dp(10));
    }

    private void loadBundledImage(ImageView target, String fileName, int targetWidthPx) {
        final String key = fileName + "@" + targetWidthPx;
        target.setTag(key);
        Bitmap cached = BITMAP_CACHE.get(key);
        if (cached != null) {
            target.setImageBitmap(cached);
            return;
        }
        IMG_EXECUTOR.execute(() -> {
            Bitmap bmp = decodeAssetBitmap(ASSET_IMG_DIR + fileName, targetWidthPx);
            if (bmp == null) return;
            BITMAP_CACHE.put(key, bmp);
            MAIN_HANDLER.post(() -> {
                if (key.equals(target.getTag())) {
                    target.setImageBitmap(bmp);
                }
            });
        });
    }

    private Bitmap decodeAssetBitmap(String assetPath, int reqWidth) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (InputStream in = ctx.getAssets().open(assetPath)) {
                BitmapFactory.decodeStream(in, null, bounds);
            }
            int sample = 1;
            int w = bounds.outWidth;
            while (reqWidth > 0 && w / (sample * 2) >= reqWidth) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.RGB_565;
            try (InputStream in = ctx.getAssets().open(assetPath)) {
                return BitmapFactory.decodeStream(in, null, opts);
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void showFullScreenImage(String fileName, String caption) {
        Dialog dlg = new Dialog(ctx);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawable(new ColorDrawable(0xEE06182C));
        }

        FrameLayout box = new FrameLayout(ctx);
        box.setPadding(dp(12), dp(18), dp(12), dp(18));

        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER);

        ImageView full = new ImageView(ctx);
        full.setScaleType(ImageView.ScaleType.FIT_CENTER);
        loadBundledImage(full, fileName, 1080);
        col.addView(full, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView cap = text(caption, 15, Color.WHITE, true);
        cap.setGravity(Gravity.CENTER);
        cap.setPadding(0, dp(10), 0, dp(10));
        col.addView(cap);

        Button close = pillButton("Kapat", COLOR_BLUE, Color.WHITE);
        close.setOnClickListener(v -> dlg.dismiss());
        col.addView(close, new LinearLayout.LayoutParams(dp(140), LinearLayout.LayoutParams.WRAP_CONTENT));

        box.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        box.setOnClickListener(v -> dlg.dismiss());
        dlg.setContentView(box);
        if (dlg.getWindow() != null) {
            dlg.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }
        dlg.show();
    }

    // ---- Shared UI Builders ----

    private void addSectionHeader(LinearLayout root, String title, String actionLabel, Runnable action) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(2), dp(4), dp(2), dp(6));

        TextView tv = text(title, 15.5f, COLOR_NAVY, true);
        row.addView(tv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        if (actionLabel != null && action != null) {
            TextView link = text(actionLabel + " ›", 12.5f, COLOR_BLUE, true);
            link.setPadding(dp(8), dp(4), dp(2), dp(4));
            link.setOnClickListener(v -> action.run());
            row.addView(link);
        }
        root.addView(row);
    }

    private void addPageTitleCard(LinearLayout root, String title, String desc, String topicKey) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundedRect(COLOR_NAVY, dp(14), 0, 0));
        card.setPadding(dp(14), dp(14), dp(14), dp(14));

        card.addView(text(title, 18, Color.WHITE, true));
        TextView d = text(desc, 12.5f, 0xFFD9EAFF, false);
        d.setPadding(0, dp(4), 0, dp(10));
        card.addView(d);

        Button listen = miniButton("Emel Sesiyle Dinle", COLOR_CYAN, COLOR_NAVY);
        listen.setOnClickListener(v -> listener.onSpeakTopicKey(topicKey));
        card.addView(listen, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        addWithMargin(root, card, dp(12));
    }

    private void addInfoCard(LinearLayout root, String title, String desc, String topicKey, String btnText) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundedRect(Color.WHITE, dp(12), dp(1), COLOR_BORDER));
        card.setPadding(dp(13), dp(11), dp(13), dp(11));

        card.addView(text(title, 14.5f, COLOR_TEXT, true));
        TextView d = text(desc, 12.5f, COLOR_MUTED, false);
        d.setPadding(0, dp(4), 0, dp(8));
        card.addView(d);

        Button listen = miniButton(btnText, COLOR_SOFT_BLUE, COLOR_BLUE);
        listen.setOnClickListener(v -> listener.onSpeakTopicKey(topicKey));
        card.addView(listen, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        card.setOnClickListener(v -> listener.onSpeakTopicKey(topicKey));
        addWithMargin(root, card, dp(8));
    }

    private void addActionButtonCard(LinearLayout root, String label, String btnText, int color, Runnable onClick) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(roundedRect(Color.WHITE, dp(12), dp(1), COLOR_BORDER));
        card.setPadding(dp(12), dp(12), dp(12), dp(12));

        TextView tv = text(label, 13.5f, COLOR_TEXT, true);
        card.addView(tv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button btn = miniButton(btnText, color, Color.WHITE);
        btn.setOnClickListener(v -> onClick.run());
        card.addView(btn);
        card.setOnClickListener(v -> onClick.run());
        addWithMargin(root, card, dp(8));
    }

    private EditText styledInput(String hint, int inputType) {
        EditText et = new EditText(ctx);
        et.setHint(hint);
        et.setInputType(inputType);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        et.setTextColor(COLOR_TEXT);
        et.setHintTextColor(0xFF829AB1);
        et.setBackground(roundedRect(0xFFF6F9FC, dp(10), dp(1), COLOR_BORDER));
        et.setPadding(dp(10), dp(9), dp(10), dp(9));
        et.setSingleLine(true);
        return et;
    }

    private Button pillButton(String label, int bg, int fg) {
        Button b = new Button(ctx);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(fg);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(roundedRect(bg, dp(10), 0, 0));
        b.setPadding(dp(10), dp(8), dp(10), dp(8));
        b.setMinimumHeight(dp(38));
        b.setMinimumWidth(0);
        return b;
    }

    private Button miniButton(String label, int bg, int fg) {
        Button b = new Button(ctx);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(fg);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(roundedRect(bg, dp(8), 0, 0));
        b.setPadding(dp(11), dp(5), dp(11), dp(5));
        b.setMinimumHeight(dp(30));
        b.setMinimumWidth(0);
        return b;
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView tv = new TextView(ctx);
        tv.setText(s);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private void addWithMargin(LinearLayout parent, View child, int bottomPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, bottomPx);
        parent.addView(child, lp);
    }

    private LinearLayout.LayoutParams weightedLp(int left, int right) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(left, 0, right, 0);
        return lp;
    }

    private GradientDrawable roundedRect(int fill, int radiusPx, int strokePx, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radiusPx);
        if (strokePx > 0) d.setStroke(strokePx, strokeColor);
        return d;
    }

    private void openIntent(Intent intent) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
        } catch (Exception ignored) {}
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, ctx.getResources().getDisplayMetrics()));
    }

    /**
     * Crisp vector Kumtaş İnşaat building emblem drawn natively with Canvas (zero bitmap blur).
     */
    private static final class KumtasEmblemView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path p1 = new Path();
        private final Path p2 = new Path();
        private final Path p3 = new Path();

        KumtasEmblemView(Context context) {
            super(context);
            paint.setColor(0xFF00D9FF);
            paint.setStyle(Paint.Style.FILL);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float sx = getWidth() / 124f;
            float sy = getHeight() / 175f;
            p1.reset();
            p1.moveTo(0 * sx, 68 * sy);
            p1.lineTo(29 * sx, 49 * sy);
            p1.lineTo(29 * sx, 175 * sy);
            p1.lineTo(0 * sx, 175 * sy);
            p1.close();

            p2.reset();
            p2.moveTo(37 * sx, 27 * sy);
            p2.lineTo(75 * sx, 0 * sy);
            p2.lineTo(75 * sx, 99 * sy);
            p2.lineTo(84 * sx, 92 * sy);
            p2.lineTo(84 * sx, 42 * sy);
            p2.lineTo(124 * sx, 68 * sy);
            p2.lineTo(75 * sx, 109 * sy);
            p2.lineTo(75 * sx, 140 * sy);
            p2.lineTo(105 * sx, 175 * sy);
            p2.lineTo(37 * sx, 175 * sy);
            p2.close();

            p3.reset();
            p3.moveTo(92 * sx, 124 * sy);
            p3.lineTo(123 * sx, 99 * sy);
            p3.lineTo(123 * sx, 161 * sy);
            p3.lineTo(92 * sx, 161 * sy);
            p3.close();

            canvas.drawPath(p1, paint);
            canvas.drawPath(p2, paint);
            canvas.drawPath(p3, paint);
        }
    }
}
