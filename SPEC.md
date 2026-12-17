# WifiRadar companion app — shared spec (all agents must follow exactly)

## Device
ESP32-S3 Super Mini running WifiRadar firmware (WiFi CSI human-motion sensing).
USB: native USB-Serial/JTAG, VID 0x303A, PID 0x1001 (CDC-ACM). Baud 115200 (ignored by USB CDC but set it anyway).
Also accept any CDC-ACM device that sends a `hello` line (other PIDs, e.g. 0x0002, 0x1001, 0x4001...).

## Protocol (newline-delimited JSON, UTF-8, `\n` terminated)
Host must ignore any line that does not parse as JSON or has an unknown `type`.

ESP -> host:
- On boot and whenever it receives `hello`:
  `{"type":"hello","dev":"WifiRadar","fw":"1.1","chip":"esp32s3"}`
- 10 times per second:
  `{"type":"state","phase":"select","cal":0.42,"pps":48,"mv":1.2e-5,"thr":3.4e-5,"ratio":0.35,"human":0,"periodic":0,"obj":0,"dist":-1,"ssid":"HomeNet","ch":6,"rssi":-54,"up":123}`
  - `phase`: "scan" (looking for a WiFi source) | "select" | "baseline" (both = calibrating) | "run"
  - `cal`: calibration progress 0..1 (1 when phase=run)
  - `pps`: CSI packets per second (healthy >= 30)
  - `mv`: current moving variance, `thr`: detection threshold (0 while calibrating), `ratio` = mv/thr (0 while calibrating)
  - `human`: 1 = a person is present (irregular motion in last 4 s)
  - `periodic`: 1 = current motion classified as periodic (fan/machine) ; `obj`: 1 = a non-human moving object was filtered in last 1.5 s
  - `dist`: 0..1 rough distance estimate (0 = very near, 1 = far), -1 when no human
  - `ssid`,`ch`,`rssi`: WiFi source used for sensing (device is NOT connected to it; passive/probe based)
  - `up`: uptime seconds
- Events: `{"type":"event","ev":"human_in"}` / `{"type":"event","ev":"human_out"}` / `{"type":"event","ev":"calibrated"}`

Host -> ESP (plain text lines): `hello\n`, `recal\n` (recalibrate), `rescan\n` (pick a new WiFi source, reboots).

IMPORTANT honesty rule for UI: sensing gives presence + rough distance only, NOT direction/angle and NOT a reliable person count. The radar shows a range ring; the sweep "paints" the ring. Show a small caption: "Yön ölçülmez · mesafe yaklaşık". Never show fake multiple people.

## UI language: Turkish. App name: "WifiRadar".

## Design language: Bento grid (dark)
- Background #0B0D10. Tile bg #15181D, tile border 1px #232830, radius 24px (Android: 24.dp), gap 12px, tile padding 18px.
- Text primary #F2F4F7, secondary #8A93A3. Font: system UI / Inter-like; numbers tabular, big numbers 44–64px weight 700.
- Accent (human/present): #B8F35A (lime). Warn/object: #FFB547. Danger/disconnected: #FF5C5C. Info/signal: #5AC8FA.
- Tiles subtle: no heavy shadows; optional 1px inner highlight. Motion: 200ms ease transitions; presence tile glows (box-shadow lime 30% alpha) when human=1.
- Grid (phone portrait, 2 columns):
  1. Radar — 2x2 (full width, square)
  2. Durum (Presence) — 1x1: big "VAR"/"YOK", lime when VAR, person icon
  3. Mesafe — 1x1: "YAKIN"/"ORTA"/"UZAK" (dist <0.35 / <0.7 / else), plus thin bar; "—" when no human
  4. Hareket grafiği — 2x1: last 60 s line of ratio (mv/thr) with a dashed line at 1.0 (threshold); fill lime under line when human
  5. Sinyal kaynağı — 1x1: SSID, kanal, RSSI dBm, pps (pps<30 shows warn color "zayıf")
  6. Kalibrasyon — 1x1: progress ring or bar (cal), state text, button "Yeniden kalibre et" (sends `recal`)
  7. Olaylar — 2x1: last 8 events with HH:MM:SS ("İnsan girdi", "İnsan çıktı", "Kalibrasyon bitti", "Nesne filtrelendi")
  8. Cihaz — 2x1 (bottom): connection status dot + text ("Bağlı · WifiRadar fw 1.1" / "Bağlantı yok"), uptime, buttons "Bağlan" / "Kaynağı değiştir" (sends `rescan`)
- Desktop (>= 900px wide): 4 columns; radar 2x2 at top-left, others flow.

## Radar visual (both platforms)
Semicircle or full circle radar (use FULL circle on app), 3 dotted range rings labelled "yakın/orta/uzak", rotating sweep line with a fading trailing wedge (lime, alpha gradient), 1 rev / 3 s. When human=1: an echo arc segment is painted at radius r = (0.15 + 0.8*dist) * R wherever the sweep passes; echoes fade over ~3 s; plus a small person glyph at the sweep∩ring point. When periodic/obj: nothing on radar (filtered). Center dot = sensor. Caption under radar: "Yön ölçülmez · mesafe yaklaşık".

## Demo mode
When no device is connected, a "Demo" toggle may feed synthetic state (clearly labelled "DEMO").

---
## Web app contract (folder /home/claude/app/web, plain JS, no build step, no external CDN)
- `serial.js` defines global `class WifiRadarLink` (EventTarget-like):
  - `link.on(name, cb)` names: `"state"`(obj), `"hello"`(obj), `"event"`(obj), `"status"`({connected:bool, label:string, demo:bool}), `"log"`(string)
  - `await link.autoConnect()` — reconnects silently to a previously granted port (navigator.serial.getPorts()), and listens to navigator.serial "connect"/"disconnect" for hot-plug auto-detect.
  - `await link.connect()` — must be called from a click; requestPort with filters [{usbVendorId:0x303A}].
  - `link.send("recal")`, `link.disconnect()`, `link.setDemo(bool)`, `link.supported` (bool).
  - Fallback: if `navigator.serial` missing but `navigator.usb` present, implement CDC-ACM over WebUSB (claim the CDC data interface, SET_CONTROL_LINE_STATE DTR=1). Else `supported=false`.
- `radar.js` defines global `class RadarView` : `new RadarView(canvasEl)`, `.update(state)`, auto-animates with requestAnimationFrame, handles devicePixelRatio and resize.
- `index.html` + `styles.css` + `app.js` : the bento page; loads `serial.js`, `radar.js`, `app.js` with plain <script src>. Later I will inline everything into one file, so no modules/imports, no fetch of local files.

## Android contract (folder /home/claude/app/android, single module `app`, namespace/applicationId `com.wifiradar.app`)
Versions: AGP 8.7.3, Kotlin 2.0.21 with `org.jetbrains.kotlin.plugin.compose`, Compose BOM 2024.12.01, Material3, minSdk 24, target/compileSdk 35, JVM 17. No third-party USB library (use android.hardware.usb directly). JSON via org.json.
Shared types in `app/src/main/java/com/wifiradar/app/model/Models.kt` (owned by USB agent, but use exactly these):
```kotlin
package com.wifiradar.app.model
data class RadarState(val phase:String="scan", val cal:Float=0f, val pps:Int=0, val mv:Double=0.0, val thr:Double=0.0,
  val ratio:Float=0f, val human:Boolean=false, val periodic:Boolean=false, val obj:Boolean=false, val dist:Float=-1f,
  val ssid:String="", val ch:Int=0, val rssi:Int=0, val up:Int=0)
sealed interface ConnStatus { data object Disconnected: ConnStatus; data object NeedsPermission: ConnStatus; data class Connected(val fw:String): ConnStatus }
data class RadarEvent(val timeMs:Long, val ev:String)   // ev: human_in, human_out, calibrated, object
```
`app/src/main/java/com/wifiradar/app/usb/UsbLink.kt`:
```kotlin
class UsbLink(context: Context) {
  val state: StateFlow<RadarState>; val status: StateFlow<ConnStatus>
  val events: StateFlow<List<RadarEvent>>      // newest first, max 50 (also add "object" when obj goes 0->1)
  val ratioHistory: StateFlow<List<Float>>     // last 600 ratio samples (60 s)
  val demo: StateFlow<Boolean>
  fun start()   // register attach/detach receivers, auto-open already-attached device
  fun stop()
  fun send(cmd: String)
  fun connect() // find device, request permission if needed
  fun setDemo(on: Boolean)
}
```
Auto-detect: manifest intent-filter `android.hardware.usb.action.USB_DEVICE_ATTACHED` on MainActivity + `res/xml/device_filter.xml` with vendor-id 12346 (0x303A). MainActivity calls `UsbLink.start()` in onStart, `stop()` in onStop, and handles onNewIntent attach.
File ownership: USB agent: model/, usb/, AndroidManifest.xml, res/xml/. UI agent: MainActivity.kt, ui/ (BentoScreen.kt, RadarCanvas.kt, Tiles.kt, Theme.kt), res/values/strings.xml, res/values/themes.xml. Build agent: settings.gradle.kts, build.gradle.kts (root+app), gradle.properties, gradle/wrapper/*, gradlew, gradlew.bat, .github/workflows/android.yml, README.md, res/drawable launcher icon (adaptive, vector) + res/mipmap-anydpi-v26.
