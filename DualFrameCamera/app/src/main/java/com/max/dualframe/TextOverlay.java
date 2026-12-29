package com.max.dualframe;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;

/**
 * 글자 비트맵. 색상 + 배경 스타일(그림자/외곽선/박스)로 그리고, 여러 줄은 자동 줄바꿈.
 * 타이핑 효과일 때는 보이는 글자 수만큼 그리고 끝에 커서(_)를 붙인다.
 */
final class TextOverlay {
    /** 글자 하나가 찍히는 간격. */
    static final long TYPE_INTERVAL_US = 70_000;

    static final String[] COLOR_NAMES = {"흰색", "노랑", "검정", "핑크", "민트", "하늘", "주황"};
    static final int[] COLORS = {0xFFFFFFFF, 0xFFFFE14D, 0xFF111111, 0xFFFF8FB8, 0xFF7CF5C8, 0xFF8FD3FF, 0xFFFFA64D};
    static final String[] STYLE_NAMES = {"그림자", "외곽선", "박스", "반투명 띠", "없음", "굵은 테두리"};
    static final int STYLE_SHADOW = 0, STYLE_OUTLINE = 1, STYLE_BOX = 2, STYLE_BAND = 3, STYLE_PLAIN = 4, STYLE_THICK = 5;

    private final TextPaint paint = new TextPaint(TextPaint.ANTI_ALIAS_FLAG);
    private final Paint boxPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** 경과 시간에 따라 보이는 글자 수. 커서 깜빡임은 0.5초 주기. */
    static String visibleText(String text, long elapsedUs, boolean typing) {
        if (!typing) return text;
        int n = (int) Math.max(0, Math.min(text.length(), elapsedUs / TYPE_INTERVAL_US));
        String shown = text.substring(0, n);
        // 커서(_)는 타이핑하는 동안만 보인다. 다 친 뒤 깜빡이며 다시 나타나지 않게 한다.
        return n < text.length() ? shown + "_" : shown;
    }

    static int colorAt(int index) {
        return COLORS[Math.max(0, Math.min(COLORS.length - 1, index))];
    }

    /** 밝은 글자엔 어두운 배경, 어두운 글자엔 밝은 배경. */
    private static int contrastFor(int color) {
        int l = (Color.red(color) * 299 + Color.green(color) * 587 + Color.blue(color) * 114) / 1000;
        return l > 140 ? 0xFF000000 : 0xFFFFFFFF;
    }

    /**
     * @return 글자를 담은 투명 배경 비트맵(빈 문자열이면 null)
     */
    Bitmap render(String text, Typeface typeface, float textSizePx, int maxWidthPx, int colorIndex, int style) {
        if (text == null || text.isEmpty()) return null;
        int color = colorAt(colorIndex);
        int contrast = contrastFor(color);
        paint.setTypeface(typeface);
        paint.setTextSize(textSizePx);
        paint.clearShadowLayer();
        paint.setStyle(Paint.Style.FILL);
        StaticLayout layout = StaticLayout.Builder.obtain(text, 0, text.length(), paint, maxWidthPx)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setLineSpacing(0f, 1.15f)
                .build();
        // 실제 글줄 폭에 맞춰 비트맵을 줄인다(박스가 글자에 딱 맞도록).
        float left = maxWidthPx, right = 0;
        for (int i = 0; i < layout.getLineCount(); i++) {
            left = Math.min(left, layout.getLineLeft(i));
            right = Math.max(right, layout.getLineRight(i));
        }
        if (right <= left) {
            left = 0;
            right = 1;
        }
        int pad = Math.round(textSizePx * (style == STYLE_BOX || style == STYLE_BAND || style == STYLE_THICK ? 0.45f : 0.3f));
        int contentW = (int) Math.ceil(right - left);
        int w = contentW + pad * 2;
        int h = Math.max(1, layout.getHeight() + pad * 2);
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        bmp.eraseColor(Color.TRANSPARENT);
        Canvas canvas = new Canvas(bmp);

        if (style == STYLE_BOX || style == STYLE_BAND) {
            boxPaint.setColor(style == STYLE_BOX ? contrast : 0x99000000);
            if (style == STYLE_BOX && contrast == 0xFF000000) boxPaint.setColor(0xE6000000);
            float r = style == STYLE_BOX ? textSizePx * 0.25f : 0f;
            canvas.drawRoundRect(new RectF(0, 0, w, h), r, r, boxPaint);
        }
        canvas.translate(pad - left, pad);
        if (style == STYLE_OUTLINE) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(textSizePx * 0.14f);
            paint.setColor(contrast);
            layout.draw(canvas);
            paint.setStyle(Paint.Style.FILL);
        }
        if (style == STYLE_THICK) {   // 유튜브 썸네일식: 두꺼운 테두리 + 아래 그림자
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(textSizePx * 0.30f);
            paint.setColor(contrast);
            paint.setShadowLayer(textSizePx * 0.08f, 0f, textSizePx * 0.08f, 0x99000000);
            layout.draw(canvas);
            paint.clearShadowLayer();
            paint.setStyle(Paint.Style.FILL);
        }
        if (style == STYLE_SHADOW) {
            paint.setShadowLayer(textSizePx * 0.12f, 0f, textSizePx * 0.05f,
                    contrast == 0xFF000000 ? 0xCC000000 : 0xCCFFFFFF);
        }
        paint.setColor(color);
        layout.draw(canvas);
        paint.clearShadowLayer();
        return bmp;
    }
}
