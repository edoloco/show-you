package cl.showyou;

import android.content.ContentValues;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;

import java.io.File;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Grabación local en MP4 (Películas › Show You), con la misma imagen y sonido que se transmite.
 * Empieza en el primer cuadro clave para que el video se abra bien en cualquier reproductor.
 */
final class Mp4 implements Encoder.Sink {
    private final Context ctx;
    private MediaMuxer mux;
    private ParcelFileDescriptor pfd;
    private Uri uri;
    private File file;
    private MediaFormat vf, af;
    private int vt = -1, at = -1;
    private boolean started, stopped;
    private long t0 = -1;
    final long since = System.currentTimeMillis();
    String name, error;

    Mp4(Context c) throws Exception {
        ctx = c.getApplicationContext();
        name = "ShowYou-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date()) + ".mp4";
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Video.Media.DISPLAY_NAME, name);
            v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            v.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Show You");
            v.put(MediaStore.Video.Media.IS_PENDING, 1);
            uri = ctx.getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new Exception("No se pudo crear el archivo");
            pfd = ctx.getContentResolver().openFileDescriptor(uri, "rw");
            if (pfd == null) throw new Exception("No se pudo abrir el archivo");
            mux = new MediaMuxer(pfd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Show You");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            file = new File(dir, name);
            mux = new MediaMuxer(file.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        }
    }

    private void maybeStart() {
        if (started || stopped || vf == null || af == null) return;
        vt = mux.addTrack(vf);
        at = mux.addTrack(af);
        mux.start();
        started = true;
    }

    @Override public synchronized void videoFormat(MediaFormat f) { if (vf == null) { vf = f; maybeStart(); } }

    @Override public synchronized void audioFormat(MediaFormat f) { if (af == null) { af = f; maybeStart(); } }

    @Override public synchronized void video(ByteBuffer b, MediaCodec.BufferInfo i) {
        if (!started || stopped) return;
        boolean key = (i.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        if (t0 < 0) { if (!key) return; t0 = i.presentationTimeUs; }
        write(vt, b, i);
    }

    @Override public synchronized void audio(ByteBuffer b, MediaCodec.BufferInfo i) {
        if (!started || stopped || t0 < 0 || i.presentationTimeUs < t0) return;
        write(at, b, i);
    }

    private final MediaCodec.BufferInfo w = new MediaCodec.BufferInfo();

    private void write(int track, ByteBuffer b, MediaCodec.BufferInfo i) {
        try {
            w.set(b.position(), b.remaining(), i.presentationTimeUs - t0, i.flags);
            mux.writeSampleData(track, b, w);
        } catch (Exception e) { error = "Error al escribir el video"; }
    }

    /** Cierra el archivo y lo deja a la vista en la galería. Devuelve dónde quedó. */
    synchronized String stop() {
        if (stopped) return name;
        stopped = true;
        boolean ok = started && t0 >= 0;
        try { if (started) mux.stop(); } catch (Exception e) { ok = false; }
        try { mux.release(); } catch (Exception ignored) { }
        try { if (pfd != null) pfd.close(); } catch (Exception ignored) { }
        if (uri != null) {
            if (ok) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Video.Media.IS_PENDING, 0);
                ctx.getContentResolver().update(uri, v, null, null);
            } else ctx.getContentResolver().delete(uri, null, null);
        } else if (file != null) {
            if (ok) MediaScannerConnection.scanFile(ctx, new String[]{file.getPath()}, new String[]{"video/mp4"}, null);
            else //noinspection ResultOfMethodCallIgnored
                file.delete();
        }
        return ok ? "Películas › Show You › " + name : null;
    }

    Uri uri() { return uri != null ? uri : file != null ? Uri.fromFile(file) : null; }
}
