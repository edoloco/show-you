package cl.showyou;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.os.Build;

/**
 * Mezclador de audio: micrófono (mono) + audio del teléfono (estéreo, con la captura de pantalla, Android 10+).
 * Cada canal tiene volumen (0–200 %) y silencio. Siempre corre mientras el motor está encendido, para que los
 * vúmetros se muevan; la mezcla va al codificador AAC solo cuando hay una salida activa.
 */
final class AudioIn {
    private static final int RATE = Encoder.RATE, FRAMES = 1024;

    private volatile boolean running;
    private Thread th;
    private volatile AudioRecord app;
    volatile float micVol = 1, appVol = 1;
    volatile boolean micMute, appMute;
    /** Picos (0–1) para los vúmetros, ya con el volumen aplicado. */
    volatile float micPeak, appPeak, mixPeak;
    volatile String micErr;

    interface Target { Encoder encoder(); }

    private final Target target;

    AudioIn(Target t) { target = t; }

    void start() {
        if (running) return;
        running = true;
        th = new Thread(this::loop, "sy-audio");
        th.setPriority(Thread.MAX_PRIORITY);
        th.start();
    }

    void stop() {
        running = false;
        if (th != null) try { th.join(800); } catch (InterruptedException ignored) { }
        th = null;
        stopApp();
    }

    boolean hasApp() { return app != null; }

    /** Audio del teléfono (lo que suena en juegos, videos, etc.). Necesita la captura de pantalla aceptada. */
    @SuppressWarnings("MissingPermission")
    void startApp(MediaProjection p) {
        if (Build.VERSION.SDK_INT < 29 || p == null || app != null) return;
        try {
            AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(p)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build();
            AudioFormat f = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build();
            AudioRecord r = new AudioRecord.Builder().setAudioFormat(f)
                    .setBufferSizeInBytes(Math.max(FRAMES * 4 * 8, AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT) * 2))
                    .setAudioPlaybackCaptureConfig(cfg).build();
            r.startRecording();
            app = r;
        } catch (Exception ignored) { }
    }

    void stopApp() {
        AudioRecord r = app;
        app = null;
        if (r != null) try { r.stop(); r.release(); } catch (Exception ignored) { }
    }

    @SuppressWarnings("MissingPermission")
    private void loop() {
        AudioRecord mic = null;
        try {
            int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            mic = new AudioRecord(MediaRecorder.AudioSource.CAMCORDER, RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(min * 2, FRAMES * 2 * 8));
            if (mic.getState() != AudioRecord.STATE_INITIALIZED) {
                mic.release();
                mic = new AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, Math.max(min * 2, FRAMES * 2 * 8));
            }
            mic.startRecording();
            micErr = null;
        } catch (Exception e) {
            micErr = "Micrófono no disponible";
            if (mic != null) try { mic.release(); } catch (Exception ignored) { }
            mic = null;
        }
        short[] m = new short[FRAMES], a = new short[FRAMES * 2];
        byte[] out = new byte[FRAMES * 4];
        Encoder last = null;
        long anchorUs = 0, frames = 0;
        while (running) {
            int got;
            if (mic != null) {
                got = mic.read(m, 0, FRAMES);
                if (got <= 0) { try { Thread.sleep(10); } catch (InterruptedException e) { break; } continue; }
            } else {
                // sin micrófono: el reloj lo lleva el tiempo (silencio) para que el audio del teléfono igual salga
                try { Thread.sleep(FRAMES * 1000L / RATE); } catch (InterruptedException e) { break; }
                java.util.Arrays.fill(m, (short) 0);
                got = FRAMES;
            }
            AudioRecord ar = app;
            int ag = 0;
            if (ar != null) {
                try { ag = ar.read(a, 0, got * 2, AudioRecord.READ_NON_BLOCKING); } catch (Exception ignored) { }
                if (ag < 0) ag = 0;
            }
            float gm = micMute ? 0 : micVol, ga = appMute ? 0 : appVol;
            float pm = 0, pa = 0, px = 0;
            for (int i = 0; i < got; i++) {
                float s = m[i] * gm;
                float l = 0, r = 0;
                if (i * 2 + 1 < ag) { l = a[i * 2] * ga; r = a[i * 2 + 1] * ga; }
                float as = Math.max(Math.abs(l), Math.abs(r));
                pm = Math.max(pm, Math.abs(s));
                pa = Math.max(pa, as);
                int L = clip(s + l), R = clip(s + r);
                px = Math.max(px, Math.max(Math.abs(L), Math.abs(R)));
                out[i * 4] = (byte) L; out[i * 4 + 1] = (byte) (L >> 8);
                out[i * 4 + 2] = (byte) R; out[i * 4 + 3] = (byte) (R >> 8);
            }
            micPeak = Math.max(pm / 32768f, micPeak * 0.85f);
            appPeak = Math.max(pa / 32768f, appPeak * 0.85f);
            mixPeak = Math.max(px / 32768f, mixPeak * 0.85f);
            Encoder e = target.encoder();
            if (e != null) {
                if (e != last) { last = e; frames = 0; anchorUs = System.nanoTime() / 1000 - got * 1_000_000L / RATE; }
                e.audioIn(out, got * 4, anchorUs + frames * 1_000_000L / RATE);
                frames += got;
            } else last = null;
        }
        if (mic != null) try { mic.stop(); mic.release(); } catch (Exception ignored) { }
    }

    private static int clip(float v) { return v > 32767 ? 32767 : v < -32768 ? -32768 : (int) v; }
}
