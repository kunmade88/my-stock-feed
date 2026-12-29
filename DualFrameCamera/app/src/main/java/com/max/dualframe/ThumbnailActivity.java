package com.max.dualframe;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Toast;

import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 유튜브 썸네일(1280×720) · 쇼츠 표지(1080×1920) 만들기. */
public class ThumbnailActivity extends Activity {
    private static final int REQ_PHOTO = 31;
    private static final int REQ_STICKER = 32;
    static final String[] LOOKS = {"원본", "선명하게", "아주 선명", "흑백"};
    private static final int TAB_BG = 0, TAB_TEXT = 1, TAB_STICKER = 2;

    private Project project;
    private Project.Clip thumb;
    private Project view;          // 미리보기용(비율만 바꾼 가짜 프로젝트)
    private Object selected;
    private int tab = TAB_TEXT;
    private int sourceIndex = -2;  // 배경으로 쓰는 클립 번호, -1: 다른 사진

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Map<String, Bitmap> stickerBitmaps = new HashMap<>();
    private OverlayPreviewView preview;
    private FrameLayout previewBox, tabBox;
    private LinearLayout panel;
    private Bitmap rawFrame;
    private int frameRequest;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        project = Project.current(this);
        if (project.thumb == null) project.thumb = defaultThumb(project);
        thumb = project.thumb;
        if (thumb == null) {
            finish();
            return;
        }
        for (int i = 0; i < project.clips.size(); i++) {
            if (project.clips.get(i).uri.equals(thumb.uri)) sourceIndex = i;
        }
        if (sourceIndex == -2) sourceIndex = -1;
        if (!thumb.texts.isEmpty()) selected = thumb.texts.get(0);

        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.BG);
        root.addView(Ui.topBar(this, "썸네일 만들기", v -> finish(), null, null));
        previewBox = new FrameLayout(this);
        root.addView(previewBox, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 300)));
        preview = new OverlayPreviewView(this);
        previewBox.addView(preview, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        preview.setStickerSource(this::stickerBitmap);
        preview.setListener(new OverlayPreviewView.Listener() {
            @Override
            public void onSelected(Object item) {
                tab = item instanceof Project.Sticker ? TAB_STICKER : TAB_TEXT;
                selected = item;
                render();
            }

            @Override
            public void onChanged(Object item) {
                if (item instanceof Project.Sticker) render();
            }
        });

        tabBox = new FrameLayout(this);
        root.addView(tabBox);
        ScrollView scroll = new ScrollView(this);
        panel = Ui.column(this);
        int pad = Ui.dp(this, 16);
        panel.setPadding(pad, 0, pad, Ui.dp(this, 24));
        scroll.addView(panel);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout bottom = Ui.row(this);
        bottom.setPadding(pad, Ui.dp(this, 10), pad, Ui.dp(this, 14));
        bottom.addView(Ui.bigButton(this, "이미지로 저장", Ui.RED, 0xFFFFFFFF, v -> save()),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 54)));
        root.addView(bottom);
        setContentView(root);
        render();
        loadFrame(true);
    }

    @Override
    protected void onPause() {
        super.onPause();
        project.save(this);
    }

    @Override
    protected void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }

    /** 첫 클립의 1초 장면 + 제목을 큰 노란 글자로. */
    static Project.Clip defaultThumb(Project p) {
        if (p.clips.isEmpty()) return null;
        Project.Clip src = p.clips.get(0);
        Project.Clip t = new Project.Clip();
        t.type = src.type;
        t.uri = src.uri;
        t.sourceUs = src.sourceUs;
        t.trimStartUs = src.type == Project.Clip.VIDEO ? Math.min(src.trimStartUs + 1_000_000, Math.max(0, src.trimEndUs - 1)) : 0;
        t.trimEndUs = t.trimStartUs + 1_000_000;
        Project.TextItem title = new Project.TextItem();
        title.text = p.title == null || p.title.trim().isEmpty() ? "제목을 입력하세요" : p.title.trim();
        title.font = 6;
        title.size = 4;
        title.color = 1;
        title.style = TextOverlay.STYLE_THICK;
        title.typing = false;
        title.y = 0.72f;
        t.texts.add(title);
        p.thumbPortrait = p.portrait;
        return t;
    }

    private Project viewProject() {
        Project v = new Project();
        v.portrait = project.thumbPortrait;
        v.fill = true;
        return v;
    }

    private void render() {
        view = viewProject();
        int w = getResources().getDisplayMetrics().widthPixels;
        int h = project.thumbPortrait ? Ui.dp(this, 380) : Math.round(w * 9f / 16f);
        previewBox.getLayoutParams().height = h;
        previewBox.requestLayout();
        preview.setContent(view, thumb, 0, selected);
        if (rawFrame != null) preview.setFrame(applyLook(rawFrame, project.thumbFilter));

        tabBox.removeAllViews();
        tabBox.addView(Ui.tabs(this, new String[]{"배경", "글자", "스티커"}, tab, i -> {
            tab = i;
            render();
        }));
        panel.removeAllViews();
        if (tab == TAB_BG) renderBackground();
        else if (tab == TAB_TEXT) renderTexts();
        else renderStickers();
    }

    // ---------------- 배경 ----------------

    private void renderBackground() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.label(this, "비율", 15, 0xFFFFFFFF));
        LinearLayout r = Ui.row(this);
        r.addView(Ui.chip(this, "16:9 유튜브", !project.thumbPortrait, v -> { project.thumbPortrait = false; render(); }));
        r.addView(Ui.chip(this, "9:16 쇼츠 표지", project.thumbPortrait, v -> { project.thumbPortrait = true; render(); }));
        card.addView(Ui.scroll(this, r));

        card.addView(Ui.caption(this, "배경 장면"));
        LinearLayout src = Ui.row(this);
        for (int i = 0; i < project.clips.size(); i++) {
            int idx = i;
            src.addView(Ui.chip(this, "클립 " + (i + 1), sourceIndex == i, v -> useClip(idx)));
        }
        src.addView(Ui.addChip(this, "＋ 다른 사진", v -> startActivityForResult(
                MediaHelper.pickIntent(this, true, false, 1), REQ_PHOTO)));
        card.addView(Ui.scroll(this, src));

        if (thumb.type == Project.Clip.VIDEO && thumb.sourceUs > 0) {
            card.addView(Ui.caption(this, "장면 고르기 (막대를 움직여 가장 좋은 순간을 찾으세요)"));
            SeekBar seek = new SeekBar(this);
            seek.setMax((int) (thumb.sourceUs / 100_000));
            seek.setProgress((int) (thumb.trimStartUs / 100_000));
            seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                    if (!fromUser) return;
                    thumb.trimStartUs = p * 100_000L;
                    thumb.trimEndUs = thumb.trimStartUs + 1_000_000;   // 미리보기에서 글자가 흐려지지 않게
                    loadFrame(false);
                }

                @Override public void onStartTrackingTouch(SeekBar s) {}

                @Override
                public void onStopTrackingTouch(SeekBar s) {
                    loadFrame(true);
                }
            });
            card.addView(seek);
        }

        card.addView(Ui.caption(this, "색감"));
        LinearLayout looks = Ui.row(this);
        for (int i = 0; i < LOOKS.length; i++) {
            int li = i;
            looks.addView(Ui.chip(this, LOOKS[i], project.thumbFilter == i, v -> { project.thumbFilter = li; render(); }));
        }
        card.addView(Ui.scroll(this, looks));
        panel.addView(card);
    }

    private void useClip(int index) {
        Project.Clip src = project.clips.get(index);
        thumb.type = src.type;
        thumb.uri = src.uri;
        thumb.sourceUs = src.sourceUs;
        thumb.trimStartUs = src.type == Project.Clip.VIDEO ? src.trimStartUs + src.durationUs() / 2 : 0;
        thumb.trimEndUs = thumb.trimStartUs + 1_000_000;
        sourceIndex = index;
        render();
        loadFrame(true);
    }

    private void loadFrame(boolean exact) {
        int req = ++frameRequest;
        Project.Clip c = thumb;
        long at = c.trimStartUs;
        worker.execute(() -> {
            if (req != frameRequest && !exact) return;
            Bitmap b = MediaHelper.frame(this, c, at, 1280, exact);
            main.post(() -> {
                if (isDestroyed() || b == null) return;
                if (req == frameRequest || exact) {
                    rawFrame = b;
                    preview.setFrame(applyLook(b, project.thumbFilter));
                }
            });
        });
    }

    /** 썸네일 색감: 채도·대비를 올려 작은 화면에서도 눈에 띄게. */
    static Bitmap applyLook(Bitmap src, int look) {
        if (look == 0 || src == null) return src;
        ColorMatrix m = new ColorMatrix();
        if (look == 3) {
            m.setSaturation(0f);
            contrast(m, 1.15f);
        } else {
            m.setSaturation(look == 1 ? 1.3f : 1.6f);
            contrast(m, look == 1 ? 1.1f : 1.22f);
        }
        Bitmap out = Bitmap.createBitmap(src.getWidth(), src.getHeight(), Bitmap.Config.ARGB_8888);
        Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
        p.setColorFilter(new ColorMatrixColorFilter(m));
        new Canvas(out).drawBitmap(src, 0, 0, p);
        return out;
    }

    private static void contrast(ColorMatrix m, float c) {
        float t = (1f - c) * 128f;
        m.postConcat(new ColorMatrix(new float[]{
                c, 0, 0, 0, t,
                0, c, 0, 0, t,
                0, 0, c, 0, t,
                0, 0, 0, 1, 0}));
    }

    // ---------------- 글자 ----------------

    private void renderTexts() {
        LinearLayout list = Ui.row(this);
        list.addView(Ui.addChip(this, "＋ 글자 추가", v -> {
            Project.TextItem t = new Project.TextItem();
            Project.TextItem last = thumb.texts.isEmpty() ? null : thumb.texts.get(thumb.texts.size() - 1);
            t.font = last != null ? last.font : 6;
            t.size = 3;
            t.color = 0;
            t.style = TextOverlay.STYLE_THICK;
            t.typing = false;
            t.text = "";
            t.y = last != null ? Math.max(0.12f, last.y - 0.2f) : 0.5f;
            thumb.texts.add(t);
            selected = t;
            render();
        }));
        for (int i = 0; i < thumb.texts.size(); i++) {
            Project.TextItem t = thumb.texts.get(i);
            String name = t.text == null || t.text.trim().isEmpty() ? "빈 글자" : t.text.trim().replace('\n', ' ');
            if (name.length() > 8) name = name.substring(0, 8) + "…";
            list.addView(Ui.chip(this, name, t == selected, v -> { selected = t; render(); }));
        }
        panel.addView(Ui.scroll(this, list));
        if (!(selected instanceof Project.TextItem) || !thumb.texts.contains(selected)) {
            panel.addView(Ui.hint(this, "썸네일 글자는 짧고 크게! 두세 단어가 가장 잘 보입니다. 줄바꿈으로 두 줄도 됩니다."));
            return;
        }
        Project.TextItem t = (Project.TextItem) selected;
        LinearLayout card = Ui.card(this);
        EditText edit = Ui.edit(this, "예) 부산 3만원 여행", t.text);
        edit.setTypeface(VlogFonts.get(getAssets(), t.font));
        edit.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { t.text = s.toString(); preview.invalidate(); }
        });
        card.addView(edit);
        TextStyleUi.addControls(this, card, TextStyleUi.of(t), true, preview::invalidate, this::render);
        card.addView(Ui.slider(this, "크기 조정", 230, Math.round(t.scale * 100) - 40, (v, user) -> {
            t.scale = (v + 40) / 100f;
            preview.invalidate();
        }, v -> (v + 40) + "%"));
        LinearLayout actions = Ui.row(this);
        actions.addView(Ui.chip(this, "삭제", false, v -> {
            thumb.texts.remove(t);
            selected = null;
            render();
        }));
        actions.setPadding(0, Ui.dp(this, 10), 0, 0);
        card.addView(actions);
        panel.addView(card);
    }

    // ---------------- 스티커 ----------------

    private void renderStickers() {
        LinearLayout card = Ui.card(this);
        LinearLayout add = Ui.row(this);
        add.addView(Ui.addChip(this, "＋ 사진에서", v -> startActivityForResult(
                MediaHelper.pickIntent(this, true, false, 1), REQ_STICKER)));
        add.addView(Ui.addChip(this, "＋ 클립보드 붙여넣기", v -> worker.execute(() -> {
            Uri u = MediaHelper.stickerFromClipboard(this);
            main.post(() -> {
                if (u == null) Toast.makeText(this, "클립보드에 이미지가 없습니다", Toast.LENGTH_SHORT).show();
                else addSticker(u);
            });
        })));
        card.addView(Ui.scroll(this, add));
        card.addView(Ui.hint(this, "갤러리에서 인물·음식을 길게 눌러 '복사'해 붙여넣으면, 배경 없는 인물을 크게 얹은 썸네일을 만들 수 있어요."));
        LinearLayout builtin = Ui.row(this);
        for (String[] b : BuiltinStickers.ALL) {
            builtin.addView(Ui.chip(this, b[1], false, v -> {
                addSticker(BuiltinStickers.uri(b[0]));
                thumb.stickers.get(thumb.stickers.size() - 1).scale = 0.3f;
                preview.invalidate();
            }));
        }
        card.addView(Ui.scroll(this, builtin));
        for (int i = 0; i < thumb.stickers.size(); i++) {
            Project.Sticker s = thumb.stickers.get(i);
            if (s != selected) continue;
            card.addView(Ui.slider(this, "크기", 140, Math.round(s.scale * 100) - 5, (v, user) -> {
                s.scale = (v + 5) / 100f;
                preview.invalidate();
            }, v -> (v + 5) + "%"));
            LinearLayout actions = Ui.row(this);
            actions.addView(Ui.chip(this, "삭제", false, v -> {
                thumb.stickers.remove(s);
                selected = null;
                render();
            }));
            card.addView(actions);
        }
        if (!thumb.stickers.isEmpty()) {
            LinearLayout list = Ui.row(this);
            for (int i = 0; i < thumb.stickers.size(); i++) {
                Project.Sticker s = thumb.stickers.get(i);
                list.addView(Ui.chip(this, "스티커 " + (i + 1), s == selected, v -> { selected = s; render(); }));
            }
            card.addView(Ui.scroll(this, list));
        }
        panel.addView(card);
    }

    private void addSticker(Uri u) {
        Project.Sticker s = new Project.Sticker();
        s.uri = u;
        s.scale = 0.5f;
        s.x = 0.75f;
        s.y = 0.55f;
        thumb.stickers.add(s);
        selected = s;
        render();
    }

    private Bitmap stickerBitmap(Project.Sticker s) {
        String key = s.uri.toString();
        if (stickerBitmaps.containsKey(key)) return stickerBitmaps.get(key);
        stickerBitmaps.put(key, null);
        worker.execute(() -> {
            Bitmap b = MediaHelper.decode(this, s.uri, 1024);
            main.post(() -> {
                stickerBitmaps.put(key, b);
                preview.invalidate();
            });
        });
        return null;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        List<Uri> uris = MediaHelper.resultUris(data);
        if (uris.isEmpty()) return;
        Uri u = uris.get(0);
        if (requestCode == REQ_PHOTO) {
            MediaHelper.persist(this, u);
            thumb.type = Project.Clip.PHOTO;
            thumb.uri = u;
            thumb.trimStartUs = 0;
            sourceIndex = -1;
            render();
            loadFrame(true);
        } else if (requestCode == REQ_STICKER) {
            worker.execute(() -> {
                Uri saved = MediaHelper.saveSticker(this, u);
                main.post(() -> {
                    if (saved != null) addSticker(saved);
                });
            });
        }
    }

    // ---------------- 저장 ----------------

    private void save() {
        project.save(this);
        Toast.makeText(this, "저장 중…", Toast.LENGTH_SHORT).show();
        boolean portrait = project.thumbPortrait;
        int look = project.thumbFilter;
        Project.Clip snapshot;
        try {
            snapshot = Project.clipFromJson(Project.clipToJson(thumb));
        } catch (Exception e) {
            return;
        }
        worker.execute(() -> {
            String msg;
            try {
                Bitmap out = renderFinal(snapshot, portrait, look);
                String name = "Thumb_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".jpg";
                ContentValues v = new ContentValues();
                v.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                v.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/DualFrame");
                Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                if (uri == null) throw new IllegalStateException("insert failed");
                try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                    out.compress(Bitmap.CompressFormat.JPEG, 95, os);
                }
                msg = "Pictures/DualFrame 에 저장했습니다 (" + out.getWidth() + "×" + out.getHeight() + ")";
            } catch (Exception e) {
                msg = "저장 실패: " + e.getMessage();
            }
            String m = msg;
            main.post(() -> Toast.makeText(this, m, Toast.LENGTH_LONG).show());
        });
    }

    /** 미리보기(OverlayPreviewView)와 같은 배치 규칙으로 고해상도로 그린다. */
    private Bitmap renderFinal(Project.Clip c, boolean portrait, int look) {
        int w = portrait ? 1080 : 1280, h = portrait ? 1920 : 720;
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        canvas.drawColor(0xFF000000);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        Bitmap frame = applyLook(MediaHelper.frame(this, c, c.trimStartUs, 2048, true), look);
        if (frame != null) {
            float s = Math.max(w / (float) frame.getWidth(), h / (float) frame.getHeight());
            float dw = frame.getWidth() * s, dh = frame.getHeight() * s;
            canvas.drawBitmap(frame, null, new RectF((w - dw) / 2, (h - dh) / 2, (w + dw) / 2, (h + dh) / 2), paint);
        }
        RectF area = new RectF(0, 0, w, h);
        float shortSide = Math.min(w, h);
        for (Project.Sticker s : c.stickers) {
            Bitmap b = MediaHelper.decode(this, s.uri, 2048);
            if (b == null) continue;
            float sw = s.scale * shortSide, sh = sw * b.getHeight() / b.getWidth();
            canvas.drawBitmap(b, null, OverlayPreviewView.place(area, s.x, s.y, sw, sh), paint);
        }
        TextOverlay overlay = new TextOverlay();
        for (Project.TextItem t : c.texts) {
            if (t.text == null || t.text.trim().isEmpty()) continue;
            float size = t.sizeFrac() * shortSide;
            Typeface tf = VlogFonts.get(getAssets(), t.font);
            Bitmap b = overlay.render(t.text.trim(), tf, size, Math.round(w * 0.88f), t.color, t.style,
                    VlogFonts.pencil(t.font));
            if (b == null) continue;
            canvas.drawBitmap(b, null, OverlayPreviewView.place(area, t.x, t.y, b.getWidth(), b.getHeight()), paint);
        }
        return out;
    }

}
