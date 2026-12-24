package com.flavio26.bluetalkie;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Bluetooth sin emparejar:
 *  - Anuncio BLE con datos de fabricante "BT" + PSM + id de nodo + canal + color (y el nombre
 *    en la respuesta de escaneo): así solo aparecen en la lista los móviles con BlueTalkie.
 *  - Canal de datos L2CAP CoC inseguro (Android 10+) hacia el PSM anunciado.
 *  - Respaldo RFCOMM inseguro con UUID propio para móviles ya emparejados.
 */
@SuppressLint("MissingPermission")
final class BtTransport implements SocketLink.Owner {

    interface Callback {
        void onLinkUp(SocketLink l);
        void onLinkFrame(SocketLink l, byte[] f);
        void onLinkDown(SocketLink l);
        void onPeersChanged();
        void onTransportError(String msg);
    }

    static final UUID SERVICE = UUID.fromString("b7e1a7c2-2f4d-4c8e-9b1e-7a1c0ffee042");
    static final int MANUF = 0xFFFF, MANUF_NAME = 0xFFFE;
    static final byte M0 = 'B', M1 = 'T', VERSION = 1;

    static final class Peer {
        String key; BluetoothDevice dev; int nodeId; String name = ""; int color, channel, psm, rssi;
        long seen; boolean bonded, connecting; String transport;
        String ip; int port; volatile long ipSeen, failUntil; // solo Wi-Fi
    }

    private final Context ctx;
    private final Callback cb;
    private final BluetoothAdapter adapter;
    private final Map<String, Peer> peers = Collections.synchronizedMap(new LinkedHashMap<String, Peer>());
    private final List<SocketLink> links = Collections.synchronizedList(new ArrayList<SocketLink>());
    private BluetoothServerSocket l2capServer, rfcommServer;
    private volatile boolean running;
    private int psm = -1;
    private int nodeId, channel = 1, color;
    private String name = "";
    private BluetoothLeAdvertiser advertiser;
    private BluetoothLeScanner scanner;
    private boolean advertising, scanning, fastScan;
    String lastError = "";

    BtTransport(Context ctx, Callback cb) {
        this.ctx = ctx; this.cb = cb;
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = bm == null ? null : bm.getAdapter();
    }

    boolean available() { return adapter != null; }
    boolean enabled() { try { return adapter != null && adapter.isEnabled(); } catch (Throwable e) { return false; } }
    boolean isAdvertising() { return advertising; }
    boolean isScanning() { return scanning; }
    int psm() { return psm; }

    void setProfile(int nodeId, String name, int color, int channel) {
        this.nodeId = nodeId; this.name = name == null ? "" : name; this.color = color; this.channel = channel;
        if (running) { stopAdvertising(); startAdvertising(); }
    }

    synchronized void start() {
        if (running || !enabled()) return;
        running = true;
        try {
            l2capServer = adapter.listenUsingInsecureL2capChannel();
            psm = l2capServer.getPsm();
            acceptLoop(l2capServer, "ble");
        } catch (Throwable e) { error("No se pudo abrir el canal BLE: " + e.getMessage()); }
        try {
            rfcommServer = adapter.listenUsingInsecureRfcommWithServiceRecord("BlueTalkie", SERVICE);
            acceptLoop(rfcommServer, "bt");
        } catch (Throwable e) { error("No se pudo abrir el canal clásico: " + e.getMessage()); }
        startAdvertising();
        scan(false);
        loadBonded();
    }

    synchronized void stop() {
        running = false;
        stopAdvertising();
        stopScan();
        try { if (l2capServer != null) l2capServer.close(); } catch (Throwable ignored) {}
        try { if (rfcommServer != null) rfcommServer.close(); } catch (Throwable ignored) {}
        l2capServer = rfcommServer = null; psm = -1;
        List<SocketLink> copy;
        synchronized (links) { copy = new ArrayList<SocketLink>(links); }
        for (SocketLink l : copy) l.close();
    }

    private void acceptLoop(final BluetoothServerSocket server, final String transport) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                while (running) {
                    try {
                        BluetoothSocket s = server.accept();
                        if (s != null) attach(s, false, transport);
                    } catch (Throwable e) {
                        if (!running) return;
                        try { Thread.sleep(500); } catch (InterruptedException ie) { return; }
                    }
                }
            }
        }, "bt-accept-" + transport);
        t.setDaemon(true);
        t.start();
    }

    private void attach(BluetoothSocket s, boolean outgoing, String transport) {
        String addr = "?";
        try { addr = s.getRemoteDevice().getAddress(); } catch (Throwable ignored) {}
        SocketLink l;
        try { l = new SocketLink(s.getInputStream(), s.getOutputStream(), s, addr, outgoing, transport, this); }
        catch (Throwable e) { try { s.close(); } catch (Throwable ignored) {} return; }
        links.add(l);
        l.start();
        cb.onLinkUp(l);
    }

    // ------------------------------------------------------------ anuncio BLE
    private final AdvertiseCallback advCb = new AdvertiseCallback() {
        @Override public void onStartSuccess(AdvertiseSettings s) { advertising = true; cb.onPeersChanged(); }
        @Override public void onStartFailure(int code) {
            advertising = false;
            String why = code == ADVERTISE_FAILED_FEATURE_UNSUPPORTED ? "este móvil no puede anunciarse por BLE (otros sí pueden conectarse a ti si os emparejáis)"
                    : code == ADVERTISE_FAILED_DATA_TOO_LARGE ? "anuncio demasiado grande"
                    : code == ADVERTISE_FAILED_TOO_MANY_ADVERTISERS ? "demasiadas apps anunciándose por Bluetooth"
                    : code == ADVERTISE_FAILED_ALREADY_STARTED ? null : "error de anuncio " + code;
            if (why != null) error("Visibilidad: " + why);
            cb.onPeersChanged();
        }
    };

    static byte[] advPayload(int psm, int nodeId, int channel, int color) {
        return new byte[] { M0, M1, VERSION, (byte) (psm >> 8), (byte) psm,
            (byte) (nodeId >> 24), (byte) (nodeId >> 16), (byte) (nodeId >> 8), (byte) nodeId,
            (byte) channel, (byte) color };
    }

    private void startAdvertising() {
        if (!running || psm < 0) return;
        try {
            advertiser = adapter.getBluetoothLeAdvertiser();
            if (advertiser == null) { error("Visibilidad: este móvil no anuncia por BLE"); return; }
            AdvertiseSettings set = new AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                    .setConnectable(true).setTimeout(0).build();
            AdvertiseData data = new AdvertiseData.Builder()
                    .setIncludeDeviceName(false).setIncludeTxPowerLevel(false)
                    .addManufacturerData(MANUF, advPayload(psm, nodeId, channel, color)).build();
            AdvertiseData resp = new AdvertiseData.Builder()
                    .setIncludeDeviceName(false).setIncludeTxPowerLevel(false)
                    .addManufacturerData(MANUF_NAME, Proto.clip(name, 22)).build();
            advertiser.startAdvertising(set, data, resp, advCb);
        } catch (Throwable e) { error("Visibilidad: " + e.getMessage()); }
    }

    private void stopAdvertising() {
        try { if (advertiser != null) advertiser.stopAdvertising(advCb); } catch (Throwable ignored) {}
        advertising = false;
    }

    // ------------------------------------------------------------ escaneo BLE
    private final ScanCallback scanCb = new ScanCallback() {
        @Override public void onScanResult(int type, ScanResult r) { onResult(r); }
        @Override public void onBatchScanResults(List<ScanResult> rs) { for (ScanResult r : rs) onResult(r); }
        @Override public void onScanFailed(int code) {
            scanning = false;
            if (code != SCAN_FAILED_ALREADY_STARTED) error("Búsqueda: error " + code + (code == 2 ? " (reinicia el Bluetooth)" : ""));
            cb.onPeersChanged();
        }
    };

    /** fast=true mientras el radar está abierto; si no, modo equilibrado (reconexiones). */
    synchronized void scan(boolean fast) {
        if (!running) return;
        if (scanning && fast == fastScan) return;
        stopScan();
        try {
            scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) return;
            List<ScanFilter> filters = new ArrayList<ScanFilter>();
            filters.add(new ScanFilter.Builder().setManufacturerData(MANUF, new byte[] { M0, M1 }, new byte[] { (byte) 0xFF, (byte) 0xFF }).build());
            ScanSettings s = new ScanSettings.Builder()
                    .setScanMode(fast ? ScanSettings.SCAN_MODE_LOW_LATENCY : ScanSettings.SCAN_MODE_BALANCED)
                    .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                    .setReportDelay(0).build();
            scanner.startScan(filters, s, scanCb);
            scanning = true; fastScan = fast;
        } catch (Throwable e) { error("Búsqueda: " + e.getMessage()); }
    }

    synchronized void stopScan() {
        try { if (scanner != null && scanning) scanner.stopScan(scanCb); } catch (Throwable ignored) {}
        scanning = false;
    }

    private void onResult(ScanResult r) {
        ScanRecord rec = r.getScanRecord();
        if (rec == null) return;
        byte[] m = rec.getManufacturerSpecificData(MANUF);
        if (m == null || m.length < 11 || m[0] != M0 || m[1] != M1) return;
        int p = ((m[3] & 0xFF) << 8) | (m[4] & 0xFF);
        int id = Proto.getInt(m, 5);
        if (id == nodeId) return;
        String key = "n:" + Integer.toHexString(id);
        Peer peer;
        synchronized (peers) {
            peer = peers.get(key);
            if (peer == null) { peer = new Peer(); peer.key = key; peers.put(key, peer); }
        }
        peer.dev = r.getDevice(); peer.nodeId = id; peer.psm = p; peer.transport = "ble";
        peer.channel = m[9] & 0xFF; peer.color = m[10] & 0xFF; peer.rssi = r.getRssi();
        peer.seen = System.currentTimeMillis();
        byte[] n = rec.getManufacturerSpecificData(MANUF_NAME);
        if (n != null) peer.name = new String(n, Proto.UTF8);
        cb.onPeersChanged();
    }

    /** Móviles emparejados por Bluetooth clásico (respaldo si el BLE falla). */
    void loadBonded() {
        try {
            Set<BluetoothDevice> b = adapter.getBondedDevices();
            if (b == null) return;
            for (BluetoothDevice d : b) {
                BluetoothClass c = d.getBluetoothClass();
                if (c != null && c.getMajorDeviceClass() != BluetoothClass.Device.Major.PHONE) continue;
                String key = "a:" + d.getAddress();
                Peer peer = peers.get(key);
                if (peer == null) { peer = new Peer(); peer.key = key; peers.put(key, peer); }
                peer.dev = d; peer.bonded = true; peer.transport = "bt";
                String nm = d.getName();
                peer.name = nm == null ? d.getAddress() : nm;
            }
        } catch (Throwable e) { /* sin permiso aún */ }
    }

    List<Peer> peers() { synchronized (peers) { return new ArrayList<Peer>(peers.values()); } }

    Peer peer(String key) { return peers.get(key); }

    /** Olvida los anuncios que no se oyen desde hace tiempo. */
    void prune(long maxAge) {
        long now = System.currentTimeMillis();
        boolean changed = false;
        synchronized (peers) {
            java.util.Iterator<Peer> it = peers.values().iterator();
            while (it.hasNext()) {
                Peer p = it.next();
                if (!p.bonded && !p.connecting && now - p.seen > maxAge) { it.remove(); changed = true; }
            }
        }
        if (changed) cb.onPeersChanged();
    }

    // ------------------------------------------------------------ conexión saliente
    void connect(final String key) {
        final Peer p = peers.get(key);
        if (p == null || p.connecting || !running) return;
        p.connecting = true;
        cb.onPeersChanged();
        Thread t = new Thread(new Runnable() {
            public void run() {
                BluetoothSocket s = null;
                final BluetoothSocket[] holder = new BluetoothSocket[1];
                Thread watchdog = null;
                try {
                    if ("ble".equals(p.transport)) s = p.dev.createInsecureL2capChannel(p.psm);
                    else s = p.dev.createInsecureRfcommSocketToServiceRecord(SERVICE);
                    holder[0] = s;
                    watchdog = new Thread(new Runnable() {
                        public void run() {
                            try { Thread.sleep(15000); } catch (InterruptedException e) { return; }
                            try { holder[0].close(); } catch (Throwable ignored) {}
                        }
                    });
                    watchdog.setDaemon(true); watchdog.start();
                    try { adapter.cancelDiscovery(); } catch (Throwable ignored) {}
                    s.connect();
                    watchdog.interrupt();
                    p.connecting = false;
                    attach(s, true, p.transport);
                } catch (Throwable e) {
                    if (watchdog != null) watchdog.interrupt();
                    try { if (s != null) s.close(); } catch (Throwable ignored) {}
                    p.connecting = false;
                    error("No se pudo conectar con " + (p.name.length() > 0 ? p.name : "el equipo")
                            + ("bt".equals(p.transport) ? " (¿tiene BlueTalkie abierto?)" : " (acércate un poco más)"));
                }
                cb.onPeersChanged();
            }
        }, "bt-connect");
        t.start();
    }

    // ------------------------------------------------------------ SocketLink.Owner
    @Override public void onFrame(SocketLink l, byte[] f) { cb.onLinkFrame(l, f); }

    @Override public void onClosed(SocketLink l) {
        links.remove(l);
        cb.onLinkDown(l);
    }

    List<SocketLink> links() { synchronized (links) { return new ArrayList<SocketLink>(links); } }

    private void error(String msg) { lastError = msg; cb.onTransportError(msg); }
}
