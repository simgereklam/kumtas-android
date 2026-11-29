# Kumtaş Android — Yakut yerel mikrofon test sürümü (1.1)

Bu proje **simgereklam/kumtas-android** için ayrı hazırlanmıştır. `kentseldonusum` web deposuna dokunmaz.

- WebView `https://xn--kentseldnm-lcb7ea99k.com.tr/?yakutapk=1` adresinden açılır: yalnız APK'de Yakut görünür.
- `KumtasNativeBridge` Android `SpeechRecognizer` ile Türkçe ses tanımayı sağlar; `native-speech.js` bu hizmeti mevcut Yakut'un `SpeechRecognition` / `webkitSpeechRecognition` çağrılarına bağlar.
- `WebViewCompat.addDocumentStartJavaScript` ile yalnız HTTPS güvenilir site kökenine eklenir; diğer sitelerde JavaScript köprüsü kullanılamaz (harici linkler sistem tarayıcısına yönlenir).
- Gerçek cihazda **karşılama, sesli sayfa açma, sus/dur/devam et ve yankı** test edilmelidir. Bazı Android cihazlarda konuşma tanıma servisi kurulu olmalıdır; bu bir *test sürümüdür*, sorunsuz çalışma garantisi değildir.
- Ses, MP3 ve robot hareketleri web sitesinin mevcut kodu tarafından yürütülür. Web sitesindeki animasyon veya ses dosyaları APK içinde yerel olarak kopyalanmamıştır.

## APK derleme

Yalnız `kumtas-android` deposuna ZIP içeriğini yükleyin ve `.github/workflows/apk.yml` dosyasını koruyun. GitHub **Actions > Android APK > Run workflow** ile APK'yi derleyin. Artifact `Kumtas-Yakut-Native-Test` içerisinden `Kumtas-Yakut-Native-Test.apk` çıkar.

Bu dosya test için debug imzalıdır. Aynı paket kimliğiyle daha önce farklı bir anahtarla imzalı APK kuruluysa yeni APK kurulumunda imza hatası olabilir; kullanıcı verilerini yedekleyip eski APK'yi kaldırmak gerekir. Üretim sürümü için imzalı release derlemesi şarttır.

### Kontrol listesi
1. APK açılınca Yakut'u gösteriyor mu?
2. Ses tanıma izni verildikten sonra dinleme başlıyor mu?
3. 'Kurumsal' sayfasına geçiyor mu, sonraki sayfada da Yakut devam ediyor mu?
4. 'Sus', 'dur', 'devam et' sözleri tekrarlı çalışıyor mu?
5. Yakut kendi sesini yanlışlıkla kullanıcı sorusu sanıyor mu? Varsa Android loglarını kaydedin.

Not: Android `SpeechRecognizer` sistem hizmetine dayanır; çevrimdışı veya limitsiz garantisi yoktur. WebView'de tarayıcının speech API'si bulunmasa da uygulama yerel tanımayı kullanmayı dener.
