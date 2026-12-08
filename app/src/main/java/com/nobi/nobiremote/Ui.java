package com.nobi.nobiremote;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Centralised design system: colours, spacing, cards, buttons, icon chips. */
public final class Ui {
    public static final int BG = Color.parseColor("#0E141B");
    public static final int SURFACE = Color.parseColor("#18222D");
    public static final int SURFACE_VARIANT = Color.parseColor("#202D3A");
    public static final int OUTLINE = Color.parseColor("#2C3B4A");
    public static final int TEXT = Color.parseColor("#F2F6FA");
    public static final int TEXT_SECONDARY = Color.parseColor("#9FB0C0");
    public static final int ACCENT = Color.parseColor("#2FBF71");
    public static final int ACCENT_DARK = Color.parseColor("#14532D");
    public static final int WARNING = Color.parseColor("#F5B544");
    public static final int ERROR = Color.parseColor("#F26D6D");

    private Ui() {}

    public static int dp(Context c, int value) {
        return Math.round(value * c.getResources().getDisplayMetrics().density);
    }

    public static GradientDrawable rounded(int fill, int stroke, int radiusDp, Context c) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(c, radiusDp));
        if (stroke != 0) d.setStroke(Math.max(1, dp(c, 1)), stroke);
        return d;
    }

    public static TextView text(Context c, String value, float sizeSp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(value);
        t.setTextSize(sizeSp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setLineSpacing(0, 1.15f);
        return t;
    }

    public static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    public static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    /** A surface card with 16dp padding; add it with cardParams(). */
    public static LinearLayout card(Context c) {
        LinearLayout l = column(c);
        l.setBackground(rounded(SURFACE, OUTLINE, 16, c));
        l.setPadding(dp(c, 16), dp(c, 16), dp(c, 16), dp(c, 16));
        return l;
    }

    public static LinearLayout.LayoutParams cardParams(Context c) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.bottomMargin = dp(c, 12);
        return p;
    }

    public static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    public static LinearLayout.LayoutParams weight(float w) {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
    }

    public static void spacer(LinearLayout parent, Context c, int heightDp) {
        View v = new View(c);
        parent.addView(v, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(c, heightDp)));
    }

    /** Circular icon chip with a vector icon, used at the start of control rows. */
    public static ImageView iconChip(Context c, int drawableRes, int tint) {
        ImageView iv = new ImageView(c);
        iv.setImageResource(drawableRes);
        iv.setColorFilter(tint);
        iv.setBackground(rounded(SURFACE_VARIANT, 0, 20, c));
        int pad = dp(c, 9);
        iv.setPadding(pad, pad, pad, pad);
        int size = dp(c, 40);
        iv.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        return iv;
    }

    public static Button primaryButton(Context c, String label) {
        Button b = new Button(c);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(Color.parseColor("#06281A"));
        b.setBackground(rounded(ACCENT, 0, 12, c));
        b.setMinHeight(dp(c, 48));
        return b;
    }

    public static Button ghostButton(Context c, String label) {
        Button b = new Button(c);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setTextColor(TEXT);
        b.setBackground(rounded(SURFACE_VARIANT, OUTLINE, 12, c));
        b.setMinHeight(dp(c, 44));
        return b;
    }

    public static TextView sectionTitle(Context c, String value) {
        TextView t = text(c, value.toUpperCase(), 12, TEXT_SECONDARY, true);
        t.setLetterSpacing(0.08f);
        return t;
    }

    /** Small coloured status dot + label row. */
    public static LinearLayout statusRow(Context c, int dotColor, String label) {
        LinearLayout r = row(c);
        View dot = new View(c);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(dotColor);
        dot.setBackground(circle);
        int size = dp(c, 10);
        LinearLayout.LayoutParams dpParams = new LinearLayout.LayoutParams(size, size);
        dpParams.rightMargin = dp(c, 8);
        r.addView(dot, dpParams);
        r.addView(text(c, label, 14, TEXT, false));
        return r;
    }
}
