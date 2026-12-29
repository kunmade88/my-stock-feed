package com.max.dualframe;

import android.graphics.ColorMatrix;

/**
 * 필터 셰이더(Pipeline)의 색 계산을 ColorMatrix로 옮긴 것. 실시간 미리보기에 쓴다.
 * 노출·색온도·채도·대비·암부/명부 색·페이드는 모두 선형이라 같은 결과(값 범위 자르기만 다름).
 * 비네팅은 미리보기 위에 그리고, 그레인·번짐·주사선은 생략한다.
 */
final class LiveLook {
    private static final float LR = 0.299f, LG = 0.587f, LB = 0.114f;

    private LiveLook() {}

    static ColorMatrix matrix(Filters.Filter f) {
        ColorMatrix m = new ColorMatrix();
        float e = f.exposure;
        m.postConcat(new ColorMatrix(new float[]{e, 0, 0, 0, 0, 0, e, 0, 0, 0, 0, 0, e, 0, 0, 0, 0, 0, 1, 0}));
        m.postConcat(new ColorMatrix(new float[]{
                1, 0, 0, 0, 255 * f.temperature * 0.10f,
                0, 1, 0, 0, 255 * f.tint * 0.05f,
                0, 0, 1, 0, -255 * f.temperature * 0.10f,
                0, 0, 0, 1, 0}));
        ColorMatrix sat = new ColorMatrix();
        float s = f.saturation, is = 1 - s;
        sat.set(new float[]{
                is * LR + s, is * LG, is * LB, 0, 0,
                is * LR, is * LG + s, is * LB, 0, 0,
                is * LR, is * LG, is * LB + s, 0, 0,
                0, 0, 0, 1, 0});
        m.postConcat(sat);
        float k = f.contrast, t = 255 * 0.5f * (1 - k);
        m.postConcat(new ColorMatrix(new float[]{k, 0, 0, 0, t, 0, k, 0, 0, t, 0, 0, k, 0, t, 0, 0, 0, 1, 0}));
        // c += S + (H - S) * luma(c)
        float[] S = f.shadow, H = f.highlight;
        float[] d = {H[0] - S[0], H[1] - S[1], H[2] - S[2]};
        m.postConcat(new ColorMatrix(new float[]{
                1 + d[0] * LR, d[0] * LG, d[0] * LB, 0, 255 * S[0],
                d[1] * LR, 1 + d[1] * LG, d[1] * LB, 0, 255 * S[1],
                d[2] * LR, d[2] * LG, 1 + d[2] * LB, 0, 255 * S[2],
                0, 0, 0, 1, 0}));
        float w = f.fade, iw = 1 - w;
        m.postConcat(new ColorMatrix(new float[]{iw, 0, 0, 0, 255 * w, 0, iw, 0, 0, 255 * w, 0, 0, iw, 0, 255 * w, 0, 0, 0, 1, 0}));
        return m;
    }
}
