package cl.showyou;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Size;
import android.view.Surface;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * El motor (como el corazón de OBS): en su propio hilo con OpenGL dibuja la escena al aire en un lienzo del
 * tamaño de salida, mezcla la transición, y manda ese lienzo al codificador (transmisión / grabación) y a las
 * monitoras (vista previa y programa). Abre solo las cámaras que las escenas visibles necesitan.
 */
final class Engine implements AudioIn.Target {
    static final int PROGRAM = 0, PREVIEW = 1;

    private static Engine inst;

    static synchronized Engine get(Context c) {
        if (inst == null) inst = new Engine(c.getApplicationContext());
        return inst;
    }

    static Engine peek() { return inst; }

    interface Listener {
        void onLiveState(String state, boolean error);
        void onRecSaved(String where, android.net.Uri uri);
    }

    private final Context ctx;
    private HandlerThread th;
    private Handler gl;
    private Handler camH;
    private HandlerThread camThread;
    private Gl g;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();

    volatile Studio.Snap snap;
    private volatile int W = 1280, H = 720, fps = 30, kbps = 2500, akbps = 128;
    private volatile boolean on, uiActive = true;
    volatile int devRot;
    final AudioIn audio = new AudioIn(this);
    volatile Listener listener;

    // salidas
    private volatile Encoder enc;
    private EGLSurface encSurf;
    private volatile Rtmp rtmp;
    private volatile Mp4 mp4;
    volatile String liveState = "", recError;
    volatile boolean liveError;

    // lienzos
    private Gl.Fbo progF, oldF, mixF, prevF, thumbF;
    private String shownCur, oldScene;
    private long transStart;
    private int transMs;
    private String transType = "fade";

    // monitoras
    private static final class Display { Surface s; EGLSurface es; int which; }
    private final ArrayList<Display> displays = new ArrayList<>();

    // fuentes
    private final HashMap<String, Src> srcs = new HashMap<>();
    private long frameNo;
    volatile float fpsReal;
    private int fpsCount;
    private long fpsAt;

    // otro teléfono y pantalla
    private static volatile MediaProjection projection;
    private VirtualDisplay vdisplay;
    private SurfaceTexture vdTexture;
    private volatile String remoteWanted;
    volatile String remoteState;
    volatile boolean wantThumbs;
    private long lastThumb;
    private volatile boolean thumbBusy;

    private Engine(Context c) { ctx = c; }

    @Override public Encoder encoder() { return enc; }

    // ================================================================ encender / apagar
    synchronized void start() {
        if (on) return;
        on = true;
        th = new HandlerThread("sy-motor");
        th.start();
        gl = new Handler(th.getLooper());
        camThread = new HandlerThread("sy-camaras");
        camThread.start();
        camH = new Handler(camThread.getLooper());
        gl.post(() -> {
            g = new Gl();
            g.init();
            makeCanvases();
            nextAt = SystemClock.uptimeMillis();
            gl.post(tick);
        });
        audio.start();
    }

    synchronized void shutdown() {
        if (!on) return;
        on = false;
        stopLive();
        stopRec();
        audio.stop();
        final HandlerThread t = th;
        final HandlerThread ct = camThread;
        gl.post(() -> {
            for (Src s : srcs.values()) s.release();
            srcs.clear();
            stopScreen();
            for (Display d : displays) g.destroy(d.es);
            displays.clear();
            dropEncoder(true);
            releaseCanvases();
            g.release();
            t.quitSafely();
            ct.quitSafely();
        });
        inst = null;
    }

    boolean isOn() { return on; }

    /** La pantalla de la app está a la vista (si no, y no se transmite ni graba, se sueltan las cámaras). */
    void setUiActive(boolean a) { uiActive = a; }

    boolean busy() { return rtmp != null || mp4 != null; }

    void setSnap(Studio.Snap s) {
        snap = s;
        audio.micVol = s.micVol; audio.micMute = s.micMute;
        audio.appVol = s.appVol; audio.appMute = s.appMute;
    }

    /** Tamaño de salida, cuadros por segundo y tasas. Solo cambia el lienzo si no se está transmitiendo ni grabando. */
    void setOutput(int w, int h, int f, int vk, int ak) {
        kbps = vk; akbps = ak;
        if (busy()) return;
        if (w == W && h == H && f == fps) return;
        W = w; H = h; fps = f;
        if (gl != null) gl.post(() -> { releaseCanvases(); makeCanvases(); });
    }

    int width() { return W; }
    int height() { return H; }

    private void makeCanvases() {
        progF = new Gl.Fbo(W, H);
        oldF = new Gl.Fbo(W, H);
        mixF = new Gl.Fbo(W, H);
        prevF = new Gl.Fbo(W, H);
        float s = 384f / Math.max(W, H);
        thumbF = new Gl.Fbo(Math.round(W * s) & ~1, Math.round(H * s) & ~1);
    }

    private void releaseCanvases() {
        for (Gl.Fbo f : new Gl.Fbo[]{progF, oldF, mixF, prevF, thumbF}) if (f != null) f.release();
        progF = oldF = mixF = prevF = thumbF = null;
    }

    // ================================================================ monitoras
    void addDisplay(Surface s, int which) {
        if (gl == null) return;
        gl.post(() -> {
            for (Display d : displays) if (d.s == s) { d.which = which; return; }
            Display d = new Display();
            d.s = s;
            d.which = which;
            try { d.es = g.window(s); } catch (Exception e) { return; }
            displays.add(d);
        });
    }

    /** Hay que esperar: la superficie deja de existir apenas vuelve esta llamada. */
    void removeDisplay(Surface s) {
        if (gl == null || !on) return;
        CountDownLatch done = new CountDownLatch(1);
        gl.post(() -> {
            for (Iterator<Display> it = displays.iterator(); it.hasNext(); ) {
                Display d = it.next();
                if (d.s == s) { g.destroy(d.es); it.remove(); }
            }
            done.countDown();
        });
        try { done.await(800, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
    }

    // ================================================================ salidas
    void startLive(String url, String key) {
        if (rtmp != null || gl == null) return;
        Rtmp r = new Rtmp(url, key, kbps, (st, err) -> {
            liveState = st;
            liveError = err;
            if ("EN VIVO".equals(st)) { Encoder e = enc; if (e != null) e.requestKey(); }
            Listener l = listener;
            if (l != null) main.post(() -> l.onLiveState(st, err));
        });
        rtmp = r;
        liveState = "Conectando…";
        liveError = false;
        gl.post(() -> {
            if (!ensureEncoder()) { rtmp = null; liveState = "El codificador de video no partió"; liveError = true; return; }
            r.size(W, H, fps);
            enc.addSink(r);
            r.start();
        });
    }

    void stopLive() {
        final Rtmp r = rtmp;
        if (r == null) return;
        rtmp = null;
        liveState = "";
        r.stop();
        if (gl != null) gl.post(() -> { Encoder e = enc; if (e != null) e.removeSink(r); dropEncoder(false); });
    }

    boolean live() { return rtmp != null; }

    Rtmp rtmp() { return rtmp; }

    void startRec() {
        if (mp4 != null || gl == null) return;
        final Mp4 m;
        try { m = new Mp4(ctx); } catch (Exception e) { recError = "No se pudo crear el archivo: " + e.getMessage(); return; }
        recError = null;
        mp4 = m;
        gl.post(() -> {
            if (!ensureEncoder()) { mp4 = null; m.stop(); recError = "El codificador de video no partió"; return; }
            enc.addSink(m);
        });
    }

    void stopRec() {
        final Mp4 m = mp4;
        if (m == null) return;
        mp4 = null;
        if (gl == null) return;
        gl.post(() -> {
            Encoder e = enc;
            if (e != null) e.removeSink(m);
            bg.execute(() -> {
                String where = m.stop();
                Listener l = listener;
                if (l != null) main.post(() -> l.onRecSaved(where, m.uri()));
            });
            dropEncoder(false);
        });
    }

    boolean recording() { return mp4 != null; }

    Mp4 mp4() { return mp4; }

    private boolean ensureEncoder() {
        if (enc != null) return true;
        try {
            Encoder e = new Encoder(W, H, fps, kbps, akbps);
            encSurf = g.window(e.surface());
            enc = e;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void dropEncoder(boolean force) {
        Encoder e = enc;
        if (e == null) return;
        if (!force && (rtmp != null || mp4 != null)) return;
        enc = null;
        g.destroy(encSurf);
        encSurf = null;
        bg.execute(e::release);
    }

    // ================================================================ cuadro a cuadro
    private long nextAt;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!on) return;
            try { frame(); } catch (Exception ignored) { }
            long now = SystemClock.uptimeMillis();
            nextAt += Math.max(1, 1000 / Math.max(1, fps));
            if (nextAt < now - 100) nextAt = now; // muy atrasado: se vuelve a sincronizar
            gl.postAtTime(this, idle() ? now + 250 : nextAt);
        }
    };

    /**
     * Dormido solo si nadie mira ni se transmite. Si el panel de abajo está mirando o se captura la pantalla
     * (modo juego: Show You queda detrás del juego), sigue trabajando.
     */
    private boolean idle() {
        return !uiActive && enc == null && displays.isEmpty() && !wantThumbs && projection == null;
    }

    private void frame() {
        Studio.Snap s = snap;
        if (s == null || progF == null) return;
        frameNo++;
        long now = System.nanoTime();
        if (idle()) { sweep(true); return; } // nadie mira ni se transmite: se sueltan las cámaras

        if (!s.cur.equals(shownCur)) { // cambió la escena al aire: transición
            if (shownCur != null && s.transMs > 0 && !"cut".equals(s.transType) && s.scene(shownCur) != null) {
                oldScene = shownCur;
                transStart = now;
                transMs = s.transMs;
                transType = s.transType;
            } else oldScene = null;
            shownCur = s.cur;
        }
        for (Src src : srcs.values()) src.latch();

        Studio.Scene cur = s.scene(s.cur);
        renderScene(cur, progF);
        Gl.Fbo out = progF;
        if (oldScene != null) {
            float t = (now - transStart) / 1e6f / Math.max(1, transMs);
            if (t >= 1) oldScene = null;
            else {
                renderScene(s.scene(oldScene), oldF);
                mixF.bind();
                g.target(W, H);
                Gl.clear(0, 0, 0);
                float e = t * t * (3 - 2 * t); // suave
                if ("slide".equals(transType)) {
                    g.tex(oldF.tex, false, Gl.FLIP, -e * W, 0, W, H, 1);
                    g.tex(progF.tex, false, Gl.FLIP, (1 - e) * W, 0, W, H, 1);
                } else {
                    g.tex(oldF.tex, false, Gl.FLIP, 0, 0, W, H, 1);
                    g.tex(progF.tex, false, Gl.FLIP, 0, 0, W, H, e);
                }
                out = mixF;
            }
        }
        boolean showPrev = s.studio && !s.edit.equals(s.cur);
        if (showPrev) renderScene(s.scene(s.edit), prevF);

        // codificador
        if (encSurf != null && g.current(encSurf)) {
            Gl.screen(W, H);
            g.target(W, H);
            Gl.clear(0, 0, 0);
            g.tex(out.tex, false, Gl.FLIP, 0, 0, W, H, 1);
            g.stamp(encSurf, now);
            g.swap(encSurf);
        }
        // monitoras
        for (Display d : displays) {
            if (!g.current(d.es)) continue;
            int[] sz = g.size(d.es);
            Gl.screen(sz[0], sz[1]);
            g.target(sz[0], sz[1]);
            Gl.clear(0.07f, 0.08f, 0.09f);
            float sc = Math.min(sz[0] / (float) W, sz[1] / (float) H);
            float dw = W * sc, dh = H * sc, dx = (sz[0] - dw) / 2, dy = (sz[1] - dh) / 2;
            boolean isPrev = d.which == PREVIEW && s.studio;
            Gl.Fbo f = isPrev ? (showPrev ? prevF : out) : out;
            g.tex(f.tex, false, Gl.FLIP, dx, dy, dw, dh, 1);
            boolean editable = isPrev || !s.studio;
            if (editable) outline(s, d.which == PREVIEW ? s.edit : s.cur, dx, dy, sc);
            g.swap(d.es);
        }
        // miniatura para el panel del otro teléfono
        if (wantThumbs && !thumbBusy && System.currentTimeMillis() - lastThumb > 300) {
            lastThumb = System.currentTimeMillis();
            thumb(out);
        }
        g.offscreen();
        sweep(false);
        fpsCount++;
        long ms = System.currentTimeMillis();
        if (ms - fpsAt >= 1000) { fpsReal = fpsCount * 1000f / (ms - fpsAt); fpsCount = 0; fpsAt = ms; }
    }

    private void outline(Studio.Snap s, String sceneId, float dx, float dy, float sc) {
        Studio.Scene sc0 = s.scene(sceneId);
        if (sc0 == null || s.sel == null) return;
        for (Studio.Item it : sc0.items) {
            if (!it.id.equals(s.sel) || !it.vis) continue;
            float x = dx + it.x * W * sc, y = dy + it.y * H * sc, w = it.w * W * sc, h = it.h * H * sc;
            g.frame(x, y, w, h, 3, 0xFFF57C1F);
            float k = 12;
            for (float[] p : new float[][]{{x, y}, {x + w, y}, {x, y + h}, {x + w, y + h}})
                g.fill(p[0] - k / 2, p[1] - k / 2, k, k, 0xFFFFFFFF);
        }
    }

    private void renderScene(Studio.Scene sc, Gl.Fbo f) {
        f.bind();
        g.target(W, H);
        Gl.clear(0, 0, 0);
        if (sc == null) return;
        for (Studio.Item it : sc.items) {
            if (!it.vis) continue;
            float x = it.x * W, y = it.y * H, w = it.w * W, h = it.h * H;
            if (w < 1 || h < 1) continue;
            if ("color".equals(it.kind)) { g.fill(x, y, w, h, mulAlpha(it.color, it.alpha)); continue; }
            Src src = source(it);
            if (src == null || !src.ready) {
                if (!"text".equals(it.kind) && !"img".equals(it.kind)) placeholder(src, it, x, y, w, h);
                continue;
            }
            src.used = frameNo;
            draw(src, it, x, y, w, h);
        }
    }

    private static int mulAlpha(int c, float a) {
        int al = Math.round(((c >>> 24) & 255) * Math.max(0, Math.min(1, a)));
        return (al << 24) | (c & 0xFFFFFF);
    }

    private final float[] cm = new float[16], tm = new float[16];

    /** Coloca la fuente en su rectángulo: recorte (cubrir), barras (ajustar) o estirar; giro y espejo. */
    private void draw(Src src, Studio.Item it, float x, float y, float w, float h) {
        int rot = ((src.rot + it.rot) % 360 + 360) % 360;
        float cw = src.cw, ch = src.ch;
        float dw = rot % 180 == 90 ? ch : cw, dh = rot % 180 == 90 ? cw : ch;
        float ra = w / h, ca = dw / dh, fx = 1, fy = 1;
        String fit = "text".equals(it.kind) ? "contain" : it.fit;
        if ("contain".equals(fit)) {
            if (ca > ra) { float nh = w / ca; y += (h - nh) / 2; h = nh; }
            else { float nw = h * ca; x += (w - nw) / 2; w = nw; }
        } else if (!"stretch".equals(fit)) {
            if (ca > ra) fx = ra / ca; else fy = ca / ra;
        }
        // (u, v) del rectángulo → contenido sin girar. Afín: x' = a x + b y + c ; y' = d x + e y + f
        float a = fx, b = 0, c = 0.5f - fx / 2, d = 0, e = fy, f = 0.5f - fy / 2;
        if (it.mirror ^ src.mirror) { a = -a; b = -b; c = 1 - c; }
        float na, nb, nc, nd, ne, nf;
        switch (rot) {
            case 90: na = d; nb = e; nc = f; nd = -a; ne = -b; nf = 1 - c; break;    // c = (dy, 1 − dx)
            case 180: na = -a; nb = -b; nc = 1 - c; nd = -d; ne = -e; nf = 1 - f; break;
            case 270: na = -d; nb = -e; nc = 1 - f; nd = a; ne = b; nf = c; break;   // c = (1 − dy, dx)
            default: na = a; nb = b; nc = c; nd = d; ne = e; nf = f;
        }
        Matrix.setIdentityM(cm, 0);
        cm[0] = na; cm[4] = nb; cm[12] = nc;
        cm[1] = nd; cm[5] = ne; cm[13] = nf;
        Matrix.multiplyMM(tm, 0, src.base, 0, cm, 0);
        g.tex(src.tex, src.oes, tm, x, y, w, h, Math.max(0, Math.min(1, it.alpha)));
    }

    private void placeholder(Src src, Studio.Item it, float x, float y, float w, float h) {
        g.fill(x, y, w, h, 0xFF1C2126);
        String msg = src != null && src.msg != null ? src.msg : "Preparando " + it.name + "…";
        Src m = message(msg);
        if (m == null || !m.ready) return;
        m.used = frameNo;
        float mw = Math.min(w * 0.9f, m.cw * (H / 720f)), mh = mw * m.ch / m.cw;
        if (mh > h * 0.5f) { mh = h * 0.5f; mw = mh * m.cw / m.ch; }
        g.tex(m.tex, false, Gl.IDENT, x + (w - mw) / 2, y + (h - mh) / 2, mw, mh, 1);
    }

    /** Libera lo que ya no se usa (las cámaras a los ~1,5 s, para que una transición no las corte). */
    private void sweep(boolean all) {
        long limit = Math.max(30, fps * 3 / 2);
        for (Iterator<Map.Entry<String, Src>> i = srcs.entrySet().iterator(); i.hasNext(); ) {
            Src s = i.next().getValue();
            if (all || frameNo - s.used > limit) { s.release(); i.remove(); }
        }
        // cámara del otro teléfono
        String want = null;
        for (String k : srcs.keySet()) if (k.startsWith("rcam:")) want = k.substring(5);
        if (want == null ? remoteWanted != null : !want.equals(remoteWanted)) {
            remoteWanted = want;
            final String w = want;
            main.post(() -> {
                JSONObject m = new JSONObject();
                try { m.put("t", w == null ? "syLendOff" : "syLend"); if (w != null) m.put("cam", w); } catch (Exception ignored) { }
                LinkService.send(m);
            });
        }
    }

    // ================================================================ fuentes
    abstract static class Src {
        int tex, cw = 16, ch = 9, rot;
        boolean oes, ready, mirror;
        final float[] base = new float[16];
        volatile String msg;
        long used;

        void latch() { }

        abstract void release();
    }

    private Src source(Studio.Item it) {
        String key;
        switch (it.kind) {
            case "cam": key = "cam:" + it.src; break;
            case "rcam": key = "rcam:" + it.src; break;
            case "screen": key = "screen"; break;
            case "img": key = "img:" + it.img; break;
            case "text": key = "text:" + it.id; break;
            default: return null;
        }
        Src s = srcs.get(key);
        if (s instanceof TextSrc && !((TextSrc) s).look.equals(it.look)) { s.release(); srcs.remove(key); s = null; }
        // la cámara del otro teléfono se pidió antes de que se conectaran: se vuelve a armar
        if (s instanceof RemoteSrc && ((RemoteSrc) s).rx == null && LinkService.peer() != null) { s.release(); srcs.remove(key); s = null; }
        if (s == null) {
            switch (it.kind) {
                case "cam": s = new CamSrc(it.src); break;
                case "rcam": s = new RemoteSrc(it.src); break;
                case "screen": s = new ScreenSrc(); break;
                case "img": s = new ImageSrc(it.img); break;
                default: s = new TextSrc(it); break;
            }
            srcs.put(key, s);
        }
        s.used = frameNo;
        if (s instanceof CamSrc) ((CamSrc) s).tune(it.zoom, it.torch);
        return s;
    }

    /** Cámara de este teléfono. */
    private final class CamSrc extends Src {
        final String id;
        SurfaceTexture st;
        Surface surface;
        Cams.Open open;
        volatile boolean fresh, failed;
        long failAt;
        float zoom = 1;
        boolean torch;

        CamSrc(String id) {
            this.id = id;
            oes = true;
            tex = Gl.oesTexture();
            st = new SurfaceTexture(tex);
            Size sz = Cams.pick(ctx, id, SurfaceTexture.class, Math.max(W, H), Math.min(W, H));
            st.setDefaultBufferSize(sz.getWidth(), sz.getHeight());
            Cams.Info info = Cams.find(ctx, id);
            // la textura ya viene derecha para el teléfono parado: ancho y alto según el sensor
            boolean turned = info == null || info.sensor % 180 == 90;
            cw = turned ? sz.getHeight() : sz.getWidth();
            ch = turned ? sz.getWidth() : sz.getHeight();
            rot = (360 - devRot) % 360; // el teléfono está acostado: se compensa
            st.setOnFrameAvailableListener(t -> fresh = true, gl);
            surface = new Surface(st);
            msg = info == null ? "Esta cámara ya no existe" : "Abriendo " + info.name + "…";
            if (info != null) openCam();
        }

        private void openCam() {
            failed = false;
            open = new Cams.Open(ctx, id, surface, fps, camH, new Cams.Callback() {
                @Override public void opened() { msg = "Esperando imagen…"; }
                @Override public void failed(String why) { msg = why; failed = true; failAt = SystemClock.uptimeMillis(); }
            });
            open.tune(zoom, torch);
        }

        void tune(float z, boolean t) {
            zoom = z; torch = t;
            if (open != null) open.tune(z, t);
        }

        @Override void latch() {
            rot = (360 - devRot) % 360;
            if (failed && SystemClock.uptimeMillis() - failAt > 2000) { // se libera alguna: probar otra vez
                if (open != null) open.close();
                openCam();
            }
            if (!fresh) return;
            fresh = false;
            try {
                st.updateTexImage();
                float[] m = new float[16];
                st.getTransformMatrix(m);
                Matrix.multiplyMM(base, 0, m, 0, Gl.FLIP, 0);
                ready = true;
            } catch (Exception ignored) { }
        }

        @Override void release() {
            if (open != null) open.close();
            final SurfaceTexture s = st;
            final Surface sf = surface;
            final int t = tex;
            // la cámara se cierra en su hilo: la textura se suelta un poco después
            gl.postDelayed(() -> { try { sf.release(); s.release(); } catch (Exception ignored) { } Gl.deleteTexture(t); }, 400);
        }
    }

    /** Cámara del otro teléfono (llega como video por el WiFi). */
    private final class RemoteSrc extends Src {
        SurfaceTexture st;
        Surface surface;
        RemoteCam.Receiver rx;
        volatile boolean fresh;

        RemoteSrc(String cam) {
            oes = true;
            tex = Gl.oesTexture();
            st = new SurfaceTexture(tex);
            st.setDefaultBufferSize(1280, 720);
            st.setOnFrameAvailableListener(t -> fresh = true, gl);
            surface = new Surface(st);
            cw = 1280; ch = 720;
            String ip = LinkService.peer();
            msg = ip == null ? "El otro teléfono no está conectado" : "Pidiendo la cámara del otro teléfono…";
            if (ip != null) rx = new RemoteCam.Receiver(ip, surface, new RemoteCam.Receiver.Listener() {
                @Override public void card(int w, int h, int r, boolean m) {
                    gl.post(() -> { cw = w; ch = h; rot = r; mirror = m; st.setDefaultBufferSize(w, h); });
                }

                @Override public void state(String s) { msg = s; remoteState = s; }
            });
        }

        @Override void latch() {
            if (!fresh) return;
            fresh = false;
            try {
                st.updateTexImage();
                float[] m = new float[16];
                st.getTransformMatrix(m);
                Matrix.multiplyMM(base, 0, m, 0, Gl.FLIP, 0);
                ready = true;
            } catch (Exception ignored) { }
        }

        @Override void release() {
            if (rx != null) rx.stop();
            final SurfaceTexture s = st;
            final Surface sf = surface;
            final int t = tex;
            gl.postDelayed(() -> { try { sf.release(); s.release(); } catch (Exception ignored) { } Gl.deleteTexture(t); }, 300);
        }
    }

    /** Pantalla de este teléfono (captura con permiso). */
    private final class ScreenSrc extends Src {
        boolean fresh;

        ScreenSrc() {
            oes = true;
            msg = "Toca ☰ › Capturar la pantalla";
        }

        @Override void latch() {
            if (vdTexture == null) { ready = false; return; }
            tex = screenTex;
            cw = screenW;
            ch = screenH;
            if (!screenFresh) return;
            screenFresh = false;
            try {
                vdTexture.updateTexImage();
                float[] m = new float[16];
                vdTexture.getTransformMatrix(m);
                Matrix.multiplyMM(base, 0, m, 0, Gl.FLIP, 0);
                ready = true;
            } catch (Exception ignored) { }
        }

        @Override void release() { } // la captura sigue hasta que se detenga
    }

    private int screenTex, screenW, screenH;
    private volatile boolean screenFresh;

    /** Imagen (archivo en files/imagenes). */
    private final class ImageSrc extends Src {
        ImageSrc(String file) {
            File f = new File(new File(ctx.getFilesDir(), "imagenes"), file);
            Bitmap b = BitmapFactory.decodeFile(f.getPath());
            if (b == null) { msg = "Falta la imagen"; return; }
            tex = Gl.bitmapTexture(b);
            cw = b.getWidth(); ch = b.getHeight();
            b.recycle();
            Matrix.setIdentityM(base, 0);
            ready = true;
        }

        @Override void release() { Gl.deleteTexture(tex); }
    }

    /** Texto (dibujado una vez en una imagen; se rehace si cambia). */
    private final class TextSrc extends Src {
        final String look;

        TextSrc(Studio.Item it) {
            look = it.look;
            Bitmap b = textBitmap(it.text.isEmpty() ? " " : it.text, it.fg, it.bg, 96);
            tex = Gl.bitmapTexture(b);
            cw = b.getWidth(); ch = b.getHeight();
            b.recycle();
            Matrix.setIdentityM(base, 0);
            ready = true;
        }

        @Override void release() { Gl.deleteTexture(tex); }
    }

    private Src message(String text) {
        Src s = srcs.get("msg:" + text);
        if (s != null) return s;
        Bitmap b = textBitmap(text, 0xFFB0BEC5, 0, 34);
        final int t = Gl.bitmapTexture(b);
        Src m = new Src() { @Override void release() { Gl.deleteTexture(tex); } };
        m.tex = t;
        m.cw = b.getWidth(); m.ch = b.getHeight();
        b.recycle();
        Matrix.setIdentityM(m.base, 0);
        m.ready = true;
        srcs.put("msg:" + text, m);
        return m;
    }

    static Bitmap textBitmap(String text, int fg, int bg, float size) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTextSize(size);
        p.setColor(fg);
        p.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        String[] lines = text.split("\n");
        float w = 1;
        for (String l : lines) w = Math.max(w, p.measureText(l));
        Paint.FontMetrics fm = p.getFontMetrics();
        float lh = fm.descent - fm.ascent;
        float pad = size * 0.35f;
        int bw = (int) Math.ceil(w + pad * 2), bh = (int) Math.ceil(lh * lines.length + pad * 2);
        Bitmap b = Bitmap.createBitmap(Math.min(bw, 4096), Math.min(bh, 4096), Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        if ((bg >>> 24) != 0) {
            Paint bp = new Paint(Paint.ANTI_ALIAS_FLAG);
            bp.setColor(bg);
            c.drawRoundRect(new RectF(0, 0, bw, bh), pad, pad, bp);
        }
        Paint sh = new Paint(p);
        sh.setColor(0x66000000);
        for (int i = 0; i < lines.length; i++) {
            float y = pad - fm.ascent + i * lh;
            if ((bg >>> 24) == 0) c.drawText(lines[i], pad + 2, y + 2, sh);
            c.drawText(lines[i], pad, y, p);
        }
        return b;
    }

    // ================================================================ captura de pantalla
    void setProjection(MediaProjection p) {
        projection = p;
        audio.startApp(p);
        if (gl == null) return;
        gl.post(this::startScreen);
    }

    static boolean hasProjection() { return projection != null; }

    private void startScreen() {
        MediaProjection p = projection;
        if (p == null || vdisplay != null) return;
        try {
            android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            int[] sz = screenSize();
            screenW = sz[0];
            screenH = sz[1];
            screenTex = Gl.oesTexture();
            vdTexture = new SurfaceTexture(screenTex);
            vdTexture.setDefaultBufferSize(screenW, screenH);
            vdTexture.setOnFrameAvailableListener(t -> screenFresh = true, gl);
            p.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() { gl.post(Engine.this::stopScreen); }
            }, gl);
            vdisplay = p.createVirtualDisplay("Show You", screenW, screenH, dm.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, new Surface(vdTexture), null, gl);
            // si el juego gira la pantalla, la captura cambia de forma con ella (si no, queda chica con barras)
            DisplayManager dmgr = ctx.getSystemService(DisplayManager.class);
            rotWatch = new DisplayManager.DisplayListener() {
                @Override public void onDisplayAdded(int id) { }
                @Override public void onDisplayRemoved(int id) { }
                @Override public void onDisplayChanged(int id) { if (id == android.view.Display.DEFAULT_DISPLAY) resizeScreen(); }
            };
            dmgr.registerDisplayListener(rotWatch, gl);
            main.post(() -> Control.screenStarted(ctx));
        } catch (Exception e) {
            stopScreen();
        }
    }

    private DisplayManager.DisplayListener rotWatch;

    /** Tamaño real de la pantalla (con barras del sistema), con el lado largo en 1280 como máximo. */
    @SuppressWarnings("deprecation")
    private int[] screenSize() {
        android.graphics.Point p = new android.graphics.Point();
        try {
            ctx.getSystemService(DisplayManager.class).getDisplay(android.view.Display.DEFAULT_DISPLAY).getRealSize(p);
        } catch (Exception e) {
            android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            p.set(dm.widthPixels, dm.heightPixels);
        }
        float k = Math.min(1f, 1280f / Math.max(p.x, p.y));
        return new int[]{Math.max(2, Math.round(p.x * k) & ~1), Math.max(2, Math.round(p.y * k) & ~1)};
    }

    private void resizeScreen() {
        if (vdisplay == null || vdTexture == null) return;
        int[] sz = screenSize();
        if (sz[0] == screenW && sz[1] == screenH) return;
        try {
            vdTexture.setDefaultBufferSize(sz[0], sz[1]);
            vdisplay.resize(sz[0], sz[1], ctx.getResources().getDisplayMetrics().densityDpi);
            screenW = sz[0];
            screenH = sz[1];
        } catch (Exception ignored) { }
    }

    private void stopScreen() {
        if (rotWatch != null) try { ctx.getSystemService(DisplayManager.class).unregisterDisplayListener(rotWatch); } catch (Exception ignored) { }
        rotWatch = null;
        if (vdisplay != null) try { vdisplay.release(); } catch (Exception ignored) { }
        vdisplay = null;
        if (vdTexture != null) try { vdTexture.release(); } catch (Exception ignored) { }
        vdTexture = null;
        if (screenTex != 0) Gl.deleteTexture(screenTex);
        screenTex = 0;
        MediaProjection p = projection;
        projection = null;
        audio.stopApp();
        if (p != null) try { p.stop(); } catch (Exception ignored) { }
    }

    void stopProjection() { if (gl != null) gl.post(this::stopScreen); }

    // ================================================================ miniatura
    private void thumb(Gl.Fbo src) {
        thumbF.bind();
        g.target(thumbF.w, thumbF.h);
        Gl.clear(0, 0, 0);
        g.tex(src.tex, false, Gl.FLIP, 0, 0, thumbF.w, thumbF.h, 1);
        final int w = thumbF.w, h = thumbF.h;
        final ByteBuffer buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder());
        GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf);
        thumbBusy = true;
        bg.execute(() -> {
            try {
                Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                buf.rewind();
                b.copyPixelsFromBuffer(buf);
                android.graphics.Matrix flip = new android.graphics.Matrix();
                flip.preScale(1, -1); // GL lee de abajo hacia arriba
                Bitmap up = Bitmap.createBitmap(b, 0, 0, w, h, flip, false);
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                up.compress(Bitmap.CompressFormat.JPEG, 60, o);
                b.recycle();
                up.recycle();
                String d = android.util.Base64.encodeToString(o.toByteArray(), android.util.Base64.NO_WRAP);
                JSONObject m = new JSONObject();
                m.put("t", "syThumb");
                m.put("d", d);
                main.post(() -> LinkService.send(m));
            } catch (Exception ignored) {
            } finally { thumbBusy = false; }
        });
    }

    // ================================================================ estado para la interfaz
    private long statAt, statBytes;
    private float kbpsReal;

    /** Resumen para la barra de estado y para el panel del otro teléfono. */
    JSONObject stats() {
        JSONObject o = new JSONObject();
        try {
            Rtmp r = rtmp;
            long now = System.currentTimeMillis();
            if (r != null) {
                long b = r.sentBytes.get();
                if (statAt > 0 && now > statAt) kbpsReal = (b - statBytes) * 8f / (now - statAt);
                statAt = now;
                statBytes = b;
                o.put("live", true);
                o.put("liveSec", r.liveSince == 0 ? 0 : (now - r.liveSince) / 1000);
                o.put("kbps", Math.round(kbpsReal));
                o.put("drop", r.dropped.get());
                o.put("on", r.live());
            } else { statAt = 0; o.put("live", false); }
            o.put("state", liveState);
            o.put("err", liveError);
            Mp4 m = mp4;
            o.put("rec", m != null);
            if (m != null) o.put("recSec", (now - m.since) / 1000);
            if (recError != null) o.put("recErr", recError);
            o.put("fps", Math.round(fpsReal));
            o.put("mic", audio.micPeak);
            o.put("app", audio.appPeak);
            o.put("hasApp", audio.hasApp());
            o.put("screen", projection != null);
            if (audio.micErr != null) o.put("micErr", audio.micErr);
            o.put("w", W);
            o.put("h", H);
        } catch (Exception ignored) { }
        return o;
    }
}
