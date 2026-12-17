# WifiRadar

WifiRadar, ESP32-S3 Super Mini üzerinde çalışan WiFi CSI tabanlı hareket algılama cihazı için iki arayüz içerir:

- **Android uygulaması** (`android/`): Telefona USB-OTG ile bağlanır, cihazı otomatik algılar ve durumu bento tarzı bir ekranda gösterir.
- **Web uygulaması** (`web/`): Bilgisayarda Chrome veya Edge ile USB üzerinden cihaza bağlanıp aynı durumu gösterir.

Cihaz varlık ve yaklaşık mesafe bilgisi verir. Yön ölçmez ve kişi sayısı tahmin etmez.

## APK nasıl alınır (GitHub Actions)

1. GitHub'da yeni bir depo oluşturun.
2. Bu klasörün **içeriğini** (`app` klasörünün kendisini değil, içindeki `android/`, `.github/` ve `README.md` dosyalarını) depoya yükleyin.
3. Depo sayfasında **Actions** sekmesine gidin. Derleme otomatik başlar. Başlamazsa **Android APK** iş akışını seçip **Run workflow** düğmesine basın.
4. İş bittiğinde çalıştırmanın sayfasında **Artifacts** bölümünden **WifiRadar-apk** dosyasını indirin. Zip içinden APK dosyası çıkar.
5. APK'yı telefona aktarın ve kurun. Telefon "Bilinmeyen kaynaklardan yükleme" izni isterse, dosya yöneticisi veya tarayıcı için bu izni verin.

## USB-OTG ile otomatik açılma

1. Telefonda USB-OTG destekli bir kablo veya adaptör kullanın.
2. ESP32-S3'ü OTG üzerinden telefona takın.
3. Android, WifiRadar'ın bu cihazı tanıdığını bildirir ve uygulamayı açmayı önerir. Onaylayın.
4. Uygulama cihazı kendisi açar ve "Bağlı" durumuna geçer. USB izni istenirse "Tamam" deyin. Bu izin bir kez verilir.

Cihazın bağlantı kurabilmesi için USB PID ve VID değerleri uygulama tarafından tanınmalıdır. Uygulama VID `0x303A` (Espressif) cihazlarını filtreler.

## Web uygulaması kullanımı

1. Chrome veya Edge ile `web/index.html` dosyasını açın. Web Serial veya WebUSB desteği olan bir tarayıcı gerekir.
2. ESP32-S3'ü USB ile bilgisayara bağlayın.
3. **Bağlan** düğmesine basın ve listeden cihazı seçin. Daha önce izin verilmiş bir cihaz varsa sayfa açılınca otomatik bağlanır.
4. **Kalibrasyon** kartındaki **Yeniden kalibre et** düğmesi cihaza `recal` komutu gönderir. **Kaynağı değiştir** düğmesi `rescan` gönderir ve cihaz yeniden başlar.
5. Cihaz bağlı değilken **DEMO** modunu açarak arayüzü deneyebilirsiniz.

## Ekran kartları

- **Radar**: Mesafe halkaları ve dönen tarama çizgisi. Algılanan kişi yankı olarak görünür.
- **Durum**: Kişi var mı, yok mu.
- **Mesafe**: Yakın, orta veya uzak. Kişi yoksa gösterilmez.
- **Hareket grafiği**: Son 60 saniyenin hareket oranı ve eşik çizgisi.
- **Sinyal kaynağı**: Kullanılan WiFi ağı, kanal, sinyal gücü ve paket hızı.
- **Kalibrasyon**: Kalibrasyon ilerlemesi ve yeniden kalibrasyon düğmesi.
- **Olaylar**: Son olaylar (insan girdi, insan çıktı, kalibrasyon bitti, nesne filtrelendi).
- **Cihaz**: Bağlantı durumu, çalışma süresi ve bağlantı düğmeleri.

Not: Yön ölçülmez, mesafe yaklaşıktır.
