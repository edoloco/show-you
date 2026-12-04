package cl.showyou;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

/** Estética común con las otras apps dobles: cristal blanco con verde, panel naranja, monitora oscura. */
final class Ui {
    private Ui() { }

    static final int ORANGE = 0xFFF57C1F, GREEN = 0xFF2FA866, WORK = 0xFF8C8C8C, INK = 0xFF263238,
            BLUE = 0xFF2F7BE0, RED = 0xFFE53935, DARK = 0xFF15191D, DARK2 = 0xFF22282E;

    static int dp(Context c, float v) { return Math.round(v * c.getResources().getDisplayMetrics().density); }

    static GradientDrawable glass(Context c) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xEEFFFFFF);
        g.setCornerRadius(dp(c, 14));
        g.setStroke(dp(c, 1.5f), 0x992FA866);
        return g;
    }

    static GradientDrawable orange(Context c) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xF5FF9440, 0xF5F06A10});
        g.setCornerRadius(dp(c, 14));
        g.setStroke(dp(c, 1.5f), 0x88FFFFFF);
        return g;
    }

    static GradientDrawable round(Context c, int color, float r) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(c, r));
        return g;
    }

    static void panel(View v, GradientDrawable bg) {
        v.setBackground(bg);
        v.setElevation(dp(v.getContext(), 4));
        v.setClipToOutline(true);
    }

    /** Botón con un símbolo; el nombre aparece al mantenerlo presionado. */
    static TextView sym(Context c, String symbol, final String name, final Runnable r) {
        final TextView t = new TextView(c);
        t.setText(symbol);
        t.setTextSize(18);
        t.setTextColor(INK);
        t.setGravity(Gravity.CENTER);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setBackground(round(c, 0x14000000, 10));
        t.setOnClickListener(v -> { if (r != null) r.run(); });
        t.setOnLongClickListener(v -> { toast(c, name); return true; });
        t.setContentDescription(name);
        return t;
    }

    /** Botón grande con texto (Transmitir, Grabar…). */
    static TextView big(Context c, String s, int color, Runnable r) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(15);
        t.setTextColor(0xFFFFFFFF);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c, 10), dp(c, 6), dp(c, 10), dp(c, 6));
        t.setBackground(round(c, color, 12));
        t.setOnClickListener(v -> { if (r != null) r.run(); });
        return t;
    }

    static TextView label(Context c, String s, float size, int color) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        return t;
    }

    static TextView title(Context c, String s) {
        TextView t = label(c, s, 13, 0xFF556066);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(dp(c, 4), 0, 0, dp(c, 2));
        return t;
    }

    static void toast(Context c, String s) { Toast.makeText(c, s, Toast.LENGTH_SHORT).show(); }

    static String clock(long sec) {
        long h = sec / 3600, m = sec / 60 % 60, s = sec % 60;
        return h > 0 ? String.format(java.util.Locale.ROOT, "%d:%02d:%02d", h, m, s)
                : String.format(java.util.Locale.ROOT, "%02d:%02d", m, s);
    }

    /** Vúmetro horizontal (verde, amarillo, rojo) en escala de decibeles. */
    static final class Meter extends View {
        private float level;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        Meter(Context c) { super(c); }

        void set(float peak) {
            float db = peak <= 0.0001f ? -60 : (float) (20 * Math.log10(peak));
            float l = Math.max(0, Math.min(1, (db + 60) / 60));
            if (Math.abs(l - level) > 0.004f) { level = l; invalidate(); }
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), r = h / 2;
            p.setColor(0x22000000);
            c.drawRoundRect(new RectF(0, 0, w, h), r, r, p);
            float x = w * level;
            float g = w * 0.75f, y = w * 0.9f;
            p.setColor(0xFF2FA866);
            c.drawRoundRect(new RectF(0, 0, Math.min(x, g), h), r, r, p);
            if (x > g) { p.setColor(0xFFF2C12E); c.drawRect(g, 0, Math.min(x, y), h, p); }
            if (x > y) { p.setColor(0xFFE53935); c.drawRect(y, 0, x, h, p); }
        }
    }

    /** Botón cerrar rojo brillante (como en las otras apps). */
    static final class AeroClose extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();

        AeroClose(Context c, Runnable onTap) {
            super(c);
            setContentDescription("Cerrar Show You");
            setOnClickListener(v -> onTap.run());
            setOnLongClickListener(v -> { toast(c, "Cerrar Show You"); return true; });
        }

        @Override protected void onDraw(Canvas c) {
            float d = getResources().getDisplayMetrics().density;
            float s = Math.min(getWidth(), getHeight()) - 6 * d;
            float x0 = (getWidth() - s) / 2f, y0 = (getHeight() - s) / 2f, rad = s * 0.24f;
            r.set(x0, y0, x0 + s, y0 + s);
            p.setStyle(Paint.Style.FILL);
            p.setShader(new android.graphics.LinearGradient(0, r.top, 0, r.bottom, new int[]{0xFFFF7A6E, 0xFFE31B12, 0xFFB80A05},
                    new float[]{0, 0.55f, 1}, android.graphics.Shader.TileMode.CLAMP));
            c.drawRoundRect(r, rad, rad, p);
            p.setShader(null);
            float m = s * 0.3f;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeWidth(s * 0.11f);
            p.setColor(0xFFFFFFFF);
            c.drawLine(r.left + m, r.top + m, r.right - m, r.bottom - m, p);
            c.drawLine(r.right - m, r.top + m, r.left + m, r.bottom - m, p);
            p.setStyle(Paint.Style.FILL);
        }
    }
}
