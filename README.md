# Şömine Isıtıcı (FireWarmer)

Ekranda şömine ateşi oynatırken CPU'nun tüm çekirdeklerini ve GPU'yu boş işle
çalıştırıp telefonu ısıtan Android uygulaması.

## Özellikler
- GPU shader ile çizilen gerçekçi ateş animasyonu (video dosyası gerekmez)
- "Video seç" ile galeriden kendi şömine videonu döngüde oynatma
- Isı seviyesi kaydırıcısı (%0–100, duty cycle ile)
- Pil sıcaklığı koruması: 40 °C'den sonra yük kademeli azalır, 45 °C'de durur
- Şarjda değilken pil %15'in altına düşünce durur; uygulama arka plana geçince durur

## APK alma — Yol 1: Android Studio
1. Klasörü Android Studio'da aç (File → Open), Gradle senkronunu bekle.
2. Build → Build App Bundle(s) / APK(s) → Build APK(s).
3. APK: `app/build/outputs/apk/debug/app-debug.apk`

## APK alma — Yol 2: GitHub (bilgisayara bir şey kurmadan)
1. Bu klasörü yeni bir GitHub deposuna yükle.
2. Actions sekmesinde "APK derle" otomatik çalışır (~3–4 dk).
3. Bitince çalışmanın altındaki Artifacts'tan `SomineIsitici-apk`'yı indir.

Telefonda "bilinmeyen kaynaklardan yükleme" iznini vermen gerekir.

## Ayarlanabilir sabitler
`MainActivity.java` başında: `SOFT_LIMIT`, `HARD_LIMIT`, `MIN_BATTERY`.
