package com.max.dualframe;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Outline;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 브이로그 편집 메인: 클립 줄, AI 자동편집, 탭(스타일·제목·음악·썸네일), 미리보기·내보내기. */
public class EditorActivity extends Activity {
    private static final int REQ_MEDIA = 10;
    private static final int REQ_BGM = 11;
    private static final int REQ_SFX = 12;
    private static final int REQ_PREVIEW = 13;
    private static final String PREF_KEY = "anthropic_api_key";
    private static final int TAB_STYLE = 0, TAB_TITLE = 1, TAB_MUSIC = 2, TAB_THUMB = 3;

    private Project project;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final Map<String, Bitmap> thumbs = new HashMap<>();

    private LinearLayout clipStrip, panel;
    private FrameLayout tabBox;
    private int tab = TAB_STYLE;
    private TextView summary, exportButton, progressText;
    private ProgressBar progressBar;
    private View progressBox;
    private VlogExporter exporter;
    private LivePreview live;
    private String undoJson;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        project = Project.current(this);
        int pad = Ui.dp(this, 16);

        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.BG);
        root.addView(Ui.topBar(this, "브이로그 만들기", v -> finish(), "✨ AI 편집", v -> startAi()));
        live = new LivePreview(this);
        root.addView(live);

        // 클립 줄
        clipStrip = Ui.row(this);
        clipStrip.setPadding(pad, 0, pad, 0);
        android.widget.HorizontalScrollView strip = Ui.scroll(this, clipStrip);
        root.addView(strip);
        summary = Ui.label(this, "", 11, Ui.MUTED);
        summary.setPadding(pad, Ui.dp(this, 4), pad, Ui.dp(this, 2));
        root.addView(summary);


        tabBox = new FrameLayout(this);
        tabBox.setPadding(Ui.dp(this, 2), 0, 0, 0);
        root.addView(tabBox);
        View line = new View(this);
        line.setBackgroundColor(0xFF2A2A2E);
        root.addView(line, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));

        ScrollView scroll = new ScrollView(this);
        panel = Ui.column(this);
        panel.setPadding(pad, Ui.dp(this, 2), pad, Ui.dp(this, 24));
        scroll.addView(panel);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout progress = Ui.column(this);
        progress.setPadding(pad, Ui.dp(this, 6), pad, 0);
        progress.setVisibility(View.GONE);
        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progress.addView(progressBar);
        progressText = Ui.label(this, "", 13, Color.WHITE);
        progress.addView(progressText);
        progressBox = progress;
        root.addView(progress);

        LinearLayout bottom = Ui.row(this);
        bottom.setPadding(pad, Ui.dp(this, 10), pad, Ui.dp(this, 14));
        TextView previewButton = Ui.bigButton(this, "정밀 미리보기", Ui.CARD2, Color.WHITE, v -> {
            if (exporter == null) PreviewLauncher.start(this, project, -1, REQ_PREVIEW);
        });
        bottom.addView(previewButton, new LinearLayout.LayoutParams(0, Ui.dp(this, 54), 1f));
        exportButton = Ui.bigButton(this, "내보내기", Ui.RED, Color.WHITE, v -> {
            if (exporter != null) exporter.cancel();
            else startExport();
        });
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(0, Ui.dp(this, 54), 1f);
        elp.setMarginStart(Ui.dp(this, 10));
        bottom.addView(exportButton, elp);
        root.addView(bottom);

        setContentView(root);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        renderAll();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (project != null) {
            project = Project.current(this);
            renderAll();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        project.save(this);
        live.pause();
    }

    @Override
    protected void onDestroy() {
        live.release();
        if (exporter != null) exporter.cancel();
        loader.shutdownNow();
        super.onDestroy();
    }

    private void renderAll() {
        renderClips();
        renderPanel();
    }

    /** 위쪽 실시간 미리보기에 지금 편집 내용을 반영. */
    private void refreshLive() {
        if (live != null) live.refresh(project);
    }

    private void renderPanel() {
        tabBox.removeAllViews();
        tabBox.addView(Ui.tabs(this, new String[]{"스타일", "제목", "음악", "썸네일"}, tab, i -> {
            tab = i;
            renderPanel();
        }));
        panel.removeAllViews();
        refreshLive();
        switch (tab) {
            case TAB_STYLE: renderStyle(); break;
            case TAB_TITLE: renderTitle(); break;
            case TAB_MUSIC: renderAudio(); break;
            default: renderThumbTab(); break;
        }
    }

    // ---------------- 클립 줄 ----------------

    private void renderClips() {
        clipStrip.removeAllViews();
        refreshLive();
        long total = project.totalUs();
        summary.setText(project.clips.isEmpty()
                ? "＋를 눌러 영상·사진을 여러 개 골라 보세요. 촬영 순서대로 정렬됩니다."
                : "클립 " + project.clips.size() + "개 · 총 " + Ui.clock(total) + "   (누르면 편집, 길게 누르면 순서·삭제)");
        int size = Ui.dp(this, 72);
        for (int i = 0; i < project.clips.size(); i++) {
            Project.Clip c = project.clips.get(i);
            int index = i;
            FrameLayout card = new FrameLayout(this);
            card.setBackground(Ui.rounded(this, Ui.CARD, 12));
            card.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), Ui.dp(EditorActivity.this, 12));
                }
            });
            card.setClipToOutline(true);
            ImageView thumb = new ImageView(this);
            thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
            card.addView(thumb, new FrameLayout.LayoutParams(size, size));
            loadThumb(c, thumb);

            TextView num = Ui.label(this, String.valueOf(i + 1), 11, Color.WHITE);
            num.setBackground(Ui.rounded(this, 0xAA000000, 8));
            num.setPadding(Ui.dp(this, 6), Ui.dp(this, 1), Ui.dp(this, 6), Ui.dp(this, 1));
            FrameLayout.LayoutParams nlp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
            nlp.setMargins(Ui.dp(this, 5), Ui.dp(this, 5), 0, 0);
            card.addView(num, nlp);

            StringBuilder badge = new StringBuilder(c.type == Project.Clip.PHOTO ? "사진 " : "");
            badge.append(Ui.seconds(c.durationUs()));
            if (!c.texts.isEmpty()) badge.append(" · 글").append(c.texts.size());
            TextView dur = Ui.label(this, badge.toString(), 10, Color.WHITE);
            dur.setBackground(Ui.rounded(this, 0xAA000000, 6));
            dur.setPadding(Ui.dp(this, 5), Ui.dp(this, 1), Ui.dp(this, 5), Ui.dp(this, 1));
            FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.END);
            dlp.setMargins(0, 0, Ui.dp(this, 5), Ui.dp(this, 5));
            card.addView(dur, dlp);

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
            lp.setMarginEnd(Ui.dp(this, 8));
            card.setOnClickListener(v -> {
                project.save(this);
                startActivity(new Intent(this, ClipEditorActivity.class).putExtra(ClipEditorActivity.EXTRA_INDEX, index));
            });
            card.setOnLongClickListener(v -> {
                clipMenu(index);
                return true;
            });
            clipStrip.addView(card, lp);
        }
        TextView add = Ui.label(this, "＋\n추가", 15, Ui.ACCENT);
        add.setGravity(Gravity.CENTER);
        android.graphics.drawable.GradientDrawable d = Ui.rounded(this, Color.TRANSPARENT, 12);
        d.setStroke(Ui.dp(this, 1.5f), 0xFF48484A, Ui.dp(this, 6), Ui.dp(this, 4));
        add.setBackground(d);
        add.setOnClickListener(v -> startActivityForResult(MediaHelper.pickIntent(this, true, true, 100), REQ_MEDIA));
        clipStrip.addView(add, new LinearLayout.LayoutParams(size, size));
    }

    private void clipMenu(int index) {
        String[] items = {"앞으로 옮기기", "뒤로 옮기기", "복제", "삭제"};
        new AlertDialog.Builder(this).setTitle("클립 " + (index + 1)).setItems(items, (d, w) -> {
            if (w == 0) move(index, -1);
            else if (w == 1) move(index, 1);
            else if (w == 2) {
                try {
                    project.clips.add(index + 1, Project.clipFromJson(Project.clipToJson(project.clips.get(index))));
                } catch (Exception ignored) {
                }
                project.save(this);
                renderClips();
            } else {
                project.clips.remove(index);
                project.save(this);
                renderClips();
            }
        }).show();
    }

    private TextView smallButton(String text, View.OnClickListener l) {
        TextView t = Ui.label(this, text, 15, Color.WHITE);
        t.setGravity(Gravity.CENTER);
        t.setOnClickListener(l);
        t.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(this, 40), Ui.dp(this, 32)));
        return t;
    }

    private void loadThumb(Project.Clip c, ImageView view) {
        String key = c.uri.toString() + "@" + c.trimStartUs;
        Bitmap cached = thumbs.get(key);
        if (cached != null) {
            view.setImageBitmap(cached);
            return;
        }
        loader.execute(() -> {
            long at = c.type == Project.Clip.VIDEO ? c.trimStartUs + Math.min(1_000_000, c.durationUs() / 2) : 0;
            Bitmap b = MediaHelper.frame(this, c, at, 240, false);
            main.post(() -> {
                if (b == null || isDestroyed()) return;
                thumbs.put(key, b);
                view.setImageBitmap(b);
            });
        });
    }

    private void move(int index, int delta) {
        int to = index + delta;
        if (to < 0 || to >= project.clips.size()) return;
        project.clips.add(to, project.clips.remove(index));
        project.save(this);
        renderClips();
    }

    // ---------------- 스타일 탭 ----------------

    private void renderStyle() {
        LinearLayout ratio = Ui.card(this);
        ratio.addView(Ui.label(this, "화면 비율", 15, Color.WHITE));
        LinearLayout r = Ui.row(this);
        r.addView(Ui.chip(this, "16:9 유튜브", !project.portrait, v -> { project.portrait = false; renderPanel(); }));
        r.addView(Ui.chip(this, "9:16 쇼츠·릴스", project.portrait, v -> { project.portrait = true; renderPanel(); }));
        ratio.addView(Ui.scroll(this, r));
        LinearLayout r2 = Ui.row(this);
        r2.addView(Ui.chip(this, "꽉 채우기", project.fill, v -> { project.fill = true; renderPanel(); }));
        r2.addView(Ui.chip(this, "여백 맞추기", !project.fill, v -> { project.fill = false; renderPanel(); }));
        ratio.addView(Ui.scroll(this, r2));
        panel.addView(ratio);

        LinearLayout filter = Ui.card(this);
        filter.addView(Ui.label(this, "필터", 15, Color.WHITE));
        LinearLayout f = Ui.row(this);
        for (int i = 0; i < Filters.ALL.length; i++) {
            int fi = i;
            f.addView(Ui.chip(this, Filters.ALL[i].name, project.filter == i, v -> { project.filter = fi; renderPanel(); }));
        }
        filter.addView(Ui.scroll(this, f));
        panel.addView(filter);

        LinearLayout cine = Ui.card(this);
        cine.addView(Ui.label(this, "🎬 영화처럼", 15, Color.WHITE));
        LinearLayout c = Ui.row(this);
        c.addView(Ui.chip(this, "한 번에 적용", false, v -> applyCinematic()));
        c.addView(Ui.chip(this, "위아래 검은 띠", project.letterbox, v -> {
            project.letterbox = !project.letterbox;
            renderPanel();
        }));
        cine.addView(Ui.scroll(this, c));
        cine.addView(Ui.hint(this, "'한 번에 적용' = 검은 띠 + 시네마 필터 + 디졸브 전환 + 사진 천천히 확대"));
        panel.addView(cine);

        LinearLayout tr = Ui.card(this);
        tr.addView(Ui.label(this, "장면 전환 (모든 클립에 적용)", 15, Color.WHITE));
        LinearLayout t = Ui.row(this);
        for (int i = 0; i < Project.TRANSITIONS.length; i++) {
            int ti = i;
            t.addView(Ui.chip(this, Project.TRANSITIONS[i], false, v -> {
                for (int k = 1; k < project.clips.size(); k++) project.clips.get(k).transition = ti;
                renderClips();
                Toast.makeText(this, "모든 클립에 '" + Project.TRANSITIONS[ti] + "' 전환을 적용했습니다", Toast.LENGTH_SHORT).show();
            }));
        }
        tr.addView(Ui.scroll(this, t));
        tr.addView(Ui.hint(this, "클립마다 다르게 하려면 클립을 눌러 '전환' 탭에서 고르세요."));
        panel.addView(tr);

        TextView reset = Ui.label(this, "새 프로젝트로 시작", 13, 0xFFE57373);
        reset.setPadding(0, Ui.dp(this, 20), 0, 0);
        reset.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setMessage("지금 편집 중인 내용을 모두 지울까요? (원본 영상·사진은 지워지지 않습니다)")
                .setPositiveButton("지우기", (d, w) -> {
                    Project.replaceCurrent(this, new Project());
                    project = Project.current(this);
                    renderAll();
                })
                .setNegativeButton("취소", null)
                .show());
        panel.addView(reset);
    }

    private void applyCinematic() {
        project.letterbox = true;
        for (int i = 0; i < Filters.ALL.length; i++) if ("시네마".equals(Filters.ALL[i].name)) project.filter = i;
        for (int k = 0; k < project.clips.size(); k++) {
            Project.Clip c = project.clips.get(k);
            c.transition = k == 0 ? Project.TR_NONE : Project.TR_DISSOLVE;
            if (c.type == Project.Clip.PHOTO) c.kenBurns = true;
        }
        if (project.titleFont < 2) project.titleFont = 4;
        project.titleTyping = false;
        renderAll();
        Toast.makeText(this, "시네마틱 설정을 적용했습니다", Toast.LENGTH_SHORT).show();
    }

    // ---------------- 제목 탭 ----------------

    private void renderTitle() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.label(this, "영상 처음 4초, 화면 가운데에 나옵니다", 13, Ui.MUTED));
        EditText e = Ui.edit(this, "예) 부산 당일치기 · Busan Day Trip", project.title);
        e.setTypeface(VlogFonts.get(getAssets(), project.titleFont));
        e.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { project.title = s.toString(); refreshLive(); }
        });
        card.addView(e);
        TextStyleUi.addControls(this, card, new TextStyleUi.Target() {
            public int font() { return project.titleFont; }
            public void font(int v) { project.titleFont = v; }
            public int size() { return 0; }
            public void size(int v) {}
            public int color() { return project.titleColor; }
            public void color(int v) { project.titleColor = v; }
            public int style() { return project.titleStyle; }
            public void style(int v) { project.titleStyle = v; }
        }, false, () -> {}, this::renderPanel);
        card.addView(Ui.caption(this, "효과"));
        LinearLayout fx = Ui.row(this);
        fx.addView(Ui.chip(this, "타자 효과", project.titleTyping, v -> {
            project.titleTyping = !project.titleTyping;
            renderPanel();
        }));
        card.addView(Ui.scroll(this, fx));
        panel.addView(card);
        panel.addView(Ui.hint(this, "장면마다 자막은 클립을 눌러 '글자' 탭에서 넣을 수 있어요."));
    }

    // ---------------- 음악 탭 ----------------

    private void renderAudio() {
        LinearLayout bgm = Ui.card(this);
        bgm.addView(Ui.label(this, "배경음악", 15, Color.WHITE));
        LinearLayout r = Ui.row(this);
        if (project.bgm == null) {
            r.addView(Ui.addChip(this, "＋ 음악 파일 선택", v -> startActivityForResult(MediaHelper.pickAudioIntent(), REQ_BGM)));
        } else {
            r.addView(Ui.chip(this, "♪ " + shorten(project.bgmName, 18), true,
                    v -> startActivityForResult(MediaHelper.pickAudioIntent(), REQ_BGM)));
            r.addView(Ui.chip(this, "빼기", false, v -> { project.bgm = null; project.bgmName = null; renderPanel(); }));
        }
        bgm.addView(Ui.scroll(this, r));
        bgm.addView(Ui.slider(this, "음악", 100, Math.round(project.bgmVolume * 100),
                (v, u) -> { project.bgmVolume = v / 100f; refreshLive(); }, v -> v + "%"));
        bgm.addView(Ui.slider(this, "원본 소리", 100, Math.round(project.originalVolume * 100),
                (v, u) -> { project.originalVolume = v / 100f; refreshLive(); }, v -> v + "%"));
        bgm.addView(Ui.hint(this, "영상 길이에 맞춰 반복되고, 처음과 끝은 자연스럽게 커지고 줄어듭니다. "
                + "무료 음악은 유튜브 오디오 보관함 등에서 받으세요."));
        panel.addView(bgm);

        LinearLayout sfxCard = Ui.card(this);
        sfxCard.addView(Ui.label(this, "효과음", 15, Color.WHITE));
        LinearLayout add = Ui.row(this);
        for (String[] s : ClipEditorActivity.BUILTIN_SFX) {
            add.addView(Ui.chip(this, s[0], false, v -> addSfx(Uri.parse(s[1]), s[0])));
        }
        add.addView(Ui.addChip(this, "＋ 내 파일", v -> startActivityForResult(MediaHelper.pickAudioIntent(), REQ_SFX)));
        sfxCard.addView(Ui.scroll(this, add));
        long total = Math.max(1, project.totalUs());
        List<Project.Sfx> list = new ArrayList<>(project.sfx);
        list.sort((a, b) -> Long.compare(a.atUs, b.atUs));
        for (Project.Sfx s : list) {
            LinearLayout row = Ui.row(this);
            LinearLayout slider = Ui.slider(this, shorten(s.name, 8), (int) (total / 100_000),
                    (int) (Math.min(s.atUs, total) / 100_000), (v, u) -> { s.atUs = v * 100_000L; if (!u) refreshLive(); }, v -> Ui.clock(v * 100_000L));
            row.addView(slider, Ui.weight(1));
            row.addView(smallButton("✕", v -> { project.sfx.remove(s); renderPanel(); }));
            sfxCard.addView(row);
        }
        sfxCard.addView(Ui.hint(this, list.isEmpty() ? "장면에 딱 맞추려면 클립 편집의 '효과음' 탭에서 넣으세요."
                : "막대를 움직여 나오는 시각을 정합니다."));
        panel.addView(sfxCard);
    }

    private void addSfx(Uri uri, String name) {
        Project.Sfx s = new Project.Sfx();
        s.uri = uri;
        s.name = name;
        s.atUs = 0;
        project.sfx.add(s);
        renderPanel();
    }

    private static String shorten(String s, int n) {
        if (s == null) return "";
        return s.length() > n ? s.substring(0, n) + "…" : s;
    }

    // ---------------- 썸네일 탭 ----------------

    private void renderThumbTab() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.label(this, "유튜브 썸네일 · 쇼츠 표지", 15, Color.WHITE));
        card.addView(Ui.hint(this, "영상 속 한 장면(또는 다른 사진)을 고르고 큰 글자·스티커를 얹어 "
                + "1280×720(유튜브) 또는 1080×1920(쇼츠) 이미지로 저장합니다."));
        TextView open = Ui.bigButton(this, project.thumb == null ? "썸네일 만들기" : "썸네일 이어서 편집",
                Ui.ACCENT, 0xFF111111, v -> {
                    if (project.clips.isEmpty() && project.thumb == null) {
                        Toast.makeText(this, "먼저 영상이나 사진을 추가하세요", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    project.save(this);
                    startActivity(new Intent(this, ThumbnailActivity.class));
                });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 48));
        lp.topMargin = Ui.dp(this, 12);
        card.addView(open, lp);
        panel.addView(card);
    }

    // ---------------- 파일 고르기 결과 ----------------

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        if (requestCode == REQ_PREVIEW) {
            if (data.getBooleanExtra(PreviewActivity.RESULT_EXPORT, false)) startExport();
            return;
        }
        List<Uri> uris = MediaHelper.resultUris(data);
        if (uris.isEmpty()) return;
        if (requestCode == REQ_BGM) {
            Uri u = uris.get(0);
            MediaHelper.persist(this, u);
            project.bgm = u;
            project.bgmName = MediaHelper.displayName(this, u);
            renderAudio();
        } else if (requestCode == REQ_SFX) {
            Uri u = uris.get(0);
            MediaHelper.persist(this, u);
            addSfx(u, MediaHelper.displayName(this, u));
        } else if (requestCode == REQ_MEDIA) {
            Toast.makeText(this, uris.size() + "개 불러오는 중…", Toast.LENGTH_SHORT).show();
            loader.execute(() -> {
                List<Project.Clip> loaded = new ArrayList<>();
                for (Uri u : uris) {
                    MediaHelper.persist(this, u);
                    Project.Clip c = MediaHelper.loadClip(this, u);
                    if (c != null) loaded.add(c);
                }
                loaded.sort((a, b) -> Long.compare(a.modified, b.modified));
                main.post(() -> {
                    project.clips.addAll(loaded);
                    project.save(this);
                    renderClips();
                    renderPanel();
                    if (loaded.size() < uris.size()) {
                        Toast.makeText(this, "읽을 수 없는 파일 " + (uris.size() - loaded.size()) + "개를 건너뛰었습니다",
                                Toast.LENGTH_LONG).show();
                    }
                });
            });
        }
    }

    // ---------------- AI 자동편집 ----------------

    private SharedPreferences prefs() {
        return getSharedPreferences("settings", MODE_PRIVATE);
    }

    private void showSettings(Runnable afterSave) {
        LinearLayout box = Ui.column(this);
        int p = Ui.dp(this, 20);
        box.setPadding(p, Ui.dp(this, 8), p, 0);
        TextView info = new TextView(this);
        info.setText("AI 자동편집은 Anthropic의 Claude API를 사용합니다.\n"
                + "console.anthropic.com 에서 API 키를 만들어 붙여 넣으세요. 키는 이 폰 안에만 저장됩니다.\n"
                + "사용한 만큼 요금이 나오며, 클립 10개 기준 1회 약 100~200원 정도입니다.");
        info.setTextSize(13);
        box.addView(info);
        EditText key = new EditText(this);
        key.setHint("sk-ant-...");
        key.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        key.setText(prefs().getString(PREF_KEY, ""));
        box.addView(key);
        new AlertDialog.Builder(this)
                .setTitle("설정 · AI API 키")
                .setView(box)
                .setPositiveButton("저장", (d, w) -> {
                    prefs().edit().putString(PREF_KEY, key.getText().toString().trim()).apply();
                    if (afterSave != null && !key.getText().toString().trim().isEmpty()) afterSave.run();
                })
                .setNegativeButton("취소", null)
                .show();
    }

    private void startAi() {
        if (project.clips.isEmpty()) {
            Toast.makeText(this, "먼저 영상이나 사진을 추가하세요", Toast.LENGTH_SHORT).show();
            return;
        }
        String key = prefs().getString(PREF_KEY, "");
        if (key.isEmpty()) {
            showSettings(this::startAi);
            return;
        }
        LinearLayout box = Ui.column(this);
        int p = Ui.dp(this, 20);
        box.setPadding(p, Ui.dp(this, 8), p, 0);
        TextView info = new TextView(this);
        info.setText("AI가 장면을 보고 순서 정리, 지루한 부분 자르기, 흔들린 장면 빼기, 자막·제목, 필터·전환을 정합니다. "
                + "결과는 언제든 되돌리거나 직접 고칠 수 있어요.");
        info.setTextSize(13);
        box.addView(info);
        EditText wish = new EditText(this);
        wish.setHint("원하는 분위기 (선택) 예) 잔잔한 카페 브이로그, 자막은 영어로");
        box.addView(wish);
        new AlertDialog.Builder(this)
                .setTitle("✨ AI 자동편집")
                .setView(box)
                .setPositiveButton("시작", (d, w) -> runAi(key, wish.getText().toString()))
                .setNegativeButton("취소", null)
                .setNeutralButton("API 키 설정", (d, w) -> showSettings(null))
                .show();
    }

    private void runAi(String key, String wish) {
        project.save(this);
        TextView status = new TextView(this);
        int p = Ui.dp(this, 24);
        status.setPadding(p, p, p, p);
        status.setText("준비 중…");
        boolean[] cancelled = {false};
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("AI 편집 중")
                .setView(status)
                .setCancelable(false)
                .setNegativeButton("취소", (d, w) -> cancelled[0] = true)
                .show();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Project snapshot = project;
        new Thread(() -> {
            AiEditor.Result result = null;
            String error = null;
            try {
                result = AiEditor.run(this, snapshot, key, wish, s -> main.post(() -> status.setText(s)));
            } catch (AiEditor.AiException e) {
                error = e.getMessage();
            } catch (Throwable t) {
                error = "알 수 없는 오류: " + t;
            }
            AiEditor.Result r = result;
            String err = error;
            main.post(() -> {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                if (isDestroyed() || cancelled[0]) return;
                dialog.dismiss();
                if (r == null) {
                    new AlertDialog.Builder(this).setTitle("AI 편집 실패").setMessage(err)
                            .setPositiveButton("확인", null)
                            .setNeutralButton("API 키 설정", (d, w) -> showSettings(null))
                            .show();
                    return;
                }
                try {
                    undoJson = project.toJson().toString();
                } catch (Exception ignored) {
                    undoJson = null;
                }
                Project.replaceCurrent(this, r.project);
                project = Project.current(this);
                renderAll();
                AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle("✨ AI 편집 결과")
                        .setMessage(r.message + "\n\n클립을 눌러 자막·자르기를 더 다듬을 수 있어요.")
                        .setPositiveButton("좋아요", null);
                if (undoJson != null) b.setNegativeButton("되돌리기", (d, w) -> undoAi());
                b.show();
            });
        }, "ai-edit").start();
    }

    private void undoAi() {
        if (undoJson == null) return;
        try {
            Project.replaceCurrent(this, Project.fromJson(new org.json.JSONObject(undoJson)));
            project = Project.current(this);
            renderAll();
            Toast.makeText(this, "AI 편집 전으로 되돌렸습니다", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "되돌리지 못했습니다", Toast.LENGTH_SHORT).show();
        }
        undoJson = null;
    }

    // ---------------- 내보내기 ----------------

    private void startExport() {
        if (project.clips.isEmpty()) {
            Toast.makeText(this, "먼저 영상이나 사진을 추가하세요", Toast.LENGTH_SHORT).show();
            return;
        }
        project.save(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        progressBox.setVisibility(View.VISIBLE);
        progressBar.setProgress(0);
        progressText.setText("소리 섞는 중…");
        exportButton.setText("취소");
        exportButton.setBackground(Ui.rounded(this, 0xFF555555, 14));
        exporter = new VlogExporter(this, project.deepCopy(), new VlogExporter.Listener() {
            @Override
            public void onProgress(int percent) {
                main.post(() -> {
                    progressBar.setProgress(percent);
                    progressText.setText(percent < 12 ? "소리 섞는 중… " + percent + "%"
                            : "영상 만드는 중… " + percent + "%  (화면을 켜 두세요)");
                });
            }

            @Override
            public void onFinished(boolean saved, String message) {
                main.post(() -> {
                    exporter = null;
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    progressBox.setVisibility(saved ? View.VISIBLE : View.GONE);
                    progressText.setText(saved ? "완료! " + message : message);
                    exportButton.setText("내보내기");
                    exportButton.setBackground(Ui.rounded(EditorActivity.this, Ui.RED, 14));
                    Toast.makeText(EditorActivity.this, message, Toast.LENGTH_LONG).show();
                });
            }
        });
        new Thread(exporter, "vlog-export").start();
    }
}
