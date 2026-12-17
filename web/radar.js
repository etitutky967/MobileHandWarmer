/*
 * WifiRadar - radar view. Plain browser JS, defines global class RadarView.
 *   var view = new RadarView(canvasEl);
 *   view.update(state);   // Protocol `state` object, or null when disconnected
 *   view.destroy();       // optional cleanup
 * Animates itself with requestAnimationFrame. Square: uses min(width, height).
 */
(function () {
  'use strict';

  var TWO_PI = Math.PI * 2;
  var HALF_PI = Math.PI / 2;
  var SWEEP_MS = 400;           // one revolution (2.5 rev/s, matches the fast OLED sweep)
  var BINS = 120;               // echo angle bins (3 degrees each)
  var BIN_STEP = TWO_PI / BINS;
  var ECHO_MS = 3000;           // echo fade time
  var STALE_MS = 2000;          // no state for this long = disconnected look
  var TRAIL = 1.0;              // trailing wedge length in rad (~57 deg)
  var WEDGE_SLICES = 40;        // fallback when createConicGradient is missing
  var LIME = '#B8F35A';
  var LIME_RGB = '184,243,90';
  var WEDGE_EDGE = 'rgba(' + LIME_RGB + ',0)';
  var WEDGE_PEAK = 'rgba(' + LIME_RGB + ',0.38)';
  var MUTED = '#8A93A3';
  var TEXT = '#F2F4F7';
  var DANGER = '#FF5C5C';
  var FONT = 'Inter, system-ui, -apple-system, "Segoe UI", Roboto, sans-serif';
  var RINGS = [[0.3, 'yakın'], [0.6, 'orta'], [0.9, 'uzak']];

  var FALLBACK_FILLS = [];
  for (var fi = 0; fi < WEDGE_SLICES; fi++) {
    FALLBACK_FILLS.push('rgba(' + LIME_RGB + ',' + (0.38 * (fi + 1) / WEDGE_SLICES).toFixed(3) + ')');
  }

  function clamp(v, lo, hi) { return v < lo ? lo : (v > hi ? hi : v); }

  function roundRect(ctx, x, y, w, h, r) {
    ctx.beginPath();
    ctx.moveTo(x + r, y);
    ctx.arcTo(x + w, y, x + w, y + h, r);
    ctx.arcTo(x + w, y + h, x, y + h, r);
    ctx.arcTo(x, y + h, x, y, r);
    ctx.arcTo(x, y, x + w, y, r);
    ctx.closePath();
  }

  // Trailing wedge behind the sweep line (sweep at angle phi, canvas convention).
  function drawWedge(ctx, c, R, phi) {
    if (typeof ctx.createConicGradient === 'function') {
      var g = ctx.createConicGradient(phi - TRAIL, c, c);
      var o = TRAIL / TWO_PI;
      g.addColorStop(0, WEDGE_EDGE);
      g.addColorStop(o, WEDGE_PEAK);
      g.addColorStop(o + 0.0005, WEDGE_EDGE);
      g.addColorStop(1, WEDGE_EDGE);
      ctx.fillStyle = g;
      ctx.beginPath();
      ctx.moveTo(c, c);
      ctx.arc(c, c, R, 0, TWO_PI);
      ctx.closePath();
      ctx.fill();
      return;
    }
    var span = TRAIL / WEDGE_SLICES;
    var start = phi - TRAIL;
    for (var i = 0; i < WEDGE_SLICES; i++) {
      var a0 = start + i * span;
      ctx.fillStyle = FALLBACK_FILLS[i];
      ctx.beginPath();
      ctx.moveTo(c, c);
      ctx.arc(c, c, R, a0, a0 + span * 1.02);
      ctx.closePath();
      ctx.fill();
    }
  }

  class RadarView {
    constructor(canvas) {
      this.canvas = canvas;
      this.ctx = canvas.getContext('2d');
      this.state = null;
      this.lastUpdate = 0;
      this.targetDist = 0.5;     // latest reported distance (0..1)
      this.dispDist = 0.5;       // smoothed distance used for drawing
      this.cal = 0;
      this.binTime = new Float64Array(BINS).fill(-1e9);
      this.binDist = new Float32Array(BINS);
      this.lastPos = -1;         // sweep position in bins at last frame
      this.S = 0;                // size in CSS px
      this.k = 1;                // backing pixels per CSS px
      this.dpr = 0;
      this.lastFrame = 0;
      this.alive = true;
      this.onFrame = this.onFrame.bind(this);
      this.onResize = this.onResize.bind(this);
      this.resize();
      this.ro = null;
      if (typeof ResizeObserver !== 'undefined') {
        this.ro = new ResizeObserver(this.onResize);
        this.ro.observe(canvas);
      }
      window.addEventListener('resize', this.onResize);
      this.raf = requestAnimationFrame(this.onFrame);
    }

    update(state) {
      if (!state || typeof state !== 'object') {
        this.state = null;
        return;
      }
      this.state = state;
      this.lastUpdate = performance.now();
      if (typeof state.dist === 'number' && state.dist >= 0) {
        this.targetDist = clamp(state.dist, 0, 1);
      }
    }

    destroy() {
      this.alive = false;
      cancelAnimationFrame(this.raf);
      if (this.ro) this.ro.disconnect();
      window.removeEventListener('resize', this.onResize);
    }

    onResize() { this.resize(); }

    // Square backing store: min(width, height) in CSS px, times devicePixelRatio.
    resize() {
      var c = this.canvas;
      var rect = c.getBoundingClientRect();
      var w = c.clientWidth || rect.width;
      var h = c.clientHeight || rect.height;
      var S = Math.floor(Math.min(w, h));
      if (!S) return;
      var dpr = window.devicePixelRatio || 1;
      var px = Math.max(1, Math.round(S * dpr));
      this.S = S;
      this.dpr = dpr;
      this.k = px / S;
      if (c.width !== px) c.width = px;
      if (c.height !== px) c.height = px;
    }

    onFrame(now) {
      if (!this.alive) return;
      this.raf = requestAnimationFrame(this.onFrame);
      if ((window.devicePixelRatio || 1) !== this.dpr) this.resize();
      if (!this.S) return;
      var dt = this.lastFrame ? clamp(now - this.lastFrame, 0, 100) : 16;
      this.lastFrame = now;
      this.draw(now, dt);
    }

    draw(now, dt) {
      var ctx = this.ctx;
      var S = this.S, k = this.k;
      var c = S / 2;
      var R = c - Math.max(6, S * 0.03);
      var u = S / 300;                       // design unit (300 px reference)
      var st = this.state;
      var stale = !st || (now - this.lastUpdate) > STALE_MS;
      var live = !stale && st.phase === 'run';
      var calibrating = !stale && !live;
      var echo = live && !!st.human;

      // Smooth the distance so echoes glide instead of jumping.
      if (!stale && typeof st.dist === 'number' && st.dist >= 0) {
        this.targetDist = clamp(st.dist, 0, 1);
      }
      this.dispDist += (this.targetDist - this.dispDist) * (1 - Math.exp(-dt / 250));
      if (!stale) this.cal = clamp(Number(st.cal) || 0, 0, 1);
      this.thermal = !stale && (st.phase === 'thermal' || st.thermal === 1);

      // Sweep: 1 revolution per SWEEP_MS, starts at top, runs clockwise.
      var frac = (now % SWEEP_MS) / SWEEP_MS;
      var phi = -HALF_PI + frac * TWO_PI;
      var pos = frac * BINS;

      // Mark every echo bin the sweep crossed since the last frame.
      var prev = this.lastPos < 0 ? pos : this.lastPos;
      var from = Math.floor(prev);
      var to = Math.floor(pos < prev ? pos + BINS : pos);
      if (to - from >= BINS) from = to - BINS + 1;
      this.lastPos = pos;
      if (echo) {
        for (var m = from; m <= to; m++) {
          var bi = ((m % BINS) + BINS) % BINS;
          if (Math.min(bi, BINS - bi) > 5) continue;   // only around the fixed marker (top)
          this.binTime[bi] = now;
          this.binDist[bi] = this.dispDist;
        }
      }

      ctx.setTransform(k, 0, 0, k, 0, 0);
      ctx.clearRect(0, 0, S, S);
      ctx.globalAlpha = 1;

      // Crosshair.
      ctx.lineWidth = 1;
      ctx.strokeStyle = 'rgba(138,147,163,0.16)';
      ctx.beginPath();
      ctx.moveTo(c - R, c); ctx.lineTo(c + R, c);
      ctx.moveTo(c, c - R); ctx.lineTo(c, c + R);
      ctx.stroke();

      // Outer edge and three dotted range rings with tiny labels.
      ctx.strokeStyle = 'rgba(138,147,163,0.22)';
      ctx.beginPath();
      ctx.arc(c, c, R, 0, TWO_PI);
      ctx.stroke();
      ctx.setLineDash([2, 4]);
      ctx.strokeStyle = 'rgba(138,147,163,0.45)';
      ctx.font = Math.max(9, Math.round(S * 0.03)) + 'px ' + FONT;
      ctx.fillStyle = MUTED;
      ctx.textAlign = 'left';
      ctx.textBaseline = 'bottom';
      for (var r = 0; r < RINGS.length; r++) {
        var rr = RINGS[r][0] * R;
        ctx.beginPath();
        ctx.arc(c, c, rr, 0, TWO_PI);
        ctx.stroke();
        ctx.fillText(RINGS[r][1], c + 3, c - rr - 1);
      }
      ctx.setLineDash([]);

      // Calibration: subtle pulsing ring.
      if (calibrating) {
        var pulse = 0.5 + 0.5 * Math.sin(now / 350);
        ctx.globalAlpha = 0.15 + 0.25 * pulse;
        ctx.strokeStyle = LIME;
        ctx.lineWidth = 1.5;
        ctx.beginPath();
        ctx.arc(c, c, R * (0.6 + 0.04 * pulse), 0, TWO_PI);
        ctx.stroke();
        ctx.globalAlpha = 1;
      }

      var sweepAlpha = calibrating ? 0.5 : 1;

      // Trailing wedge and sweep line.
      if (!stale) {
        ctx.globalAlpha = sweepAlpha;
        drawWedge(ctx, c, R, phi);
        ctx.strokeStyle = LIME;
        ctx.lineWidth = 1.5;
        ctx.beginPath();
        ctx.moveTo(c, c);
        ctx.lineTo(c + R * Math.cos(phi), c + R * Math.sin(phi));
        ctx.stroke();
        ctx.globalAlpha = 1;
      }

      // Echo arcs: each bin fades linearly over ECHO_MS.
      if (!stale) {
        ctx.strokeStyle = LIME;
        ctx.lineWidth = Math.max(2, 4 * u);
        ctx.lineCap = 'butt';
        for (var b = 0; b < BINS; b++) {
          var age = now - this.binTime[b];
          if (age < 0 || age >= ECHO_MS) continue;
          ctx.globalAlpha = 0.9 * (1 - age / ECHO_MS);
          var er = (0.15 + 0.8 * this.binDist[b]) * R;
          var s0 = -HALF_PI + b * BIN_STEP;
          ctx.beginPath();
          ctx.arc(c, c, er, s0, s0 + BIN_STEP);
          ctx.stroke();
        }
        ctx.globalAlpha = 1;
      }

      // Person marker: fixed bearing (a single receiver cannot measure direction), blinking.
      if (echo && ((now / 250) | 0) % 2 === 0) {
        var gr = (0.15 + 0.8 * this.dispDist) * R;
        var gx = c;
        var gy = c - gr;
        ctx.strokeStyle = LIME;
        ctx.fillStyle = LIME;
        ctx.lineWidth = 1.6 * u;
        ctx.lineCap = 'round';
        ctx.beginPath();
        ctx.arc(gx, gy - 6 * u, 2.6 * u, 0, TWO_PI);
        ctx.fill();
        ctx.beginPath();
        ctx.moveTo(gx, gy - 2.5 * u); ctx.lineTo(gx, gy + 4 * u);
        ctx.moveTo(gx - 3.5 * u, gy); ctx.lineTo(gx + 3.5 * u, gy);
        ctx.moveTo(gx, gy + 4 * u); ctx.lineTo(gx - 2.5 * u, gy + 9 * u);
        ctx.moveTo(gx, gy + 4 * u); ctx.lineTo(gx + 2.5 * u, gy + 9 * u);
        ctx.stroke();
      }

      // Sensor: center dot with glow.
      if (!stale) {
        ctx.save();
        ctx.shadowColor = LIME;
        ctx.shadowBlur = 10;
        ctx.fillStyle = LIME;
        ctx.beginPath();
        ctx.arc(c, c, 3 * u, 0, TWO_PI);
        ctx.fill();
        ctx.restore();
      }

      // Status text (sits below center so the sensor dot stays visible).
      var fpx = Math.max(12, Math.round(S * 0.055));
      ctx.font = '600 ' + fpx + 'px ' + FONT;
      ctx.textAlign = 'center';
      ctx.textBaseline = 'middle';
      var py = c + S * 0.16;
      if (calibrating) {
        var label = this.thermal ? 'Termal koruma · algılama kapalı' : 'Kalibrasyon %' + Math.round(this.cal * 100);
        var tw = ctx.measureText(label).width;
        ctx.fillStyle = 'rgba(21,24,29,0.88)';
        roundRect(ctx, c - tw / 2 - 8, py - fpx * 0.75, tw + 16, fpx * 1.5, fpx * 0.4);
        ctx.fill();
        ctx.fillStyle = TEXT;
        ctx.fillText(label, c, py);
      }

      // Disconnected: dim everything and say so.
      if (stale) {
        ctx.fillStyle = 'rgba(21,24,29,0.6)';
        ctx.fillRect(0, 0, S, S);
        ctx.fillStyle = DANGER;
        ctx.fillText('Bağlantı yok', c, py);
      }
    }
  }

  window.RadarView = RadarView;
})();
