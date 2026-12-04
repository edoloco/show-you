package cl.showyou;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Handler;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Cámaras del teléfono (Camera2): lista con nombre en español y apertura de una cámara hacia una superficie
 * (la textura del compositor o el codificador que la presta al otro teléfono).
 * Varias a la vez solo si el teléfono lo permite: si no, la que no se pudo abrir queda "ocupada".
 */
final class Cams {
    private Cams() { }

    static final class Info {
        String id, name;
        int facing, sensor;
        float maxZoom = 1;
        boolean flash;
        Rect active;
    }

    static List<Info> list(Context c) {
        ArrayList<Info> out = new ArrayList<>();
        CameraManager cm = (CameraManager) c.getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) return out;
        int back = 0, front = 0, ext = 0;
        try {
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics ch = cm.getCameraCharacteristics(id);
                Info i = new Info();
                i.id = id;
                Integer f = ch.get(CameraCharacteristics.LENS_FACING);
                i.facing = f == null ? CameraCharacteristics.LENS_FACING_EXTERNAL : f;
                Integer s = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
                i.sensor = s == null ? 90 : s;
                Float z = ch.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
                i.maxZoom = z == null ? 1 : z;
                Boolean fl = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                i.flash = fl != null && fl;
                i.active = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
                if (i.facing == CameraCharacteristics.LENS_FACING_BACK) i.name = ++back == 1 ? "Cámara trasera" : "Trasera " + back;
                else if (i.facing == CameraCharacteristics.LENS_FACING_FRONT) i.name = ++front == 1 ? "Cámara frontal" : "Frontal " + front;
                else i.name = "Cámara externa" + (++ext > 1 ? " " + ext : "");
                out.add(i);
            }
        } catch (Exception ignored) { }
        return out;
    }

    static Info find(Context c, String id) {
        for (Info i : list(c)) if (i.id.equals(id)) return i;
        return null;
    }

    static JSONArray toJson(List<Info> l) {
        JSONArray a = new JSONArray();
        try { for (Info i : l) a.put(new JSONObject().put("id", i.id).put("name", i.name).put("front", i.facing == CameraCharacteristics.LENS_FACING_FRONT)); }
        catch (Exception ignored) { }
        return a;
    }

    /** Tamaño de salida más parecido a w × h (horizontal) que entrega la cámara para esa clase de superficie. */
    static Size pick(Context c, String id, Class<?> klass, int w, int h) {
        try {
            CameraManager cm = (CameraManager) c.getSystemService(Context.CAMERA_SERVICE);
            StreamConfigurationMap m = cm.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] sizes = m == null ? null : m.getOutputSizes(klass);
            if (sizes == null || sizes.length == 0) return new Size(w, h);
            int tw = Math.max(w, h), th = Math.min(w, h);
            Size best = null;
            double bestScore = Double.MAX_VALUE;
            for (Size s : sizes) {
                int sw = Math.max(s.getWidth(), s.getHeight()), sh = Math.min(s.getWidth(), s.getHeight());
                if (sw > 1920) continue;
                double aspect = Math.abs((double) sw / sh - (double) tw / th);
                double score = aspect * 4000 + Math.abs(sw - tw) + (sw < tw ? 600 : 0);
                if (score < bestScore) { bestScore = score; best = s; }
            }
            return best != null ? best : sizes[0];
        } catch (Exception e) { return new Size(w, h); }
    }

    interface Callback {
        void opened();
        void failed(String why);
    }

    /** Una cámara abierta y mandando imágenes a una superficie. */
    static final class Open {
        private final Context ctx;
        final String id;
        private final Surface surface;
        private final Handler h;
        private final Callback cb;
        private final int fps;
        private CameraDevice dev;
        private CameraCaptureSession session;
        private volatile boolean closed;
        private float zoom = 1;
        private boolean torch;
        private Info info;

        Open(Context c, String id, Surface s, int fps, Handler h, Callback cb) {
            this.ctx = c.getApplicationContext();
            this.id = id;
            this.surface = s;
            this.h = h;
            this.cb = cb;
            this.fps = fps;
            info = find(ctx, id);
            open();
        }

        private void open() {
            CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            try {
                //noinspection MissingPermission
                cm.openCamera(id, new CameraDevice.StateCallback() {
                    @Override public void onOpened(CameraDevice d) {
                        if (closed) { d.close(); return; }
                        dev = d;
                        startSession();
                    }

                    @Override public void onDisconnected(CameraDevice d) {
                        d.close();
                        if (dev == d) dev = null;
                        if (!closed) cb.failed("Otra app tomó la cámara");
                    }

                    @Override public void onError(CameraDevice d, int error) {
                        d.close();
                        if (dev == d) dev = null;
                        if (closed) return;
                        cb.failed(error == ERROR_MAX_CAMERAS_IN_USE ? "Este teléfono no abre tantas cámaras a la vez"
                                : error == ERROR_CAMERA_IN_USE ? "Cámara ocupada por otra app"
                                : error == ERROR_CAMERA_DISABLED ? "Cámara desactivada" : "Error de cámara (" + error + ")");
                    }
                }, h);
            } catch (SecurityException e) {
                cb.failed("Falta el permiso de cámara");
            } catch (Exception e) {
                cb.failed("No se pudo abrir la cámara");
            }
        }

        @SuppressWarnings("deprecation")
        private void startSession() {
            try {
                dev.createCaptureSession(Collections.singletonList(surface), new CameraCaptureSession.StateCallback() {
                    @Override public void onConfigured(CameraCaptureSession s) {
                        if (closed) { s.close(); return; }
                        session = s;
                        repeat();
                        cb.opened();
                    }

                    @Override public void onConfigureFailed(CameraCaptureSession s) {
                        if (!closed) cb.failed("La cámara no acepta este formato");
                    }
                }, h);
            } catch (Exception e) {
                cb.failed("No se pudo iniciar la cámara");
            }
        }

        private void repeat() {
            if (session == null || dev == null || closed) return;
            try {
                CaptureRequest.Builder b = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                b.addTarget(surface);
                b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                Range<Integer> r = fpsRange();
                if (r != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, r);
                if (torch && info != null && info.flash) b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH);
                if (zoom > 1.01f && info != null && info.active != null) {
                    float z = Math.min(zoom, info.maxZoom);
                    Rect a = info.active;
                    int cw = Math.round(a.width() / z), ch = Math.round(a.height() / z);
                    int cx = a.centerX(), cy = a.centerY();
                    b.set(CaptureRequest.SCALER_CROP_REGION, new Rect(cx - cw / 2, cy - ch / 2, cx + cw / 2, cy + ch / 2));
                }
                session.setRepeatingRequest(b.build(), null, h);
            } catch (CameraAccessException | IllegalStateException | IllegalArgumentException ignored) { }
        }

        private Range<Integer> fpsRange() {
            try {
                CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
                Range<Integer>[] rs = cm.getCameraCharacteristics(id).get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
                if (rs == null) return null;
                Range<Integer> best = null;
                for (Range<Integer> r : rs) {
                    if (r.getUpper() != fps) continue;
                    if (best == null || r.getLower() > best.getLower()) best = r; // fijo (30-30) si existe
                }
                if (best == null) for (Range<Integer> r : rs) if (r.contains(fps) && (best == null || r.getUpper() < best.getUpper())) best = r;
                return best;
            } catch (Exception e) { return null; }
        }

        /** Acercar y linterna (se aplican sin cerrar la cámara). */
        void tune(float z, boolean t) {
            if (Math.abs(z - zoom) < 0.01f && t == torch) return;
            zoom = z;
            torch = t;
            h.post(this::repeat);
        }

        void close() {
            closed = true;
            h.post(() -> {
                try { if (session != null) session.close(); } catch (Exception ignored) { }
                try { if (dev != null) dev.close(); } catch (Exception ignored) { }
                session = null;
                dev = null;
            });
        }
    }
}
