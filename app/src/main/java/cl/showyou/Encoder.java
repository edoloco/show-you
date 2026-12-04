package cl.showyou;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Codificadores compartidos por todas las salidas (transmisión y grabación): H.264 que recibe la imagen del
 * compositor por una superficie, y AAC que recibe la mezcla de audio. Cada salida ("Sink") recibe los mismos
 * paquetes. Los tiempos son de System.nanoTime() / 1000 (el mismo reloj para imagen y sonido).
 */
final class Encoder {
    interface Sink {
        void videoFormat(MediaFormat f);
        void audioFormat(MediaFormat f);
        /** El paquete solo vale durante la llamada: copiarlo si hace falta guardarlo. */
        void video(ByteBuffer b, MediaCodec.BufferInfo i);
        void audio(ByteBuffer b, MediaCodec.BufferInfo i);
    }

    static final int RATE = 44100, CHANNELS = 2;

    final int w, h, fps, kbps, akbps;
    private final MediaCodec venc, aenc;
    private final Surface input;
    private final CopyOnWriteArrayList<Sink> sinks = new CopyOnWriteArrayList<>();
    private volatile MediaFormat vfmt, afmt;
    private volatile boolean running = true;
    private final Thread vt, at;
    final long started = System.nanoTime();

    Encoder(int w, int h, int fps, int kbps, int akbps) throws IOException {
        this.w = w; this.h = h; this.fps = fps; this.kbps = kbps; this.akbps = akbps;
        MediaFormat v = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
        v.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        v.setInteger(MediaFormat.KEY_BIT_RATE, kbps * 1000);
        v.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        v.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2); // las plataformas piden un cuadro clave cada 2 s
        v.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
        MediaCodec ve = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        try {
            ve.configure(v, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        } catch (Exception e) { // algunos no aceptan CBR
            ve.release();
            ve = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            v.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
            ve.configure(v, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        }
        venc = ve;
        input = venc.createInputSurface();
        venc.start();

        MediaFormat a = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, CHANNELS);
        a.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        a.setInteger(MediaFormat.KEY_BIT_RATE, akbps * 1000);
        a.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
        aenc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        aenc.configure(a, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        aenc.start();

        vt = new Thread(() -> drain(true), "sy-h264");
        at = new Thread(() -> drain(false), "sy-aac");
        vt.start();
        at.start();
    }

    Surface surface() { return input; }

    void addSink(Sink s) {
        sinks.add(s);
        MediaFormat v = vfmt, a = afmt;
        if (v != null) s.videoFormat(v);
        if (a != null) s.audioFormat(a);
        requestKey();
    }

    void removeSink(Sink s) { sinks.remove(s); }

    int sinkCount() { return sinks.size(); }

    void requestKey() {
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            venc.setParameters(b);
        } catch (Exception ignored) { }
    }

    /** Cambia la tasa de bits en vivo (si la conexión anda mal). */
    void bitrate(int kbps) {
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, kbps * 1000);
            venc.setParameters(b);
        } catch (Exception ignored) { }
    }

    /** PCM 16 bits estéreo intercalado. */
    void audioIn(byte[] pcm, int len, long ptsUs) {
        if (!running) return;
        try {
            int i = aenc.dequeueInputBuffer(5000);
            if (i < 0) return;
            ByteBuffer b = aenc.getInputBuffer(i);
            if (b == null) return;
            b.clear();
            int n = Math.min(len, b.remaining());
            b.put(pcm, 0, n);
            aenc.queueInputBuffer(i, 0, n, ptsUs, 0);
        } catch (Exception ignored) { }
    }

    private void drain(boolean video) {
        MediaCodec c = video ? venc : aenc;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            int i;
            try { i = c.dequeueOutputBuffer(info, 10000); } catch (Exception e) { break; }
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat f = c.getOutputFormat();
                if (video) vfmt = f; else afmt = f;
                for (Sink s : sinks) { if (video) s.videoFormat(f); else s.audioFormat(f); }
                continue;
            }
            if (i < 0) continue;
            try {
                ByteBuffer b = c.getOutputBuffer(i);
                if (b != null && info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    for (Sink s : sinks) {
                        ByteBuffer d = b.duplicate();
                        d.position(info.offset);
                        d.limit(info.offset + info.size);
                        if (video) s.video(d, info); else s.audio(d, info);
                    }
                }
                c.releaseOutputBuffer(i, false);
            } catch (Exception e) {
                if (!running) break;
            }
        }
    }

    void release() {
        running = false;
        try { vt.join(500); } catch (InterruptedException ignored) { }
        try { at.join(500); } catch (InterruptedException ignored) { }
        try { venc.stop(); } catch (Exception ignored) { }
        try { venc.release(); } catch (Exception ignored) { }
        try { aenc.stop(); } catch (Exception ignored) { }
        try { aenc.release(); } catch (Exception ignored) { }
        try { input.release(); } catch (Exception ignored) { }
    }
}
