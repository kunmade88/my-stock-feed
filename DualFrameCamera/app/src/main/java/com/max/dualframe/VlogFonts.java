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
    static final String[] NAMES = {"타자기", "타자기 깔끔", "노토 산스", "노토 산스 굵게", "프리젠테이션", "프리젠테이션 굵게",
            "검은고딕", "도현", "주아", "손글씨", "BEBAS 제목", "연필"};
    /** 연필 글꼴: 글꼴 모양(개구체)에 연필 결 질감을 함께 입힌다. */
    static final int PENCIL = 11;
    /** 유튜브 제목·썸네일에 많이 쓰는 글꼴부터 보여 줄 순서. */
    static final int[] ORDER = {6, 7, 8, 10, 4, 5, 2, 3, 9, 11, 0, 1};
    private static final Typeface[] cache = new Typeface[NAMES.length];

    private VlogFonts() {}

    static boolean pencil(int font) {
        return font == PENCIL;
    }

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
                case 6:
                    tf = single(new Font.Builder(assets, "fonts/BlackHanSans-Regular.ttf").build());
                    break;
                case 7:
                    tf = single(new Font.Builder(assets, "fonts/DoHyeon-Regular.ttf").build());
                    break;
                case 8:
                    tf = single(new Font.Builder(assets, "fonts/Jua-Regular.ttf").build());
                    break;
                case 9:
                    tf = single(new Font.Builder(assets, "fonts/NanumPenScript-Regular.ttf").build());
                    break;
                case 11:
                    tf = single(new Font.Builder(assets, "fonts/Gaegu-Regular.ttf").build());
                    break;
                case 10:   // 영문은 Bebas Neue, 한글은 검은고딕
                    tf = pair(assets, "fonts/BebasNeue-Regular.ttf", "fonts/BlackHanSans-Regular.ttf");
                    break;
                case 4:
                case 5:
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
