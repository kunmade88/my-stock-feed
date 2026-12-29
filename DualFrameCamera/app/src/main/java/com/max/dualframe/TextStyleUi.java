package com.max.dualframe;

import android.app.Activity;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 글꼴·크기·색·배경 고르기 (클립 자막, 제목, 썸네일에서 같이 쓴다). */
final class TextStyleUi {
    interface Target {
        int font();
        void font(int v);
        int size();
        void size(int v);
        int color();
        void color(int v);
        int style();
        void style(int v);
    }

    private TextStyleUi() {}

    static Target of(Project.TextItem t) {
        return new Target() {
            public int font() { return t.font; }
            public void font(int v) { t.font = v; }
            public int size() { return t.size; }
            public void size(int v) { t.size = v; }
            public int color() { return t.color; }
            public void color(int v) { t.color = v; }
            public int style() { return t.style; }
            public void style(int v) { t.style = v; }
        };
    }

    /**
     * @param withSize   크기 줄 표시
     * @param changed    값이 바뀔 때마다(미리보기 갱신)
     * @param rerender   선택 표시를 다시 그리기 위해 패널 전체를 새로 만든다
     */
    static void addControls(Activity a, LinearLayout card, Target t, boolean withSize, Runnable changed, Runnable rerender) {
        card.addView(Ui.caption(a, "글꼴"));
        LinearLayout fonts = Ui.row(a);
        for (int i : VlogFonts.ORDER) {
            TextView chip = Ui.chip(a, VlogFonts.NAMES[i], t.font() == i, v -> {
                t.font(i);
                changed.run();
                rerender.run();
            });
            chip.setTypeface(VlogFonts.get(a.getAssets(), i));
            chip.setTextSize(15);
            fonts.addView(chip);
        }
        card.addView(Ui.scroll(a, fonts));

        if (withSize) {
            card.addView(Ui.caption(a, "크기"));
            LinearLayout sizes = Ui.row(a);
            for (int i = 0; i < Project.TEXT_SIZE_NAMES.length; i++) {
                int s = i;
                sizes.addView(Ui.chip(a, Project.TEXT_SIZE_NAMES[i], t.size() == i, v -> {
                    t.size(s);
                    changed.run();
                    rerender.run();
                }));
            }
            card.addView(Ui.scroll(a, sizes));
        }

        card.addView(Ui.caption(a, "색상"));
        LinearLayout colors = Ui.row(a);
        for (int i = 0; i < TextOverlay.COLORS.length; i++) {
            int col = i;
            colors.addView(Ui.swatch(a, TextOverlay.COLORS[i], t.color() == i, v -> {
                t.color(col);
                changed.run();
                rerender.run();
            }));
        }
        card.addView(Ui.scroll(a, colors));

        card.addView(Ui.caption(a, "꾸미기"));
        LinearLayout styles = Ui.row(a);
        for (int i = 0; i < TextOverlay.STYLE_NAMES.length; i++) {
            int st = i;
            styles.addView(Ui.chip(a, TextOverlay.STYLE_NAMES[i], t.style() == i, v -> {
                t.style(st);
                changed.run();
                rerender.run();
            }));
        }
        card.addView(Ui.scroll(a, styles));
    }
}
