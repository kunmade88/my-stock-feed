package com.max.dualframe;

import android.content.res.AssetManager;
import android.graphics.Typeface;
import android.graphics.fonts.Font;
import android.graphics.fonts.FontFamily;
import android.util.Log;

/**
 * 편집기 글꼴. 영문 폰트 → 한글 폰트 → 시스템 폰트 순으로 글자를 찾는다.
 * (라이선스: assets/fonts/ 의 OFL·Apache 문서)
 */
final class VlogFonts {
    static final String[] NAMES = {"타자기", "타자기 깔끔", "노토 산스", "노토 산스 굵게", "프리젠테이션", "프리젠테이션 굵게"};
    private static final Typeface[] cache = new Typeface[NAMES.length];

    private VlogFonts() {}

    static int count() {
        return NAMES.length;
    }

    static synchronized Typeface get(AssetManager assets, int index) {
        if (index < 0 || index >= NAMES.length) index = 0;
        if (cache[index] != null) return cache[index];
        Typeface tf;
        try {
            switch (index) {
                case 0:
                    tf = pair(assets, "fonts/SpecialElite-Regular.ttf", "fonts/SongMyung-Regular.ttf");
                    break;
                case 1:
                    tf = pair(assets, "fonts/CourierPrime-Regular.ttf", "fonts/NanumGothicCoding-Regular.ttf");
                    break;
                case 2:
                case 3: {
                    int weight = index == 3 ? 700 : 400;
                    Font f = new Font.Builder(assets, "fonts/NotoSansKR-Variable.ttf")
                            .setFontVariationSettings("'wght' " + weight)
                            .setWeight(weight)
                            .build();
                    tf = single(f);
                    break;
                }
                default: {
                    String file = index == 5 ? "fonts/Freesentation-Bold.ttf" : "fonts/Freesentation-Regular.ttf";
                    tf = single(new Font.Builder(assets, file).setWeight(index == 5 ? 700 : 400).build());
                    break;
                }
            }
        } catch (Exception e) {
            Log.e("VlogFonts", "font load failed: " + index, e);
            tf = Typeface.DEFAULT;
        }
        cache[index] = tf;
        return tf;
    }

    private static Typeface pair(AssetManager assets, String latinFile, String koreanFile) throws Exception {
        FontFamily latin = new FontFamily.Builder(new Font.Builder(assets, latinFile).build()).build();
        FontFamily korean = new FontFamily.Builder(new Font.Builder(assets, koreanFile).build()).build();
        return new Typeface.CustomFallbackBuilder(latin)
                .addCustomFallback(korean)
                .setSystemFallback("sans-serif")
                .build();
    }

    private static Typeface single(Font font) {
        return new Typeface.CustomFallbackBuilder(new FontFamily.Builder(font).build())
                .setSystemFallback("sans-serif")
                .build();
    }
}
