package cl.showyou;

import android.graphics.Bitmap;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.opengl.Matrix;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * OpenGL ES 2 para el compositor: un contexto EGL (que sirve también para la superficie del codificador),
 * tres programas (textura de cámara OES, textura normal, color sólido) y lienzos fuera de pantalla (FBO).
 *
 * Convención: todo se dibuja con una proyección donde y = 0 es ARRIBA (como en Android). Un cuadrado unitario
 * se escala al rectángulo de destino; sus coordenadas de textura (u, v) también van de 0 a 1 con v = 0 arriba.
 * Cada fuente trae su matriz de textura que lleva ese (u, v) a la coordenada real de su textura.
 */
final class Gl {
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
    EGLContext ctx = EGL14.EGL_NO_CONTEXT;
    EGLConfig cfg;
    private EGLSurface pbuf = EGL14.EGL_NO_SURFACE;

    private int progOes, prog2d, progColor;
    private FloatBuffer quad;

    static final float[] IDENT = new float[16];
    /** (u, v) → (u, 1 − v): para texturas de GL (FBO y SurfaceTexture), cuyo origen está abajo. */
    static final float[] FLIP = new float[16];

    static {
        Matrix.setIdentityM(IDENT, 0);
        Matrix.setIdentityM(FLIP, 0);
        Matrix.translateM(FLIP, 0, 0, 1, 0);
        Matrix.scaleM(FLIP, 0, 1, -1, 1);
    }

    // ================================================================ EGL
    void init() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] v = new int[2];
        if (!EGL14.eglInitialize(dpy, v, 0, v, 1)) throw new RuntimeException("EGL no inicia");
        int[] attr = {
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE};
        EGLConfig[] cs = new EGLConfig[1];
        int[] n = new int[1];
        if (!EGL14.eglChooseConfig(dpy, attr, 0, cs, 0, 1, n, 0) || n[0] == 0) {
            attr[attr.length - 3] = EGL14.EGL_NONE; // sin "grabable" (casi ningún teléfono llega aquí)
            EGL14.eglChooseConfig(dpy, attr, 0, cs, 0, 1, n, 0);
        }
        cfg = cs[0];
        ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        pbuf = EGL14.eglCreatePbufferSurface(dpy, cfg, new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
        current(pbuf);
        progOes = program(VS, FS_OES);
        prog2d = program(VS, FS_2D);
        progColor = program(VS, FS_COLOR);
        quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(new float[]{0, 0, 1, 0, 0, 1, 1, 1}).position(0);
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glDisable(GLES20.GL_CULL_FACE);
    }

    void release() {
        if (dpy == EGL14.EGL_NO_DISPLAY) return;
        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        if (pbuf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, pbuf);
        EGL14.eglDestroyContext(dpy, ctx);
        EGL14.eglTerminate(dpy);
        dpy = EGL14.EGL_NO_DISPLAY;
    }

    EGLSurface window(Surface s) {
        return EGL14.eglCreateWindowSurface(dpy, cfg, s, new int[]{EGL14.EGL_NONE}, 0);
    }

    void destroy(EGLSurface s) {
        if (s == null || s == EGL14.EGL_NO_SURFACE) return;
        current(pbuf);
        EGL14.eglDestroySurface(dpy, s);
    }

    boolean current(EGLSurface s) { return EGL14.eglMakeCurrent(dpy, s, s, ctx); }

    void offscreen() { current(pbuf); }

    boolean swap(EGLSurface s) { return EGL14.eglSwapBuffers(dpy, s); }

    void stamp(EGLSurface s, long ns) { EGLExt.eglPresentationTimeANDROID(dpy, s, ns); }

    int[] size(EGLSurface s) {
        int[] w = new int[1], h = new int[1];
        EGL14.eglQuerySurface(dpy, s, EGL14.EGL_WIDTH, w, 0);
        EGL14.eglQuerySurface(dpy, s, EGL14.EGL_HEIGHT, h, 0);
        return new int[]{w[0], h[0]};
    }

    // ================================================================ texturas
    static int oesTexture() {
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, t[0]);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        return t[0];
    }

    static int bitmapTexture(Bitmap b) {
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0]);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0);
        return t[0];
    }

    static void deleteTexture(int t) { if (t != 0) GLES20.glDeleteTextures(1, new int[]{t}, 0); }

    /** Lienzo fuera de pantalla. */
    static final class Fbo {
        int fb, tex, w, h;

        Fbo(int w, int h) {
            this.w = w; this.h = h;
            int[] a = new int[1];
            GLES20.glGenTextures(1, a, 0);
            tex = a[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glGenFramebuffers(1, a, 0);
            fb = a[0];
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fb);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex, 0);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        }

        void bind() {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fb);
            GLES20.glViewport(0, 0, w, h);
        }

        void release() {
            GLES20.glDeleteFramebuffers(1, new int[]{fb}, 0);
            GLES20.glDeleteTextures(1, new int[]{tex}, 0);
        }
    }

    static void screen(int w, int h) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, w, h);
    }

    static void clear(float r, float g, float b) {
        GLES20.glClearColor(r, g, b, 1);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
    }

    // ================================================================ dibujar
    private final float[] mvp = new float[16], proj = new float[16], model = new float[16];

    /** Proyección del lienzo de destino (w × h px, y hacia abajo). */
    void target(int w, int h) { Matrix.orthoM(proj, 0, 0, w, h, 0, -1, 1); }

    private void place(float x, float y, float w, float h) {
        Matrix.setIdentityM(model, 0);
        Matrix.translateM(model, 0, x, y, 0);
        Matrix.scaleM(model, 0, w, h, 1);
        Matrix.multiplyMM(mvp, 0, proj, 0, model, 0);
    }

    /** Dibuja una textura en el rectángulo (px del destino). texM lleva (u, v) del rectángulo a la textura. */
    void tex(int tex, boolean oes, float[] texM, float x, float y, float w, float h, float alpha) {
        place(x, y, w, h);
        int p = oes ? progOes : prog2d;
        GLES20.glUseProgram(p);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(oes ? GLES11Ext.GL_TEXTURE_EXTERNAL_OES : GLES20.GL_TEXTURE_2D, tex);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(p, "uTex"), 0);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(p, "uTexM"), 1, false, texM, 0);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(p, "uAlpha"), alpha);
        geometry(p);
    }

    void fill(float x, float y, float w, float h, int argb) {
        place(x, y, w, h);
        GLES20.glUseProgram(progColor);
        GLES20.glUniform4f(GLES20.glGetUniformLocation(progColor, "uColor"),
                ((argb >> 16) & 255) / 255f, ((argb >> 8) & 255) / 255f, (argb & 255) / 255f, ((argb >>> 24) & 255) / 255f);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(progColor, "uTexM"), 1, false, IDENT, 0);
        geometry(progColor);
    }

    /** Marco (para la fuente elegida en la monitora): cuatro rectángulos finos. */
    void frame(float x, float y, float w, float h, float t, int argb) {
        fill(x, y, w, t, argb);
        fill(x, y + h - t, w, t, argb);
        fill(x, y, t, h, argb);
        fill(x + w - t, y, t, h, argb);
    }

    private void geometry(int p) {
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        int aPos = GLES20.glGetAttribLocation(p, "aPos");
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(p, "uMvp"), 1, false, mvp, 0);
        quad.position(0);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 8, quad);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPos);
    }

    // ================================================================ sombreadores
    private static final String VS =
            "uniform mat4 uMvp; uniform mat4 uTexM; attribute vec2 aPos; varying vec2 vUv;\n" +
            "void main() { gl_Position = uMvp * vec4(aPos, 0.0, 1.0); vUv = (uTexM * vec4(aPos, 0.0, 1.0)).xy; }";
    // salida con alfa premultiplicado (mezcla ONE, ONE_MINUS_SRC_ALPHA)
    private static final String FS_OES =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float; varying vec2 vUv; uniform samplerExternalOES uTex; uniform float uAlpha;\n" +
            "void main() { vec4 c = texture2D(uTex, vUv); gl_FragColor = vec4(c.rgb, 1.0) * uAlpha; }";
    private static final String FS_2D =
            "precision mediump float; varying vec2 vUv; uniform sampler2D uTex; uniform float uAlpha;\n" +
            "void main() { gl_FragColor = texture2D(uTex, vUv) * uAlpha; }";
    private static final String FS_COLOR =
            "precision mediump float; varying vec2 vUv; uniform vec4 uColor;\n" +
            "void main() { gl_FragColor = vec4(uColor.rgb * uColor.a, uColor.a); }";

    private static int program(String vs, String fs) {
        int v = shader(GLES20.GL_VERTEX_SHADER, vs), f = shader(GLES20.GL_FRAGMENT_SHADER, fs);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v);
        GLES20.glAttachShader(p, f);
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException("GL: " + GLES20.glGetProgramInfoLog(p));
        return p;
    }

    private static int shader(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException("GL: " + GLES20.glGetShaderInfoLog(s));
        return s;
    }
}
