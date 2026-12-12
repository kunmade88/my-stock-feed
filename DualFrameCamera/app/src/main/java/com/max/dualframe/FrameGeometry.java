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
}
