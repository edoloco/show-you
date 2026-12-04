package cl.showyou;

import android.annotation.SuppressLint;
import android.content.Context;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

import org.json.JSONObject;

/**
 * Monitora: muestra el programa (lo que sale al aire) o la vista previa (modo estudio), dibujada por el motor.
 * Si muestra la escena en edición, con el dedo se elige una fuente, se arrastra, y con dos dedos se agranda o
 * achica (se pega a los bordes y al centro). Doble toque = pantalla completa / volver.
 */
final class MonitorView extends SurfaceView implements SurfaceHolder.Callback {
    interface Host {
        void monitorOp(JSONObject op, boolean drag);
        Studio.Snap monitorSnap();
    }

    final int which;
    private final Host host;
    private android.view.Surface surface;

    MonitorView(Context c, int which, Host h) {
        super(c);
        this.which = which;
        this.host = h;
        getHolder().addCallback(this);
    }

    @Override public void surfaceCreated(SurfaceHolder h) {
        surface = h.getSurface();
        Engine e = Engine.peek();
        if (e != null) e.addDisplay(surface, which);
    }

    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { }

    @Override public void surfaceDestroyed(SurfaceHolder h) {
        Engine e = Engine.peek();
        if (e != null && surface != null) e.removeDisplay(surface);
        surface = null;
    }

    // ================================================================ tocar
    private String itemId, sceneId;
    private float sx, sy, ix, iy, iw, ih, dist0, cx0, cy0;
    private boolean moved, pinch;
    private long lastTap;

    private boolean editable(Studio.Snap s) { return which == Engine.PREVIEW ? s.studio : !s.studio; }

    /** Rectángulo del lienzo dentro de la vista (con barras), igual que lo dibuja el motor. */
    private float[] canvas() {
        Engine e = Engine.peek();
        float W = e == null ? 1280 : e.width(), H = e == null ? 720 : e.height();
        float sc = Math.min(getWidth() / W, getHeight() / H);
        float dw = W * sc, dh = H * sc;
        return new float[]{(getWidth() - dw) / 2, (getHeight() - dh) / 2, dw, dh};
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override public boolean onTouchEvent(MotionEvent ev) {
        Studio.Snap s = host.monitorSnap();
        if (s == null || !editable(s)) return false;
        float[] c = canvas();
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                float u = (ev.getX() - c[0]) / c[2], v = (ev.getY() - c[1]) / c[3];
                sceneId = which == Engine.PREVIEW ? s.edit : s.cur;
                Studio.Scene sc = s.scene(sceneId);
                Studio.Item hit = null;
                // primero la elegida (para poder moverla aunque esté tapada), después de arriba hacia abajo
                if (sc != null) {
                    for (Studio.Item it : sc.items) if (it.id.equals(s.sel) && it.vis && inside(it, u, v)) hit = it;
                    for (int i = sc.items.length - 1; hit == null && i >= 0; i--) {
                        Studio.Item it = sc.items[i];
                        if (it.vis && inside(it, u, v)) hit = it;
                    }
                }
                if (hit == null) { itemId = null; return true; }
                itemId = hit.id;
                if (!hit.id.equals(s.sel)) send(op("sel").put2("id", hit.id), false);
                sx = ev.getX(); sy = ev.getY();
                ix = hit.x; iy = hit.y; iw = hit.w; ih = hit.h;
                moved = false; pinch = false;
                long now = System.currentTimeMillis();
                if (now - lastTap < 320) { fullToggle(hit); itemId = null; }
                lastTap = now;
                return true;
            }
            case MotionEvent.ACTION_POINTER_DOWN:
                if (itemId == null || ev.getPointerCount() < 2) return true;
                pinch = true;
                dist0 = spread(ev);
                Studio.Item it = current(s);
                if (it != null) { ix = it.x; iy = it.y; iw = it.w; ih = it.h; }
                cx0 = ix + iw / 2; cy0 = iy + ih / 2;
                return true;
            case MotionEvent.ACTION_MOVE: {
                if (itemId == null) return true;
                if (pinch && ev.getPointerCount() >= 2) {
                    float k = spread(ev) / Math.max(1, dist0);
                    float nw = Math.max(0.03f, Math.min(4, iw * k)), nh = Math.max(0.03f, Math.min(4, ih * k));
                    set(cx0 - nw / 2, cy0 - nh / 2, nw, nh, true);
                    moved = true;
                    return true;
                }
                if (pinch) return true;
                float dx = (ev.getX() - sx) / c[2], dy = (ev.getY() - sy) / c[3];
                if (!moved && Math.hypot(ev.getX() - sx, ev.getY() - sy) < 8) return true;
                moved = true;
                float nx = snap(ix + dx, iw), ny = snap(iy + dy, ih);
                set(nx, ny, iw, ih, true);
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP:
                if (pinch) { // con un dedo se sigue arrastrando desde aquí
                    Studio.Item cur = current(s);
                    if (cur != null) { ix = cur.x; iy = cur.y; iw = cur.w; ih = cur.h; }
                    int keep = ev.getActionIndex() == 0 ? 1 : 0;
                    sx = ev.getX(keep); sy = ev.getY(keep);
                    pinch = false;
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (itemId != null && moved) {
                    Studio.Item cur = current(s);
                    if (cur != null) set(cur.x, cur.y, cur.w, cur.h, false);
                }
                itemId = null;
                return true;
        }
        return true;
    }

    private Studio.Item current(Studio.Snap s) {
        Studio.Scene sc = s.scene(sceneId);
        if (sc != null) for (Studio.Item it : sc.items) if (it.id.equals(itemId)) return it;
        return null;
    }

    /** Se pega a los bordes y al centro (2 %). */
    private static float snap(float p, float size) {
        float t = 0.02f;
        if (Math.abs(p) < t) return 0;
        if (Math.abs(p + size - 1) < t) return 1 - size;
        if (Math.abs(p + size / 2 - 0.5f) < t) return 0.5f - size / 2;
        return p;
    }

    private static boolean inside(Studio.Item it, float u, float v) {
        return u >= it.x && u <= it.x + it.w && v >= it.y && v <= it.y + it.h;
    }

    private static float spread(MotionEvent e) {
        return (float) Math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1));
    }

    private float[] before;

    private void fullToggle(Studio.Item it) {
        boolean isFull = Math.abs(it.x) < 0.01 && Math.abs(it.y) < 0.01 && Math.abs(it.w - 1) < 0.01 && Math.abs(it.h - 1) < 0.01;
        if (isFull && before != null) set(before[0], before[1], before[2], before[3], false);
        else { before = new float[]{it.x, it.y, it.w, it.h}; set(0, 0, 1, 1, false); }
    }

    private void set(float x, float y, float w, float h, boolean drag) {
        try {
            JSONObject p = new JSONObject().put("x", x).put("y", y).put("w", w).put("h", h);
            send(op("itemSet").put2("scene", sceneId).put2("id", itemId).put2("p", p), drag);
        } catch (Exception ignored) { }
    }

    private void send(J o, boolean drag) { host.monitorOp(o, drag); }

    private static J op(String t) { J o = new J(); o.put2("t", t); return o; }

    /** JSONObject con put encadenable sin excepciones. */
    static final class J extends JSONObject {
        J put2(String k, Object v) { try { put(k, v); } catch (Exception ignored) { } return this; }
    }
}
