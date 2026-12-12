# Yakut Android APK – Kullanıcının referans aldığı çalışan derleme

- **Referans GitHub Actions çalışması:** https://github.com/simgereklam/kumtas-android/actions/runs/48825398957
- **Referans commit (SHA):** `ebac0475f1cfc91b120d48a092be4ec7e0e2b702`
- **Referans branch:** `yakut-v12-silero-bargein`
- **Referans sonuç:** success (11 Aralık 2026).
- **Güncel geliştirme branch:** `yakut-v15-private-chat`.
- Referans derlemeden sonraki bütün değişiklikler bu commit ile karşılaştırılmalı.
- Kullanıcının temel şartı: **Vosk/Seda/Whisper, Silero VAD, donanımsal ve WebRTC AEC3 yankı engelleme, dinleme, dur/sus/devam et komutları korunacak.** Sırf hız veya arayüz için çalışan ses motoru değiştirilmemeli.
- Mevcut Projelerimiz videoları: `taahhut-proje.mp4`, `kentsel-donusum-proje (1).mp4`, `insaat-proje.mp4`. Bunlar `.github/workflows/apk.yml` ile APK'da `assets/project-videos/` altına kopyalanır. Android `MainActivity.interceptCommonRequest` yoluyla `/__kumtas_local_projects/` URL'lerini 206 Range destekli sunar; `app-shell.html` bunları projeler sayfasında kullanır.
- İnternet web sitesi kaynakları değiştirilmemelidir.
- Baz derlemenin hiçbir zaman güncel sürüm olduğu varsayılmamalıdır. Önce referans vs. HEAD farkına bak; test ve cihaz doğrulamasını ayrıca yap.
