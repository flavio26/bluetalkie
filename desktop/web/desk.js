/* BlueTalkie PC — puente window.Native sobre el servidor local (POST /api/<método>, eventos por SSE). */
(function () {
  'use strict';
  var T = new URLSearchParams(location.search).get('t') || '';
  document.documentElement.classList.add('desk');

  var chain = Promise.resolve();
  function body(args) { return JSON.stringify(Array.prototype.slice.call(args || [])); }
  /* llamadas sin respuesta: en orden (p. ej. PTT abajo y luego arriba) y sin bloquear la interfaz */
  function fire(m, args) {
    var b = body(args);
    chain = chain.then(function () {
      return fetch('api/' + m, { method: 'POST', headers: { 'X-BT-Token': T, 'Content-Type': 'application/json' }, body: b }).catch(function () {});
    });
  }
  /* llamadas que devuelven algo (perms, updateInfo, connectAll): síncronas, como en Android */
  function sync(m, args) {
    try {
      var x = new XMLHttpRequest();
      x.open('POST', 'api/' + m, false);
      x.setRequestHeader('X-BT-Token', T);
      x.setRequestHeader('Content-Type', 'application/json');
      x.send(body(args));
      return x.status === 200 ? JSON.parse(x.responseText) : null;
    } catch (e) { return null; }
  }

  var ready = false, helloWanted = false, queue = [];
  function deliver(t, d) {
    if (window.BT && window.BT.onNative) { while (queue.length) { var q = queue.shift(); window.BT.onNative(q[0], q[1]); } window.BT.onNative(t, d); }
    else queue.push([t, d]);
  }
  var es = new EventSource('events?t=' + encodeURIComponent(T));
  es.onmessage = function (e) {
    var m; try { m = JSON.parse(e.data); } catch (x) { return; }
    if (m.t === '_ready') {
      // conectado (o reconectado): pedir el estado completo
      var first = !ready; ready = true;
      if (helloWanted || !first) { helloWanted = false; fire('hello'); }
      return;
    }
    deliver(m.t, m.d);
  };

  var names = ['requestPerms', 'openAppSettings', 'enableBluetooth', 'openBluetoothSettings', 'checkUpdate', 'startUpdate',
    'setProfile', 'setOptions', 'scan', 'connect', 'disconnect', 'ptt', 'call', 'setVolume', 'powerOff'];
  var N = {};
  names.forEach(function (n) { N[n] = function () { fire(n, arguments); }; });
  N.perms = function () { return sync('perms') || '{"ok":true}'; };
  N.updateInfo = function () { return sync('updateInfo') || '{}'; };
  N.connectAll = function () { return sync('connectAll') || 0; };
  N.haptic = function () {};
  N.hello = function () { if (ready) fire('hello'); else helloWanted = true; };
  window.Native = N;

  /* soltar el PTT si la ventana pierde el foco con la barra espaciadora pulsada */
  window.addEventListener('blur', function () {
    window.dispatchEvent(new KeyboardEvent('keyup', { code: 'Space', key: ' ' }));
  });

  /* textos de móvil -> PC */
  function texts() {
    function set(sel, txt) { var el = document.querySelector(sel); if (el) el.textContent = txt; }
    set('.brand .model', 'BT-16 · 16 CANALES · WI-FI · PC');
    set('#sheetRadar h3', 'En tu red');
    set('#radarSub', 'Buscando walkies en tu red…');
    set('.about', 'Voz por la misma red (Wi-Fi o cable, vale la zona Wi-Fi de un móvil) con los móviles BlueTalkie, sin Internet ni cuentas. Barra espaciadora: mantener para hablar. Solo usa Internet para buscar actualizaciones.');
    set('#updBtn', 'Descargar');
  }
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', texts); else texts();
})();
