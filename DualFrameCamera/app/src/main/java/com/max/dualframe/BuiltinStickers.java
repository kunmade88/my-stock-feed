package com.max.dualframe;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.net.Uri;

/**
 * 앱에 들어 있는 손그림 스티커(화살표·동그라미·별 등). 이미지 파일 없이 코드로 그린다.
 * uri 형식: builtin://이름
 */
final class BuiltinStickers {
    static final String[][] ALL = {
            {"arrow_right", "→ 화살표"}, {"arrow_down", "↓ 화살표"}, {"arrow_curve", "↪ 곡선 화살표"},
            {"circle", "◯ 동그라미"}, {"underline", "〰 밑줄"}, {"star", "★ 별"}, {"heart", "♥ 하트"},
            {"sparkle", "✦ 반짝"}, {"check", "✓ 체크"}, {"pin", "📍 위치"},
    };

    private BuiltinStickers() {}

    static Uri uri(String name) {
        return Uri.parse("builtin://" + name);
    }

    static boolean is(Uri uri) {
        return uri != null && "builtin".equals(uri.getScheme());
    }

    /** 흰 테두리를 두른 손그림 느낌. 기본 색은 노랑/빨강 계열. */
    static Bitmap render(Uri uri, int maxSide) {
        String name = uri.getHost() == null ? "" : uri.getHost();
        int s = Math.max(64, Math.min(maxSide, 512));
        boolean wide = name.equals("arrow_right") || name.equals("underline");
        int w = s, h = wide ? s / 2 : s;
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        b.eraseColor(Color.TRANSPARENT);
        Canvas c = new Canvas(b);
        Path p = new Path();
        boolean fill = false;
        int color = 0xFFFFD54F;
        float u = s / 100f;
        switch (name) {
            case "arrow_right":
                p.moveTo(8 * u, 30 * u);
                p.quadTo(45 * u, 20 * u, 86 * u, 25 * u);
                p.moveTo(68 * u, 10 * u);
                p.lineTo(88 * u, 25 * u);
                p.lineTo(70 * u, 41 * u);
                break;
            case "arrow_down":
                p.moveTo(50 * u, 8 * u);
                p.quadTo(42 * u, 45 * u, 50 * u, 86 * u);
                p.moveTo(32 * u, 66 * u);
                p.lineTo(50 * u, 88 * u);
                p.lineTo(68 * u, 67 * u);
                break;
            case "arrow_curve":
                p.moveTo(15 * u, 85 * u);
                p.cubicTo(10 * u, 35 * u, 45 * u, 15 * u, 82 * u, 30 * u);
                p.moveTo(64 * u, 14 * u);
                p.lineTo(84 * u, 31 * u);
                p.lineTo(62 * u, 44 * u);
                break;
            case "circle":
                color = 0xFFFF5252;
                p.addOval(new RectF(10 * u, 18 * u, 90 * u, 82 * u), Path.Direction.CW);
                p.moveTo(84 * u, 34 * u);
                p.quadTo(95 * u, 55 * u, 78 * u, 78 * u);
                break;
            case "underline":
                color = 0xFFFF5252;
                p.moveTo(6 * u, 30 * u);
                p.cubicTo(30 * u, 18 * u, 60 * u, 40 * u, 94 * u, 24 * u);
                break;
            case "star":
                fill = true;
                for (int i = 0; i < 10; i++) {
                    double a = Math.PI / 2 + i * Math.PI / 5;
                    float r = (i % 2 == 0 ? 44 : 19) * u;
                    float x = 50 * u + (float) (Math.cos(a) * r), y = 54 * u - (float) (Math.sin(a) * r);
                    if (i == 0) p.moveTo(x, y);
                    else p.lineTo(x, y);
                }
                p.close();
                break;
            case "heart":
                fill = true;
                color = 0xFFFF5C8A;
                p.moveTo(50 * u, 86 * u);
                p.cubicTo(10 * u, 58 * u, 4 * u, 30 * u, 26 * u, 18 * u);
                p.cubicTo(38 * u, 12 * u, 48 * u, 20 * u, 50 * u, 30 * u);
                p.cubicTo(52 * u, 20 * u, 62 * u, 12 * u, 74 * u, 18 * u);
                p.cubicTo(96 * u, 30 * u, 90 * u, 58 * u, 50 * u, 86 * u);
                p.close();
                break;
            case "sparkle":
                fill = true;
                color = 0xFFFFF59D;
                sparkle(p, 42 * u, 50 * u, 36 * u);
                sparkle(p, 80 * u, 22 * u, 14 * u);
                break;
            case "check":
                color = 0xFF69F0AE;
                p.moveTo(14 * u, 52 * u);
                p.lineTo(40 * u, 78 * u);
                p.lineTo(88 * u, 20 * u);
                break;
            case "pin":
                fill = true;
                color = 0xFFFF5252;
                p.moveTo(50 * u, 92 * u);
                p.cubicTo(20 * u, 55 * u, 18 * u, 40 * u, 22 * u, 32 * u);
                p.arcTo(new RectF(20 * u, 6 * u, 80 * u, 66 * u), 160, 220);
                p.cubicTo(82 * u, 40 * u, 80 * u, 55 * u, 50 * u, 92 * u);
                p.close();
                break;
            default:
                p.addCircle(50 * u, 50 * u, 30 * u, Path.Direction.CW);
        }
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setShadowLayer(3 * u, 0, 1.5f * u, 0x66000000);
        // 흰 테두리
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(Color.WHITE);
        paint.setStrokeWidth((fill ? 6 : 13) * u);
        c.drawPath(p, paint);
        paint.clearShadowLayer();
        paint.setColor(color);
        if (fill) {
            paint.setStyle(Paint.Style.FILL);
        } else {
            paint.setStrokeWidth(7 * u);
        }
        c.drawPath(p, paint);
        if (name.equals("pin")) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.WHITE);
            c.drawCircle(50 * u, 36 * u, 11 * u, paint);
        }
        return b;
    }

    private static void sparkle(Path p, float cx, float cy, float r) {
        p.moveTo(cx, cy - r);
        p.quadTo(cx, cy, cx + r, cy);
        p.quadTo(cx, cy, cx, cy + r);
        p.quadTo(cx, cy, cx - r, cy);
        p.quadTo(cx, cy, cx, cy - r);
        p.close();
    }
}
