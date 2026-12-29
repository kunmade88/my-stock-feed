package com.max.dualframe;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.SurfaceTexture;
import android.media.AudioAttributes;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.media.SoundPool;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 편집 화면 위쪽의 실시간 미리보기. 렌더링 없이 원본을 바로 재생하면서
 * 필터 색감·비네팅·영화 띠·제목·자막(타자 효과)·스티커·배경음악·효과음을 겹쳐 보여 준다.
 * (그레인·번짐 같은 세부 효과와 정확한 전환은 '정밀 미리보기'/내보내기에서 확인)
 */
final class LivePreview extends LinearLayout {
    private static final String TAG = "LivePreview";
    private static final long TICK_MS = 33;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final FrameLayout box;
    private final FrameLayout stage;
    private final TextureView videoView;
    private final ImageView photoView;
    private final View whiteCover;
    private final OverlayPreviewView overlay;
    private final TextView playButton, timeLabel, emptyLabel;
    private final SeekBar seek;
    private final Paint layerPaint = new Paint();
    private final Map<String, int[]> videoSizes = new HashMap<>();   // uri → {표시 폭, 표시 높이}
    private final Map<String, Integer> sfxIds = new HashMap<>();

    private Project project;
    private MediaPlayer player;
    private Surface surface;
    private String loadedUri;
    private boolean prepared;
    private MediaPlayer bgmPlayer;
    private String bgmUri;
    private boolean bgmReady;
    private SoundPool pool;

    private int cur = -1;
    private long globalUs;
    private long localUs;
    private boolean playing, wasPlaying;
    private long photoStartReal, photoStartLocal;
    private String photoUri;
    private String signature = "";
    private Project.TextItem titleItem;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!playing) return;
            step();
            main.postDelayed(this, TICK_MS);
        }
    };

    LivePreview(Context c) {
        super(c);
        setOrientation(VERTICAL);
        box = new FrameLayout(c);
        box.setBackgroundColor(0xFF000000);
        addView(box, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(c, 200)));
        stage = new FrameLayout(c);
        stage.setClipChildren(true);
        box.addView(stage, new FrameLayout.LayoutParams(10, 10, Gravity.CENTER));
        videoView = new TextureView(c);
        stage.addView(videoView, match());
        photoView = new ImageView(c);
        photoView.setVisibility(GONE);
        stage.addView(photoView, match());
        whiteCover = new View(c);
        whiteCover.setBackgroundColor(0xFFFFFFFF);
        whiteCover.setAlpha(0f);
        stage.addView(whiteCover, match());
        overlay = new OverlayPreviewView(c);
        overlay.setLive(true);
        stage.addView(overlay, match());
        emptyLabel = Ui.label(c, "영상·사진을 추가하면 여기서 바로 재생됩니다", 13, Ui.MUTED);
        emptyLabel.setGravity(Gravity.CENTER);
        box.addView(emptyLabel, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        box.setOnClickListener(v -> toggle());

        LinearLayout controls = Ui.row(c);
        controls.setPadding(Ui.dp(c, 10), 0, Ui.dp(c, 14), 0);
        playButton = Ui.label(c, "▶", 20, 0xFFFFFFFF);
        playButton.setGravity(Gravity.CENTER);
        playButton.setOnClickListener(v -> toggle());
        controls.addView(playButton, new LayoutParams(Ui.dp(c, 40), Ui.dp(c, 40)));
        seek = new SeekBar(c);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (fromUser) showAt(p * 100_000L);
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
                wasPlaying = playing;
                pause();
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                if (wasPlaying) play();
            }
        });
        controls.addView(seek, Ui.weight(1));
        timeLabel = Ui.label(c, "0:00 / 0:00", 12, Ui.MUTED);
        controls.addView(timeLabel);
        addView(controls);

        videoView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                surface = new Surface(st);
                if (player != null) player.setSurface(surface);
                applyVideoTransform();
                if (project != null && !playing) showAt(globalUs);
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                applyVideoTransform();
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                if (player != null) player.setSurface(null);
                if (surface != null) surface.release();
                surface = null;
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {}
        });
    }

    private static FrameLayout.LayoutParams match() {
        return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    // ---------------- 편집 내용 반영 ----------------

    /** 편집 화면이 무언가 바꿀 때마다 부른다. 재생 위치는 유지한다. */
    void refresh(Project p) {
        project = p;
        layoutStage();
        Filters.Filter f = Filters.ALL[Math.max(0, Math.min(Filters.ALL.length - 1, p.filter))];
        ColorMatrixColorFilter cf = new ColorMatrixColorFilter(LiveLook.matrix(f));
        layerPaint.setColorFilter(cf);
        videoView.setLayerPaint(layerPaint);
        photoView.setColorFilter(cf);
        photoView.setScaleType(p.fill ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER);
        overlay.setLook(f);
        titleItem = null;
        if (p.title != null && !p.title.trim().isEmpty()) {
            titleItem = new Project.TextItem();
            titleItem.text = p.title;
            titleItem.font = p.titleFont;
            titleItem.color = p.titleColor;
            titleItem.style = p.titleStyle;
            titleItem.typing = p.titleTyping;
            titleItem.x = 0.5f;
            titleItem.y = 0.5f;
        }
        if (player != null) player.setVolume(p.originalVolume, p.originalVolume);
        prepareBgm();
        prepareSfx();
        emptyLabel.setVisibility(p.clips.isEmpty() ? VISIBLE : GONE);
        stage.setVisibility(p.clips.isEmpty() ? INVISIBLE : VISIBLE);

        long total = p.totalUs();
        seek.setMax((int) Math.max(1, total / 100_000));
        StringBuilder sig = new StringBuilder();
        for (Project.Clip c : p.clips) sig.append(c.uri).append('|').append(c.trimStartUs).append('|')
                .append(c.trimEndUs).append('|').append(c.photoUs).append(';');
        boolean timelineChanged = !sig.toString().equals(signature);
        signature = sig.toString();
        if (p.clips.isEmpty()) {
            pause();
            cur = -1;
            updateTime();
            return;
        }
        if (timelineChanged) {
            boolean was = playing;
            pause();
            globalUs = Math.min(globalUs, Math.max(0, total - 1));
            cur = -1;
            showAt(globalUs);
            if (was) play();
        } else if (!playing) {
            updateOverlay();
        }
        applyVideoTransform();
    }

    private void layoutStage() {
        int w = getResources().getDisplayMetrics().widthPixels;
        int boxH = project.portrait ? Ui.dp(getContext(), 300) : Math.round(w * 9f / 16f);
        float aspect = project.portrait ? 9f / 16f : 16f / 9f;
        int sw = w, sh = Math.round(w / aspect);
        if (sh > boxH) {
            sh = boxH;
            sw = Math.round(boxH * aspect);
        }
        if (box.getLayoutParams().height != boxH) {
            box.getLayoutParams().height = boxH;
            box.requestLayout();
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) stage.getLayoutParams();
        if (lp.width != sw || lp.height != sh) {
            lp.width = sw;
            lp.height = sh;
            stage.requestLayout();
        }
    }

    // ---------------- 재생 제어 ----------------

    void toggle() {
        if (playing) pause();
        else play();
    }

    void play() {
        if (project == null || project.clips.isEmpty()) return;
        if (globalUs >= project.totalUs() - 50_000) globalUs = 0;
        playing = true;
        playButton.setText("❚❚");
        cur = -1;
        showAt(globalUs);
        startBgm();
        main.removeCallbacks(tick);
        main.post(tick);
    }

    void pause() {
        playing = false;
        playButton.setText("▶");
        main.removeCallbacks(tick);
        if (player != null && prepared && player.isPlaying()) player.pause();
        if (bgmPlayer != null && bgmReady && bgmPlayer.isPlaying()) bgmPlayer.pause();
    }

    void release() {
        pause();
        if (player != null) player.release();
        player = null;
        if (bgmPlayer != null) bgmPlayer.release();
        bgmPlayer = null;
        if (pool != null) pool.release();
        pool = null;
        sfxIds.clear();
        worker.shutdownNow();
    }

    /** 타임라인 위치로 이동해 그 장면을 보여 준다(재생 중이면 거기서 이어서 재생). */
    private void showAt(long us) {
        if (project == null || project.clips.isEmpty()) return;
        long total = project.totalUs();
        globalUs = Math.max(0, Math.min(us, total - 1));
        int index = project.clips.size() - 1;
        long start = 0;
        for (int i = 0; i < project.clips.size(); i++) {
            long d = project.clips.get(i).durationUs();
            if (globalUs < start + d) {
                index = i;
                break;
            }
            start += d;
        }
        if (index == project.clips.size() - 1) start = project.clipStartUs(index);
        enterClip(index, globalUs - start, false);
    }

    private void enterClip(int index, long local, boolean withTransition) {
        Project.Clip c = project.clips.get(index);
        boolean changed = index != cur;
        cur = index;
        localUs = Math.max(0, local);
        if (c.type == Project.Clip.VIDEO) {
            photoView.setVisibility(GONE);
            videoView.setVisibility(VISIBLE);
            String u = c.uri.toString();
            if (!u.equals(loadedUri) || player == null) {
                loadVideo(c);
            } else if (prepared) {
                player.seekTo(c.trimStartUs / 1000 + localUs / 1000, MediaPlayer.SEEK_CLOSEST);
                if (playing) player.start();
                else if (player.isPlaying()) player.pause();
            }
        } else {
            if (player != null && prepared && player.isPlaying()) player.pause();
            videoView.setVisibility(INVISIBLE);
            photoView.setVisibility(VISIBLE);
            loadPhoto(c);
            photoStartReal = SystemClock.elapsedRealtime();
            photoStartLocal = localUs;
            kenBurns(c);
        }
        if (withTransition && changed) animateTransition(c.transition);
        updateOverlay();
        updateTime();
    }

    private void loadVideo(Project.Clip c) {
        prepared = false;
        loadedUri = c.uri.toString();
        try {
            if (player == null) {
                player = new MediaPlayer();
                player.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build());
            } else {
                player.reset();
            }
            player.setDataSource(getContext(), c.uri);
            if (surface != null) player.setSurface(surface);
            String uri = loadedUri;
            player.setOnPreparedListener(mp -> {
                if (!uri.equals(loadedUri)) return;
                prepared = true;
                mp.setVolume(project.originalVolume, project.originalVolume);
                if (cur >= 0 && cur < project.clips.size()) {
                    Project.Clip now = project.clips.get(cur);
                    if (now.uri.toString().equals(uri)) {
                        mp.seekTo(now.trimStartUs / 1000 + localUs / 1000, MediaPlayer.SEEK_CLOSEST);
                        if (playing) mp.start();
                    }
                }
            });
            player.setOnErrorListener((mp, what, extra) -> {
                Log.w(TAG, "player error " + what + "/" + extra);
                return true;
            });
            player.prepareAsync();
        } catch (Exception e) {
            Log.w(TAG, "load video failed", e);
        }
        measureVideo(c.uri);
    }

    private void measureVideo(Uri uri) {
        String key = uri.toString();
        if (videoSizes.containsKey(key)) {
            applyVideoTransform();
            return;
        }
        worker.execute(() -> {
            int[] size = {16, 9};
            MediaMetadataRetriever r = new MediaMetadataRetriever();
            try {
                r.setDataSource(getContext(), uri);
                int w = Integer.parseInt(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
                int h = Integer.parseInt(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
                String rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
                boolean swap = rot != null && (rot.equals("90") || rot.equals("270"));
                size = swap ? new int[]{h, w} : new int[]{w, h};
            } catch (Exception ignored) {
            } finally {
                try {
                    r.release();
                } catch (Exception ignored) {
                }
            }
            int[] s = size;
            main.post(() -> {
                videoSizes.put(key, s);
                applyVideoTransform();
            });
        });
    }

    /** TextureView는 영상을 뷰 크기로 늘려 그리므로, 꽉 채우기/여백 맞추기 비율로 되돌린다. */
    private void applyVideoTransform() {
        if (loadedUri == null || project == null) return;
        int[] s = videoSizes.get(loadedUri);
        float vw = videoView.getWidth(), vh = videoView.getHeight();
        if (s == null || vw <= 0 || vh <= 0) return;
        float k = project.fill ? Math.max(vw / s[0], vh / s[1]) : Math.min(vw / s[0], vh / s[1]);
        Matrix m = new Matrix();
        m.setScale(s[0] * k / vw, s[1] * k / vh, vw / 2f, vh / 2f);
        videoView.setTransform(m);
        videoView.invalidate();
    }

    private void loadPhoto(Project.Clip c) {
        String key = c.uri.toString();
        if (key.equals(photoUri)) return;
        photoUri = key;
        photoView.setImageBitmap(null);
        worker.execute(() -> {
            Bitmap b = MediaHelper.decode(getContext(), c.uri, 1600);
            main.post(() -> {
                if (key.equals(photoUri)) photoView.setImageBitmap(b);
            });
        });
    }

    private void kenBurns(Project.Clip c) {
        float k = c.kenBurns ? 1f + 0.10f * Math.min(1f, localUs / (float) Math.max(1, c.durationUs())) : 1f;
        photoView.setScaleX(k);
        photoView.setScaleY(k);
    }

    private void animateTransition(int t) {
        View content = videoView.getVisibility() == VISIBLE ? videoView : photoView;
        content.animate().cancel();
        if (t == Project.TR_NONE) {
            content.setAlpha(1f);
            return;
        }
        if (t == Project.TR_WHITE) {
            whiteCover.setAlpha(1f);
            whiteCover.animate().alpha(0f).setDuration(450).start();
            return;
        }
        content.setAlpha(0f);
        content.setTranslationX(t == Project.TR_SLIDE ? stage.getWidth() * 0.3f : 0f);
        float sc = t == Project.TR_ZOOM ? 1.15f : content.getScaleX();
        if (t == Project.TR_ZOOM) {
            content.setScaleX(sc);
            content.setScaleY(sc);
        }
        content.animate().alpha(1f).translationX(0f).setDuration(t == Project.TR_FADE ? 500 : 400)
                .withEndAction(() -> {
                    if (content == videoView) {
                        videoView.setScaleX(1f);
                        videoView.setScaleY(1f);
                    }
                }).start();
        if (t == Project.TR_ZOOM && content == videoView) {
            content.animate().scaleX(1f).scaleY(1f);
        }
    }

    // ---------------- 매 프레임 ----------------

    private void step() {
        if (cur < 0 || cur >= project.clips.size()) return;
        Project.Clip c = project.clips.get(cur);
        long prevGlobal = globalUs;
        if (c.type == Project.Clip.VIDEO) {
            if (prepared && player.isPlaying()) {
                localUs = player.getCurrentPosition() * 1000L - c.trimStartUs;
            }
        } else {
            localUs = photoStartLocal + (SystemClock.elapsedRealtime() - photoStartReal) * 1000L;
            kenBurns(c);
        }
        if (localUs >= c.durationUs() - 20_000) {
            int next = cur + 1;
            if (next >= project.clips.size()) {
                globalUs = project.totalUs();
                pause();
                updateOverlay();
                updateTime();
                return;
            }
            enterClip(next, 0, true);
        }
        globalUs = project.clipStartUs(cur) + Math.max(0, localUs);
        playSfx(prevGlobal, globalUs);
        updateOverlay();
        updateTime();
    }

    private void updateOverlay() {
        if (project == null || cur < 0 || cur >= project.clips.size()) {
            overlay.setContent(project, null, 0, null);
            return;
        }
        overlay.setTitle(titleItem, globalUs);
        float cover = 0f;
        if (project.letterbox) {   // 영화 모드: 시작·끝 페이드
            long total = project.totalUs();
            cover = Math.max(cover, 1f - globalUs / 900_000f);
            cover = Math.max(cover, 1f - (total - globalUs) / 900_000f);
        }
        overlay.setCover(Math.max(0f, cover));
        overlay.setContent(project, project.clips.get(cur), localUs, null);
    }

    private void updateTime() {
        if (project == null) return;
        seek.setProgress((int) (globalUs / 100_000));
        timeLabel.setText(Ui.clock(globalUs) + " / " + Ui.clock(project.totalUs()));
    }

    // ---------------- 배경음악 · 효과음 ----------------

    private void prepareBgm() {
        String u = project.bgm == null ? null : project.bgm.toString();
        if (u == null) {
            if (bgmPlayer != null) bgmPlayer.release();
            bgmPlayer = null;
            bgmUri = null;
            bgmReady = false;
            return;
        }
        if (u.equals(bgmUri) && bgmPlayer != null) {
            bgmPlayer.setVolume(project.bgmVolume, project.bgmVolume);
            return;
        }
        if (bgmPlayer != null) bgmPlayer.release();
        bgmUri = u;
        bgmReady = false;
        try {
            bgmPlayer = new MediaPlayer();
            bgmPlayer.setDataSource(getContext(), project.bgm);
            bgmPlayer.setLooping(true);
            bgmPlayer.setOnPreparedListener(mp -> {
                bgmReady = true;
                mp.setVolume(project.bgmVolume, project.bgmVolume);
                if (playing) startBgm();
            });
            bgmPlayer.prepareAsync();
        } catch (Exception e) {
            Log.w(TAG, "bgm failed", e);
            bgmPlayer = null;
        }
    }

    private void startBgm() {
        if (bgmPlayer == null || !bgmReady) return;
        int d = Math.max(1, bgmPlayer.getDuration());
        bgmPlayer.seekTo((int) ((globalUs / 1000) % d));
        bgmPlayer.setVolume(project.bgmVolume, project.bgmVolume);
        bgmPlayer.start();
    }

    private void prepareSfx() {
        if (project.sfx.isEmpty()) return;
        if (pool == null) {
            pool = new SoundPool.Builder().setMaxStreams(4).setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA).build()).build();
        }
        for (Project.Sfx s : project.sfx) {
            String key = s.uri.toString();
            if (sfxIds.containsKey(key)) continue;
            try {
                AssetFileDescriptor afd = "asset".equals(s.uri.getScheme())
                        ? getContext().getAssets().openFd(s.uri.getPath().substring(1))
                        : getContext().getContentResolver().openAssetFileDescriptor(s.uri, "r");
                if (afd == null) continue;
                sfxIds.put(key, pool.load(afd, 1));
                afd.close();
            } catch (Exception e) {
                Log.w(TAG, "sfx load failed " + key, e);
                sfxIds.put(key, 0);
            }
        }
    }

    private void playSfx(long from, long to) {
        if (pool == null || to <= from || to - from > 500_000) return;
        for (Project.Sfx s : project.sfx) {
            if (s.atUs >= from && s.atUs < to) {
                Integer id = sfxIds.get(s.uri.toString());
                if (id != null && id != 0) pool.play(id, s.volume, s.volume, 1, 0, 1f);
            }
        }
    }
}
