package com.max.dualframe;

import android.content.Context;
import android.graphics.Bitmap;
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

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 여러 클립을 하나의 mp4로 잇는다.
 * 1단계 소리(AudioTrackBuilder) → 2단계 영상: 클립별 디코딩 → GL로 회전·비율 맞춤 + 제목·자막 → H.264 인코딩.
 */
final class VlogExporter implements Runnable {
    interface Listener {
        /** 0~100. 작업 스레드에서 호출. */
        void onProgress(int percent);

        /** 작업 스레드에서 호출. saved가 false면 message에 이유. */
        void onFinished(boolean saved, String message);
    }

    static final class Clip {
        final Uri uri;
        final long durationUs;
        final String caption;

        Clip(Uri uri, long durationUs, String caption) {
            this.uri = uri;
            this.durationUs = durationUs;
            this.caption = caption;
        }
    }

    static final class Settings {
        boolean portrait;       // false: 16:9 1920×1080, true: 9:16 1080×1920
        boolean fill = true;    // true: 꽉 채우기(가운데 크롭), false: 맞추기(검은 여백)
        int font;
        boolean typing = true;
        String title = "";
    }

    private static final String TAG = "VlogExporter";
    private static final long TITLE_DURATION_US = 4_000_000;
    private static final long CAPTION_DELAY_US = 300_000;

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
            "void main() {\n" +
            "  gl_FragColor = texture2D(sTex, vTex);\n" +
            "}\n";
    private static final float[] IDENTITY = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
    private static final float[] BITMAP_TEX = {0, 1, 1, 1, 0, 0, 1, 0};

    private final Context context;
    private final List<Clip> clips;
    private final Settings settings;
    private final Listener listener;
    private final int outW, outH;
    private final long totalUs;
    private volatile boolean cancelled;

    // GL (작업 스레드 전용)
    private EglCore egl;
    private EGLSurface encoderSurface;
    private int oesProgram, oesPos, oesTex, oesMatrix;
    private int texProgram, texPos, texTex, texMatrix;
    private int overlayTexture;
    private final FloatBuffer posBuf = GlUtil.floatBuffer(8);
    private final FloatBuffer texBuf = GlUtil.floatBuffer(8);
    private final float[] stMatrix = new float[16];

    // 글자
    private TextOverlay textOverlay;
    private String overlayKey;
    private int overlayW, overlayH;

    // 디코더 → SurfaceTexture 프레임 대기
    private final Object frameLock = new Object();
    private boolean frameAvailable;

    VlogExporter(Context context, List<Clip> clips, Settings settings, Listener listener) {
        this.context = context.getApplicationContext();
        this.clips = clips;
        this.settings = settings;
        this.listener = listener;
        this.outW = settings.portrait ? 1080 : 1920;
        this.outH = settings.portrait ? 1920 : 1080;
        long t = 0;
        for (Clip c : clips) t += c.durationUs;
        this.totalUs = Math.max(1, t);
    }

    void cancel() {
        cancelled = true;
    }

    @Override
    public void run() {
        MuxerSink sink = null;
        AudioTrackBuilder audio = null;
        boolean[] result = {false};
        try {
            // 1단계: 소리 (진행률 0~15%)
            audio = new AudioTrackBuilder();
            long t = 0;
            for (Clip c : clips) {
                long base = t;
                if (!audio.appendClip(context, c.uri, c.durationUs, base,
                        pos -> report(pos * 15 / totalUs))) {
                    throw new CancelledException();
                }
                if (cancelled) throw new CancelledException();
                t += c.durationUs;
            }
            audio.finish();
            AudioTrackBuilder done = audio;
            audio = null;

            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            sink = new MuxerSink(context.getContentResolver(), "Vlog_" + stamp + ".mp4", "vlog",
                    done.outputFormat != null ? 2 : 1, (s, saved) -> result[0] = saved);
            if (done.outputFormat != null) {
                int track = sink.addTrack(done.outputFormat);
                for (AudioTrackBuilder.Sample s : done.samples) sink.writeSample(track, s.data, s.info);
                done.samples.clear();
                sink.finishTrack();
            }

            // 2단계: 영상 (15~100%)
            encodeVideo(sink);
            sink.finishTrack(); // 모든 트랙이 끝나면 파일이 닫히며 result[0]이 정해진다.
            sink = null;
            listener.onFinished(result[0], result[0] ? "Movies/DualFrame 에 저장했습니다" : "저장에 실패했습니다");
        } catch (CancelledException e) {
            if (audio != null) audio.cancel();
            if (sink != null) sink.abort();
            listener.onFinished(false, "취소했습니다");
        } catch (Exception e) {
            Log.e(TAG, "export failed", e);
            if (audio != null) audio.cancel();
            if (sink != null) sink.abort();
            listener.onFinished(false, "내보내기 실패: " + e.getMessage());
        }
    }

    private static final class CancelledException extends Exception {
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

    private void encodeVideo(MuxerSink sink) throws Exception {
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 16_000_000);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        MediaCodec encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        Surface input = encoder.createInputSurface();
        encoder.start();
        int[] track = {-1};
        MediaCodec.BufferInfo encInfo = new MediaCodec.BufferInfo();

        HandlerThread cbThread = new HandlerThread("vlog-frames");
        cbThread.start();
        SurfaceTexture st = null;
        Surface decodeSurface = null;
        try {
            egl = new EglCore();
            encoderSurface = egl.createWindowSurface(input);
            egl.makeCurrent(encoderSurface);
            initGl();
            textOverlay = new TextOverlay(VlogFonts.get(context.getAssets(), settings.font));

            int oesTexture = GlUtil.createOesTexture();
            st = new SurfaceTexture(oesTexture);
            st.setOnFrameAvailableListener(t -> {
                synchronized (frameLock) {
                    frameAvailable = true;
                    frameLock.notifyAll();
                }
            }, new Handler(cbThread.getLooper()));
            decodeSurface = new Surface(st);

            long timelineUs = 0;
            long lastPtsUs = -1;
            for (int ci = 0; ci < clips.size(); ci++) {
                Clip clip = clips.get(ci);
                lastPtsUs = decodeClip(clip, ci, timelineUs, lastPtsUs, st, decodeSurface,
                        encoder, encInfo, track, sink);
                timelineUs += clip.durationUs;
            }
            encoder.signalEndOfInputStream();
            drainEncoder(encoder, encInfo, track, sink, true);
        } finally {
            if (decodeSurface != null) decodeSurface.release();
            if (st != null) st.release();
            cbThread.quitSafely();
            if (egl != null && encoderSurface != null) {
                egl.makeCurrent(encoderSurface);
                if (overlayTexture != 0) GLES20.glDeleteTextures(1, new int[]{overlayTexture}, 0);
                egl.releaseSurface(encoderSurface);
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

    private long decodeClip(Clip clip, int clipIndex, long timelineUs, long lastPtsUs, SurfaceTexture st,
                            Surface decodeSurface, MediaCodec encoder, MediaCodec.BufferInfo encInfo,
                            int[] track, MuxerSink sink) throws Exception {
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
                return lastPtsUs;
            }
            ex.selectTrack(vt);
            int rotation = vf.containsKey(MediaFormat.KEY_ROTATION) ? vf.getInteger(MediaFormat.KEY_ROTATION) : 0;
            rotation = ((rotation % 360) + 360) % 360;
            int srcW = vf.getInteger(MediaFormat.KEY_WIDTH);
            int srcH = vf.getInteger(MediaFormat.KEY_HEIGHT);
            float[][] geometry = clipGeometry(srcW, srcH, rotation);

            decoder = MediaCodec.createDecoderByType(vf.getString(MediaFormat.KEY_MIME));
            decoder.configure(vf, decodeSurface, null, 0);
            decoder.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false, outputDone = false;
            long firstPts = -1;
            while (!outputDone) {
                if (cancelled) throw new CancelledException();
                if (!inputDone) {
                    int idx = decoder.dequeueInputBuffer(10_000);
                    if (idx >= 0) {
                        ByteBuffer buf = decoder.getInputBuffer(idx);
                        int n = ex.readSampleData(buf, 0);
                        if (n < 0) {
                            decoder.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            decoder.queueInputBuffer(idx, 0, n, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int out = decoder.dequeueOutputBuffer(info, 10_000);
                if (out >= 0) {
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true;
                    if (firstPts < 0 && info.size > 0) firstPts = info.presentationTimeUs;
                    long clipTimeUs = firstPts < 0 ? 0 : info.presentationTimeUs - firstPts;
                    // 영상 길이를 넘는 프레임(오디오와 어긋남)은 버린다.
                    boolean render = info.size > 0 && clipTimeUs < clip.durationUs;
                    if (info.size > 0 && clipTimeUs >= clip.durationUs) outputDone = true;
                    decoder.releaseOutputBuffer(out, render);
                    if (render) {
                        awaitFrame();
                        st.updateTexImage();
                        st.getTransformMatrix(stMatrix);
                        long ptsUs = timelineUs + clipTimeUs;
                        if (ptsUs <= lastPtsUs) continue; // 같은/역행 타임스탬프는 인코더가 거부
                        lastPtsUs = ptsUs;
                        drawFrame(geometry, clipIndex, timelineUs, ptsUs, clip);
                        egl.setPresentationTime(encoderSurface, ptsUs * 1000);
                        egl.swapBuffers(encoderSurface);
                        drainEncoder(encoder, encInfo, track, sink, false);
                        report(15 + ptsUs * 85 / totalUs);
                    }
                }
            }
            return lastPtsUs;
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

    /**
     * 클립을 출력 비율에 맞추는 사각형 {위치 NDC 8개, 텍스처 좌표 8개}.
     * 컨테이너 회전값(폰 기본 카메라 영상의 90° 등)도 여기서 바로 세운다.
     */
    private float[][] clipGeometry(int srcW, int srcH, int rotation) {
        float outAspect = outW / (float) outH;
        if (settings.fill) {
            return new float[][]{
                    {-1, -1, 1, -1, -1, 1, 1, 1},
                    FrameGeometry.cropTexCoords(srcW, srcH, rotation, outAspect)};
        }
        boolean swap = rotation == 90 || rotation == 270;
        float inAspect = swap ? srcH / (float) srcW : srcW / (float) srcH;
        float sx = 1f, sy = 1f;
        if (inAspect > outAspect) sy = outAspect / inAspect;
        else sx = inAspect / outAspect;
        float[] tex = new float[8];
        FrameGeometry.uprightToSource(rotation, 0, 0, tex, 0);
        FrameGeometry.uprightToSource(rotation, 1, 0, tex, 2);
        FrameGeometry.uprightToSource(rotation, 0, 1, tex, 4);
        FrameGeometry.uprightToSource(rotation, 1, 1, tex, 6);
        return new float[][]{{-sx, -sy, sx, -sy, -sx, sy, sx, sy}, tex};
    }

    private void drawFrame(float[][] geometry, int clipIndex, long clipStartUs, long ptsUs, Clip clip) {
        GLES20.glViewport(0, 0, outW, outH);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        drawQuad(oesProgram, oesPos, oesTex, oesMatrix, stMatrix, geometry[0], geometry[1],
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES, -1);

        float shortSide = Math.min(outW, outH);
        String title = settings.title == null ? "" : settings.title.trim();
        boolean titleOn = !title.isEmpty() && ptsUs < TITLE_DURATION_US;
        if (titleOn) {
            String shown = TextOverlay.visibleText(title, ptsUs, settings.typing);
            drawText("T" + shown, shown, shortSide * 0.085f, 0.5f);
        }
        String caption = clip.caption == null ? "" : clip.caption.trim();
        long since = ptsUs - clipStartUs - CAPTION_DELAY_US;
        if (!caption.isEmpty() && since >= 0) {
            String shown = TextOverlay.visibleText(caption, since, settings.typing);
            drawText("C" + clipIndex + shown, shown, shortSide * 0.055f, 0.12f);
        }
    }

    /** 글자를 출력 프레임 가운데 정렬로, 세로 위치 centerY(0=아래, 1=위)에 그린다. */
    private void drawText(String key, String text, float sizePx, float centerY) {
        if (text.isEmpty()) return;
        if (!key.equals(overlayKey)) {
            Bitmap bmp = textOverlay.render(text, sizePx, Math.round(outW * 0.86f));
            if (bmp == null) return;
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTexture);
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
            overlayW = bmp.getWidth();
            overlayH = bmp.getHeight();
            bmp.recycle();
            overlayKey = key;
        }
        float hw = overlayW / (float) outW;           // NDC 반폭 = 픽셀폭 / 출력폭
        float hh = overlayH / (float) outH;
        float cy = centerY * 2f - 1f;
        cy = Math.max(-1f + hh, Math.min(1f - hh, cy));
        float[] pos = {-hw, cy - hh, hw, cy - hh, -hw, cy + hh, hw, cy + hh};
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA); // premultiplied
        drawQuad(texProgram, texPos, texTex, texMatrix, IDENTITY, pos, BITMAP_TEX,
                GLES20.GL_TEXTURE_2D, overlayTexture);
        GLES20.glDisable(GLES20.GL_BLEND);
    }

    private void drawQuad(int program, int aPos, int aTex, int uMatrix, float[] matrix,
                          float[] positions, float[] texCoords, int target, int texture) {
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        if (texture >= 0) GLES20.glBindTexture(target, texture);
        GLES20.glUniformMatrix4fv(uMatrix, 1, false, matrix, 0);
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

    private void initGl() {
        oesProgram = GlUtil.createProgram(VERTEX, FRAGMENT_OES);
        oesPos = GLES20.glGetAttribLocation(oesProgram, "aPos");
        oesTex = GLES20.glGetAttribLocation(oesProgram, "aTex");
        oesMatrix = GLES20.glGetUniformLocation(oesProgram, "uTexMatrix");
        texProgram = GlUtil.createProgram(VERTEX, FRAGMENT_2D);
        texPos = GLES20.glGetAttribLocation(texProgram, "aPos");
        texTex = GLES20.glGetAttribLocation(texProgram, "aTex");
        texMatrix = GLES20.glGetUniformLocation(texProgram, "uTexMatrix");
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        overlayTexture = t[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTexture);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
    }

    private void drainEncoder(MediaCodec encoder, MediaCodec.BufferInfo info, int[] track, MuxerSink sink,
                              boolean endOfStream) {
        int idle = 0;
        while (true) {
            int out = encoder.dequeueOutputBuffer(info, endOfStream ? 10_000 : 0);
            if (out == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream || ++idle > 300) return;
            } else if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track[0] = sink.addTrack(encoder.getOutputFormat());
            } else if (out >= 0) {
                ByteBuffer buf = encoder.getOutputBuffer(out);
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0;
                if (buf != null && info.size > 0) sink.writeSample(track[0], buf, info);
                encoder.releaseOutputBuffer(out, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
            }
        }
    }
}
