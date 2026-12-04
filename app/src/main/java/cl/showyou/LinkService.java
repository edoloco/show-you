package cl.showyou;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.IBinder;
import android.provider.Settings;

import org.json.JSONObject;

/**
 * Servicio en primer plano. Mantiene:
 *  - la conexión entre los dos teléfonos (Net), aunque la pantalla esté en segundo plano;
 *  - en el teléfono motor (principal o solo): cámara, micrófono y captura de pantalla vivos mientras se
 *    transmite con la pantalla apagada (por eso declara esos tipos);
 *  - en el extendido: la cámara que se presta al principal.
 * Los mensajes del panel al motor los atiende Control (sin depender de la pantalla).
 */
public final class LinkService extends Service implements Net.Listener {

    static final String CHANNEL = "conexion", CH_ALERT = "avisos";
    private static LinkService inst;
    private static Net.Listener client;
    private static boolean connected;
    private static String info = "";
    private static RemoteCam.Sender lending;

    private Net net;
    private String role;
    private static int projCode;
    private static Intent projData;

    static void start(Context c, String role) {
        Intent i = new Intent(c, LinkService.class).putExtra("role", role);
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
        } catch (Exception ignored) { }
    }

    static void stop(Context c) {
        stopLend();
        c.stopService(new Intent(c, LinkService.class));
    }

    static void attach(Net.Listener l) {
        client = l;
        if (l != null) l.onState(connected, info);
    }

    static void detach(Net.Listener l) { if (client == l) client = null; }

    static void send(JSONObject m) {
        LinkService s = inst;
        if (s != null && s.net != null) s.net.send(m);
    }

    static boolean isConnected() { return connected; }

    static String peer() { LinkService s = inst; return s != null && s.net != null && connected ? s.net.peer() : null; }

    static void connectTo(String ip) { LinkService s = inst; if (s != null && s.net != null) s.net.connectTo(ip); }

    /** Captura de pantalla aceptada: el servicio pasa a tipo "proyección" y se la entrega al motor. */
    static void startProjection(Context c, int code, Intent data) {
        projCode = code;
        projData = data;
        Intent i = new Intent(c, LinkService.class).putExtra("proj", true)
                .putExtra("role", c.getSharedPreferences("sy", MODE_PRIVATE).getString("role", ShowActivity.SOLO));
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
        } catch (Exception ignored) { }
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        Crash.install(this);
        inst = this;
        channels(this);
    }

    private boolean granted(String p) { return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        String r = i != null ? i.getStringExtra("role") : null;
        if (r == null) r = getSharedPreferences("sy", MODE_PRIVATE).getString("role", ShowActivity.PANEL);
        boolean proj = i != null && i.getBooleanExtra("proj", false) && projData != null;
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setContentTitle("Show You")
                .setContentText(ShowActivity.PANEL.equals(r) ? "Panel de control listo para el principal" : "Estudio encendido")
                .setContentIntent(PendingIntent.getActivity(this, 1, new Intent(this, ShowActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE))
                .setOngoing(true)
                .build();
        int types = 0x10; // dispositivo conectado
        if (Build.VERSION.SDK_INT >= 30) {
            if (granted(android.Manifest.permission.CAMERA)) types |= 0x40;
            if (granted(android.Manifest.permission.RECORD_AUDIO)) types |= 0x80;
        }
        if (proj || Engine.hasProjection()) types |= 0x20;
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(7, n, types);
            else startForeground(7, n);
        } catch (Exception e) {
            try { if (Build.VERSION.SDK_INT >= 29) startForeground(7, n, 0x10); else startForeground(7, n); } catch (Exception ignored) { }
        }
        if (proj) {
            try {
                MediaProjectionManager pm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                MediaProjection p = pm.getMediaProjection(projCode, projData);
                Engine e = Engine.peek();
                if (p != null && e != null) e.setProjection(p);
            } catch (Exception ignored) { }
            projData = null;
        }
        if (ShowActivity.SOLO.equals(r)) { // un solo teléfono: sin conexión
            if (net != null) net.stop();
            net = null;
            role = r;
        } else if (net == null || !r.equals(role)) {
            if (net != null) net.stop();
            role = r;
            net = new Net(this, this);
            if (ShowActivity.PANEL.equals(r)) net.startHost();
            else net.startClient(getSharedPreferences("sy", MODE_PRIVATE).getString("ip", null));
        }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        if (net != null) net.stop();
        net = null;
        connected = false;
        stopLend();
        if (inst == this) inst = null;
        super.onDestroy();
    }

    // ---------------------------------------------------------------- mensajes
    @Override public void onState(boolean on, String inf) {
        boolean was = connected;
        connected = on;
        info = inf;
        if (on && !was && ShowActivity.MAIN.equals(role) && Engine.peek() != null) Control.hello(this);
        if (!on && ShowActivity.PANEL.equals(role)) stopLend();
        Net.Listener l = client;
        if (l != null) l.onState(on, inf);
    }

    @Override public void onMessage(JSONObject m) {
        String t = m.optString("t");
        boolean main = ShowActivity.MAIN.equals(role);
        switch (t) {
            case "syShow": if (!main) showPanel(); return;
            case "syUpdate": Updater.fromRemote(this); return;
            case "syQuit": if (client == null) { stopLend(); stopSelf(); return; } break;
            case "syLend": if (!main) lend(m.optString("cam")); return;
            case "syLendOff": if (!main) stopLend(); return;
            case "syTune": if (!main && lending != null) lending.tune((float) m.optDouble("zoom", 1), m.optBoolean("torch")); return;
        }
        if (main && Engine.peek() != null && TO_ENGINE.contains(t)) {
            Control.fromPanel(this, m);
            return;
        }
        Net.Listener l = client;
        if (l != null) l.onMessage(m);
    }

    private static final java.util.Set<String> TO_ENGINE = new java.util.HashSet<>(java.util.Arrays.asList(
            "syOp", "syCmd", "syImg", "syHello", "syCams", "syPanel"));

    /** El panel ajusta el zoom / linterna de la cámara que él mismo presta. */
    static void lendTuneLocal(JSONObject m) {
        RemoteCam.Sender s = lending;
        if (s != null) s.tune((float) m.optDouble("zoom", 1), m.optBoolean("torch"));
    }

    // ---------------------------------------------------------------- cámara prestada (extendido)
    private void lend(String cam) {
        if (lending != null && lending.camId().equals(cam)) return;
        stopLend();
        if (checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            JSONObject m = new JSONObject();
            try { m.put("t", "syMsg"); m.put("msg", "El panel no tiene permiso de cámara: ábrelo y acéptalo"); } catch (Exception ignored) { }
            send(m);
            return;
        }
        lending = new RemoteCam.Sender(this, cam);
        Net.Listener l = client;
        if (l != null) l.onMessage(lendMsg(true));
    }

    static void stopLend() {
        RemoteCam.Sender s = lending;
        lending = null;
        if (s != null) {
            s.stop();
            Net.Listener l = client;
            if (l != null) l.onMessage(lendMsg(false));
        }
    }

    static String lendingState() { RemoteCam.Sender s = lending; return s == null ? null : s.state; }

    private static JSONObject lendMsg(boolean on) {
        JSONObject m = new JSONObject();
        try { m.put("t", "syLending"); m.put("on", on); } catch (Exception ignored) { }
        return m;
    }

    // ---------------------------------------------------------------- traer el panel al frente
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());

    private void showPanel() {
        if (ShowActivity.visible) return;
        final Intent i = new Intent(this, ShowActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startOrNotify(this, i, 21, "Show You", "Toca para mostrar el panel de control");
    }

    static void channels(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        NotificationChannel a = new NotificationChannel(CHANNEL, "Estudio y conexión", NotificationManager.IMPORTANCE_LOW);
        a.setShowBadge(false);
        nm.createNotificationChannel(a);
        nm.createNotificationChannel(new NotificationChannel(CH_ALERT, "Avisos de Show You", NotificationManager.IMPORTANCE_HIGH));
    }

    private static android.view.View blipView;
    private static final android.os.Handler uiS = new android.os.Handler(android.os.Looper.getMainLooper());

    /** Android 15: para abrir una pantalla desde atrás hace falta una ventana visible un instante (1 px). */
    private static void blip(Context c) {
        try {
            android.view.WindowManager wm = (android.view.WindowManager) c.getApplicationContext().getSystemService(Context.WINDOW_SERVICE);
            if (blipView == null) {
                blipView = new android.view.View(c.getApplicationContext());
                blipView.setBackgroundColor(0x01000000);
                android.view.WindowManager.LayoutParams lp = new android.view.WindowManager.LayoutParams(1, 1,
                        android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                        android.graphics.PixelFormat.TRANSLUCENT);
                lp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
                wm.addView(blipView, lp);
            }
            uiS.removeCallbacksAndMessages(wm);
            uiS.postAtTime(() -> {
                try { if (blipView != null) wm.removeView(blipView); } catch (Exception ignored) { }
                blipView = null;
            }, wm, android.os.SystemClock.uptimeMillis() + 3000);
        } catch (Exception ignored) { blipView = null; }
    }

    static void startOrNotify(Context c, Intent i, int code, String title, String text) {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (!ShowActivity.visible && Settings.canDrawOverlays(c)) {
            uiS.post(() -> {
                blip(c);
                uiS.postDelayed(() -> { try { c.startActivity(i); } catch (Exception ignored) { } }, 150);
            });
            return;
        }
        if (ShowActivity.visible) {
            try { c.startActivity(i); return; } catch (Exception ignored) { }
        }
        channels(c);
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        Notification n = new Notification.Builder(c, CH_ALERT)
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(PendingIntent.getActivity(c, code, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .build();
        nm.notify(code, n);
    }

    /** Al encender el teléfono: el panel queda escuchando. */
    public static final class Boot extends android.content.BroadcastReceiver {
        @Override public void onReceive(Context c, Intent i) {
            String role = c.getSharedPreferences("sy", MODE_PRIVATE).getString("role", null);
            if (ShowActivity.PANEL.equals(role)) start(c, role);
        }
    }
}
