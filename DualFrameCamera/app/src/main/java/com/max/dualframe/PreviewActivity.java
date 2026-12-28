package com.max.dualframe;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.VideoView;

import java.io.File;

/** 미리보기 재생. 지금 보이는 장면이 몇 번째 클립인지 알려 주고, 바로 그 클립을 고치러 갈 수 있다. */
public class PreviewActivity extends Activity {
    static final String EXTRA_PATH = "path";
    static final String EXTRA_CLIP = "clip";      // -1: 전체 미리보기
    static final String RESULT_EXPORT = "export";

    private VideoView video;
    private SeekBar seek;
    private TextView time, clipLabel, playButton;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Project project;
    private int clipIndex;
    private int currentClip;
    private boolean dragging;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (video != null && !dragging) {
                int pos = video.getCurrentPosition();
                seek.setProgress(pos);
                time.setText(Ui.clock(pos * 1000L) + " / " + Ui.clock(video.getDuration() * 1000L));
                updateClipLabel(pos * 1000L);
            }
            main.postDelayed(this, 200);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        project = Project.current(this);
        clipIndex = getIntent().getIntExtra(EXTRA_CLIP, -1);
        String path = getIntent().getStringExtra(EXTRA_PATH);

        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Color.BLACK);

        LinearLayout top = Ui.row(this);
        int pad = Ui.dp(this, 12);
        top.setPadding(pad, pad, pad, pad);
        TextView close = Ui.label(this, "← 닫고 계속 편집", 16, Ui.ACCENT);
        close.setOnClickListener(v -> finish());
        top.addView(close, Ui.weight(1));
        top.addView(Ui.label(this, "미리보기 (저화질)", 13, 0xFF999999));
        root.addView(top);

        FrameLayout stage = new FrameLayout(this);
        video = new VideoView(this);
        FrameLayout.LayoutParams vlp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        stage.addView(video, vlp);
        stage.setOnClickListener(v -> togglePlay());
        root.addView(stage, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout controls = Ui.column(this);
        controls.setPadding(pad, pad, pad, pad);
        clipLabel = Ui.label(this, "", 14, Color.WHITE);
        controls.addView(clipLabel);
        LinearLayout seekRow = Ui.row(this);
        playButton = Ui.label(this, "❚❚", 20, Color.WHITE);
        playButton.setPadding(0, 0, pad, 0);
        playButton.setOnClickListener(v -> togglePlay());
        seekRow.addView(playButton);
        seek = new SeekBar(this);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (fromUser) {
                    time.setText(Ui.clock(p * 1000L) + " / " + Ui.clock(video.getDuration() * 1000L));
                    updateClipLabel(p * 1000L);
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
                dragging = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                dragging = false;
                video.seekTo(s.getProgress());
            }
        });
        seekRow.addView(seek, Ui.weight(1));
        time = Ui.label(this, "", 12, 0xFFCCCCCC);
        seekRow.addView(time);
        controls.addView(seekRow);

        LinearLayout buttons = Ui.row(this);
        TextView edit = Ui.button(this, clipIndex >= 0 ? "계속 편집" : "이 장면 고치기", 0xFF333333, v -> {
            if (currentClip < 0 || currentClip >= project.clips.size()) return;
            video.pause();
            if (clipIndex >= 0) {   // 클립 편집 화면에서 연 미리보기: 그 화면으로 돌아가면 된다
                finish();
                return;
            }
            startActivity(new Intent(this, ClipEditorActivity.class).putExtra(ClipEditorActivity.EXTRA_INDEX, currentClip));
            finish();
        });
        buttons.addView(edit, new LinearLayout.LayoutParams(0, Ui.dp(this, 48), 1f));
        if (clipIndex < 0) {
            TextView export = Ui.button(this, "이대로 내보내기", Ui.RED, v -> {
                setResult(RESULT_OK, new Intent().putExtra(RESULT_EXPORT, true));
                finish();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, Ui.dp(this, 48), 1f);
            lp.setMarginStart(Ui.dp(this, 8));
            buttons.addView(export, lp);
        }
        controls.addView(buttons);
        root.addView(controls);
        setContentView(root);

        video.setOnPreparedListener(mp -> {
            seek.setMax(mp.getDuration());
            mp.setLooping(false);
            video.start();
            playButton.setText("❚❚");
        });
        video.setOnCompletionListener(mp -> playButton.setText("▶"));
        video.setOnErrorListener((mp, what, extra) -> {
            clipLabel.setText("미리보기를 재생하지 못했습니다 (" + what + ")");
            return true;
        });
        if (path != null) video.setVideoURI(Uri.fromFile(new File(path)));
    }

    private void togglePlay() {
        if (video.isPlaying()) {
            video.pause();
            playButton.setText("▶");
        } else {
            video.start();
            playButton.setText("❚❚");
        }
    }

    private void updateClipLabel(long us) {
        if (clipIndex >= 0) {
            currentClip = clipIndex;
        } else {
            currentClip = project.clips.size() - 1;
            long t = 0;
            for (int i = 0; i < project.clips.size(); i++) {
                t += project.clips.get(i).durationUs();
                if (us < t) {
                    currentClip = i;
                    break;
                }
            }
        }
        if (currentClip < 0 || currentClip >= project.clips.size()) {
            clipLabel.setText("");
            return;
        }
        Project.Clip c = project.clips.get(currentClip);
        clipLabel.setText("지금 장면: 클립 " + (currentClip + 1) + " · " + (c.type == Project.Clip.PHOTO ? "사진" : "영상")
                + " · " + Ui.seconds(c.durationUs()));
    }

    @Override
    protected void onResume() {
        super.onResume();
        main.post(tick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        main.removeCallbacks(tick);
        if (video.isPlaying()) {
            video.pause();
            playButton.setText("▶");
        }
    }

}
