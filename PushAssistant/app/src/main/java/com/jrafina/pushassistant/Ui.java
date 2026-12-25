package com.jrafina.pushassistant;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

final class Ui {
    static final int ACCENT = 0xFF1F65F5;
    static final int BG = 0xFFF4F6FA;
    static final int SURFACE = 0xFFFFFFFF;
    static final int TEXT = 0xFF1B1F27;
    static final int SUB = 0xFF687286;
    static final int GREEN = 0xFF129A56;
    static final int ORANGE = 0xFFD97B00;
    static final int RED = 0xFFD64545;
    static final int SOFT_BLUE = 0xFFEFF4FF;
    static final int DIVIDER = 0xFFEDF0F6;

    private Ui() {}

    static int dp(Context c, int v) {
        return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f);
    }

    static GradientDrawable round(Context c, int color, int radiusDp, int strokeColor) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(c, radiusDp));
        if (strokeColor != 0) g.setStroke(dp(c, 1), strokeColor);
        return g;
    }

    static RippleDrawable ripple(int contentColor, int radiusDp, int rippleColor) {
        GradientDrawable content = new GradientDrawable();
        content.setColor(contentColor);
        content.setCornerRadius(radiusDp);
        return rippleDrawable(content, radiusDp, rippleColor);
    }

    static RippleDrawable rippleDrawable(GradientDrawable content, int radiusPx, int rippleColor) {
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(radiusPx);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
    }

    static TextView text(Context c, String value, int sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(value == null ? "" : value);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        t.setLineSpacing(0f, 1.22f);
        return t;
    }

    static Button button(Context c, String value, boolean primary) {
        Button b = new Button(c);
        b.setText(value);
        b.setTextSize(14);
        b.setAllCaps(false);
        b.setMinHeight(0);
        b.setMinimumHeight(dp(c, 48));
        b.setPadding(dp(c, 14), dp(c, 11), dp(c, 14), dp(c, 11));
        GradientDrawable bg = round(c, primary ? ACCENT : SOFT_BLUE, 12, 0);
        b.setTextColor(primary ? Color.WHITE : ACCENT);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(primary ? 0x44FFFFFF : 0x221F65F5), bg, null));
        try { b.setStateListAnimator(null); } catch (Throwable ignored) {}
        return b;
    }

    static Button outlineButton(Context c, String value, int textColor) {
        Button b = button(c, value, false);
        b.setTextColor(textColor);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x181F65F5), round(c, 0xFFFFFFFF, 10, 0xFFD6DEEA), null));
        return b;
    }

    static ImageButton iconButton(Activity a, int drawableRes, String desc, View.OnClickListener click) {
        ImageButton b = new ImageButton(a);
        b.setImageResource(drawableRes);
        b.setContentDescription(desc);
        b.setScaleType(ImageButton.ScaleType.CENTER_INSIDE);
        b.setPadding(dp(a, 11), dp(a, 11), dp(a, 11), dp(a, 11));
        b.setBackground(rippleDrawable(round(a, 0x00000000, 12, 0), dp(a, 12), 0x221F65F5));
        b.setOnClickListener(click);
        return b;
    }

    static LinearLayout card(Context c) {
        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(round(c, SURFACE, 18, 0xFFE8EDF5));
        card.setPadding(dp(c, 18), dp(c, 16), dp(c, 18), dp(c, 16));
        return card;
    }

    static LinearLayout.LayoutParams cardLp(Context c) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(c, 14));
        return lp;
    }

    static LinearLayout.LayoutParams wrapWeight(Context c, float weight, int rightMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight);
        lp.setMargins(0, 0, dp(c, rightMarginDp), 0);
        return lp;
    }

    static LinearLayout.LayoutParams btnWeight(Context c, int rightMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(0, dp(c, 8), dp(c, rightMarginDp), 0);
        return lp;
    }

    static View divider(Context c) {
        View v = new View(c);
        v.setBackgroundColor(DIVIDER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(c, 1));
        lp.setMargins(0, 0, 0, 0);
        v.setLayoutParams(lp); // MUST attach params: otherwise parent default can give divider MATCH_PARENT height!
        return v;
    }

    static void excludeFromRecents(Activity a) {
        try {
            ActivityManager am = (ActivityManager) a.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                for (ActivityManager.AppTask task : am.getAppTasks()) task.setExcludeFromRecents(true);
            }
        } catch (Throwable ignored) {}
    }

    static String fullTime(long ts) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(new Date(ts));
    }

    static String shortTime(long ts) {
        String today = new SimpleDateFormat("yyyyMMdd", Locale.CHINA).format(new Date());
        String day = new SimpleDateFormat("yyyyMMdd", Locale.CHINA).format(new Date(ts));
        return new SimpleDateFormat(today.equals(day) ? "HH:mm" : "MM-dd HH:mm", Locale.CHINA).format(new Date(ts));
    }

    static void toast(Context c, String s) {
        android.widget.Toast.makeText(c, s == null ? "" : s, android.widget.Toast.LENGTH_SHORT).show();
    }
}
