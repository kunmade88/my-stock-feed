package com.max.dualframe;

import android.content.res.AssetManager;
import android.graphics.Typeface;
import android.graphics.fonts.Font;
import android.graphics.fonts.FontFamily;
import android.util.Log;

/**
 * 타자기 느낌 폰트 2종. 영문 폰트를 먼저 쓰고, 한글은 한글 폰트로, 그래도 없는 글자는 시스템 폰트로 대신한다.
 * (폰트 라이선스: assets/fonts/ 의 OFL·Apache 문서)
 */
final class VlogFonts {
    static final String[] NAMES = {"타자기", "타자기 깔끔"};
    private static final String[][] FILES = {
            {"fonts/SpecialElite-Regular.ttf", "fonts/SongMyung-Regular.ttf"},
            {"fonts/CourierPrime-Regular.ttf", "fonts/NanumGothicCoding-Regular.ttf"},
    };
    private static final Typeface[] cache = new Typeface[FILES.length];

    private VlogFonts() {}

    static synchronized Typeface get(AssetManager assets, int index) {
        if (cache[index] != null) return cache[index];
        Typeface tf;
        try {
            FontFamily latin = new FontFamily.Builder(new Font.Builder(assets, FILES[index][0]).build()).build();
            FontFamily korean = new FontFamily.Builder(new Font.Builder(assets, FILES[index][1]).build()).build();
            tf = new Typeface.CustomFallbackBuilder(latin)
                    .addCustomFallback(korean)
                    .setSystemFallback("sans-serif")
                    .build();
        } catch (Exception e) {
            Log.e("VlogFonts", "font load failed", e);
            tf = Typeface.MONOSPACE;
        }
        cache[index] = tf;
        return tf;
    }
}
