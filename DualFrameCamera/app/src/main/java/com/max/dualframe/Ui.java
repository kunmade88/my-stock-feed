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
    static final int BG = 0xFF0F0F10;
    static final int CARD = 0xFF1C1C1F;
    static final int CARD2 = 0xFF2A2A2E;
    static final int MUTED = 0xFF8E8E93;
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
        t.setTextColor(new android.content.res.ColorStateList(
                new int[][]{{android.R.attr.state_selected}, {}}, new int[]{0xFF111111, Color.WHITE}));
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

    /** '추가' 동작용 칩(노란 글자). */
    static TextView addChip(Context c, String text, View.OnClickListener l) {
        TextView t = chip(c, text, false, l);
        t.setTextColor(ACCENT);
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

    static GradientDrawable rounded(Context c, int color, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(c, radiusDp));
        return d;
    }

    /** 둥근 카드(세로). */
    static LinearLayout card(Context c) {
        LinearLayout card = column(c);
        card.setBackground(rounded(c, CARD, 14));
        int p = dp(c, 14);
        card.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(c, 10);
        card.setLayoutParams(lp);
        return card;
    }

    /** 카드 안의 작은 소제목. */
    static TextView caption(Context c, String text) {
        TextView t = label(c, text, 12, MUTED);
        t.setPadding(0, dp(c, 10), 0, 0);
        return t;
    }

    /** 맨 위 막대: ← 제목 [오른쪽 버튼]. */
    static LinearLayout topBar(Context c, String title, View.OnClickListener back, String actionText,
                               View.OnClickListener action) {
        LinearLayout bar = row(c);
        int p = dp(c, 14);
        bar.setPadding(dp(c, 6), dp(c, 8), p, dp(c, 8));
        TextView b = label(c, "‹", 30, Color.WHITE);
        b.setPadding(dp(c, 10), 0, dp(c, 12), dp(c, 4));
        b.setOnClickListener(back);
        bar.addView(b);
        TextView t = label(c, title, 19, Color.WHITE);
        t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        bar.addView(t, weight(1));
        if (actionText != null) {
            TextView a = label(c, actionText, 14, Color.WHITE);
            a.setBackground(rounded(c, CARD2, 16));
            a.setPadding(dp(c, 12), dp(c, 6), dp(c, 12), dp(c, 6));
            a.setOnClickListener(action);
            bar.addView(a);
        }
        return bar;
    }

    interface IntConsumer {
        void accept(int v);
    }

    /** 밑줄형 탭 막대. 가로로 밀 수 있다. */
    static HorizontalScrollView tabs(Context c, String[] names, int selected, IntConsumer onSelect) {
        LinearLayout r = row(c);
        for (int i = 0; i < names.length; i++) {
            int idx = i;
            TextView t = label(c, names[i], 15, i == selected ? Color.WHITE : MUTED);
            if (i == selected) t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            t.setGravity(Gravity.CENTER);
            t.setPadding(dp(c, 14), dp(c, 10), dp(c, 14), dp(c, 8));
            GradientDrawable under = new GradientDrawable();
            under.setColor(i == selected ? ACCENT : Color.TRANSPARENT);
            android.graphics.drawable.LayerDrawable bg = new android.graphics.drawable.LayerDrawable(
                    new android.graphics.drawable.Drawable[]{under});
            bg.setLayerInset(0, dp(c, 14), dp(c, 40), dp(c, 14), 0);
            t.setBackground(bg);
            t.setOnClickListener(v -> onSelect.accept(idx));
            r.addView(t);
        }
        HorizontalScrollView h = scroll(c, r);
        ((LinearLayout.LayoutParams) h.getLayoutParams()).topMargin = 0;
        return h;
    }

    /** 아래 고정 버튼(왼쪽 보조, 오른쪽 주요). */
    static TextView bigButton(Context c, String text, int bg, int fg, View.OnClickListener l) {
        TextView t = label(c, text, 16, fg);
        t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.CENTER);
        t.setBackground(rounded(c, bg, 14));
        t.setOnClickListener(l);
        return t;
    }

    static TextView hint(Context c, String text) {
        TextView t = label(c, text, 12, 0xFF6E6E73);
        t.setPadding(0, dp(c, 6), 0, 0);
        t.setLineSpacing(0, 1.15f);
        return t;
    }
}
