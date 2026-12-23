'use strict';
const $ = id => document.getElementById(id);
const video = $('video');
const host = window.PerchHost || null;      // present only in the app, on the camera phone itself
let state = null, skew = 0;                 // skew: camera clock minus this device's clock

// ---- Formatting -------------------------------------------------------------------------------------------------
const two = n => (n < 10 ? '0' : '') + n;
const hms = t => { const d = new Date(t); return two(d.getHours()) + ':' + two(d.getMinutes()) + ':' + two(d.getSeconds()); };
const hm = t => hms(t).slice(0, 5);
const dayStart = t => { const d = new Date(t); d.setHours(0, 0, 0, 0); return d.getTime(); };
const addDays = (t, n) => { const d = new Date(t); d.setDate(d.getDate() + n); return d.getTime(); };
function dayName(t) {
  const today = dayStart(now());
  if (dayStart(t) === today) return 'Today';
  if (dayStart(t) === addDays(today, -1)) return 'Yesterday';
  return new Date(t).toLocaleDateString('en-GB', { weekday: 'short', day: 'numeric', month: 'short' });
}
function size(b) {
  if (b >= 1073741824) return (b / 1073741824).toFixed(b < 10737418240 ? 1 : 0).replace(/\.0$/, '') + ' GB';
  return Math.max(1, Math.round(b / 1048576)) + ' MB';
}
function duration(s) {
  s = Math.round(s);
  if (s < 60) return s + ' s';
  if (s < 3600) return Math.floor(s / 60) + ' min' + (s % 60 && s < 600 ? ' ' + s % 60 + ' s' : '');
  const h = Math.floor(s / 3600), m = Math.floor(s % 3600 / 60);
  if (h < 24) return h + ' h' + (m ? ' ' + m + ' min' : '');
  return Math.floor(h / 24) + (h < 48 ? ' day' : ' days') + (h % 24 ? ' ' + h % 24 + ' h' : '');
}
const now = () => Date.now() + skew;

let toastTimer;
function toast(text) {
  $('toast').textContent = text;
  $('toast').classList.add('on');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => $('toast').classList.remove('on'), 3500);
}

// ---- Talking to the camera --------------------------------------------------------------------------------------
class SignedOut extends Error {}
async function get(path) {
  const r = await fetch(path, { credentials: 'same-origin' });
  if (r.status === 401) throw new SignedOut();
  if (!r.ok) throw new Error(await r.text());
  return r.json();
}
async function post(path, data) {
  const r = await fetch(path, { method: 'POST', credentials: 'same-origin', headers: { 'X-Perch': '1', 'Content-Type': 'application/x-www-form-urlencoded' }, body: new URLSearchParams(data || {}).toString() });
  const body = await r.json().catch(() => ({}));
  if (r.status === 401 && path !== '/api/login') throw new SignedOut();
  return { ok: r.ok, status: r.status, body };
}

// ---- Players ----------------------------------------------------------------------------------------------------
// Both players share one idea: every moment has a wall-clock time, and the page only ever asks for a time.

/** Reads the camera's continuous stream into the browser's media buffer. */
class StreamPlayer {
  constructor() {
    this.base = 0;
    this.ops = [];
    this.gen = 0;
    this.sb = null;
    this.turns = [];
    this.live = true;
    this.lastData = 0;
    this.goal = 0.45;               // seconds of video kept in hand when live; grows if the connection stutters
    this.ms = new MediaSource();
    video.src = URL.createObjectURL(this.ms);
    this.ready = new Promise(done => this.ms.addEventListener('sourceopen', done, { once: true }));
    setInterval(() => this.tick(), 100);
    video.addEventListener('waiting', () => {
      if (!this.live || !this.started || Date.now() - this.startedAt < 1500) return;
      this.goal = Math.min(2.5, this.goal * 1.35);
      this.calm = Date.now();
    });
  }
  wall() { return this.started ? this.base + video.currentTime * 1000 : this.target || 0; }
  turn() {
    const t = this.wall() + 20;
    let r = this.turns.length ? this.turns[0][1] : 0;
    for (const x of this.turns) if (x[0] <= t) r = x[1];
    return r;
  }
  has(t) {
    const s = (t - this.base) / 1000, b = video.buffered;
    for (let i = 0; i < b.length; i++) if (s >= b.start(i) && s < b.end(i) - 0.3) return true;
    return false;
  }
  end() { const b = video.buffered; return b.length ? b.end(b.length - 1) : 0; }
  moveTo(t) { video.currentTime = (t - this.base) / 1000; }
  stop() {
    this.gen++;
    if (this.abort) this.abort.abort();
    this.abort = null;
    this.ops = [];
  }
  /** t = 0 means live. */
  open(t) {
    this.stop();
    if (!this.base) this.base = dayStart(Math.min(state.oldest || now(), now())) - 864e5;
    this.live = !t;
    this.target = t;
    this.started = false;
    this.lastData = Date.now();
    if (this.sb) this.ops.push({ clear: true });
    this.pump();
    this.read(this.gen, t);
  }
  async read(gen, from) {
    const abort = this.abort = new AbortController();
    try {
      await this.ready;
      const r = await fetch('/api/stream?from=' + Math.floor(from || 0) + (saver ? '&saver=1' : ''), { signal: abort.signal, credentials: 'same-origin' });
      if (r.status === 401) return signedOut();
      if (!r.ok) throw new Error('stream');
      const rd = r.body.getReader();
      let parts = [], have = 0;
      const take = n => {                         // first n bytes of what has arrived
        const out = new Uint8Array(n);
        let p = 0;
        while (p < n) {
          const c = parts[0], k = Math.min(c.length, n - p);
          out.set(c.subarray(0, k), p);
          p += k;
          if (k === c.length) parts.shift(); else parts[0] = c.subarray(k);
        }
        have -= n;
        return out;
      };
      let head = null;
      for (;;) {
        while (gen === this.gen && (this.ops.length > 200 || (!this.live && this.started && this.end() - video.currentTime > 15 + 12 * video.playbackRate))) {
          this.lastData = Date.now();
          await new Promise(f => setTimeout(f, 150));
        }
        const { done, value } = await rd.read();
        if (gen !== this.gen) return;
        if (done) throw new Error('ended');
        this.lastData = Date.now();
        parts.push(value);
        have += value.length;
        for (;;) {
          if (!head) {
            if (have < 13) break;
            const h = new DataView(take(13).buffer);
            head = { type: h.getUint8(0), at: h.getUint32(1) * 4294967296 + h.getUint32(5), len: h.getUint32(9) };
          }
          if (have < head.len) break;
          const data = take(head.len);
          if ((head.type & 15) === 1) this.ops.push({ init: data, at: head.at, turn: (head.type >> 4) * 90 });
          else if (head.type === 2) this.ops.push({ data });
          head = null;
          this.pump();
        }
      }
    } catch (e) {
      if (gen !== this.gen) return;
      lost();
      await new Promise(f => setTimeout(f, 1500));
      if (gen === this.gen) this.open(this.live ? 0 : this.started ? Math.min(now(), this.base + Math.max(saver ? 0 : this.end(), video.currentTime) * 1000) : from);
    }
  }
  pump() {
    if (this.ms.readyState !== 'open' || (this.sb && this.sb.updating)) return;
    const op = this.ops[0];
    if (!op) return;
    try {
      if (op.clear) {
        this.ops.shift();
        this.sb.abort();
        if (video.buffered.length) this.sb.remove(0, Infinity);
      } else if (op.init) {
        const d = op.init;
        let i = 0;
        while (!(d[i] === 97 && d[i + 1] === 118 && d[i + 2] === 99 && d[i + 3] === 67)) i++;     // "avcC"
        const type = 'video/mp4; codecs="avc1.' + [5, 6, 7].map(k => (d[i + k] < 16 ? '0' : '') + d[i + k].toString(16)).join('') + '"';
        if (!this.sb) {
          this.sb = this.ms.addSourceBuffer(type);
          this.sb.addEventListener('updateend', () => { this.arrived(); this.pump(); });
        } else if (type !== this.type && this.sb.changeType) {
          this.sb.changeType(type);
        }
        this.type = type;
        this.sb.timestampOffset = (op.at - this.base) / 1000;
        this.turns = this.turns.filter(t => t[0] < op.at).concat([[op.at, op.turn]]).slice(-50);
        this.sb.appendBuffer(d);
        this.ops.shift();
      } else {
        this.sb.appendBuffer(op.data);
        this.ops.shift();
      }
    } catch (e) {
      if (e.name === 'QuotaExceededError' && video.currentTime > 5) {
        this.sb.remove(0, video.currentTime - 3);
      } else {
        this.ops.shift();
      }
    }
    if (this.sb && !this.sb.updating && this.ops.length) setTimeout(() => this.pump(), 0);
  }
  arrived() {
    const b = video.buffered;
    if (this.started || !b.length || this.ops.some(o => o.clear)) return;
    this.started = true;
    const want = (this.target - this.base) / 1000, first = b.start(0);
    this.startedAt = this.calm = Date.now();
    video.currentTime = this.live ? Math.max(first, saver ? (now() - this.base) / 1000 - 1 : this.end() - this.goal) : Math.max(want, first + 0.001);
    if (!this.live && first - want > 2) toast('No footage at ' + hms(this.target) + '. Showing the next, from ' + hms(this.base + first * 1000) + '.');
    if (!ui.paused) play();
    found();
  }
  tick() {
    if (Date.now() - this.lastData > 12000 && this.abort) {           // Wi-Fi dropped without closing the stream
      lost();
      this.open(this.live ? 0 : this.wall());
      return;
    }
    if (!this.started || !this.sb || this.sb.updating) return;
    const b = video.buffered, t = video.currentTime;
    if (!b.length) return;
    if (!video.paused) {
      this.stuck = t === this.lastTime ? this.stuck + 1 : 0;           // ticks without movement
      this.lastTime = t;
      for (let i = 0; i < b.length; i++) {
        if (t >= b.start(i) - 0.01 && t < b.end(i) - 0.12 && !(this.stuck > 3 && t > b.end(i) - 1.5)) break;
        if (b.start(i) > t) { video.currentTime = b.start(i) + 0.001; break; }                    // jump over a gap
      }
      const lag = saver ? (now() - this.wall()) / 1000 : this.end() - t;       // a still picture lasts past the present
      if (this.live) {
        const goal = saver ? 1 : this.goal, extra = lag - goal;
        const settling = Date.now() - this.startedAt < 1200;
        if (extra > (settling ? 0.3 : 1.5)) video.currentTime = t + extra;      // far behind: skip to now
        else video.playbackRate = extra > 0.6 ? 1.25 : extra > 0.2 ? 1.1 : lag < goal * 0.35 ? 0.93 : 1;
        if (Date.now() - this.calm > 20000) { this.goal = Math.max(0.45, this.goal * 0.85); this.calm = Date.now(); }
        if (now() - this.wall() > 7000) slow();
      }
    }
    if (t - b.start(0) > 90 && !this.ops.length) this.sb.remove(0, t - 60);
  }
}

/** iPhones cannot take the stream above, so they get the same footage as HTTP Live Streaming. */
class HlsPlayer {
  constructor() {
    video.addEventListener('ended', () => {
      const t = this.wall() + 500;
      if (now() - t < 4000) goLive(); else this.open(t);
    });
    video.addEventListener('error', () => {
      if (!video.src) return;
      lost();
      setTimeout(() => this.open(this.live ? 0 : this.target), 2000);
    });
    video.addEventListener('playing', () => { this.started = true; found(); });
  }
  wall() {
    if (!this.started) return this.target || now();
    if (this.live) {
      const d = video.getStartDate ? video.getStartDate().getTime() : NaN;
      return isNaN(d) ? now() - 3000 : d + video.currentTime * 1000;
    }
    let t = this.first, left = video.currentTime * 1000;             // the playlist leaves gaps out, the clock does not
    for (const s of spans) {
      if (s[1] <= t) continue;
      t = Math.max(t, s[0]);
      if (left < s[1] - t) break;
      if (s === spans[spans.length - 1]) break;
      left -= s[1] - t;
      t = s[1];
    }
    return t + left;
  }
  turn() {
    const t = this.wall(), s = spans.find(s => s[1] > t) || spans[spans.length - 1];
    return s ? s[3] : 0;
  }
  has() { return false; }
  moveTo() {}
  stop() { video.removeAttribute('src'); video.load(); }
  async open(t) {
    this.live = !t;
    this.target = t;
    this.started = false;
    this.first = t;
    if (t) {                                                         // playback starts at footage, not at a gap
      const s = spans.find(s => s[1] > t);
      if (s && s[0] > t) this.first = s[0];
    }
    video.src = t ? '/hls/play.m3u8?from=' + Math.floor(t) : '/hls/live.m3u8';
    if (!ui.paused) play();
  }
}

function play() {
  const p = video.play();
  if (p) p.catch(e => { if (e.name === 'NotAllowedError') { ui.paused = true; draw(); } });
}

// ---- What is on screen ------------------------------------------------------------------------------------------
const ui = { live: true, paused: false, rate: 1, drag: null, hidden: false };
let player, spans = [], lostSince = 0, hint = true;

function lost() { if (!lostSince) lostSince = Date.now(); }
function found() { lostSince = 0; }

const oldest = () => spans.length ? spans[0][0] : now();
const wall = () => ui.drag !== null ? ui.drag : ui.live && !player.started ? now() : player.wall() || now();

function goLive() {
  ui.live = true;
  ui.paused = false;
  ui.rate = 1;
  video.playbackRate = 1;
  player.open(0);
  draw();
}
function seek(t) {
  if (t >= now() - 2500) return goLive();
  t = Math.max(t, oldest());
  ui.live = false;
  if (player.has(t)) {
    player.live = false;
    player.moveTo(t);
  } else {
    player.open(t);
  }
  video.playbackRate = ui.rate;
  if (!ui.paused) play();
  draw();
}
function toggle() {
  if (ui.paused) {
    ui.paused = false;
    if (ui.asleep) wake(); else play();
  } else {
    ui.paused = true;
    if (ui.live) { ui.live = false; player.live = false; }
    video.pause();
  }
  draw();
}

/** Turns the picture upright and fits it to the space there is. */
let shape = '';
function fit() {
  const v = $('view'), turn = player.turn(), side = turn % 180 !== 0;
  v.classList.toggle('tall', side ? video.videoWidth > video.videoHeight : video.videoHeight > video.videoWidth);
  const w = v.clientWidth, h = v.clientHeight, key = turn + '/' + w + '/' + h;
  if (key === shape || !w) return;
  shape = key;
  video.style.width = (side ? h : w) + 'px';
  video.style.height = (side ? w : h) + 'px';
  video.style.transform = 'translate(-50%, -50%) rotate(' + turn + 'deg)';
}

function cover(text, button, action) {
  $('cover').hidden = !text;
  if (!text) return;
  if ($('cover-text').textContent !== text) $('cover-text').textContent = text;
  $('cover-btn').hidden = !button;
  $('cover-btn').textContent = button || '';
  $('cover-btn').onclick = action || null;
}

function draw() {
  if (!state) return;
  const t = wall(), behind = now() - t;
  if (!ui.live && !ui.paused && ui.drag === null && player.started && behind < 2600 && player instanceof StreamPlayer) {
    ui.live = player.live = true;                                    // playback caught up with the present
    ui.rate = 1;
  }
  const live = ui.live && ui.drag === null;
  $('clock').textContent = hms(live ? Math.min(t, now()) : t);
  $('behind').textContent = live ? (hint ? 'Live. Drag to rewind.' : 'Live') : behind < 1500 ? 'Release for live'
    : dayStart(t) === dayStart(now()) ? duration(behind / 1000) + ' ago' : dayName(t);
  $('behind').classList.toggle('live', live);
  $('live').setAttribute('aria-pressed', live);
  $('play').setAttribute('aria-label', ui.paused ? 'Play' : 'Pause');
  $('play').querySelector('use').setAttribute('href', ui.paused ? '#i-play' : '#i-pause');
  $('speed').textContent = ui.rate + '× speed';
  $('speed').disabled = live;
  $('speed').style.opacity = live ? .4 : 1;
  $('ruler').setAttribute('aria-valuetext', live ? 'Live' : dayName(t) + ' ' + hms(t));
  tape(t);
  if (player.started) fit();

  if (ui.asleep) cover('Preview is off to save battery. The camera is still working.', 'Show preview', wake);
  else if (lostSince && Date.now() - lostSince > 2500) cover('Lost the camera. Check that its phone is on and on this Wi-Fi. Reconnecting…');
  else if (live && state.problem) cover(state.problem);
  else if (live && state.status === 'idle' && !player.started) cover('Waiting for the camera to start…');
  else cover('');
}

// ---- The tape ---------------------------------------------------------------------------------------------------
const ZOOMS = [[60, '1 min'], [180, '3 min'], [600, '10 min'], [3600, '1 hour'], [21600, '6 hours'], [86400, '1 day'], [604800, '1 week']];
const STEPS = [5, 10, 30, 60, 300, 900, 1800, 3600, 10800, 21600, 43200, 86400, 172800];
const MINOR = { 5: 1, 10: 2, 30: 5, 60: 10, 300: 60, 900: 180, 1800: 300, 3600: 600, 10800: 1800, 21600: 3600, 43200: 7200, 86400: 21600, 172800: 43200 };
let zoom = 2, shownSpan = 600, lastTape = '';
const ruler = $('ruler'), pen = ruler.getContext('2d');

function tape(center) {
  const w = ruler.clientWidth, h = 86, dpr = Math.min(3, window.devicePixelRatio || 1);
  if (!w) return;
  const target = ZOOMS[zoom][0];
  if (Math.abs(shownSpan - target) > target * .004) { shownSpan += (target - shownSpan) * .28; requestAnimationFrame(draw); } else shownSpan = target;
  const px = w / shownSpan / 1000, x = t => w / 2 + (t - center) * px, tNow = now();
  const key = [Math.round(center * px * dpr * 2), w, dpr, shownSpan, spans.length, Math.round(tNow * px)].join();
  if (key === lastTape) return;
  lastTape = key;
  if (ruler.width !== Math.round(w * dpr)) { ruler.width = Math.round(w * dpr); ruler.height = Math.round(h * dpr); }
  pen.setTransform(dpr, 0, 0, dpr, 0, 0);
  pen.clearRect(0, 0, w, h);

  pen.fillStyle = '#1e463f';
  pen.fillRect(0, 40, Math.min(w, Math.max(0, x(tNow))), 30);
  for (const s of spans) {
    const a = Math.max(0, x(s[0])), b = Math.min(w, x(s[1]));
    if (b <= 0 || a >= w) continue;
    pen.fillStyle = s[2] ? '#6fae9f' : '#47776d';
    if (s[2]) pen.fillRect(a, 40, Math.max(1, b - a), 30); else pen.fillRect(a, 58, Math.max(1, b - a), 12);
  }

  const step = STEPS.find(s => s * 1000 * px >= 78) || 172800, minor = MINOR[step];
  const from = center - w / 2 / px, zero = dayStart(from);
  pen.font = '500 14px Atkinson, sans-serif';
  pen.textAlign = 'center';
  for (let t = zero + Math.floor((from - zero) / minor / 1000) * minor * 1000; x(t) < w + 40; t += minor * 1000) {
    const major = Math.round((t - zero) / 1000) % step === 0, p = Math.round(x(t)) + .5;
    pen.fillStyle = major ? '#9dbbb3' : '#4d776e';
    pen.fillRect(p - .5, major ? 27 : 33, 1, major ? 13 : 7);
    if (major && Math.abs(p - w / 2) > (step < 60 ? 38 : 28)) {
      const d = new Date(t), label = step >= 86400 || (d.getHours() === 0 && d.getMinutes() === 0 && d.getSeconds() === 0 && step >= 60)
        ? d.toLocaleDateString('en-GB', { weekday: 'short', day: 'numeric' }) : step < 60 ? hms(t) : hm(t);
      pen.fillText(label, p, 20);
    }
  }
  const c = Math.round(w / 2);
  pen.fillStyle = '#f0b02e';
  pen.fillRect(c - 1.5, 24, 3, 54);
  pen.beginPath();
  pen.moveTo(c - 8, 12); pen.lineTo(c + 8, 12); pen.lineTo(c + 8, 20); pen.lineTo(c, 29); pen.lineTo(c - 8, 20);
  pen.fill();
}
function setZoom(z) {
  zoom = Math.max(0, Math.min(ZOOMS.length - 1, z));
  $('span').textContent = ZOOMS[zoom][1];
  document.querySelector('[data-zoom="-1"]').disabled = zoom === 0;
  document.querySelector('[data-zoom="1"]').disabled = zoom === ZOOMS.length - 1;
  draw();
}

const touches = new Map();
let grab = null, pinch = 0, scrubTimer = 0;
ruler.addEventListener('pointerdown', e => {
  ruler.setPointerCapture(e.pointerId);
  touches.set(e.pointerId, e.clientX);
  if (touches.size === 2) { const v = Array.from(touches.values()); pinch = Math.abs(v[0] - v[1]); }
  else grab = { x: e.clientX, t: wall(), moved: false };
});
ruler.addEventListener('pointermove', e => {
  if (!touches.has(e.pointerId)) return;
  touches.set(e.pointerId, e.clientX);
  if (touches.size === 2) {
    const v = Array.from(touches.values()), d = Math.abs(v[0] - v[1]);
    if (pinch && d > pinch * 1.5) { pinch = d; setZoom(zoom - 1); } else if (pinch && d < pinch / 1.5) { pinch = d; setZoom(zoom + 1); }
    return;
  }
  if (!grab) return;
  const dx = e.clientX - grab.x;
  if (!grab.moved && Math.abs(dx) < 4) return;
  grab.moved = true;
  ruler.classList.add('drag');
  ui.drag = Math.max(oldest(), Math.min(now(), grab.t - dx / ruler.clientWidth * shownSpan * 1000));
  draw();
  if (!scrubTimer && player instanceof StreamPlayer) scrubTimer = setTimeout(() => {       // show frames while dragging
    scrubTimer = 0;
    if (ui.drag !== null && ui.drag < now() - 2500) { const d = ui.drag; seek(d); ui.drag = d; }
  }, 220);
});
function letGo(e) {
  touches.delete(e.pointerId);
  if (touches.size) return;
  ruler.classList.remove('drag');
  pinch = 0;
  if (grab && grab.moved && ui.drag !== null) {
    const t = ui.drag;
    ui.drag = null;
    seek(t);
    hideHint();
  } else if (grab && e.type === 'pointerup') {                                              // a tap jumps to that spot
    const r = ruler.getBoundingClientRect(), t = grab.t + (e.clientX - r.left - r.width / 2) / r.width * shownSpan * 1000;
    if (Math.abs(t - grab.t) > shownSpan * 15) seek(Math.min(t, now()));
  }
  grab = null;
  ui.drag = null;
}
ruler.addEventListener('pointerup', letGo);
ruler.addEventListener('pointercancel', letGo);
ruler.addEventListener('wheel', e => {
  e.preventDefault();
  if (e.ctrlKey || Math.abs(e.deltaY) > Math.abs(e.deltaX)) {
    if (Date.now() - (ruler.wheeled || 0) > 160) { ruler.wheeled = Date.now(); setZoom(zoom + (e.deltaY > 0 ? 1 : -1)); }
  } else {
    seek(wall() + e.deltaX / ruler.clientWidth * shownSpan * 1000);
  }
}, { passive: false });
function hideHint() {
  hint = false;
  try { localStorage.setItem('hint', '1'); } catch (e) { }
}
try { hint = !localStorage.getItem('hint'); } catch (e) { }

document.addEventListener('keydown', e => {
  if (!state || /INPUT|SELECT/.test(e.target.tagName) || document.querySelector('dialog[open]')) return;
  if (e.key === 'ArrowLeft') seek(wall() - 10000);
  else if (e.key === 'ArrowRight') seek(wall() + 10000);
  else if (e.key === ' ' && e.target.tagName !== 'BUTTON') toggle();
  else return;
  e.preventDefault();
});

// ---- Data saver -------------------------------------------------------------------------------------------------
// Offered only away from home, where data is slow or costs money: still pictures instead of video.
const awayFromHome = /^100\./.test(location.hostname) || /[?&]away/.test(location.search);
let saver = false, hinted = 0;
try { saver = awayFromHome && localStorage.getItem('saver') === '1'; } catch (e) { }
function setSaver(on) {
  saver = on;
  $('saver-btn').setAttribute('aria-pressed', on);
  try { localStorage.setItem('saver', on ? '1' : ''); } catch (e) { }
}
setSaver(saver);
$('saver-btn').onclick = () => {
  const t = ui.live ? 0 : wall();
  setSaver(!saver);
  toast(saver ? 'Data saver is on: still pictures instead of video' : 'Data saver is off: full video');
  player.open(t);
};
function slow() {
  if (!awayFromHome || saver || Date.now() - hinted < 60000) return;
  hinted = Date.now();
  toast('This connection is too slow for video. Try Data saver.');
}

// ---- Buttons ----------------------------------------------------------------------------------------------------
document.querySelectorAll('[data-step]').forEach(b => { b.onclick = () => seek(wall() + b.dataset.step * 1000); });
document.querySelectorAll('[data-zoom]').forEach(b => { b.onclick = () => setZoom(zoom + +b.dataset.zoom); });
$('play').onclick = toggle;
$('live').onclick = goLive;
$('speed').onclick = () => {
  ui.rate = ui.rate >= 8 ? 1 : ui.rate * 2;
  video.playbackRate = ui.rate;
  draw();
};
$('full').onclick = () => {
  const v = $('view');
  if (document.fullscreenElement) document.exitFullscreen();
  else if (v.requestFullscreen) v.requestFullscreen();
  else v.classList.toggle('fill');                                  // iPhone only offers full screen without our turning
};
$('torch').onclick = () => act(async () => { apply((await post('/api/torch', { on: state.torch ? 0 : 1 })).body); });

async function act(f) {
  try { await f(); } catch (e) {
    if (e instanceof SignedOut) signedOut(); else toast('That did not reach the camera. Try again.');
  }
}

// ---- Camera state -----------------------------------------------------------------------------------------------
const volts = mv => (mv / 1000).toFixed(2) + ' V';

function apply(s) {
  state = s;
  skew = s.now - Date.now();
  document.title = s.settings.name;
  $('name').textContent = s.settings.name;
  $('status').textContent = {
    recording: 'Recording', waiting: 'Next recording at ' + hm(s.next), off: 'Not saving recordings',
    full: 'Phone storage is full', idle: s.problem ? 'Camera stopped' : 'Starting'
  }[s.status];

  const b = s.battery, plugged = !!b.plug, low = !plugged && b.level <= 20;
  $('chip').innerHTML = (b.status === 'charging' ? '<svg><use href="#i-bolt"/></svg>' : '') + b.level + '%';
  $('chip').classList.toggle('low', low);
  $('cell').classList.toggle('low', low);
  $('charge').style.width = b.level + '%';
  $('level').textContent = b.level + '%';
  const from = { charger: 'wall charger', usb: 'USB', wireless: 'wireless charger' }[b.plug];
  $('power-state').textContent = b.status === 'charging' ? 'Charging' + (b.chargerMv ? ' at ' + volts(b.chargerMv) : '') + ' from ' + from
    : b.status === 'full' ? 'Fully charged, on ' + from : plugged ? 'Plugged in, not charging' : 'Not charging';
  $('v-charger').textContent = b.chargerMv ? volts(b.chargerMv) : plugged ? 'Not reported by this phone' : 'Not plugged in';
  $('v-battery').textContent = b.mv ? volts(b.mv) : 'Not reported by this phone';
  $('v-temp').textContent = b.temp ? (b.temp / 10).toFixed(0) + ' °C' + (b.temp >= 450 ? ', too hot' : '') : 'Not reported by this phone';

  const alert = s.status === 'full' ? 'The phone has no free space, so nothing is being recorded. Delete some files on it or lower the storage limit.'
    : b.temp >= 450 ? 'The phone is hot (' + (b.temp / 10).toFixed(0) + ' °C). Move it out of the sun or lower the picture quality.'
    : low ? 'Battery is at ' + b.level + '% and not charging. The camera stops when it runs out.' : '';
  $('alert').textContent = alert;
  $('alert').hidden = !alert;

  const limit = s.settings.limit * 1048576;
  $('meter').firstElementChild.style.width = Math.min(100, s.used / limit * 100) + '%';
  $('storage').textContent = size(s.used) + ' of ' + size(limit) + ' used. '
    + (s.oldest ? 'Goes back to ' + dayName(s.oldest).replace(/^T|^Y/, c => c.toLowerCase()) + ' at ' + hm(s.oldest) + '. ' : '')
    + 'When this is full, new footage replaces the oldest.';
  $('torch').hidden = !s.hasTorch;
  $('torch').setAttribute('aria-pressed', s.torch);
  $('connect').hidden = !s.local;
  draw();
}

let polls = 0;
async function poll() {
  if (ui.hidden) return;
  try {
    const s = await get('/api/state');
    if (polls % 3 === 0) spans = (await get('/api/timeline')).spans;
    if (spans.length && s.newest - spans[spans.length - 1][1] < 20000 && s.newest > spans[spans.length - 1][1]) spans[spans.length - 1][1] = s.newest;
    apply(s);
    if (polls % 10 === 0) { loadDay(); if (s.local) connect(); }
    polls++;
    if (player && player.started) found();
  } catch (e) {
    if (e instanceof SignedOut) return signedOut();
    lost();
    draw();
  }
}

// ---- Recordings -------------------------------------------------------------------------------------------------
let day = 0, showAll = false, clips = [];
async function loadDay() {
  const today = dayStart(now());
  if (!day || day > today) day = today;
  const d = day;
  const r = await get('/api/clips?from=' + day + '&to=' + addDays(day, 1));
  if (d !== day) return;
  clips = r.clips.reverse();
  $('day').textContent = dayName(day);
  $('day-next').disabled = day >= today;
  $('day-prev').disabled = !state.oldest || day <= dayStart(state.oldest);
  listClips();
}
function listClips() {
  const ul = $('clips'), few = showAll ? clips : clips.slice(0, 8);
  ul.textContent = '';
  if (!clips.length) {
    const li = document.createElement('li');
    li.className = 'empty';
    li.textContent = state.settings.record ? 'No recordings on this day.' : 'Nothing recorded. Turn on Save recordings in Settings to start.';
    ul.append(li);
  }
  for (const c of few) {
    const li = document.createElement('li'), go = document.createElement('button'), b = document.createElement('b'), s = document.createElement('span');
    go.className = 'go';
    b.textContent = hm(c[0]) + ' to ' + (c[3] ? 'now' : hm(c[1]));
    s.textContent = size(c[2]);
    go.append(b, s);
    go.onclick = () => {
      ui.paused = false;
      ui.rate = 1;
      seek(c[0] + 50);
      $('deck').scrollIntoView({ block: 'start', behavior: 'smooth' });
    };
    li.dataset.from = c[0];
    li.dataset.to = c[1];
    li.append(go);
    const a = document.createElement('a');
    a.className = 'icon';
    a.href = '/api/export?from=' + c[0] + '&to=' + c[1];
    a.download = '';
    a.setAttribute('aria-label', 'Save recording from ' + hm(c[0]));
    a.innerHTML = '<svg><use href="#i-save"/></svg>';
    li.append(a);
    ul.append(li);
  }
  $('more').hidden = showAll || clips.length <= 8;
  $('more').textContent = 'Show all ' + clips.length + ' recordings';
  markClip();
}
function markClip() {
  const t = ui.live ? 0 : wall();
  document.querySelectorAll('#clips li').forEach(li => li.classList.toggle('on', t >= +li.dataset.from && t < +li.dataset.to));
}
$('more').onclick = () => { showAll = true; listClips(); };
$('day-prev').onclick = () => { day = addDays(day, -1); showAll = false; act(loadDay); };
$('day-next').onclick = () => { day = addDays(day, 1); showAll = false; act(loadDay); };

// ---- Saving footage ---------------------------------------------------------------------------------------------
let saveSide = -1, saveLen = 120, saveAt = 0;
function saveRange() {
  const before = saveSide < 0 ? 1 : saveSide > 0 ? 0 : .5;
  let a = saveAt - saveLen * 1000 * before, b = a + saveLen * 1000;
  return [Math.max(a, oldest()), Math.min(b, now())];
}
function drawSave() {
  document.querySelectorAll('#side-pick button').forEach(b => b.setAttribute('aria-pressed', +b.dataset.side === saveSide));
  document.querySelectorAll('#len-pick button').forEach(b => b.setAttribute('aria-pressed', +b.dataset.len === saveLen));
  const r = saveRange();
  $('save-range').textContent = r[1] - r[0] < 1000 ? 'Nothing recorded there yet' : dayName(r[0]) + ', ' + hms(r[0]) + ' to ' + hms(r[1]);
  $('saver').querySelector('.main').disabled = r[1] - r[0] < 1000;
}
$('save').onclick = () => {
  saveAt = wall();
  $('save-at').textContent = 'Counted from the moment on screen, ' + hms(saveAt) + '.';
  drawSave();
  $('saver').returnValue = '';
  $('saver').showModal();
};
document.querySelectorAll('#side-pick button').forEach(b => { b.onclick = () => { saveSide = +b.dataset.side; drawSave(); }; });
document.querySelectorAll('#len-pick button').forEach(b => { b.onclick = () => { saveLen = +b.dataset.len; drawSave(); }; });
$('saver').addEventListener('close', () => {
  if ($('saver').returnValue !== 'ok') return;
  const r = saveRange(), a = document.createElement('a');
  a.href = '/api/export?from=' + Math.floor(r[0]) + '&to=' + Math.floor(r[1]);
  a.download = '';
  document.body.append(a);
  a.click();
  a.remove();
  toast('Saving footage to this device');
});

// ---- Settings ---------------------------------------------------------------------------------------------------
const form = $('settings').querySelector('form'), field = n => form.elements[n];
const LENGTHS = { 1: '1 minute', 2: '2 minutes', 5: '5 minutes', 10: '10 minutes', 15: '15 minutes', 30: '30 minutes', 60: '1 hour' };
for (const k in LENGTHS) { field('clip').add(new Option(LENGTHS[k], k)); field('pause').add(new Option(LENGTHS[k], k)); }
field('pause').add(new Option('None, non-stop', 0), 0);
let limits = [];
function estimate() {
  const mb = limits[field('limit').value], q = +field('quality').value, f = +field('fps').value;
  let rate = (q >= 1080 ? 4e6 : q >= 720 ? 2e6 : 1e6) * (f >= 24 ? 1.4 : 1);
  const s = state.settings;
  if (state.bitrate && q === s.quality && f === s.fps) rate = Math.max(state.bitrate, 1e5);         // measured beats planned
  const clip = +field('clip').value, pause = +field('pause').value, on = field('record').checked;
  $('limit-out').textContent = size(mb * 1048576);
  $('estimate').textContent = !on ? 'Nothing is saved. You can still watch live and rewind the last 10 minutes.'
    : 'Keeps roughly the last ' + duration(mb * 8388608 / rate * (clip + pause) / clip) + ', then replaces the oldest footage.'
      + (pause ? ' You can always rewind the last 10 minutes, even between recordings.' : '');
  field('clip').disabled = field('pause').disabled = !on;
}
form.addEventListener('input', estimate);
$('open-settings').onclick = () => {
  const s = state.settings, room = state.room / 1048576;
  limits = [512, 1024, 2048, 3072, 5120, 8192, 10240, 15360, 20480, 30720, 40960, 51200, 76800, 102400, 153600, 204800, 307200, 512000, 1048576].filter(v => v <= room || v === s.limit || v === 512);
  if (limits.indexOf(s.limit) < 0) limits = limits.concat(s.limit).sort((a, b) => a - b);
  field('limit').max = limits.length - 1;
  field('limit').value = limits.indexOf(s.limit);
  field('record').checked = !!s.record;
  ['clip', 'pause', 'quality', 'fps', 'facing', 'rotate', 'name'].forEach(k => { field(k).value = s[k]; });
  $('facing-row').hidden = !state.hasFront;
  estimate();
  $('settings').returnValue = '';
  $('settings').showModal();
};
$('settings').addEventListener('close', () => {
  if ($('settings').returnValue !== 'ok') return;
  const d = { record: field('record').checked ? 1 : 0, limit: limits[field('limit').value] };
  ['clip', 'pause', 'quality', 'fps', 'facing', 'rotate', 'name'].forEach(k => { d[k] = field(k).value; });
  act(async () => { apply((await post('/api/settings', d)).body); toast('Changes saved'); });
});
document.querySelectorAll('dialog').forEach(d => d.addEventListener('click', e => { if (e.target === d) d.close('cancel'); }));

// ---- On the camera phone ----------------------------------------------------------------------------------------
async function connect() {
  const c = await get('/api/connect');
  $('connect-on').hidden = !c.address;
  $('connect-off').hidden = !!c.address;
  $('address').textContent = c.address.replace('http://', '');
  $('show-pin').textContent = c.pin.slice(0, 3) + ' ' + c.pin.slice(3);
  const n = c.qr.length;
  let p = '';
  c.qr.forEach((row, y) => { for (let x = 0; x < n; x++) if (row[x] === '1') p += 'M' + x + ' ' + y + 'h1v1h-1z'; });
  $('qr').innerHTML = n ? '<svg viewBox="0 0 ' + n + ' ' + n + '" shape-rendering="crispEdges"><path d="' + p + '"/></svg>' : '';
  $('away-text').textContent = !c.away ? 'Off. This lets your own devices connect from anywhere, using the Tailscale app on this phone and on theirs.'
    : c.awayAddress ? 'On. With Tailscale running on the other device, open this address and use the same PIN:'
    : 'On, but Tailscale is not connected on this phone. Open the Tailscale app and connect. The address will then appear here.';
  $('away-address').hidden = !c.away || !c.awayAddress;
  $('away-address').textContent = c.awayAddress.replace('http://', '');
  $('away-btn').textContent = c.away ? 'Turn off' : 'Turn on';
  $('away-btn').onclick = () => act(async () => { await post('/api/settings', { away: c.away ? 0 : 1 }); await connect(); });
  $('exempt').hidden = !host || host.runsInBackground();
  $('dark').hidden = !host;
}
$('new-pin').onclick = () => {
  if (confirm('Change the PIN? Every device that is signed in will need the new one.')) act(async () => { await post('/api/pin'); await connect(); });
};
$('stop').onclick = () => {
  if (confirm('Turn the camera off? Recording stops and other devices lose the picture.')) act(async () => { await post('/api/stop'); if (host) host.stopped(); });
};
$('exempt-btn').onclick = () => { if (host) host.askBackground(); };
let blackTimer;
$('dark').onclick = () => {
  $('black').hidden = false;
  $('black').classList.remove('quiet');
  blackTimer = setTimeout(() => $('black').classList.add('quiet'), 4000);
  sleep();
  if (host) host.dark(true);
};
$('black').onclick = () => {
  $('black').hidden = true;
  clearTimeout(blackTimer);
  if (host) host.dark(false);
  wake();
};
let idleTimer;
function sleep() { ui.asleep = true; player.stop(); video.pause(); draw(); }
function wake() { ui.asleep = false; goLive(); stayAwake(); }
function stayAwake() {                               // the preview costs battery, so on the camera phone it rests after 3 minutes
  clearTimeout(idleTimer);
  if (state && state.local) idleTimer = setTimeout(sleep, 180000);
}
document.addEventListener('pointerdown', stayAwake);

// ---- Start ------------------------------------------------------------------------------------------------------
document.addEventListener('visibilitychange', () => {
  ui.hidden = document.hidden;
  if (!player || !state) return;
  if (document.hidden) {
    ui.resume = ui.live ? 0 : wall();
    player.stop();
    video.pause();
  } else {
    poll();
    if (ui.asleep) return;
    if (ui.live) goLive();
    else { player.open(ui.resume); if (!ui.paused) play(); }
  }
});

function signedOut() {
  if (player) player.stop();
  state = null;
  $('app').hidden = true;
  $('login').hidden = false;
  $('pin').value = '';
  $('pin').focus();
}
async function tryPin(pin) {
  $('login-msg').textContent = '';
  try {
    const r = await post('/api/login', { pin });
    if (r.ok) return start();
    signedOut();
    $('login-msg').textContent = r.status === 429 ? 'Too many wrong PINs. Try again in ' + duration(r.body.wait) + '.'
      : 'That PIN is not right. ' + (r.body.left ? r.body.left + (r.body.left === 1 ? ' try' : ' tries') + ' left.' : 'Wait 30 seconds before trying again.');
  } catch (e) {
    $('login-msg').textContent = 'The camera did not answer. Check that this device is on the same Wi-Fi.';
  }
}
$('login').onsubmit = e => { e.preventDefault(); tryPin($('pin').value.replace(/\D/g, '')); };
$('pin').oninput = () => { const v = $('pin').value.replace(/\D/g, ''); if (v !== $('pin').value) $('pin').value = v; if (v.length === 6) tryPin(v); };

let running = false;
async function start() {
  let s;
  try {
    s = await get('/api/state');
    spans = (await get('/api/timeline')).spans;
  } catch (e) {
    if (e instanceof SignedOut) return signedOut();
    setTimeout(start, 2000);
    return;
  }
  $('login').hidden = true;
  $('app').hidden = false;
  $('saver-btn').hidden = !awayFromHome || !window.MediaSource;
  if (!player) player = window.MediaSource && !/[?&]hls/.test(location.search) ? new StreamPlayer() : new HlsPlayer();
  skew = s.now - Date.now();
  state = s;
  apply(s);
  setZoom(zoom);
  goLive();
  stayAwake();
  poll();
  if (running) return;
  running = true;
  setInterval(() => { if (state) poll(); }, 3000);
  setInterval(() => { if (state && !ui.hidden) { draw(); } }, 100);
  setInterval(() => { if (state && !ui.hidden) markClip(); }, 1000);
  window.addEventListener('resize', draw);
  if (document.fonts) document.fonts.ready.then(() => { lastTape = ''; draw(); });
}

(async () => {
  const h = location.hash.slice(1);
  if (h) history.replaceState(null, '', location.pathname + location.search);       // keep the PIN out of the address bar
  if (/^local=/.test(h)) { try { await post('/api/login', { key: h.slice(6) }); } catch (e) { } start(); }
  else if (/^\d{6}$/.test(h)) tryPin(h);
  else start();
})();
