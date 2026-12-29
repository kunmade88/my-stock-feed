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
        LinearLayout bar = Ui.topBar(this, "클립 " + (index + 1) + " · " + (clip.type == Project.Clip.PHOTO ? "사진" : "영상"),
                v -> finish(), "▶ 재생", v -> toggleLive());
        playToggle = (TextView) bar.getChildAt(bar.getChildCount() - 1);
        root.addView(bar);

        preview = new OverlayPreviewView(this);
        int h = project.portrait ? Ui.dp(this, 320) : Math.round(getResources().getDisplayMetrics().widthPixels * 9f / 16f);
        root.addView(preview, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h));
        live = new LivePreview(this);
        live.setVisibility(View.GONE);
        root.addView(live);
        preview.setStickerSource(this::stickerBitmap);
        preview.setLook(Filters.ALL[Math.max(0, Math.min(Filters.ALL.length - 1, project.filter))]);
        preview.setListener(new OverlayPreviewView.Listener() {
            @Override
            public void onSelected(Object item) {
                tab = item instanceof Project.Sticker ? TAB_STICKER : TAB_TEXT;
                select(item);
            }

            @Override
            public void onChanged(Object item) {
                if (item instanceof Project.Sticker) renderPanel();
            }
        });

        int pad = Ui.dp(this, 16);
        timeRow = Ui.row(this);
        timeRow.setPadding(pad, Ui.dp(this, 4), pad, 0);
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
        timeRow.addView(timeSeek, Ui.weight(1));
        timeLabel = Ui.label(this, "", 12, Ui.MUTED);
        timeLabel.setMinWidth(Ui.dp(this, 44));
        timeRow.addView(timeLabel);
        root.addView(timeRow);

        tabBox = new android.widget.FrameLayout(this);
        root.addView(tabBox);
        ScrollView scroll = new ScrollView(this);
        panel = Ui.column(this);
        panel.setPadding(pad, 0, pad, Ui.dp(this, 32));
        scroll.addView(panel);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        if (!clip.texts.isEmpty()) selected = clip.texts.get(0);
        renderPanel();
        updateTimeSeek();
        updatePreview(true);
    }

    // ---------------- 실시간 재생 ----------------
    private LivePreview live;
    private TextView playToggle;
    private LinearLayout timeRow;
    private final Runnable liveRefresh = () -> {
        if (live != null && live.getVisibility() == View.VISIBLE) live.refresh(PreviewLauncher.singleClip(project, index));
    };

    /** 편집 화면(끌어서 배치) ↔ 실시간 재생(필터·자막 효과·음악·효과음 포함) 전환. */
    private void toggleLive() {
        boolean on = live.getVisibility() != View.VISIBLE;
        if (on) {
            preview.setVisibility(View.GONE);
            timeRow.setVisibility(View.GONE);
            live.setVisibility(View.VISIBLE);
            live.refresh(PreviewLauncher.singleClip(project, index));
            live.seekTo(previewUs);
            live.play();
            playToggle.setText("✎ 편집");
        } else {
            live.pause();
            live.setVisibility(View.GONE);
            preview.setVisibility(View.VISIBLE);
            timeRow.setVisibility(View.VISIBLE);
            playToggle.setText("▶ 재생");
            updatePreview(true);
        }
    }

    /** 무언가 고쳤을 때: 편집 미리보기를 다시 그리고, 재생 중이면 실시간 재생에도 곧바로 반영. */
    private void edited() {
        preview.invalidate();
        main.removeCallbacks(liveRefresh);
        main.postDelayed(liveRefresh, 120);
    }

    private static final int TAB_TRIM = 0, TAB_TEXT = 1, TAB_STICKER = 2, TAB_TRANSITION = 3, TAB_SFX = 4;
    private int tab = TAB_TEXT;
    private android.widget.FrameLayout tabBox;
    private LinearLayout panel;

    private void renderPanel() {
        if (live != null) edited();
        String[] names = {clip.type == Project.Clip.PHOTO ? "길이" : "자르기", "글자", "스티커", "전환", "효과음"};
        tabBox.removeAllViews();
        tabBox.addView(Ui.tabs(this, names, tab, i -> {
            tab = i;
            renderPanel();
        }));
        panel.removeAllViews();
        switch (tab) {
            case TAB_TRIM: renderTrim(); break;
            case TAB_TEXT: renderTexts(); break;
            case TAB_STICKER: renderStickers(); break;
            case TAB_TRANSITION: renderTransition(); break;
            default: renderSfx(); break;
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (project != null) project.save(this);
        if (live != null) live.pause();
    }

    @Override
    protected void onDestroy() {
        if (live != null) live.release();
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
                edited();
            });
        });
        return null;
    }

    // ---------------- 자르기 / 길이 ----------------

    private void renderTrim() {
        LinearLayout trimBox = Ui.card(this);
        panel.addView(trimBox);
        if (clip.type == Project.Clip.VIDEO) {
            trimBox.addView(Ui.label(this, "원본 " + Ui.seconds(clip.sourceUs) + " 중 쓸 부분", 13, Ui.MUTED));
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
            trimBox.addView(Ui.label(this, "사진을 보여줄 시간", 13, Ui.MUTED));
            trimBox.addView(Ui.slider(this, "길이", 90, (int) (clip.photoUs / STEP_US) - 10, (v, user) -> {
                clip.photoUs = (v + 10) * STEP_US;
                updateTimeSeek();
            }, v -> Ui.seconds((v + 10) * STEP_US)));
            LinearLayout r = Ui.row(this);
            r.addView(Ui.chip(this, clip.kenBurns ? "천천히 확대 켬" : "천천히 확대 끔", clip.kenBurns, v -> {
                clip.kenBurns = !clip.kenBurns;
                renderPanel();
            }));
            trimBox.addView(Ui.scroll(this, r));
        }
    }

    private void renderTransition() {
        LinearLayout transitionBox = Ui.card(this);
        panel.addView(transitionBox);
        transitionBox.addView(Ui.label(this, index == 0 ? "첫 클립은 전환 없이 시작합니다"
                : "앞 클립에서 이 클립으로 넘어갈 때", 13, Ui.MUTED));
        if (index == 0) return;
        LinearLayout r = Ui.row(this);
        for (int i = 0; i < Project.TRANSITIONS.length; i++) {
            int t = i;
            r.addView(Ui.chip(this, Project.TRANSITIONS[i], clip.transition == i, v -> {
                clip.transition = t;
                renderPanel();
            }));
        }
        transitionBox.addView(Ui.scroll(this, r));
    }

    // ---------------- 글자 / 스티커 목록 ----------------

    /**
     * 자막: 직전 자막의 모양·위치를 이어받고, 직전 자막이 사라지는 시각에 나타나게 자동으로 맞춘다.
     * (직전 자막이 '끝까지'였다면 지금 미리보기 위치, 없으면 2.5초 뒤에 사라지게 바꾼다.)
     */
    private void addCaption() {
        Project.TextItem t = new Project.TextItem();
        Project.TextItem last = null;
        for (Project.TextItem x : clip.texts) {
            if (x.kind != 0) continue;
            if (last == null || x.startUs >= last.startUs) last = x;
        }
        long d = clip.durationUs();
        t.text = "";
        t.kind = 0;
        if (last != null) {
            t.font = last.font;
            t.size = last.size;
            t.scale = last.scale;
            t.color = last.color;
            t.style = last.style;
            t.typing = last.typing;
            t.x = last.x;
            t.y = last.y;
            if (last.endUs < 0) {
                long end = previewUs > last.startUs + 500_000 ? previewUs : last.startUs + 2_500_000;
                last.endUs = Math.min(end, Math.max(last.startUs + 300_000, d - 300_000));
            }
            t.startUs = Math.min(last.endUs, Math.max(0, d - 300_000));
        } else {
            t.startUs = Math.min(previewUs, Math.max(0, d - 500_000));
            t.y = 0.85f;
        }
        clip.texts.add(t);
        previewUs = Math.min(t.startUs + 100_000, d - 1);
        timeSeek.setProgress((int) (previewUs / STEP_US));
        select(t);
        updatePreview(true);
    }

    /** 설명 글: 영상 속 무언가를 소개하는 메모(기본 포스트잇 + 손글씨). */
    private void addNote() {
        Project.TextItem t = new Project.TextItem();
        t.kind = 1;
        t.text = "";
        t.font = 9;
        t.size = 1;
        t.color = 0;
        t.style = TextOverlay.STYLE_POSTIT;
        t.typing = false;
        t.x = 0.3f;
        t.y = 0.3f;
        t.startUs = Math.min(previewUs, Math.max(0, clip.durationUs() - 500_000));
        clip.texts.add(t);
        select(t);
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
        renderPanel();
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
        renderPanel();
        preview.setContent(project, clip, previewUs, selected);
    }

    private void renderTexts() {
        LinearLayout list = Ui.row(this);
        list.addView(Ui.addChip(this, "＋ 자막", v -> addCaption()));
        list.addView(Ui.addChip(this, "＋ 설명 글", v -> addNote()));
        for (int i = 0; i < clip.texts.size(); i++) {
            Project.TextItem t = clip.texts.get(i);
            String name = t.text == null || t.text.trim().isEmpty() ? "빈 글자" : t.text.trim().replace('\n', ' ');
            if (name.length() > 8) name = name.substring(0, 8) + "…";
            list.addView(Ui.chip(this, (t.kind == 1 ? "📝 " : "💬 ") + name, t == selected, v -> select(t)));
        }
        panel.addView(Ui.scroll(this, list));
        if (selected instanceof Project.TextItem && clip.texts.contains(selected)) {
            renderTextEditor((Project.TextItem) selected);
        } else {
            panel.addView(Ui.hint(this, clip.texts.isEmpty() ? "'자막'은 아래쪽에 차례로 나오는 글(다음 자막은 앞 자막이 사라질 때 자동으로 나타남), '설명 글'은 영상 속 무언가를 소개하는 메모입니다. 손가락으로 끌어 옮기세요."
                    : "고칠 글자를 위에서 고르거나 미리보기에서 누르세요."));
        }
    }

    private void renderStickers() {
        LinearLayout card = Ui.card(this);
        LinearLayout add = Ui.row(this);
        add.addView(Ui.addChip(this, "＋ 사진에서", v -> startActivityForResult(
                MediaHelper.pickIntent(this, true, false, 1), REQ_STICKER)));
        add.addView(Ui.addChip(this, "＋ 클립보드 붙여넣기", v -> pasteSticker()));
        card.addView(Ui.scroll(this, add));
        card.addView(Ui.hint(this, "갤럭시 갤러리에서 사진 속 대상을 길게 눌러 '복사' → 여기서 '붙여넣기'하면 배경 없는 스티커가 됩니다."));
        card.addView(Ui.caption(this, "기본 스티커 (화살표·표시)"));
        LinearLayout builtin = Ui.row(this);
        for (String[] b : BuiltinStickers.ALL) {
            builtin.addView(Ui.chip(this, b[1], false, v -> {
                addSticker(BuiltinStickers.uri(b[0]));
                Project.Sticker st = clip.stickers.get(clip.stickers.size() - 1);
                st.scale = b[0].startsWith("arrow") || b[0].equals("underline") ? 0.35f : 0.22f;
                st.x = 0.5f;
                st.y = 0.5f;
                edited();
            }));
        }
        card.addView(Ui.scroll(this, builtin));
        if (!clip.stickers.isEmpty()) {
            LinearLayout list = Ui.row(this);
            for (int i = 0; i < clip.stickers.size(); i++) {
                Project.Sticker st = clip.stickers.get(i);
                list.addView(Ui.chip(this, "스티커 " + (i + 1), st == selected, v -> select(st)));
            }
            card.addView(Ui.scroll(this, list));
        }
        panel.addView(card);
        if (selected instanceof Project.Sticker && clip.stickers.contains(selected)) {
            renderStickerEditor((Project.Sticker) selected);
        }
    }

    private void renderSfx() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.label(this, "미리보기 막대의 지금 위치(" + Ui.seconds(previewUs) + ")에 넣습니다", 13, Ui.MUTED));
        LinearLayout sfxRow = Ui.row(this);
        for (String[] sx : BUILTIN_SFX) {
            sfxRow.addView(Ui.chip(this, sx[0], false, v -> addSfx(Uri.parse(sx[1]), sx[0])));
        }
        sfxRow.addView(Ui.addChip(this, "＋ 내 파일", v -> startActivityForResult(
                MediaHelper.pickAudioIntent(), REQ_SFX_FILE)));
        card.addView(Ui.scroll(this, sfxRow));
        card.addView(Ui.hint(this, "넣은 효과음의 위치 조정·삭제는 편집 첫 화면의 '음악' 탭에서 할 수 있어요."));
        panel.addView(card);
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
                edited();
            }
        });

        card.addView(edit);

        if (t.kind == 1) {
            card.addView(Ui.caption(this, "모양"));
            LinearLayout presets = Ui.row(this);
            Object[][] looks = {{"포스트잇", TextOverlay.STYLE_POSTIT, 9}, {"말풍선", TextOverlay.STYLE_BUBBLE, 8},
                    {"연필 메모", TextOverlay.STYLE_POSTIT, VlogFonts.PENCIL}, {"박스", TextOverlay.STYLE_BOX, 7},
                    {"테두리", TextOverlay.STYLE_THICK, 6}};
            for (Object[] l : looks) {
                int st = (Integer) l[1], font = (Integer) l[2];
                presets.addView(Ui.chip(this, (String) l[0], t.style == st && t.font == font, v -> {
                    t.style = st;
                    t.font = font;
                    renderPanel();
                    edited();
                }));
            }
            card.addView(Ui.scroll(this, presets));
            card.addView(Ui.hint(this, "화살표·동그라미 같은 표시는 '스티커' 탭에서 넣을 수 있어요."));
        }
        TextStyleUi.addControls(this, card, TextStyleUi.of(t), true, this::edited, this::renderPanel);
        card.addView(Ui.slider(this, "크기 조정", 230, Math.round(t.scale * 100) - 40, (v, user) -> {
            t.scale = (v + 40) / 100f;
            edited();
        }, v -> (v + 40) + "%"));

        card.addView(Ui.caption(this, "위치 · 효과"));
        LinearLayout pos = Ui.row(this);
        String[] posNames = {"위", "가운데", "아래"};
        float[] posY = {0.13f, 0.5f, 0.87f};
        for (int i = 0; i < 3; i++) {
            float y = posY[i];
            pos.addView(Ui.chip(this, posNames[i], Math.abs(t.y - y) < 0.02f && Math.abs(t.x - 0.5f) < 0.02f, v -> {
                t.y = y;
                t.x = 0.5f;
                renderPanel();
                edited();
            }));
        }
        pos.addView(Ui.chip(this, "타자 효과", t.typing, v -> {
            t.typing = !t.typing;
            renderPanel();
        }));
        card.addView(Ui.scroll(this, pos));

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
        panel.addView(card);
    }

    private void renderStickerEditor(Project.Sticker s) {
        LinearLayout card = card();
        card.addView(Ui.slider(this, "크기", 140, Math.round(s.scale * 100) - 5, (v, user) -> {
            s.scale = (v + 5) / 100f;
            edited();
        }, v -> (v + 5) + "%"));
        addTiming(card, () -> s.startUs, v -> s.startUs = v, () -> s.endUs, v -> s.endUs = v);
        LinearLayout actions = Ui.row(this);
        actions.addView(Ui.chip(this, "삭제", false, v -> {
            clip.stickers.remove(s);
            select(null);
        }));
        card.addView(Ui.scroll(this, actions));
        panel.addView(card);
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
        return Ui.card(this);
    }

    private TextView small(String text) {
        return Ui.caption(this, text);
    }

}
