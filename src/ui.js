/* BlueTalkie — interfaz del walkie. Habla con Java por window.Native y recibe eventos en BT.onNative. */
(function () {
  'use strict';
  var N = window.Native;
  var $ = function (id) { return document.getElementById(id); };

  var PALETTE = [
    ['Amarillo', '#f4b71e'], ['Naranja', '#f2701e'], ['Rojo', '#d93a2b'], ['Azul', '#2b6fd6'], ['Militar', '#5d6c3b'],
    ['Negro', '#2b3035'], ['Rosa', '#ea5d97'], ['Turquesa', '#16a39b'], ['Morado', '#7a4fd1'], ['Blanco', '#e6e9ec']];

  var S = {
    me: { name: '', color: 0, channel: 1, ptt: false, btOn: true, btAvailable: true, links: 0, radioFx: true, roger: true, autoJoin: false, vibrate: true, channels: 16 },
    perms: { ok: true }, upd: { state: 'idle', has: false, current: '' }, peers: [], roster: [], talking: [], vol: 8, volMax: 15,
    tx: 0, rx: 0, latched: false, msg: null, msgUntil: 0, litUntil: 0, sheet: null, gotState: false
  };

  /* ---------------------------------------------------------------- color */
  function hex2rgb(h) { h = h.replace('#', ''); return [parseInt(h.substr(0, 2), 16), parseInt(h.substr(2, 2), 16), parseInt(h.substr(4, 2), 16)]; }
  function mix(h, to, a) { var c = hex2rgb(h); return 'rgb(' + c.map(function (v) { return Math.round(v + (to - v) * a); }).join(',') + ')'; }
  function applyColor(i) {
    var h = (PALETTE[i] || PALETTE[0])[1], dark = i === 5, white = i === 9, r = document.documentElement.style;
    r.setProperty('--b', h);
    r.setProperty('--bl', mix(h, 255, dark ? 0.16 : white ? 0.6 : 0.24));
    r.setProperty('--bd', mix(h, 0, dark ? 0.3 : 0.22));
    r.setProperty('--bdd', mix(h, 0, 0.5));
    r.setProperty('--emb', white ? '#9aa2aa' : dark ? '#62696f' : mix(h, 0, 0.34));
  }
  function walkieSvg(color) {
    return '<svg class="wk" viewBox="0 0 24 32" style="color:' + (PALETTE[color] || PALETTE[0])[1] + '"><use href="#i-walkie"/></svg>';
  }

  /* ---------------------------------------------------------------- 7 segmentos */
  var SEGS = {
    a: '9,6 13,2 37,2 41,6 37,10 13,10', g: '9,45 13,41 37,41 41,45 37,49 13,49', d: '9,84 13,80 37,80 41,84 37,88 13,88',
    f: '6,9 10,13 10,39 6,43 2,39 2,13', b: '44,9 48,13 48,39 44,43 40,39 40,13',
    e: '6,47 10,51 10,78 6,82 2,78 2,51', c: '44,47 48,51 48,78 44,82 40,78 40,51' };
  var DIG = { '0': 'abcdef', '1': 'bc', '2': 'abged', '3': 'abgcd', '4': 'fgbc', '5': 'afgcd', '6': 'afgedc', '7': 'abc', '8': 'abcdefg', '9': 'abcdfg', '-': 'g', ' ': '' };
  var segEls = [];
  function buildSeg() {
    var box = $('segCh'), html = '';
    for (var k = 0; k < 2; k++) {
      html += '<svg viewBox="0 0 50 90">';
      for (var s in SEGS) html += '<polygon class="g" data-s="' + s + '" points="' + SEGS[s] + '"/>';
      html += '</svg>';
    }
    box.innerHTML = html;
    segEls = [].map.call(box.querySelectorAll('svg'), function (svg) { return svg.querySelectorAll('polygon'); });
  }
  function showSeg(txt) {
    for (var k = 0; k < 2; k++) {
      var on = DIG[txt[k]] || '';
      [].forEach.call(segEls[k], function (p) { p.classList.toggle('on', on.indexOf(p.getAttribute('data-s')) >= 0); });
    }
  }
  function pad2(n) { return (n < 10 ? '0' : '') + n; }

  /* ---------------------------------------------------------------- escala */
  function fit() {
    var w = window.innerWidth, h = window.innerHeight;
    var s = Math.min(w / 410, h / 890);
    document.documentElement.style.setProperty('--s', s.toFixed(4));
  }
  window.addEventListener('resize', fit);

  /* ---------------------------------------------------------------- utilidades */
  function haptic() { try { N.haptic(); } catch (e) {} }
  var toastT;
  function toast(t) {
    var el = $('toast'); el.textContent = t; el.classList.add('on');
    clearTimeout(toastT); toastT = setTimeout(function () { el.classList.remove('on'); }, 2800);
  }
  function lcdMsg(t, ms) { S.msg = t; S.msgUntil = Date.now() + (ms || 2200); wake(); renderLcd(); }
  function wake(ms) { S.litUntil = Math.max(S.litUntil, Date.now() + (ms || 6000)); }
  function esc(s) { return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) { return '&#' + c.charCodeAt(0) + ';'; }); }
  function myChannelMembers() { return S.roster.filter(function (n) { return n.channel === S.me.channel; }); }
  function distance(rssi) {
    if (!rssi) return '';
    var d = Math.pow(10, (-62 - rssi) / 22);
    return d < 1 ? 'muy cerca' : d < 3 ? 'a ~' + d.toFixed(1).replace('.', ',') + ' m' : 'a ~' + Math.round(d) + ' m';
  }
  function isWifi(p) { return p.transport === 'wifi'; }
  /** Walkies vistos hace poco por BLE o Wi-Fi; si uno está en ambos, solo la entrada Wi-Fi. */
  function nearPeers() {
    var wifiIds = {};
    S.peers.forEach(function (p) { if (isWifi(p) && p.ago <= 20) wifiIds[p.id] = 1; });
    return S.peers.filter(function (p) {
      if (p.ago > 20) return false;
      if (isWifi(p)) return true;
      return p.transport === 'ble' && !wifiIds[p.id];
    });
  }
  function viaText(v) { return v === 'wifi' ? 'Wi-Fi' : v ? 'Bluetooth' : ''; }
  function bars(rssi) { return rssi >= -60 ? 4 : rssi >= -72 ? 3 : rssi >= -84 ? 2 : rssi ? 1 : 0; }

  /* ---------------------------------------------------------------- LCD */
  var vuEls = [];
  function buildVu() { var v = $('vu'), h = ''; for (var i = 0; i < 18; i++) h += '<i></i>'; v.innerHTML = h; vuEls = v.children; }
  var lastTicker = '';
  function renderLcd() {
    var me = S.me, now = Date.now();
    showSeg(pad2(me.channel));
    var members = myChannelMembers().length;
    var b = $('lcdBars').children, nb = Math.min(4, me.links);
    for (var i = 0; i < 4; i++) b[i].classList.toggle('on', i < nb);
    $('lcdPpl').textContent = members;
    document.querySelector('.lcd .bt').classList.toggle('off', !me.btOn);
    $('lcdWifi').classList.toggle('off', !me.wifi);
    $('fFx').classList.toggle('on', me.radioFx);
    $('fRog').classList.toggle('on', me.roger);
    $('fLock').classList.toggle('on', S.latched);
    $('fUpd').classList.toggle('on', !!S.upd.has);
    $('fTx').classList.toggle('on', me.ptt);
    $('fTx').classList.toggle('blink', me.ptt);
    $('fRx').classList.toggle('on', S.talking.length > 0 && !me.ptt);
    var t;
    if (me.ptt) t = 'TX ▶ ' + (members ? 'TE OYEN ' + members : 'NADIE CONECTADO');
    else if (S.talking.length) t = '◀ ' + S.talking.map(function (x) { return x.name || 'ALGUIEN'; }).join(' + ');
    else if (S.msg && now < S.msgUntil) t = S.msg;
    else if (!me.btOn && !me.wifi) t = me.desktop ? 'SIN RED LOCAL' : 'BLUETOOTH APAGADO';
    else if (S.upd.has && !members) t = 'NUEVA VERSION ' + S.upd.latest.replace(/^v/i, '') + ' · PULSA MENU';
    else if (members) t = (me.name || '') + ' · ' + members + (members === 1 ? ' EN CANAL' : ' EN CANAL');
    else if (S.roster.length) t = 'COMPAÑEROS EN OTRO CANAL';
    else t = 'SIN COMPAÑEROS · PULSA RADAR';
    if (t !== lastTicker) {
      lastTicker = t;
      var el = $('ticker');
      el.textContent = t;
      el.classList.remove('scroll');
      if (t.length > 21) { el.style.setProperty('--dur', (t.length * 0.28 + 3) + 's'); void el.offsetWidth; el.classList.add('scroll'); }
    }
    $('lcd').classList.toggle('lit', now < S.litUntil || me.ptt || S.talking.length > 0);
  }
  function renderLevels() {
    var lvl = S.me.ptt ? S.tx : S.rx, n = Math.round(lvl / 100 * vuEls.length);
    for (var i = 0; i < vuEls.length; i++) vuEls[i].classList.toggle('on', i < n);
    var cone = $('cone');
    cone.style.setProperty('--cs', (1 + (S.me.ptt ? 0 : S.rx) / 100 * 0.06).toFixed(3));
    $('grille').classList.toggle('rx', S.rx > 5 && !S.me.ptt);
  }
  function clock() {
    var d = new Date(); $('lcdClock').textContent = pad2(d.getHours()) + ':' + pad2(d.getMinutes());
  }
  function battery() {
    if (!navigator.getBattery) return;
    navigator.getBattery().then(function (bt) {
      var upd = function () { $('lcdBatt').style.setProperty('--bw', Math.max(8, Math.round(bt.level * 100)) + '%'); };
      upd(); bt.addEventListener('levelchange', upd);
    }).catch(function () {});
  }

  /* ---------------------------------------------------------------- LED, PTT */
  var callUntil = 0;
  function renderLed() {
    var led = $('led');
    led.classList.toggle('tx', S.me.ptt);
    led.classList.toggle('rx', !S.me.ptt && S.talking.length > 0);
    led.classList.toggle('call', Date.now() < callUntil);
    var p = $('ptt');
    p.classList.toggle('tx', S.me.ptt);
    $('pttHint').textContent = S.me.ptt ? (S.latched ? 'TOCA PARA TERMINAR' : 'SUELTA PARA TERMINAR') : (S.latched ? 'TOCA PARA HABLAR' : 'MANTÉN PARA HABLAR');
  }

  var pttHeld = false;
  function pttDown() {
    if (!gateOk()) return;
    pttHeld = true; $('ptt').classList.add('down'); haptic();
    S.me.ptt = true; N.ptt(true); wake(); renderAll();
  }
  function pttUp() {
    pttHeld = false; $('ptt').classList.remove('down');
    if (!S.me.ptt) return;
    S.me.ptt = false; N.ptt(false); S.tx = 0; renderAll(); renderLevels();
  }
  function setupPtt() {
    var p = $('ptt');
    p.addEventListener('pointerdown', function (e) {
      e.preventDefault();
      try { p.setPointerCapture(e.pointerId); } catch (x) {}
      if (S.latched) { if (S.me.ptt) pttUp(); else pttDown(); }
      else pttDown();
    });
    var up = function () { if (!S.latched) pttUp(); };
    p.addEventListener('pointerup', up);
    p.addEventListener('pointercancel', up);
    p.addEventListener('lostpointercapture', up);
    p.addEventListener('contextmenu', function (e) { e.preventDefault(); });
    $('latch').addEventListener('click', function () {
      S.latched = !S.latched; haptic();
      $('latch').classList.toggle('on', S.latched);
      if (!S.latched && S.me.ptt) pttUp();
      lcdMsg(S.latched ? 'PTT BLOQUEO: TOCA Y HABLA' : 'PTT NORMAL: MANTÉN');
      renderLed();
    });
    window.addEventListener('keydown', function (e) { if (e.code === 'Space' && !e.repeat && !S.sheet && document.activeElement.tagName !== 'INPUT') { e.preventDefault(); pttDown(); } });
    window.addEventListener('keyup', function (e) { if (e.code === 'Space' && !S.latched) pttUp(); });
  }

  /* ---------------------------------------------------------------- ruedas */
  function knob(el, opts) {
    var start = null, base = 0, moved = false;
    el.addEventListener('pointerdown', function (e) {
      e.preventDefault(); start = e.clientX; base = opts.get(); moved = false;
      el.classList.add('turning');
      try { el.setPointerCapture(e.pointerId); } catch (x) {}
    });
    el.addEventListener('pointermove', function (e) {
      if (start === null) return;
      var steps = Math.round((e.clientX - start) / opts.px);
      var v = Math.max(opts.min, Math.min(opts.max(), base + steps));
      if (v !== opts.get()) { moved = true; opts.set(v); haptic(); }
    });
    var end = function () {
      if (start === null) return;
      if (!moved && opts.tap) opts.tap();
      start = null; el.classList.remove('turning');
    };
    el.addEventListener('pointerup', end); el.addEventListener('pointercancel', end);
    el.addEventListener('wheel', function (e) {
      e.preventDefault();
      var v = Math.max(opts.min, Math.min(opts.max(), opts.get() + (e.deltaY < 0 ? 1 : -1)));
      if (v !== opts.get()) { opts.set(v); haptic(); }
    }, { passive: false });
  }
  function drawKnob(el, value, steps) {
    var ang = value / steps * Math.PI * 2 * 0.8;
    el.style.setProperty('--kx', (value * 4.5) + 'px');
    el.style.setProperty('--mx', (50 + Math.sin(ang) * 38) + '%');
    el.style.setProperty('--mo', Math.max(0, Math.cos(ang)).toFixed(2));
  }
  function renderKnobs() {
    drawKnob($('knobVol'), S.vol, S.volMax || 15);
    drawKnob($('knobCh'), S.me.channel - 1, S.me.channels || 16);
  }

  var chT;
  var pendingCh = 0, pendingUntil = 0;
  function setChannel(c) {
    var max = S.me.channels || 16;
    if (c < 1) c = max; if (c > max) c = 1;
    if (c === S.me.channel) return;
    S.me.channel = c;
    renderAll();
    var others = S.roster.filter(function (n) { return n.channel === c; }).length;
    lcdMsg('CANAL ' + pad2(c) + (others ? ' · ' + others + ' AQUÍ' : ''), 1800);
    clearTimeout(chT); pendingCh = c;
    chT = setTimeout(function () { N.setProfile(S.me.name, S.me.color, S.me.channel); pendingUntil = Date.now() + 400; pendingCh = 0; }, 250);
  }
  function setVolume(v) {
    S.vol = v; renderKnobs();
    N.setVolume(v);
    lcdMsg('VOLUMEN ' + '█'.repeat(Math.round(v / S.volMax * 10)) + '░'.repeat(10 - Math.round(v / S.volMax * 10)), 1400);
  }

  /* ---------------------------------------------------------------- hojas */
  var scrim;
  function openSheet(id) {
    closeSheet(true);
    S.sheet = id;
    $(id).classList.add('on'); scrim.classList.add('on');
    if (id === 'sheetRadar') { N.scan(true); radarStart(); renderPeers(); }
    if (id === 'sheetGroup') renderGroup();
    if (id === 'sheetMenu') renderMenu();
  }
  function closeSheet(quiet) {
    if (!S.sheet) return false;
    var id = S.sheet;
    $(id).classList.remove('on'); S.sheet = null;
    if (!quiet) scrim.classList.remove('on');
    if (id === 'sheetRadar') { N.scan(false); radarStop(); }
    if (id === 'sheetMenu') commitName();
    return true;
  }

  /* ---------------------------------------------------------------- radar */
  var radarRaf = 0, radarT0 = 0;
  function hashAngle(id) { var h = 0; for (var i = 0; i < id.length; i++) h = (h * 31 + id.charCodeAt(i)) >>> 0; return (h % 3600) / 3600 * Math.PI * 2; }
  function radarStart() { radarT0 = performance.now(); if (!radarRaf) radarRaf = requestAnimationFrame(radarFrame); }
  function radarStop() { cancelAnimationFrame(radarRaf); radarRaf = 0; }
  function radarFrame(t) {
    radarRaf = requestAnimationFrame(radarFrame);
    var c = $('radar'), x = c.getContext('2d'), W = c.width, R = W / 2;
    x.clearRect(0, 0, W, W);
    x.save(); x.translate(R, R);
    // anillos y cruz
    x.strokeStyle = 'rgba(90,255,150,.18)'; x.lineWidth = 2;
    for (var r = 1; r <= 4; r++) { x.beginPath(); x.arc(0, 0, R * r / 4.3, 0, 7); x.stroke(); }
    x.beginPath(); x.moveTo(-R, 0); x.lineTo(R, 0); x.moveTo(0, -R); x.lineTo(0, R); x.stroke();
    // barrido
    var a = ((t - radarT0) / 2600 * Math.PI * 2) % (Math.PI * 2);
    var g = x.createConicGradient ? x.createConicGradient(a - 1.2, 0, 0) : null;
    if (g) {
      g.addColorStop(0, 'rgba(80,255,140,0)'); g.addColorStop(0.19, 'rgba(80,255,140,.28)'); g.addColorStop(0.191, 'rgba(80,255,140,0)');
      x.fillStyle = g; x.beginPath(); x.arc(0, 0, R, 0, 7); x.fill();
    }
    x.strokeStyle = 'rgba(140,255,180,.85)'; x.lineWidth = 3;
    x.beginPath(); x.moveTo(0, 0); x.lineTo(Math.cos(a) * R, Math.sin(a) * R); x.stroke();
    // yo
    x.fillStyle = PALETTE[S.me.color][1];
    x.beginPath(); x.arc(0, 0, 13, 0, 7); x.fill();
    x.strokeStyle = '#fff'; x.lineWidth = 3; x.stroke();
    // compañeros
    x.font = 'bold 22px Roboto, sans-serif'; x.textAlign = 'center';
    var placed = [];
    nearPeers().forEach(function (p) {
      var wf = isWifi(p);
      var ang = hashAngle(p.id), dist = wf ? 0.34 + (hashAngle(p.id + 'w') / (Math.PI * 2)) * 0.4 : Math.max(0.2, Math.min(0.92, (-(p.rssi || -80) - 38) / 62));
      var px = Math.cos(ang) * R * dist, py = Math.sin(ang) * R * dist;
      for (var k = 0; k < 8 && placed.some(function (q) { return Math.abs(q[0] - px) < 90 && Math.abs(q[1] - py) < 64; }); k++) {
        ang += 0.55; px = Math.cos(ang) * R * dist; py = Math.sin(ang) * R * dist; // que no se pisen los nombres
      }
      placed.push([px, py]);
      var diff = ((a - ang) % (Math.PI * 2) + Math.PI * 2) % (Math.PI * 2);
      var glow = Math.max(0, 1 - diff / 2.2);
      x.globalAlpha = 0.45 + glow * 0.55;
      x.fillStyle = PALETTE[p.color] ? PALETTE[p.color][1] : '#fff';
      x.beginPath(); x.arc(px, py, 10 + glow * 5, 0, 7); x.fill();
      if (p.direct || p.mesh) { x.strokeStyle = '#7fe8aa'; x.lineWidth = 4; x.beginPath(); x.arc(px, py, 19, 0, 7); x.stroke(); }
      if (p.connecting) { x.strokeStyle = '#ffc845'; x.lineWidth = 4; x.beginPath(); x.arc(px, py, 19, t / 200, t / 200 + 4); x.stroke(); }
      x.globalAlpha = 1;
      x.fillStyle = 'rgba(220,255,230,.95)';
      x.fillText(p.name || '¿?', px, py - 26);
      if (wf) { x.font = 'bold 16px Roboto, sans-serif'; x.fillStyle = '#8fd3ff'; x.fillText('WI-FI', px, py + 38); x.font = 'bold 22px Roboto, sans-serif'; }
    });
    x.restore();
  }

  /* ---------------------------------------------------------------- listas */
  function peerButton(p) {
    if (p.connecting) return '<button class="btn sm" disabled><span class="spin"></span> Conectando</button>';
    if (p.direct) return '<button class="btn sm ok" data-disc="' + p.id + '">Conectado ✓</button>';
    if (p.mesh) return '<button class="btn sm" data-conn="' + esc(p.key) + '">En el grupo · Directo</button>';
    return '<button class="btn sm primary" data-conn="' + esc(p.key) + '">Conectar</button>';
  }
  function sigHtml(n) { var h = '<span class="sig">'; for (var i = 0; i < 4; i++) h += '<i class="' + (i < n ? 'on' : '') + '"></i>'; return h + '</span>'; }
  function renderPeers() {
    if (S.sheet !== 'sheetRadar') return;
    var ble = nearPeers();
    var bonded = S.peers.filter(function (p) { return p.transport === 'bt'; });
    ble.sort(function (a, b) { return (b.channel === S.me.channel) - (a.channel === S.me.channel) || isWifi(b) - isWifi(a) || b.rssi - a.rssi; });
    var nw = ble.filter(isWifi).length;
    $('radarSub').textContent = ble.length ? ble.length + (ble.length === 1 ? ' walkie cerca' : ' walkies cerca') + (nw ? ' · ' + nw + ' por Wi-Fi' : '') : 'Buscando walkies cercanos…';
    $('caCh').textContent = S.me.channel;
    var pending = ble.filter(function (p) { return p.channel === S.me.channel && !p.direct && !p.mesh; }).length;
    $('connectAll').disabled = !pending;
    $('peerList').innerHTML = ble.length ? ble.map(function (p) {
      var same = p.channel === S.me.channel;
      return '<li>' + walkieSvg(p.color) + '<div class="who"><b>' + esc(p.name || 'Walkie') + '</b><small>' +
        '<span class="tag' + (same ? ' me' : '') + '">' + (same ? 'Tu canal' : 'Canal ' + p.channel) + '</span>' + (isWifi(p) ? '<span class="tag wifi">Wi-Fi</span>' : distance(p.rssi)) + '</small></div>' +
        sigHtml(isWifi(p) ? 4 : bars(p.rssi)) + peerButton(p) + '</li>';
    }).join('') : '<li class="empty">Pide a tus compañeros que abran BlueTalkie cerca de ti o en tu misma Wi-Fi</li>';
    $('bondedTitle').style.display = $('bondedHint').style.display = '';
    $('bondedList').innerHTML = bonded.length ? bonded.map(function (p) {
      return '<li>' + walkieSvg(5) + '<div class="who"><b>' + esc(p.name) + '</b><small>Emparejado · Bluetooth clásico</small></div>' +
        (p.connecting ? '<button class="btn sm" disabled><span class="spin"></span></button>' : '<button class="btn sm" data-conn="' + esc(p.key) + '">Probar</button>') + '</li>';
    }).join('') : '<li class="empty">Ningún móvil emparejado</li>';
  }
  function renderGroup() {
    var badge = $('badge'), members = myChannelMembers();
    badge.textContent = members.length; badge.classList.toggle('on', members.length > 0);
    if (S.sheet !== 'sheetGroup') return;
    $('groupSub').textContent = S.roster.length ? members.length + ' en tu canal · ' + S.roster.length + ' en total' : 'Nadie conectado todavía';
    var talking = {}; S.talking.forEach(function (t) { talking[t.id] = 1; });
    var rows = '<li>' + walkieSvg(S.me.color) + '<div class="who"><b>' + esc(S.me.name) + '</b><small><span class="tag me">Tú</span>Canal ' + S.me.channel + '</small></div></li>';
    var list = S.roster.slice().sort(function (a, b) { return (b.channel === S.me.channel) - (a.channel === S.me.channel) || (b.direct - a.direct); });
    rows += list.map(function (n) {
      var same = n.channel === S.me.channel;
      return '<li>' + walkieSvg(n.color) + '<div class="who"><b>' + esc(n.name || 'Walkie') + '</b><small>' +
        (talking[n.id] || n.talking ? '<span class="tag talk">Hablando</span>' : '') +
        '<span class="tag' + (same ? ' live' : '') + '">' + (same ? 'Tu canal' : 'Canal ' + n.channel) + '</span>' +
        (n.direct ? 'Directo' + (n.via ? ' · ' + viaText(n.via) : '') : 'Por relevo') + '</small></div>' +
        (n.direct ? '<button class="btn sm danger" data-disc="' + n.id + '">Desconectar</button>' : '') + '</li>';
    }).join('');
    if (!S.roster.length) rows += '<li class="empty">Abre el radar y toca “Conectar” en un compañero</li>';
    $('groupList').innerHTML = rows;
  }
  function renderMenu() {
    if (S.sheet !== 'sheetMenu') return;
    var inp = $('inName'); if (document.activeElement !== inp) inp.value = S.me.name;
    $('swatches').innerHTML = PALETTE.map(function (p, i) {
      return '<button class="sw' + (i === S.me.color ? ' on' : '') + '" data-color="' + i + '">' + walkieSvg(i) + '<small>' + p[0] + '</small></button>';
    }).join('');
    var busy = {}; S.roster.forEach(function (n) { busy[n.channel] = 1; });
    var h = ''; for (var c = 1; c <= (S.me.channels || 16); c++) h += '<button class="' + (c === S.me.channel ? 'on ' : '') + (busy[c] ? 'busy' : '') + '" data-ch="' + c + '">' + c + '<i></i></button>';
    $('chGrid').innerHTML = h;
    renderUpdate();
    $('oFx').checked = S.me.radioFx; $('oRog').checked = S.me.roger; $('oVib').checked = S.me.vibrate; $('oAuto').checked = S.me.autoJoin;
  }
  function commitName() {
    var v = $('inName').value.trim();
    if (v && v !== S.me.name) { S.me.name = v; N.setProfile(v, S.me.color, S.me.channel); renderAll(); }
  }
  function sendOptions() { N.setOptions($('oFx').checked, $('oRog').checked, $('oAuto').checked, $('oVib').checked); }

  /* ---------------------------------------------------------------- actualización */
  function mb(n) { return n ? (n / 1048576).toFixed(1).replace('.', ',') + ' MB' : ''; }
  function renderUpdate() {
    var u = S.upd, st = u.state, lat = String(u.latest || '').replace(/^v/i, '');
    $('badgeMenu').classList.toggle('on', !!u.has);
    if (S.sheet !== 'sheetMenu') return;
    $('verLabel').textContent = 'BlueTalkie ' + (u.current || '');
    var chk = $('updCheck');
    chk.disabled = st === 'checking' || st === 'downloading' || st === 'installing';
    chk.innerHTML = st === 'checking' ? '<span class="spin"></span> Buscando…' : 'Buscar actualizaciones';
    var card = $('updCard'), show = u.has || st === 'downloading' || st === 'ready' || st === 'permission' || st === 'installing';
    card.classList.toggle('on', !!show);
    if (!show) return;
    var btn = $('updBtn'), bar = $('updBar'), sub = [mb(u.size), 'con Wi-Fi o datos'].filter(Boolean).join(' · ');
    $('updTitle').textContent = 'Nueva versión ' + lat;
    $('updNotes').textContent = st === 'available' ? cleanNotes(u.notes) : '';
    bar.classList.toggle('on', st === 'downloading' || st === 'ready' || st === 'installing');
    $('updFill').style.width = (st === 'downloading' ? u.progress : 100) + '%';
    btn.disabled = st === 'downloading' || st === 'installing';
    if (st === 'downloading') { btn.innerHTML = '<span class="spin"></span> Descargando ' + (u.progress || 0) + ' %'; sub = 'No cierres la app'; }
    else if (st === 'installing') { btn.innerHTML = '<span class="spin"></span> Abriendo instalador…'; sub = 'Pulsa “Actualizar” o “Instalar” en la ventana de Android'; }
    else if (st === 'ready') { btn.textContent = 'Instalar'; sub = 'Descargada y comprobada'; }
    else if (st === 'permission') { btn.textContent = 'Dar permiso e instalar'; sub = 'Activa “Permitir de esta fuente” para BlueTalkie y vuelve'; }
    else if (S.me.desktop) { btn.textContent = 'Descargar'; sub = 'se abre la página de descarga'; }
    else btn.textContent = 'Actualizar ahora';
    $('updSub').textContent = 'Tienes la ' + (u.current || '') + ' · ' + sub;
  }
  function cleanNotes(t) {
    return String(t || '').split(/\r?\n/).filter(function (l) { return /^\s*[-*]\s/.test(l); })
      .map(function (l) { return '• ' + l.replace(/^\s*[-*]\s+/, ''); }).slice(0, 4).join('\n');
  }
  function onUpdate(d) {
    var prev = S.upd; S.upd = d;
    if (d.has && !prev.has && prev.current) { toast('Hay una versión nueva de BlueTalkie: ' + String(d.latest).replace(/^v/i, '')); }
    if (d.state === 'none' && prev.state === 'checking') toast('Tienes la última versión (' + d.current + ')');
    if ((d.state === 'error' || d.state === 'offline' || d.state === 'ready' || d.state === 'available') && d.error && d.error !== prev.error) toast(d.error);
    renderUpdate(); renderLcd();
  }

  /* ---------------------------------------------------------------- puerta */
  function gateOk() { return S.perms.ok && ((S.me.btAvailable && S.me.btOn) || !!S.me.wifi); }
  function renderGate() {
    var g = $('gate'), title, text, btn, alt;
    if (!S.perms.ok) { title = 'Enciende tu walkie'; text = 'BlueTalkie necesita Bluetooth para encontrar a tus compañeros cercanos y el micrófono para hablar. No necesita Internet ni guarda nada fuera del móvil.'; btn = 'Dar permisos'; alt = 'Abrir ajustes de la app'; }
    else if (S.me.desktop) { title = 'Sin red local'; text = 'Conecta este PC a la misma Wi-Fi o red que tus compañeros (vale la zona Wi-Fi de un móvil). En cuanto haya red, BlueTalkie los busca solo.'; btn = null; alt = 'Abrir ajustes de red'; }
    else if (!S.me.btAvailable) { title = 'Sin Bluetooth'; text = 'Este móvil no tiene Bluetooth compatible.'; btn = null; alt = null; }
    else if (!S.me.btOn) { title = 'Bluetooth apagado'; text = 'Enciende el Bluetooth para hablar con los walkies cercanos, o conéctate a la misma Wi-Fi que tus compañeros (vale la zona Wi-Fi de un móvil).'; btn = 'Encender Bluetooth'; alt = 'Abrir ajustes de Bluetooth'; }
    var show = !gateOk() && S.gotState;
    g.classList.toggle('on', show);
    if (!show) return;
    $('gateTitle').textContent = title; $('gateText').textContent = text;
    $('gateBtn').style.display = btn ? '' : 'none'; $('gateBtn').textContent = btn || '';
    $('gateAlt').style.display = alt ? '' : 'none'; $('gateAlt').textContent = alt || '';
  }

  function renderAll() {
    applyColor(S.me.color);
    renderLcd(); renderLed(); renderKnobs(); renderGroup(); renderPeers(); renderMenu(); renderGate();
  }

  /* ---------------------------------------------------------------- eventos nativos */
  var BT = window.BT = {
    onNative: function (type, d) {
      switch (type) {
        case 'state': {
          var wasPtt = S.me.ptt;
          var keepCh = pendingCh || (Date.now() < pendingUntil && d.channel !== S.me.channel ? S.me.channel : 0);
          for (var k in d) S.me[k] = d[k];
          if (keepCh) S.me.channel = keepCh; // cambio de canal aún en camino hacia la radio
          if (pttHeld && !d.ptt && wasPtt) { $('ptt').classList.remove('down'); pttHeld = false; } // corte por límite de tiempo
          S.gotState = true;
          renderAll(); break;
        }
        case 'perms': S.perms = d; renderGate(); break;
        case 'update': onUpdate(d); break;
        case 'peers': S.peers = d.list || []; renderPeers(); break;
        case 'roster': S.roster = d.list || []; renderGroup(); renderLcd(); if (S.sheet === 'sheetMenu') renderMenu(); break;
        case 'rx': {
          var before = S.talking.length;
          S.talking = d.talking || [];
          if (S.talking.length && !before) wake(4000);
          renderLcd(); renderLed(); renderGroup(); break;
        }
        case 'level': S.tx = d.tx || 0; S.rx = d.rx || 0; renderLevels(); break;
        case 'volume': S.vol = d.v; S.volMax = d.max || 15; renderKnobs(); break;
        case 'warn': toast(d.text); lcdMsg(String(d.text).toUpperCase().slice(0, 40), 3000); break;
        case 'call': {
          callUntil = Date.now() + 2600;
          $('callFrom').textContent = d.name || 'Alguien';
          $('callfx').classList.add('on');
          lcdMsg('LLAMADA DE ' + String(d.name || '').toUpperCase(), 3000);
          renderLed();
          setTimeout(function () { $('callfx').classList.remove('on'); renderLed(); }, 2600);
          break;
        }
      }
    },
    back: function () { return closeSheet(); },
    state: S
  };

  /* ---------------------------------------------------------------- arranque */
  function delegate(root, attr, fn) {
    root.addEventListener('click', function (e) {
      var el = e.target.closest('[' + attr + ']');
      if (el && root.contains(el)) fn(el.getAttribute(attr), el);
    });
  }

  function init() {
    fit(); buildSeg(); buildVu();
    scrim = document.createElement('div'); scrim.id = 'scrim'; document.body.appendChild(scrim);
    scrim.addEventListener('click', function () { closeSheet(); });
    [].forEach.call(document.querySelectorAll('[data-close]'), function (b) { b.addEventListener('click', function () { closeSheet(); }); });

    setupPtt();
    knob($('knobVol'), { px: 12, min: 0, max: function () { return S.volMax; }, get: function () { return S.vol; }, set: setVolume });
    knob($('knobCh'), { px: 24, min: 1, max: function () { return S.me.channels || 16; }, get: function () { return S.me.channel; }, set: setChannel,
      tap: function () { setChannel(S.me.channel + 1); haptic(); } });
    $('chUp').addEventListener('click', function () { haptic(); setChannel(S.me.channel + 1); });
    $('chDown').addEventListener('click', function () { haptic(); setChannel(S.me.channel - 1); });

    var lastCall = 0;
    $('kCall').addEventListener('click', function () {
      haptic();
      if (Date.now() - lastCall < 3000) return;
      lastCall = Date.now();
      if (!myChannelMembers().length) { toast('No hay nadie en tu canal para llamar'); return; }
      N.call(); callUntil = Date.now() + 1500; renderLed(); lcdMsg('LLAMANDO AL CANAL ' + pad2(S.me.channel), 2000);
      $('kCall').classList.add('ring'); setTimeout(function () { $('kCall').classList.remove('ring'); renderLed(); }, 1500);
    });
    $('kRadar').addEventListener('click', function () { haptic(); openSheet('sheetRadar'); });
    $('kGroup').addEventListener('click', function () { haptic(); openSheet('sheetGroup'); });
    $('kMenu').addEventListener('click', function () { haptic(); openSheet('sheetMenu'); });
    $('toRadar').addEventListener('click', function () { openSheet('sheetRadar'); });

    delegate(document.body, 'data-conn', function (key) { haptic(); N.connect(key); });
    delegate(document.body, 'data-disc', function (id, el) {
      if (el.dataset.confirm) { N.disconnect(id); toast('Desconectado'); return; }
      el.dataset.confirm = '1'; el.textContent = '¿Desconectar?'; el.classList.add('danger');
      setTimeout(function () { if (el.isConnected) { delete el.dataset.confirm; renderGroup(); renderPeers(); } }, 2500);
    });
    $('connectAll').addEventListener('click', function () {
      haptic(); var n = N.connectAll();
      toast(n ? 'Conectando con ' + n + (n === 1 ? ' walkie' : ' walkies') + '…' : 'Ya estás con todos los de tu canal');
    });
    $('btSettings').addEventListener('click', function () { N.openBluetoothSettings(); });
    $('mBt').addEventListener('click', function () { N.openBluetoothSettings(); });
    $('updCheck').addEventListener('click', function () { haptic(); if (N.checkUpdate) N.checkUpdate(); });
    $('updBtn').addEventListener('click', function () { haptic(); if (N.startUpdate) N.startUpdate(); });
    $('mOff').addEventListener('click', function (e) {
      var b = e.currentTarget;
      if (!b.dataset.confirm) { b.dataset.confirm = '1'; b.lastChild.textContent = ' ¿Seguro? Toca otra vez'; return; }
      N.powerOff();
    });
    delegate($('swatches'), 'data-color', function (c) { S.me.color = +c; haptic(); N.setProfile(S.me.name, S.me.color, S.me.channel); renderAll(); });
    delegate($('chGrid'), 'data-ch', function (c) { haptic(); setChannel(+c); renderMenu(); });
    ['oFx', 'oRog', 'oVib', 'oAuto'].forEach(function (id) { $(id).addEventListener('change', sendOptions); });
    $('inName').addEventListener('change', commitName);
    $('inName').addEventListener('keydown', function (e) { if (e.key === 'Enter') { e.target.blur(); commitName(); } });

    $('gateBtn').addEventListener('click', function () { if (!S.perms.ok) N.requestPerms(); else N.enableBluetooth(); });
    $('gateAlt').addEventListener('click', function () { if (!S.perms.ok) N.openAppSettings(); else N.openBluetoothSettings(); });

    document.addEventListener('contextmenu', function (e) { if (e.target.tagName !== 'INPUT') e.preventDefault(); });
    setInterval(clock, 15000); clock(); battery();
    setInterval(function () { renderLcd(); renderLed(); }, 500);

    try { S.perms = JSON.parse(N.perms()); } catch (e) {}
    try { if (N.updateInfo) S.upd = JSON.parse(N.updateInfo()); } catch (e) {}
    renderAll();
    N.hello();
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', init); else init();
})();
