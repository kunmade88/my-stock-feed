package com.max.dualframe;

/**
 * 크롭 좌표 계산.
 *
 * 좌표계는 모두 0..1 정규화, y가 위쪽(GL 텍스처 좌표와 동일).
 * - source: SurfaceTexture 변환 행렬을 적용한 뒤의 영상. 카메라 서비스가 센서 회전을
 *   버퍼 transform에 넣어주므로 기기 기본 방향(폰은 세로)으로 똑바로 선 영상이다.
 * - upright: 촬영 순간 기기 회전(rot, 시계 방향)을 반영해 실제 세상 기준으로 똑바로 선 영상.
 */
final class FrameGeometry {
    static final float ASPECT_LANDSCAPE = 16f / 9f;
    static final float ASPECT_PORTRAIT = 9f / 16f;

    private FrameGeometry() {}

    /** upright 좌표 → source 좌표. */
    static void uprightToSource(int rot, float x, float y, float[] out, int off) {
        float s, t;
        switch (rot) {
            case 90:  s = 1f - y; t = x;      break;
            case 180: s = 1f - x; t = 1f - y; break;
            case 270: s = y;      t = 1f - x; break;
            default:  s = x;      t = y;      break;
        }
        out[off] = s;
        out[off + 1] = t;
    }

    /** upright 영상 안에서 주어진 비율로 가운데 크롭한 영역 {x0, y0, x1, y1}. */
    static float[] centerCrop(int srcW, int srcH, int rot, float aspect) {
        boolean swap = rot == 90 || rot == 270;
        float w = swap ? srcH : srcW;
        float h = swap ? srcW : srcH;
        float cw, ch;
        if (w / h > aspect) {
            ch = h;
            cw = h * aspect;
        } else {
            cw = w;
            ch = w / aspect;
        }
        float x0 = (w - cw) / 2f / w;
        float y0 = (h - ch) / 2f / h;
        return new float[]{x0, y0, 1f - x0, 1f - y0};
    }

    /** 크롭 영역을 화면 전체 사각형(BL, BR, TL, TR 순서)에 매핑하는 source 텍스처 좌표 8개. */
    static float[] cropTexCoords(int srcW, int srcH, int rot, float aspect) {
        float[] c = centerCrop(srcW, srcH, rot, aspect);
        float[] out = new float[8];
        uprightToSource(rot, c[0], c[1], out, 0);
        uprightToSource(rot, c[2], c[1], out, 2);
        uprightToSource(rot, c[0], c[3], out, 4);
        uprightToSource(rot, c[2], c[3], out, 6);
        return out;
    }

    /** 미리보기용 크롭 테두리(BL, BR, TR, TL 순서, line loop)의 source 좌표 8개. */
    static float[] cropOutline(int srcW, int srcH, int rot, float aspect) {
        float[] c = centerCrop(srcW, srcH, rot, aspect);
        float[] out = new float[8];
        uprightToSource(rot, c[0], c[1], out, 0);
        uprightToSource(rot, c[2], c[1], out, 2);
        uprightToSource(rot, c[2], c[3], out, 4);
        uprightToSource(rot, c[0], c[3], out, 6);
        return out;
    }

    /** 크롭 영역의 실제 픽셀 크기 {w, h} (해상도 표시용). */
    static int[] cropPixels(int srcW, int srcH, int rot, float aspect) {
        float[] c = centerCrop(srcW, srcH, rot, aspect);
        boolean swap = rot == 90 || rot == 270;
        float w = swap ? srcH : srcW;
        float h = swap ? srcW : srcH;
        return new int[]{Math.round((c[2] - c[0]) * w), Math.round((c[3] - c[1]) * h)};
    }

    /** source(=화면) 좌표 → upright(=사용자가 보는 방향) 좌표. uprightToSource의 역변환. */
    static void sourceToUpright(int rot, float s, float t, float[] out, int off) {
        float x, y;
        switch (rot) {
            case 90:  x = t;      y = 1f - s; break;
            case 180: x = 1f - s; y = 1f - t; break;
            case 270: x = 1f - t; y = s;      break;
            default:  x = s;      y = t;      break;
        }
        out[off] = x;
        out[off + 1] = y;
    }

    /**
     * '결과 보기' 화면 배치. 16:9 결과와 9:16 결과를 같은 배율로 한 화면에 놓는다.
     * 사용자가 폰을 든 방향(rot) 기준으로 배치하므로 가로로 들면 나란히, 세로로 들면 위아래로 놓인다.
     *
     * 화면은 기기 기본 방향에 고정되어 있고, 화면 좌표와 사용자 좌표의 관계는 source↔upright와 같다.
     *
     * @param topMargin    화면 위쪽에서 비울 비율(상태 표시줄)
     * @param bottomMargin 화면 아래쪽에서 비울 비율(버튼)
     * @return [0] = 16:9 패널, [1] = 9:16 패널. 각각 화면 NDC 좌표 8개(BL, BR, TL, TR, 사용자 기준).
     */
    static float[][] splitLayout(int screenW, int screenH, int rot, float topMargin, float bottomMargin) {
        // 버튼·글자를 피한 화면 영역을 사용자 좌표로 옮긴다.
        float[] a = new float[4];
        sourceToUpright(rot, 0f, bottomMargin, a, 0);
        sourceToUpright(rot, 1f, 1f - topMargin, a, 2);
        boolean swap = rot == 90 || rot == 270;
        float uw = swap ? screenH : screenW;
        float uh = swap ? screenW : screenH;
        float ax0 = Math.min(a[0], a[2]) * uw, ax1 = Math.max(a[0], a[2]) * uw;
        float ay0 = Math.min(a[1], a[3]) * uh, ay1 = Math.max(a[1], a[3]) * uh;
        float aw = ax1 - ax0, ah = ay1 - ay0;
        float gap = 0.03f * Math.min(uw, uh);

        // 기준 크기: 16:9 = 16×9, 9:16 = 9×16 (같은 배율 k)
        float kSide = Math.min((aw - gap) / 25f, ah / 16f);
        float kStack = Math.min(aw / 16f, (ah - gap) / 25f);
        float[][] rects = new float[2][]; // 사용자 픽셀 {x0, y0, x1, y1}
        if (kSide >= kStack) {
            float k = kSide;
            float total = 25f * k + gap;
            float x = ax0 + (aw - total) / 2f;
            float cy = ay0 + ah / 2f;
            rects[0] = new float[]{x, cy - 4.5f * k, x + 16f * k, cy + 4.5f * k};
            x += 16f * k + gap;
            rects[1] = new float[]{x, cy - 8f * k, x + 9f * k, cy + 8f * k};
        } else {
            float k = kStack;
            float total = 25f * k + gap;
            float yTop = ay1 - (ah - total) / 2f;
            float cx = ax0 + aw / 2f;
            rects[0] = new float[]{cx - 8f * k, yTop - 9f * k, cx + 8f * k, yTop};
            float y = yTop - 9f * k - gap;
            rects[1] = new float[]{cx - 4.5f * k, y - 16f * k, cx + 4.5f * k, y};
        }

        float[][] out = new float[2][8];
        float[] p = new float[2];
        for (int i = 0; i < 2; i++) {
            float[] r = rects[i];
            float[][] corners = {{r[0], r[1]}, {r[2], r[1]}, {r[0], r[3]}, {r[2], r[3]}};
            for (int c = 0; c < 4; c++) {
                uprightToSource(rot, corners[c][0] / uw, corners[c][1] / uh, p, 0);
                out[i][c * 2] = p[0] * 2f - 1f;
                out[i][c * 2 + 1] = p[1] * 2f - 1f;
            }
        }
        return out;
    }

    /** BL, BR, TL, TR 순서 8개를 테두리용 BL, BR, TR, TL 순서로 바꾼다. */
    static float[] stripToLoop(float[] q) {
        return new float[]{q[0], q[1], q[2], q[3], q[6], q[7], q[4], q[5]};
    }
}
