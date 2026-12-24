package com.flavio26.bluetalkie;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.LinkedBlockingDeque;

/** Un enlace (Bluetooth L2CAP/RFCOMM o Wi-Fi TCP) con hilo lector y cola de escritura propia. Sin dependencias de Android. */
final class SocketLink implements Mesh.Link {
    interface Owner {
        void onFrame(SocketLink l, byte[] f);
        void onClosed(SocketLink l);
    }

    private static final byte[] POISON = new byte[0];
    private static final int MAX_AUDIO_BACKLOG = 12; // ~0,5 s: más allá, mejor tirar que acumular retardo

    private final Closeable socket;
    private final InputStream input;
    private final OutputStream output;
    final boolean out;
    final String transport;
    final String address;
    private final Owner owner;
    private final LinkedBlockingDeque<byte[]> q = new LinkedBlockingDeque<byte[]>();
    private volatile boolean closed;
    volatile int dropped;

    SocketLink(InputStream in, OutputStream os, Closeable s, String address, boolean outgoing, String transport, Owner owner) {
        this.input = in; this.output = os; this.socket = s; this.address = address;
        this.out = outgoing; this.transport = transport; this.owner = owner;
    }

    void start() {
        Thread w = new Thread(new Runnable() { public void run() { writeLoop(); } }, transport + "-write");
        Thread r = new Thread(new Runnable() { public void run() { readLoop(); } }, transport + "-read");
        w.setPriority(Thread.MAX_PRIORITY); r.setPriority(Thread.MAX_PRIORITY);
        w.start(); r.start();
    }

    private void writeLoop() {
        try {
            OutputStream os = output;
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
            DataInputStream in = Proto.wrap(input);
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

    /** El Wi-Fi gana al Bluetooth si un compañero está conectado por los dos. */
    @Override
    public int priority() { return "wifi".equals(transport) ? 1 : 0; }
}
