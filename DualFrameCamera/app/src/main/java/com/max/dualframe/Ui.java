package com.max.dualframe;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

/** 코드로 화면을 짜기 위한 작은 도우미(칩, 버튼, 슬라이더 등). */
final class Ui {
    static final int BG = 0xFF121212;
    static final int CARD = 0xFF1E1E1E;
    static final int ACCENT = 0xFFFFD54F;
    static final int RED = 0xFFE53935;

    private Ui() {}

    static int dp(Context c, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics()));
    }

    static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    /** 가로로 밀어서 보는 칩 줄. */
    static HorizontalScrollView scroll(Context c, View child) {
        HorizontalScrollView h = new HorizontalScrollView(c);
        h.setHorizontalScrollBarEnabled(false);
        h.addView(child);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(c, 6);
        h.setLayoutParams(lp);
        return h;
    }

    static TextView header(Context c, String text) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextColor(0xFFAAAAAA);
        t.setTextSize(13);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(c, 16);
        t.setLayoutParams(lp);
        return t;
    }

    static TextView label(Context c, String text, float sp, int color) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextColor(color);
        t.setTextSize(sp);
        return t;
    }

    static TextView chip(Context c, String text, boolean selected, View.OnClickListener l) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setTextSize(13);
        t.setGravity(Gravity.CENTER);
        t.setBackgroundResource(R.drawable.chip);
        t.setSelected(selected);
        int p = dp(c, 12);
        t.setPadding(p, 0, p, 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(c, 34));
        lp.setMarginEnd(dp(c, 6));
        t.setLayoutParams(lp);
        t.setOnClickListener(l);
        return t;
    }

    /** 색상 동그라미. */
    static View swatch(Context c, int color, boolean selected, View.OnClickListener l) {
        View v = new View(c);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        d.setStroke(dp(c, selected ? 3 : 1), selected ? ACCENT : 0xFF666666);
        v.setBackground(d);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(c, 32), dp(c, 32));
        lp.setMarginEnd(dp(c, 8));
        v.setLayoutParams(lp);
        v.setOnClickListener(l);
        return v;
    }

    static TextView button(Context c, String text, int bg, View.OnClickListener l) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextColor(bg == ACCENT ? 0xFF111111 : Color.WHITE);
        t.setTextSize(15);
        t.setGravity(Gravity.CENTER);
        GradientDrawable d = new GradientDrawable();
        d.setColor(bg);
        d.setCornerRadius(dp(c, 10));
        t.setBackground(d);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 48));
        lp.topMargin = dp(c, 8);
        t.setLayoutParams(lp);
        t.setOnClickListener(l);
        return t;
    }

    static LinearLayout.LayoutParams weight(float w) {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
    }

    static EditText edit(Context c, String hint, String value) {
        EditText e = new EditText(c);
        e.setHint(hint);
        e.setText(value);
        e.setTextColor(Color.WHITE);
        e.setHintTextColor(0xFF666666);
        e.setTextSize(17);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        return e;
    }

    interface IntListener {
        void onChange(int value, boolean fromUser);
    }

    /** "이름  [슬라이더]  값" 한 줄. */
    static LinearLayout slider(Context c, String name, int max, int value, IntListener l, ValueFormat fmt) {
        LinearLayout r = row(c);
        TextView n = label(c, name, 13, 0xFFCCCCCC);
        n.setMinWidth(dp(c, 64));
        TextView v = label(c, fmt.format(value), 13, Color.WHITE);
        v.setMinWidth(dp(c, 52));
        v.setGravity(Gravity.END);
        SeekBar s = new SeekBar(c);
        s.setMax(max);
        s.setProgress(value);
        s.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                v.setText(fmt.format(progress));
                l.onChange(progress, fromUser);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                l.onChange(seekBar.getProgress(), false);
            }
        });
        r.addView(n);
        r.addView(s, weight(1));
        r.addView(v);
        r.setTag(s);
        return r;
    }

    interface ValueFormat {
        String format(int v);
    }

    static String seconds(long us) {
        return String.format(java.util.Locale.US, "%.1f초", us / 1e6);
    }

    static String clock(long us) {
        long s = Math.round(us / 1e6);
        return String.format(java.util.Locale.US, "%d:%02d", s / 60, s % 60);
    }
}
