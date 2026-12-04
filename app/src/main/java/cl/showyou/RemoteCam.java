package cl.showyou;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Size;
import android.view.Surface;
import android.view.WindowManager;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Cámara prestada: el otro teléfono (el extendido) manda su cámara como video H.264 por el WiFi, y el motor
 * la usa como una fuente más (como una cámara IP en OBS).
 *
 * Canal propio (TCP, puerto 47852), aparte de los mensajes JSON: [tipo 1 byte][largo 4 bytes][datos].
 * Tipo 1 = ficha JSON {w, h, rot, mirror}; tipo 2 = paquete [banderas 1][tiempo µs 8][H.264 Annex B]
 * (bandera 1 = cuadro clave, 2 = cabecera SPS/PPS).
 */
final class RemoteCam {
    static final int PORT = 47852;

    private RemoteCam() { }

    // ================================================================ el que presta (extendido)
    static final class Sender {
        private final Context ctx;
        private final String camId;
        private volatile boolean running = true;
        private MediaCodec enc;
        private Surface encSurface;
        private Cams.Open cam;
        private ServerSocket server;
        private volatile DataOutputStream out;
        private volatile byte[] csd;
        private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
        private volatile boolean waitKey = true;
        private final HandlerThread camThread = new HandlerThread("sy-prestar");
        private int w = 1280, h = 720;
        volatile String state = "Preparando la cámara…";
        private JSONObject card;

        Sender(Context c, String camId) {
            ctx = c.getApplicationContext();
            this.camId = camId;
            camThread.start();
            new Thread(this::run, "sy-prestar-red").start();
        }

        String camId() { return camId; }

        private void run() {
            try {
                Size size = Cams.pick(ctx, camId, MediaCodec.class, 1280, 720);
                w = size.getWidth(); h = size.getHeight();
                MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
                f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                f.setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000);
                f.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
                f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
                if (Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                try { enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); }
                catch (Exception e) { // sin baja latencia
                    enc.release();
                    enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                    f.removeKey(MediaFormat.KEY_LOW_LATENCY);
                    enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                }
                encSurface = enc.createInputSurface();
                enc.start();
                Cams.Info info = Cams.find(ctx, camId);
                boolean front = info != null && info.facing == android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT;
                int sensor = info != null ? info.sensor : 90;
                card = new JSONObject().put("w", w).put("h", h).put("sensor", sensor).put("front", front)
                        .put("dev", deviceDegrees(ctx));
                cam = new Cams.Open(ctx, camId, encSurface, 30, new Handler(camThread.getLooper()), new Cams.Callback() {
                    @Override public void opened() { state = "Cámara prestada al principal"; }
                    @Override public void failed(String why) { state = why; }
                });
                new Thread(this::drain, "sy-prestar-cod").start();
                new Thread(this::writer, "sy-prestar-envio").start();
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(PORT));
                server = ss;
                while (running) {
                    Socket s = ss.accept();
                    s.setTcpNoDelay(true);
                    s.setSendBufferSize(256 * 1024);
                    DataOutputStream o = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 64 * 1024));
                    DataOutputStream old = out;
                    out = null;
                    if (old != null) try { old.close(); } catch (Exception ignored) { }
                    queue.clear();
                    card.put("dev", deviceDegrees(ctx));
                    byte[] j = card.toString().getBytes(StandardCharsets.UTF_8);
                    o.writeByte(1); o.writeInt(j.length); o.write(j);
                    byte[] c = csd;
                    if (c != null) frame(o, 2, 0, c);
                    o.flush();
                    waitKey = true;
                    out = o;
                    key();
                }
            } catch (Exception e) {
                if (running) state = "No se pudo prestar la cámara";
            }
        }

        private void key() {
            try { Bundle b = new Bundle(); b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0); enc.setParameters(b); }
            catch (Exception ignored) { }
        }

        private void drain() {
            MediaCodec.BufferInfo i = new MediaCodec.BufferInfo();
            while (running) {
                int k;
                try { k = enc.dequeueOutputBuffer(i, 20000); } catch (Exception e) { break; }
                if (k < 0) continue;
                try {
                    ByteBuffer b = enc.getOutputBuffer(k);
                    if (b != null && i.size > 0) {
                        byte[] d = new byte[i.size];
                        b.position(i.offset);
                        b.get(d, 0, i.size);
                        boolean conf = (i.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        boolean key = (i.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                        if (conf) csd = d;
                        if (out != null) {
                            if (conf) offer(2, i.presentationTimeUs, d);
                            else if (waitKey && !key) { /* se espera un clave */ }
                            else if (queue.size() > 8 && !key) waitKey = true; // red lenta: se salta hasta el clave
                            else { waitKey = false; offer(key ? 1 : 0, i.presentationTimeUs, d); }
                        }
                    }
                    enc.releaseOutputBuffer(k, false);
                } catch (Exception ignored) { }
            }
        }

        private void offer(int flags, long pts, byte[] d) {
            ByteBuffer b = ByteBuffer.allocate(9 + d.length);
            b.put((byte) flags).putLong(pts).put(d);
            queue.offer(b.array());
        }

        private void writer() {
            while (running) {
                byte[] p;
                try { p = queue.poll(500, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { break; }
                DataOutputStream o = out;
                if (p == null || o == null) continue;
                try {
                    o.writeByte(2);
                    o.writeInt(p.length);
                    o.write(p);
                    o.flush();
                } catch (Exception e) {
                    if (out == o) out = null;
                }
            }
        }

        private static void frame(DataOutputStream o, int flags, long pts, byte[] d) throws Exception {
            o.writeByte(2);
            o.writeInt(9 + d.length);
            o.writeByte(flags);
            o.writeLong(pts);
            o.write(d);
        }

        void stop() {
            running = false;
            try { if (server != null) server.close(); } catch (Exception ignored) { }
            DataOutputStream o = out;
            out = null;
            if (o != null) try { o.close(); } catch (Exception ignored) { }
            if (cam != null) cam.close();
            new Handler(camThread.getLooper()).postDelayed(() -> {
                try { enc.stop(); } catch (Exception ignored) { }
                try { enc.release(); } catch (Exception ignored) { }
                try { if (encSurface != null) encSurface.release(); } catch (Exception ignored) { }
                camThread.quitSafely();
            }, 300);
        }

        void tune(float zoom, boolean torch) { if (cam != null) cam.tune(zoom, torch); }
    }

    @SuppressWarnings("deprecation")
    static int deviceDegrees(Context c) {
        try {
            WindowManager wm = (WindowManager) c.getSystemService(Context.WINDOW_SERVICE);
            return wm.getDefaultDisplay().getRotation() * 90;
        } catch (Exception e) { return 0; }
    }

    // ================================================================ el que recibe (motor)
    /** Recibe el video y lo decodifica en una superficie (la textura de la fuente en el compositor). */
    static final class Receiver {
        interface Listener { void card(int w, int h, int rot, boolean mirror); void state(String s); }

        private final String ip;
        private final Surface surface;
        private final Listener l;
        private volatile boolean running = true;
        private volatile Socket sock;

        Receiver(String ip, Surface s, Listener l) {
            this.ip = ip;
            this.surface = s;
            this.l = l;
            new Thread(this::run, "sy-recibir").start();
        }

        private void run() {
            while (running) {
                MediaCodec dec = null;
                try {
                    l.state("Conectando con la cámara del otro teléfono…");
                    Socket s = new Socket();
                    s.connect(new InetSocketAddress(ip, PORT), 3000);
                    s.setTcpNoDelay(true);
                    s.setReceiveBufferSize(512 * 1024);
                    s.setSoTimeout(8000);
                    sock = s;
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 64 * 1024));
                    MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                    while (running) {
                        int type = in.readUnsignedByte();
                        int len = in.readInt();
                        if (len < 0 || len > 8_000_000) throw new Exception("paquete raro");
                        byte[] d = new byte[len];
                        in.readFully(d);
                        if (type == 1) {
                            JSONObject c = new JSONObject(new String(d, StandardCharsets.UTF_8));
                            int w = c.optInt("w", 1280), h = c.optInt("h", 720);
                            boolean front = c.optBoolean("front");
                            int so = c.optInt("sensor", 90), dev = c.optInt("dev", 0);
                            int rot = front ? (so + dev) % 360 : (so - dev + 360) % 360;
                            l.card(w, h, rot, false);
                            if (dec != null) { try { dec.stop(); dec.release(); } catch (Exception ignored) { } }
                            MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
                            if (Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                            dec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                            try { dec.configure(f, surface, null, 0); }
                            catch (Exception e) {
                                dec.release();
                                dec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                                f.removeKey(MediaFormat.KEY_LOW_LATENCY);
                                dec.configure(f, surface, null, 0);
                            }
                            dec.start();
                            l.state(null);
                            continue;
                        }
                        if (type != 2 || dec == null || len < 9) continue;
                        int flags = d[0];
                        long pts = ByteBuffer.wrap(d, 1, 8).getLong();
                        int k = dec.dequeueInputBuffer(30000);
                        if (k >= 0) {
                            ByteBuffer b = dec.getInputBuffer(k);
                            if (b != null) {
                                b.clear();
                                int n = Math.min(len - 9, b.remaining());
                                b.put(d, 9, n);
                                dec.queueInputBuffer(k, 0, n, pts, (flags & 2) != 0 ? MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                                        : (flags & 1) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                            }
                        }
                        int o;
                        while ((o = dec.dequeueOutputBuffer(info, 0)) >= 0 || o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED)
                            if (o >= 0) dec.releaseOutputBuffer(o, true);
                    }
                } catch (Exception e) {
                    if (running) l.state("Esperando la cámara del otro teléfono…");
                } finally {
                    if (dec != null) try { dec.stop(); dec.release(); } catch (Exception ignored) { }
                    Socket s = sock;
                    sock = null;
                    if (s != null) try { s.close(); } catch (Exception ignored) { }
                }
                if (running) try { Thread.sleep(1000); } catch (InterruptedException e) { break; }
            }
        }

        void stop() {
            running = false;
            Socket s = sock;
            if (s != null) try { s.close(); } catch (Exception ignored) { }
        }
    }
}
