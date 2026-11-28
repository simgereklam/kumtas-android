# Kumtaş Android — test sürümü
Mevcut web sitesine dokunmadan Chrome uyumlu Custom Tabs kullanır. Tarayıcı araç çubuğu görünür; mikrofon izni tarayıcı tarafından yönetilir. Yakut'un konuşma tanıması gerçek cihazda test edilmelidir. Tam ekran bağımsız WebView sürümü değildir.

Ayrı GitHub deposuna bu klasörün içeriğini (gizli .github klasörü dahil) yükleyin. Actions > Android APK > Run workflow. Tamamlanınca Kumtas-APK artifact içindeki app-debug.apk dosyasını alın. Alternatif: Android Studio ile açın veya Gradle 8.9 ve Android SDK 35 ile gradle assembleDebug çalıştırın. Debug APK test içindir; üretim imzası ayrıca gerekir. Mevcut web deposuna yüklemeyin.
