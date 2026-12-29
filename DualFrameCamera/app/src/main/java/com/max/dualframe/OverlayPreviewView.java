package com.max.dualframe;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 클립 편집 미리보기: 장면 한 컷 위에 글자·스티커를 결과 영상과 같은 비율로 그린다.
 * 끌어서 위치를 옮기고, 두 손가락으로 스티커 크기를 바꾼다.
 */
final class OverlayPreviewView extends View {
    interface Listener {
        void onSelected(Object item);

        void onChanged(Object item);
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextOverlay textOverlay = new TextOverlay();
    private final LinkedHashMap<String, Bitmap> textCache = new LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Bitmap> e) {
            return size() > 16;
        }
    };
    private final Map<Object, RectF> hitRects = new HashMap<>();
    private final ScaleGestureDetector scaleDetector;

    private Project project;
    private Project.Clip clip;
    private long timeUs;
    private Bitmap frame;
    private Object selected;
    private Listener listener;
    private StickerSource stickers;

    private Object dragging;
    private float lastX, lastY;

    interface StickerSource {
        /** 미리보기용 스티커 비트맵(아직 없으면 null을 돌려주고 나중에 invalidate). */
        Bitmap get(Project.Sticker s);
    }

    OverlayPreviewView(Context c) {
        super(c);
        outline.setStyle(Paint.Style.STROKE);
        outline.setStrokeWidth(Ui.dp(c, 2));
        outline.setColor(Ui.ACCENT);
        scaleDetector = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector d) {
                if (selected instanceof Project.Sticker) {
                    Project.Sticker s = (Project.Sticker) selected;
                    s.scale = Math.max(0.05f, Math.min(1.5f, s.scale * d.getScaleFactor()));
                    if (listener != null) listener.onChanged(s);
                    invalidate();
                }
                return true;
            }
        });
    }

    void setListener(Listener l) {
        listener = l;
    }

    void setStickerSource(StickerSource s) {
        stickers = s;
    }

    void setFrame(Bitmap b) {
        frame = b;
        invalidate();
    }

    void setContent(Project p, Project.Clip c, long t, Object sel) {
        project = p;
        clip = c;
        timeUs = t;
        selected = sel;
        invalidate();
    }

    /** 결과 영상 영역(뷰 안 가운데, 출력 비율). */
    private RectF outRect() {
        float aspect = project != null && project.portrait ? 9f / 16f : 16f / 9f;
        float w = getWidth(), h = getHeight();
        float rw = w, rh = w / aspect;
        if (rh > h) {
            rh = h;
            rw = h * aspect;
        }
        float l = (w - rw) / 2f, t = (h - rh) / 2f;
        return new RectF(l, t, l + rw, t + rh);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.drawColor(0xFF000000);
        if (project == null || clip == null) return;
        RectF out = outRect();
        canvas.save();
        canvas.clipRect(out);
        if (frame != null) {
            float fw = frame.getWidth(), fh = frame.getHeight();
            float s = project.fill ? Math.max(out.width() / fw, out.height() / fh)
                    : Math.min(out.width() / fw, out.height() / fh);
            float dw = fw * s, dh = fh * s;
            RectF dst = new RectF(out.centerX() - dw / 2, out.centerY() - dh / 2, out.centerX() + dw / 2,
                    out.centerY() + dh / 2);
            canvas.drawBitmap(frame, null, dst, paint);
        }
        if (project.letterbox) {
            float visibleH = project.portrait ? out.width() * 1.25f : out.width() / 2.39f;
            float bar = Math.max(0, (out.height() - visibleH) / 2);
            Paint p = new Paint();
            p.setColor(0xFF000000);
            canvas.drawRect(out.left, out.top, out.right, out.top + bar, p);
            canvas.drawRect(out.left, out.bottom - bar, out.right, out.bottom, p);
        }
        hitRects.clear();
        float shortSide = Math.min(out.width(), out.height());
        for (Project.Sticker s : clip.stickers) {
            boolean visible = timeUs >= s.startUs && timeUs < clip.stickerEnd(s);
            if (!visible && s != selected) continue;
            Bitmap b = stickers == null ? null : stickers.get(s);
            float w = s.scale * shortSide;
            float h = b == null ? w : w * b.getHeight() / b.getWidth();
            RectF r = place(out, s.x, s.y, w, h);
            paint.setAlpha(visible ? 255 : 110);
            if (b != null) canvas.drawBitmap(b, null, r, paint);
            else canvas.drawRect(r, outline);
            paint.setAlpha(255);
            hitRects.put(s, r);
            if (s == selected) canvas.drawRect(r, outline);
        }
        for (Project.TextItem t : clip.texts) {
            boolean visible = timeUs >= t.startUs && timeUs < clip.textEnd(t);
            if ((!visible && t != selected) || t.text == null || t.text.trim().isEmpty()) continue;
            float size = Project.TEXT_SIZES[Math.max(0, Math.min(Project.TEXT_SIZES.length - 1, t.size))] * shortSide;
            int maxW = Math.max(1, Math.round(out.width() * 0.88f));
            String key = t.font + "|" + size + "|" + t.color + "|" + t.style + "|" + maxW + "|" + t.text;
            Bitmap b = textCache.get(key);
            if (b == null) {
                b = textOverlay.render(t.text.trim(), VlogFonts.get(getContext().getAssets(), t.font), size, maxW,
                        t.color, t.style);
                if (b == null) continue;
                textCache.put(key, b);
            }
            RectF r = place(out, t.x, t.y, b.getWidth(), b.getHeight());
            paint.setAlpha(visible ? 255 : 110);
            canvas.drawBitmap(b, null, r, paint);
            paint.setAlpha(255);
            hitRects.put(t, r);
            if (t == selected) canvas.drawRect(r, outline);
        }
        canvas.restore();
    }

    /** 내보내기와 같은 규칙: 가운데 (x, y), 화면 밖으로 나가지 않게. */
    static RectF place(RectF out, float x, float y, float w, float h) {
        float cx = out.left + x * out.width(), cy = out.top + y * out.height();
        if (w < out.width()) cx = Math.max(out.left + w / 2, Math.min(out.right - w / 2, cx));
        if (h < out.height()) cy = Math.max(out.top + h / 2, Math.min(out.bottom - h / 2, cy));
        return new RectF(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (project == null) return false;
        scaleDetector.onTouchEvent(e);
        RectF out = outRect();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                dragging = null;
                // 위에 그려진 것(글자)부터 찾는다.
                Object hit = null;
                for (Project.TextItem t : clip.texts) {
                    RectF r = hitRects.get(t);
                    if (r != null && r.contains(e.getX(), e.getY())) hit = t;
                }
                if (hit == null) {
                    for (Project.Sticker s : clip.stickers) {
                        RectF r = hitRects.get(s);
                        if (r != null && r.contains(e.getX(), e.getY())) hit = s;
                    }
                }
                if (hit != null) {
                    dragging = hit;
                    if (hit != selected) {
                        selected = hit;
                        if (listener != null) listener.onSelected(hit);
                    }
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                lastX = e.getX();
                lastY = e.getY();
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (dragging != null && e.getPointerCount() == 1 && !scaleDetector.isInProgress()) {
                    float dx = (e.getX() - lastX) / out.width(), dy = (e.getY() - lastY) / out.height();
                    if (dragging instanceof Project.TextItem) {
                        Project.TextItem t = (Project.TextItem) dragging;
                        t.x = clamp01(t.x + dx);
                        t.y = clamp01(t.y + dy);
                    } else {
                        Project.Sticker s = (Project.Sticker) dragging;
                        s.x = clamp01(s.x + dx);
                        s.y = clamp01(s.y + dy);
                    }
                    invalidate();
                }
                lastX = e.getX();
                lastY = e.getY();
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (dragging != null && listener != null) listener.onChanged(dragging);
                dragging = null;
                return true;
            default:
                return true;
        }
    }

    private static float clamp01(float v) {
        return Math.max(0f, Math.min(1f, v));
    }

}
