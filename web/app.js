(function () {
  'use strict';

  var HIST_MAX = 600;           // 60 s at 10 Hz
  var LIVE_TIMEOUT_MS = 3000;   // no state for this long = stale
  var MAX_EVENTS = 8;
  var TEXT_MUTED = '#8A93A3';
  var LIME = '#B8F35A';
  var INFO = '#5AC8FA';
  var WARN = '#FFB547';

  function $(id) { return document.getElementById(id); }

  var link = new WifiRadarLink();
  var radar = new RadarView($('radar'));
  var oled = new OledMirror($('oled'));
  var motionCanvas = $('motion');

  var conn = { connected: false, label: 'Bağlantı yok', demo: false };
  var last = null;              // latest state object
  var lastStateAt = 0;
  var hist = [];                // {r: ratio, h: human 0/1}
  var events = [];              // {t: ms, ev: string}
  var uptimeSec = 0;

  var PHASE_TEXT = {
    scan: 'WiFi kaynağı aranıyor',
    select: 'Kaynak seçiliyor',
    baseline: 'Temel ölçüm alınıyor',
    run: 'Hazır',
    thermal: 'Termal koruma — soğuyor',
    idle: 'Animasyon modu (algılama kapalı)'
  };

  var EVENT_LABEL = {
    human_in: ['İnsan girdi', 'ev-in'],
    human_out: ['İnsan çıktı', 'ev-out'],
    calibrated: ['Kalibrasyon bitti', 'ev-cal'],
    no_packets: ['30 sn paket yok — olmadı', 'ev-out'],
    idle: ['FF YAMS animasyon modu', 'ev-cal'],
    calibration_loaded: ['Kayıtlı kalibrasyon yüklendi', 'ev-cal'],
    thermal_stage2: ['Termal kademe 2: USB kesildi', 'ev-out'],
    thermal_poweroff: ['Termal kademe 3: çip kapatıldı', 'ev-out'],
    thermal_last_poweroff: ['Önceki açılışta termal kapatma olmuş', 'ev-out'],
    thermal_shutdown: ['Termal koruma: algılama kapatıldı', 'ev-out'],
    thermal_resume: ['Soğudu: algılama devam ediyor', 'ev-cal'],
    object: ['Nesne filtrelendi', 'ev-obj']
  };

  function pad2(n) { return (n < 10 ? '0' : '') + n; }

  function fmtTime(ms) {
    var d = new Date(ms);
    return pad2(d.getHours()) + ':' + pad2(d.getMinutes()) + ':' + pad2(d.getSeconds());
  }

  function fmtUptime(sec) {
    sec = Math.floor(sec);
    var d = Math.floor(sec / 86400);
    var h = Math.floor((sec % 86400) / 3600);
    var m = Math.floor((sec % 3600) / 60);
    var s = sec % 60;
    if (d) return d + ' g ' + h + ' sa';
    if (h) return h + ' sa ' + m + ' dk';
    if (m) return m + ' dk ' + s + ' sn';
    return s + ' sn';
  }

  function isLive() {
    return (conn.connected || conn.demo) && !!last && (Date.now() - lastStateAt) < LIVE_TIMEOUT_MS;
  }

  /* ---------- Render: header, device ---------- */

  function renderStatus() {
    var pillText = conn.demo ? 'Demo' : (conn.connected ? 'Bağlı' : 'Bağlantı yok');
    var pillDotClass = conn.demo ? 'demo' : (conn.connected ? 'ok' : '');
    $('pillText').textContent = pillText;
    $('pillDot').className = 'dot ' + pillDotClass;
    $('pill').style.color = conn.connected || conn.demo ? '#F2F4F7' : TEXT_MUTED;

    $('devDot').className = 'dot ' + pillDotClass;
    $('devText').textContent = conn.label || (conn.connected ? 'Bağlı' : 'Bağlantı yok');
    $('demoTag').hidden = !conn.demo;

    $('btnConnect').disabled = !!conn.connected;
    $('btnRescan').disabled = !link.supported || !conn.connected;
    $('btnRecal').disabled = !conn.connected;
    $('btnDemo').setAttribute('aria-pressed', conn.demo ? 'true' : 'false');
  }

  function fmtUptimeLine() {
    $('uptime').textContent = (last && (conn.connected || conn.demo)) ? fmtUptime(uptimeSec) : '—';
  }

  /* ---------- Render: presence, distance ---------- */

  function renderPresence() {
    var live = isLive();
    var human = live && last.human === 1;
    var tile = $('tPresence');
    var val = $('presenceVal');

    tile.classList.toggle('is-human', human);
    val.classList.toggle('is-on', human);

    if (!live) {
      val.textContent = '—';
      $('presenceSub').textContent = conn.connected || conn.demo ? 'Veri bekleniyor' : 'Bağlantı bekleniyor';
      return;
    }
    val.textContent = human ? 'VAR' : 'YOK';
    var sub;
    if (last.periodic === 1) sub = 'Periyodik hareket filtrelendi (fan/makine)';
    else if (last.obj === 1) sub = 'Nesne filtrelendi';
    else if (human) sub = 'Düzensiz hareket son 4 sn';
    else sub = 'Hareket algılanmadı';
    $('presenceSub').textContent = sub;
  }

  function renderDist() {
    var live = isLive();
    var human = live && last.human === 1;
    var valEl = $('distVal');
    var bar = $('distBar');

    if (!human || last.dist < 0) {
      valEl.textContent = '—';
      bar.style.width = '0%';
      return;
    }
    var d = Math.max(0, Math.min(1, last.dist));
    valEl.textContent = d < 0.35 ? 'YAKIN' : (d < 0.7 ? 'ORTA' : 'UZAK');
    bar.style.width = (d * 100).toFixed(1) + '%';
    bar.style.background = d < 0.35 ? LIME : (d < 0.7 ? INFO : WARN);
  }

  /* ---------- Render: signal source ---------- */

  function renderSignal() {
    var live = isLive();
    var ppsEl = $('pps');
    var weak = live && last.pps < 30;

    $('ssid').textContent = live && last.ssid ? last.ssid : '—';
    $('ch').textContent = live && last.ch ? String(last.ch) : '—';
    $('rssi').textContent = live ? last.rssi + ' dBm' : '—';
    ppsEl.textContent = live ? last.pps + '/sn' : '—';
    $('txp').textContent = live && last.tx ? last.tx.toFixed(1) + ' dBm' : '—';
    ppsEl.classList.toggle('warn', weak);
    $('ppsTag').hidden = !weak;
  }

  /* ---------- Render: calibration ---------- */

  function renderCal() {
    var live = isLive();
    var cal = live ? Math.max(0, Math.min(1, last.cal)) : 0;
    var pct = Math.round(cal * 100);
    var ring = $('ringFg');

    ring.setAttribute('stroke-dasharray', pct + ' 100');
    ring.classList.toggle('done', live && last.phase === 'run');
    $('calVal').textContent = pct + '%';

    if (!live) $('calState').textContent = 'Bağlantı bekleniyor';
    else $('calState').textContent = (last.phase === 'run' && last.saved ? 'Hazır · kayıtlı kalibrasyon' : PHASE_TEXT[last.phase] || 'Bilinmeyen durum');
  }

  /* ---------- Render: motion chart ---------- */

  function sizeCanvas(canvas) {
    var dpr = window.devicePixelRatio || 1;
    var w = canvas.clientWidth;
    var h = canvas.clientHeight;
    if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
      canvas.width = Math.round(w * dpr);
      canvas.height = Math.round(h * dpr);
    }
    var ctx = canvas.getContext('2d');
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    return { ctx: ctx, w: w, h: h };
  }

  function drawMotion() {
    var s = sizeCanvas(motionCanvas);
    var ctx = s.ctx, w = s.w, h = s.h;
    var padY = 10;
    var plotH = h - padY * 2;
    ctx.clearRect(0, 0, w, h);

    var maxR = 2;
    for (var i = 0; i < hist.length; i++) if (hist[i].r > maxR) maxR = hist[i].r;

    function xAt(i) { return (i / (HIST_MAX - 1)) * w; }
    function yAt(r) {
      var v = Math.max(0, Math.min(maxR, r));
      return padY + plotH - (v / maxR) * plotH;
    }

    // Dashed threshold at ratio 1.0
    var yT = yAt(1);
    ctx.save();
    ctx.setLineDash([4, 4]);
    ctx.strokeStyle = 'rgba(138,147,163,0.6)';
    ctx.lineWidth = 1;
    ctx.beginPath();
    ctx.moveTo(0, yT);
    ctx.lineTo(w, yT);
    ctx.stroke();
    ctx.restore();
    ctx.fillStyle = TEXT_MUTED;
    ctx.font = '11px system-ui, sans-serif';
    ctx.textAlign = 'right';
    ctx.textBaseline = 'bottom';
    ctx.fillText('eşik 1.0', w, yT - 3);

    if (hist.length < 2) return;

    // Lime fill under the line, only over runs of human=1 samples
    var runStart = -1;
    for (var k = 0; k <= hist.length; k++) {
      var inRun = k < hist.length && hist[k].h === 1;
      if (inRun && runStart < 0) runStart = k;
      if (!inRun && runStart >= 0) {
        var end = k - 1;
        ctx.beginPath();
        ctx.moveTo(xAt(runStart), padY + plotH);
        for (var j = runStart; j <= end; j++) ctx.lineTo(xAt(j), yAt(hist[j].r));
        ctx.lineTo(xAt(end), padY + plotH);
        ctx.closePath();
        ctx.fillStyle = 'rgba(184,243,90,0.18)';
        ctx.fill();
        runStart = -1;
      }
    }

    // Line
    var human = last && last.human === 1;
    ctx.beginPath();
    for (var n = 0; n < hist.length; n++) {
      var x = xAt(n), y = yAt(hist[n].r);
      if (n === 0) ctx.moveTo(x, y); else ctx.lineTo(x, y);
    }
    ctx.lineWidth = 2;
    ctx.lineJoin = 'round';
    ctx.strokeStyle = human ? LIME : INFO;
    ctx.stroke();
  }

  /* ---------- Render: all ---------- */

  function renderAll() {
    renderStatus();
    fmtUptimeLine();
    renderPresence();
    renderDist();
    renderSignal();
    renderCal();
    renderEvents();
    drawMotion();
  }

  function renderEvents() {
    var list = $('events');
    list.textContent = '';
    if (!events.length) {
      var empty = document.createElement('li');
      empty.className = 'empty';
      empty.textContent = 'Henüz olay yok';
      list.appendChild(empty);
      return;
    }
    for (var i = 0; i < events.length; i++) {
      var e = events[i];
      var meta = EVENT_LABEL[e.ev] || ['Olay', ''];
      var li = document.createElement('li');
      var t = document.createElement('time');
      t.textContent = fmtTime(e.t);
      var label = document.createElement('span');
      label.className = meta[1];
      label.textContent = meta[0];
      li.appendChild(t);
      li.appendChild(label);
      list.appendChild(li);
    }
  }

  function showLog(msg) {
    $('logLine').textContent = String(msg || '').slice(0, 160);
  }

  function pushEvent(ev) {
    events.unshift({ t: Date.now(), ev: ev });
    if (events.length > MAX_EVENTS) events.length = MAX_EVENTS;
    renderEvents();
  }

  /* ---------- Link wiring ---------- */

  link.on('state', function (s) {
    last = s;
    lastStateAt = Date.now();
    uptimeSec = Number(s.up) || 0;
    hist.push({ r: Number(s.ratio) || 0, h: s.human === 1 ? 1 : 0 });
    if (hist.length > HIST_MAX) hist.splice(0, hist.length - HIST_MAX);
    renderAll();
    radar.update(s);
    oled.update(s);
    renderThermal(s);
  });

  link.on('status', function (st) {
    conn = {
      connected: !!st.connected,
      label: st.label || '',
      demo: !!st.demo
    };
    if (!conn.connected && !conn.demo) last = null;
    renderAll();
  });

  link.on('event', function (e) {
    if (e && EVENT_LABEL[e.ev]) pushEvent(e.ev);
  });

  link.on('hello', function (h) {
    oled.splash();
    if (h && h.fw) showLog('Cihaz hazır · fw ' + h.fw);
  });

  link.on('log', function (msg) { showLog(msg); });

  /* ---------- Controls ---------- */

  $('btnConnect').addEventListener('click', function () {
    if (!link.supported) {
      showLog('Bu pencere USB\'ye erişemiyor. Sayfayı WifiRadar-Ac.bat ile aç (Firefox dahil her tarayıcıda çalışır).');
      $('banner').hidden = false;
      return;
    }
    Promise.resolve()
      .then(function () { return link.connect(); })
      .catch(function (err) { showLog(err && err.message ? err.message : 'Bağlantı kurulamadı'); });
  });

  $('btnRecal').addEventListener('click', function () {
    if (conn.connected) link.send('recal');
  });

  $('btnRescan').addEventListener('click', function () {
    if (!conn.connected) return;
    if (!window.confirm('Kaynak değiştirilsin mi? Cihaz yeniden başlayacak.')) return;
    link.send('rescan');
  });

  function renderThermal(s) {
    var t = Number(s.temp);
    var ct = $('chipTemp');
    if (t > 0) { ct.textContent = t.toFixed(1) + ' °C'; ct.className = 'num' + (t >= 80 ? ' vhot' : t >= 70 ? ' hot' : ''); }
    var on = s.thermal === 1 || s.phase === 'thermal';
    $('thermal').hidden = !on;
    if (on) {
      $('thermalText').textContent = (s.treason === 2 ? 'Sıcaklık sensörü okunamadı (güvenli mod). ' : 'Çip ' + (t > 0 ? t.toFixed(1) : '?') + ' °C. ')
        + (s.tstage >= 2 ? 'Kademe 2: WiFi ve USB kesildi. ' : 'Kademe 1: WiFi kapatıldı. ') + (s.tcool ? 'Soğuyor: ' + s.tcool + '/30 sn (65 °C altı).' : '65 °C altına inip 30 sn kalınca devam edecek.');
    }
  }

  $('btnTtest').addEventListener('click', function () {
    if (!conn.connected) { showLog('Termal testi için ESP bağlı olmalı.'); return; }
    link.send('ttest');
    showLog('Termal testi: 20 sn sahte yüksek sıcaklık gönderildi. Koruma devreye girip sonra kendiliğinden çıkmalı (~1 dk).');
  });

  $('btnDemo').addEventListener('click', function () {
    link.setDemo(!conn.demo);
  });

  window.addEventListener('resize', drawMotion);

  /* ---------- Startup ---------- */

  if (!link.supported) {
    $('banner').hidden = false;
  }

  renderAll();

  // Keep staleness, uptime and "live" checks fresh even without new samples.
  setInterval(renderAll, 1000);

  Promise.resolve()
    .then(function () { return link.autoConnect(); })
    .catch(function (err) { showLog(err && err.message ? err.message : 'Otomatik bağlantı hatası'); });
})();
