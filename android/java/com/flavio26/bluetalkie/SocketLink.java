package com.flavio26.bluetalkie;

import android.bluetooth.BluetoothSocket;

import java.io.DataInputStream;
import java.io.OutputStream;
import java.util.concurrent.LinkedBlockingDeque;

/** Un enlace Bluetooth (L2CAP o RFCOMM) con hilo lector y cola de escritura propia. */
final class SocketLink implements Mesh.Link {
    interface Owner {
        void onFrame(SocketLink l, byte[] f);
        void onClosed(SocketLink l);
    }

    private static final byte[] POISON = new byte[0];
    private static final int MAX_AUDIO_BACKLOG = 12; // ~0,5 s: más allá, mejor tirar que acumular retardo

    final BluetoothSocket socket;
    final boolean out;
    final String transport;
    final String address;
    private final Owner owner;
    private final LinkedBlockingDeque<byte[]> q = new LinkedBlockingDeque<byte[]>();
    private volatile boolean closed;
    volatile int dropped;

    SocketLink(BluetoothSocket s, boolean outgoing, String transport, Owner owner) {
        this.socket = s; this.out = outgoing; this.transport = transport; this.owner = owner;
        String a = "?";
        try { a = s.getRemoteDevice().getAddress(); } catch (Throwable ignored) {}
        this.address = a;
    }

    void start() {
        Thread w = new Thread(new Runnable() { public void run() { writeLoop(); } }, "bt-write");
        Thread r = new Thread(new Runnable() { public void run() { readLoop(); } }, "bt-read");
        w.setPriority(Thread.MAX_PRIORITY); r.setPriority(Thread.MAX_PRIORITY);
        w.start(); r.start();
    }

    private void writeLoop() {
        try {
            OutputStream os = socket.getOutputStream();
            while (!closed) {
                byte[] f = q.take();
                if (f == POISON || closed) break;
                os.write(Proto.withLength(f));
                os.flush();
            }
        } catch (Throwable e) { /* cae el enlace */ }
        close();
    }

    private void readLoop() {
        try {
            DataInputStream in = Proto.wrap(socket.getInputStream());
            while (!closed) {
                byte[] f = Proto.read(in);
                if (f == null) break;
                owner.onFrame(this, f);
            }
        } catch (Throwable e) { /* cae el enlace */ }
        close();
    }

    @Override
    public void send(byte[] frame, boolean droppable) {
        if (closed) return;
        if (droppable && q.size() >= MAX_AUDIO_BACKLOG) { dropped++; return; }
        q.offer(frame);
    }

    @Override
    public void close() {
        synchronized (this) { if (closed) return; closed = true; }
        try { socket.close(); } catch (Throwable ignored) {}
        q.clear(); q.offer(POISON);
        owner.onClosed(this);
    }

    boolean isClosed() { return closed; }

    @Override
    public boolean outgoing() { return out; }
}
