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
    static final String[] STYLE_NAMES = {"그림자", "외곽선", "박스", "반투명 띠", "없음", "굵은 테두리",
            "(연필)", "포스트잇", "말풍선"};
    /** 꾸미기 메뉴에 보이는 순서. 6(옛 '연필' 꾸미기)은 '연필' 글꼴로 옮겨 숨긴다. */
    static final int[] STYLE_MENU = {0, 1, 2, 3, 5, 7, 8, 4};
    static final int STYLE_SHADOW = 0, STYLE_OUTLINE = 1, STYLE_BOX = 2, STYLE_BAND = 3, STYLE_PLAIN = 4, STYLE_THICK = 5,
            STYLE_PENCIL = 6, STYLE_POSTIT = 7, STYLE_BUBBLE = 8;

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
        return render(text, typeface, textSizePx, maxWidthPx, colorIndex, style, false);
    }

    /** @param pencilTexture 글자에 연필 결 질감(연필 글꼴) */
    Bitmap render(String text, Typeface typeface, float textSizePx, int maxWidthPx, int colorIndex, int style,
                  boolean pencilTexture) {
        if (text == null || text.isEmpty()) return null;
        if (style == STYLE_PENCIL) {   // 예전 프로젝트 호환
            style = STYLE_SHADOW;
            pencilTexture = true;
        }
        int color = colorAt(colorIndex);
        int contrast = contrastFor(color);
        boolean paper = style == STYLE_POSTIT || style == STYLE_BUBBLE;
        if (paper && colorIndex == 0) color = 0xFF2B2B2B;   // 흰 종이 위 흰 글자는 안 보이므로 진한 회색
        paint.setTypeface(typeface);
        paint.setTextSize(textSizePx);
        paint.clearShadowLayer();
        paint.setStyle(Paint.Style.FILL);
        int layoutW = paper ? Math.max(1, Math.round(maxWidthPx * 0.8f)) : maxWidthPx;
        StaticLayout layout = StaticLayout.Builder.obtain(text, 0, text.length(), paint, layoutW)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setLineSpacing(0f, 1.15f)
                .build();
        float left = layoutW, right = 0;
        for (int i = 0; i < layout.getLineCount(); i++) {
            left = Math.min(left, layout.getLineLeft(i));
            right = Math.max(right, layout.getLineRight(i));
        }
        if (right <= left) {
            left = 0;
            right = 1;
        }
        float padF;
        switch (style) {
            case STYLE_BOX: case STYLE_BAND: case STYLE_THICK: padF = 0.45f; break;
            case STYLE_POSTIT: padF = 0.75f; break;
            case STYLE_BUBBLE: padF = 0.6f; break;
            default: padF = 0.3f;
        }
        int pad = Math.round(textSizePx * padF);
        int contentW = (int) Math.ceil(right - left);
        int tail = style == STYLE_BUBBLE ? Math.round(textSizePx * 0.6f) : 0;
        int w = contentW + pad * 2;
        int h = Math.max(1, layout.getHeight() + pad * 2);
        if (style == STYLE_POSTIT) w = Math.max(w, h);   // 포스트잇은 정사각형에 가깝게
        int shadow = paper ? Math.round(textSizePx * 0.15f) : 0;
        Bitmap bmp = Bitmap.createBitmap(w + shadow, h + tail + shadow, Bitmap.Config.ARGB_8888);
        bmp.eraseColor(Color.TRANSPARENT);
        Canvas canvas = new Canvas(bmp);

        if (style == STYLE_BOX || style == STYLE_BAND) {
            boxPaint.setColor(style == STYLE_BOX ? contrast : 0x99000000);
            if (style == STYLE_BOX && contrast == 0xFF000000) boxPaint.setColor(0xE6000000);
            float r = style == STYLE_BOX ? textSizePx * 0.25f : 0f;
            canvas.drawRoundRect(new RectF(0, 0, w, h), r, r, boxPaint);
        } else if (style == STYLE_POSTIT) {
            boxPaint.setColor(0x40000000);
            canvas.drawRect(shadow, shadow, w + shadow, h + shadow, boxPaint);
            boxPaint.setColor(0xFFFFF27A);
            canvas.drawRect(0, 0, w, h, boxPaint);
            boxPaint.setColor(0xFFF5E35C);                  // 아래쪽이 살짝 접힌 느낌
            canvas.drawRect(0, h * 0.86f, w, h, boxPaint);
            boxPaint.setColor(0x99FFFFFF);                  // 위에 붙인 테이프
            canvas.drawRect(w * 0.32f, -textSizePx * 0.05f, w * 0.68f, textSizePx * 0.35f, boxPaint);
        } else if (style == STYLE_BUBBLE) {
            android.graphics.Path path = new android.graphics.Path();
            float r = textSizePx * 0.6f;
            path.addRoundRect(new RectF(0, 0, w, h), r, r, android.graphics.Path.Direction.CW);
            android.graphics.Path t = new android.graphics.Path();
            t.moveTo(w * 0.22f, h - 1);
            t.lineTo(w * 0.16f, h + tail);
            t.lineTo(w * 0.40f, h - 1);
            t.close();
            path.op(t, android.graphics.Path.Op.UNION);
            boxPaint.setColor(0x40000000);
            canvas.save();
            canvas.translate(shadow, shadow);
            canvas.drawPath(path, boxPaint);
            canvas.restore();
            boxPaint.setColor(0xFFFFFFFF);
            canvas.drawPath(path, boxPaint);
        }
        canvas.save();
        float textLeft = (w - contentW) / 2f - left;
        canvas.translate(textLeft, (h - layout.getHeight()) / 2f);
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
        if (pencilTexture) {
            paint.clearShadowLayer();
            canvas.restore();
            drawPencil(canvas, layout, textLeft, (h - layout.getHeight()) / 2f, w, h, color, contrast, textSizePx, text,
                    !paper && style != STYLE_BOX && style != STYLE_BAND);
            return bmp;
        }
        paint.setColor(color);
        layout.draw(canvas);
        paint.clearShadowLayer();
        canvas.restore();
        return bmp;
    }

    /**
     * 연필 질감: 글자를 따로 그린 뒤 결 방향의 가는 빗금과 점으로 군데군데 지우고,
     * 살짝 어긋난 두 번째 획을 옅게 겹쳐 손으로 쓴 느낌을 낸다. (같은 글자는 항상 같은 질감)
     */
    private void drawPencil(Canvas dst, StaticLayout layout, float tx, float ty, int w, int h, int color, int contrast,
                            float size, String text, boolean halo) {
        Bitmap ink = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(ink);
        c.translate(tx, ty);
        paint.clearShadowLayer();
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color);
        c.save();
        c.translate(size * 0.025f, size * 0.02f);
        paint.setAlpha(110);
        layout.draw(c);
        c.restore();
        paint.setAlpha(255);
        layout.draw(c);
        c.setMatrix(null);
        java.util.Random rnd = new java.util.Random(text.hashCode());
        Paint erase = new Paint(Paint.ANTI_ALIAS_FLAG);
        erase.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_OUT));
        erase.setStrokeWidth(Math.max(1f, size * 0.025f));
        int strokes = (int) (w * h / (size * 2.2f));
        for (int i = 0; i < strokes; i++) {   // 비스듬한 연필 결
            float x = rnd.nextFloat() * w, y = rnd.nextFloat() * h, len = size * (0.15f + rnd.nextFloat() * 0.35f);
            erase.setAlpha(60 + rnd.nextInt(120));
            c.drawLine(x, y, x + len * 0.8f, y - len * 0.6f, erase);
        }
        int dots = (int) (w * h / (size * 0.6f));
        for (int i = 0; i < dots; i++) {
            erase.setAlpha(80 + rnd.nextInt(150));
            c.drawCircle(rnd.nextFloat() * w, rnd.nextFloat() * h, size * 0.012f + rnd.nextFloat() * size * 0.02f, erase);
        }
        // 영상 위에서도 읽히도록 아주 옅은 반대색 번짐을 깐다.
        if (halo) {
            Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            glow.setColor((contrast & 0x00FFFFFF) | 0x55000000);
            glow.setMaskFilter(new android.graphics.BlurMaskFilter(size * 0.12f, android.graphics.BlurMaskFilter.Blur.NORMAL));
            dst.drawBitmap(ink.extractAlpha(), 0, 0, glow);
        }
        dst.drawBitmap(ink, 0, 0, null);
        ink.recycle();
    }
}
