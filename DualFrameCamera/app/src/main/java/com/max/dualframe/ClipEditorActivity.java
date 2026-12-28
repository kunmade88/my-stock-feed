package com.max.dualframe;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 클립 하나 편집: 자르기, 장면 전환, 글자 여러 개, 스티커, 효과음. */
public class ClipEditorActivity extends Activity {
    static final String EXTRA_INDEX = "index";
    private static final int REQ_STICKER = 21;
    private static final int REQ_SFX_FILE = 22;
    private static final long STEP_US = 100_000;   // 슬라이더 한 칸 = 0.1초
    static final String[][] BUILTIN_SFX = {
            {"타자기", "asset:///sfx/typewriter.wav"},
            {"벨(띵)", "asset:///sfx/bell.wav"},
            {"휙", "asset:///sfx/whoosh.wav"},
            {"팝", "asset:///sfx/pop.wav"},
            {"셔터", "asset:///sfx/shutter.wav"},
    };

    private Project project;
    private Project.Clip clip;
    private int index;
    private long previewUs;       // 클립 안의 시각
    private Object selected;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Map<String, Bitmap> stickerBitmaps = new HashMap<>();
    private OverlayPreviewView preview;
    private LinearLayout trimBox, transitionBox, itemsBox, editorBox;
    private SeekBar timeSeek;
    private TextView timeLabel;
    private int frameRequest;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        project = Project.current(this);
        index = getIntent().getIntExtra(EXTRA_INDEX, 0);
        if (index < 0 || index >= project.clips.size()) {
            finish();
            return;
        }
        clip = project.clips.get(index);

        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.BG);

        LinearLayout top = Ui.row(this);
        int pad = Ui.dp(this, 12);
        top.setPadding(pad, pad, pad, Ui.dp(this, 4));
        TextView back = Ui.label(this, "← 완료", 16, Ui.ACCENT);
        back.setPadding(0, 0, pad, 0);
        back.setOnClickListener(v -> finish());
        top.addView(back);
        top.addView(Ui.label(this, "클립 " + (index + 1) + " 편집 · " + (clip.type == Project.Clip.PHOTO ? "사진" : "영상"),
                18, Color.WHITE), Ui.weight(1));
        TextView play = Ui.label(this, "▶ 이 클립 보기", 14, Color.WHITE);
        play.setOnClickListener(v -> PreviewLauncher.start(this, project, index, 0));
        top.addView(play);
        root.addView(top);

        preview = new OverlayPreviewView(this);
        int h = project.portrait ? Ui.dp(this, 340) : Math.round(getResources().getDisplayMetrics().widthPixels * 9f / 16f);
        root.addView(preview, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h));
        preview.setStickerSource(this::stickerBitmap);
        preview.setListener(new OverlayPreviewView.Listener() {
            @Override
            public void onSelected(Object item) {
                select(item);
            }

            @Override
            public void onChanged(Object item) {
                if (item instanceof Project.Sticker) renderEditor();
            }
        });

        LinearLayout timeRow = Ui.row(this);
        timeRow.setPadding(pad, 0, pad, 0);
        timeLabel = Ui.label(this, "", 12, 0xFFCCCCCC);
        timeLabel.setMinWidth(Ui.dp(this, 56));
        timeSeek = new SeekBar(this);
        timeSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (!fromUser) return;
                previewUs = p * STEP_US;
                updatePreview(false);
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {}

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                updatePreview(true);
            }
        });
        timeRow.addView(Ui.label(this, "미리보기", 12, 0xFFAAAAAA));
        timeRow.addView(timeSeek, Ui.weight(1));
        timeRow.addView(timeLabel);
        root.addView(timeRow);

        ScrollView scroll = new ScrollView(this);
        LinearLayout body = Ui.column(this);
        body.setPadding(pad, 0, pad, Ui.dp(this, 40));
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        trimBox = Ui.column(this);
        body.addView(trimBox);
        transitionBox = Ui.column(this);
        body.addView(transitionBox);

        body.addView(Ui.header(this, "글자 · 스티커 (미리보기에서 끌어서 옮기기, 두 손가락으로 스티커 크기)"));
        LinearLayout addRow = Ui.row(this);
        addRow.addView(Ui.chip(this, "+ 글자", false, v -> addText()));
        addRow.addView(Ui.chip(this, "+ 스티커(사진)", false, v -> startActivityForResult(
                MediaHelper.pickIntent(this, true, false, 1), REQ_STICKER)));
        addRow.addView(Ui.chip(this, "+ 클립보드 붙여넣기", false, v -> pasteSticker()));
        body.addView(Ui.scroll(this, addRow));
        TextView hint = Ui.label(this, "갤럭시 갤러리에서 사진 속 대상을 길게 눌러 '복사'하거나 '이미지로 저장'한 뒤 "
                + "붙여넣기/스티커로 넣으면 배경 없는 스티커가 됩니다.", 12, 0xFF888888);
        hint.setPadding(0, Ui.dp(this, 4), 0, 0);
        body.addView(hint);
        itemsBox = Ui.row(this);
        body.addView(Ui.scroll(this, itemsBox));
        editorBox = Ui.column(this);
        body.addView(editorBox);

        body.addView(Ui.header(this, "효과음 (지금 미리보기 시각에 넣기)"));
        LinearLayout sfxRow = Ui.row(this);
        for (String[] s : BUILTIN_SFX) {
            sfxRow.addView(Ui.chip(this, "+ " + s[0], false, v -> addSfx(Uri.parse(s[1]), s[0])));
        }
        sfxRow.addView(Ui.chip(this, "+ 내 파일", false, v -> startActivityForResult(
                MediaHelper.pickAudioIntent(), REQ_SFX_FILE)));
        body.addView(Ui.scroll(this, sfxRow));

        if (!clip.texts.isEmpty()) selected = clip.texts.get(0);
        renderTrim();
        renderTransition();
        renderItems();
        renderEditor();
        updateTimeSeek();
        updatePreview(true);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (project != null) project.save(this);
    }

    @Override
    protected void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }

    // ---------------- 미리보기 ----------------

    private void updateTimeSeek() {
        long d = clip.durationUs();
        timeSeek.setMax((int) Math.max(1, (d - 1) / STEP_US));
        previewUs = Math.max(0, Math.min(previewUs, d - 1));
        timeSeek.setProgress((int) (previewUs / STEP_US));
    }

    private void updatePreview(boolean exact) {
        timeLabel.setText(Ui.seconds(previewUs));
        preview.setContent(project, clip, previewUs, selected);
        int req = ++frameRequest;
        long at = clip.trimStartUs + previewUs;
        boolean needFrame = clip.type == Project.Clip.VIDEO || preview.getTag() == null;
        if (!needFrame) return;
        worker.execute(() -> {
            if (req != frameRequest && !exact) return;
            Bitmap b = MediaHelper.frame(this, clip, at, 960, exact);
            main.post(() -> {
                if (isDestroyed() || b == null) return;
                if (req == frameRequest || exact) {
                    preview.setFrame(b);
                    preview.setTag(Boolean.TRUE);
                }
            });
        });
    }

    private Bitmap stickerBitmap(Project.Sticker s) {
        String key = s.uri.toString();
        if (stickerBitmaps.containsKey(key)) return stickerBitmaps.get(key);
        stickerBitmaps.put(key, null);
        worker.execute(() -> {
            Bitmap b = MediaHelper.decode(this, s.uri, 512);
            main.post(() -> {
                stickerBitmaps.put(key, b);
                preview.invalidate();
            });
        });
        return null;
    }

    // ---------------- 자르기 / 길이 ----------------

    private void renderTrim() {
        trimBox.removeAllViews();
        if (clip.type == Project.Clip.VIDEO) {
            trimBox.addView(Ui.header(this, "자르기 (원본 " + Ui.seconds(clip.sourceUs) + ")"));
            int max = (int) (clip.sourceUs / STEP_US);
            TextView len = Ui.label(this, "", 13, Ui.ACCENT);
            Runnable showLen = () -> len.setText("남는 길이 " + Ui.seconds(clip.durationUs()));
            LinearLayout start = Ui.slider(this, "시작", max, (int) (clip.trimStartUs / STEP_US), (v, user) -> {
                long s = Math.min(v * STEP_US, clip.trimEndUs - 500_000);
                clip.trimStartUs = Math.max(0, s);
                showLen.run();
                previewUs = 0;
                updateTimeSeek();
                updatePreview(!user);
            }, v -> Ui.seconds(v * STEP_US));
            LinearLayout end = Ui.slider(this, "끝", max, (int) (clip.trimEndUs / STEP_US), (v, user) -> {
                long e = Math.max(v * STEP_US, clip.trimStartUs + 500_000);
                clip.trimEndUs = Math.min(clip.sourceUs, e);
                showLen.run();
                previewUs = clip.durationUs() - 1;
                updateTimeSeek();
                updatePreview(!user);
            }, v -> Ui.seconds(v * STEP_US));
            trimBox.addView(start);
            trimBox.addView(end);
            showLen.run();
            trimBox.addView(len);
        } else {
            trimBox.addView(Ui.header(this, "사진 보여줄 시간"));
            trimBox.addView(Ui.slider(this, "길이", 90, (int) (clip.photoUs / STEP_US) - 10, (v, user) -> {
                clip.photoUs = (v + 10) * STEP_US;
                updateTimeSeek();
            }, v -> Ui.seconds((v + 10) * STEP_US)));
            LinearLayout r = Ui.row(this);
            r.addView(Ui.chip(this, clip.kenBurns ? "천천히 확대 켬" : "천천히 확대 끔", clip.kenBurns, v -> {
                clip.kenBurns = !clip.kenBurns;
                renderTrim();
            }));
            trimBox.addView(Ui.scroll(this, r));
        }
    }

    private void renderTransition() {
        transitionBox.removeAllViews();
        transitionBox.addView(Ui.header(this, index == 0 ? "장면 전환 (첫 클립은 전환 없이 시작)"
                : "장면 전환 (앞 클립에서 이 클립으로 넘어올 때)"));
        if (index == 0) return;
        LinearLayout r = Ui.row(this);
        for (int i = 0; i < Project.TRANSITIONS.length; i++) {
            int t = i;
            r.addView(Ui.chip(this, Project.TRANSITIONS[i], clip.transition == i, v -> {
                clip.transition = t;
                renderTransition();
            }));
        }
        transitionBox.addView(Ui.scroll(this, r));
    }

    // ---------------- 글자 / 스티커 목록 ----------------

    private void addText() {
        Project.TextItem t = new Project.TextItem();
        // 직전 글자의 모양을 이어받으면 여러 줄 자막을 빨리 넣을 수 있다.
        Project.TextItem last = clip.texts.isEmpty() ? null : clip.texts.get(clip.texts.size() - 1);
        if (last != null) {
            t.font = last.font;
            t.size = last.size;
            t.color = last.color;
            t.style = last.style;
            t.typing = last.typing;
        }
        t.text = "";
        t.startUs = Math.min(previewUs, Math.max(0, clip.durationUs() - 500_000));
        t.y = clip.texts.isEmpty() ? 0.85f : Math.max(0.1f, (last != null ? last.y : 0.85f) - 0.12f);
        clip.texts.add(t);
        select(t);
        renderItems();
    }

    private void pasteSticker() {
        worker.execute(() -> {
            Uri u = MediaHelper.stickerFromClipboard(this);
            main.post(() -> {
                if (u == null) {
                    Toast.makeText(this, "클립보드에 이미지가 없습니다. 갤러리에서 대상을 길게 눌러 '복사'해 주세요.",
                            Toast.LENGTH_LONG).show();
                } else {
                    addSticker(u);
                }
            });
        });
    }

    private void addSticker(Uri u) {
        Project.Sticker s = new Project.Sticker();
        s.uri = u;
        s.startUs = Math.min(previewUs, Math.max(0, clip.durationUs() - 500_000));
        clip.stickers.add(s);
        select(s);
        renderItems();
    }

    private void addSfx(Uri uri, String name) {
        Project.Sfx s = new Project.Sfx();
        s.uri = uri;
        s.name = name;
        s.atUs = project.clipStartUs(index) + previewUs;
        project.sfx.add(s);
        Toast.makeText(this, "'" + name + "' 효과음을 " + Ui.clock(s.atUs) + " 위치에 넣었습니다(메인 화면에서 조정)",
                Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        java.util.List<Uri> uris = MediaHelper.resultUris(data);
        if (uris.isEmpty()) return;
        Uri u = uris.get(0);
        if (requestCode == REQ_STICKER) {
            worker.execute(() -> {
                Uri saved = MediaHelper.saveSticker(this, u);
                main.post(() -> {
                    if (saved == null) Toast.makeText(this, "이미지를 읽지 못했습니다", Toast.LENGTH_SHORT).show();
                    else addSticker(saved);
                });
            });
        } else if (requestCode == REQ_SFX_FILE) {
            MediaHelper.persist(this, u);
            addSfx(u, MediaHelper.displayName(this, u));
        }
    }

    private void select(Object item) {
        selected = item;
        renderItems();
        renderEditor();
        preview.setContent(project, clip, previewUs, selected);
    }

    private void renderItems() {
        itemsBox.removeAllViews();
        for (int i = 0; i < clip.texts.size(); i++) {
            Project.TextItem t = clip.texts.get(i);
            String name = t.text == null || t.text.trim().isEmpty() ? "(빈 글자)" : t.text.trim();
            if (name.length() > 10) name = name.substring(0, 10) + "…";
            itemsBox.addView(Ui.chip(this, "글 " + (i + 1) + ": " + name, t == selected, v -> select(t)));
        }
        for (int i = 0; i < clip.stickers.size(); i++) {
            Project.Sticker s = clip.stickers.get(i);
            itemsBox.addView(Ui.chip(this, "스티커 " + (i + 1), s == selected, v -> select(s)));
        }
    }

    // ---------------- 선택한 항목 편집 ----------------

    private void renderEditor() {
        editorBox.removeAllViews();
        if (selected instanceof Project.TextItem && clip.texts.contains(selected)) {
            renderTextEditor((Project.TextItem) selected);
        } else if (selected instanceof Project.Sticker && clip.stickers.contains(selected)) {
            renderStickerEditor((Project.Sticker) selected);
        }
    }

    private void renderTextEditor(Project.TextItem t) {
        LinearLayout card = card();
        EditText edit = Ui.edit(this, "글자를 입력하세요 (한글·영문)", t.text);
        edit.setTypeface(VlogFonts.get(getAssets(), t.font));
        edit.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override
            public void afterTextChanged(Editable s) {
                t.text = s.toString();
                t.ai = false;
                preview.invalidate();
            }
        });
        edit.setOnFocusChangeListener((v, has) -> {
            if (!has) renderItems();
        });
        card.addView(edit);

        card.addView(small("글꼴"));
        LinearLayout fonts = Ui.row(this);
        for (int i = 0; i < VlogFonts.count(); i++) {
            int f = i;
            TextView chip = Ui.chip(this, VlogFonts.NAMES[i], t.font == i, v -> {
                t.font = f;
                renderEditor();
                preview.invalidate();
            });
            chip.setTypeface(VlogFonts.get(getAssets(), i));
            fonts.addView(chip);
        }
        card.addView(Ui.scroll(this, fonts));

        card.addView(small("크기 · 위치"));
        LinearLayout sizes = Ui.row(this);
        for (int i = 0; i < Project.TEXT_SIZE_NAMES.length; i++) {
            int s = i;
            sizes.addView(Ui.chip(this, Project.TEXT_SIZE_NAMES[i], t.size == i, v -> {
                t.size = s;
                renderEditor();
                preview.invalidate();
            }));
        }
        String[] posNames = {"위", "가운데", "아래"};
        float[] posY = {0.13f, 0.5f, 0.87f};
        for (int i = 0; i < 3; i++) {
            float y = posY[i];
            sizes.addView(Ui.chip(this, posNames[i], Math.abs(t.y - y) < 0.02f && Math.abs(t.x - 0.5f) < 0.02f, v -> {
                t.y = y;
                t.x = 0.5f;
                renderEditor();
                preview.invalidate();
            }));
        }
        card.addView(Ui.scroll(this, sizes));

        card.addView(small("색상"));
        LinearLayout colors = Ui.row(this);
        for (int i = 0; i < TextOverlay.COLORS.length; i++) {
            int col = i;
            colors.addView(Ui.swatch(this, TextOverlay.COLORS[i], t.color == i, v -> {
                t.color = col;
                renderEditor();
                preview.invalidate();
            }));
        }
        card.addView(Ui.scroll(this, colors));

        card.addView(small("배경"));
        LinearLayout styles = Ui.row(this);
        for (int i = 0; i < TextOverlay.STYLE_NAMES.length; i++) {
            int st = i;
            styles.addView(Ui.chip(this, TextOverlay.STYLE_NAMES[i], t.style == i, v -> {
                t.style = st;
                renderEditor();
                preview.invalidate();
            }));
        }
        styles.addView(Ui.chip(this, t.typing ? "타이핑 효과 켬" : "타이핑 효과 끔", t.typing, v -> {
            t.typing = !t.typing;
            renderEditor();
        }));
        card.addView(Ui.scroll(this, styles));

        addTiming(card, () -> t.startUs, v -> t.startUs = v, () -> t.endUs, v -> t.endUs = v);

        LinearLayout actions = Ui.row(this);
        actions.addView(Ui.chip(this, "복제", false, v -> {
            Project.TextItem c = t.copy();
            c.y = Math.max(0.05f, t.y - 0.12f);
            c.ai = false;
            clip.texts.add(c);
            select(c);
        }));
        actions.addView(Ui.chip(this, "삭제", false, v -> {
            clip.texts.remove(t);
            select(clip.texts.isEmpty() ? null : clip.texts.get(clip.texts.size() - 1));
        }));
        card.addView(Ui.scroll(this, actions));
        editorBox.addView(card);
    }

    private void renderStickerEditor(Project.Sticker s) {
        LinearLayout card = card();
        card.addView(Ui.slider(this, "크기", 140, Math.round(s.scale * 100) - 5, (v, user) -> {
            s.scale = (v + 5) / 100f;
            preview.invalidate();
        }, v -> (v + 5) + "%"));
        addTiming(card, () -> s.startUs, v -> s.startUs = v, () -> s.endUs, v -> s.endUs = v);
        LinearLayout actions = Ui.row(this);
        actions.addView(Ui.chip(this, "삭제", false, v -> {
            clip.stickers.remove(s);
            select(null);
        }));
        card.addView(Ui.scroll(this, actions));
        editorBox.addView(card);
    }

    interface LongGet {
        long get();
    }

    interface LongSet {
        void set(long v);
    }

    /** 표시 시간(시작~끝). 끝을 맨 오른쪽으로 두면 '클립 끝까지'. */
    private void addTiming(LinearLayout card, LongGet start, LongSet setStart, LongGet end, LongSet setEnd) {
        long d = clip.durationUs();
        int max = (int) (d / STEP_US);
        card.addView(small("보이는 시간 (클립 안에서)"));
        card.addView(Ui.slider(this, "나타남", max, (int) (start.get() / STEP_US), (v, user) -> {
            long e = end.get() < 0 ? d : end.get();
            setStart.set(Math.min(v * STEP_US, Math.max(0, e - 300_000)));
            previewUs = Math.min(start.get() + 200_000, d - 1);
            timeSeek.setProgress((int) (previewUs / STEP_US));
            updatePreview(!user);
        }, v -> Ui.seconds(v * STEP_US)));
        card.addView(Ui.slider(this, "사라짐", max, end.get() < 0 ? max : (int) (end.get() / STEP_US), (v, user) -> {
            long e = v * STEP_US;
            setEnd.set(v >= max ? -1 : Math.max(e, start.get() + 300_000));
            previewUs = Math.max(0, Math.min((end.get() < 0 ? d : end.get()) - 200_000, d - 1));
            timeSeek.setProgress((int) (previewUs / STEP_US));
            updatePreview(!user);
        }, v -> v >= max ? "끝까지" : Ui.seconds(v * STEP_US)));
    }

    private LinearLayout card() {
        LinearLayout card = Ui.column(this);
        card.setBackgroundColor(Ui.CARD);
        int p = Ui.dp(this, 10);
        card.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 8);
        card.setLayoutParams(lp);
        return card;
    }

    private TextView small(String text) {
        TextView t = Ui.label(this, text, 12, 0xFF999999);
        t.setGravity(Gravity.START);
        t.setPadding(0, Ui.dp(this, 8), 0, 0);
        return t;
    }

}
