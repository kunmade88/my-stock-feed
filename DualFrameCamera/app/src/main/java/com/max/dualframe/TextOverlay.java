package com.max.dualframe;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;

/**
 * 자막·제목 비트맵. 흰 글자 + 그림자, 가운데 정렬, 여러 줄 자동 줄바꿈.
 * 타이핑 효과일 때는 보이는 글자 수만큼 그리고 끝에 커서(_)를 붙인다.
 */
final class TextOverlay {
    /** 글자 하나가 찍히는 간격. */
    static final long TYPE_INTERVAL_US = 70_000;

    private final TextPaint paint = new TextPaint(TextPaint.ANTI_ALIAS_FLAG);

    TextOverlay(Typeface typeface) {
        paint.setTypeface(typeface);
        paint.setColor(Color.WHITE);
    }

    /** 경과 시간에 따라 보이는 글자 수. 커서 깜빡임은 0.5초 주기. */
    static String visibleText(String text, long elapsedUs, boolean typing) {
        if (!typing) return text;
        int n = (int) Math.min(text.length(), elapsedUs / TYPE_INTERVAL_US);
        String shown = text.substring(0, n);
        boolean typingNow = n < text.length();
        boolean cursorOn = (elapsedUs / 500_000) % 2 == 0;
        // 다 친 뒤에도 1.5초 정도 커서를 깜빡여 타자기 느낌을 남긴다.
        long doneFor = elapsedUs - text.length() * TYPE_INTERVAL_US;
        if (typingNow || (doneFor < 1_500_000 && cursorOn)) return shown + "_";
        return shown;
    }

    /**
     * @param textSizePx 글자 크기
     * @param maxWidthPx 줄바꿈 폭
     * @return 글자를 담은 투명 배경 비트맵(빈 문자열이면 null)
     */
    Bitmap render(String text, float textSizePx, int maxWidthPx) {
        if (text == null || text.isEmpty()) return null;
        paint.setTextSize(textSizePx);
        paint.setShadowLayer(textSizePx * 0.12f, 0f, textSizePx * 0.05f, 0xCC000000);
        StaticLayout layout = StaticLayout.Builder.obtain(text, 0, text.length(), paint, maxWidthPx)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setLineSpacing(0f, 1.15f)
                .build();
        int pad = Math.round(textSizePx * 0.3f);
        int w = maxWidthPx + pad * 2;
        int h = Math.max(1, layout.getHeight() + pad * 2);
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        bmp.eraseColor(Color.TRANSPARENT);
        Canvas canvas = new Canvas(bmp);
        canvas.translate(pad, pad);
        layout.draw(canvas);
        return bmp;
    }
}
