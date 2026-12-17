// OledMirror: draws exactly what the 128x64 SSD1306 on the ESP shows,
// re-implemented from the firmware's drawRadar()/drawCalib() using the same state.
class OledMirror {
  constructor(canvas) {
    this.c = canvas; this.c.width = 128; this.c.height = 64;
    this.g = canvas.getContext('2d');
    this.s = null; this.at = 0;
    this.BINS = 60; this.echo = new Uint8Array(60); this.echoR = new Uint8Array(60);
    this.sweep = 0; this.dir = 1;
    setInterval(() => this.frame(), 50);          // same 20 fps as firmware
  }
  update(s) { this.s = s; this.at = Date.now(); }
  px(x, y) { this.g.fillRect(x | 0, y | 0, 1, 1); }
  text(t, x, y) { this.g.fillText(t, x, y + 7); }
  line(x0, y0, x1, y1) {
    let dx = Math.abs(x1 - x0), dy = -Math.abs(y1 - y0), sx = x0 < x1 ? 1 : -1, sy = y0 < y1 ? 1 : -1, e = dx + dy;
    for (;;) { this.px(x0, y0); if (x0 === x1 && y0 === y1) break; const e2 = 2 * e;
      if (e2 >= dy) { e += dy; x0 += sx; } if (e2 <= dx) { e += dx; y0 += sy; } }
  }
  binXY(b, r) { const a = Math.PI - (b + 0.5) * Math.PI / this.BINS;
    return [64 + Math.round(Math.cos(a) * r), 63 - Math.round(Math.sin(a) * r)]; }
  person(x, y) {
    this.g.fillRect(x - 1, y - 5, 3, 3);
    this.line(x, y - 2, x, y + 1); this.line(x, y - 1, x - 2, y + 1); this.line(x, y - 1, x + 2, y + 1);
    this.line(x, y + 2, x - 2, y + 4); this.line(x, y + 2, x + 2, y + 4);
  }
  frame() {
    const g = this.g, s = this.s;
    g.fillStyle = '#000'; g.fillRect(0, 0, 128, 64);
    g.fillStyle = '#d6f0ff'; g.font = '8px monospace'; g.textBaseline = 'alphabetic';
    if (!s || Date.now() - this.at > 2000) { this.text('USB baglantisi yok', 4, 28); return; }
    if (s.phase === 'thermal' || s.thermal === 1) {
      const blink = (Date.now() / 400 | 0) & 1;
      g.fillStyle = blink ? '#d6f0ff' : '#000'; g.fillRect(0, 0, 128, 64);
      g.fillStyle = blink ? '#000' : '#d6f0ff';
      g.font = 'bold 15px monospace'; g.fillText('TERMAL', 10, 14); g.fillText('KORUMA', 10, 31);
      g.font = '8px monospace';
      this.text(s.treason === 2 ? 'Sensor okunamadi!' : 'Cip: ' + (+s.temp).toFixed(1) + ' C (>80)', 0, 36);
      this.text('WiFi algilama kapali', 0, 46);
      this.text(s.tcool ? 'Soguyor... ' + s.tcool + 's' : 'Devam: <65 C, 30 sn', 0, 56);
      return;
    }
    if (s.phase === 'scan') { this.text('WiFi yayini araniyor', 0, 20); this.text('(baglanmadan)', 0, 32); return; }
    if (s.phase !== 'run') {
      this.text('KALIBRASYON', 0, 0);
      this.text('Ag: ' + String(s.ssid || '').slice(0, 17), 0, 11);
      this.text('ch' + (s.ch | 0) + ' ' + (s.rssi | 0) + 'dBm tx' + Math.round(s.tx || 0), 0, 21);
      this.text('Hareket etme...', 0, 31);
      g.strokeStyle = '#d6f0ff'; g.lineWidth = 1; g.strokeRect(0.5, 40.5, 127, 9);
      g.fillRect(2, 42, Math.round(124 * (s.cal || 0)), 6);
      this.text((s.pps | 0) + ' pkt/sn', 0, 54); if ((s.pps | 0) < 20) this.text('az paket!', 72, 54);
      return;
    }
    this.text(s.human ? 'INSAN: VAR' : 'INSAN: YOK', 0, 0);
    this.text(s.obj ? 'NESNE x' : String(s.pps | 0).padStart(3) + 'pps', 80, 0);
    for (let ring = 1; ring <= 3; ring++) {
      const rr = 52 * ring / 3;
      for (let d = 0; d <= 180; d += (ring === 3 ? 3 : 6)) { const a = d * Math.PI / 180;
        this.px(64 + Math.round(Math.cos(a) * rr), 63 - Math.round(Math.sin(a) * rr)); }
    }
    g.fillRect(12, 63, 105, 1); g.fillRect(62, 61, 5, 3); g.fillRect(63, 60, 3, 1);
    const [sx, sy] = this.binXY(this.sweep, 52); this.line(64, 63, sx, sy);
    const R = 52 * (s.dist >= 0 ? s.dist : 0.5);
    if (s.human) { this.echo[this.sweep] = 255; this.echoR[this.sweep] = Math.round(R); }
    for (let b = 0; b < this.BINS; b++) {
      if (!this.echo[b]) continue;
      const [x, y] = this.binXY(b, this.echoR[b]);
      if (this.echo[b] > 170) g.fillRect(x - 1, y - 1, 3, 3);
      else if (this.echo[b] > 60 || (b & 1)) this.px(x, y);
      this.echo[b] = this.echo[b] > 5 ? this.echo[b] - 5 : 0;
    }
    if (s.human) { const [px, py] = this.binXY(this.sweep, R); this.person(px, py); }
    this.sweep += this.dir; if (this.sweep >= this.BINS - 1 || this.sweep <= 0) this.dir = -this.dir;
  }
}
