package cl.showyou;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Show You: un "OBS" para Android, en dos teléfonos que funcionan como uno (o en uno solo).
 *
 *  - Principal (arriba, acostado): el estudio. Cámaras, mezcla, transmisión y grabación; monitora grande
 *    (programa, y vista previa en modo estudio) donde se arrastran y escalan las fuentes con los dedos.
 *  - Extendido (abajo, acostado): el panel de control, como los paneles de OBS: Escenas, Fuentes,
 *    Mezclador de audio y Controles. Además puede prestar su cámara como una fuente más.
 *  - Un solo teléfono (parado): arriba la monitora, abajo los paneles en pestañas.
 */
public final class ShowActivity extends Activity implements Net.Listener, MonitorView.Host {

    static final String MAIN = "main", PANEL = "panel", SOLO = "solo";
    static volatile boolean visible;

    private SharedPreferences prefs;
    private String role;
    private final Handler ui = new Handler(Looper.getMainLooper());

    // estado (en el panel llega del principal; en el motor es el del estudio)
    private JSONObject panelState = Studio.fresh();
    private JSONObject stats = new JSONObject();
    private JSONArray mainCams = new JSONArray();
    private boolean connected;
    private String connInfo = "";

    // vistas
    private LinearLayout root;
    private TextView statusChip, connChip;
    private FrameLayout monitorBox;
    private LinearLayout scenesList, sourcesList, chips, controlsBox;
    private TextView sourcesTitle, liveBtn, recBtn, liveBtn2, recBtn2;
    private Ui.Meter micMeter, appMeter;
    private SeekBar micBar, appBar;
    private TextView micMute, appMute;
    private ImageView thumb;
    private View panelOverlay;
    private FrameLayout dockHolder;
    private int tab;
    private boolean studioShown;

    SharedPreferences prefs() { return prefs; }

    // ================================================================ ciclo de vida
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Crash.install(this);
        prefs = getSharedPreferences("sy", MODE_PRIVATE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowManager.LayoutParams wlp = getWindow().getAttributes();
        wlp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        getWindow().setAttributes(wlp);
        String r = getIntent().getStringExtra("role");
        if (r == null) r = prefs.getString("role", null);
        if (r == null) { chooseRole(); return; }
        start(r);
        handle(getIntent());
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        handle(i);
    }

    private boolean pendingGame;

    private void handle(Intent i) {
        if (i == null || !i.getBooleanExtra("game", false) || !isEngine()) return;
        i.removeExtra("game");
        ui.postDelayed(this::gameMode, 300);
    }

    /**
     * Modo juego: la pantalla de este teléfono pasa a ser una fuente y Show You se va detrás, para jugar arriba
     * y manejar todo desde el panel de abajo. Sigue transmitiendo aunque no se vea.
     */
    private void gameMode() {
        if (!Engine.hasProjection()) { pendingGame = true; askScreen(); return; }
        Ui.toast(this, "Abre tu juego. Show You sigue trabajando detrás");
        moveTaskToBack(true);
    }

    private boolean isEngine() { return MAIN.equals(role) || SOLO.equals(role); }
    private boolean isPanel() { return PANEL.equals(role); }
    private boolean isSolo() { return SOLO.equals(role); }
    private int dp(float v) { return Ui.dp(this, v); }

    private void start(String r) {
        role = r;
        setRequestedOrientation(isSolo() ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT : ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        if (isPanel()) { setShowWhenLocked(true); setTurnScreenOn(true); }
        build();
        if (needPermissions()) return; // sigue en onRequestPermissionsResult
        afterPermissions();
    }

    private String[] wanted() {
        ArrayList<String> l = new ArrayList<>();
        l.add(android.Manifest.permission.CAMERA);
        if (isEngine()) l.add(android.Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33) l.add("android.permission.POST_NOTIFICATIONS");
        if (isEngine() && Build.VERSION.SDK_INT <= 28) l.add(android.Manifest.permission.WRITE_EXTERNAL_STORAGE);
        return l.toArray(new String[0]);
    }

    private boolean needPermissions() {
        ArrayList<String> miss = new ArrayList<>();
        for (String p : wanted()) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) miss.add(p);
        if (miss.isEmpty() || prefs.getBoolean("askedPerms" + role, false) && !isEngine()) return false;
        prefs.edit().putBoolean("askedPerms" + role, true).apply();
        requestPermissions(miss.toArray(new String[0]), 3);
        return true;
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code == 3) afterPermissions();
    }

    private boolean started;

    private void afterPermissions() {
        if (started) return;
        started = true;
        if (isEngine()) {
            Control.boot(this);
            Engine e = Engine.peek();
            if (e != null) {
                e.devRot = rotation();
                e.listener = engineListener;
            }
            Control.onChange = this::refreshSoon;
            Control.onStats = this::onEngineStats;
            if (monitorBox != null) buildMonitors(); // las superficies se registran con el motor encendido
        }
        LinkService.start(this, role);
        LinkService.attach(this);
        ui.postDelayed(() -> Crash.showIfAny(this), 800);
        if (!isPanel()) Updater.checkQuiet(this);
        if (isPanel() && !android.provider.Settings.canDrawOverlays(this) && !prefs.getBoolean("overlayAsked", false)) {
            prefs.edit().putBoolean("overlayAsked", true).apply();
            overlayDialog();
        }
        refresh();
        meterLoop();
    }

    @Override protected void onStart() {
        super.onStart();
        Engine e = Engine.peek();
        if (e != null) e.setUiActive(true);
    }

    @Override protected void onStop() {
        super.onStop();
        Engine e = Engine.peek();
        if (e != null) e.setUiActive(false);
    }

    @Override protected void onResume() {
        super.onResume();
        visible = true;
        Engine e = Engine.peek();
        if (e != null) e.devRot = rotation();
        if (isPanel()) panelVisible(true);
        else if (MAIN.equals(role) && connected) sendT("syShow");
    }

    @Override protected void onPause() {
        super.onPause();
        visible = false;
        if (isPanel()) panelVisible(false);
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration c) {
        super.onConfigurationChanged(c);
        Engine e = Engine.peek();
        if (e != null) e.devRot = rotation();
    }

    @Override protected void onDestroy() {
        LinkService.detach(this);
        Control.onChange = null;
        Control.onStats = null;
        Engine e = Engine.peek();
        if (e != null && e.listener == engineListener) e.listener = null;
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    private int rotation() {
        try { return getWindowManager().getDefaultDisplay().getRotation() * 90; } catch (Exception e) { return 0; }
    }

    private void panelVisible(boolean on) {
        JSONObject m = new JSONObject();
        try { m.put("t", "syPanel"); m.put("on", on); } catch (Exception ignored) { }
        LinkService.send(m);
    }

    private void sendT(String t) {
        JSONObject m = new JSONObject();
        try { m.put("t", t); } catch (Exception ignored) { }
        LinkService.send(m);
    }

    // ================================================================ elegir papel
    private void chooseRole() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setBackgroundColor(Ui.DARK);
        box.setPadding(dp(20), dp(16), dp(20), dp(16));
        TextView t = Ui.label(this, "Show You", 30, 0xFFFFFFFF);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.CENTER);
        box.addView(t);
        TextView q = Ui.label(this, "Estudio de transmisión en vivo · ¿Qué es este teléfono?", 15, 0xFFCFD8DC);
        q.setGravity(Gravity.CENTER);
        q.setPadding(0, dp(4), 0, dp(16));
        box.addView(q);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER);
        boolean narrow = getResources().getConfiguration().screenWidthDp < 600;
        row.setOrientation(narrow ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        row.addView(roleCard("Principal", "Arriba: el estudio. Cámaras, monitora y transmisión", MAIN, true, narrow));
        row.addView(roleCard("Extendido", "Abajo: panel de control (escenas, fuentes, audio). Presta su cámara", PANEL, false, narrow));
        row.addView(roleCard("Un solo teléfono", "Parado: arriba la monitora, abajo los paneles", SOLO, false, narrow));
        box.addView(row);
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.addView(box);
        setContentView(sv);
    }

    private View roleCard(String title, String sub, final String r, boolean orange, boolean narrow) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setGravity(Gravity.CENTER);
        c.setPadding(dp(14), dp(14), dp(14), dp(14));
        Ui.panel(c, orange ? Ui.orange(this) : Ui.glass(this));
        TextView a = Ui.label(this, title, 19, orange ? 0xFFFFFFFF : Ui.INK);
        a.setTypeface(Typeface.DEFAULT_BOLD);
        a.setGravity(Gravity.CENTER);
        TextView b = Ui.label(this, sub, 13, orange ? 0xFFFFFFFF : 0xFF555555);
        b.setGravity(Gravity.CENTER);
        c.addView(a);
        c.addView(b);
        c.setOnClickListener(v -> { prefs.edit().putString("role", r).apply(); recreate(); });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(narrow ? -1 : dp(210), dp(120));
        lp.setMargins(dp(6), dp(6), dp(6), dp(6));
        c.setLayoutParams(lp);
        return c;
    }

    // ================================================================ armar la pantalla
    private void build() {
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(isPanel() ? Ui.WORK : Ui.DARK);
        root.addView(topBar(), new LinearLayout.LayoutParams(-1, dp(44)));
        if (MAIN.equals(role)) {
            FrameLayout stack = new FrameLayout(this);
            monitorBox = new FrameLayout(this);
            stack.addView(monitorBox, new FrameLayout.LayoutParams(-1, -1));
            // panel de respaldo sobre la monitora (si no hay extendido)
            LinearLayout docks = docksRow();
            docks.setBackgroundColor(0xEE8C8C8C);
            docks.setPadding(dp(6), dp(6), dp(6), dp(6));
            panelOverlay = docks;
            panelOverlay.setVisibility(View.GONE);
            stack.addView(panelOverlay, new FrameLayout.LayoutParams(-1, -1));
            root.addView(stack, new LinearLayout.LayoutParams(-1, 0, 1));
            root.addView(bottomStrip(), new LinearLayout.LayoutParams(-1, dp(54)));
        } else if (isPanel()) {
            LinearLayout docks = docksRow();
            docks.setPadding(dp(6), dp(4), dp(6), dp(6));
            root.addView(docks, new LinearLayout.LayoutParams(-1, 0, 1));
        } else { // solo, parado
            monitorBox = new FrameLayout(this);
            root.addView(monitorBox, new LinearLayout.LayoutParams(-1, dp(240)));
            root.addView(actionRow(), new LinearLayout.LayoutParams(-1, dp(52)));
            root.addView(tabs(), new LinearLayout.LayoutParams(-1, dp(40)));
            dockHolder = new FrameLayout(this);
            dockHolder.setPadding(dp(6), dp(4), dp(6), dp(6));
            dockHolder.setBackgroundColor(Ui.WORK);
            root.addView(dockHolder, new LinearLayout.LayoutParams(-1, 0, 1));
            showTab(0);
            root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> sizeSoloMonitor());
        }
        keepClearOfCutout(root);
        setContentView(root);
        if (monitorBox != null && Engine.peek() != null) buildMonitors();
    }

    /** Un solo teléfono: la monitora mide lo que pide el lienzo (sin pasar del 45 % de la pantalla). */
    private void sizeSoloMonitor() {
        if (monitorBox == null || root.getWidth() == 0) return;
        JSONObject out = st().optJSONObject("out");
        float W = out == null ? 1280 : out.optInt("w", 1280), H = out == null ? 720 : out.optInt("h", 720);
        int h = Math.min(Math.round(root.getWidth() * H / W) + (st().optBoolean("studio") ? 0 : 0), Math.round(root.getHeight() * 0.45f));
        ViewGroup.LayoutParams lp = monitorBox.getLayoutParams();
        if (Math.abs(lp.height - h) > 2) { lp.height = h; monitorBox.setLayoutParams(lp); }
    }

    private void keepClearOfCutout(final View v) {
        v.setOnApplyWindowInsetsListener((view, in) -> {
            int l = 0, t = 0, r = 0, b = 0;
            android.view.DisplayCutout dc = in.getDisplayCutout();
            if (dc != null) { l = dc.getSafeInsetLeft(); t = dc.getSafeInsetTop(); r = dc.getSafeInsetRight(); b = dc.getSafeInsetBottom(); }
            if (isSolo()) t = Math.max(t, dp(28));
            view.setPadding(l, t, r, b);
            return in;
        });
        v.requestApplyInsets();
    }

    private View topBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(4), dp(4), dp(4));
        bar.setBackgroundColor(isPanel() ? 0xFF6E7378 : Ui.DARK2);
        TextView name = Ui.label(this, "Show You", 17, 0xFFFFFFFF);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setPadding(0, 0, dp(10), 0);
        bar.addView(name);
        statusChip = Ui.label(this, "Listo", 13, 0xFFFFFFFF);
        statusChip.setTypeface(Typeface.DEFAULT_BOLD);
        statusChip.setPadding(dp(10), dp(4), dp(10), dp(4));
        statusChip.setBackground(Ui.round(this, 0x33FFFFFF, 12));
        statusChip.setSingleLine(true);
        bar.addView(statusChip, new LinearLayout.LayoutParams(0, -2, 1));
        if (!isSolo()) {
            connChip = Ui.label(this, "", 12, 0xFFFFFFFF);
            connChip.setPadding(dp(8), dp(4), dp(8), dp(4));
            connChip.setSingleLine(true);
            connChip.setOnClickListener(v -> connectionDialog());
            LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(-2, -2);
            cl.setMargins(dp(6), 0, dp(6), 0);
            bar.addView(connChip, cl);
        }
        if (MAIN.equals(role)) bar.addView(topBtn("⊞", "Panel en este teléfono", this::togglePanelOverlay));
        bar.addView(topBtn("⚙", "Ajustes de transmisión", this::settingsDialog));
        bar.addView(topBtn("☰", "Menú", this::menu));
        Ui.AeroClose x = new Ui.AeroClose(this, this::closeAll);
        bar.addView(x, new LinearLayout.LayoutParams(dp(40), dp(36)));
        return bar;
    }

    private View topBtn(String s, String name, Runnable r) {
        TextView t = Ui.sym(this, s, name, r);
        t.setTextColor(0xFFFFFFFF);
        t.setBackground(Ui.round(this, 0x22FFFFFF, 10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(40), dp(34));
        lp.setMargins(dp(3), 0, dp(3), 0);
        t.setLayoutParams(lp);
        return t;
    }

    // ---------------------------------------------------------------- monitoras
    private void buildMonitors() {
        if (monitorBox == null) return;
        monitorBox.removeAllViews();
        boolean studio = st().optBoolean("studio");
        studioShown = studio;
        if (!studio) {
            monitorBox.addView(monitor(Engine.PROGRAM, "PROGRAMA"), new FrameLayout.LayoutParams(-1, -1));
            return;
        }
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        row.addView(monitor(Engine.PREVIEW, "VISTA PREVIA"), new LinearLayout.LayoutParams(0, -1, 1));
        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.VERTICAL);
        mid.setGravity(Gravity.CENTER);
        TextView go = Ui.big(this, "⇄", Ui.ORANGE, this::take);
        go.setTextSize(22);
        mid.addView(go, new LinearLayout.LayoutParams(dp(isSolo() ? 40 : 54), dp(54)));
        TextView lbl = Ui.label(this, "Pasar", 11, 0xFFCFD8DC);
        lbl.setGravity(Gravity.CENTER);
        mid.addView(lbl);
        row.addView(mid, new LinearLayout.LayoutParams(-2, -1));
        row.addView(monitor(Engine.PROGRAM, "PROGRAMA"), new LinearLayout.LayoutParams(0, -1, 1));
        monitorBox.addView(row, new FrameLayout.LayoutParams(-1, -1));
    }

    private View monitor(int which, String label) {
        FrameLayout f = new FrameLayout(this);
        f.addView(new MonitorView(this, which, this), new FrameLayout.LayoutParams(-1, -1));
        TextView t = Ui.label(this, label, 11, 0xFFFFFFFF);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(dp(6), dp(2), dp(6), dp(2));
        t.setBackground(Ui.round(this, which == Engine.PROGRAM ? 0xAAE53935 : 0xAA2F7BE0, 6));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
        lp.setMargins(dp(6), dp(6), 0, 0);
        f.addView(t, lp);
        if (which == Engine.PROGRAM || !st().optBoolean("studio")) {
            TextView hint = Ui.label(this, "", 11, 0xCCFFFFFF);
            hint.setTag("hint");
            FrameLayout.LayoutParams hl = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END);
            hl.setMargins(0, 0, dp(6), dp(4));
            f.addView(hint, hl);
        }
        return f;
    }

    @Override public void monitorOp(JSONObject op, boolean drag) { Control.op(this, op, drag); }

    @Override public Studio.Snap monitorSnap() { Engine e = Engine.peek(); return e == null ? null : e.snap; }

    private void take() { op(J("take").put2("swap", false)); }

    // ---------------------------------------------------------------- barras
    private View bottomStrip() {
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(6), dp(4), dp(6), dp(6));
        bar.setBackgroundColor(Ui.DARK2);
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        chips = new LinearLayout(this);
        chips.setGravity(Gravity.CENTER_VERTICAL);
        hs.addView(chips);
        bar.addView(hs, new LinearLayout.LayoutParams(0, -1, 1));
        recBtn2 = Ui.big(this, "● Grabar", Ui.BLUE, () -> toggleRec());
        bar.addView(recBtn2, lpm(-2, -1, dp(4), 0, dp(4), 0));
        liveBtn2 = Ui.big(this, "● Transmitir", Ui.RED, () -> toggleLive());
        bar.addView(liveBtn2, lpm(-2, -1, dp(4), 0, 0, 0));
        return bar;
    }

    private View actionRow() {
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(6), dp(4), dp(6), dp(4));
        bar.setBackgroundColor(Ui.DARK2);
        liveBtn2 = Ui.big(this, "● Transmitir", Ui.RED, () -> toggleLive());
        bar.addView(liveBtn2, lpm(0, -1, 0, 0, dp(4), 0, 1));
        recBtn2 = Ui.big(this, "● Grabar", Ui.BLUE, () -> toggleRec());
        bar.addView(recBtn2, lpm(0, -1, dp(4), 0, 0, 0, 1));
        return bar;
    }

    private static final String[] TABS = {"Escenas", "Fuentes", "Audio", "Controles"};
    private final TextView[] tabViews = new TextView[4];

    private View tabs() {
        LinearLayout bar = new LinearLayout(this);
        bar.setBackgroundColor(0xFF6E7378);
        for (int i = 0; i < 4; i++) {
            final int k = i;
            TextView t = Ui.label(this, TABS[i], 14, 0xFFFFFFFF);
            t.setGravity(Gravity.CENTER);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setOnClickListener(v -> showTab(k));
            tabViews[i] = t;
            bar.addView(t, new LinearLayout.LayoutParams(0, -1, 1));
        }
        return bar;
    }

    private View[] soloDocks;

    private void showTab(int k) {
        tab = k;
        if (soloDocks == null) soloDocks = new View[]{scenesDock(), sourcesDock(), mixerDock(), controlsDock()};
        dockHolder.removeAllViews();
        dockHolder.addView(soloDocks[k], new FrameLayout.LayoutParams(-1, -1));
        for (int i = 0; i < 4; i++) {
            tabViews[i].setBackgroundColor(i == k ? Ui.ORANGE : 0);
        }
        refresh();
    }

    private LinearLayout docksRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(scenesDock(), lpm(0, -1, 0, 0, dp(5), 0, 1f));
        row.addView(sourcesDock(), lpm(0, -1, 0, 0, dp(5), 0, 1.3f));
        row.addView(mixerDock(), lpm(0, -1, 0, 0, dp(5), 0, 1f));
        row.addView(controlsDock(), lpm(0, -1, 0, 0, 0, 0, 1.2f));
        return row;
    }

    private void togglePanelOverlay() {
        if (panelOverlay == null) return;
        panelOverlay.setVisibility(panelOverlay.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
        refresh();
    }

    // ================================================================ paneles (como los de OBS)
    private LinearLayout dock(String title) {
        LinearLayout d = new LinearLayout(this);
        d.setOrientation(LinearLayout.VERTICAL);
        d.setPadding(dp(6), dp(6), dp(6), dp(6));
        Ui.panel(d, Ui.glass(this));
        TextView t = Ui.title(this, title);
        d.addView(t);
        return d;
    }

    private LinearLayout buttons() {
        LinearLayout b = new LinearLayout(this);
        b.setGravity(Gravity.CENTER);
        return b;
    }

    private void addBtn(LinearLayout row, String s, String name, Runnable r) {
        row.addView(Ui.sym(this, s, name, r), lpm(0, dp(36), dp(2), dp(4), dp(2), 0, 1));
    }

    // ---------------------------------------------------------------- escenas
    private View scenesDock() {
        LinearLayout d = dock("Escenas");
        ScrollView sv = new ScrollView(this);
        scenesList = new LinearLayout(this);
        scenesList.setOrientation(LinearLayout.VERTICAL);
        sv.addView(scenesList);
        d.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout b = buttons();
        addBtn(b, "＋", "Nueva escena", () -> ask("Nueva escena", "Escena " + (scenes().length() + 1), s -> op(J("sceneAdd").put2("name", s))));
        addBtn(b, "−", "Eliminar escena", () -> sceneMenuDelete(st().optString("edit")));
        addBtn(b, "▲", "Subir", () -> op(J("sceneMove").put2("id", st().optString("edit")).put2("dir", -1)));
        addBtn(b, "▼", "Bajar", () -> op(J("sceneMove").put2("id", st().optString("edit")).put2("dir", 1)));
        d.addView(b);
        return d;
    }

    private void fillScenes() {
        if (scenesList == null && chips == null) return;
        JSONObject s = st();
        JSONArray a = scenes();
        String cur = s.optString("cur"), edit = s.optString("edit");
        boolean studio = s.optBoolean("studio");
        if (scenesList != null) {
            scenesList.removeAllViews();
            for (int i = 0; i < a.length(); i++) {
                JSONObject sc = a.optJSONObject(i);
                final String id = sc.optString("id");
                boolean onAir = id.equals(cur), editing = id.equals(edit);
                TextView t = Ui.label(this, (onAir ? "● " : "") + sc.optString("name"), 15, onAir ? 0xFFFFFFFF : Ui.INK);
                t.setTypeface(onAir || editing ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                t.setPadding(dp(10), dp(9), dp(8), dp(9));
                t.setSingleLine(true);
                android.graphics.drawable.GradientDrawable bg = Ui.round(this, onAir ? Ui.RED : editing ? 0x33F57C1F : 0x0D000000, 8);
                if (editing && studio) bg.setStroke(dp(2), Ui.ORANGE);
                t.setBackground(bg);
                t.setOnClickListener(v -> op(J("pick").put2("id", id)));
                t.setOnLongClickListener(v -> { sceneMenu(id, sc.optString("name")); return true; });
                scenesList.addView(t, lpm(-1, -2, 0, dp(2), 0, dp(2)));
            }
        }
        if (chips != null) {
            chips.removeAllViews();
            for (int i = 0; i < a.length(); i++) {
                JSONObject sc = a.optJSONObject(i);
                final String id = sc.optString("id");
                boolean onAir = id.equals(cur), editing = id.equals(edit);
                TextView t = Ui.label(this, sc.optString("name"), 14, 0xFFFFFFFF);
                t.setTypeface(Typeface.DEFAULT_BOLD);
                t.setGravity(Gravity.CENTER);
                t.setPadding(dp(14), 0, dp(14), 0);
                android.graphics.drawable.GradientDrawable bg = Ui.round(this, onAir ? Ui.RED : 0x33FFFFFF, 10);
                if (editing && studio && !onAir) bg.setStroke(dp(2), Ui.ORANGE);
                t.setBackground(bg);
                t.setOnClickListener(v -> op(J("pick").put2("id", id)));
                t.setOnLongClickListener(v -> { sceneMenu(id, sc.optString("name")); return true; });
                chips.addView(t, lpm(-2, -1, dp(3), 0, dp(3), 0));
            }
            if (studio) {
                TextView go = Ui.big(this, "⇄ Pasar al aire", Ui.ORANGE, this::take);
                chips.addView(go, lpm(-2, -1, dp(10), 0, 0, 0));
            }
        }
    }

    private void sceneMenu(String id, String name) {
        String[] it = {"Renombrar", "Duplicar", "Subir", "Bajar", "Eliminar"};
        dialog().setTitle(name).setItems(it, (d, w) -> {
            switch (w) {
                case 0: ask("Renombrar escena", name, s -> op(J("sceneRen").put2("id", id).put2("name", s))); break;
                case 1: op(J("sceneDup").put2("id", id)); break;
                case 2: op(J("sceneMove").put2("id", id).put2("dir", -1)); break;
                case 3: op(J("sceneMove").put2("id", id).put2("dir", 1)); break;
                case 4: sceneMenuDelete(id); break;
            }
        }).show();
    }

    private void sceneMenuDelete(String id) {
        if (scenes().length() <= 1) { Ui.toast(this, "Tiene que quedar al menos una escena"); return; }
        JSONObject sc = Studio.scene(st(), id);
        dialog().setTitle("¿Eliminar " + (sc == null ? "la escena" : "«" + sc.optString("name") + "»") + "?")
                .setNegativeButton("Cancelar", null)
                .setPositiveButton("Eliminar", (d, w) -> op(J("sceneDel").put2("id", id))).show();
    }

    // ---------------------------------------------------------------- fuentes
    private View sourcesDock() {
        LinearLayout d = dock("Fuentes");
        sourcesTitle = (TextView) d.getChildAt(0);
        ScrollView sv = new ScrollView(this);
        sourcesList = new LinearLayout(this);
        sourcesList.setOrientation(LinearLayout.VERTICAL);
        sv.addView(sourcesList);
        d.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout b = buttons();
        addBtn(b, "＋", "Agregar fuente", this::addSourceMenu);
        addBtn(b, "⚙", "Propiedades", () -> { JSONObject it = selItem(); if (it != null) itemProps(it); else Ui.toast(this, "Elige una fuente"); });
        addBtn(b, "▲", "Subir (encima)", () -> moveSel(1));
        addBtn(b, "▼", "Bajar", () -> moveSel(-1));
        addBtn(b, "✕", "Quitar", () -> { JSONObject it = selItem(); if (it != null) deleteItem(it); });
        d.addView(b);
        return d;
    }

    private void moveSel(int dir) {
        JSONObject it = selItem();
        if (it != null) op(J("itemMove").put2("id", it.optString("id")).put2("dir", dir));
    }

    private JSONObject editScene() { return Studio.scene(st(), st().optString("edit")); }

    private JSONObject selItem() { return Studio.item(editScene(), st().optString("sel")); }

    private static String icon(String kind) {
        switch (kind) {
            case "cam": return "📷";
            case "rcam": return "📱";
            case "screen": return "🖥";
            case "img": return "🖼";
            case "text": return "T";
            case "color": return "■";
            default: return "•";
        }
    }

    private void fillSources() {
        if (sourcesList == null) return;
        JSONObject sc = editScene();
        if (sourcesTitle != null) sourcesTitle.setText("Fuentes · " + (sc == null ? "" : sc.optString("name")));
        sourcesList.removeAllViews();
        JSONArray a = sc == null ? null : sc.optJSONArray("items");
        String sel = st().optString("sel");
        if (a == null || a.length() == 0) {
            TextView t = Ui.label(this, "Escena vacía. Toca ＋ para agregar una cámara, la pantalla, una imagen o un texto.", 13, 0xFF666666);
            t.setPadding(dp(6), dp(8), dp(6), dp(8));
            sourcesList.addView(t);
            return;
        }
        for (int i = a.length() - 1; i >= 0; i--) { // la de arriba primero, como en OBS
            final JSONObject it = a.optJSONObject(i);
            final String id = it.optString("id");
            boolean on = it.optBoolean("vis", true), picked = id.equals(sel);
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(Ui.round(this, picked ? 0x33F57C1F : 0x0D000000, 8));
            TextView eye = Ui.label(this, on ? "👁" : "◌", 16, Ui.INK);
            eye.setGravity(Gravity.CENTER);
            eye.setOnClickListener(v -> op(J("itemSet").put2("id", id).put2("p", J0().put2("vis", !on))));
            row.addView(eye, new LinearLayout.LayoutParams(dp(38), dp(40)));
            TextView t = Ui.label(this, icon(it.optString("kind")) + "  " + it.optString("name"), 14, on ? Ui.INK : 0xFF999999);
            t.setSingleLine(true);
            t.setTypeface(picked ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            row.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
            row.setOnClickListener(v -> op(J("sel").put2("id", id)));
            row.setOnLongClickListener(v -> { op(J("sel").put2("id", id)); itemMenu(it); return true; });
            sourcesList.addView(row, lpm(-1, -2, 0, dp(2), 0, dp(2)));
        }
    }

    private void itemMenu(JSONObject it) {
        String[] o = {"Propiedades…", "Posición rápida…", "Renombrar", "Subir (encima)", "Bajar", "Quitar"};
        dialog().setTitle(it.optString("name")).setItems(o, (d, w) -> {
            String id = it.optString("id");
            switch (w) {
                case 0: itemProps(it); break;
                case 1: positionMenu(id); break;
                case 2: ask("Renombrar fuente", it.optString("name"), s -> op(J("itemSet").put2("id", id).put2("p", J0().put2("name", s)))); break;
                case 3: op(J("itemMove").put2("id", id).put2("dir", 1)); break;
                case 4: op(J("itemMove").put2("id", id).put2("dir", -1)); break;
                case 5: deleteItem(it); break;
            }
        }).show();
    }

    private void deleteItem(JSONObject it) {
        dialog().setTitle("¿Quitar «" + it.optString("name") + "» de la escena?")
                .setNegativeButton("Cancelar", null)
                .setPositiveButton("Quitar", (d, w) -> op(J("itemDel").put2("id", it.optString("id")))).show();
    }

    /** Posiciones rápidas: pantalla completa, mitades, esquinas (imagen en imagen) y centro. */
    private static final String[] POS = {"Pantalla completa", "Mitad izquierda", "Mitad derecha", "Esquina superior izquierda",
            "Esquina superior derecha", "Esquina inferior izquierda", "Esquina inferior derecha", "Centro (mitad)", "Franja de abajo (títulos)"};
    private static final float[][] POS_R = {{0, 0, 1, 1}, {0, 0, .5f, 1}, {.5f, 0, .5f, 1}, {.03f, .04f, .3f, .3f},
            {.67f, .04f, .3f, .3f}, {.03f, .66f, .3f, .3f}, {.67f, .66f, .3f, .3f}, {.25f, .25f, .5f, .5f}, {.04f, .8f, .92f, .14f}};

    private void positionMenu(String id) {
        dialog().setTitle("Posición").setItems(POS, (d, w) -> {
            float[] r = POS_R[w];
            op(J("itemSet").put2("id", id).put2("p", J0().put2("x", r[0]).put2("y", r[1]).put2("w", r[2]).put2("h", r[3])));
        }).show();
    }

    // agregar
    private static final class Choice { String label; MonitorView.J item; Runnable action; }

    private void addSourceMenu() {
        final List<Choice> list = new ArrayList<>();
        JSONArray here = isPanel() ? mainCams : Cams.toJson(Cams.list(this));
        String where = isPanel() ? " (del principal)" : "";
        for (int i = 0; i < here.length(); i++) {
            JSONObject c = here.optJSONObject(i);
            Choice ch = new Choice();
            ch.label = "📷  " + c.optString("name") + where;
            ch.item = J0().put2("kind", "cam").put2("src", c.optString("id")).put2("name", c.optString("name"));
            list.add(ch);
        }
        if (!isSolo()) {
            JSONArray other = isPanel() ? Cams.toJson(Cams.list(this)) : Control.remoteCams;
            String w2 = isPanel() ? " de este teléfono (prestada)" : " del panel (prestada)";
            for (int i = 0; other != null && i < other.length(); i++) {
                JSONObject c = other.optJSONObject(i);
                Choice ch = new Choice();
                ch.label = "📱  " + c.optString("name") + w2;
                ch.item = J0().put2("kind", "rcam").put2("src", c.optString("id")).put2("name", c.optString("name") + " (otro teléfono)");
                list.add(ch);
            }
        }
        Choice scr = new Choice();
        scr.label = "🖥  Pantalla" + (isPanel() ? " del principal" : " de este teléfono") + " (juegos, apps)";
        scr.item = J0().put2("kind", "screen").put2("name", "Pantalla").put2("fit", "contain");
        list.add(scr);
        Choice img = new Choice();
        img.label = "🖼  Imagen…";
        img.action = this::pickImage;
        list.add(img);
        Choice txt = new Choice();
        txt.label = "T  Texto…";
        txt.action = () -> ask("Texto", "", this::addText);
        list.add(txt);
        Choice col = new Choice();
        col.label = "■  Color (fondo)";
        col.action = () -> pickColor("Color", true, c -> addItem(J0().put2("kind", "color").put2("name", "Color").put2("color", c)
                .put2("x", 0).put2("y", 0).put2("w", 1).put2("h", 1), false));
        list.add(col);
        String[] labels = new String[list.size()];
        for (int i = 0; i < labels.length; i++) labels[i] = list.get(i).label;
        dialog().setTitle("Agregar fuente a «" + (editScene() == null ? "" : editScene().optString("name")) + "»")
                .setItems(labels, (d, w) -> {
                    Choice c = list.get(w);
                    if (c.action != null) c.action.run();
                    else addItem(c.item, true);
                }).show();
    }

    /** La primera fuente llena la pantalla; las siguientes van en una esquina (imagen en imagen). */
    private void addItem(MonitorView.J it, boolean place) {
        if (place && !it.has("x")) {
            JSONObject sc = editScene();
            boolean empty = sc == null || sc.optJSONArray("items") == null || sc.optJSONArray("items").length() == 0;
            float[] r = empty ? POS_R[0] : POS_R[6];
            it.put2("x", r[0]).put2("y", r[1]).put2("w", r[2]).put2("h", r[3]);
        }
        if (!it.has("fit")) it.put2("fit", "cover");
        op(J("itemAdd").put2("item", it));
        if ("screen".equals(it.optString("kind")) && isEngine() && !Engine.hasProjection()) askScreen();
        if ("screen".equals(it.optString("kind")) && isPanel() && !stats.optBoolean("screen")) {
            cmd("game");
            Ui.toast(this, "Acepta la captura de pantalla en el principal");
        }
    }

    private void addText(String text) {
        if (text.trim().isEmpty()) return;
        JSONObject out = st().optJSONObject("out");
        float W = out == null ? 1280 : out.optInt("w", 1280), H = out == null ? 720 : out.optInt("h", 720);
        Bitmap b = Engine.textBitmap(text, 0xFFFFFFFF, 0x99000000, 96);
        int lines = text.split("\n").length;
        float h = Math.min(0.9f, 0.11f * lines * (W > H ? 1 : 0.6f)), w = h * H / W * b.getWidth() / b.getHeight();
        if (w > 0.92f) { h *= 0.92f / w; w = 0.92f; }
        b.recycle();
        addItem(J0().put2("kind", "text").put2("name", text.split("\n")[0]).put2("text", text)
                .put2("fg", 0xFFFFFFFF).put2("bg", 0x99000000)
                .put2("x", 0.04).put2("y", Math.max(0, 0.95 - h)).put2("w", w).put2("h", h), false);
    }

    // propiedades
    private static final int[] COLORS = {0xFFFFFFFF, 0xFF000000, 0xFFF57C1F, 0xFF2FA866, 0xFF2F7BE0, 0xFFE53935, 0xFFF2C12E,
            0xFF8E44AD, 0xFF00BCD4, 0xFF263238, 0x99000000, 0x00000000};
    private static final String[] COLOR_NAMES = {"Blanco", "Negro", "Naranjo", "Verde", "Azul", "Rojo", "Amarillo", "Morado",
            "Celeste", "Gris oscuro", "Negro transparente", "Sin fondo"};

    interface IntCb { void on(int v); }
    interface StrCb { void on(String s); }

    private void pickColor(String title, boolean solidOnly, IntCb cb) {
        int n = solidOnly ? COLORS.length - 2 : COLORS.length;
        String[] names = new String[n];
        System.arraycopy(COLOR_NAMES, 0, names, 0, n);
        dialog().setTitle(title).setItems(names, (d, w) -> cb.on(COLORS[w])).show();
    }

    private int colorIndex(int c) {
        for (int i = 0; i < COLORS.length; i++) if (COLORS[i] == c) return i;
        return 0;
    }

    private void itemProps(JSONObject it) {
        final String id = it.optString("id"), kind = it.optString("kind");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(8), dp(18), dp(4));
        final EditText name = edit(it.optString("name"));
        box.addView(Ui.title(this, "Nombre"));
        box.addView(name);
        EditText text = null;
        Spinner fg = null, bg = null, color = null, fit = null, rot = null;
        SeekBar zoom = null;
        CheckBox torch = null, mirror;
        if ("text".equals(kind)) {
            text = edit(it.optString("text"));
            text.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
            text.setMinLines(2);
            box.addView(Ui.title(this, "Texto"));
            box.addView(text);
            fg = spinner(COLOR_NAMES, colorIndex(it.optInt("fg", 0xFFFFFFFF)));
            box.addView(Ui.title(this, "Color de la letra"));
            box.addView(fg);
            bg = spinner(COLOR_NAMES, colorIndex(it.optInt("bg", 0x99000000)));
            box.addView(Ui.title(this, "Fondo"));
            box.addView(bg);
        }
        if ("color".equals(kind)) {
            color = spinner(COLOR_NAMES, colorIndex(it.optInt("color", 0xFF2FA866)));
            box.addView(Ui.title(this, "Color"));
            box.addView(color);
        }
        if ("cam".equals(kind) || "rcam".equals(kind)) {
            box.addView(Ui.title(this, "Acercar (zoom digital)"));
            zoom = new SeekBar(this);
            zoom.setMax(70);
            zoom.setProgress(Math.round(((float) it.optDouble("zoom", 1) - 1) * 10));
            box.addView(zoom);
            torch = new CheckBox(this);
            torch.setText("Linterna encendida (si la cámara tiene)");
            torch.setChecked(it.optBoolean("torch"));
            box.addView(torch);
        }
        if (!"color".equals(kind) && !"text".equals(kind)) {
            fit = spinner(new String[]{"Cubrir (recorta)", "Ajustar (barras)", "Estirar"},
                    "contain".equals(it.optString("fit")) ? 1 : "stretch".equals(it.optString("fit")) ? 2 : 0);
            box.addView(Ui.title(this, "Ajuste dentro del cuadro"));
            box.addView(fit);
        }
        rot = spinner(new String[]{"Sin girar", "Girar 90°", "Girar 180°", "Girar 270°"}, (it.optInt("rot") / 90) % 4);
        box.addView(Ui.title(this, "Giro"));
        box.addView(rot);
        mirror = new CheckBox(this);
        mirror.setText("Voltear (espejo)");
        mirror.setChecked(it.optBoolean("mirror"));
        box.addView(mirror);
        box.addView(Ui.title(this, "Opacidad"));
        final SeekBar alpha = new SeekBar(this);
        alpha.setMax(100);
        alpha.setProgress(Math.round((float) it.optDouble("alpha", 1) * 100));
        box.addView(alpha);
        TextView pos = Ui.big(this, "Posición rápida…", Ui.GREEN, () -> positionMenu(id));
        box.addView(pos, lpm(-1, dp(40), 0, dp(10), 0, dp(6)));
        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        final EditText fText = text;
        final Spinner fFg = fg, fBg = bg, fColor = color, fFit = fit, fRot = rot;
        final SeekBar fZoom = zoom;
        final CheckBox fTorch = torch, fMirror = mirror;
        dialog().setTitle("Propiedades · " + it.optString("name")).setView(sv)
                .setNegativeButton("Cancelar", null)
                .setPositiveButton("Listo", (d, w) -> {
                    MonitorView.J p = J0().put2("name", name.getText().toString());
                    if (fText != null) p.put2("text", fText.getText().toString());
                    if (fFg != null) p.put2("fg", COLORS[fFg.getSelectedItemPosition()]);
                    if (fBg != null) p.put2("bg", COLORS[fBg.getSelectedItemPosition()]);
                    if (fColor != null) p.put2("color", COLORS[fColor.getSelectedItemPosition()]);
                    if (fZoom != null) p.put2("zoom", 1 + fZoom.getProgress() / 10.0);
                    if (fTorch != null) p.put2("torch", fTorch.isChecked());
                    if (fFit != null) p.put2("fit", new String[]{"cover", "contain", "stretch"}[fFit.getSelectedItemPosition()]);
                    p.put2("rot", fRot.getSelectedItemPosition() * 90);
                    p.put2("mirror", fMirror.isChecked());
                    p.put2("alpha", alpha.getProgress() / 100.0);
                    op(J("itemSet").put2("id", id).put2("p", p));
                    if ("rcam".equals(kind) && fZoom != null) { // el zoom de la cámara prestada lo aplica el otro teléfono
                        JSONObject m = new JSONObject();
                        try { m.put("t", "syTune"); m.put("zoom", 1 + fZoom.getProgress() / 10.0); m.put("torch", fTorch.isChecked()); }
                        catch (Exception ignored) { }
                        if (isPanel()) LinkService.lendTuneLocal(m); else LinkService.send(m);
                    }
                }).show();
    }

    // ---------------------------------------------------------------- mezclador de audio
    private View mixerDock() {
        LinearLayout d = dock("Mezclador de audio");
        ScrollView sv = new ScrollView(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        sv.addView(col);
        d.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1));
        micMeter = new Ui.Meter(this);
        appMeter = new Ui.Meter(this);
        micBar = new SeekBar(this);
        appBar = new SeekBar(this);
        micMute = Ui.sym(this, "🔊", "Silenciar micrófono", () -> mute("mic"));
        appMute = Ui.sym(this, "🔊", "Silenciar audio del teléfono", () -> mute("app"));
        channel(col, "🎤 Micrófono" + (isPanel() ? " (principal)" : ""), "mic", micMeter, micBar, micMute);
        channel(col, "🎮 Audio del teléfono", "app", appMeter, appBar, appMute);
        TextView hint = Ui.label(this, "El audio del teléfono (juegos, videos) se activa con ☰ › Capturar la pantalla (Android 10 o más nuevo).", 11, 0xFF777777);
        hint.setPadding(dp(4), dp(6), dp(4), 0);
        col.addView(hint);
        return d;
    }

    private void channel(LinearLayout col, String name, String ch, Ui.Meter meter, SeekBar bar, TextView mute) {
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = Ui.label(this, name, 14, Ui.INK);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        head.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        head.addView(mute, new LinearLayout.LayoutParams(dp(42), dp(34)));
        col.addView(head, lpm(-1, -2, 0, dp(6), 0, dp(2)));
        col.addView(meter, lpm(-1, dp(10), dp(4), dp(2), dp(4), dp(2)));
        bar.setMax(200);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) {
                if (user) op(J("audio").put2("ch", ch).put2("vol", p / 100.0), true);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { op(J("audio").put2("ch", ch).put2("vol", s.getProgress() / 100.0)); }
        });
        col.addView(bar);
    }

    private void mute(String ch) {
        JSONObject a = st().optJSONObject("audio");
        JSONObject c = a == null ? null : a.optJSONObject(ch);
        op(J("audio").put2("ch", ch).put2("mute", c == null || !c.optBoolean("mute")));
    }

    private void fillMixer() {
        JSONObject a = st().optJSONObject("audio");
        if (a == null || micBar == null) return;
        JSONObject m = a.optJSONObject("mic"), p = a.optJSONObject("app");
        if (m != null) {
            if (!micBar.isPressed()) micBar.setProgress((int) Math.round(m.optDouble("vol", 1) * 100));
            micMute.setText(m.optBoolean("mute") ? "🔇" : "🔊");
            micMute.setBackground(Ui.round(this, m.optBoolean("mute") ? 0x55E53935 : 0x14000000, 10));
        }
        if (p != null) {
            if (!appBar.isPressed()) appBar.setProgress((int) Math.round(p.optDouble("vol", 1) * 100));
            appMute.setText(p.optBoolean("mute") ? "🔇" : "🔊");
            appMute.setBackground(Ui.round(this, p.optBoolean("mute") ? 0x55E53935 : 0x14000000, 10));
        }
    }

    /** Vúmetros: en el motor se leen directo (rápido); en el panel llegan con el estado. */
    private void meterLoop() {
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (isFinishing()) return;
                Engine e = Engine.peek();
                if (isEngine() && e != null && micMeter != null) {
                    micMeter.set(e.audio.micPeak);
                    appMeter.set(e.audio.appPeak);
                }
                ui.postDelayed(this, 60);
            }
        }, 60);
    }

    // ---------------------------------------------------------------- controles
    private TextView studioBtn, transBtn, lendInfo, ctrlInfo;

    private View controlsDock() {
        LinearLayout d = dock("Controles");
        ScrollView sv = new ScrollView(this);
        controlsBox = new LinearLayout(this);
        controlsBox.setOrientation(LinearLayout.VERTICAL);
        sv.addView(controlsBox);
        d.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1));
        if (isPanel()) {
            FrameLayout tf = new FrameLayout(this);
            thumb = new ImageView(this);
            thumb.setScaleType(ImageView.ScaleType.FIT_CENTER);
            thumb.setBackgroundColor(Ui.DARK);
            tf.addView(thumb, new FrameLayout.LayoutParams(-1, -1));
            TextView l = Ui.label(this, "PROGRAMA", 10, 0xFFFFFFFF);
            l.setPadding(dp(4), dp(1), dp(4), dp(1));
            l.setBackground(Ui.round(this, 0xAAE53935, 4));
            FrameLayout.LayoutParams ll = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
            ll.setMargins(dp(4), dp(4), 0, 0);
            tf.addView(l, ll);
            controlsBox.addView(tf, new LinearLayout.LayoutParams(-1, dp(110)));
        }
        liveBtn = Ui.big(this, "● Iniciar transmisión", Ui.RED, this::toggleLive);
        controlsBox.addView(liveBtn, lpm(-1, dp(44), 0, dp(6), 0, dp(3)));
        recBtn = Ui.big(this, "● Grabar", Ui.BLUE, this::toggleRec);
        controlsBox.addView(recBtn, lpm(-1, dp(40), 0, dp(3), 0, dp(3)));
        studioBtn = Ui.big(this, "Modo estudio", 0xFF607D8B, () -> op(J("studio").put2("on", !st().optBoolean("studio"))));
        controlsBox.addView(studioBtn, lpm(-1, dp(38), 0, dp(3), 0, dp(3)));
        transBtn = Ui.big(this, "Transición", 0xFF607D8B, this::transitionDialog);
        controlsBox.addView(transBtn, lpm(-1, dp(38), 0, dp(3), 0, dp(3)));
        TextView game = Ui.big(this, "🎮 Modo juego", 0xFF6A1B9A, () -> { if (isEngine()) gameMode(); else cmd("game"); });
        controlsBox.addView(game, lpm(-1, dp(38), 0, dp(3), 0, dp(3)));
        TextView set = Ui.big(this, "⚙ Ajustes de transmisión", Ui.GREEN, this::settingsDialog);
        controlsBox.addView(set, lpm(-1, dp(38), 0, dp(3), 0, dp(3)));
        lendInfo = Ui.label(this, "", 12, 0xFF2F7BE0);
        controlsBox.addView(lendInfo);
        ctrlInfo = Ui.label(this, "", 12, 0xFF666666);
        controlsBox.addView(ctrlInfo);
        return d;
    }

    private void fillControls() {
        JSONObject s = st();
        boolean studio = s.optBoolean("studio");
        if (studioBtn != null) {
            studioBtn.setText(studio ? "Modo estudio: SÍ (toca para salir)" : "Modo estudio: no");
            studioBtn.setBackground(Ui.round(this, studio ? Ui.ORANGE : 0xFF607D8B, 12));
        }
        JSONObject tr = s.optJSONObject("trans");
        if (transBtn != null && tr != null) {
            String type = tr.optString("type", "fade");
            transBtn.setText("Transición: " + ("cut".equals(type) ? "Corte" : "slide".equals(type) ? "Deslizar" : "Fundido")
                    + ("cut".equals(type) ? "" : " · " + tr.optInt("ms", 300) + " ms"));
        }
        if (lendInfo != null) {
            String l = isPanel() ? LinkService.lendingState() : null;
            lendInfo.setText(l == null ? "" : "📱 " + l);
            lendInfo.setVisibility(l == null ? View.GONE : View.VISIBLE);
        }
    }

    private void transitionDialog() {
        JSONObject tr = st().optJSONObject("trans");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(8), dp(18), dp(4));
        String type = tr == null ? "fade" : tr.optString("type", "fade");
        Spinner sp = spinner(new String[]{"Corte (instantáneo)", "Fundido", "Deslizar"}, "cut".equals(type) ? 0 : "slide".equals(type) ? 2 : 1);
        box.addView(Ui.title(this, "Tipo"));
        box.addView(sp);
        TextView ms = Ui.title(this, "");
        SeekBar bar = new SeekBar(this);
        bar.setMax(20);
        bar.setProgress((tr == null ? 300 : tr.optInt("ms", 300)) / 100);
        ms.setText("Duración: " + bar.getProgress() * 100 + " ms");
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean u) { ms.setText("Duración: " + p * 100 + " ms"); }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        box.addView(ms);
        box.addView(bar);
        dialog().setTitle("Transición entre escenas").setView(box).setNegativeButton("Cancelar", null)
                .setPositiveButton("Listo", (d, w) -> op(J("trans").put2("type", new String[]{"cut", "fade", "slide"}[sp.getSelectedItemPosition()])
                        .put2("ms", bar.getProgress() * 100))).show();
    }

    // ---------------------------------------------------------------- transmitir / grabar
    private boolean isLive() { return stats.optBoolean("live"); }

    private boolean isRec() { return stats.optBoolean("rec"); }

    private void toggleLive() {
        if (isLive()) {
            dialog().setTitle("¿Terminar la transmisión?").setNegativeButton("Seguir en vivo", null)
                    .setPositiveButton("Terminar", (d, w) -> cmd("stopLive")).show();
            return;
        }
        JSONObject s = st().optJSONObject("stream");
        if (s == null || s.optString("key").trim().isEmpty()) { settingsDialog(); Ui.toast(this, "Primero pon la clave de transmisión"); return; }
        cmd("live");
    }

    private void toggleRec() { cmd(isRec() ? "stopRec" : "rec"); }

    private void cmd(String c) {
        if (isEngine()) {
            String msg = Control.cmd(this, c);
            if (msg != null) Ui.toast(this, msg);
            onEngineStats();
        } else {
            if (!connected) { Ui.toast(this, "El principal no está conectado"); return; }
            JSONObject m = new JSONObject();
            try { m.put("t", "syCmd"); m.put("c", c); } catch (Exception ignored) { }
            LinkService.send(m);
        }
    }

    private final Engine.Listener engineListener = new Engine.Listener() {
        @Override public void onLiveState(String state, boolean error) {
            if (error) Ui.toast(ShowActivity.this, state);
            onEngineStats();
        }

        @Override public void onRecSaved(String where, Uri uri) {
            if (where == null) { Ui.toast(ShowActivity.this, "La grabación quedó vacía"); return; }
            Control.tell("Grabación guardada en " + where);
            dialog().setTitle("Grabación guardada").setMessage(where)
                    .setNegativeButton("Cerrar", null)
                    .setPositiveButton("Ver", (d, w) -> {
                        try { startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)); } catch (Exception ignored) { }
                    }).show();
        }
    };

    private void onEngineStats() {
        stats = Control.lastStats;
        if (studioShown != st().optBoolean("studio") && monitorBox != null) buildMonitors();
        showStats();
    }

    /** Barra de estado y botones según el estado del motor. */
    private void showStats() {
        JSONObject s = stats;
        boolean live = s.optBoolean("live"), rec = s.optBoolean("rec");
        String state = s.optString("state");
        StringBuilder b = new StringBuilder();
        int bg = 0x33FFFFFF;
        if (live) {
            if ("EN VIVO".equals(state)) {
                b.append("● EN VIVO ").append(Ui.clock(s.optLong("liveSec"))).append(" · ").append(s.optInt("kbps")).append(" kbps");
                bg = Ui.RED;
            } else { b.append(state); bg = s.optBoolean("err") ? 0xFFB71C1C : 0xFFF2A12E; }
            if (s.optLong("drop") > 0) b.append(" · perdidos ").append(s.optLong("drop"));
        }
        if (rec) {
            if (b.length() > 0) b.append("  ·  ");
            b.append("● REC ").append(Ui.clock(s.optLong("recSec")));
            if (!live) bg = Ui.BLUE;
        }
        if (b.length() > 0) b.append(" · ").append(s.optInt("fps")).append(" fps");
        else if (isPanel() && !connected) b.append("Sin conexión con el principal");
        else b.append("Listo · ").append(s.optInt("w", 1280)).append("×").append(s.optInt("h", 720)).append(" · ").append(s.optInt("fps")).append(" fps");
        if (s.has("micErr")) b.append(" · ").append(s.optString("micErr"));
        if (statusChip != null) {
            statusChip.setText(b.toString());
            statusChip.setBackground(Ui.round(this, bg, 12));
        }
        for (TextView t : new TextView[]{liveBtn, liveBtn2}) {
            if (t == null) continue;
            t.setText(live ? (t == liveBtn ? "■ Terminar transmisión" : "■ En vivo") : (t == liveBtn ? "● Iniciar transmisión" : "● Transmitir"));
            t.setBackground(Ui.round(this, live ? 0xFF7F0000 : Ui.RED, 12));
        }
        for (TextView t : new TextView[]{recBtn, recBtn2}) {
            if (t == null) continue;
            t.setText(rec ? "■ Detener grabación" : "● Grabar");
            t.setBackground(Ui.round(this, rec ? 0xFF0D3C7A : Ui.BLUE, 12));
        }
        if (isPanel() && micMeter != null) {
            micMeter.set((float) s.optDouble("mic"));
            appMeter.set((float) s.optDouble("app"));
        }
        if (ctrlInfo != null) {
            String info = s.optBoolean("screen") ? "🖥 Capturando la pantalla" + (s.optBoolean("hasApp") ? " y su audio" : "") : "";
            if (s.has("recErr")) info += (info.isEmpty() ? "" : "\n") + s.optString("recErr");
            ctrlInfo.setText(info);
        }
    }

    // ================================================================ ajustes de transmisión
    private void settingsDialog() {
        JSONObject stream = st().optJSONObject("stream"), out = st().optJSONObject("out");
        if (stream == null || out == null) return;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(8), dp(18), dp(4));
        String[] svcNames = new String[Studio.SERVICES.length];
        int svcAt = 0;
        for (int i = 0; i < svcNames.length; i++) {
            svcNames[i] = Studio.SERVICES[i][1];
            if (Studio.SERVICES[i][0].equals(stream.optString("svc"))) svcAt = i;
        }
        Spinner svc = spinner(svcNames, svcAt);
        box.addView(Ui.title(this, "Servicio"));
        box.addView(svc);
        EditText url = edit(stream.optString("url"));
        url.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        box.addView(Ui.title(this, "Servidor (rtmp:// o rtmps://)"));
        box.addView(url);
        EditText key = edit(stream.optString("key"));
        key.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.addView(Ui.title(this, "Clave de transmisión"));
        box.addView(key);
        CheckBox show = new CheckBox(this);
        show.setText("Mostrar la clave");
        show.setOnCheckedChangeListener((v, on) -> {
            key.setInputType(InputType.TYPE_CLASS_TEXT | (on ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD : InputType.TYPE_TEXT_VARIATION_PASSWORD));
            key.setSelection(key.getText().length());
        });
        box.addView(show);
        final boolean[] first = {true};
        svc.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> p, View v, int pos, long id) {
                if (first[0]) { first[0] = false; return; }
                url.setText(Studio.SERVICES[pos][2]);
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> p) { }
        });
        TextView help = Ui.label(this, "La clave está en el panel de transmisión del servicio (YouTube Studio › Transmitir en vivo; "
                + "Twitch › Panel de control del creador › Configuración › Transmisión). No la compartas.", 12, 0xFF777777);
        box.addView(help);
        int sizeAt = 0;
        for (int i = 0; i < Studio.SIZES.length; i++)
            if (Studio.SIZES[i][0] == out.optInt("w") && Studio.SIZES[i][1] == out.optInt("h")) sizeAt = i;
        Spinner size = spinner(Studio.SIZE_NAMES, sizeAt);
        box.addView(Ui.title(this, "Resolución de salida"));
        box.addView(size);
        final int[] fpsList = {24, 30, 60};
        int fpsAt = out.optInt("fps", 30) == 24 ? 0 : out.optInt("fps", 30) == 60 ? 2 : 1;
        Spinner fps = spinner(new String[]{"24 cuadros/s", "30 cuadros/s", "60 cuadros/s (si el teléfono aguanta)"}, fpsAt);
        box.addView(Ui.title(this, "Cuadros por segundo"));
        box.addView(fps);
        EditText kbps = edit(String.valueOf(out.optInt("kbps", 2500)));
        kbps.setInputType(InputType.TYPE_CLASS_NUMBER);
        box.addView(Ui.title(this, "Video (kbps) · 720p: 2500–4000 · 1080p: 4500–6000"));
        box.addView(kbps);
        final int[] aList = {96, 128, 160};
        int aAt = out.optInt("akbps", 128) == 96 ? 0 : out.optInt("akbps", 128) == 160 ? 2 : 1;
        Spinner ak = spinner(new String[]{"Audio 96 kbps", "Audio 128 kbps", "Audio 160 kbps"}, aAt);
        box.addView(ak);
        if (isLive() || isRec()) {
            TextView w = Ui.label(this, "Resolución y cuadros cambian la próxima vez (ahora se está transmitiendo o grabando).", 12, Ui.RED);
            box.addView(w);
        }
        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        dialog().setTitle("Ajustes de transmisión").setView(sv).setNegativeButton("Cancelar", null)
                .setPositiveButton("Guardar", (d, w) -> {
                    int k;
                    try { k = Integer.parseInt(kbps.getText().toString().trim()); } catch (Exception e) { k = 2500; }
                    k = Math.max(300, Math.min(20000, k));
                    op(J("stream").put2("p", J0().put2("svc", Studio.SERVICES[svc.getSelectedItemPosition()][0])
                            .put2("url", url.getText().toString().trim()).put2("key", key.getText().toString().trim())));
                    int[] sz = Studio.SIZES[size.getSelectedItemPosition()];
                    op(J("out").put2("p", J0().put2("w", sz[0]).put2("h", sz[1]).put2("fps", fpsList[fps.getSelectedItemPosition()])
                            .put2("kbps", k).put2("akbps", aList[ak.getSelectedItemPosition()])));
                    if (isSolo()) sizeSoloMonitor();
                }).show();
    }

    // ================================================================ menú
    private void menu() {
        ArrayList<String> items = new ArrayList<>();
        ArrayList<Runnable> acts = new ArrayList<>();
        if (isEngine()) {
            boolean on = Engine.hasProjection();
            items.add("🎮 Modo juego (juego aquí, controles " + (isSolo() ? "en la notificación)" : "abajo)"));
            acts.add(this::gameMode);
            items.add(on ? "Dejar de capturar la pantalla" : "Capturar la pantalla de este teléfono");
            acts.add(() -> { if (on) cmd("stopScreen"); else askScreen(); });
        } else {
            items.add("🎮 Modo juego en el principal");
            acts.add(() -> cmd("game"));
        }
        if (MAIN.equals(role)) {
            items.add("Mostrar/ocultar el panel en este teléfono");
            acts.add(this::togglePanelOverlay);
            items.add("Traer el panel al frente (extendido)");
            acts.add(() -> sendT("syShow"));
        }
        if (isPanel()) {
            items.add("Permisos para que el panel aparezca solo");
            acts.add(this::overlayDialog);
            items.add("Dejar de prestar mi cámara");
            acts.add(() -> { LinkService.stopLend(); refresh(); });
        }
        if (!isSolo()) {
            items.add("Conexión entre teléfonos…");
            acts.add(this::connectionDialog);
        }
        items.add("Buscar actualización");
        acts.add(() -> Updater.check(this));
        items.add("Cambiar el papel de este teléfono");
        acts.add(() -> dialog().setTitle("Cambiar el papel").setMessage("Se cierra Show You y al abrirlo eliges de nuevo.")
                .setNegativeButton("Cancelar", null).setPositiveButton("Cambiar", (d, w) -> {
                    prefs.edit().remove("role").apply();
                    shutdown(false);
                    startActivity(new Intent(this, ShowActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
                }).show());
        items.add("Acerca de Show You");
        acts.add(this::about);
        dialog().setTitle("Show You").setItems(items.toArray(new String[0]), (d, w) -> acts.get(w).run()).show();
    }

    private void about() {
        dialog().setTitle("Show You " + Updater.clean(Updater.installed(this)))
                .setMessage("Estudio de transmisión en vivo para Android, al estilo de OBS.\n\n"
                        + "• Principal (arriba): cámaras, monitora, transmisión y grabación.\n"
                        + "• Extendido (abajo): panel de control y cámara prestada.\n"
                        + "• Un solo teléfono: todo junto, parado.\n\n"
                        + "Escenas con fuentes: cámaras de este teléfono, cámara del otro teléfono, pantalla, imagen, texto y color. "
                        + "Arrastra las fuentes en la monitora y agrándalas con dos dedos; doble toque = pantalla completa.\n\n"
                        + "Transmite por RTMP/RTMPS a YouTube, Twitch, Facebook, Kick o un servidor propio, y graba en MP4 "
                        + "(Películas › Show You).\n\nPapel de este teléfono: " + roleName())
                .setPositiveButton("Cerrar", null).show();
    }

    private String roleName() { return MAIN.equals(role) ? "Principal" : isPanel() ? "Extendido" : "Un solo teléfono"; }

    private void connectionDialog() {
        String txt = "Este teléfono: " + roleName() + "\nIP en el WiFi: " + Net.localIp() + "\nEstado: "
                + (connected ? "conectado con " + connInfo : connInfo)
                + "\n\nLos dos teléfonos deben estar en el mismo WiFi (o uno compartiendo internet al otro). "
                + "Si no se encuentran solos, escribe en el principal la IP del extendido.";
        AlertDialog.Builder b = dialog().setTitle("Conexión").setMessage(txt).setNegativeButton("Cerrar", null);
        if (MAIN.equals(role)) b.setPositiveButton("Escribir IP…", (d, w) -> ask("IP del extendido", prefs.getString("ip", "192.168."), ip -> {
            prefs.edit().putString("ip", ip.trim()).apply();
            LinkService.connectTo(ip.trim());
        }));
        b.show();
    }

    private void overlayDialog() {
        dialog().setTitle("Panel automático")
                .setMessage("Para que el panel aparezca solo cuando abras Show You en el principal, Android pide permitir "
                        + "\"Mostrar sobre otras apps\" para Show You en este teléfono.")
                .setNegativeButton("Ahora no", null)
                .setPositiveButton("Abrir ajustes", (d, w) -> {
                    try { startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()))); }
                    catch (Exception ignored) { }
                }).show();
    }

    // ================================================================ captura de pantalla e imágenes
    private void askScreen() {
        if (Build.VERSION.SDK_INT < 29) Ui.toast(this, "En este Android se captura la imagen, pero no el audio del teléfono");
        try {
            MediaProjectionManager pm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            startActivityForResult(pm.createScreenCaptureIntent(), 9);
        } catch (Exception e) { Ui.toast(this, "Este teléfono no permite capturar la pantalla"); }
    }

    private void pickImage() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*");
        try { startActivityForResult(i, 8); } catch (Exception e) { Ui.toast(this, "No hay selector de archivos"); }
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == 9) {
            boolean game = pendingGame;
            pendingGame = false;
            if (result == RESULT_OK && data != null) {
                LinkService.startProjection(this, result, data);
                if (game) ui.postDelayed(this::gameMode, 900);
                else dialog().setTitle("Capturando la pantalla")
                        .setMessage("La pantalla de este teléfono ya está en la escena al aire. Abre tu juego: "
                                + (MAIN.equals(role) ? "desde el panel de abajo manejas escenas, audio y transmisión." : "Show You sigue detrás."))
                        .setNegativeButton("Quedarme aquí", null)
                        .setPositiveButton("Ir al juego", (d, w) -> moveTaskToBack(true)).show();
            } else Ui.toast(this, "No se aceptó la captura de pantalla");
        } else if (code == 8 && result == RESULT_OK && data != null && data.getData() != null) {
            final Uri u = data.getData();
            new Thread(() -> importImage(u), "sy-imagen").start();
        }
    }

    private void importImage(Uri u) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            try (InputStream in = getContentResolver().openInputStream(u)) { BitmapFactory.decodeStream(in, null, o); }
            int sample = 1;
            while (Math.max(o.outWidth, o.outHeight) / sample > 2560) sample *= 2;
            o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            Bitmap b;
            try (InputStream in = getContentResolver().openInputStream(u)) { b = BitmapFactory.decodeStream(in, null, o); }
            if (b == null) throw new Exception();
            float k = Math.min(1f, 1920f / Math.max(b.getWidth(), b.getHeight()));
            if (k < 1) b = Bitmap.createScaledBitmap(b, Math.round(b.getWidth() * k), Math.round(b.getHeight() * k), true);
            boolean alpha = b.hasAlpha();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            b.compress(alpha ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG, 88, out);
            String name = "img" + System.currentTimeMillis() + (alpha ? ".png" : ".jpg");
            JSONObject outCfg = st().optJSONObject("out");
            float W = outCfg == null ? 1280 : outCfg.optInt("w", 1280), H = outCfg == null ? 720 : outCfg.optInt("h", 720);
            float w = 0.4f, h = w * W / H * b.getHeight() / b.getWidth();
            if (h > 0.9f) { w *= 0.9f / h; h = 0.9f; }
            final MonitorView.J item = J0().put2("kind", "img").put2("img", name).put2("name", "Imagen").put2("fit", "contain")
                    .put2("x", (1 - w) / 2).put2("y", (1 - h) / 2).put2("w", w).put2("h", h);
            final byte[] bytes = out.toByteArray();
            ui.post(() -> {
                if (isEngine()) {
                    if (Control.saveImage(this, name, bytes)) addItem(item, false);
                } else {
                    JSONObject m = new JSONObject();
                    try {
                        m.put("t", "syImg");
                        m.put("name", name);
                        m.put("d", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP));
                        m.put("op", J("itemAdd").put2("item", item));
                    } catch (Exception ignored) { }
                    LinkService.send(m);
                    Ui.toast(this, "Enviando la imagen al principal…");
                }
            });
        } catch (Exception e) {
            ui.post(() -> Ui.toast(this, "No se pudo abrir la imagen"));
        }
    }

    // ================================================================ cerrar
    private void closeAll() {
        boolean busy = isLive() || isRec();
        dialog().setTitle("¿Cerrar Show You?")
                .setMessage((busy ? "Se terminará la transmisión / grabación. " : "") + (isSolo() ? "" : "Se cierra en los dos teléfonos."))
                .setNegativeButton("Cancelar", null)
                .setPositiveButton("Cerrar", (d, w) -> { shutdown(true); finishAndRemoveTask(); }).show();
    }

    private void shutdown(boolean both) {
        if (both) sendT("syQuit");
        Engine e = Engine.peek();
        if (e != null) e.shutdown();
        ui.postDelayed(() -> LinkService.stop(getApplicationContext()), both ? 400 : 0);
    }

    // ================================================================ mensajes del otro teléfono
    @Override public void onMessage(JSONObject m) {
        switch (m.optString("t")) {
            case "syState":
                if (isPanel() && m.optJSONObject("s") != null) { panelState = m.optJSONObject("s"); refreshSoon(); }
                break;
            case "syStat":
                if (isPanel() && m.optJSONObject("s") != null) { stats = m.optJSONObject("s"); showStats(); }
                break;
            case "syThumb":
                if (thumb != null) {
                    try {
                        byte[] d = android.util.Base64.decode(m.optString("d"), android.util.Base64.DEFAULT);
                        Bitmap b = BitmapFactory.decodeByteArray(d, 0, d.length);
                        if (b != null) thumb.setImageBitmap(b);
                    } catch (Exception ignored) { }
                }
                break;
            case "syCams": mainCams = m.optJSONArray("cams") == null ? new JSONArray() : m.optJSONArray("cams"); break;
            case "syMsg": Ui.toast(this, m.optString("msg")); break;
            case "syLending": refresh(); break;
            case "syQuit":
                shutdown(false);
                finishAndRemoveTask();
                break;
        }
    }

    @Override public void onState(boolean on, String info) {
        boolean was = connected;
        connected = on;
        connInfo = info;
        if (connChip != null) {
            connChip.setText(on ? (isPanel() ? "● Principal" : "● Panel") : (isPanel() ? "○ Esperando…" : "○ Buscando panel…"));
            connChip.setBackground(Ui.round(this, on ? 0x662FA866 : 0x33FFFFFF, 10));
        }
        if (on && !was && isPanel()) {
            sendT("syHello");
            JSONObject c = new JSONObject();
            try { c.put("t", "syCams"); c.put("cams", Cams.toJson(Cams.list(this))); } catch (Exception ignored) { }
            LinkService.send(c);
            panelVisible(visible);
        }
        if (on && !was && MAIN.equals(role) && visible) sendT("syShow");
        if (isPanel()) showStats();
    }

    // ================================================================ refrescar
    private JSONObject st() { return isEngine() ? Studio.get(this).root : panelState; }

    private JSONArray scenes() { JSONArray a = st().optJSONArray("scenes"); return a == null ? new JSONArray() : a; }

    private boolean refreshPending;

    private void refreshSoon() {
        if (refreshPending) return;
        refreshPending = true;
        ui.postDelayed(() -> { refreshPending = false; refresh(); }, 90);
    }

    private void refresh() {
        if (root == null) return;
        fillScenes();
        fillSources();
        fillMixer();
        fillControls();
        if (monitorBox != null && studioShown != st().optBoolean("studio") && Engine.peek() != null) buildMonitors();
        showStats();
    }

    /** Orden al estudio: aquí si este teléfono es el motor; si no, al principal. */
    private void op(JSONObject o) { op(o, false); }

    /** drag = cambio en curso (deslizador): no se guarda ni se reparte en cada paso. */
    private void op(JSONObject o, boolean drag) {
        if (isEngine()) Control.op(this, o, drag);
        else {
            if (!connected) { if (!drag) Ui.toast(this, "El principal no está conectado"); return; }
            JSONObject m = new JSONObject();
            try { m.put("t", "syOp"); m.put("op", o); m.put("drag", drag); } catch (Exception ignored) { }
            LinkService.send(m);
        }
    }

    // ================================================================ ayudas
    private static MonitorView.J J(String t) { MonitorView.J o = new MonitorView.J(); o.put2("t", t); return o; }

    private static MonitorView.J J0() { return new MonitorView.J(); }

    private AlertDialog.Builder dialog() { return new AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert); }

    private EditText edit(String v) {
        EditText e = new EditText(this);
        e.setText(v);
        e.setSingleLine(true);
        return e;
    }

    private Spinner spinner(String[] items, int sel) {
        Spinner s = new Spinner(this);
        ArrayAdapter<String> a = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, items);
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        s.setAdapter(a);
        s.setSelection(Math.max(0, Math.min(items.length - 1, sel)));
        return s;
    }

    private void ask(String title, String value, StrCb cb) {
        EditText e = edit(value);
        e.setSelectAllOnFocus(true);
        FrameLayout f = new FrameLayout(this);
        f.setPadding(dp(20), dp(8), dp(20), 0);
        f.addView(e);
        dialog().setTitle(title).setView(f).setNegativeButton("Cancelar", null)
                .setPositiveButton("Listo", (d, w) -> cb.on(e.getText().toString())).show();
    }

    private static LinearLayout.LayoutParams lpm(int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.setMargins(l, t, r, b);
        return lp;
    }

    private static LinearLayout.LayoutParams lpm(int w, int h, int l, int t, int r, int b, float weight) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h, weight);
        lp.setMargins(l, t, r, b);
        return lp;
    }
}
