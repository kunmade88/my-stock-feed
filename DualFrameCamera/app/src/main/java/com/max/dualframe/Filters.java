package com.max.dualframe;

/**
 * 감성 필터 프리셋. 셰이더 하나에 파라미터만 바꿔 끼운다(미리보기·두 영상·사진에 동일 적용).
 * 수치는 출발점이며, 실제 화면을 보며 조정하는 값이다.
 */
final class Filters {
    static final class Filter {
        final String name;
        final float exposure, contrast, saturation, temperature, tint, fade, vignette, grain;
        final float[] shadow, highlight;
        /** 레트로 효과: 색 번짐, 주사선(브라운관 TV 느낌, VHS만), 부드러움(블러 반경 px), 줄 흔들림. */
        float chroma, scanlines, soften, jitter;
        /** 캠코더 계열: '날짜 스탬프 자동'일 때 스탬프를 붙인다. */
        boolean camcorder;

        Filter(String name, float exposure, float contrast, float saturation, float temperature,
               float tint, float fade, float vignette, float grain, float[] shadow, float[] highlight) {
            this.name = name;
            this.exposure = exposure;
            this.contrast = contrast;
            this.saturation = saturation;
            this.temperature = temperature;
            this.tint = tint;
            this.fade = fade;
            this.vignette = vignette;
            this.grain = grain;
            this.shadow = shadow;
            this.highlight = highlight;
        }

        Filter retro(float chroma, float scanlines, float soften, float jitter) {
            this.chroma = chroma;
            this.scanlines = scanlines;
            this.soften = soften;
            this.jitter = jitter;
            this.camcorder = true;
            return this;
        }
    }

    private static float[] rgb(float r, float g, float b) {
        return new float[]{r, g, b};
    }

    private static final float[] NONE = rgb(0, 0, 0);

    //                         이름          노출   대비   채도  색온도  틴트  페이드 비네팅 그레인  암부 색           명부 색
    static final Filter[] ALL = {
            new Filter("원본",       1.00f, 1.00f, 1.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, NONE, NONE),
            // 음식
            new Filter("맛있게",     1.04f, 1.08f, 1.25f, 0.25f, 0.00f, 0.00f, 0.15f, 0.00f, NONE, rgb(0.03f, 0.015f, 0f)),
            new Filter("따뜻한 오후", 1.03f, 1.00f, 1.08f, 0.45f, 0.05f, 0.03f, 0.10f, 0.00f, NONE, rgb(0.04f, 0.02f, -0.02f)),
            new Filter("카페",       1.02f, 0.94f, 0.92f, 0.20f, 0.00f, 0.06f, 0.20f, 0.02f, rgb(0.02f, 0.01f, 0f), rgb(0.03f, 0.02f, 0f)),
            // 풍경
            new Filter("청량",       1.06f, 1.05f, 1.15f, -0.35f, -0.03f, 0.02f, 0.00f, 0.00f, NONE, rgb(0f, 0.01f, 0.03f)),
            new Filter("골든아워",   1.05f, 1.05f, 1.15f, 0.60f, 0.10f, 0.00f, 0.25f, 0.00f, NONE, rgb(0.06f, 0.03f, -0.03f)),
            new Filter("시네마",     1.00f, 1.12f, 0.95f, 0.05f, 0.00f, 0.00f, 0.30f, 0.00f, rgb(-0.04f, 0.02f, 0.06f), rgb(0.06f, 0.02f, -0.04f)),
            // 캠코더 감성 (날짜 스탬프 자동)
            new Filter("캠코더",     1.06f, 0.95f, 0.85f, -0.15f, 0.08f, 0.05f, 0.15f, 0.03f, rgb(0f, 0.02f, 0.03f), rgb(0.02f, 0.02f, 0f))
                    .retro(0.0015f, 0f, 1.2f, 0f), // 실제 캠코더 녹화본에는 주사선이 없다
            new Filter("VHS",        1.02f, 0.88f, 0.75f, 0.10f, 0.05f, 0.10f, 0.30f, 0.07f, rgb(0.02f, 0f, 0.04f), rgb(0.04f, 0.02f, 0f))
                    .retro(0.004f, 0.07f, 1.6f, 0.0025f), // 주사선은 TV로 틀어 본 느낌(약하게)
            new Filter("Y2K 디카",   1.10f, 1.15f, 1.10f, 0.05f, 0.00f, 0.00f, 0.10f, 0.02f, NONE, rgb(0.03f, 0.03f, 0.02f))
                    .retro(0.001f, 0f, 0.5f, 0f),
            // 공통 감성
            new Filter("필름",       1.00f, 0.92f, 0.90f, 0.15f, 0.00f, 0.08f, 0.20f, 0.05f, rgb(0f, 0.03f, 0.02f), rgb(0.03f, 0.02f, 0f)),
            new Filter("빈티지",     1.00f, 0.90f, 0.60f, 0.30f, 0.00f, 0.12f, 0.35f, 0.06f, rgb(0.03f, 0.01f, 0.04f), rgb(0.05f, 0.03f, 0f)),
            new Filter("흑백",       1.00f, 1.20f, 0.00f, 0.00f, 0.00f, 0.02f, 0.20f, 0.04f, NONE, NONE),
    };

    private Filters() {}
}
