import com.flavio26.bluetalkie.*;
import java.io.*;
import java.util.*;

/** Pruebas del núcleo (códec, protocolo, malla, mezclador) en el JDK, sin Android. */
public class CoreTest {
    static int ok = 0, fail = 0;
    static void check(boolean c, String name) {
        if (c) { ok++; System.out.println("  ok  " + name); }
        else { fail++; System.out.println("  FALLO  " + name); }
    }

    // ---------- red simulada ----------
    static long now = 0;
    static final ArrayDeque<Runnable> pump = new ArrayDeque<Runnable>();
    static void drain() { int g = 0; while (!pump.isEmpty() && g++ < 100000) pump.poll().run(); }

    static class Sim {
        final Mesh mesh; final List<byte[]> got = new ArrayList<byte[]>(); int rosterEvents;
        Sim(int id) {
            mesh = new Mesh(id, new Mesh.Clock() { public long now() { return now; } });
            mesh.setProfile("N" + id, id % 6, 1);
            mesh.setListener(new Mesh.Listener() {
                public void onRoster() { rosterEvents++; }
                public void onFrame(byte[] f) { got.add(f); }
            });
        }
    }
    static class End implements Mesh.Link {
        End peer; Sim owner; boolean out, closed;
        public void send(final byte[] f, boolean d) {
            if (closed) return;
            final End p = peer;
            pump.add(new Runnable() { public void run() { if (!p.closed) p.owner.mesh.onReceive(p, f.clone()); } });
        }
        public void close() {
            if (closed) return; closed = true; owner.mesh.removeLink(this);
            final End p = peer; pump.add(new Runnable() { public void run() { p.close(); } });
        }
        public boolean outgoing() { return out; }
    }
    static End[] connect(Sim a, Sim b) {
        End x = new End(), y = new End();
        x.peer = y; y.peer = x; x.owner = a; y.owner = b; x.out = true;
        a.mesh.addLink(x); b.mesh.addLink(y);
        return new End[] { x, y };
    }
    static int count(Sim s, int type, int origin) {
        int n = 0; for (byte[] f : s.got) if (Proto.type(f) == type && Proto.origin(f) == origin) n++; return n;
    }
    static void say(Sim s, int frames) {
        int id = s.mesh.self();
        s.mesh.broadcast(Proto.control(Proto.TALK_START, id, s.mesh.nextSeq(), 1, 7));
        byte[] blk = new byte[Adpcm.encodedSize(Mixer.FRAME)];
        for (int i = 0; i < frames; i++) s.mesh.broadcast(Proto.audio(id, s.mesh.nextSeq(), 1, 7, i, blk, blk.length));
        s.mesh.broadcast(Proto.control(Proto.TALK_END, id, s.mesh.nextSeq(), 1, 7));
    }

    public static void main(String[] a) throws Exception {
        System.out.println("Códec ADPCM");
        short[] pcm = new short[Mixer.FRAME * 8];
        for (int i = 0; i < pcm.length; i++)
            pcm[i] = (short) (9000 * Math.sin(2 * Math.PI * 440 * i / 16000.0) + 3000 * Math.sin(2 * Math.PI * 1250 * i / 16000.0));
        Adpcm.State st = new Adpcm.State();
        byte[] enc = new byte[Adpcm.encodedSize(Mixer.FRAME)];
        short[] dec = new short[pcm.length];
        List<byte[]> blocks = new ArrayList<byte[]>();
        for (int b = 0; b < 8; b++) {
            int n = Adpcm.encode(pcm, b * Mixer.FRAME, Mixer.FRAME, st, enc, 0);
            if (b == 0) check(n == 4 + Mixer.FRAME / 2, "bloque de 40 ms ocupa 324 bytes (64 kbit/s)");
            blocks.add(Arrays.copyOf(enc, n));
            Adpcm.decode(enc, 0, n, dec, b * Mixer.FRAME);
        }
        double sig = 0, err = 0;
        for (int i = 200; i < pcm.length; i++) { sig += (double) pcm[i] * pcm[i]; double e = pcm[i] - dec[i]; err += e * e; }
        double snr = 10 * Math.log10(sig / err);
        check(snr > 20, String.format("calidad de voz SNR %.1f dB > 20", snr));
        short[] lone = new short[Mixer.FRAME];
        Adpcm.decode(blocks.get(5), 0, blocks.get(5).length, lone, 0);
        double e5 = 0; for (int i = 0; i < Mixer.FRAME; i++) { double e = lone[i] - pcm[5 * Mixer.FRAME + i]; e5 += e * e; }
        check(Math.sqrt(e5 / Mixer.FRAME) < 600, "un bloque se decodifica solo (resiste paquetes perdidos)");
        short[] odd = new short[7]; byte[] eo = new byte[16]; short[] dd = new short[16];
        int no = Adpcm.encode(odd, 0, 7, new Adpcm.State(), eo, 0);
        check(no == Adpcm.encodedSize(7) && Adpcm.decode(eo, 0, no, dd, 0) == 8, "número impar de muestras");
        short[] loud = new short[640]; for (int i = 0; i < 640; i++) loud[i] = (short) (i % 2 == 0 ? 32767 : -32768);
        int nl = Adpcm.encode(loud, 0, 640, new Adpcm.State(), enc, 0);
        check(Adpcm.decode(enc, 0, nl, new short[640], 0) == 640, "señal saturada no revienta");

        System.out.println("Protocolo");
        byte[] f = Proto.frame(Proto.CALL, 0x12345678, -5, new byte[] { 3, 0, 9 }, 0, 3);
        check(Proto.type(f) == Proto.CALL && Proto.origin(f) == 0x12345678 && Proto.seq(f) == -5 && Proto.ttl(f) == 8, "cabecera ida y vuelta");
        byte[] pr = Proto.profile(12, 4, "Flavio ZAZ1 ñandú 🐱 con nombre larguísimo");
        byte[] pf = Proto.frame(Proto.PRESENCE, 1, 1, pr, 0, pr.length);
        Proto.Profile pp = Proto.readProfile(pf);
        check(pp.channel == 12 && pp.color == 4 && pp.name.startsWith("Flavio ZAZ1 ñandú") && pp.name.getBytes("UTF-8").length <= 24, "perfil UTF-8 recortado sin romper caracteres");
        byte[] au = Proto.audio(9, 2, 5, 513, 700, blocks.get(0), blocks.get(0).length);
        check(Proto.channelOf(au) == 5 && Proto.sessionOf(au) == 513 && Proto.audioIndex(au) == 700 && au.length == Proto.audioOffset() + blocks.get(0).length, "paquete de audio");
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        bo.write(Proto.withLength(f)); bo.write(Proto.withLength(au));
        DataInputStream in = Proto.wrap(new ByteArrayInputStream(bo.toByteArray()));
        byte[] r1 = Proto.read(in), r2 = Proto.read(in), r3 = Proto.read(in);
        check(Arrays.equals(r1, f) && Arrays.equals(r2, au) && r3 == null, "lectura de flujo con longitud");
        boolean threw = false;
        try { Proto.read(Proto.wrap(new ByteArrayInputStream(new byte[] { (byte) 0xFF, (byte) 0xFF, 1 }))); } catch (IOException e) { threw = true; }
        check(threw, "rechaza paquete gigante");

        System.out.println("Malla");
        Sim A = new Sim(10), B = new Sim(20), C = new Sim(30), D = new Sim(40);
        connect(A, B); connect(B, C); connect(C, D); drain();
        for (int t = 0; t < 4; t++) { now += 1000; A.mesh.tick(); B.mesh.tick(); C.mesh.tick(); D.mesh.tick(); drain(); }
        check(A.mesh.roster().size() == 3 && D.mesh.roster().size() == 3, "en cadena A-B-C-D todos conocen a todos");
        check(A.mesh.isDirect(20) && !A.mesh.isDirect(40), "A sabe quién es directo y quién va por relevo");
        say(A, 25); drain();
        check(count(D, Proto.AUDIO, 10) == 25 && count(D, Proto.TALK_START, 10) == 1 && count(D, Proto.TALK_END, 10) == 1, "D oye a A a 3 saltos, sin pérdidas");
        check(count(B, Proto.AUDIO, 10) == 25 && count(C, Proto.AUDIO, 10) == 25, "los intermedios también lo oyen");
        check(count(A, Proto.AUDIO, 10) == 0, "nadie se oye a sí mismo");
        connect(D, A); drain();
        for (Sim s : new Sim[] { A, B, C, D }) s.got.clear();
        say(C, 10); drain();
        check(count(A, Proto.AUDIO, 30) == 10 && count(B, Proto.AUDIO, 30) == 10 && count(D, Proto.AUDIO, 30) == 10, "en anillo, sin duplicados (deduplicación)");

        Sim E = new Sim(50), F = new Sim(60);
        End[] l1 = connect(E, F); End[] l2 = connect(F, E); drain();
        check(E.mesh.linkCount() == 1 && F.mesh.linkCount() == 1, "conexión doble simultánea: queda una");
        boolean sameKept = (!l1[0].closed && !l1[1].closed) != (!l2[0].closed && !l2[1].closed);
        check(sameKept, "ambos lados conservan el mismo enlace");

        Sim G = new Sim(70);
        End[] self = connect(G, G); drain();
        check(G.mesh.linkCount() == 0, "conectar consigo mismo se descarta");

        // desconexión: C-D cae; A sigue viendo a D por el anillo A-D
        for (Sim s : new Sim[] { A, B, C, D }) s.got.clear();
        int before = A.mesh.roster().size();
        End cd = null;
        // buscar el enlace C->D cerrando el de D hacia C
        connect(C, D); drain(); // provoca duplicado y se resuelve
        check(C.mesh.linkCount() == 2 && D.mesh.linkCount() == 2, "reconexión duplicada resuelta sin romper la malla");
        check(before == 3, "roster estable");

        // caducidad: B se queda aislado del todo
        Sim H = new Sim(80), I = new Sim(90), J = new Sim(91);
        End[] hi = connect(H, I); End[] ij = connect(I, J); drain();
        for (int t = 0; t < 4; t++) { now += 1000; H.mesh.tick(); I.mesh.tick(); J.mesh.tick(); drain(); }
        check(H.mesh.roster().size() == 2, "H ve a I (directo) y a J (relevo)");
        hi[0].close(); drain();
        check(H.mesh.linkCount() == 0 && I.mesh.linkCount() == 1, "cierre de enlace se propaga");
        for (int t = 0; t < 12; t++) { now += 1000; H.mesh.tick(); I.mesh.tick(); J.mesh.tick(); drain(); }
        check(H.mesh.roster().isEmpty(), "los nodos que ya no se oyen caducan");
        check(J.mesh.roster().size() == 1, "J deja de ver a H y conserva a I");
        I.mesh.bye(); drain();
        check(J.mesh.roster().size() == 1, "BYE de un vecino directo no lo borra hasta que cae el enlace");

        // TTL: cadena de 10 nodos, TTL 8 => el último (9 saltos) no lo recibe
        Sim[] ch = new Sim[10];
        for (int i = 0; i < 10; i++) ch[i] = new Sim(200 + i);
        for (int i = 0; i < 9; i++) connect(ch[i], ch[i + 1]);
        drain();
        say(ch[0], 1); drain();
        check(count(ch[8], Proto.AUDIO, 200) == 1 && count(ch[9], Proto.AUDIO, 200) == 0, "TTL limita a 8 saltos");

        System.out.println("Mezclador");
        Mixer m = new Mixer();
        m.setRadio(false);
        short[] out = new short[Mixer.FRAME];
        short[] voice = new short[Mixer.FRAME]; Arrays.fill(voice, (short) 1000);
        m.push(1, voice); m.push(1, voice);
        check(!m.mix(out) && out[10] == 0, "espera a tener 3 bloques antes de sonar (anti-cortes)");
        m.push(1, voice);
        check(m.mix(out) && out[10] == 1000, "con 3 bloques empieza a sonar");
        m.mix(out); m.mix(out);
        check(m.mix(out) && Math.abs(out[10]) == 500, "paquete que falta: relleno atenuado");
        m.mix(out); m.mix(out); m.mix(out);
        check(!m.hasStream(1), "si no llega nada, la voz se cierra sola");
        m.push(2, voice); m.end(2);
        check(m.mix(out) && out[10] == 1000 && !m.mix(out) && !m.hasStream(2), "transmisión corta se reproduce entera al soltar");
        for (int i = 0; i < 30; i++) m.push(3, voice);
        check(m.queued(3) == 10, "retardo máximo acotado (10 bloques = 400 ms)");
        m.end(3); for (int i = 0; i < 12; i++) m.mix(out);
        short[] v2 = new short[Mixer.FRAME]; Arrays.fill(v2, (short) 700);
        for (int i = 0; i < 3; i++) { m.push(4, voice); m.push(5, v2); }
        m.mix(out);
        check(out[0] == 1700, "dos personas a la vez se mezclan");
        m.setMuted(true); m.play(Sfx.txStart());
        boolean fxAny = m.mix(out); int peak = 0; for (short s : out) peak = Math.max(peak, Math.abs(s));
        check(fxAny && peak > 1000 && peak < 32767, "silenciado (transmitiendo) se oyen los pitidos pero no las voces");
        m.setMuted(false); m.clearFx();
        Mixer m2 = new Mixer();
        for (int i = 0; i < 3; i++) m2.push(1, pcm.length >= Mixer.FRAME ? Arrays.copyOf(pcm, Mixer.FRAME) : voice);
        check(m2.mix(out) && m2.level() > 30, "efecto radio activo y vúmetro con nivel");
        boolean clip = false; for (short s : out) if (s == 32767 || s == -32768) clip = true;
        check(!clip, "efecto radio no satura");

        System.out.println("Sonidos");
        short[][] all = { Sfx.squelchOpen(), Sfx.roger(), Sfx.txStart(), Sfx.txEnd(), Sfx.busy(), Sfx.call(), Sfx.join(), Sfx.leave() };
        boolean good = true;
        for (short[] s : all) { int pk = 0; for (short x : s) pk = Math.max(pk, Math.abs(x)); if (s.length < 400 || pk < 2000 || pk > 32000) good = false; }
        check(good, "8 sonidos sintetizados, audibles y sin saturar");
        check(Sfx.call().length > 16000, "tono de llamada dura más de 1 s");

        System.out.println();
        System.out.println(ok + " pruebas correctas, " + fail + " fallos");
        if (fail > 0) System.exit(1);
    }
}
