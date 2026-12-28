package com.max.dualframe;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 여러 영상을 골라 순서·자막·제목을 정하고 하나의 영상으로 내보내는 화면. */
public class EditorActivity extends Activity {
    private static final String TAG = "EditorActivity";
    private static final int REQ_PICK = 10;

    private static final class ClipItem {
        Uri uri;
        long durationUs;
        long modified;
        String caption = "";
        Bitmap thumb;
    }

    private final List<ClipItem> clips = new ArrayList<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final VlogExporter.Settings settings = new VlogExporter.Settings();

    private LinearLayout clipList;
    private TextView clipHeader, aspectLandscape, aspectPortrait, fitMode, typingChip, exportButton;
    private TextView[] fontChips;
    private EditText titleEdit;
    private View progressBox;
    private ProgressBar progressBar;
    private TextView progressText;
    private VlogExporter exporter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_editor);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);

        clipList = findViewById(R.id.clip_list);
        clipHeader = findViewById(R.id.clip_header);
        aspectLandscape = findViewById(R.id.aspect_landscape);
        aspectPortrait = findViewById(R.id.aspect_portrait);
        fitMode = findViewById(R.id.fit_mode);
        typingChip = findViewById(R.id.typing);
        fontChips = new TextView[]{findViewById(R.id.font_0), findViewById(R.id.font_1)};
        titleEdit = findViewById(R.id.title);
        progressBox = findViewById(R.id.progress_box);
        progressBar = findViewById(R.id.progress);
        progressText = findViewById(R.id.progress_text);
        exportButton = findViewById(R.id.export);

        aspectLandscape.setOnClickListener(v -> { settings.portrait = false; updateOptions(); });
        aspectPortrait.setOnClickListener(v -> { settings.portrait = true; updateOptions(); });
        fitMode.setOnClickListener(v -> { settings.fill = !settings.fill; updateOptions(); });
        typingChip.setOnClickListener(v -> { settings.typing = !settings.typing; updateOptions(); });
        for (int i = 0; i < fontChips.length; i++) {
            int index = i;
            fontChips[i].setText(VlogFonts.NAMES[i]);
            fontChips[i].setTypeface(VlogFonts.get(getAssets(), i));
            fontChips[i].setOnClickListener(v -> { settings.font = index; updateOptions(); });
        }
        findViewById(R.id.add_clips).setOnClickListener(v -> pickClips());
        exportButton.setOnClickListener(v -> {
            if (exporter != null) exporter.cancel();
            else startExport();
        });
        updateOptions();
        renderClips();
    }

    @Override
    protected void onDestroy() {
        if (exporter != null) exporter.cancel();
        loader.shutdown();
        super.onDestroy();
    }

    private void updateOptions() {
        aspectLandscape.setSelected(!settings.portrait);
        aspectPortrait.setSelected(settings.portrait);
        fitMode.setText(settings.fill ? "꽉 채우기" : "여백 맞추기");
        fitMode.setSelected(true);
        typingChip.setText(settings.typing ? "타이핑 효과 켬" : "타이핑 효과 끔");
        typingChip.setSelected(settings.typing);
        Typeface tf = VlogFonts.get(getAssets(), settings.font);
        for (int i = 0; i < fontChips.length; i++) fontChips[i].setSelected(i == settings.font);
        titleEdit.setTypeface(tf);
        for (int i = 0; i < clipList.getChildCount(); i++) {
            ((EditText) clipList.getChildAt(i).findViewById(R.id.caption)).setTypeface(tf);
        }
    }

    // ---------- 클립 고르기 ----------

    private void pickClips() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("video/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(intent, REQ_PICK);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        ClipData cd = data.getClipData();
        if (cd != null) {
            for (int i = 0; i < cd.getItemCount(); i++) uris.add(cd.getItemAt(i).getUri());
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        loader.execute(() -> {
            List<ClipItem> loaded = new ArrayList<>();
            for (Uri uri : uris) {
                ClipItem item = load(uri);
                if (item != null) loaded.add(item);
            }
            // 새로 고른 영상은 촬영(수정) 시간 순으로 붙인다.
            loaded.sort((a, b) -> Long.compare(a.modified, b.modified));
            main.post(() -> {
                clips.addAll(loaded);
                renderClips();
                if (loaded.size() < uris.size()) {
                    Toast.makeText(this, "읽을 수 없는 영상 " + (uris.size() - loaded.size()) + "개를 건너뛰었습니다",
                            Toast.LENGTH_LONG).show();
                }
            });
        });
    }

    private ClipItem load(Uri uri) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(this, uri);
            String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            String hasVideo = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO);
            if (d == null || !"yes".equals(hasVideo)) return null;
            ClipItem item = new ClipItem();
            item.uri = uri;
            item.durationUs = Long.parseLong(d) * 1000L;
            if (item.durationUs <= 0) return null;
            Bitmap frame = r.getFrameAtTime(Math.min(1_000_000, item.durationUs / 2),
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (frame != null) {
                int size = 192;
                float scale = size / (float) Math.max(frame.getWidth(), frame.getHeight());
                item.thumb = Bitmap.createScaledBitmap(frame, Math.max(1, Math.round(frame.getWidth() * scale)),
                        Math.max(1, Math.round(frame.getHeight() * scale)), true);
                if (item.thumb != frame) frame.recycle();
            }
            item.modified = lastModified(uri);
            return item;
        } catch (Exception e) {
            Log.w(TAG, "cannot read " + uri, e);
            return null;
        } finally {
            try {
                r.release();
            } catch (Exception ignored) {
            }
        }
    }

    private long lastModified(Uri uri) {
        try (Cursor c = getContentResolver().query(uri,
                new String[]{DocumentsContract.Document.COLUMN_LAST_MODIFIED}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (Exception ignored) {
        }
        return 0;
    }

    private void renderClips() {
        clipList.removeAllViews();
        long total = 0;
        Typeface tf = VlogFonts.get(getAssets(), settings.font);
        LayoutInflater inflater = LayoutInflater.from(this);
        for (int i = 0; i < clips.size(); i++) {
            ClipItem item = clips.get(i);
            total += item.durationUs;
            View row = inflater.inflate(R.layout.item_clip, clipList, false);
            ImageView thumb = row.findViewById(R.id.thumb);
            if (item.thumb != null) thumb.setImageBitmap(item.thumb);
            ((TextView) row.findViewById(R.id.info)).setText((i + 1) + " · " + formatTime(item.durationUs));
            EditText caption = row.findViewById(R.id.caption);
            caption.setTypeface(tf);
            caption.setText(item.caption);
            caption.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
                @Override public void afterTextChanged(Editable s) { item.caption = s.toString(); }
            });
            int index = i;
            row.findViewById(R.id.up).setOnClickListener(v -> move(index, -1));
            row.findViewById(R.id.down).setOnClickListener(v -> move(index, 1));
            row.findViewById(R.id.remove).setOnClickListener(v -> {
                clips.remove(index);
                renderClips();
            });
            clipList.addView(row);
        }
        clipHeader.setText(clips.isEmpty()
                ? "영상 (아래에서 추가하세요. 고른 순서와 상관없이 촬영 시간순으로 정렬됩니다)"
                : "영상 " + clips.size() + "개 · 총 " + formatTime(total) + "  (▲▼로 순서 변경)");
    }

    private void move(int index, int delta) {
        int to = index + delta;
        if (to < 0 || to >= clips.size()) return;
        clips.add(to, clips.remove(index));
        renderClips();
    }

    private static String formatTime(long us) {
        long s = Math.round(us / 1_000_000.0);
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    // ---------- 내보내기 ----------

    private void startExport() {
        if (clips.isEmpty()) {
            Toast.makeText(this, "먼저 영상을 추가하세요", Toast.LENGTH_SHORT).show();
            return;
        }
        settings.title = titleEdit.getText().toString();
        List<VlogExporter.Clip> list = new ArrayList<>();
        for (ClipItem c : clips) list.add(new VlogExporter.Clip(c.uri, c.durationUs, c.caption));

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        progressBox.setVisibility(View.VISIBLE);
        progressBar.setProgress(0);
        progressText.setText("소리 정리 중…");
        exportButton.setText("취소");
        exportButton.setBackgroundColor(0xFF555555);

        exporter = new VlogExporter(this, list, copySettings(), new VlogExporter.Listener() {
            @Override
            public void onProgress(int percent) {
                main.post(() -> {
                    progressBar.setProgress(percent);
                    progressText.setText(percent < 15 ? "소리 정리 중… " + percent + "%"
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
                    exportButton.setText("하나의 영상으로 내보내기");
                    exportButton.setBackgroundColor(0xFFE53935);
                    Toast.makeText(EditorActivity.this, message, Toast.LENGTH_LONG).show();
                });
            }
        });
        new Thread(exporter, "vlog-export").start();
    }

    private VlogExporter.Settings copySettings() {
        VlogExporter.Settings s = new VlogExporter.Settings();
        s.portrait = settings.portrait;
        s.fill = settings.fill;
        s.font = settings.font;
        s.typing = settings.typing;
        s.title = settings.title;
        return s;
    }
}
