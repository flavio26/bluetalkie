/* BlueTalkie — Native simulado para probar la interfaz en un navegador (no se empaqueta en el APK). */
(function () {
  'use strict';
  var q = new URLSearchParams(location.search);
  function emit(t, d) { setTimeout(function () { if (window.BT) window.BT.onNative(t, JSON.parse(JSON.stringify(d))); }, 0); }
  var me = { id: 'a1b2c3d4', name: 'Flavio', color: 0, channel: 1, ptt: false, btAvailable: true, btOn: q.get('bt') !== 'off',
    advertising: true, scanning: false, links: 0, radioFx: true, roger: true, autoJoin: false, vibrate: true, channels: 16, error: '' };
  var peers = [
    { key: 'ble:11', id: '1111aaaa', name: 'Marta', color: 3, channel: 1, rssi: -58, transport: 'ble' },
    { key: 'ble:22', id: '2222bbbb', name: 'Javi', color: 2, channel: 1, rssi: -71, transport: 'ble' },
    { key: 'ble:33', id: '3333cccc', name: 'Lucía', color: 6, channel: 1, rssi: -83, transport: 'ble' },
    { key: 'ble:44', id: '4444dddd', name: 'Dock 3', color: 4, channel: 5, rssi: -66, transport: 'ble' },
    { key: 'bt:55', id: '0', name: 'Galaxy A54', color: 5, channel: 0, rssi: 0, transport: 'bt', bonded: true }
  ].map(function (p) { p.connecting = false; p.direct = false; p.mesh = false; p.fav = false; p.ago = 1; p.bonded = !!p.bonded; return p; });
  var relay = { id: '6666eeee', name: 'Pedro', color: 1, channel: 1 }; // llega por relevo cuando conectas con Javi
  var talking = [], vol = 9;

  function roster() {
    var l = [];
    peers.forEach(function (p) { if (p.direct) l.push({ id: p.id, name: p.name, color: p.color, channel: p.channel, direct: true }); });
    if (peers[1].direct) l.push({ id: relay.id, name: relay.name, color: relay.color, channel: relay.channel, direct: false });
    l.forEach(function (n) { n.talking = talking.some(function (t) { return t.id === n.id; }); });
    peers.forEach(function (p) { p.mesh = l.some(function (n) { return n.id === p.id; }); });
    return l;
  }
  function pushState() { me.links = peers.filter(function (p) { return p.direct; }).length; emit('state', me); }
  function pushAll() { var r = roster(); pushState(); emit('peers', { list: peers }); emit('roster', { list: r }); emit('rx', { talking: talking }); }

  function connect(key, quick) {
    var p = peers.filter(function (x) { return x.key === key; })[0]; if (!p || p.direct) return;
    if (p.transport === 'bt') { p.connecting = true; pushAll(); setTimeout(function () { p.connecting = false; pushAll(); emit('warn', { text: 'Galaxy A54 no tiene BlueTalkie abierto' }); }, 1500); return; }
    p.connecting = true; pushAll();
    setTimeout(function () { p.connecting = false; p.direct = true; pushAll(); emit('warn', { text: p.name + ' se ha unido' }); }, quick ? 0 : 1200);
  }
  function talk(who, ms) {
    talking = [{ id: who.id, name: who.name, color: who.color, since: Date.now() }]; pushAll();
    var t0 = Date.now(), iv = setInterval(function () {
      var k = (Date.now() - t0) / 1000;
      emit('level', { tx: 0, rx: Math.round(100 * Math.max(0, Math.min(1, 0.45 + 0.4 * Math.sin(k * 9) * Math.sin(k * 2.3) + Math.random() * 0.2))) });
    }, 80);
    setTimeout(function () { clearInterval(iv); talking = []; emit('level', { tx: 0, rx: 0 }); pushAll(); }, ms);
  }
  var txIv = null;

  window.Native = {
    perms: function () { return JSON.stringify(q.get('perms') === 'no' ? { ok: false, missing: ['mic', 'bt'] } : { ok: true }); },
    requestPerms: function () { emit('perms', { ok: true }); },
    openAppSettings: function () {}, openBluetoothSettings: function () {},
    enableBluetooth: function () { me.btOn = true; pushState(); },
    hello: function () {
      pushAll(); emit('volume', { v: vol, max: 15 });
      var sc = q.get('scene');
      if (sc === 'group' || sc === 'rx' || sc === 'radar2') { connect('ble:11', true); connect('ble:22', true); }
      if (sc === 'rx') setTimeout(function () { talk(peers[0], 600000); }, 50);
    },
    setProfile: function (n, c, ch) { me.name = n; me.color = c; me.channel = ch; pushAll(); },
    setOptions: function (fx, rog, auto, vib) { me.radioFx = fx; me.roger = rog; me.autoJoin = auto; me.vibrate = vib; pushState(); },
    scan: function (on) {
      me.scanning = on; pushState();
      if (on) peers.forEach(function (p) { p.rssi += Math.round(Math.random() * 6 - 3); p.rssi = Math.max(-95, Math.min(-45, p.rssi)) || p.rssi; });
      emit('peers', { list: peers });
    },
    connect: function (k) { connect(k); },
    connectAll: function () { peers.forEach(function (p) { if (p.transport === 'ble' && p.channel === me.channel && !p.direct) connect(p.key); }); },
    disconnect: function (id) { peers.forEach(function (p) { if (p.id === id) p.direct = false; }); pushAll(); },
    ptt: function (on) {
      me.ptt = on; pushState(); clearInterval(txIv);
      if (on) txIv = setInterval(function () { emit('level', { tx: Math.round(30 + Math.random() * 60), rx: 0 }); }, 80);
      else { emit('level', { tx: 0, rx: 0 }); if (peers[0].direct && q.get('reply') !== 'no') setTimeout(function () { talk(peers[0], 2500); }, 700); }
    },
    call: function () { if (peers[1].direct) setTimeout(function () { emit('call', { name: 'Javi' }); }, 2200); },
    setVolume: function (v) { vol = v; emit('volume', { v: v, max: 15 }); },
    haptic: function () {}, powerOff: function () { document.body.style.filter = 'brightness(.2)'; }
  };
  window.MOCK = { talk: function (i, ms) { talk(peers[i] || relay, ms || 3000); }, call: function (n) { emit('call', { name: n || 'Marta' }); }, peers: peers, emit: emit };
})();
