package com.max.dualframe;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 프로젝트를 하나의 mp4로 만든다.
 * 1단계 소리(AudioMixer) → 2단계 영상: 클립 디코딩(자르기) / 사진 → 클립 화면(FBO) → 장면 전환 합성 →
 * 필터 → 영화 띠 → 글자·스티커 → H.264 인코딩.
 */
final class VlogExporter implements Runnable {
    interface Listener {
        void onProgress(int percent);

        void onFinished(boolean saved, String message);
    }

    private static final String TAG = "VlogExporter";
    private static final long TITLE_US = 4_000_000;
    private static final long PHOTO_FRAME_US = 33_333;
    private static final long TEXT_FADE_US = 200_000;
    private static final long CINEMA_FADE_US = 900_000;
    private static final int AUDIO_SHARE = 12;

    private static final String VERTEX =
            "uniform mat4 uTexMatrix;\n" +
            "attribute vec4 aPos;\n" +
            "attribute vec4 aTex;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "  gl_Position = aPos;\n" +
            "  vTex = (uTexMatrix * aTex).xy;\n" +
            "}\n";
    private static final String FRAGMENT_OES =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "varying vec2 vTex;\n" +
            "uniform samplerExternalOES sTex;\n" +
            "void main() {\n" +
            "  gl_FragColor = texture2D(sTex, vTex);\n" +
            "}\n";
    private static final String FRAGMENT_2D =
            "precision mediump float;\n" +
            "varying vec2 vTex;\n" +
            "uniform sampler2D sTex;\n" +
            "uniform float uAlpha;\n" +
            "void main() {\n" +
            "  gl_FragColor = texture2D(sTex, vTex) * uAlpha;\n" +
            "}\n";
    private static final String VERTEX_COLOR =
            "attribute vec4 aPos;\n" +
            "void main() {\n" +
            "  gl_Position = aPos;\n" +
            "}\n";
    private static final String FRAGMENT_COLOR =
            "precision mediump float;\n" +
            "uniform vec4 uColor;\n" +
            "void main() {\n" +
            "  gl_FragColor = uColor;\n" +
            "}\n";
    /** 카메라 필터 셰이더를 2D 텍스처용으로 바꿔 그대로 쓴다(촬영 화면과 같은 색감). */
    static final String FRAGMENT_FILTER = Pipeline.FRAGMENT_OES
            .replace("#extension GL_OES_EGL_image_external : require\n", "")
            .replace("samplerExternalOES", "sampler2D");

    private static final float[] IDENTITY = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
    private static final float[] FULL_QUAD = {-1, -1, 1, -1, -1, 1, 1, 1};
    private static final float[] FULL_TEX = {0, 0, 1, 0, 0, 1, 1, 1};
    /** 비트맵은 첫 줄이 t=0이므로 위아래를 뒤집어 붙인다. */
    private static final float[] BITMAP_TEX = {0, 1, 1, 1, 0, 0, 1, 0};

    private final Context context;
    private final Project project;
    private final Listener listener;
    private final int outW, outH;
    private final long totalUs;
    /** null이 아니면 미리보기: 절반 해상도로 이 파일에 쓴다(갤러리에 저장하지 않음). */
    private final java.io.File previewFile;
    private final int bitRate;
    private volatile boolean cancelled;

    // GL
    private EglCore egl;
    private EGLSurface encoderSurface;
    private int oesProgram, oesPos, oesTex, oesMatrix;
    private int texProgram, texPos, texTex, texMatrix, texAlpha;
    private int colorProgram, colorPos, colorColor;
    private int filterProgram, fPos, fTex, fFrame, fMatrix, fDirX, fDirY, fTone, fColor, fShadow, fHighlight,
            fSeed, fLines, fFx;
    private final int[][] content = new int[2][];   // {fbo, tex}
    private int[] compose;
    private final FloatBuffer posBuf = GlUtil.floatBuffer(8);
    private final FloatBuffer texBuf = GlUtil.floatBuffer(8);
    private final FloatBuffer frameBuf = GlUtil.floatBuffer(8);
    private final float[] stMatrix = new float[16];
    private int frameCounter;

    // 글자·스티커 텍스처 캐시
    private final TextOverlay textOverlay = new TextOverlay();
    private final LinkedHashMap<String, int[]> textCache = new LinkedHashMap<String, int[]>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, int[]> e) {
            if (size() > 24) {
                GLES20.glDeleteTextures(1, new int[]{e.getValue()[0]}, 0);
                return true;
            }
            return false;
        }
    };
    private final Map<String, int[]> stickerCache = new HashMap<>();

    // 디코더 → SurfaceTexture
    private final Object frameLock = new Object();
    private boolean frameAvailable;

    // 진행 중인 출력
    private MediaCodec encoder;
    private final MediaCodec.BufferInfo encInfo = new MediaCodec.BufferInfo();
    private int videoTrack = -1;
    private MuxerSink sink;
    private long lastPtsUs = -1;

    VlogExporter(Context context, Project snapshot, Listener listener) {
        this(context, snapshot, listener, null);
    }

    VlogExporter(Context context, Project snapshot, Listener listener, java.io.File previewFile) {
        this.context = context.getApplicationContext();
        this.project = snapshot;
        this.listener = listener;
        this.previewFile = previewFile;
        int longSide = previewFile != null ? 960 : 1920, shortSide = previewFile != null ? 540 : 1080;
        this.outW = snapshot.portrait ? shortSide : longSide;
        this.outH = snapshot.portrait ? longSide : shortSide;
        this.bitRate = previewFile != null ? 4_000_000 : 16_000_000;
        this.totalUs = Math.max(1, snapshot.totalUs());
    }

    void cancel() {
        cancelled = true;
    }

    private static final class CancelledException extends Exception {
    }

    @Override
    public void run() {
        AudioMixer audio = null;
        boolean[] result = {false};
        try {
            audio = new AudioMixer();
            if (!audio.mix(context, project, pos -> report(pos * AUDIO_SHARE / totalUs))) {
                throw new CancelledException();
            }
            AudioMixer done = audio;
            audio.release();
            audio = null;

            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            int tracks = done.outputFormat != null ? 2 : 1;
            sink = previewFile != null
                    ? new MuxerSink(previewFile, "preview", tracks, (s, saved) -> result[0] = saved)
                    : new MuxerSink(context.getContentResolver(), "Vlog_" + stamp + ".mp4", "vlog", tracks,
                    (s, saved) -> result[0] = saved);
            if (done.outputFormat != null) {
                int track = sink.addTrack(done.outputFormat);
                for (AudioMixer.Sample s : done.samples) sink.writeSample(track, s.data, s.info);
                done.samples.clear();
                sink.finishTrack();
            }
            encodeVideo();
            MuxerSink finished = sink;
            sink = null;
            finished.finishTrack();
            String ok = previewFile != null ? "미리보기 준비 완료" : "Movies/DualFrame 에 저장했습니다";
            listener.onFinished(result[0], result[0] ? ok : "영상을 만들지 못했습니다");
        } catch (CancelledException e) {
            cleanupOnError(audio);
            listener.onFinished(false, "취소했습니다");
        } catch (Throwable e) {
            Log.e(TAG, "export failed", e);
            cleanupOnError(audio);
            listener.onFinished(false, "내보내기 실패: " + e.getMessage());
        }
    }

    private void cleanupOnError(AudioMixer audio) {
        if (audio != null) audio.release();
        if (sink != null) sink.abort();
        sink = null;
    }

    private int lastPercent = -1;

    private boolean report(long percent) {
        int p = (int) Math.max(0, Math.min(100, percent));
        if (p != lastPercent) {
            lastPercent = p;
            listener.onProgress(p);
        }
        return !cancelled;
    }

    // ---------------- 영상 ----------------

    private void encodeVideo() throws Exception {
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        Surface input = encoder.createInputSurface();
        encoder.start();

        HandlerThread cbThread = new HandlerThread("vlog-frames");
        cbThread.start();
        SurfaceTexture st = null;
        Surface decodeSurface = null;
        int oesTexture = 0;
        try {
            egl = new EglCore();
            encoderSurface = egl.createWindowSurface(input);
            egl.makeCurrent(encoderSurface);
            initGl();
            oesTexture = GlUtil.createOesTexture();
            st = new SurfaceTexture(oesTexture);
            st.setOnFrameAvailableListener(t -> {
                synchronized (frameLock) {
                    frameAvailable = true;
                    frameLock.notifyAll();
                }
            }, new Handler(cbThread.getLooper()));
            decodeSurface = new Surface(st);

            long timelineUs = 0;
            for (int ci = 0; ci < project.clips.size(); ci++) {
                Project.Clip clip = project.clips.get(ci);
                if (clip.type == Project.Clip.PHOTO) {
                    renderPhotoClip(ci, clip, timelineUs);
                } else {
                    renderVideoClip(ci, clip, timelineUs, st, decodeSurface, oesTexture);
                }
                timelineUs += clip.durationUs();
            }
            encoder.signalEndOfInputStream();
            drainEncoder(true);
        } finally {
            if (decodeSurface != null) decodeSurface.release();
            if (st != null) st.release();
            cbThread.quitSafely();
            if (egl != null) {
                if (encoderSurface != null) {
                    egl.makeCurrent(encoderSurface);
                    releaseGl();
                    egl.releaseSurface(encoderSurface);
                }
                egl.release();
                egl = null;
            }
            try {
                encoder.stop();
            } catch (RuntimeException ignored) {
            }
            encoder.release();
            input.release();
        }
    }

    private void renderVideoClip(int ci, Project.Clip clip, long timelineUs, SurfaceTexture st, Surface decodeSurface,
                                 int oesTexture) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec decoder = null;
        try {
            ex.setDataSource(context, clip.uri, null);
            int vt = -1;
            MediaFormat vf = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    vt = i;
                    vf = f;
                    break;
                }
            }
            if (vt < 0) {
                Log.w(TAG, "no video track: " + clip.uri);
                return;
            }
            ex.selectTrack(vt);
            if (clip.trimStartUs > 0) ex.seekTo(clip.trimStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            int rotation = vf.containsKey(MediaFormat.KEY_ROTATION) ? vf.getInteger(MediaFormat.KEY_ROTATION) : 0;
            rotation = ((rotation % 360) + 360) % 360;
            float[][] geo = fitGeometry(vf.getInteger(MediaFormat.KEY_WIDTH), vf.getInteger(MediaFormat.KEY_HEIGHT),
                    rotation, false);

            decoder = MediaCodec.createDecoderByType(vf.getString(MediaFormat.KEY_MIME));
            decoder.configure(vf, decodeSurface, null, 0);
            decoder.start();
            long dur = clip.durationUs();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false, outputDone = false;
            while (!outputDone) {
                if (cancelled) throw new CancelledException();
                if (!inputDone) {
                    int idx = decoder.dequeueInputBuffer(10_000);
                    if (idx >= 0) {
                        ByteBuffer buf = decoder.getInputBuffer(idx);
                        int n = ex.readSampleData(buf, 0);
                        if (n < 0 || ex.getSampleTime() > clip.trimEndUs + 500_000) {
                            decoder.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            decoder.queueInputBuffer(idx, 0, n, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int out = decoder.dequeueOutputBuffer(info, 10_000);
                if (out < 0) continue;
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true;
                long t = info.presentationTimeUs - clip.trimStartUs;   // 클립 안의 시각
                boolean render = info.size > 0 && t >= 0 && t < dur;
                if (info.size > 0 && t >= dur) outputDone = true;
                decoder.releaseOutputBuffer(out, render);
                if (!render) continue;
                awaitFrame();
                st.updateTexImage();
                st.getTransformMatrix(stMatrix);
                long pts = timelineUs + t;
                if (pts <= lastPtsUs) continue;
                bindFbo(content[ci % 2]);
                GLES20.glClearColor(0f, 0f, 0f, 1f);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                drawQuad(oesProgram, oesPos, oesTex, oesMatrix, -1, stMatrix, geo[0], geo[1],
                        GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture, 1f);
                emitFrame(ci, clip, t, pts);
            }
        } finally {
            if (decoder != null) {
                try {
                    decoder.stop();
                } catch (RuntimeException ignored) {
                }
                decoder.release();
            }
            ex.release();
        }
    }

    private void renderPhotoClip(int ci, Project.Clip clip, long timelineUs) throws Exception {
        Bitmap bmp = loadBitmap(clip.uri, 2048);
        int tex = 0;
        try {
            float[][] geo = null;
            if (bmp != null) {
                tex = uploadTexture(bmp);
                geo = fitGeometry(bmp.getWidth(), bmp.getHeight(), 0, true);
            }
            long dur = clip.durationUs();
            for (long t = 0; t < dur; t += PHOTO_FRAME_US) {
                if (cancelled) throw new CancelledException();
                long pts = timelineUs + t;
                if (pts <= lastPtsUs) continue;
                bindFbo(content[ci % 2]);
                GLES20.glClearColor(0f, 0f, 0f, 1f);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                if (geo != null) {
                    float[] pos = geo[0];
                    if (clip.kenBurns) {
                        // 천천히 확대하며 살짝 이동(Ken Burns). 클립마다 방향을 바꾼다.
                        float p = t / (float) dur;
                        float s = 1f + 0.10f * p;
                        float dx = (ci % 2 == 0 ? 1 : -1) * 0.03f * p;
                        pos = transform(geo[0], s, dx, 0f);
                    }
                    drawQuad(texProgram, texPos, texTex, texMatrix, texAlpha, IDENTITY, pos, geo[1],
                            GLES20.GL_TEXTURE_2D, tex, 1f);
                }
                emitFrame(ci, clip, t, pts);
            }
        } finally {
            if (tex != 0) GLES20.glDeleteTextures(1, new int[]{tex}, 0);
            if (bmp != null) bmp.recycle();
        }
    }

    /** 클립 화면(FBO)이 그려진 뒤: 장면 전환 → 필터 → 띠·페이드 → 글자·스티커 → 인코더. */
    private void emitFrame(int ci, Project.Clip clip, long t, long pts) {
        long dur = clip.durationUs();
        int[] cur = content[ci % 2];
        int[] prev = content[(ci + 1) % 2];

        // 1) 장면 전환 합성
        bindFbo(compose);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        int tr = ci > 0 ? clip.transition : Project.TR_NONE;
        long trLen = transitionLength(ci);
        if (trLen > 0 && t < trLen && (tr == Project.TR_DISSOLVE || tr == Project.TR_SLIDE || tr == Project.TR_ZOOM)) {
            float e = ease(t / (float) trLen);
            if (tr == Project.TR_DISSOLVE) {
                drawTex(prev[1], FULL_QUAD, FULL_TEX, 1f);
                drawTex(cur[1], FULL_QUAD, FULL_TEX, e);
            } else if (tr == Project.TR_SLIDE) {
                drawTex(prev[1], transform(FULL_QUAD, 1f, -2f * e, 0f), FULL_TEX, 1f);
                drawTex(cur[1], transform(FULL_QUAD, 1f, 2f * (1f - e), 0f), FULL_TEX, 1f);
            } else {
                drawTex(cur[1], transform(FULL_QUAD, 1.12f - 0.12f * e, 0f, 0f), FULL_TEX, 1f);
                drawTex(prev[1], transform(FULL_QUAD, 1f + 0.35f * e, 0f, 0f), FULL_TEX, 1f - e);
            }
        } else {
            drawTex(cur[1], FULL_QUAD, FULL_TEX, 1f);
        }
        GLES20.glDisable(GLES20.GL_BLEND);

        // 2) 필터를 입혀 인코더 화면으로
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, outW, outH);
        drawFiltered(compose[1]);

        // 3) 페이드(검정/흰색), 영화 띠
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        float half = trLen / 2f;
        if ((tr == Project.TR_FADE || tr == Project.TR_WHITE) && half > 0 && t < half) {
            fillColor(tr == Project.TR_WHITE ? 1f : 0f, 1f - t / half, FULL_QUAD);
        }
        if (ci + 1 < project.clips.size()) {
            int nextTr = project.clips.get(ci + 1).transition;
            float nh = transitionLength(ci + 1) / 2f;
            if ((nextTr == Project.TR_FADE || nextTr == Project.TR_WHITE) && nh > 0 && dur - t < nh) {
                fillColor(nextTr == Project.TR_WHITE ? 1f : 0f, 1f - (dur - t) / nh, FULL_QUAD);
            }
        }
        if (project.letterbox) {
            float visibleH = project.portrait ? outW * 1.25f : outW / 2.39f;   // 세로는 4:5 화면
            float bar = Math.max(0f, (outH - visibleH) / 2f) / outH * 2f;      // NDC 높이
            if (bar > 0) {
                fillColor(0f, 1f, new float[]{-1, -1, 1, -1, -1, -1 + bar, 1, -1 + bar});
                fillColor(0f, 1f, new float[]{-1, 1 - bar, 1, 1 - bar, -1, 1, 1, 1});
            }
            // 영화처럼 처음엔 검은 화면에서 밝아지고, 끝에서 어두워진다.
            if (pts < CINEMA_FADE_US) fillColor(0f, 1f - pts / (float) CINEMA_FADE_US, FULL_QUAD);
            long left = totalUs - pts;
            if (left < CINEMA_FADE_US) fillColor(0f, 1f - left / (float) CINEMA_FADE_US, FULL_QUAD);
        }

        // 4) 스티커 → 글자
        for (Project.Sticker s : clip.stickers) {
            long end = clip.stickerEnd(s);
            if (t < s.startUs || t >= end) continue;
            drawSticker(s, t - s.startUs, end - t);
        }
        String title = project.title == null ? "" : project.title.trim();
        if (!title.isEmpty() && pts < TITLE_US) {
            Project.TextItem ti = new Project.TextItem();
            ti.text = title;
            ti.font = project.titleFont;
            ti.color = project.titleColor;
            ti.style = project.titleStyle;
            ti.typing = project.titleTyping;
            ti.x = 0.5f;
            ti.y = 0.5f;
            drawText(ti, 0.09f, pts, TITLE_US - pts);
        }
        for (Project.TextItem ti : clip.texts) {
            long end = clip.textEnd(ti);
            if (t < ti.startUs || t >= end || ti.text == null || ti.text.trim().isEmpty()) continue;
            drawText(ti, ti.sizeFrac(), t - ti.startUs, end - t);
        }
        GLES20.glDisable(GLES20.GL_BLEND);

        egl.setPresentationTime(encoderSurface, pts * 1000);
        egl.swapBuffers(encoderSurface);
        lastPtsUs = pts;
        frameCounter++;
        drainEncoder(false);
        report(AUDIO_SHARE + pts * (100 - AUDIO_SHARE) / totalUs);
    }

    /** 장면 전환 길이: 기본 0.6초, 짧은 클립에선 앞뒤 클립 길이의 절반까지. */
    private long transitionLength(int ci) {
        if (ci <= 0 || ci >= project.clips.size()) return 0;
        Project.Clip c = project.clips.get(ci);
        if (c.transition == Project.TR_NONE) return 0;
        long a = project.clips.get(ci - 1).durationUs() / 2, b = c.durationUs() / 2;
        return Math.min(Project.TRANSITION_US, Math.min(a, b));
    }

    private static float ease(float x) {
        x = Math.max(0f, Math.min(1f, x));
        return x * x * (3f - 2f * x);
    }

    private static float[] transform(float[] q, float scale, float dx, float dy) {
        float[] r = new float[8];
        for (int i = 0; i < 8; i += 2) {
            r[i] = q[i] * scale + dx;
            r[i + 1] = q[i + 1] * scale + dy;
        }
        return r;
    }

    /**
     * 원본(srcW×srcH, 회전 rotation)을 출력 비율에 맞추는 {위치 NDC, 텍스처 좌표}.
     * fill이면 가운데를 잘라 꽉 채우고, 아니면 전체를 보이게 하고 남는 곳은 검정.
     */
    private float[][] fitGeometry(int srcW, int srcH, int rotation, boolean bitmap) {
        float outAspect = outW / (float) outH;
        float[] tex;
        float[] pos;
        if (project.fill) {
            pos = FULL_QUAD.clone();
            tex = FrameGeometry.cropTexCoords(srcW, srcH, rotation, outAspect);
        } else {
            boolean swap = rotation == 90 || rotation == 270;
            float inAspect = swap ? srcH / (float) srcW : srcW / (float) srcH;
            float sx = 1f, sy = 1f;
            if (inAspect > outAspect) sy = outAspect / inAspect;
            else sx = inAspect / outAspect;
            pos = new float[]{-sx, -sy, sx, -sy, -sx, sy, sx, sy};
            tex = new float[8];
            FrameGeometry.uprightToSource(rotation, 0, 0, tex, 0);
            FrameGeometry.uprightToSource(rotation, 1, 0, tex, 2);
            FrameGeometry.uprightToSource(rotation, 0, 1, tex, 4);
            FrameGeometry.uprightToSource(rotation, 1, 1, tex, 6);
        }
        if (bitmap) for (int i = 1; i < 8; i += 2) tex[i] = 1f - tex[i];
        return new float[][]{pos, tex};
    }

    // ---------------- 글자·스티커 ----------------

    private void drawText(Project.TextItem ti, float sizeFactor, long sinceStart, long untilEnd) {
        String shown = TextOverlay.visibleText(ti.text.trim(), sinceStart, ti.typing);
        if (shown.isEmpty()) return;
        float shortSide = Math.min(outW, outH);
        float sizePx = sizeFactor * shortSide;
        int maxW = Math.round(outW * 0.88f);
        String key = ti.font + "|" + sizePx + "|" + ti.color + "|" + ti.style + "|" + maxW + "|" + shown;
        int[] tex = textCache.get(key);
        if (tex == null) {
            Bitmap bmp = textOverlay.render(shown, VlogFonts.get(context.getAssets(), ti.font), sizePx, maxW,
                    ti.color, ti.style, VlogFonts.pencil(ti.font));
            if (bmp == null) return;
            tex = new int[]{uploadTexture(bmp), bmp.getWidth(), bmp.getHeight()};
            bmp.recycle();
            textCache.put(key, tex);
        }
        float alpha = 1f;
        if (!ti.typing) alpha = Math.min(1f, sinceStart / (float) TEXT_FADE_US);
        alpha = Math.min(alpha, untilEnd / (float) TEXT_FADE_US);
        drawOverlay(tex, ti.x, ti.y, tex[1], tex[2], Math.max(0f, Math.min(1f, alpha)));
    }

    private void drawSticker(Project.Sticker s, long sinceStart, long untilEnd) {
        String key = s.uri.toString();
        int[] tex = stickerCache.get(key);
        if (tex == null) {
            Bitmap bmp = loadBitmap(s.uri, 1024);
            tex = bmp == null ? new int[]{0, 1, 1} : new int[]{uploadTexture(bmp), bmp.getWidth(), bmp.getHeight()};
            if (bmp != null) bmp.recycle();
            stickerCache.put(key, tex);
        }
        if (tex[0] == 0) return;
        float shortSide = Math.min(outW, outH);
        float w = s.scale * shortSide;
        // 톡 튀어나오는 등장(살짝 커졌다가 제자리).
        float p = Math.min(1f, sinceStart / 250_000f);
        float pop = p >= 1f ? 1f : (float) (1 + 2.2 * Math.pow(p - 1, 3) + 1.2 * Math.pow(p - 1, 2));
        w *= pop;
        float h = w * tex[2] / tex[1];
        float alpha = Math.min(1f, Math.min(sinceStart / 120_000f, untilEnd / (float) TEXT_FADE_US));
        drawOverlay(tex, s.x, s.y, w, h, Math.max(0f, alpha));
    }

    /** 출력 프레임의 (cx, cy: 0..1, y는 위에서부터) 가운데에 w×h 픽셀로 그린다. 화면 밖으로 나가지 않게 맞춘다. */
    private void drawOverlay(int[] tex, float cx, float cy, float w, float h, float alpha) {
        float hw = w / outW, hh = h / outH;           // NDC 반폭·반높이
        float x = cx * 2f - 1f, y = 1f - cy * 2f;
        if (hw < 1f) x = Math.max(-1f + hw, Math.min(1f - hw, x));
        if (hh < 1f) y = Math.max(-1f + hh, Math.min(1f - hh, y));
        float[] pos = {x - hw, y - hh, x + hw, y - hh, x - hw, y + hh, x + hw, y + hh};
        drawTex(tex[0], pos, BITMAP_TEX, alpha);
    }

    private Bitmap loadBitmap(Uri uri, int maxSide) {
        if (BuiltinStickers.is(uri)) return BuiltinStickers.render(uri, maxSide);
        try {
            ImageDecoder.Source src = ImageDecoder.createSource(context.getContentResolver(), uri);
            return ImageDecoder.decodeBitmap(src, (decoder, info, source) -> {
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                int longest = Math.max(w, h);
                if (longest > maxSide) {
                    float s = maxSide / (float) longest;
                    decoder.setTargetSize(Math.max(1, Math.round(w * s)), Math.max(1, Math.round(h * s)));
                }
            });
        } catch (Exception e) {
            Log.w(TAG, "cannot load image: " + uri, e);
            return null;
        }
    }

    // ---------------- GL 도우미 ----------------

    private void initGl() {
        oesProgram = GlUtil.createProgram(VERTEX, FRAGMENT_OES);
        oesPos = GLES20.glGetAttribLocation(oesProgram, "aPos");
        oesTex = GLES20.glGetAttribLocation(oesProgram, "aTex");
        oesMatrix = GLES20.glGetUniformLocation(oesProgram, "uTexMatrix");
        texProgram = GlUtil.createProgram(VERTEX, FRAGMENT_2D);
        texPos = GLES20.glGetAttribLocation(texProgram, "aPos");
        texTex = GLES20.glGetAttribLocation(texProgram, "aTex");
        texMatrix = GLES20.glGetUniformLocation(texProgram, "uTexMatrix");
        texAlpha = GLES20.glGetUniformLocation(texProgram, "uAlpha");
        colorProgram = GlUtil.createProgram(VERTEX_COLOR, FRAGMENT_COLOR);
        colorPos = GLES20.glGetAttribLocation(colorProgram, "aPos");
        colorColor = GLES20.glGetUniformLocation(colorProgram, "uColor");
        filterProgram = GlUtil.createProgram(Pipeline.VERTEX_OES, FRAGMENT_FILTER);
        fPos = GLES20.glGetAttribLocation(filterProgram, "aPos");
        fTex = GLES20.glGetAttribLocation(filterProgram, "aTex");
        fFrame = GLES20.glGetAttribLocation(filterProgram, "aFrame");
        fMatrix = GLES20.glGetUniformLocation(filterProgram, "uTexMatrix");
        fDirX = GLES20.glGetUniformLocation(filterProgram, "uDirX");
        fDirY = GLES20.glGetUniformLocation(filterProgram, "uDirY");
        fTone = GLES20.glGetUniformLocation(filterProgram, "uTone");
        fColor = GLES20.glGetUniformLocation(filterProgram, "uColor");
        fShadow = GLES20.glGetUniformLocation(filterProgram, "uShadow");
        fHighlight = GLES20.glGetUniformLocation(filterProgram, "uHighlight");
        fSeed = GLES20.glGetUniformLocation(filterProgram, "uSeed");
        fLines = GLES20.glGetUniformLocation(filterProgram, "uLines");
        fFx = GLES20.glGetUniformLocation(filterProgram, "uFx");
        content[0] = createFbo();
        content[1] = createFbo();
        compose = createFbo();
        frameBuf.put(FULL_TEX).position(0);
    }

    private void releaseGl() {
        for (int[] t : textCache.values()) GLES20.glDeleteTextures(1, new int[]{t[0]}, 0);
        textCache.clear();
        for (int[] t : stickerCache.values()) if (t[0] != 0) GLES20.glDeleteTextures(1, new int[]{t[0]}, 0);
        stickerCache.clear();
        for (int[] f : new int[][]{content[0], content[1], compose}) {
            if (f == null) continue;
            GLES20.glDeleteFramebuffers(1, new int[]{f[0]}, 0);
            GLES20.glDeleteTextures(1, new int[]{f[1]}, 0);
        }
    }

    private int[] createFbo() {
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0]);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, outW, outH, 0, GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE, null);
        setTexParams();
        int[] f = new int[1];
        GLES20.glGenFramebuffers(1, f, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0]);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, t[0], 0);
        int status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) throw new RuntimeException("FBO incomplete: " + status);
        // 처음엔 검정으로 채워 둔다(첫 장면 전환의 '이전 화면').
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0]);
        GLES20.glViewport(0, 0, outW, outH);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        return new int[]{f[0], t[0]};
    }

    private static void setTexParams() {
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    }

    private static int uploadTexture(Bitmap bmp) {
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0]);
        setTexParams();
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        return t[0];
    }

    private void bindFbo(int[] fbo) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0]);
        GLES20.glViewport(0, 0, outW, outH);
    }

    private void drawTex(int tex, float[] pos, float[] tc, float alpha) {
        drawQuad(texProgram, texPos, texTex, texMatrix, texAlpha, IDENTITY, pos, tc, GLES20.GL_TEXTURE_2D, tex, alpha);
    }

    private void drawQuad(int program, int aPos, int aTex, int uMatrix, int uAlpha, float[] matrix,
                          float[] positions, float[] texCoords, int target, int texture, float alpha) {
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(target, texture);
        GLES20.glUniformMatrix4fv(uMatrix, 1, false, matrix, 0);
        if (uAlpha >= 0) GLES20.glUniform1f(uAlpha, alpha);
        posBuf.position(0);
        posBuf.put(positions).position(0);
        texBuf.position(0);
        texBuf.put(texCoords).position(0);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, posBuf);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, texBuf);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPos);
        GLES20.glDisableVertexAttribArray(aTex);
    }

    /** gray(0=검정, 1=흰색)를 alpha만큼 덮는다. premultiplied 블렌딩 상태에서 호출. */
    private void fillColor(float gray, float alpha, float[] quad) {
        alpha = Math.max(0f, Math.min(1f, alpha));
        if (alpha <= 0f) return;
        GLES20.glUseProgram(colorProgram);
        GLES20.glUniform4f(colorColor, gray * alpha, gray * alpha, gray * alpha, alpha);
        posBuf.position(0);
        posBuf.put(quad).position(0);
        GLES20.glEnableVertexAttribArray(colorPos);
        GLES20.glVertexAttribPointer(colorPos, 2, GLES20.GL_FLOAT, false, 0, posBuf);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(colorPos);
    }

    private void drawFiltered(int tex) {
        Filters.Filter f = Filters.ALL[Math.max(0, Math.min(Filters.ALL.length - 1, project.filter))];
        GLES20.glUseProgram(filterProgram);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
        GLES20.glUniformMatrix4fv(fMatrix, 1, false, IDENTITY, 0);
        GLES20.glUniform4f(fTone, f.exposure, f.contrast, f.saturation, f.fade);
        GLES20.glUniform4f(fColor, f.temperature, f.tint, f.vignette, f.grain);
        GLES20.glUniform3fv(fShadow, 1, f.shadow, 0);
        GLES20.glUniform3fv(fHighlight, 1, f.highlight, 0);
        GLES20.glUniform1f(fSeed, (frameCounter % 97) * 0.013f);
        GLES20.glUniform1f(fLines, outH / 4f);
        GLES20.glUniform4f(fFx, f.chroma, f.scanlines, f.soften, f.jitter);
        GLES20.glUniform2f(fDirX, 1f, 0f);
        GLES20.glUniform2f(fDirY, 0f, 1f);
        posBuf.position(0);
        posBuf.put(FULL_QUAD).position(0);
        texBuf.position(0);
        texBuf.put(FULL_TEX).position(0);
        frameBuf.position(0);
        GLES20.glEnableVertexAttribArray(fPos);
        GLES20.glVertexAttribPointer(fPos, 2, GLES20.GL_FLOAT, false, 0, posBuf);
        GLES20.glEnableVertexAttribArray(fTex);
        GLES20.glVertexAttribPointer(fTex, 2, GLES20.GL_FLOAT, false, 0, texBuf);
        GLES20.glEnableVertexAttribArray(fFrame);
        GLES20.glVertexAttribPointer(fFrame, 2, GLES20.GL_FLOAT, false, 0, frameBuf);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(fPos);
        GLES20.glDisableVertexAttribArray(fTex);
        GLES20.glDisableVertexAttribArray(fFrame);
    }

    private void awaitFrame() {
        synchronized (frameLock) {
            long deadline = System.currentTimeMillis() + 2500;
            while (!frameAvailable) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) throw new RuntimeException("decoder frame timeout");
                try {
                    frameLock.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
            }
            frameAvailable = false;
        }
    }

    private void drainEncoder(boolean endOfStream) {
        int idle = 0;
        while (true) {
            int out = encoder.dequeueOutputBuffer(encInfo, endOfStream ? 10_000 : 0);
            if (out == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream || ++idle > 300) return;
            } else if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                videoTrack = sink.addTrack(encoder.getOutputFormat());
            } else if (out >= 0) {
                ByteBuffer buf = encoder.getOutputBuffer(out);
                if ((encInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) encInfo.size = 0;
                if (buf != null && encInfo.size > 0) sink.writeSample(videoTrack, buf, encInfo);
                encoder.releaseOutputBuffer(out, false);
                if ((encInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
            }
        }
    }
}
