package com.max.dualframe;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;

/**
 * 내보내기 전 미리보기: 내보내기와 같은 엔진으로 절반 해상도 영상을 빠르게 만들어 재생 화면을 연다.
 * (전환·필터·글자·스티커·음악이 실제 결과와 똑같이 보인다.)
 */
final class PreviewLauncher {
    private PreviewLauncher() {}

    /** clipIndex < 0 이면 전체, 아니면 그 클립 하나만. */
    static void start(Activity activity, Project project, int clipIndex, int requestCode) {
        if (project.clips.isEmpty()) {
            Toast.makeText(activity, "먼저 영상이나 사진을 추가하세요", Toast.LENGTH_SHORT).show();
            return;
        }
        project.save(activity);
        Project snapshot = clipIndex < 0 ? project.deepCopy() : singleClip(project, clipIndex);
        File file = new File(activity.getCacheDir(), "preview.mp4");

        LinearLayout box = Ui.column(activity);
        int p = Ui.dp(activity, 24);
        box.setPadding(p, Ui.dp(activity, 12), p, 0);
        ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        box.addView(bar);
        TextView text = new TextView(activity);
        text.setText("준비 중…");
        box.addView(text);
        Handler main = new Handler(Looper.getMainLooper());
        VlogExporter[] holder = new VlogExporter[1];
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(clipIndex < 0 ? "▶ 미리보기 만드는 중" : "▶ 클립 " + (clipIndex + 1) + " 미리보기")
                .setView(box)
                .setCancelable(false)
                .setNegativeButton("취소", (d, w) -> {
                    if (holder[0] != null) holder[0].cancel();
                })
                .show();
        activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        holder[0] = new VlogExporter(activity, snapshot, new VlogExporter.Listener() {
            @Override
            public void onProgress(int percent) {
                main.post(() -> {
                    bar.setProgress(percent);
                    text.setText((percent < 12 ? "소리 섞는 중… " : "화면 만드는 중… ") + percent + "%");
                });
            }

            @Override
            public void onFinished(boolean saved, String message) {
                main.post(() -> {
                    activity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    if (activity.isDestroyed()) return;
                    if (dialog.isShowing()) dialog.dismiss();
                    if (!saved) {
                        if (!"취소했습니다".equals(message)) Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
                        return;
                    }
                    Intent i = new Intent(activity, PreviewActivity.class)
                            .putExtra(PreviewActivity.EXTRA_PATH, file.getAbsolutePath())
                            .putExtra(PreviewActivity.EXTRA_CLIP, clipIndex);
                    activity.startActivityForResult(i, requestCode);
                });
            }
        }, file);
        new Thread(holder[0], "vlog-preview").start();
    }

    /** 클립 하나만 담은 프로젝트(그 구간의 효과음 포함, 제목은 첫 클립일 때만). */
    static Project singleClip(Project p, int index) {
        Project q = p.deepCopy();
        long start = p.clipStartUs(index);
        long end = start + p.clips.get(index).durationUs();
        Project.Clip c = q.clips.get(index);
        c.transition = Project.TR_NONE;
        q.clips.clear();
        q.clips.add(c);
        if (index != 0) q.title = "";
        q.sfx.removeIf(s -> s.atUs < start || s.atUs >= end);
        for (Project.Sfx s : q.sfx) s.atUs -= start;
        return q;
    }
}
