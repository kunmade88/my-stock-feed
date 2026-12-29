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
    /** 숨긴 영상 슬롯도 화면 표면(Surface)이 만들어지도록 완전히 0으로 두지 않는다. */
    private static final float HIDDEN = 0.004f;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final FrameLayout box;
    private final FrameLayout stage;
    private final Slot[] slots = new Slot[2];
    private int active;                    // 지금 보이는 영상 슬롯 (다른 하나는 다음 클립을 미리 준비)
    private final ImageView photoView;
    private final View whiteCover;
    private final Map<String, Bitmap> stickerBitmaps = new HashMap<>();
    private long stallSince;
    private final OverlayPreviewView overlay;
    private final TextView playButton, timeLabel, emptyLabel;
    private final SeekBar seek;
    private final Paint layerPaint = new Paint();
    private final Map<String, int[]> videoSizes = new HashMap<>();   // uri → {표시 폭, 표시 높이}
    private final Map<String, Integer> sfxIds = new HashMap<>();

    private Project project;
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
        for (int i = 0; i < 2; i++) {
            slots[i] = new Slot(c);
            stage.addView(slots[i].view, match());
            slots[i].view.setAlpha(HIDDEN);
        }
        photoView = new ImageView(c);
        photoView.setVisibility(GONE);
        stage.addView(photoView, match());
        whiteCover = new View(c);
        whiteCover.setBackgroundColor(0xFFFFFFFF);
        whiteCover.setAlpha(0f);
        stage.addView(whiteCover, match());
        overlay = new OverlayPreviewView(c);
        overlay.setLive(true);
        overlay.setStickerSource(this::stickerBitmap);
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
        for (Slot sl : slots) sl.view.setLayerPaint(layerPaint);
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
        for (Slot sl : slots) if (sl.mp != null) sl.mp.setVolume(p.originalVolume, p.originalVolume);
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

    /** 지정한 시각으로 이동(재생 상태 유지). */
    void seekTo(long us) {
        showAt(us);
        updateTime();
    }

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
        for (Slot sl : slots) sl.pause();
        if (bgmPlayer != null && bgmReady && bgmPlayer.isPlaying()) bgmPlayer.pause();
    }

    void release() {
        pause();
        for (Slot sl : slots) sl.release();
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
        int prev = cur;
        boolean changed = index != cur;
        Project.Clip prevClip = prev >= 0 && prev < project.clips.size() ? project.clips.get(prev) : null;
        cur = index;
        localUs = Math.max(0, local);
        stallSince = 0;
        int transition = withTransition && changed ? c.transition : Project.TR_NONE;
        main.removeCallbacks(preloadTask);
        settle(prevClip != null && prevClip.type == Project.Clip.VIDEO);
        if (c.type == Project.Clip.VIDEO) {
            Slot other = slots[1 - active];
            Slot old = slots[active];
            if (changed && other.isReadyFor(index, c)) {
                active = 1 - active;          // 미리 준비해 둔 슬롯으로 바로 넘긴다 → 끊김 없음
                if (local > 50_000) other.seek(c, localUs);
            } else {
                old.load(index, c, localUs);
                other = old;                  // (이름 정리: 아래에서 old는 이전 화면)
                old = null;
            }
            Slot now = slots[active];
            if (playing) now.start();
            showVideo(now, old, prevClip, transition);
        } else {
            for (Slot sl : slots) sl.pause();
            boolean fromPhoto = prevClip != null && prevClip.type == Project.Clip.PHOTO;
            loadPhoto(c);
            photoStartReal = SystemClock.elapsedRealtime();
            photoStartLocal = localUs;
            kenBurns(c);
            photoView.setVisibility(VISIBLE);
            photoView.animate().cancel();
            if (transition != Project.TR_NONE && !fromPhoto) {
                photoView.setAlpha(0f);
                photoView.animate().alpha(1f).setDuration(TRANSITION_MS).start();
            } else {
                photoView.setAlpha(1f);
            }
            if (transition == Project.TR_WHITE || (transition != Project.TR_NONE && fromPhoto)) dip(transition);
        }
        // 전환이 끝난 뒤에 다음 클립을 준비한다(전환 중인 이전 화면을 재사용하면 깜빡임·끊김이 생김)
        main.postDelayed(preloadTask, transition == Project.TR_NONE ? 0 : TRANSITION_MS + 80);
        updateOverlay();
        updateTime();
    }

    private static final long TRANSITION_MS = 400;
    private final Runnable preloadTask = this::preloadNext;

    /** 진행 중인 전환을 끝내고, 보이는 영상은 지금 슬롯 하나만 남긴다(다른 영상이 겹쳐 보이지 않게). */
    private void settle(boolean activeVisible) {
        slots[active].view.setAlpha(activeVisible ? 1f : HIDDEN);
        for (int i = 0; i < 2; i++) {
            Slot sl = slots[i];
            if (i == active) {
                sl.view.animate().cancel();
                sl.view.setAlpha(activeVisible ? 1f : HIDDEN);
            } else {
                sl.view.animate().cancel();
            }
            sl.view.setTranslationX(0f);
            sl.view.setScaleX(1f);
            sl.view.setScaleY(1f);
            if (i != active) {
                sl.view.setAlpha(HIDDEN);
                sl.pause();
            }
        }
    }

    /** 다음 클립이 영상이면 쉬고 있는 슬롯에서 미리 열어 첫 장면까지 맞춰 둔다. */
    private void preloadNext() {
        int next = cur + 1;
        if (next >= project.clips.size()) return;
        Project.Clip n = project.clips.get(next);
        if (n.type != Project.Clip.VIDEO) return;
        Slot spare = slots[1 - active];
        Project.Clip now = project.clips.get(cur);
        if (now.type == Project.Clip.PHOTO) {
            // 지금 사진이면 두 슬롯 모두 쉬는 중: 보이던 슬롯이 아닌 쪽을 쓴다
            spare = slots[1 - active];
        }
        if (!spare.isFor(next, n)) spare.load(next, n, 0);
    }

    /** 영상 슬롯을 보이게 하고 이전 화면을 전환 효과로 치운다. */
    private void showVideo(Slot now, Slot old, Project.Clip prevClip, int transition) {
        boolean fromPhoto = prevClip != null && prevClip.type == Project.Clip.PHOTO;
        now.view.animate().cancel();
        now.view.setTranslationX(0f);
        now.view.setScaleX(1f);
        now.view.setScaleY(1f);
        if (fromPhoto) {
            now.view.setAlpha(1f);
            if (transition != Project.TR_NONE && transition != Project.TR_WHITE) {
                photoView.animate().alpha(0f).setDuration(TRANSITION_MS).withEndAction(() -> photoView.setVisibility(GONE)).start();
            } else {
                photoView.setVisibility(GONE);
            }
            if (old != null) old.view.setAlpha(HIDDEN);
            if (transition == Project.TR_WHITE) dip(transition);
            return;
        }
        photoView.setVisibility(GONE);
        if (old == null) {
            Slot spare = slots[1 - active];
            spare.view.animate().cancel();
            spare.view.setAlpha(HIDDEN);
            spare.pause();
        }
        if (old == null || transition == Project.TR_NONE || transition == Project.TR_WHITE || transition == Project.TR_FADE) {
            now.view.setAlpha(1f);
            if (old != null) {
                old.view.setAlpha(HIDDEN);
                old.pause();
            }
            if (transition == Project.TR_WHITE || transition == Project.TR_FADE) dip(transition);
            return;
        }
        // 디졸브·슬라이드·줌: 내보내기처럼 이전 장면은 마지막 화면에서 멈추고(소리도 멈춤) 새 장면이 덮는다
        old.pause();
        boolean newOnTop = indexOf(now) > indexOf(old);
        Slot top = newOnTop ? now : old;
        Slot bottom = newOnTop ? old : now;
        bottom.view.setAlpha(1f);
        top.view.setAlpha(newOnTop ? HIDDEN : 1f);
        float w = stage.getWidth();
        android.view.ViewPropertyAnimator anim = top.view.animate().setDuration(TRANSITION_MS);
        if (newOnTop) {
            if (transition == Project.TR_SLIDE) top.view.setTranslationX(w);
            if (transition == Project.TR_ZOOM) {
                top.view.setScaleX(1.2f);
                top.view.setScaleY(1.2f);
            }
            anim.alpha(1f).translationX(0f).scaleX(1f).scaleY(1f).withEndAction(() -> {
                old.view.setAlpha(HIDDEN);
                old.pause();
            });
        } else {
            anim.alpha(HIDDEN);
            if (transition == Project.TR_SLIDE) anim.translationX(-w);
            if (transition == Project.TR_ZOOM) anim.scaleX(1.2f).scaleY(1.2f);
            anim.withEndAction(() -> {
                old.pause();
                old.view.setTranslationX(0f);
                old.view.setScaleX(1f);
                old.view.setScaleY(1f);
            });
        }
        anim.start();
    }

    private int indexOf(Slot s) {
        return stage.indexOfChild(s.view);
    }

    /** 페이드(검정)·화이트: 덮개를 씌웠다 걷는다. */
    private void dip(int transition) {
        whiteCover.animate().cancel();
        whiteCover.setBackgroundColor(transition == Project.TR_WHITE ? 0xFFFFFFFF : 0xFF000000);
        whiteCover.setAlpha(1f);
        whiteCover.animate().alpha(0f).setDuration(transition == Project.TR_WHITE ? 450 : 550).start();
    }

    /** 영상 슬롯: TextureView + MediaPlayer 한 쌍. */
    private final class Slot {
        final TextureView view;
        MediaPlayer mp;
        Surface surface;
        String uri;
        int clipIndex = -1;
        long trimKey = -1;
        boolean prepared, seeked;
        long pendingSeekMs = -1;

        Slot(Context c) {
            view = new TextureView(c);
            view.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                @Override
                public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                    surface = new Surface(st);
                    if (mp != null) mp.setSurface(surface);
                    applyTransform();
                    if (project != null && !playing && Slot.this == slots[active]) showAt(globalUs);
                }

                @Override
                public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                    applyTransform();
                }

                @Override
                public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                    if (mp != null) mp.setSurface(null);
                    if (surface != null) surface.release();
                    surface = null;
                    return true;
                }

                @Override
                public void onSurfaceTextureUpdated(SurfaceTexture st) {}
            });
        }

        boolean isFor(int index, Project.Clip c) {
            return clipIndex == index && c.uri.toString().equals(uri) && trimKey == c.trimStartUs;
        }

        boolean isReadyFor(int index, Project.Clip c) {
            return isFor(index, c) && prepared && seeked;
        }

        void load(int index, Project.Clip c, long local) {
            clipIndex = index;
            trimKey = c.trimStartUs;
            long target = (c.trimStartUs + local) / 1000;
            if (c.uri.toString().equals(uri) && mp != null && prepared) {
                seekMs(target);
                return;
            }
            uri = c.uri.toString();
            prepared = false;
            seeked = false;
            pendingSeekMs = target;
            try {
                if (mp == null) {
                    mp = new MediaPlayer();
                    mp.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build());
                } else {
                    mp.reset();
                }
                mp.setDataSource(getContext(), c.uri);
                if (surface != null) mp.setSurface(surface);
                String myUri = uri;
                mp.setOnPreparedListener(p -> {
                    if (!myUri.equals(uri)) return;
                    prepared = true;
                    p.setVolume(project.originalVolume, project.originalVolume);
                    seekMs(pendingSeekMs);
                });
                mp.setOnSeekCompleteListener(p -> {
                    seeked = true;
                    if (Slot.this == slots[active] && playing && cur == clipIndex && !p.isPlaying()) p.start();
                });
                mp.setOnCompletionListener(p -> {
                    // 영상 파일이 메타데이터 길이보다 먼저 끝나는 경우(2→3번째에서 멈추던 원인) 바로 다음 클립으로
                    int idx = clipIndex;
                    if (Slot.this == slots[active] && playing && cur == idx) main.post(() -> advanceFrom(idx));
                });
                mp.setOnErrorListener((p, what, extra) -> {
                    Log.w(TAG, "player error " + what + "/" + extra);
                    int idx = clipIndex;
                    if (Slot.this == slots[active] && playing && cur == idx) main.post(() -> advanceFrom(idx));
                    return true;
                });
                mp.prepareAsync();
            } catch (Exception e) {
                Log.w(TAG, "load video failed", e);
                prepared = false;
            }
            measureVideo(c.uri, this);
        }

        void seek(Project.Clip c, long local) {
            seekMs((c.trimStartUs + local) / 1000);
        }

        private void seekMs(long ms) {
            pendingSeekMs = ms;
            if (mp == null || !prepared) return;
            seeked = false;
            mp.seekTo(Math.max(0, ms), MediaPlayer.SEEK_CLOSEST);
        }

        void start() {
            if (mp != null && prepared && seeked && !mp.isPlaying()) mp.start();
            // 준비 중이면 seek 완료 때 시작된다
        }

        void pause() {
            if (mp != null && prepared && mp.isPlaying()) mp.pause();
        }

        boolean isPlaying() {
            return mp != null && prepared && mp.isPlaying();
        }

        long positionUs() {
            return mp == null || !prepared ? -1 : mp.getCurrentPosition() * 1000L;
        }

        void release() {
            if (mp != null) mp.release();
            mp = null;
            uri = null;
            clipIndex = -1;
            prepared = false;
        }

        void applyTransform() {
            if (uri == null || project == null) return;
            int[] s = videoSizes.get(uri);
            float vw = view.getWidth(), vh = view.getHeight();
            if (s == null || vw <= 0 || vh <= 0) return;
            float k = project.fill ? Math.max(vw / s[0], vh / s[1]) : Math.min(vw / s[0], vh / s[1]);
            Matrix m = new Matrix();
            m.setScale(s[0] * k / vw, s[1] * k / vh, vw / 2f, vh / 2f);
            view.setTransform(m);
            view.invalidate();
        }
    }

    private void measureVideo(Uri uri, Slot slot) {
        String key = uri.toString();
        if (videoSizes.containsKey(key)) {
            slot.applyTransform();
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
                for (Slot sl : slots) sl.applyTransform();
            });
        });
    }

    private void applyVideoTransform() {
        for (Slot sl : slots) sl.applyTransform();
    }

    private Bitmap stickerBitmap(Project.Sticker s) {
        String key = s.uri.toString();
        if (stickerBitmaps.containsKey(key)) return stickerBitmaps.get(key);
        stickerBitmaps.put(key, null);
        worker.execute(() -> {
            Bitmap b = MediaHelper.decode(getContext(), s.uri, 512);
            main.post(() -> {
                stickerBitmaps.put(key, b);
                overlay.invalidate();
            });
        });
        return null;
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

    // ---------------- 매 프레임 ----------------

    private void step() {
        if (cur < 0 || cur >= project.clips.size()) return;
        Project.Clip c = project.clips.get(cur);
        long prevGlobal = globalUs;
        if (c.type == Project.Clip.VIDEO) {
            Slot sl = slots[active];
            if (sl.isPlaying()) {
                localUs = sl.positionUs() - c.trimStartUs;
                stallSince = 0;
            } else if (sl.prepared && sl.seeked) {
                // 준비가 끝났는데 재생이 안 되는 상태가 0.4초 넘게 이어지면 끝난 것으로 본다(멈춤 방지)
                long now = SystemClock.elapsedRealtime();
                if (stallSince == 0) {
                    stallSince = now;
                    sl.start();
                } else if (now - stallSince > 400) {
                    advance();
                    return;
                }
            }
        } else {
            localUs = photoStartLocal + (SystemClock.elapsedRealtime() - photoStartReal) * 1000L;
            kenBurns(c);
        }
        if (localUs >= c.durationUs() - 30_000) {
            advance();
            return;
        }
        globalUs = project.clipStartUs(cur) + Math.max(0, localUs);
        playSfx(prevGlobal, globalUs);
        updateOverlay();
        updateTime();
    }

    /** idx번째 클립이 끝났을 때만 넘어간다(완료 알림과 매 프레임 검사가 겹쳐 두 칸 건너뛰지 않게). */
    private void advanceFrom(int idx) {
        if (cur == idx) advance();
    }

    /** 다음 클립으로. 마지막이면 멈춘다. */
    private void advance() {
        if (!playing || project == null) return;
        long prevGlobal = globalUs;
        int next = cur + 1;
        if (next >= project.clips.size()) {
            globalUs = project.totalUs();
            pause();
            updateOverlay();
            updateTime();
            return;
        }
        enterClip(next, 0, true);
        globalUs = project.clipStartUs(cur);
        playSfx(prevGlobal, globalUs + 1);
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
