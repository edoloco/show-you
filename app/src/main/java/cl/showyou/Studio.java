package cl.showyou;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * La colección de escenas (como en OBS): escenas con fuentes, escena al aire, escena en edición, transición,
 * audio, salida y servicio de transmisión. Todo vive en un JSON chico que el teléfono motor (principal o solo)
 * guarda en files/estudio.json y manda completo al panel (extendido) con cada cambio.
 *
 * Cada fuente ("item") tiene su rectángulo en el lienzo en fracciones (x, y, w, h de 0 a 1, y hacia abajo).
 * Las fuentes van de abajo hacia arriba: la última del arreglo es la que se ve encima.
 */
final class Studio {
    JSONObject root;
    private final File file;
    private static Studio inst;

    static synchronized Studio get(Context c) {
        if (inst == null) inst = new Studio(c.getApplicationContext());
        return inst;
    }

    static synchronized JSONObject peekRoot() { return inst == null ? new JSONObject() : inst.root; }

    private Studio(Context c) {
        file = new File(c.getFilesDir(), "estudio.json");
        root = load();
        if (root == null) root = fresh();
        repair();
    }

    // ================================================================ estructura
    static JSONObject fresh() {
        JSONObject r = new JSONObject();
        try {
            JSONArray scenes = new JSONArray();
            JSONObject s = new JSONObject();
            s.put("id", "s1");
            s.put("name", "Escena 1");
            JSONArray items = new JSONArray();
            JSONObject cam = new JSONObject();
            cam.put("id", "i1"); cam.put("kind", "cam"); cam.put("src", "0"); cam.put("name", "Cámara trasera");
            full(cam);
            items.put(cam);
            s.put("items", items);
            scenes.put(s);
            r.put("scenes", scenes);
            r.put("cur", "s1");
            r.put("edit", "s1");
            r.put("sel", "i1");
            r.put("studio", false);
            r.put("n", 2);
            r.put("trans", new JSONObject().put("type", "fade").put("ms", 300));
            r.put("audio", new JSONObject()
                    .put("mic", new JSONObject().put("vol", 1.0).put("mute", false))
                    .put("app", new JSONObject().put("vol", 1.0).put("mute", false)));
            r.put("out", new JSONObject().put("w", 1280).put("h", 720).put("fps", 30).put("kbps", 2500).put("akbps", 128));
            r.put("stream", new JSONObject().put("svc", "youtube").put("url", "rtmp://a.rtmp.youtube.com/live2").put("key", ""));
        } catch (Exception ignored) { }
        return r;
    }

    static void full(JSONObject it) {
        try { it.put("x", 0.0); it.put("y", 0.0); it.put("w", 1.0); it.put("h", 1.0); it.put("vis", true); it.put("fit", "cover"); }
        catch (Exception ignored) { }
    }

    private void repair() {
        try {
            if (root.optJSONArray("scenes") == null || root.optJSONArray("scenes").length() == 0) root = fresh();
            if (scene(root.optString("cur")) == null) root.put("cur", root.getJSONArray("scenes").getJSONObject(0).optString("id"));
            if (scene(root.optString("edit")) == null) root.put("edit", root.optString("cur"));
            if (root.optJSONObject("out") == null) root.put("out", fresh().getJSONObject("out"));
            if (root.optJSONObject("stream") == null) root.put("stream", fresh().getJSONObject("stream"));
            if (root.optJSONObject("audio") == null) root.put("audio", fresh().getJSONObject("audio"));
            if (root.optJSONObject("trans") == null) root.put("trans", fresh().getJSONObject("trans"));
        } catch (Exception ignored) { }
    }

    JSONArray scenes() { return root.optJSONArray("scenes"); }

    JSONObject scene(String id) { return scene(root, id); }

    static JSONObject scene(JSONObject root, String id) {
        JSONArray a = root.optJSONArray("scenes");
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject s = a.optJSONObject(i);
            if (s != null && s.optString("id").equals(id)) return s;
        }
        return null;
    }

    static JSONObject item(JSONObject scene, String id) {
        JSONArray a = scene == null ? null : scene.optJSONArray("items");
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject s = a.optJSONObject(i);
            if (s != null && s.optString("id").equals(id)) return s;
        }
        return null;
    }

    private static int index(JSONArray a, String id) {
        for (int i = 0; a != null && i < a.length(); i++) if (id.equals(a.optJSONObject(i).optString("id"))) return i;
        return -1;
    }

    private String newId(String p) {
        int n = root.optInt("n", 1);
        try { root.put("n", n + 1); } catch (Exception ignored) { }
        return p + n;
    }

    // ================================================================ órdenes
    /**
     * Aplica una orden. Devuelve true si cambió algo. Las órdenes vienen del panel (extendido), de la monitora
     * (arrastrar fuentes) o de esta misma pantalla. Nombres cortos: t = tipo.
     */
    boolean apply(JSONObject op) {
        try {
            String t = op.optString("t");
            JSONArray scenes = scenes();
            switch (t) {
                case "sceneAdd": {
                    JSONObject s = new JSONObject();
                    String id = newId("s");
                    s.put("id", id);
                    s.put("name", op.optString("name", "Escena " + (scenes.length() + 1)));
                    s.put("items", new JSONArray());
                    scenes.put(s);
                    pick(id);
                    return true;
                }
                case "sceneDel": {
                    if (scenes.length() <= 1) return false;
                    int i = index(scenes, op.optString("id"));
                    if (i < 0) return false;
                    scenes.remove(i);
                    String first = scenes.getJSONObject(Math.max(0, i - 1)).optString("id");
                    if (scene(root.optString("cur")) == null) root.put("cur", first);
                    if (scene(root.optString("edit")) == null) root.put("edit", root.optString("cur"));
                    return true;
                }
                case "sceneRen": {
                    JSONObject s = scene(op.optString("id"));
                    if (s == null) return false;
                    s.put("name", op.optString("name"));
                    return true;
                }
                case "sceneDup": {
                    JSONObject s = scene(op.optString("id"));
                    if (s == null) return false;
                    JSONObject c = new JSONObject(s.toString());
                    c.put("id", newId("s"));
                    c.put("name", s.optString("name") + " (copia)");
                    JSONArray it = c.optJSONArray("items");
                    for (int k = 0; it != null && k < it.length(); k++) it.getJSONObject(k).put("id", newId("i"));
                    int at = index(scenes, s.optString("id")) + 1;
                    scenes.put(c);
                    move(scenes, scenes.length() - 1, at);
                    pick(c.optString("id"));
                    return true;
                }
                case "sceneMove": {
                    int i = index(scenes, op.optString("id"));
                    int to = i + op.optInt("dir");
                    if (i < 0 || to < 0 || to >= scenes.length()) return false;
                    move(scenes, i, to);
                    return true;
                }
                case "pick": // tocar una escena: en modo estudio pasa a vista previa; si no, sale al aire
                    if (scene(op.optString("id")) == null) return false;
                    pick(op.optString("id"));
                    return true;
                case "take": // modo estudio: la vista previa pasa al aire (y el aire anterior a la vista previa, como OBS)
                    if (!root.optBoolean("studio")) return false;
                    String was = root.optString("cur");
                    root.put("cur", root.optString("edit"));
                    if (op.optBoolean("swap")) root.put("edit", was);
                    return true;
                case "studio":
                    root.put("studio", op.optBoolean("on"));
                    if (!op.optBoolean("on")) root.put("edit", root.optString("cur"));
                    return true;
                case "trans": {
                    JSONObject tr = root.getJSONObject("trans");
                    if (op.has("type")) tr.put("type", op.optString("type"));
                    if (op.has("ms")) tr.put("ms", Math.max(0, Math.min(3000, op.optInt("ms"))));
                    return true;
                }
                case "itemAdd": {
                    JSONObject s = scene(op.optString("scene", root.optString("edit")));
                    if (s == null) return false;
                    JSONObject it = new JSONObject(op.getJSONObject("item").toString());
                    if (!it.has("id")) it.put("id", newId("i"));
                    if (!it.has("vis")) it.put("vis", true);
                    s.getJSONArray("items").put(it);
                    root.put("sel", it.optString("id"));
                    return true;
                }
                case "itemSet": {
                    JSONObject s = scene(op.optString("scene", root.optString("edit")));
                    JSONObject it = item(s, op.optString("id"));
                    if (it == null) return false;
                    JSONObject p = op.optJSONObject("p");
                    if (p == null) return false;
                    for (java.util.Iterator<String> k = p.keys(); k.hasNext(); ) {
                        String key = k.next();
                        if (!"id".equals(key)) it.put(key, p.get(key));
                    }
                    return true;
                }
                case "itemDel": {
                    JSONObject s = scene(op.optString("scene", root.optString("edit")));
                    if (s == null) return false;
                    JSONArray a = s.getJSONArray("items");
                    int i = index(a, op.optString("id"));
                    if (i < 0) return false;
                    a.remove(i);
                    return true;
                }
                case "itemMove": { // dir +1 = más arriba (encima)
                    JSONObject s = scene(op.optString("scene", root.optString("edit")));
                    if (s == null) return false;
                    JSONArray a = s.getJSONArray("items");
                    int i = index(a, op.optString("id"));
                    int to = op.has("to") ? op.optInt("to") : i + op.optInt("dir");
                    if (i < 0 || to < 0 || to >= a.length() || to == i) return false;
                    move(a, i, to);
                    return true;
                }
                case "sel":
                    root.put("sel", op.optString("id"));
                    return true;
                case "audio": {
                    JSONObject ch = root.getJSONObject("audio").optJSONObject(op.optString("ch"));
                    if (ch == null) return false;
                    if (op.has("vol")) ch.put("vol", Math.max(0, Math.min(2, op.optDouble("vol"))));
                    if (op.has("mute")) ch.put("mute", op.optBoolean("mute"));
                    return true;
                }
                case "out": merge(root.getJSONObject("out"), op.optJSONObject("p")); return true;
                case "stream": merge(root.getJSONObject("stream"), op.optJSONObject("p")); return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    private void pick(String id) throws Exception {
        root.put("edit", id);
        if (!root.optBoolean("studio")) root.put("cur", id);
    }

    private static void merge(JSONObject to, JSONObject p) throws Exception {
        if (p == null) return;
        for (java.util.Iterator<String> k = p.keys(); k.hasNext(); ) {
            String key = k.next();
            to.put(key, p.get(key));
        }
    }

    private static void move(JSONArray a, int from, int to) throws Exception {
        Object o = a.get(from);
        java.util.ArrayList<Object> l = new java.util.ArrayList<>();
        for (int i = 0; i < a.length(); i++) if (i != from) l.add(a.get(i));
        l.add(to, o);
        for (int i = 0; i < l.size(); i++) a.put(i, l.get(i));
    }

    // ================================================================ guardar
    private JSONObject load() {
        if (!file.isFile()) return null;
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] b = new byte[(int) file.length()];
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            return new JSONObject(new String(b, 0, n, StandardCharsets.UTF_8));
        } catch (Exception e) { return null; }
    }

    void save() {
        final String s = root.toString();
        new Thread(() -> {
            synchronized (Studio.class) {
                File tmp = new File(file.getPath() + ".tmp");
                try (FileOutputStream o = new FileOutputStream(tmp)) {
                    o.write(s.getBytes(StandardCharsets.UTF_8));
                } catch (Exception e) { return; }
                //noinspection ResultOfMethodCallIgnored
                tmp.renameTo(file);
            }
        }, "sy-guardar").start();
    }

    // ================================================================ foto inmutable para el motor
    /** Lo que el motor necesita para dibujar, sin tocar el JSON desde su hilo. */
    static final class Snap {
        Scene[] scenes;
        String cur, edit, sel, transType;
        boolean studio;
        int transMs;
        float micVol, appVol;
        boolean micMute, appMute;

        Scene scene(String id) {
            for (Scene s : scenes) if (s.id.equals(id)) return s;
            return scenes.length > 0 ? scenes[0] : null;
        }
    }

    static final class Scene {
        String id, name;
        Item[] items;
    }

    static final class Item {
        String id, kind, src, name, fit, text, img;
        float x, y, w, h, alpha, zoom;
        int rot, color, bg, fg;
        boolean vis, mirror, torch;
        /** Para fuentes que se dibujan en una imagen (texto): cambia si cambia lo que se ve. */
        String look;
    }

    Snap snap() { return snap(root); }

    static Snap snap(JSONObject root) {
        Snap n = new Snap();
        JSONArray a = root.optJSONArray("scenes");
        int len = a == null ? 0 : a.length();
        n.scenes = new Scene[len];
        for (int i = 0; i < len; i++) {
            JSONObject s = a.optJSONObject(i);
            Scene sc = new Scene();
            sc.id = s.optString("id");
            sc.name = s.optString("name");
            JSONArray it = s.optJSONArray("items");
            int m = it == null ? 0 : it.length();
            sc.items = new Item[m];
            for (int k = 0; k < m; k++) sc.items[k] = item(it.optJSONObject(k));
            n.scenes[i] = sc;
        }
        n.cur = root.optString("cur");
        n.edit = root.optString("edit");
        n.sel = root.optString("sel");
        n.studio = root.optBoolean("studio");
        JSONObject tr = root.optJSONObject("trans");
        n.transType = tr == null ? "fade" : tr.optString("type", "fade");
        n.transMs = tr == null ? 300 : tr.optInt("ms", 300);
        JSONObject au = root.optJSONObject("audio");
        JSONObject mic = au == null ? null : au.optJSONObject("mic"), app = au == null ? null : au.optJSONObject("app");
        n.micVol = mic == null ? 1 : (float) mic.optDouble("vol", 1);
        n.micMute = mic != null && mic.optBoolean("mute");
        n.appVol = app == null ? 1 : (float) app.optDouble("vol", 1);
        n.appMute = app != null && app.optBoolean("mute");
        return n;
    }

    static Item item(JSONObject o) {
        Item i = new Item();
        i.id = o.optString("id");
        i.kind = o.optString("kind");
        i.src = o.optString("src");
        i.name = o.optString("name");
        i.fit = o.optString("fit", "cover");
        i.text = o.optString("text", "");
        i.img = o.optString("img", "");
        i.x = (float) o.optDouble("x", 0);
        i.y = (float) o.optDouble("y", 0);
        i.w = (float) o.optDouble("w", 1);
        i.h = (float) o.optDouble("h", 1);
        i.alpha = (float) o.optDouble("alpha", 1);
        i.zoom = (float) o.optDouble("zoom", 1);
        i.rot = o.optInt("rot", 0);
        i.color = o.optInt("color", 0xFF2FA866);
        i.fg = o.optInt("fg", 0xFFFFFFFF);
        i.bg = o.optInt("bg", 0x99000000);
        i.vis = o.optBoolean("vis", true);
        i.mirror = o.optBoolean("mirror", false);
        i.torch = o.optBoolean("torch", false);
        i.look = i.text + "|" + i.fg + "|" + i.bg + "|" + o.optString("font", "");
        return i;
    }

    // ================================================================ servicios
    /** Servicios conocidos: nombre, servidor. El servidor se puede cambiar. */
    static final String[][] SERVICES = {
            {"youtube", "YouTube", "rtmp://a.rtmp.youtube.com/live2"},
            {"twitch", "Twitch", "rtmp://live.twitch.tv/app"},
            {"facebook", "Facebook", "rtmps://live-api-s.facebook.com:443/rtmp/"},
            {"kick", "Kick", "rtmps://fa723fc1b171.global-contribute.live-video.net:443/app/"},
            {"tiktok", "TikTok (servidor de tu cuenta)", "rtmp://"},
            {"custom", "Personalizado (RTMP/RTMPS)", "rtmp://"},
    };

    static final int[][] SIZES = {{1280, 720}, {1920, 1080}, {854, 480}, {720, 1280}, {1080, 1920}};
    static final String[] SIZE_NAMES = {"1280 × 720 (HD)", "1920 × 1080 (Full HD)", "854 × 480 (liviano)",
            "720 × 1280 vertical", "1080 × 1920 vertical"};
}
