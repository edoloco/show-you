package cl.showyou;

import android.media.MediaCodec;
import android.media.MediaFormat;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Transmisión RTMP / RTMPS hecha a mano (sin librerías): saludo, connect, createStream, publish y luego la
 * imagen (H.264 en FLV) y el sonido (AAC en FLV). Es lo mismo que hace OBS con YouTube, Twitch, Facebook o Kick.
 *
 * Si la conexión se corta, vuelve a conectarse sola cada pocos segundos mientras no se detenga.
 * Si la red no alcanza, bota cuadros que no son clave hasta el siguiente clave (y los cuenta como perdidos).
 */
final class Rtmp implements Encoder.Sink {
    interface Listener { void onRtmp(String state, boolean error); }

    private final String url, key;
    private final Listener listener;
    private volatile boolean running = true, publishing;
    private Thread th;

    // estado de la conexión
    private Socket sock;
    private OutputStream out;
    private int outChunk = 128, inChunk = 128, streamId = 1;
    private long windowAck = 2500000, received, lastAck;
    private String tcUrl, app;

    // imagen y sonido
    private volatile byte[] avcConfig, aacConfig;
    private volatile int width, height, fps;
    private volatile long t0 = -1;
    private volatile boolean waitKey = true;
    private final LinkedBlockingDeque<Msg> queue = new LinkedBlockingDeque<>();
    private final AtomicLong queuedBytes = new AtomicLong();
    final AtomicLong sentBytes = new AtomicLong(), dropped = new AtomicLong(), frames = new AtomicLong();
    volatile long liveSince;
    volatile int kbpsTarget;

    private static final class Msg {
        final int csid, type;
        final long ts;
        final byte[] data;
        final boolean key, video;

        Msg(int csid, int type, long ts, byte[] data, boolean video, boolean key) {
            this.csid = csid; this.type = type; this.ts = ts; this.data = data; this.video = video; this.key = key;
        }
    }

    Rtmp(String url, String key, int kbps, Listener l) {
        this.url = url.trim();
        this.key = key == null ? "" : key.trim();
        this.listener = l;
        this.kbpsTarget = kbps;
    }

    void start() {
        th = new Thread(this::run, "sy-rtmp");
        th.start();
    }

    void stop() {
        running = false;
        publishing = false;
        queue.offer(new Msg(0, -1, 0, new byte[0], false, false));
        closeSocket();
    }

    boolean live() { return publishing; }

    // ================================================================ hilo principal
    private void run() {
        int attempt = 0;
        while (running) {
            try {
                state(attempt == 0 ? "Conectando…" : "Reconectando… (intento " + (attempt + 1) + ")", false);
                connectAndPublish();
                attempt = 0;
                state("EN VIVO", false);
                if (liveSince == 0) liveSince = System.currentTimeMillis();
                writeLoop();
            } catch (Exception e) {
                publishing = false;
                closeSocket();
                if (!running) break;
                String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                state("Sin conexión: " + why, true);
                attempt++;
                try { Thread.sleep(Math.min(10000, 2000L * attempt)); } catch (InterruptedException ie) { break; }
            }
        }
        closeSocket();
        state("Detenida", false);
    }

    private void state(String s, boolean err) { if (listener != null) listener.onRtmp(s, err); }

    // ================================================================ conexión
    private void connectAndPublish() throws IOException {
        // rtmp[s]://servidor[:puerto]/app[/más] + clave
        String u = url;
        boolean tls = u.toLowerCase().startsWith("rtmps://");
        if (!tls && !u.toLowerCase().startsWith("rtmp://")) throw new IOException("El servidor debe empezar con rtmp:// o rtmps://");
        String rest = u.substring(tls ? 8 : 7);
        int slash = rest.indexOf('/');
        String hostPort = slash < 0 ? rest : rest.substring(0, slash);
        String path = slash < 0 ? "" : rest.substring(slash + 1);
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        String name = key;
        if (name.isEmpty()) { // la clave puede venir pegada al final del servidor
            int ls = path.lastIndexOf('/');
            if (ls < 0) throw new IOException("Falta la clave de transmisión");
            name = path.substring(ls + 1);
            path = path.substring(0, ls);
        }
        String host = hostPort;
        int port = tls ? 443 : 1935;
        int colon = hostPort.lastIndexOf(':');
        if (colon > 0) {
            host = hostPort.substring(0, colon);
            try { port = Integer.parseInt(hostPort.substring(colon + 1)); } catch (Exception ignored) { }
        }
        app = path;
        tcUrl = (tls ? "rtmps://" : "rtmp://") + hostPort + "/" + app;

        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), 10000);
        s.setTcpNoDelay(true);
        s.setSendBufferSize(512 * 1024);
        if (tls) {
            SSLSocket ss = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(s, host, port, true);
            ss.startHandshake();
            s = ss;
        }
        s.setSoTimeout(15000);
        sock = s;
        out = new BufferedOutputStream(s.getOutputStream(), 64 * 1024);
        DataInputStream in = new DataInputStream(s.getInputStream());
        received = 0; lastAck = 0; inChunk = 128; outChunk = 128;
        handshake(in);

        // tamaño de trozo grande: menos encabezados
        ByteBuffer cs = ByteBuffer.allocate(4).putInt(4096);
        sendRaw(2, 1, 0, 0, cs.array());
        outChunk = 4096;

        LinkedHashMap<String, Object> obj = new LinkedHashMap<>();
        obj.put("app", app);
        obj.put("type", "nonprivate");
        obj.put("flashVer", "FMLE/3.0 (compatible; FMSc/1.0)");
        obj.put("swfUrl", tcUrl);
        obj.put("tcUrl", tcUrl);
        command(3, 0, "connect", 1, obj);
        expect(in, 1, "connect");
        command(3, 0, "releaseStream", 2, null, name);
        command(3, 0, "FCPublish", 3, null, name);
        command(3, 0, "createStream", 4, null);
        Object[] r = expect(in, 4, "createStream");
        if (r.length > 3 && r[3] instanceof Double) streamId = ((Double) r[3]).intValue();
        command(5, streamId, "publish", 5, null, name, "live");
        waitPublish(in);

        // a partir de aquí se lee en otro hilo (pings, avisos) y se escribe en este
        s.setSoTimeout(0);
        final DataInputStream fin = in;
        new Thread(() -> { try { while (running && sock != null) readMessage(fin); } catch (Exception ignored) { closeSocket(); } },
                "sy-rtmp-leer").start();

        metadata();
        queue.clear();
        queuedBytes.set(0);
        waitKey = true;
        publishing = true;
        sendConfigs(0);
    }

    private void handshake(DataInputStream in) throws IOException {
        byte[] c1 = new byte[1536];
        new Random().nextBytes(c1);
        for (int i = 0; i < 8; i++) c1[i] = 0;
        out.write(3);
        out.write(c1);
        out.flush();
        int v = in.read();
        if (v < 0) throw new IOException("El servidor cerró la conexión");
        byte[] s1 = new byte[1536];
        in.readFully(s1);
        out.write(s1); // C2 = eco de S1
        out.flush();
        byte[] s2 = new byte[1536];
        in.readFully(s2);
    }

    /** Lee mensajes hasta la respuesta de esa transacción. */
    private Object[] expect(DataInputStream in, int txn, String what) throws IOException {
        long until = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < until) {
            Object[] m = readMessage(in);
            if (m == null || m.length < 2 || !(m[1] instanceof Double)) continue;
            if (((Double) m[1]).intValue() != txn) continue;
            if ("_result".equals(m[0])) return m;
            if ("_error".equals(m[0])) throw new IOException("el servidor rechazó " + what + describe(m));
        }
        throw new IOException("el servidor no respondió a " + what);
    }

    private void waitPublish(DataInputStream in) throws IOException {
        long until = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < until) {
            Object[] m = readMessage(in);
            if (m == null || m.length == 0) continue;
            if ("onStatus".equals(m[0])) {
                String code = statusCode(m);
                if (code.contains("Publish.Start")) return;
                if (code.contains("BadName") || code.contains("Failed") || code.contains("Rejected") || code.contains("Error"))
                    throw new IOException("clave rechazada (" + code + ")" + describe(m));
            } else if ("_error".equals(m[0])) throw new IOException("publicar rechazado" + describe(m));
        }
        throw new IOException("el servidor no confirmó la transmisión");
    }

    private static String statusCode(Object[] m) {
        for (Object o : m) if (o instanceof Map) { Object c = ((Map<?, ?>) o).get("code"); if (c != null) return c.toString(); }
        return "";
    }

    private static String describe(Object[] m) {
        for (Object o : m) if (o instanceof Map) { Object c = ((Map<?, ?>) o).get("description"); if (c != null) return ": " + c; }
        return "";
    }

    // ================================================================ leer
    private final HashMap<Integer, int[]> lastHdr = new HashMap<>(); // csid → {ts, len, type, sid}
    private final HashMap<Integer, ByteArrayOutputStream> partial = new HashMap<>();
    private final HashMap<Integer, Long> lastTs = new HashMap<>();

    /** Lee un trozo; si completa un mensaje, lo atiende y devuelve sus valores AMF (si es un comando). */
    private Object[] readMessage(DataInputStream in) throws IOException {
        int b0 = in.readUnsignedByte();
        int fmt = b0 >> 6, csid = b0 & 0x3F;
        count(1);
        if (csid == 0) { csid = 64 + in.readUnsignedByte(); count(1); }
        else if (csid == 1) { csid = 64 + in.readUnsignedByte() + in.readUnsignedByte() * 256; count(2); }
        int[] h = lastHdr.get(csid);
        if (h == null) h = new int[4];
        long ts = lastTs.containsKey(csid) ? lastTs.get(csid) : 0;
        if (fmt <= 2) {
            int t = read24(in);
            count(3);
            if (fmt <= 1) { h[1] = read24(in); h[2] = in.readUnsignedByte(); count(4); }
            if (fmt == 0) { h[3] = Integer.reverseBytes(in.readInt()); count(4); }
            if (t == 0xFFFFFF) { t = in.readInt(); count(4); }
            ts = fmt == 0 ? t : ts + t;
        }
        lastHdr.put(csid, h);
        lastTs.put(csid, ts);
        ByteArrayOutputStream buf = partial.get(csid);
        if (buf == null) { buf = new ByteArrayOutputStream(); partial.put(csid, buf); }
        int need = Math.min(inChunk, h[1] - buf.size());
        byte[] chunk = new byte[Math.max(0, need)];
        in.readFully(chunk);
        count(chunk.length);
        buf.write(chunk);
        ackIfNeeded();
        if (buf.size() < h[1]) return null;
        byte[] msg = buf.toByteArray();
        buf.reset();
        return handle(h[2], msg);
    }

    private void count(int n) { received += n; }

    private void ackIfNeeded() throws IOException {
        if (received - lastAck >= windowAck / 2) {
            lastAck = received;
            sendRaw(2, 3, 0, 0, ByteBuffer.allocate(4).putInt((int) received).array());
        }
    }

    private Object[] handle(int type, byte[] m) throws IOException {
        switch (type) {
            case 1: inChunk = ByteBuffer.wrap(m).getInt() & 0x7FFFFFFF; return null;
            case 5: windowAck = ByteBuffer.wrap(m).getInt() & 0xFFFFFFFFL; return null;
            case 6: sendRaw(2, 5, 0, 0, ByteBuffer.allocate(4).putInt((int) windowAck).array()); return null;
            case 4: { // control: responder pings
                ByteBuffer b = ByteBuffer.wrap(m);
                int ev = b.getShort();
                if (ev == 6 && m.length >= 6) {
                    ByteBuffer r = ByteBuffer.allocate(6).putShort((short) 7).putInt(b.getInt());
                    sendRaw(2, 4, 0, 0, r.array());
                }
                return null;
            }
            case 20: {
                List<Object> vals = new ArrayList<>();
                Amf.Reader r = new Amf.Reader(m);
                while (r.more()) vals.add(r.value());
                Object[] a = vals.toArray();
                if (publishing && a.length > 0 && "onStatus".equals(a[0])) {
                    String code = statusCode(a);
                    if (code.contains("Unpublish") || code.contains("Failed") || code.contains("BadName"))
                        throw new IOException("el servidor detuvo la transmisión (" + code + ")");
                }
                return a;
            }
            default: return null;
        }
    }

    private static int read24(InputStream in) throws IOException {
        int a = in.read(), b = in.read(), c = in.read();
        if ((a | b | c) < 0) throw new IOException("conexión cerrada");
        return (a << 16) | (b << 8) | c;
    }

    // ================================================================ escribir
    private void command(int csid, int sid, String name, int txn, Map<String, Object> obj, Object... args) throws IOException {
        Amf.Writer w = new Amf.Writer();
        w.string(name);
        w.number(txn);
        if (obj == null) w.nul(); else w.object(obj);
        for (Object a : args) w.value(a);
        sendRaw(csid, 20, sid, 0, w.bytes());
    }

    private void metadata() throws IOException {
        Amf.Writer w = new Amf.Writer();
        w.string("@setDataFrame");
        w.string("onMetaData");
        LinkedHashMap<String, Object> m = new LinkedHashMap<>();
        m.put("width", (double) width);
        m.put("height", (double) height);
        m.put("framerate", (double) fps);
        m.put("videocodecid", 7.0);
        m.put("videodatarate", (double) kbpsTarget);
        m.put("audiocodecid", 10.0);
        m.put("audiodatarate", 128.0);
        m.put("audiosamplerate", (double) Encoder.RATE);
        m.put("audiosamplesize", 16.0);
        m.put("stereo", true);
        m.put("encoder", "Show You (Android)");
        w.ecma(m);
        sendRaw(5, 18, streamId, 0, w.bytes());
    }

    /** Cabeceras de H.264 y AAC: van primero y otra vez al reconectar. */
    private void sendConfigs(long ts) throws IOException {
        byte[] v = avcConfig, a = aacConfig;
        if (v != null) {
            byte[] tag = new byte[5 + v.length];
            tag[0] = 0x17; tag[1] = 0; // clave + AVC, secuencia
            System.arraycopy(v, 0, tag, 5, v.length);
            sendRaw(6, 9, streamId, ts, tag);
        }
        if (a != null) {
            byte[] tag = new byte[2 + a.length];
            tag[0] = (byte) 0xAF; tag[1] = 0; // AAC 44 kHz 16 bits estéreo, secuencia
            System.arraycopy(a, 0, tag, 2, a.length);
            sendRaw(4, 8, streamId, ts, tag);
        }
        flush();
    }

    private void writeLoop() throws IOException, InterruptedException {
        boolean sentV = avcConfig != null, sentA = aacConfig != null;
        while (running) {
            Msg m = queue.poll(2, TimeUnit.SECONDS);
            if (sock == null) throw new IOException("conexión cerrada");
            if (m == null) continue;
            if (m.type < 0) break;
            queuedBytes.addAndGet(-m.data.length);
            // la cabecera pudo llegar después de conectarse
            if (!sentV && avcConfig != null) { sendConfigs(m.ts); sentV = true; sentA = aacConfig != null; }
            else if (!sentA && aacConfig != null) { sendConfigs(m.ts); sentA = true; }
            sendRaw(m.csid, m.type, streamId, m.ts, m.data);
            if (queue.isEmpty()) flush();
            sentBytes.addAndGet(m.data.length);
            if (m.video) frames.incrementAndGet();
        }
    }

    private synchronized void flush() throws IOException {
        OutputStream o = out;
        if (o == null) throw new IOException("sin conexión");
        o.flush();
    }

    /** Escribe un mensaje completo en trozos (encabezado tipo 0 y luego tipo 3). */
    private synchronized void sendRaw(int csid, int type, int sid, long ts, byte[] data) throws IOException {
        OutputStream o = out;
        if (o == null) throw new IOException("sin conexión");
        boolean ext = ts >= 0xFFFFFF;
        int t = ext ? 0xFFFFFF : (int) ts;
        o.write(csid & 0x3F);
        o.write(t >> 16); o.write(t >> 8); o.write(t);
        int len = data.length;
        o.write(len >> 16); o.write(len >> 8); o.write(len);
        o.write(type);
        o.write(sid); o.write(sid >> 8); o.write(sid >> 16); o.write(sid >> 24);
        if (ext) writeInt(o, ts);
        int pos = 0;
        while (pos < len) {
            if (pos > 0) { o.write(0xC0 | (csid & 0x3F)); if (ext) writeInt(o, ts); }
            int n = Math.min(outChunk, len - pos);
            o.write(data, pos, n);
            pos += n;
        }
        if (type != 9 && type != 8) o.flush();
    }

    private static void writeInt(OutputStream o, long v) throws IOException {
        o.write((int) (v >> 24)); o.write((int) (v >> 16)); o.write((int) (v >> 8)); o.write((int) v);
    }

    private void closeSocket() {
        Socket s = sock;
        sock = null;
        out = null;
        if (s != null) try { s.close(); } catch (Exception ignored) { }
    }

    // ================================================================ desde el codificador
    void size(int w, int h, int f) { width = w; height = h; fps = f; }

    @Override public void videoFormat(MediaFormat f) {
        ByteBuffer c0 = f.getByteBuffer("csd-0"), c1 = f.getByteBuffer("csd-1");
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        if (c0 != null) { byte[] b = new byte[c0.remaining()]; c0.duplicate().get(b); all.write(b, 0, b.length); }
        if (c1 != null) { byte[] b = new byte[c1.remaining()]; c1.duplicate().get(b); all.write(b, 0, b.length); }
        byte[] sps = null, pps = null;
        for (byte[] nal : nals(all.toByteArray())) {
            int t = nal[0] & 0x1F;
            if (t == 7 && sps == null) sps = nal;
            else if (t == 8 && pps == null) pps = nal;
        }
        if (sps == null || pps == null || sps.length < 4) return;
        ByteArrayOutputStream r = new ByteArrayOutputStream();
        r.write(1); r.write(sps[1]); r.write(sps[2]); r.write(sps[3]);
        r.write(0xFF); r.write(0xE1);
        r.write(sps.length >> 8); r.write(sps.length);
        r.write(sps, 0, sps.length);
        r.write(1);
        r.write(pps.length >> 8); r.write(pps.length);
        r.write(pps, 0, pps.length);
        avcConfig = r.toByteArray();
    }

    @Override public void audioFormat(MediaFormat f) {
        ByteBuffer c0 = f.getByteBuffer("csd-0");
        if (c0 == null) return;
        byte[] b = new byte[c0.remaining()];
        c0.duplicate().get(b);
        aacConfig = b;
    }

    @Override public void video(ByteBuffer b, MediaCodec.BufferInfo i) {
        if (!publishing) return;
        boolean key = (i.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        if (waitKey && !key) { dropped.incrementAndGet(); return; }
        // la red no alcanza: se bota hasta el siguiente clave (más de ~3 s de video esperando)
        long limit = Math.max(600_000, kbpsTarget * 1000L / 8 * 3);
        if (queuedBytes.get() > limit && !key) { waitKey = true; dropped.incrementAndGet(); return; }
        waitKey = false;
        if (t0 < 0) t0 = i.presentationTimeUs;
        long ts = Math.max(0, (i.presentationTimeUs - t0) / 1000);
        byte[] raw = new byte[b.remaining()];
        b.get(raw);
        ByteArrayOutputStream o = new ByteArrayOutputStream(raw.length + 16);
        o.write(key ? 0x17 : 0x27);
        o.write(1); o.write(0); o.write(0); o.write(0); // NALU, cts 0
        for (byte[] nal : nals(raw)) {
            int t = nal[0] & 0x1F;
            if (t == 7 || t == 8 || t == 9) continue; // SPS/PPS van en la cabecera; AUD no hace falta
            o.write(nal.length >> 24); o.write(nal.length >> 16); o.write(nal.length >> 8); o.write(nal.length);
            o.write(nal, 0, nal.length);
        }
        byte[] d = o.toByteArray();
        queuedBytes.addAndGet(d.length);
        queue.offer(new Msg(6, 9, ts, d, true, key));
    }

    @Override public void audio(ByteBuffer b, MediaCodec.BufferInfo i) {
        if (!publishing || t0 < 0) return;
        long ts = (i.presentationTimeUs - t0) / 1000;
        if (ts < 0) return;
        byte[] d = new byte[2 + b.remaining()];
        d[0] = (byte) 0xAF; d[1] = 1;
        b.get(d, 2, d.length - 2);
        queuedBytes.addAndGet(d.length);
        queue.offer(new Msg(4, 8, ts, d, false, false));
    }

    /** Separa unidades NAL de un flujo Annex B (00 00 01 / 00 00 00 01). Si no trae inicios, es una sola. */
    static List<byte[]> nals(byte[] d) {
        ArrayList<byte[]> l = new ArrayList<>();
        int n = d.length, start = -1;
        int i = 0;
        while (i + 2 < n) {
            if (d[i] == 0 && d[i + 1] == 0 && (d[i + 2] == 1 || (i + 3 < n && d[i + 2] == 0 && d[i + 3] == 1))) {
                int sc = d[i + 2] == 1 ? 3 : 4;
                if (start >= 0) l.add(trim(d, start, i));
                start = i + sc;
                i += sc;
            } else i++;
        }
        if (start >= 0) { if (start < n) l.add(trim(d, start, n)); }
        else if (n > 0) l.add(d);
        return l;
    }

    private static byte[] trim(byte[] d, int a, int b) {
        while (b > a && d[b - 1] == 0) b--; // ceros finales antes del siguiente inicio
        byte[] r = new byte[b - a];
        System.arraycopy(d, a, r, 0, r.length);
        return r;
    }

    // ================================================================ AMF0
    static final class Amf {
        static final class Writer {
            private final ByteArrayOutputStream o = new ByteArrayOutputStream();

            void number(double v) { o.write(0); long b = Double.doubleToLongBits(v); for (int i = 7; i >= 0; i--) o.write((int) (b >> (i * 8))); }
            void bool(boolean v) { o.write(1); o.write(v ? 1 : 0); }
            void nul() { o.write(5); }
            void string(String s) { o.write(2); raw(s); }

            private void raw(String s) {
                byte[] b = s.getBytes(StandardCharsets.UTF_8);
                o.write(b.length >> 8); o.write(b.length);
                o.write(b, 0, b.length);
            }

            void object(Map<String, Object> m) {
                o.write(3);
                pairs(m);
            }

            void ecma(Map<String, Object> m) {
                o.write(8);
                int n = m.size();
                o.write(n >> 24); o.write(n >> 16); o.write(n >> 8); o.write(n);
                pairs(m);
            }

            private void pairs(Map<String, Object> m) {
                for (Map.Entry<String, Object> e : m.entrySet()) { raw(e.getKey()); value(e.getValue()); }
                o.write(0); o.write(0); o.write(9);
            }

            @SuppressWarnings("unchecked")
            void value(Object v) {
                if (v == null) nul();
                else if (v instanceof String) string((String) v);
                else if (v instanceof Boolean) bool((Boolean) v);
                else if (v instanceof Number) number(((Number) v).doubleValue());
                else if (v instanceof Map) object((Map<String, Object>) v);
                else nul();
            }

            byte[] bytes() { return o.toByteArray(); }
        }

        static final class Reader {
            private final ByteBuffer b;

            Reader(byte[] d) { b = ByteBuffer.wrap(d); }

            boolean more() { return b.hasRemaining(); }

            private String str(int len) {
                byte[] s = new byte[len];
                b.get(s);
                return new String(s, StandardCharsets.UTF_8);
            }

            Object value() {
                int t = b.get() & 0xFF;
                switch (t) {
                    case 0: return b.getDouble();
                    case 1: return b.get() != 0;
                    case 2: return str(b.getShort() & 0xFFFF);
                    case 12: return str(b.getInt());
                    case 3: return obj();
                    case 8: b.getInt(); return obj();
                    case 10: { int n = b.getInt(); ArrayList<Object> l = new ArrayList<>(); for (int i = 0; i < n; i++) l.add(value()); return l; }
                    case 11: { double d = b.getDouble(); b.getShort(); return d; }
                    case 5: case 6: default:
                        if (t != 5 && t != 6) b.position(b.limit()); // tipo desconocido: se deja de leer
                        return null;
                }
            }

            private Map<String, Object> obj() {
                LinkedHashMap<String, Object> m = new LinkedHashMap<>();
                while (b.remaining() >= 3) {
                    String k = str(b.getShort() & 0xFFFF);
                    if (k.isEmpty() && (b.get(b.position()) & 0xFF) == 9) { b.get(); break; }
                    m.put(k, value());
                }
                return m;
            }
        }
    }
}
