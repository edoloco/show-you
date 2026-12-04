package cl.showyou;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;

/**
 * El lado del motor (principal o un solo teléfono): aplica las órdenes al estudio, se las pasa al motor,
 * guarda, y le cuenta al panel (extendido) cómo quedó todo. Vive fuera de la pantalla para que siga
 * funcionando con la pantalla apagada mientras se transmite.
 */
final class Control {
    private Control() { }

    private static final Handler main = new Handler(Looper.getMainLooper());
    /** La pantalla abierta se entera de los cambios (null si no hay). */
    static Runnable onChange;
    static Runnable onStats;
    static JSONObject lastStats = new JSONObject();
    private static boolean ticking;
    private static long lastSent;
    private static boolean pendingSend;

    static void boot(Context c) {
        Studio st = Studio.get(c);
        Engine e = Engine.get(c);
        applyOut(e, st);
        e.setSnap(st.snap());
        e.start();
        tick(c.getApplicationContext());
    }

    private static void applyOut(Engine e, Studio st) {
        JSONObject o = st.root.optJSONObject("out");
        if (o == null) return;
        e.setOutput(o.optInt("w", 1280), o.optInt("h", 720), o.optInt("fps", 30), o.optInt("kbps", 2500), o.optInt("akbps", 128));
    }

    /** Aplica una orden. drag = viene de arrastrar en la monitora (no se guarda ni se manda en cada paso). */
    static void op(Context c, JSONObject op, boolean drag) {
        Studio st = Studio.get(c);
        if (!st.apply(op)) return;
        Engine e = Engine.peek();
        if (e != null) {
            if ("out".equals(op.optString("t"))) applyOut(e, st);
            e.setSnap(st.snap());
        }
        if (!drag) st.save();
        broadcast(drag);
        Runnable r = onChange;
        if (r != null) r.run();
    }

    static void broadcast(boolean throttle) {
        if (!LinkService.isConnected()) return;
        long now = System.currentTimeMillis();
        if (throttle && now - lastSent < 120) {
            if (!pendingSend) { pendingSend = true; main.postDelayed(() -> { pendingSend = false; broadcast(false); }, 130); }
            return;
        }
        lastSent = now;
        JSONObject m = new JSONObject();
        try { m.put("t", "syState"); m.put("s", new JSONObject(Studio.peekRoot().toString())); } catch (Exception ignored) { }
        LinkService.send(m);
    }

    /** Órdenes que no cambian el estudio: transmitir, grabar. Devuelve un aviso para mostrar, o null. */
    static String cmd(Context c, String cmd) {
        Engine e = Engine.peek();
        if (e == null) return "El motor no está encendido";
        Studio st = Studio.get(c);
        switch (cmd) {
            case "live": {
                JSONObject s = st.root.optJSONObject("stream");
                String url = s == null ? "" : s.optString("url").trim(), key = s == null ? "" : s.optString("key").trim();
                if (url.length() < 9) return "Falta el servidor: ⚙ Ajustes de transmisión";
                if (key.isEmpty() && url.replaceFirst("^rtmps?://[^/]+/?", "").split("/").length < 2)
                    return "Falta la clave de transmisión: ⚙ Ajustes de transmisión";
                e.startLive(url, key);
                return null;
            }
            case "stopLive": e.stopLive(); return null;
            case "rec": e.startRec(); return e.recError;
            case "stopRec": e.stopRec(); return null;
            case "stopScreen": e.stopProjection(); return null;
        }
        return null;
    }

    /** Imagen que llega del panel (o elegida aquí): queda en files/imagenes. */
    static boolean saveImage(Context c, String name, byte[] data) {
        File dir = new File(c.getFilesDir(), "imagenes");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        try (FileOutputStream o = new FileOutputStream(new File(dir, name))) {
            o.write(data);
            return true;
        } catch (Exception e) { return false; }
    }

    /** Mensajes del panel. */
    static void fromPanel(Context c, JSONObject m) {
        switch (m.optString("t")) {
            case "syOp": {
                JSONObject op = m.optJSONObject("op");
                if (op != null) op(c, op, m.optBoolean("drag"));
                break;
            }
            case "syCmd": {
                String msg = cmd(c, m.optString("c"));
                if (msg != null) tell(msg);
                break;
            }
            case "syImg": {
                try {
                    byte[] d = android.util.Base64.decode(m.optString("d"), android.util.Base64.DEFAULT);
                    if (saveImage(c, m.optString("name"), d) && m.optJSONObject("op") != null) op(c, m.optJSONObject("op"), false);
                } catch (Exception ignored) { }
                break;
            }
            case "syHello":
                hello(c);
                break;
            case "syCams":
                remoteCams = m.optJSONArray("cams");
                Runnable r = onChange;
                if (r != null) r.run();
                break;
            case "syPanel": {
                Engine e = Engine.peek();
                if (e != null) e.wantThumbs = m.optBoolean("on");
                break;
            }
        }
    }

    /** Cámaras del otro teléfono (las que puede prestar). */
    static org.json.JSONArray remoteCams;

    /** Al conectarse: el panel recibe todo el estado y la lista de cámaras de este teléfono. */
    static void hello(Context c) {
        broadcast(false);
        JSONObject m = new JSONObject();
        try { m.put("t", "syCams"); m.put("cams", Cams.toJson(Cams.list(c))); } catch (Exception ignored) { }
        LinkService.send(m);
    }

    static void tell(String msg) {
        JSONObject m = new JSONObject();
        try { m.put("t", "syMsg"); m.put("msg", msg); } catch (Exception ignored) { }
        LinkService.send(m);
    }

    /** Cada medio segundo: estado para la barra y para el panel. */
    private static void tick(Context c) {
        if (ticking) return;
        ticking = true;
        main.post(new Runnable() {
            @Override public void run() {
                Engine e = Engine.peek();
                if (e == null) { ticking = false; return; }
                lastStats = e.stats();
                if (LinkService.isConnected()) {
                    JSONObject m = new JSONObject();
                    try { m.put("t", "syStat"); m.put("s", lastStats); } catch (Exception ignored) { }
                    LinkService.send(m);
                } else e.wantThumbs = false;
                Runnable r = onStats;
                if (r != null) r.run();
                main.postDelayed(this, 500);
            }
        });
    }
}
