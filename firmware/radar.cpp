/*
  WifiRadar — ESP32-S3 Super Mini + 0.96" I2C OLED (SSD1306 128x64)
  WiFi CSI ile insan hareketi algılama, OLED'de radar görünümü.

  Yöntem: ESPectre (github.com/francescopace/espectre) MVS yaklaşımı
    1) En güçlü yakın AP'ye saniyede ~50 probe request at -> cevaplardan CSI al
    2) Her paket: seçili 12 alt taşıyıcının genliklerinden "uzaysal türbülans"
       = std/ortalama (AGC kazanç değişimlerinden etkilenmez)
    3) Türbülansın 50 paketlik hareketli varyansı > eşik  => hareket
    4) Eşik = kalibrasyondaki (boş oda) varyansların P95'i x K
  İnsan / nesne ayrımı:
    - Sabit nesneler (masa, dolap) kalibrasyonda zemine gömülür, hiç görünmez.
    - Periyodik hareket (vantilatör, titreşen cihaz) otokorelasyonla yakalanır
      ve "NESNE" olarak filtrelenir; radara sadece düzensiz (insan) hareket düşer.
  Önemli sınır: Tek antenli tek alıcı YÖN (açı) ölçemez. Radar sadece
  yaklaşık MESAFE halkası gösterir (sinyal bozulması güçlü = yakın).

  Bağlantı (OLED pin sırası GND-VCC-SCL-SDA ise direkt yan yana takılır):
    OLED GND -> GND
    OLED VCC -> 3V3
    OLED SCL -> GPIO13
    OLED SDA -> GPIO12
  BOOT: bas-birak -> en yakin WiFi yayinini (or. telefon hotspot) kaynak secip yeniden kalibre et.
*/

#include <Arduino.h>
#include <WiFi.h>
#include <Wire.h>
#include <Adafruit_GFX.h>
#include <Adafruit_SSD1306.h>
#include "esp_wifi.h"
#include "driver/temperature_sensor.h"
#include "esp_task_wdt.h"
#include <math.h>
#include <Preferences.h>

// ---------------- KULLANICI AYARLARI ----------------
// Hicbir aga BAGLANMAZ, sifre gerekmez. Acilista cevredeki en guclu WiFi agini
// bulur, ona saniyede ~50 "probe request" gonderir ve gelen probe response +
// beacon paketlerinin CSI'sini okur. Yakinda herhangi bir WiFi yayini olan
// her yerde calisir (telefon hotspot'u da olur).

#define PIN_SDA 12
#define PIN_SCL 13
#define OLED_ADDR 0x3C        // bazı modüller 0x3D

#define PROBE_INTERVAL_MS 33  // ~30 yoklama/sn (isi icin 50 -> 30)
#define TX_POWER_QDBM 20      // baslangic verici gucu: 5 dBm (0.25 dBm birimi)
#define TX_MIN_QDBM 8         // uyarlamali guc alt siniri (2 dBm, ESP-IDF minimumu)
#define TX_MAX_QDBM 34        // KESIN UST SINIR: 8.5 dBm. Hicbir kod yolu bunu asamaz (setTx kirpar).
                              // ESP-IDF: deger 0.25 dBm birimi, gecerli aralik [8, 84] = 2..20 dBm;
                              // WiFi baslamadan once PHY init verisi (varsayilan 20 dBm) gecerli oldugu
                              // icin sinir her esp_wifi_start()'tan HEMEN sonra yeniden uygulanir.
#define CPU_MHZ 160           // 240 -> 160 MHz, hesap yuku icin yeterli

// ---- Termal koruma (cip ici sicaklik sensoru, die sicakligi) ----
#define LOW_PPS   15          // bunun altindaki paket/sn "az" sayilir
#define LOW_PPS_SEC 5         // az paket bu kadar saniye surerse -> OLMADI + animasyon modu
#define T_WARN    70.0f       // uyari (OLED'de SICAK)
#define T_TRIP    80.0f       // WiFi algilamayi kapat
#define T_STAGE2  88.0f       // kademe 2: USB seri de kesilir, CPU 80 MHz, sadece OLED
#define T_STAGE3  95.0f       // kademe 3: cip tamamen kapanir (deep sleep, uyanma yok)
#define T_RESUME  65.0f       // bunun altina inip...
#define T_RESUME_HOLD_MS 30000 // ...30 sn kalinca algilamaya don
#define WDT_TIMEOUT_MS 5000   // termal gorev ya da ana dongu donarsa donanim bekcisi resetler
#define MV_WINDOW 50          // hareketli varyans penceresi (paket)
#define THRESH_K 2.5f         // eşik çarpanı (yanlış alarm çoksa 3.0 yap)
#define HOLD_MS 4000          // son insan hareketinden sonra "VAR" kalma süresi
#define MIN_MOTION_PKTS 8     // kısa sıçramaları yok saymak için ardışık paket (~0.2 sn)
#define PERIODIC_LIMIT 0.60f  // otokorelasyon tepe eşiği (nesne)
// ----------------------------------------------------

#define RECAL_PIN 0
Adafruit_SSD1306 oled(128, 64, &Wire, -1);

// LLTF: 64 alt taşıyıcı; 0 (DC) ve 27..37 (kenar/boş) geçersiz.
// ESP32-S3'te tamponun ilk 4 baytı (alt taşıyıcı 0 ve 1) donanım nedeniyle bozuk -> 1 de atlanır.
#define N_SC 51
#define N_SEL 12
static const uint8_t SC_IDX[N_SC] = {
  2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20,21,22,23,24,25,26,
  38,39,40,41,42,43,44,45,46,47,48,49,50,51,52,53,54,55,56,57,58,59,60,61,62,63};

struct CsiPkt { uint8_t amp[N_SC]; };
static QueueHandle_t csiQ;
static uint8_t routerMac[6];
static volatile uint32_t pktCount = 0;
static volatile bool radioOn = false;      // verici/alici su an acik mi
static volatile bool thermalTrip = false;  // termal koruma devrede (yalniz thermalTask yazar)
static volatile bool probeEnabled = false;
static volatile bool idleMode = false;     // "FF YAMS" animasyon modu: WiFi kapali, restart'a kadar
static uint32_t idleSince = 0;

static uint8_t targetCh = 1;
static char targetSsid[33] = {0};
static volatile float dieTemp = NAN;   // cip sicakligi (termal gorev yazar)
static uint32_t ppsShown = 0;
static volatile int txQ = TX_POWER_QDBM;   // anlik verici gucu (0.25 dBm)

// Tek giris noktasi: verici gucunu her zaman [TX_MIN_QDBM, TX_MAX_QDBM] araligina kirpar.
static void setTx(int q) {
  if (q < TX_MIN_QDBM) q = TX_MIN_QDBM;
  if (q > TX_MAX_QDBM) q = TX_MAX_QDBM;
  esp_wifi_set_max_tx_power((int8_t)q);
  int8_t actual = 0;
  if (esp_wifi_get_max_tx_power(&actual) == ESP_OK) txQ = actual; else txQ = q;
}
static volatile int targetRssi = 0;

// ---------- CSI callback (WiFi task'ında çalışır: hafif tut) ----------
static void csiCb(void*, wifi_csi_info_t* info) {
  if (!info || !info->buf || info->len < 128) return;
  if (memcmp(info->mac, routerMac, 6) != 0) return;
  CsiPkt p;
  const int8_t* b = info->buf;
  for (int i = 0; i < N_SC; i++) {
    int k = SC_IDX[i] * 2;
    float im = b[k], re = b[k + 1];
    float a = sqrtf(im * im + re * re);
    p.amp[i] = a > 255 ? 255 : (uint8_t)a;
  }
  static float rs = 0;
  int8_t r8 = info->rx_ctrl.rssi;
  if (r8 < 0 && r8 > -100) { rs = (rs == 0) ? r8 : rs * 0.95f + r8 * 0.05f; targetRssi = (int)lroundf(rs); }
  xQueueSend(csiQ, &p, 0);
  pktCount = pktCount + 1;
}

// ---------- Sinyal işleme durumu ----------
enum Phase { SELECT, BASELINE, RUN };
static Phase phase = SELECT;
static const int N_SELECT = 200, N_BASE = 450;
static int phaseCnt = 0;
static double scSum[N_SC], scSq[N_SC];
static uint8_t sel[N_SEL];

static float tBuf[MV_WINDOW]; static int tPos = 0, tFill = 0;
static float baseMv[N_BASE];
static float threshold = 1e9f;

#define HIST 256
static float hist[HIST]; static int hPos = 0;

static float mvNow = 0, ratioEma = 0;
static int motionRun = 0;
static bool periodic = false; static int periodicHits = 0;
static uint32_t lastHumanMs = 0, lastObjectMs = 0;
static bool humanPresent = false;
static bool oledOk = true;
static bool scanning = true;

static void saveCalib();
static void resetCalib() {
  phase = SELECT; phaseCnt = 0; tPos = tFill = 0; hPos = 0;
  memset(scSum, 0, sizeof(scSum)); memset(scSq, 0, sizeof(scSq));
  memset(hist, 0, sizeof(hist));
  threshold = 1e9f; humanPresent = false; lastHumanMs = 0;
}

static void selectSubcarriers() {
  // NBVI benzeri: en kararlı (en düşük değişkenlik katsayısı) alt taşıyıcılar,
  // komşu olmayacak şekilde (aralık >= 2)
  float cv[N_SC]; bool used[N_SC] = {0};
  for (int i = 0; i < N_SC; i++) {
    double m = scSum[i] / N_SELECT;
    double v = scSq[i] / N_SELECT - m * m;
    cv[i] = (m > 1.0) ? (float)(sqrt(fmax(v, 0)) / m) : 1e9f;
  }
  int n = 0;
  while (n < N_SEL) {
    int best = -1;
    for (int i = 0; i < N_SC; i++) {
      if (used[i]) continue;
      bool nearSel = false;
      for (int j = 0; j < n; j++) if (abs(sel[j] - i) < 2) nearSel = true;
      if (nearSel) continue;
      if (best < 0 || cv[i] < cv[best]) best = i;
    }
    if (best < 0) break;
    used[best] = true; sel[n++] = best;
  }
  while (n < N_SEL) sel[n] = n * 4, n++;  // olmazsa yedek
}

static float turbulence(const CsiPkt& p) {
  float s = 0, s2 = 0;
  for (int i = 0; i < N_SEL; i++) { float a = p.amp[sel[i]]; s += a; s2 += a * a; }
  float m = s / N_SEL;
  if (m < 1) return 0;
  float v = s2 / N_SEL - m * m;
  return sqrtf(fmaxf(v, 0)) / m;
}

static float pushMovingVar(float t) {
  tBuf[tPos] = t; tPos = (tPos + 1) % MV_WINDOW;
  if (tFill < MV_WINDOW) tFill++;
  float s = 0; for (int i = 0; i < tFill; i++) s += tBuf[i];
  float m = s / tFill, v = 0;
  for (int i = 0; i < tFill; i++) { float d = tBuf[i] - m; v += d * d; }
  return v / tFill;
}

static int cmpf(const void* a, const void* b) {
  float x = *(const float*)a, y = *(const float*)b; return (x > y) - (x < y);
}

// Periyodiklik: türbülans geçmişinin otokorelasyonu, gecikme 4..25 paket
// (~4..25 Hz @100pps). Vantilatör/motor gibi düzenli hareket yüksek tepe verir;
// insan hareketi düzensiz ve yavaştır.
static float periodicityPeak() {
  static float x[HIST];
  float m = 0;
  for (int i = 0; i < HIST; i++) { x[i] = hist[(hPos + i) % HIST]; m += x[i]; }
  m /= HIST;
  float e0 = 0;
  for (int i = 0; i < HIST; i++) { x[i] -= m; e0 += x[i] * x[i]; }
  if (e0 < 1e-9f) return 0;
  float r[27] = {0};
  for (int l = 3; l <= 26; l++) {
    float s = 0;
    for (int i = 0; i + l < HIST; i++) s += x[i] * x[i + l];
    r[l] = s / e0;
  }
  float peak = 0;
  for (int l = 4; l <= 25; l++)
    if (r[l] > r[l - 1] && r[l] >= r[l + 1] && r[l] > peak) peak = r[l];
  return peak;
}

static void processPacket(const CsiPkt& p) {
  if (phase == SELECT) {
    float m = 0; for (int i = 0; i < N_SC; i++) m += p.amp[i];
    m /= N_SC; if (m < 1) m = 1;
    for (int i = 0; i < N_SC; i++) { double a = p.amp[i] / m; scSum[i] += a; scSq[i] += a * a; }
    if (++phaseCnt >= N_SELECT) { selectSubcarriers(); phase = BASELINE; phaseCnt = 0; }
    return;
  }
  float t = turbulence(p);
  hist[hPos] = t; hPos = (hPos + 1) % HIST;
  float mv = pushMovingVar(t);
  mvNow = mv;

  if (phase == BASELINE) {
    if (tFill >= MV_WINDOW) baseMv[phaseCnt++] = mv;
    if (phaseCnt >= N_BASE) {
      static float tmp[N_BASE];
      memcpy(tmp, baseMv, sizeof(tmp));
      qsort(tmp, N_BASE, sizeof(float), cmpf);
      float p95 = tmp[(int)(N_BASE * 0.95f)];
      threshold = fmaxf(p95 * THRESH_K, 1e-6f);
      phase = RUN;
      saveCalib();
      Serial.println("{\"type\":\"event\",\"ev\":\"calibrated\"}");
    }
    return;
  }

  // RUN
  bool motion = mv > threshold;
  motionRun = motion ? motionRun + 1 : 0;
  float ratio = mv / threshold;
  if (motion) ratioEma = ratioEma * 0.9f + ratio * 0.1f;
}

static uint32_t lastPeriodicCheck = 0;
static void updateClassifier() {
  uint32_t now = millis();
  if (phase != RUN) return;
  if (now - lastPeriodicCheck >= 250) {
    lastPeriodicCheck = now;
    bool active = mvNow > threshold;
    float pk = (active && ppsShown >= 25) ? periodicityPeak() : 0;
    periodicHits = (active && pk > PERIODIC_LIMIT) ? min(periodicHits + 1, 4) : max(periodicHits - 1, 0);
    periodic = periodicHits >= 2;
  }
  if (motionRun >= MIN_MOTION_PKTS) {
    if (periodic) lastObjectMs = now;
    else lastHumanMs = now;
  }
  bool hp = lastHumanMs && (now - lastHumanMs < HOLD_MS);
  if (hp != humanPresent) Serial.println(hp ? "{\"type\":\"event\",\"ev\":\"human_in\"}" : "{\"type\":\"event\",\"ev\":\"human_out\"}");
  humanPresent = hp;
}

// ---------------- Ekran ----------------
#define CX 64
#define CY 63
#define R 52
#define BINS 60
static uint8_t echo[BINS];
static uint8_t echoR[BINS];
static int sweep = 0, sweepDir = 1;   // 0..BINS-1

static float distNorm() {
  // Güçlü bozulma ~ yakın. Kaba bir tahmin: oran 1 -> uzak, oran >=25 -> çok yakın
  float r = fmaxf(ratioEma, 1.0f);
  float d = 1.0f - logf(r) / logf(25.0f);
  return fminf(fmaxf(d, 0.18f), 0.95f);
}

static void binXY(int bin, float rad, int& x, int& y) {
  float a = PI - (bin + 0.5f) * PI / BINS;   // soldan sağa
  x = CX + (int)lroundf(cosf(a) * rad);
  y = CY - (int)lroundf(sinf(a) * rad);
}

static void drawPerson(int x, int y) {
  oled.fillCircle(x, y - 4, 1, SSD1306_WHITE);
  oled.drawFastVLine(x, y - 2, 4, SSD1306_WHITE);
  oled.drawLine(x, y - 1, x - 2, y + 1, SSD1306_WHITE);
  oled.drawLine(x, y - 1, x + 2, y + 1, SSD1306_WHITE);
  oled.drawLine(x, y + 2, x - 2, y + 4, SSD1306_WHITE);
  oled.drawLine(x, y + 2, x + 2, y + 4, SSD1306_WHITE);
}


static void drawCalib() {
  oled.clearDisplay();
  oled.setTextSize(1); oled.setTextColor(SSD1306_WHITE);
  oled.setCursor(0, 0);  oled.print("KALIBRASYON");
  char ss[18]; strncpy(ss, targetSsid, 17); ss[17] = 0;     // ekrana sigsin (21 karakter/satir)
  oled.setCursor(0, 11); oled.printf("Ag: %s", ss);
  oled.setCursor(0, 21); oled.printf("ch%d %ddBm tx%.0f", targetCh, (int)targetRssi, txQ / 4.0f);
  oled.setCursor(0, 31); oled.print("Hareket etme...");
  int total = N_SELECT + N_BASE;
  int done = (phase == SELECT) ? phaseCnt : N_SELECT + phaseCnt;
  oled.drawRect(0, 40, 128, 10, SSD1306_WHITE);
  oled.fillRect(2, 42, (int)(124.0f * done / total), 6, SSD1306_WHITE);
  oled.setCursor(0, 54); oled.printf("%lu pkt/sn", (unsigned long)ppsShown);
  if (ppsShown < 20) { oled.setCursor(72, 54); oled.print("az paket!"); }
  oled.display();
}

#define SWEEPS_PER_SEC 3.0f   // tek yon tarama/sn (sag->sol ya da sol->sag)
#define MARK_BIN (BINS / 2)    // insan isareti: "ileri" yon (tek alici yon olcemez)
static uint32_t pingAt = 0;
static int lastSweepSide = 0;

static void drawRadar() {
  oled.clearDisplay();
  oled.setTextSize(1); oled.setTextColor(SSD1306_WHITE);
  uint32_t now = millis();

  // Üst satır
  oled.setCursor(0, 0);
  oled.print(humanPresent ? "INSAN: VAR" : "INSAN: YOK");
  oled.setCursor(80, 0);
  if (!isnan(dieTemp) && dieTemp >= T_WARN) oled.printf("SICAK%2.0f", (float)dieTemp);
  else if (lastObjectMs && now - lastObjectMs < 1500) oled.print("NESNE x");
  else oled.printf("%3lupps", (unsigned long)ppsShown);

  // Mesafe halkaları (noktalı) + taban çizgisi
  for (int ring = 1; ring <= 3; ring++) {
    float rr = R * ring / 3.0f;
    for (int d = 0; d <= 180; d += (ring == 3 ? 3 : 6)) {
      float a = d * PI / 180.0f;
      oled.drawPixel(CX + lroundf(cosf(a) * rr), CY - lroundf(sinf(a) * rr), SSD1306_WHITE);
    }
  }
  oled.drawFastHLine(CX - R, CY, 2 * R + 1, SSD1306_WHITE);
  oled.fillCircle(CX, CY, 2, SSD1306_WHITE);

  // Tarama: zamana bagli ucgen dalga -> kare hizindan bagimsiz, saniyede SWEEPS_PER_SEC gecis
  float ph = fmodf(now * 0.001f * SWEEPS_PER_SEC, 2.0f);
  float u = ph < 1.0f ? ph : 2.0f - ph;            // 0..1..0
  sweep = (int)lroundf(u * (BINS - 1));
  int sx, sy; binXY(sweep, R, sx, sy);
  oled.drawLine(CX, CY, sx, sy, SSD1306_WHITE);
  // kuyruk: tarama yonunun gerisinde iki soluk cizgi
  int dir = ph < 1.0f ? 1 : -1;
  for (int k = 1; k <= 2; k++) {
    int tb = sweep - dir * k * 3;
    if (tb < 0 || tb >= BINS) continue;
    int tx, ty; binXY(tb, R, tx, ty);
    for (int i = 0; i <= 8; i++) {                 // noktali kuyruk
      if ((i + k) & 1) continue;
      oled.drawPixel(CX + (tx - CX) * i / 8, CY + (ty - CY) * i / 8, SSD1306_WHITE);
    }
  }

  // Insan isareti: sabit yerde, mesafe halkasinda. Tarama uzerinden gecince ping + iz.
  int mr = (int)(distNorm() * R);
  if (humanPresent) {
    int side = sweep < MARK_BIN ? -1 : 1;
    if (lastSweepSide && side != lastSweepSide) pingAt = now;   // tarama isaretin ustunden gecti
    lastSweepSide = side;
    if (abs(sweep - MARK_BIN) <= 4) {
      for (int b = max(0, sweep - 1); b <= min(BINS - 1, sweep + 1); b++) { echo[b] = 255; echoR[b] = mr; }
    }
  } else {
    lastSweepSide = 0;
  }
  // izleri ciz ve sondur (~1 sn)
  for (int b = 0; b < BINS; b++) {
    if (!echo[b]) continue;
    int x, y; binXY(b, echoR[b], x, y);
    if (echo[b] > 150) oled.fillCircle(x, y, 1, SSD1306_WHITE);
    else if (echo[b] > 50 || (b & 1)) oled.drawPixel(x, y, SSD1306_WHITE);
    echo[b] = echo[b] > 8 ? echo[b] - 8 : 0;
  }
  if (humanPresent) {
    int px, py; binXY(MARK_BIN, mr, px, py);
    if ((now / 250) & 1) drawPerson(px, py);       // 2 Hz yanip sonen isaret
    else oled.drawCircle(px, py, 3, SSD1306_WHITE);
    uint32_t dt = now - pingAt;
    if (pingAt && dt < 350) oled.drawCircle(px, py, 3 + dt / 40, SSD1306_WHITE);   // ping halkasi
  }

  oled.display();
}

// ---------------- Acilis animasyonu ----------------
struct SplBub { float x, y, v, ph; };
static SplBub splBub[7];
static bool splInit = false;

// Tek kare ciz. t: animasyon basindan beri ms. Giris efekti bir kez oynar; loopMode'da sonra
// yazi sabit kalir, sadece su ve baloncuklar hareket eder.
static void drawSplashFrame(uint32_t t, bool loopMode) {
  if (!oledOk) return;
  const char* l1 = "Diving into";
  const char* l2 = "FF YAMS";
  if (!splInit) {
    for (int i = 0; i < 7; i++) splBub[i] = { (float)(8 + i * 17), (float)(64 + i * 5), 0.5f + (i % 3) * 0.25f, i * 1.3f };
    splInit = true;
  }
  uint32_t tt = t;                             // giris efekti sadece bir kez; loop'ta yazi sabit kalir
  oled.clearDisplay();
  oled.setTextColor(SSD1306_WHITE);
  int n1 = min((int)strlen(l1), (int)(tt / 45));
  oled.setTextSize(1);
  int w1 = strlen(l1) * 6;
  oled.setCursor((128 - w1) / 2, 2);
  for (int i = 0; i < n1; i++) oled.print(l1[i]);
  if (n1 < (int)strlen(l1) && ((tt / 120) & 1)) oled.print('_');
  if (tt > 450) {
    int yy = 14 - max(0, (int)(700 - (int)tt) / 40);
    oled.setTextSize(2);
    oled.setCursor((128 - 7 * 12) / 2, yy);
    oled.print(l2);
  }
  float ts = t * 0.006f;
  int prevY = 0;
  for (int x = 0; x < 128; x++) {
    int y = 44 + (int)lroundf(2.5f * sinf(x * 0.12f + ts) + 1.2f * sinf(x * 0.31f - ts * 1.7f));
    if (x) oled.drawLine(x - 1, prevY, x, y, SSD1306_WHITE);
    prevY = y;
    if (((x + (int)(t / 60)) % 6) == 0) oled.drawPixel(x, y + 6 + (x % 3), SSD1306_WHITE);
  }
  for (int i = 0; i < 7; i++) {
    SplBub& b = splBub[i];
    b.y -= b.v * 1.6f;
    if (b.y < 44) { b.y = 64 + (i * 7) % 10; b.x = 6 + ((i * 37 + t / 13) % 116); }
    int bx = (int)(b.x + 2.0f * sinf(b.ph + t * 0.008f));
    oled.drawCircle(bx, (int)b.y, (i % 3 == 0) ? 2 : 1, SSD1306_WHITE);
  }
  oled.display();
}

static void bootSplash() {
  if (!oledOk) return;
  uint32_t t0 = millis();
  for (;;) {
    uint32_t t = millis() - t0;
    if (t > 2600) break;
    drawSplashFrame(t, false);
    delay(16);
  }
}

// ---------------- Kurulum ----------------

static uint8_t probeFrame[96];
static int probeLen = 0;

static void promiscNoop(void*, wifi_promiscuous_pkt_type_t) {}

// Çevredeki en güçlü (gizli olmayan) ağı seç
// CSI yalnizca OFDM (802.11g/n) paketlerinden cikar. Bircok modem beacon ve probe cevabini
// 1 Mbps DSSS (802.11b) ile yollar -> sinyal guclu olsa bile CSI = 0. Bu yuzden adaylar
// sinyal gucune gore siralanir ve her biri kisa sure dinlenip GERCEKTEN CSI veren secilir.
static void startCsi();
static void startSensingRadio();
static void msg(const char* a, const char* b);

static int trialTarget(uint32_t ms) {
  startCsi();
  startSensingRadio();
  setTx(TX_MAX_QDBM);                  // deneme sirasinda izin verilen en yuksek guc (8.5 dBm)
  xQueueReset(csiQ);
  uint32_t c0 = pktCount, t0 = millis();
  while (millis() - t0 < ms && !thermalTrip) { xQueueReset(csiQ); delay(50); }
  int pps = (int)((pktCount - c0) * 1000UL / ms);
  probeEnabled = false;
  esp_wifi_set_promiscuous(false);
  xQueueReset(csiQ);
  return pps;
}

struct Cand { uint8_t mac[6]; uint8_t ch; int rssi; char ssid[33]; };
static void useCand(const Cand& c) {
  memcpy(routerMac, c.mac, 6); targetCh = c.ch; targetRssi = c.rssi;
  strncpy(targetSsid, c.ssid, 32); targetSsid[32] = 0;
}

static bool pickTarget() {
  int n = WiFi.scanNetworks(false, false);
  Cand c[5]; int k = 0;
  bool used[64] = {0};
  for (; k < 5; k++) {
    int best = -1;
    for (int i = 0; i < n && i < 64; i++) {
      if (used[i] || WiFi.SSID(i).isEmpty()) continue;
      if (best < 0 || WiFi.RSSI(i) > WiFi.RSSI(best)) best = i;
    }
    if (best < 0) break;
    used[best] = true;
    memcpy(c[k].mac, WiFi.BSSID(best), 6); c[k].ch = WiFi.channel(best); c[k].rssi = WiFi.RSSI(best);
    strncpy(c[k].ssid, WiFi.SSID(best).c_str(), 32); c[k].ssid[32] = 0;
  }
  WiFi.scanDelete();
  if (k == 0) return false;
  int bestIdx = 0, bestPps = -1;
  for (int i = 0; i < k && !thermalTrip; i++) {
    useCand(c[i]);
    char l1[22]; snprintf(l1, sizeof(l1), "Deneniyor %d/%d", i + 1, k);
    msg(l1, c[i].ssid);
    int p = trialTarget(1500);
    char l2[22]; snprintf(l2, sizeof(l2), "%.12s: %d pkt/sn", c[i].ssid, p);
    msg(l1, l2);
    delay(300);
    if (p > bestPps) { bestPps = p; bestIdx = i; }
    if (p >= 15) break;                // en guclu CALISAN kaynak bulundu
  }
  useCand(c[bestIdx]);
  return true;
}

// ---------------- Kalici kalibrasyon (flash / NVS) ----------------
// Odada bir kez kalibre edilir; kaynak ag (BSSID), secilen alt tasiyicilar ve esik kaydedilir.
// Sonraki acilislarda ayni ag bulunursa kalibrasyon atlanir.
static bool hasSaved = false;
static uint8_t savedSel[N_SEL];
static float savedThr = 0;
static volatile bool pendingLoadedEv = false;

static void saveCalib() {
  Preferences pr;
  if (!pr.begin("wrcal", false)) return;
  pr.putUChar("v", 1);
  pr.putBytes("bssid", routerMac, 6);
  pr.putBytes("sel", sel, N_SEL);
  pr.putFloat("thr", threshold);
  pr.putString("ssid", targetSsid);
  pr.end();
  memcpy(savedSel, sel, N_SEL); savedThr = threshold; hasSaved = true;
}

static void clearSavedCalib() {
  Preferences pr;
  if (pr.begin("wrcal", false)) { pr.clear(); pr.end(); }
  hasSaved = false;
}

// Kayitli kalibrasyon varsa ve o ag hala goruluyorsa hedef olarak ayarlar.
static bool loadSavedTarget() {
  Preferences pr;
  if (!pr.begin("wrcal", true)) return false;
  uint8_t b[6]; float thr = 0;
  bool ok = pr.getUChar("v", 0) == 1 && pr.getBytesLength("bssid") == 6 && pr.getBytesLength("sel") == N_SEL;
  if (ok) { pr.getBytes("bssid", b, 6); pr.getBytes("sel", savedSel, N_SEL); thr = pr.getFloat("thr", 0); }
  pr.end();
  if (!ok || !(thr > 0)) return false;
  for (int i = 0; i < N_SEL; i++) if (savedSel[i] >= N_SC) return false;
  int n = WiFi.scanNetworks(false, true);
  int idx = -1;
  for (int i = 0; i < n; i++) if (!memcmp(WiFi.BSSID(i), b, 6)) { idx = i; break; }
  if (idx < 0) { WiFi.scanDelete(); return false; }
  memcpy(routerMac, b, 6);
  targetCh = WiFi.channel(idx);             // modem kanal degistirmis olabilir
  strncpy(targetSsid, WiFi.SSID(idx).c_str(), 32);
  targetRssi = WiFi.RSSI(idx);
  WiFi.scanDelete();
  savedThr = thr;
  msg("Kayitli kaynak", targetSsid);
  int p = trialTarget(1500);
  if (p < 5) { hasSaved = false; return false; }   // artik CSI vermiyor -> yeni kaynak sec
  hasSaved = true;
  return true;
}

static void applySavedCalib() {
  memcpy(sel, savedSel, N_SEL);
  threshold = savedThr;
  phaseCnt = 0; tPos = tFill = 0; hPos = 0;
  memset(hist, 0, sizeof(hist));
  humanPresent = false; lastHumanMs = 0;
  phase = RUN;
  pendingLoadedEv = true;
}

// Hedef AP'ye yönelik probe request çerçevesi
static void buildProbe() {
  uint8_t me[6]; esp_wifi_get_mac(WIFI_IF_STA, me);
  uint8_t* f = probeFrame; int k = 0;
  f[k++] = 0x40; f[k++] = 0x00;            // frame control: probe request
  f[k++] = 0x00; f[k++] = 0x00;            // duration
  memcpy(f + k, routerMac, 6); k += 6;     // addr1: hedef AP
  memcpy(f + k, me, 6); k += 6;            // addr2: biz
  memcpy(f + k, routerMac, 6); k += 6;     // addr3: BSSID
  f[k++] = 0x00; f[k++] = 0x00;            // sıra no (sürücü doldurur)
  int sl = strlen(targetSsid);
  f[k++] = 0x00; f[k++] = sl; memcpy(f + k, targetSsid, sl); k += sl;   // SSID
  const uint8_t rates[] = {0x01, 0x08, 0x82, 0x84, 0x8b, 0x96, 0x0c, 0x12, 0x18, 0x24};
  memcpy(f + k, rates, sizeof(rates)); k += sizeof(rates);
  f[k++] = 0x03; f[k++] = 0x01; f[k++] = targetCh;                       // DS param
  probeLen = k;
}


static void probeTask(void*) {
  for (;;) {
    if (probeEnabled && radioOn && !thermalTrip)
      esp_wifi_80211_tx(WIFI_IF_STA, probeFrame, probeLen, true);
    vTaskDelay(pdMS_TO_TICKS(PROBE_INTERVAL_MS));
  }
}

static void startSensingRadio() {
  esp_wifi_set_promiscuous_rx_cb(promiscNoop);
  wifi_promiscuous_filter_t flt = {};
  flt.filter_mask = WIFI_PROMIS_FILTER_MASK_MGMT | WIFI_PROMIS_FILTER_MASK_DATA;
  esp_wifi_set_promiscuous_filter(&flt);
  esp_wifi_set_promiscuous(true);
  esp_wifi_set_channel(targetCh, WIFI_SECOND_CHAN_NONE);
  buildProbe();
  static bool created = false;
  if (!created) { xTaskCreatePinnedToCore(probeTask, "probe", 3072, nullptr, 2, nullptr, 0); created = true; }
  probeEnabled = true;
}

static void startCsi() {
  wifi_csi_config_t c = {};
  c.lltf_en = true;
  c.htltf_en = false;
  c.stbc_htltf2_en = false;
  c.ltf_merge_en = true;
  c.channel_filter_en = false;
  c.manu_scale = false;
  c.shift = 0;
  ESP_ERROR_CHECK(esp_wifi_set_csi_config(&c));
  ESP_ERROR_CHECK(esp_wifi_set_csi_rx_cb(csiCb, nullptr));
  ESP_ERROR_CHECK(esp_wifi_set_csi(true));
}

static void msg(const char* a, const char* b = "") {
  oled.clearDisplay(); oled.setTextSize(1); oled.setTextColor(SSD1306_WHITE);
  oled.setCursor(0, 20); oled.print(a);
  oled.setCursor(0, 32); oled.print(b);
  oled.display();
}

// ---------------- Termal koruma ----------------
// Tasarim: ayri, en yuksek oncelikli gorev; ana donguye bagimli degil.
//  - Sicaklik >= T_TRIP  -> vericiyi/alicıyi kapatir (kart calismaya, USB ve OLED'e devam eder)
//  - Sensor 3 kez ust uste okunamaz/sacma deger verirse -> SICAK varsayilir (fail-safe)
//  - Bu gorev ya da ana dongu 5 sn takilirsa -> gorev bekcisi (TWDT) karti resetler;
//    acilista WiFi'den once sicaklik kontrol edilir, sicaksa WiFi acilmaz.
static temperature_sensor_handle_t tsens = nullptr;
static volatile int thermalReason = 0;          // 1 = sicaklik, 2 = sensor hatasi
static volatile uint32_t coolSinceMs = 0;
static volatile uint8_t pendingThermalEv = 0;   // 1 shutdown, 2 resume (ana dongu yazdirir)
static volatile bool sensingReady = false;      // hedef ag secildi, CSI ayarli
static volatile bool needRecal = false;
static volatile uint32_t simHotUntil = 0;     // "ttest" komutu: gercek yolu sahte sicaklikla dener
static SemaphoreHandle_t radioMtx;

static bool readTemp(float& t) {
  if (!tsens) return false;
  float v;
  if (temperature_sensor_get_celsius(tsens, &v) != ESP_OK) return false;
  if (!(v > -20.0f && v < 130.0f)) return false;   // NaN ve sacma degerleri reddet
  t = v;
  return true;
}

static void radioStopLocked() {
  probeEnabled = false;
  vTaskDelay(pdMS_TO_TICKS(2 * PROBE_INTERVAL_MS));   // devam eden gonderim bitsin
  esp_wifi_set_csi(false);
  esp_wifi_set_promiscuous(false);
  esp_wifi_stop();                                    // RF tamamen kapali: asil isi kaynagi
  radioOn = false;
}

static void radioStartLocked() {
  if (esp_wifi_start() != ESP_OK) return;
  setTx(txQ);                                // tam guc aninin olmamasi icin hemen
  esp_wifi_set_promiscuous_rx_cb(promiscNoop);
  wifi_promiscuous_filter_t flt = {};
  flt.filter_mask = WIFI_PROMIS_FILTER_MASK_MGMT | WIFI_PROMIS_FILTER_MASK_DATA;
  esp_wifi_set_promiscuous_filter(&flt);
  esp_wifi_set_promiscuous(true);
  esp_wifi_set_channel(targetCh, WIFI_SECOND_CHAN_NONE);
  setTx(txQ);
  esp_wifi_set_csi(true);
  radioOn = true;
  probeEnabled = true;
  needRecal = true;   // ortam ve isi degisti: yeniden kalibre et
}

static volatile uint8_t thermalStage = 0;      // 0 normal, 1 RF kapali, 2 RF+USB kapali, 3 cip kapatiliyor
static volatile bool stage2Pending = false, stage2Undo = false, shutdownReq = false;
static volatile bool usbOff = false;

static void thermalTask(void*) {
  esp_task_wdt_add(NULL);
  int errs = 0;
  static float histT[40];          // son 20 sn (0.5 sn araliklarla)
  int hN = 0, hI = 0;
  uint32_t stageMs = 0;
  auto riseOver = [&](int n) -> float {          // son n ornekteki artis
    if (hN <= n || isnan(dieTemp)) return 0;
    return dieTemp - histT[(hI - 1 - n + 40 * 2) % 40];
  };
  for (;;) {
    esp_task_wdt_reset();
    float t;
    if (readTemp(t)) {
      errs = 0;
      if (simHotUntil && (int32_t)(simHotUntil - millis()) > 0) t = T_TRIP + 5.0f;   // test
      dieTemp = t;
      histT[hI] = t; hI = (hI + 1) % 40; if (hN < 40) hN++;
    }
    else if (errs < 1000) errs++;
    bool sensorBad = errs >= 3;
    bool hot = sensorBad || (!isnan(dieTemp) && dieTemp >= T_TRIP);
    float T = isnan(dieTemp) ? 0 : dieTemp;
    uint32_t now = millis();

    // ---- Kademe 3: cipi tamamen kapat (her kademeden dogrudan gelinebilir) ----
    if (T >= T_STAGE3 || errs >= 20 ||
        (thermalStage == 2 && now - stageMs >= 15000 && riseOver(30) >= 2.0f)) {
      thermalTrip = true;
      thermalStage = 3;
      probeEnabled = false;
      esp_wifi_set_csi(false); esp_wifi_stop(); radioOn = false;
      shutdownReq = true;                        // ana dongu OLED'e yazip uyusun
      for (int i = 0; i < 10; i++) { esp_task_wdt_reset(); vTaskDelay(pdMS_TO_TICKS(100)); }
      // ana dongu 1 sn icinde yapamadiysa (takildiysa) burada kapat
      esp_sleep_disable_wakeup_source(ESP_SLEEP_WAKEUP_ALL);
      esp_deep_sleep_start();
    }

    if (!thermalTrip && hot) {
      // ---- Kademe 1: WiFi ile ilgili her sey kapanir ----
      thermalReason = sensorBad ? 2 : 1;
      thermalTrip = true;               // once bayrak: diger gorevler hemen geri cekilir
      thermalStage = 1;
      stageMs = now;
      if (xSemaphoreTake(radioMtx, pdMS_TO_TICKS(2000)) == pdTRUE) {
        if (radioOn) radioStopLocked();
        xSemaphoreGive(radioMtx);
      } else {
        probeEnabled = false;
        esp_wifi_set_csi(false); esp_wifi_stop(); radioOn = false;
      }
      coolSinceMs = 0;
      pendingThermalEv = 1;
    } else if (thermalTrip) {
      // ---- Kademe 2: RF kapaliyken hala isiniyorsa USB seriyi de kes ----
      if (thermalStage == 1 && (T >= T_STAGE2 || (now - stageMs >= 10000 && riseOver(20) >= 3.0f))) {
        thermalStage = 2;
        stageMs = now;
        stage2Pending = true;
      }
      if (!sensorBad && !isnan(dieTemp) && dieTemp < T_RESUME) {
        if (!coolSinceMs) coolSinceMs = millis() | 1;
        if (millis() - coolSinceMs >= T_RESUME_HOLD_MS) {
          if (xSemaphoreTake(radioMtx, pdMS_TO_TICKS(2000)) == pdTRUE) {
            if (thermalStage == 2) stage2Undo = true;
            if (sensingReady && !radioOn && !idleMode) radioStartLocked();
            thermalTrip = false;
            thermalStage = 0;
            thermalReason = 0;
            coolSinceMs = 0;
            pendingThermalEv = 2;
            xSemaphoreGive(radioMtx);
          }
        }
      } else {
        coolSinceMs = 0;
      }
    }
    vTaskDelay(pdMS_TO_TICKS(500));
  }
}

// Kademe 3: OLED'e kalici mesaj yaz, kaydi tut, cipi uyandirma kaynagi olmadan uyut.
// SSD1306 kendi bellegindeki goruntuyu gostermeye devam eder.
static void doThermalShutdown() {
  float t = isnan(dieTemp) ? -1 : (float)dieTemp;
  if (!usbOff) {
    Serial.printf("{\"type\":\"event\",\"ev\":\"thermal_poweroff\",\"temp\":%.1f}\n", t);
    Serial.flush();
  }
  Preferences pr;
  if (pr.begin("wrtherm", false)) { pr.putFloat("t", t); pr.putUInt("n", pr.getUInt("n", 0) + 1); pr.end(); }
  if (oledOk) {
    oled.invertDisplay(false);
    oled.clearDisplay();
    oled.setTextColor(SSD1306_WHITE);
    oled.setTextSize(2);
    oled.setCursor(10, 0);  oled.print("TERMAL");
    oled.setCursor(4, 17);  oled.print("KAPATMA");
    oled.setTextSize(1);
    oled.setCursor(0, 36);
    if (t > 0) oled.printf("Cip kapatildi %.0f C", t); else oled.print("Cip kapatildi (sensor)");
    oled.setCursor(0, 46); oled.print("USB'yi cikar, sogusun");
    oled.setCursor(0, 56); oled.print("Acmak: RST / tak-cikar");
    oled.display();
  }
  delay(50);
  esp_sleep_disable_wakeup_source(ESP_SLEEP_WAKEUP_ALL);
  esp_deep_sleep_start();
}

static void thermalInit() {
  radioMtx = xSemaphoreCreateMutex();
  temperature_sensor_config_t cfg = TEMPERATURE_SENSOR_CONFIG_DEFAULT(20, 100);
  if (temperature_sensor_install(&cfg, &tsens) == ESP_OK) temperature_sensor_enable(tsens);
  else tsens = nullptr;                    // okunamaz -> 1.5 sn icinde fail-safe devreye girer
  esp_task_wdt_config_t w = {};
  w.timeout_ms = WDT_TIMEOUT_MS;
  w.idle_core_mask = 0;
  w.trigger_panic = true;                  // panik -> reset
  if (esp_task_wdt_reconfigure(&w) != ESP_OK) esp_task_wdt_init(&w);
  xTaskCreatePinnedToCore(thermalTask, "thermal", 3072, nullptr, configMAX_PRIORITIES - 1, nullptr, 1);
  vTaskDelay(pdMS_TO_TICKS(700));          // ilk olcum gelsin
}

static void drawThermal() {
  if (!oledOk) return;
  bool blink = (millis() / 400) & 1;
  oled.clearDisplay();
  oled.setTextColor(SSD1306_WHITE);
  oled.setTextSize(2);
  oled.setCursor(10, 0);  oled.print("TERMAL");
  oled.setCursor(10, 17); oled.print("KORUMA");
  oled.setTextSize(1);
  oled.setCursor(0, 36);
  if (thermalReason == 2) oled.print("Sensor okunamadi!");
  else oled.printf("Cip: %.1f C (>%.0f)", (float)dieTemp, T_TRIP);
  oled.setCursor(0, 46); oled.print(thermalStage >= 2 ? "K2: WiFi+USB kapali" : "K1: WiFi kapali");
  oled.setCursor(0, 56);
  if (coolSinceMs) oled.printf("Soguyor... %lus", (unsigned long)((millis() - coolSinceMs) / 1000));
  else oled.printf("Devam: <%.0f C, 30 sn", T_RESUME);
  oled.invertDisplay(blink);
  oled.display();
}

// ---------------- Uygulamaya raporlama (USB seri, satır başına JSON) ----------------
static void sendHello() {
  Serial.println("{\"type\":\"hello\",\"dev\":\"WifiRadar\",\"fw\":\"2.2\",\"chip\":\"esp32s3\"}");
}

static void jsonEsc(const char* in, char* out, size_t n) {
  size_t k = 0;
  for (; *in && k + 2 < n; in++) {
    char c = *in;
    if (c == '"' || c == '\\') { out[k++] = '\\'; out[k++] = c; }
    else if ((uint8_t)c >= 0x20) out[k++] = c;
  }
  out[k] = 0;
}

static float distNorm();
static void sendState() {
  const char* ph = thermalTrip ? "thermal" : idleMode ? "idle" : scanning ? "scan" : phase == SELECT ? "select" : phase == BASELINE ? "baseline" : "run";
  float cal = phase == RUN ? 1.0f : (float)((phase == SELECT ? phaseCnt : N_SELECT + phaseCnt)) / (N_SELECT + N_BASE);
  float thr = phase == RUN ? threshold : 0, ratio = phase == RUN ? mvNow / threshold : 0;
  uint32_t now = millis();
  bool obj = lastObjectMs && now - lastObjectMs < 1500;
  char ss[70]; jsonEsc(targetSsid, ss, sizeof(ss));
  Serial.printf("{\"type\":\"state\",\"phase\":\"%s\",\"cal\":%.3f,\"pps\":%lu,\"mv\":%.4e,\"thr\":%.4e,\"ratio\":%.3f,"
                "\"human\":%d,\"periodic\":%d,\"obj\":%d,\"dist\":%.3f,\"ssid\":\"%s\",\"ch\":%d,\"rssi\":%d,\"up\":%lu,"
                "\"temp\":%.1f,\"thermal\":%d,\"treason\":%d,\"tcool\":%lu,\"tx\":%.1f,\"saved\":%d,\"tstage\":%d}\n",
                ph, cal, (unsigned long)ppsShown, mvNow, thr, ratio, humanPresent, periodic, obj,
                humanPresent ? distNorm() : -1.0f, ss, targetCh, (int)targetRssi, (unsigned long)(now / 1000),
                isnan(dieTemp) ? -1.0f : (float)dieTemp, thermalTrip ? 1 : 0, (int)thermalReason,
                coolSinceMs ? (unsigned long)((now - coolSinceMs) / 1000) : 0UL, txQ / 4.0f, hasSaved ? 1 : 0, (int)thermalStage);
}

static void handleCommands() {
  static char line[32]; static int len = 0;
  while (Serial.available()) {
    char c = Serial.read();
    if (c == '\n' || c == '\r') {
      line[len] = 0;
      if (!strcmp(line, "hello")) sendHello();
      else if (!strcmp(line, "ttest")) simHotUntil = millis() + 20000;
      else if (!strcmp(line, "recal") && idleMode) { }
      else if (!strcmp(line, "recal")) { resetCalib(); memset(echo, 0, sizeof(echo)); }
      else if (!strcmp(line, "rescan") && thermalTrip) { /* termal korumada yeniden tarama yok */ }
      else if (!strcmp(line, "rescan")) { clearSavedCalib(); msg("Kaynak ag", "yeniden seciliyor"); delay(300); ESP.restart(); }
      len = 0;
    } else if (len < 31) line[len++] = c;
  }
}

// Algilamayi kapatip animasyon moduna gec (restart'a kadar).
static void enterIdle(bool noPackets) {
  if (idleMode) return;
  if (noPackets) {
    Serial.println("{\"type\":\"event\",\"ev\":\"no_packets\"}");
    if (oledOk) {
      oled.invertDisplay(false);
      oled.clearDisplay(); oled.setTextColor(SSD1306_WHITE);
      oled.setTextSize(2); oled.setCursor(22, 8); oled.print("OLMADI");
      oled.setTextSize(1);
      oled.setCursor(0, 34); oled.printf("Az paket: %lu/sn", (unsigned long)ppsShown);
      oled.setCursor(0, 46); oled.printf("(%d sn boyunca <%d)", LOW_PPS_SEC, LOW_PPS);
      oled.setCursor(0, 56); oled.print("Yeniden: RST tusu");
      oled.display();
    }
    for (int i = 0; i < 30; i++) { esp_task_wdt_reset(); delay(100); }
  }
  idleMode = true;
  if (xSemaphoreTake(radioMtx, pdMS_TO_TICKS(2000)) == pdTRUE) {
    if (radioOn) radioStopLocked();
    xSemaphoreGive(radioMtx);
  }
  humanPresent = false; lastHumanMs = 0;
  idleSince = millis();
  Serial.println("{\"type\":\"event\",\"ev\":\"idle\"}");
}

void setup() {
  setCpuFrequencyMhz(CPU_MHZ);
  Serial.begin(115200);
  Serial.setTxTimeoutMs(0);   // USB kablosu yokken bloklanmasin
  pinMode(RECAL_PIN, INPUT_PULLUP);
  Wire.begin(PIN_SDA, PIN_SCL, 400000);
  if (!oled.begin(SSD1306_SWITCHCAPVCC, OLED_ADDR)) {
    oledOk = false;
  }
  bootSplash();
  csiQ = xQueueCreate(128, sizeof(CsiPkt));
  thermalInit();                          // WiFi'den ONCE: sicaksa radyo hic acilmaz
  {
    Preferences pr;
    if (pr.begin("wrtherm", false)) {
      float lt = pr.getFloat("t", NAN);
      if (!isnan(lt)) {
        Serial.printf("{\"type\":\"event\",\"ev\":\"thermal_last_poweroff\",\"temp\":%.1f}\n", lt);
        char b2[24]; snprintf(b2, sizeof(b2), "%.0f C'de kapanmisti", lt);
        msg("ONCEKI TERMAL KAPATMA", b2);
        pr.remove("t");
        for (int i = 0; i < 30; i++) delay(100);
      }
      pr.end();
    }
  }
  sendHello();
  while (thermalTrip) { if (shutdownReq) doThermalShutdown(); drawThermal(); sendState(); delay(100); }
  WiFi.mode(WIFI_STA);
  setTx(TX_POWER_QDBM);                     // TARAMADAN ONCE gucu sinirla (varsayilan 20 dBm idi)
  radioOn = true;
  WiFi.setSleep(false);
  WiFi.disconnect();
  msg("WiFi yayini araniyor", "(baglanmadan)");
  for (;;) {
    while (thermalTrip) { if (shutdownReq) doThermalShutdown(); drawThermal(); sendState(); delay(100); }
    if (!radioOn) { esp_wifi_start(); setTx(txQ); radioOn = true; }
    if (loadSavedTarget()) break;           // odada daha once kalibre edildiyse ayni agi kullan
    if (pickTarget()) break;
    msg("Yakinda WiFi yok", "5 sn sonra tekrar");
    for (int i = 0; i < 50 && !thermalTrip; i++) delay(100);
  }
  scanning = false;
  sendHello();
  msg("Kaynak:", targetSsid);
  delay(800);
  xSemaphoreTake(radioMtx, portMAX_DELAY);
  if (!thermalTrip) {
    startCsi();
    startSensingRadio();
    setTx(txQ);
  } else {
    // tam bu sirada isindiysa: CSI ayarini yap ama radyoyu kapali birak
    startCsi(); startSensingRadio(); radioStopLocked();
  }
  sensingReady = true;
  xSemaphoreGive(radioMtx);
  if (hasSaved) applySavedCalib(); else resetCalib();
}

void loop() {
  static bool wdtAdded = false;
  if (!wdtAdded) { esp_task_wdt_add(NULL); wdtAdded = true; }
  esp_task_wdt_reset();

  if (shutdownReq) doThermalShutdown();       // geri donmez
  if (stage2Pending) {
    stage2Pending = false;
    Serial.printf("{\"type\":\"event\",\"ev\":\"thermal_stage2\",\"temp\":%.1f}\n", (float)dieTemp);
    Serial.flush();
    delay(20);
    usbOff = true;
    Serial.end();
    setCpuFrequencyMhz(80);
  }
  if (stage2Undo) {
    stage2Undo = false;
    setCpuFrequencyMhz(CPU_MHZ);
    Serial.begin(115200);
    Serial.setTxTimeoutMs(0);
    usbOff = false;
  }

  if (pendingThermalEv && !usbOff) {
    uint8_t e = pendingThermalEv; pendingThermalEv = 0;
    if (e == 1) Serial.printf("{\"type\":\"event\",\"ev\":\"thermal_shutdown\",\"temp\":%.1f,\"reason\":%d}\n", (float)dieTemp, (int)thermalReason);
    else Serial.printf("{\"type\":\"event\",\"ev\":\"thermal_resume\",\"temp\":%.1f}\n", (float)dieTemp);
  }
  if (needRecal) { needRecal = false; memset(echo, 0, sizeof(echo)); if (hasSaved) applySavedCalib(); else resetCalib(); }
  if (pendingLoadedEv) { pendingLoadedEv = false; Serial.println("{\"type\":\"event\",\"ev\":\"calibration_loaded\"}"); }

  CsiPkt p;
  if (thermalTrip || idleMode) {
    while (xQueueReceive(csiQ, &p, 0) == pdTRUE) {}
    humanPresent = false; lastHumanMs = 0;
  } else {
    while (xQueueReceive(csiQ, &p, 0) == pdTRUE) processPacket(p);
    updateClassifier();
  }
  if (!usbOff) {
    handleCommands();
    static uint32_t lastState = 0;
    if (millis() - lastState >= 100) { lastState = millis(); sendState(); }
  }

  static uint32_t lastPps = 0, lastCnt = 0;
  uint32_t now = millis();
  if (now - lastPps >= 1000) {
    ppsShown = pktCount - lastCnt; lastCnt = pktCount; lastPps = now;
    // LOW_PPS_SEC sn boyunca paket az (< LOW_PPS/sn) ise: "olmadi" de, animasyon moduna gec
    static uint8_t lowSec = 0;
    static bool firstSec = true;               // radyo acildiktan sonraki ilk (yarim) saniyeyi sayma
    if (!idleMode && !thermalTrip && sensingReady && radioOn) {
      if (firstSec) firstSec = false;
      else if (ppsShown < LOW_PPS) { if (lowSec < 255) lowSec++; }
      else lowSec = 0;
    } else { lowSec = 0; firstSec = true; }
    if (lowSec >= LOW_PPS_SEC) { lowSec = 0; enterIdle(true); }
    // Uyarlamali verici gucu: paket azsa (modem uzak) artir, boldaysa azalt (daha az isi)
    static uint8_t txTick = 0;
    if (++txTick >= 3) {
      txTick = 0;
      if (radioOn && !thermalTrip && sensingReady && xSemaphoreTake(radioMtx, 0) == pdTRUE) {
        // Kaynak yakinsa (guclu sinyal) cok az guc yeter: tavan sinyale gore belirlenir,
        // paket azsa bu tavana kadar artirilir, boldaysa azaltilir. Hepsi TX_MAX_QDBM ile sinirli.
        int r = targetRssi;
        int ceil = r > -55 ? 8 : (r > -70 ? 20 : TX_MAX_QDBM);
        if (ppsShown < 10) ceil = TX_MAX_QDBM;       // paket yoksa sinira kadar dene
        int q = txQ;
        if (ppsShown < 20) q += 8; else if (ppsShown > 40) q -= 4;
        if (q > ceil) q = ceil;
        if (q != txQ) setTx(q);
        xSemaphoreGive(radioMtx);
      }
    }

  }

  // BOOT tusu: basip birak -> kalibrasyonu iptal et, EN YAKIN (en guclu) yayini ara, onunla kalibre et
  // (telefon/bilgisayar hotspot'unu karta yakin acip bu tusa basman yeterli)
  static uint32_t pressT = 0;
  static bool longDone = false;
  if (digitalRead(RECAL_PIN) == LOW) {
    if (!pressT) { pressT = now; longDone = false; }
    if (!longDone && now - pressT >= 3000) { longDone = true; enterIdle(false); }   // 3 sn: animasyon modu
  } else {
    if (pressT && !longDone && !idleMode && now - pressT > 80) {   // kisa basis (80 ms parazit filtresi)
      clearSavedCalib();
      msg("En yakin kaynak", "araniyor...");
      delay(700);
      ESP.restart();
    }
    pressT = 0;
  }

  static uint32_t lastDraw = 0;
  if (now - lastDraw >= (((phase == RUN || idleMode) && !thermalTrip) ? 33 : 100)) {   // radar 30 kare/sn, diger ekranlar 10
    lastDraw = now;
    if (thermalTrip) drawThermal();
    else if (idleMode) { if (oledOk) oled.invertDisplay(false); drawSplashFrame(now - idleSince, true); }
    else { if (oledOk) oled.invertDisplay(false); if (phase == RUN) drawRadar(); else drawCalib(); }
  }
  delay(5);   // bosta islemciyi uyut; CSI kuyrugu bu sure icin fazlasiyla buyuk
}
