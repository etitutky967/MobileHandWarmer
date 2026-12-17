// WifiRadar device link: Web Serial, WebUSB CDC-ACM fallback, and a demo mode.
// Plain browser script. Defines the global class WifiRadarLink.
// Protocol: newline-delimited JSON from the device; plain text lines to the device.
class WifiRadarLink {
  constructor() {
    this.VID = 0x303A;
    this.BAUD = 115200;
    // Bridge mode: page served by the local Python bridge (wifiradar_bridge.py),
    // which owns the COM port. Works in any browser (Firefox too).
    this._bridge = /^https?:$/.test(location.protocol) && /^(127\.0\.0\.1|localhost)$/.test(location.hostname);
    this.supported = this._bridge || !!(navigator.serial || navigator.usb);

    this._listeners = {};
    this._t = null;             // active transport record, null when closed
    this._buf = '';             // partial line buffer
    this._fw = null;            // firmware version from last hello
    this._enc = new TextEncoder();
    this._writeChain = Promise.resolve();
    this._opening = false;
    this._userDisconnected = false;
    this._hotplugBound = false;
    this._helloTimer = null;
    this._retryTimer = null;

    this._demo = false;
    this._demoTimer = null;
    this._dScanUntil = 0;
    this._dCal0 = 0;
    this._dRun = false;
    this._dPresent = false;
    this._dNextToggle = 0;
    this._dPeriodNext = 0;
    this._dPeriodUntil = 0;
    this._dObjUntil = 0;
    this._dDist = 0.5;
    this._dUp0 = 0;
  }

  // ---------- event API ----------

  on(name, cb) {
    (this._listeners[name] = this._listeners[name] || []).push(cb);
    return () => this.off(name, cb);
  }

  off(name, cb) {
    const list = this._listeners[name];
    if (!list) return;
    const i = list.indexOf(cb);
    if (i >= 0) list.splice(i, 1);
  }

  _emit(name, data) {
    const list = this._listeners[name];
    if (!list) return;
    for (const cb of list.slice()) {
      try { cb(data); } catch (e) { console.error('WifiRadarLink listener error', e); }
    }
  }

  _log(msg) { this._emit('log', String(msg)); }

  _status(connected, label) {
    this._emit('status', { connected: !!connected, label: label, demo: false });
  }

  // ---------- public connection API ----------

  // Reopen a previously granted device without a user gesture, and watch for hot-plug.
  async autoConnect() {
    if (this._bridge) return this._bridgeOpen();
    if (!this.supported) {
      this._emit('status', { connected: false, label: 'Desteklenmiyor', demo: false });
      return false;
    }
    this._bindHotplug();
    if (this._demo) return false;
    if (!this._t && !this._opening) {
      try {
        if (navigator.serial) {
          const ports = await navigator.serial.getPorts();
          const port = ports.find(p => p.getInfo().usbVendorId === this.VID);
          if (port) await this._openDevice('serial', port);
        } else {
          const devs = await navigator.usb.getDevices();
          const dev = devs.find(d => d.vendorId === this.VID);
          if (dev) await this._openDevice('usb', dev);
        }
      } catch (e) {
        this._log('Otomatik bağlantı hatası: ' + (e && e.message ? e.message : e));
      }
    }
    if (!this._t && !this._opening) this._status(false, 'Bağlantı yok');
    return !!this._t;
  }

  // Must be called from a user click (requestPort / requestDevice).
  async connect() {
    if (this._bridge) {
      if (this._demo) this._stopDemo();
      this._bridgeOpen();
      this._log('ESP aranıyor…');
      try {
        const r = await fetch('/scan', { method: 'POST' }).then(x => x.json());
        if (r.found) this._log('ESP bulundu: ' + r.found + (r.connected ? '' : ' — bağlanıyor…'));
        else this._log('ESP bulunamadı. Portlar: ' + (r.ports.length ? r.ports.join(' · ') : 'hiç COM port yok — kabloyu kontrol et'));
        return !!r.found;
      } catch (e) {
        this._log('Köprüye ulaşılamadı — WifiRadar-Ac.bat penceresi açık mı?');
        return false;
      }
    }
    if (!this.supported) {
      this._log('Web Serial / WebUSB desteklenmiyor');
      return false;
    }
    this._userDisconnected = false;
    this._bindHotplug();
    this._stopRetry();
    if (this._demo) this._stopDemo();
    try {
      if (navigator.serial) {
        const port = await navigator.serial.requestPort({ filters: [{ usbVendorId: this.VID }] });
        return await this._openDevice('serial', port);
      }
      const dev = await navigator.usb.requestDevice({ filters: [{ vendorId: this.VID }] });
      return await this._openDevice('usb', dev);
    } catch (e) {
      this._log('Seçim iptal edildi veya hata: ' + (e && e.message ? e.message : e));
      return false;
    }
  }

  async disconnect() {
    this._userDisconnected = true;
    this._stopRetry();
    if (this._demo) this._stopDemo();
    await this._teardown('Bağlantı kesildi', false);
    this._status(false, 'Bağlantı yok');
  }

  // Sends one line. Adds the trailing newline. Works on both transports and in demo mode.
  send(text) {
    const line = String(text).replace(/\r?\n$/, '');
    if (this._demo) {
      this._demoCommand(line.trim());
      return true;
    }
    if (this._bridge) {
      fetch('/cmd', { method: 'POST', body: line }).catch(() => {});
      return true;
    }
    const t = this._t;
    if (!t) {
      this._log('Gönderilemedi: bağlantı yok');
      return false;
    }
    this._writeBytes(t, this._enc.encode(line + '\n'));
    return true;
  }

  setDemo(on) {
    on = !!on;
    if (on === this._demo) return;
    if (on) {
      this._stopRetry();
      if (this._t) this._teardown('Demo modu açıldı', false);
      this._demo = true;
      const now = performance.now();
      this._dUp0 = now;
      this._dScanUntil = 0;
      this._dPeriodUntil = 0;
      this._dObjUntil = 0;
      this._dPeriodNext = now + 20000;
      this._dDist = 0.5;
      this._demoStartCal(now);
      this._demoTimer = setInterval(() => this._demoTick(), 100);   // 10 Hz
      this._emit('status', { connected: false, label: 'DEMO', demo: true });
    } else {
      this._stopDemo();
      this.autoConnect();
    }
  }

  // ---------- device opening ----------

  async _openDevice(kind, dev) {
    if (this._opening) return false;
    this._opening = true;
    try {
      if (this._t) await this._teardown('Yeniden bağlanıyor', false);
      if (kind === 'serial') await this._openSerial(dev);
      else await this._openUsb(dev);
      this._stopRetry();
      return true;
    } catch (e) {
      this._log('Bağlantı açılamadı: ' + (e && e.message ? e.message : e));
      if (!this._t) this._status(false, 'Bağlantı yok');
      return false;
    } finally {
      this._opening = false;
    }
  }

  async _openSerial(port) {
    await port.open({ baudRate: this.BAUD, dataBits: 8, stopBits: 1, parity: 'none', bufferSize: 4096 });
    try {
      // Assert DTR/RTS so the CDC device starts sending. Ignored where unsupported.
      await port.setSignals({ dataTerminalReady: true, requestToSend: true });
    } catch (e) { /* optional */ }
    try {
      const decoder = new TextDecoderStream();
      const pipeDone = port.readable.pipeTo(decoder.writable).catch(() => {});
      const t = {
        kind: 'serial',
        dev: port,
        reader: decoder.readable.getReader(),
        writer: port.writable.getWriter(),
        pipeDone: pipeDone,
        helloSeen: false,
      };
      this._begin(t);
    } catch (e) {
      await port.close().catch(() => {});
      throw e;
    }
  }

  // WebUSB CDC-ACM fallback (used when navigator.serial is missing).
  async _openUsb(dev) {
    await dev.open();
    try {
      if (dev.configuration === null) await dev.selectConfiguration(1);

      let data = null;   // CDC data interface (class 0x0A) with bulk in/out endpoints
      let commIf = -1;   // CDC communications interface (class 0x02)
      for (const iface of dev.configuration.interfaces) {
        for (const alt of iface.alternates) {
          if (alt.interfaceClass === 0x0A && !data) {
            const inEp = alt.endpoints.find(e => e.direction === 'in' && e.type === 'bulk');
            const outEp = alt.endpoints.find(e => e.direction === 'out' && e.type === 'bulk');
            if (inEp && outEp) {
              data = {
                num: iface.interfaceNumber,
                alt: alt.alternateSetting,
                inEp: inEp.endpointNumber,
                outEp: outEp.endpointNumber,
              };
            }
          }
          if (alt.interfaceClass === 0x02 && commIf < 0) commIf = iface.interfaceNumber;
        }
      }
      if (!data) throw new Error('CDC veri arayüzü bulunamadı');

      const claimed = [];
      if (commIf >= 0) {
        try {
          await dev.claimInterface(commIf);
          claimed.push(commIf);
        } catch (e) {
          this._log('Kontrol arayüzü alınamadı: ' + e.message);
        }
      }
      await dev.claimInterface(data.num);
      claimed.push(data.num);
      if (data.alt) await dev.selectAlternateInterface(data.num, data.alt);

      if (claimed.indexOf(commIf) >= 0) {
        // SET_LINE_CODING: 115200 baud, 1 stop bit, no parity, 8 data bits.
        const coding = new ArrayBuffer(7);
        const dv = new DataView(coding);
        dv.setUint32(0, this.BAUD, true);
        dv.setUint8(4, 0);
        dv.setUint8(5, 0);
        dv.setUint8(6, 8);
        try {
          await dev.controlTransferOut(
            { requestType: 'class', recipient: 'interface', request: 0x20, value: 0, index: commIf },
            coding);
          // SET_CONTROL_LINE_STATE: DTR=1, RTS=0.
          await dev.controlTransferOut(
            { requestType: 'class', recipient: 'interface', request: 0x22, value: 0x01, index: commIf });
        } catch (e) {
          this._log('CDC kontrol transferi hatası: ' + e.message);
        }
      }

      this._begin({ kind: 'usb', dev: dev, data: data, claimed: claimed, helloSeen: false });
    } catch (e) {
      await dev.close().catch(() => {});
      throw e;
    }
  }

  // Common start for both transports: publish, start reading, send hello.
  _begin(t) {
    this._t = t;
    this._buf = '';
    this._fw = null;
    this._status(true, 'Bağlanıyor…');
    if (t.kind === 'serial') this._readSerial(t);
    else this._readUsb(t);

    this._writeBytes(t, this._enc.encode('hello\n'));
    clearTimeout(this._helloTimer);
    // Retry hello once if the device has not answered yet.
    this._helloTimer = setTimeout(() => {
      if (this._t === t && !t.helloSeen) this._writeBytes(t, this._enc.encode('hello\n'));
    }, 2000);
  }

  // ---------- reading ----------

  async _readSerial(t) {
    try {
      for (;;) {
        const { value, done } = await t.reader.read();
        if (done) break;
        if (value) this._feed(t, value);
      }
    } catch (e) {
      // Port lost or closed. Handled below.
    }
    this._onLost(t);
  }

  async _readUsb(t) {
    const decoder = new TextDecoder();
    try {
      while (t === this._t) {
        const res = await t.dev.transferIn(t.data.inEp, 64);
        if (res.status === 'stall') {
          await t.dev.clearHalt('in', t.data.inEp);
          continue;
        }
        if (res.status === 'ok' && res.data && res.data.byteLength > 0) {
          this._feed(t, decoder.decode(res.data, { stream: true }));
        }
      }
    } catch (e) {
      // Device lost or transfer aborted. Handled below.
    }
    this._onLost(t);
  }

  // Line buffering: split on '\n', keep the partial tail.
  _feed(t, text) {
    if (t !== this._t) return;
    this._buf += text;
    if (this._buf.length > 65536) {
      this._buf = '';
      this._log('Satır tamponu taştı, sıfırlandı');
      return;
    }
    let nl;
    while ((nl = this._buf.indexOf('\n')) >= 0) {
      const line = this._buf.slice(0, nl).trim();
      this._buf = this._buf.slice(nl + 1);
      if (line) this._handleLine(t, line);
    }
  }

  _handleLine(t, line) {
    let msg;
    try {
      msg = JSON.parse(line);
    } catch (e) {
      // Not JSON (for example debug output). Ignore, but keep a short log entry.
      this._log('ham satır: ' + line.slice(0, 120));
      return;
    }
    if (!msg || typeof msg !== 'object') return;
    switch (msg.type) {
      case 'hello':
        t.helloSeen = true;
        this._fw = msg.fw || '?';
        this._emit('hello', msg);
        this._status(true, 'Bağlı · WifiRadar fw ' + this._fw);
        break;
      case 'state':
        this._emit('state', msg);
        break;
      case 'event':
        this._emit('event', msg);
        break;
      default:
        // Unknown type: ignored per protocol.
        break;
    }
  }

  // ---------- writing ----------

  // Writes are serialized through one promise chain so lines never interleave.
  _writeBytes(t, bytes) {
    this._writeChain = this._writeChain.then(async () => {
      if (t.kind === 'serial') await t.writer.write(bytes);
      else await t.dev.transferOut(t.data.outEp, bytes);
    }).catch((e) => this._log('Yazma hatası: ' + (e && e.message ? e.message : e)));
  }

  // ---------- teardown and retry ----------

  _onLost(t) {
    if (t !== this._t) return;   // already torn down on purpose
    this._teardown('Bağlantı koptu', true);
  }

  async _teardown(reason, retry) {
    const t = this._t;
    if (!t) return;
    // Clear state first so stale callbacks from this transport are ignored.
    this._t = null;
    clearTimeout(this._helloTimer);
    this._buf = '';
    this._fw = null;
    this._writeChain = Promise.resolve();
    this._status(false, 'Bağlantı yok');
    this._log(reason);
    try {
      if (t.kind === 'serial') {
        try { await t.reader.cancel(); } catch (e) { /* ignore */ }
        try { await t.pipeDone; } catch (e) { /* ignore */ }
        try { t.writer.releaseLock(); } catch (e) { /* ignore */ }
        await t.dev.close();
      } else {
        for (const n of t.claimed) {
          try { await t.dev.releaseInterface(n); } catch (e) { /* ignore */ }
        }
        await t.dev.close();
      }
    } catch (e) {
      this._log('Kapatma hatası: ' + (e && e.message ? e.message : e));
    }
    if (retry && !this._userDisconnected && !this._demo) this._startRetry();
  }

  // After an unexpected loss, poll for the device again every 2 s until it returns.
  _startRetry() {
    if (this._retryTimer) return;
    this._retryTimer = setInterval(() => {
      if (this._userDisconnected || this._demo || this._t) {
        this._stopRetry();
        return;
      }
      this.autoConnect();
    }, 2000);
  }

  _stopRetry() {
    if (this._retryTimer) clearInterval(this._retryTimer);
    this._retryTimer = null;
  }

  // ---------- hot-plug ----------

  _bindHotplug() {
    if (this._hotplugBound) return;
    this._hotplugBound = true;
    if (navigator.serial) {
      navigator.serial.addEventListener('connect', (e) => this._onPlugged('serial', e.target));
      navigator.serial.addEventListener('disconnect', (e) => this._onUnplugged('serial', e.target));
    } else if (navigator.usb) {
      navigator.usb.addEventListener('connect', (e) => this._onPlugged('usb', e.device));
      navigator.usb.addEventListener('disconnect', (e) => this._onUnplugged('usb', e.device));
    }
  }

  _onPlugged(kind, dev) {
    if (!dev || this._demo || this._t || this._opening || this._userDisconnected) return;
    const vid = kind === 'serial' ? dev.getInfo().usbVendorId : dev.vendorId;
    if (vid !== this.VID) return;
    this._openDevice(kind, dev);
  }

  _onUnplugged(kind, dev) {
    if (!this._t || this._t.kind !== kind || this._t.dev !== dev) return;
    this._teardown('Cihaz çıkarıldı', true);
  }

  // ---------- demo mode ----------

  _stopDemo() {
    if (this._demoTimer) clearInterval(this._demoTimer);
    this._demoTimer = null;
    this._demo = false;
    this._status(false, 'Bağlantı yok');
  }

  // Restart calibration from time t0 (ms, performance.now clock).
  _demoStartCal(t0) {
    if (this._dPresent) {
      this._dPresent = false;
      this._emit('event', { type: 'event', ev: 'human_out' });
    }
    this._dCal0 = t0;
    this._dRun = false;
  }

  _demoCommand(cmd) {
    const now = performance.now();
    if (cmd === 'recal') {
      this._dPeriodUntil = 0;
      this._dObjUntil = 0;
      this._demoStartCal(now);
    } else if (cmd === 'rescan') {
      this._dPeriodUntil = 0;
      this._dObjUntil = 0;
      this._dScanUntil = now + 1500;
      this._demoStartCal(now + 1500);
    } else if (cmd === 'hello') {
      this._emit('hello', { type: 'hello', dev: 'WifiRadar', fw: '1.1', chip: 'esp32s3' });
    }
    this._log('DEMO > ' + cmd);
  }

  // One synthetic state frame, called at 10 Hz.
  _demoTick() {
    const now = performance.now();

    // Phase and calibration progress: scan, then select/baseline ramp over 6 s, then run.
    let phase, cal;
    if (now < this._dScanUntil) {
      phase = 'scan';
      cal = 0;
    } else {
      const tc = (now - this._dCal0) / 1000;
      if (tc < 6) {
        phase = tc < 1 ? 'select' : 'baseline';
        cal = Math.max(0, tc / 6);
      } else {
        phase = 'run';
        cal = 1;
      }
    }

    const running = phase === 'run';
    if (running && !this._dRun) {
      this._dRun = true;
      this._dNextToggle = now + 3000;
      this._emit('event', { type: 'event', ev: 'calibrated' });
    }

    const thr = running ? 3.4e-5 : 0;
    let mv = 1.2e-5 * (0.8 + 0.4 * Math.random());   // idle noise floor while calibrating
    let ratio = 0;
    let human = 0;
    let dist = -1;
    let periodic = false;
    let obj = false;

    if (running) {
      // A fan-like periodic segment every ~30-40 s. The firmware filters it out.
      if (now >= this._dPeriodNext && now >= this._dPeriodUntil) {
        this._dPeriodUntil = now + 6000;
        this._dObjUntil = now + 7500;   // obj stays set 1.5 s after the segment
        this._dPeriodNext = now + 30000 + Math.random() * 10000;
        this._dNextToggle = this._dPeriodUntil + 3000;
        if (this._dPresent) {
          this._dPresent = false;
          this._emit('event', { type: 'event', ev: 'human_out' });
        }
        this._emit('event', { type: 'event', ev: 'object' });
      }
      periodic = now < this._dPeriodUntil;
      obj = now < this._dObjUntil;

      // A person walks in or out roughly every 10 s (about 4-6 s per state).
      if (!periodic && now >= this._dNextToggle) {
        this._dPresent = !this._dPresent;
        this._dNextToggle = now + 4000 + Math.random() * 2000;
        if (this._dPresent) this._dDist = 0.2 + Math.random() * 0.6;
        this._emit('event', { type: 'event', ev: this._dPresent ? 'human_in' : 'human_out' });
      }

      if (this._dPresent) {
        human = 1;
        this._dDist = Math.min(0.95, Math.max(0.05, this._dDist + (Math.random() - 0.5) * 0.03));
        dist = this._dDist;
        ratio = 1.4 + 0.5 * Math.sin(now / 700) + (Math.random() - 0.5) * 0.4;
      } else if (periodic) {
        ratio = 1.15 + 0.25 * Math.sin(now / 1600 * 2 * Math.PI) + (Math.random() - 0.5) * 0.05;
      } else {
        ratio = 0.3 + (Math.random() - 0.5) * 0.12;
      }
      ratio = Math.max(0, ratio);
      mv = ratio * thr;
    }

    this._emit('state', {
      type: 'state',
      phase: phase,
      cal: Number(cal.toFixed(3)),
      pps: 46 + Math.round((Math.random() - 0.5) * 6),
      mv: Number(mv.toPrecision(3)),
      thr: thr,
      ratio: Number(ratio.toFixed(3)),
      human: human,
      periodic: periodic ? 1 : 0,
      obj: obj ? 1 : 0,
      dist: dist < 0 ? -1 : Number(dist.toFixed(2)),
      ssid: 'DEMO-AP',
      ch: 6,
      rssi: -54 + Math.round(Math.sin(now / 5000) * 3 + (Math.random() - 0.5) * 2),
      up: Math.floor((now - this._dUp0) / 1000),
    });
  }
  // ---------- local bridge transport (Server-Sent Events + POST) ----------
  _bridgeOpen() {
    if (this._es) return Promise.resolve(!!this._bt);
    const t = { kind: 'bridge', helloSeen: false };
    this._bt = null;
    const es = new EventSource('/events');
    this._es = es;
    es.addEventListener('line', (e) => {
      if (this._demo) return;
      this._t = this._bt = t;
      this._handleLine(t, e.data);
    });
    es.addEventListener('port', (e) => {
      let p = {};
      try { p = JSON.parse(e.data); } catch (_) {}
      if (this._demo) return;
      if (p.connected) {
        this._t = this._bt = t;
        t.helloSeen = false;
        this._status(true, 'Bağlı · ' + (p.port || 'USB'));
        fetch('/cmd', { method: 'POST', body: 'hello' }).catch(() => {});
      } else {
        this._t = this._bt = null;
        this._status(false, 'ESP bekleniyor (USB)');
      }
    });
    es.onerror = () => { if (!this._demo) this._status(false, 'Köprü kapalı — WifiRadar-Ac.bat çalışıyor mu?'); };
    return Promise.resolve(true);
  }

}
