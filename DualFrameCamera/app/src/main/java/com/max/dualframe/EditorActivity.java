package com.max.dualframe;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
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
import android.view.WindowManager;
import android.widget.EditText;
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

/** 브이로그 편집 메인: 클립 목록, AI 자동편집, 출력·제목·음악 설정, 내보내기. */
public class EditorActivity extends Activity {
    private static final int REQ_MEDIA = 10;
    private static final int REQ_BGM = 11;
    private static final int REQ_SFX = 12;
    private static final int REQ_PREVIEW = 13;
    private static final String PREF_KEY = "anthropic_api_key";

    private Project project;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final Map<String, Bitmap> thumbs = new HashMap<>();

    private LinearLayout outputBox, titleBox, audioBox, clipBox;
    private TextView summary, exportButton, progressText;
    private ProgressBar progressBar;
    private View progressBox;
    private VlogExporter exporter;
    private String undoJson;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        project = Project.current(this);

        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.BG);
        ScrollView scroll = new ScrollView(this);
        LinearLayout body = Ui.column(this);
        int pad = Ui.dp(this, 16);
        body.setPadding(pad, pad, pad, Ui.dp(this, 24));
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout top = Ui.row(this);
        TextView title = Ui.label(this, "브이로그 만들기", 22, Color.WHITE);
        title.setTypeface(VlogFonts.get(getAssets(), 5));
        top.addView(title, Ui.weight(1));
        TextView settings = Ui.label(this, "⚙ 설정", 15, 0xFFCCCCCC);
        settings.setPadding(pad, 0, 0, 0);
        settings.setOnClickListener(v -> showSettings(null));
        top.addView(settings);
        body.addView(top);

        body.addView(Ui.button(this, "✨ AI 자동편집 (순서·자르기·자막·필터)", Ui.ACCENT, v -> startAi()));
        summary = Ui.label(this, "", 13, 0xFFAAAAAA);
        summary.setPadding(0, Ui.dp(this, 12), 0, 0);
        body.addView(summary);
        clipBox = Ui.column(this);
        body.addView(clipBox);
        LinearLayout addRow = Ui.row(this);
        TextView add = Ui.button(this, "+ 영상·사진 추가 (여러 개 선택)", 0xFF2A2A2A, v -> startActivityForResult(
                MediaHelper.pickIntent(this, true, true, 100), REQ_MEDIA));
        add.setTextColor(Ui.ACCENT);
        addRow.addView(add, new LinearLayout.LayoutParams(0, Ui.dp(this, 52), 1f));
        body.addView(addRow);

        outputBox = Ui.column(this);
        body.addView(outputBox);
        titleBox = Ui.column(this);
        body.addView(titleBox);
        audioBox = Ui.column(this);
        body.addView(audioBox);

        TextView reset = Ui.label(this, "새 프로젝트로 시작", 13, 0xFFE57373);
        reset.setPadding(0, Ui.dp(this, 24), 0, 0);
        reset.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setMessage("지금 편집 중인 내용을 모두 지울까요? (원본 영상·사진은 지워지지 않습니다)")
                .setPositiveButton("지우기", (d, w) -> {
                    Project.replaceCurrent(this, new Project());
                    project = Project.current(this);
                    renderAll();
                })
                .setNegativeButton("취소", null)
                .show());
        body.addView(reset);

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
        TextView previewButton = Ui.label(this, "▶ 미리보기", 17, Color.WHITE);
        previewButton.setGravity(Gravity.CENTER);
        previewButton.setBackgroundColor(0xFF333333);
        previewButton.setOnClickListener(v -> {
            if (exporter == null) PreviewLauncher.start(this, project, -1, REQ_PREVIEW);
        });
        bottom.addView(previewButton, new LinearLayout.LayoutParams(0, Ui.dp(this, 60), 1f));
        exportButton = Ui.label(this, "내보내기", 17, Color.WHITE);
        exportButton.setGravity(Gravity.CENTER);
        exportButton.setBackgroundColor(Ui.RED);
        exportButton.setOnClickListener(v -> {
            if (exporter != null) exporter.cancel();
            else startExport();
        });
        bottom.addView(exportButton, new LinearLayout.LayoutParams(0, Ui.dp(this, 60), 1.4f));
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
            renderClips();
            renderAudio();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        project.save(this);
    }

    @Override
    protected void onDestroy() {
        if (exporter != null) exporter.cancel();
        loader.shutdownNow();
        super.onDestroy();
    }

    private void renderAll() {
        renderClips();
        renderOutput();
        renderTitle();
        renderAudio();
    }

    // ---------------- 클립 목록 ----------------

    private void renderClips() {
        clipBox.removeAllViews();
        long total = project.totalUs();
        summary.setText(project.clips.isEmpty()
                ? "영상과 사진을 추가하세요. 여러 개를 고르면 촬영 시간순으로 정렬됩니다."
                : "클립 " + project.clips.size() + "개 · 총 " + Ui.clock(total) + " · 클립을 누르면 자르기·글자·스티커 편집");
        for (int i = 0; i < project.clips.size(); i++) {
            Project.Clip c = project.clips.get(i);
            int index = i;
            LinearLayout row = Ui.row(this);
            row.setBackgroundColor(Ui.CARD);
            int p = Ui.dp(this, 8);
            row.setPadding(p, p, p, p);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = Ui.dp(this, 8);
            row.setLayoutParams(lp);

            ImageView thumb = new ImageView(this);
            thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
            thumb.setBackgroundColor(Color.BLACK);
            row.addView(thumb, new LinearLayout.LayoutParams(Ui.dp(this, 84), Ui.dp(this, 84)));
            loadThumb(c, thumb);

            LinearLayout info = Ui.column(this);
            info.setPadding(Ui.dp(this, 10), 0, 0, 0);
            String kind = c.type == Project.Clip.PHOTO ? "사진" : "영상";
            info.addView(Ui.label(this, (i + 1) + ". " + kind + " · " + Ui.seconds(c.durationUs())
                    + (c.type == Project.Clip.VIDEO && (c.trimStartUs > 0 || c.trimEndUs < c.sourceUs) ? " (자름)" : ""),
                    15, Color.WHITE));
            StringBuilder sb = new StringBuilder();
            if (i > 0 && c.transition != Project.TR_NONE) sb.append("전환: ").append(Project.TRANSITIONS[c.transition]).append("  ");
            if (!c.texts.isEmpty()) sb.append("글자 ").append(c.texts.size()).append("  ");
            if (!c.stickers.isEmpty()) sb.append("스티커 ").append(c.stickers.size());
            String firstText = null;
            for (Project.TextItem t : c.texts) if (t.text != null && !t.text.trim().isEmpty()) { firstText = t.text.trim(); break; }
            if (firstText != null) sb.append("\n“").append(firstText.length() > 20 ? firstText.substring(0, 20) + "…" : firstText).append("”");
            if (sb.length() > 0) info.addView(Ui.label(this, sb.toString(), 12, 0xFFAAAAAA));
            row.addView(info, Ui.weight(1));

            LinearLayout btns = Ui.column(this);
            btns.addView(smallButton("▲", v -> move(index, -1)));
            btns.addView(smallButton("▼", v -> move(index, 1)));
            btns.addView(smallButton("✕", v -> {
                project.clips.remove(index);
                project.save(this);
                renderClips();
            }));
            row.addView(btns);
            row.setOnClickListener(v -> {
                project.save(this);
                startActivity(new Intent(this, ClipEditorActivity.class).putExtra(ClipEditorActivity.EXTRA_INDEX, index));
            });
            clipBox.addView(row);
        }
    }

    private TextView smallButton(String text, View.OnClickListener l) {
        TextView t = Ui.label(this, text, 15, Color.WHITE);
        t.setGravity(Gravity.CENTER);
        t.setOnClickListener(l);
        t.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(this, 40), Ui.dp(this, 28)));
        return t;
    }

    private void loadThumb(Project.Clip c, ImageView view) {
        String key = c.uri.toString();
        Bitmap cached = thumbs.get(key);
        if (cached != null) {
            view.setImageBitmap(cached);
            return;
        }
        loader.execute(() -> {
            Bitmap b = MediaHelper.frame(this, c, Math.min(1_000_000, c.sourceUs / 2), 240, false);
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

    // ---------------- 출력 설정 ----------------

    private void renderOutput() {
        outputBox.removeAllViews();
        outputBox.addView(Ui.header(this, "화면"));
        LinearLayout r = Ui.row(this);
        r.addView(Ui.chip(this, "16:9 유튜브", !project.portrait, v -> { project.portrait = false; renderOutput(); }));
        r.addView(Ui.chip(this, "9:16 쇼츠·릴스", project.portrait, v -> { project.portrait = true; renderOutput(); }));
        r.addView(Ui.chip(this, project.fill ? "꽉 채우기" : "여백 맞추기", true, v -> { project.fill = !project.fill; renderOutput(); }));
        outputBox.addView(Ui.scroll(this, r));

        outputBox.addView(Ui.header(this, "🎬 영화처럼 만들기"));
        LinearLayout cine = Ui.row(this);
        cine.addView(Ui.chip(this, project.letterbox ? "영화 화면비 켬" : "영화 화면비 끔", project.letterbox, v -> {
            project.letterbox = !project.letterbox;
            renderOutput();
        }));
        cine.addView(Ui.chip(this, "시네마틱 한 번에 적용", false, v -> applyCinematic()));
        outputBox.addView(Ui.scroll(this, cine));
        TextView cineHint = Ui.label(this, "영화 화면비: 위아래 검은 띠(16:9는 2.39:1, 9:16은 4:5) + 시작·끝 페이드. "
                + "'한 번에 적용'은 시네마 필터, 디졸브 전환, 사진 천천히 확대까지 함께 설정합니다.", 12, 0xFF888888);
        outputBox.addView(cineHint);

        outputBox.addView(Ui.header(this, "필터 (영상 전체)"));
        LinearLayout f = Ui.row(this);
        for (int i = 0; i < Filters.ALL.length; i++) {
            int fi = i;
            f.addView(Ui.chip(this, Filters.ALL[i].name, project.filter == i, v -> { project.filter = fi; renderOutput(); }));
        }
        outputBox.addView(Ui.scroll(this, f));

        outputBox.addView(Ui.header(this, "장면 전환 (모든 클립에 한 번에)"));
        LinearLayout t = Ui.row(this);
        for (int i = 0; i < Project.TRANSITIONS.length; i++) {
            int ti = i;
            t.addView(Ui.chip(this, Project.TRANSITIONS[i], false, v -> {
                for (int k = 1; k < project.clips.size(); k++) project.clips.get(k).transition = ti;
                renderClips();
                Toast.makeText(this, "모든 클립에 '" + Project.TRANSITIONS[ti] + "' 전환을 적용했습니다", Toast.LENGTH_SHORT).show();
            }));
        }
        outputBox.addView(Ui.scroll(this, t));
    }

    private void applyCinematic() {
        project.letterbox = true;
        for (int i = 0; i < Filters.ALL.length; i++) if ("시네마".equals(Filters.ALL[i].name)) project.filter = i;
        for (int k = 0; k < project.clips.size(); k++) {
            Project.Clip c = project.clips.get(k);
            c.transition = k == 0 ? Project.TR_NONE : Project.TR_DISSOLVE;
            if (c.type == Project.Clip.PHOTO) c.kenBurns = true;
        }
        if (project.titleFont < 2) project.titleFont = 4;   // 영화 제목엔 깔끔한 글꼴
        project.titleTyping = false;
        renderAll();
        Toast.makeText(this, "시네마틱 설정을 적용했습니다", Toast.LENGTH_SHORT).show();
    }

    // ---------------- 제목 ----------------

    private void renderTitle() {
        titleBox.removeAllViews();
        titleBox.addView(Ui.header(this, "제목 (영상 처음 4초, 화면 가운데)"));
        EditText e = Ui.edit(this, "예) 부산 당일치기 · Busan Day Trip", project.title);
        e.setTypeface(VlogFonts.get(getAssets(), project.titleFont));
        e.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { project.title = s.toString(); }
        });
        titleBox.addView(e);
        LinearLayout fonts = Ui.row(this);
        for (int i = 0; i < VlogFonts.count(); i++) {
            int fi = i;
            TextView chip = Ui.chip(this, VlogFonts.NAMES[i], project.titleFont == i, v -> { project.titleFont = fi; renderTitle(); });
            chip.setTypeface(VlogFonts.get(getAssets(), i));
            fonts.addView(chip);
        }
        titleBox.addView(Ui.scroll(this, fonts));
        LinearLayout colors = Ui.row(this);
        for (int i = 0; i < TextOverlay.COLORS.length; i++) {
            int ci = i;
            colors.addView(Ui.swatch(this, TextOverlay.COLORS[i], project.titleColor == i, v -> { project.titleColor = ci; renderTitle(); }));
        }
        titleBox.addView(Ui.scroll(this, colors));
        LinearLayout styles = Ui.row(this);
        for (int i = 0; i < TextOverlay.STYLE_NAMES.length; i++) {
            int si = i;
            styles.addView(Ui.chip(this, TextOverlay.STYLE_NAMES[i], project.titleStyle == i, v -> { project.titleStyle = si; renderTitle(); }));
        }
        styles.addView(Ui.chip(this, project.titleTyping ? "타이핑 효과 켬" : "타이핑 효과 끔", project.titleTyping, v -> {
            project.titleTyping = !project.titleTyping;
            renderTitle();
        }));
        titleBox.addView(Ui.scroll(this, styles));
    }

    // ---------------- 음악 · 효과음 ----------------

    private void renderAudio() {
        audioBox.removeAllViews();
        audioBox.addView(Ui.header(this, "배경음악"));
        LinearLayout r = Ui.row(this);
        r.addView(Ui.chip(this, project.bgm == null ? "+ 음악 파일 선택" : "♪ " + shorten(project.bgmName, 18), project.bgm != null,
                v -> startActivityForResult(MediaHelper.pickAudioIntent(), REQ_BGM)));
        if (project.bgm != null) {
            r.addView(Ui.chip(this, "빼기", false, v -> { project.bgm = null; project.bgmName = null; renderAudio(); }));
        }
        audioBox.addView(Ui.scroll(this, r));
        audioBox.addView(Ui.slider(this, "음악 볼륨", 100, Math.round(project.bgmVolume * 100),
                (v, u) -> project.bgmVolume = v / 100f, v -> v + "%"));
        audioBox.addView(Ui.slider(this, "원본 소리", 100, Math.round(project.originalVolume * 100),
                (v, u) -> project.originalVolume = v / 100f, v -> v + "%"));
        audioBox.addView(Ui.label(this, "음악은 영상 길이에 맞춰 반복되고, 처음엔 서서히 커지고 끝에서 서서히 줄어듭니다. "
                + "무료 음악은 유튜브 오디오 보관함 등에서 받아 쓰세요.", 12, 0xFF888888));

        audioBox.addView(Ui.header(this, "효과음 (클립 편집 화면에서 장면에 맞춰 넣을 수도 있어요)"));
        LinearLayout add = Ui.row(this);
        for (String[] s : ClipEditorActivity.BUILTIN_SFX) {
            add.addView(Ui.chip(this, "+ " + s[0], false, v -> addSfx(Uri.parse(s[1]), s[0])));
        }
        add.addView(Ui.chip(this, "+ 내 파일", false, v -> startActivityForResult(MediaHelper.pickAudioIntent(), REQ_SFX)));
        audioBox.addView(Ui.scroll(this, add));
        long total = Math.max(1, project.totalUs());
        List<Project.Sfx> list = new ArrayList<>(project.sfx);
        list.sort((a, b) -> Long.compare(a.atUs, b.atUs));
        for (Project.Sfx s : list) {
            LinearLayout row = Ui.row(this);
            LinearLayout slider = Ui.slider(this, shorten(s.name, 8), (int) (total / 100_000),
                    (int) (Math.min(s.atUs, total) / 100_000), (v, u) -> s.atUs = v * 100_000L, v -> Ui.clock(v * 100_000L));
            row.addView(slider, Ui.weight(1));
            row.addView(smallButton("✕", v -> { project.sfx.remove(s); renderAudio(); }));
            audioBox.addView(row);
        }
    }

    private void addSfx(Uri uri, String name) {
        Project.Sfx s = new Project.Sfx();
        s.uri = uri;
        s.name = name;
        s.atUs = 0;
        project.sfx.add(s);
        renderAudio();
    }

    private static String shorten(String s, int n) {
        if (s == null) return "";
        return s.length() > n ? s.substring(0, n) + "…" : s;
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
                    renderAudio();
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
        exportButton.setBackgroundColor(0xFF555555);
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
                    exportButton.setBackgroundColor(Ui.RED);
                    Toast.makeText(EditorActivity.this, message, Toast.LENGTH_LONG).show();
                });
            }
        });
        new Thread(exporter, "vlog-export").start();
    }
}
