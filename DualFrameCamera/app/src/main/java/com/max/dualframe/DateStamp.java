package com.max.dualframe;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 캠코더식 날짜·시간 스탬프 비트맵. 분이 바뀔 때만 다시 그린다. */
final class DateStamp {
    static final int WIDTH = 560;
    static final int HEIGHT = 150;

    private final SimpleDateFormat dateFormat = new SimpleDateFormat("MMM. dd yyyy", Locale.US);
    private final SimpleDateFormat timeFormat = new SimpleDateFormat("a h:mm", Locale.US);
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private String lastText;

    DateStamp() {
        paint.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        paint.setTextAlign(Paint.Align.RIGHT);
        paint.setTextSize(52f);
        paint.setColor(0xFFFFA726); // 캠코더 주황
        paint.setShadowLayer(4f, 2f, 2f, 0xCC000000);
    }

    /** 내용이 바뀌었으면 새 비트맵, 아니면 null. */
    Bitmap renderIfChanged() {
        Date now = new Date();
        String date = dateFormat.format(now).toUpperCase(Locale.US);
        String time = timeFormat.format(now).toUpperCase(Locale.US);
        String text = time + "\n" + date;
        if (text.equals(lastText)) return null;
        lastText = text;
        Bitmap bmp = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        bmp.eraseColor(Color.TRANSPARENT);
        Canvas canvas = new Canvas(bmp);
        canvas.drawText(time, WIDTH - 8, 62, paint);
        canvas.drawText(date, WIDTH - 8, 134, paint);
        return bmp;
    }
}
