package com.max.dualframe;

import android.graphics.SurfaceTexture;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;

/**
 * GL 스레드. 카메라 프레임(OES 텍스처) 하나를
 * ① 미리보기(전체 + 크롭 테두리) ② 16:9 인코더 ③ 9:16 인코더에 각각 그린다.
 */
final class Pipeline implements SurfaceTexture.OnFrameAvailableListener {
    interface PhotoCallback {
        /** GL 스레드에서 호출. pixels[i]는 sizes[i] 크기의 RGBA(아래 줄부터). */
        void onPhotoCaptured(ByteBuffer[] pixels, int[][] sizes);
    }

    /** 사진 크기: 영상과 같은 16:9 1920×1080, 9:16 1080×1920. */
    private static final int[][] PHOTO_SIZES = {{1920, 1080}, {1080, 1920}};

    private static final String TAG = "Pipeline";

    static final String VERTEX_OES =
            "uniform mat4 uTexMatrix;\n" +
            "attribute vec4 aPos;\n" +
            "attribute vec4 aTex;\n" +
            "attribute vec2 aFrame;\n" +
            "uniform vec2 uDirX;\n" +   // 결과 프레임의 가로/세로 한 칸이 source 텍스처에서 향하는 벡터
            "uniform vec2 uDirY;\n" +
            "varying vec2 vTex;\n" +
            "varying vec2 vFrame;\n" +
            "varying vec2 vDx;\n" +
            "varying vec2 vDy;\n" +
            "void main() {\n" +
            "  gl_Position = aPos;\n" +
            "  vTex = (uTexMatrix * aTex).xy;\n" +
            "  vFrame = aFrame;\n" +
            "  vDx = (uTexMatrix * vec4(uDirX, 0.0, 0.0)).xy;\n" +
            "  vDy = (uTexMatrix * vec4(uDirY, 0.0, 0.0)).xy;\n" +
            "}\n";
    /** 필터 셰이더. vFrame은 결과 영상 안의 위치(0..1)로 비네팅·그레인에 쓴다. */
    static final String FRAGMENT_OES =
            "#extension GL_OES_EGL_image_external : require\n" +
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
            "precision highp float;\n" +
            "#else\n" +
            "precision mediump float;\n" +
            "#endif\n" +
            "varying vec2 vTex;\n" +
            "varying vec2 vFrame;\n" +
            "varying vec2 vDx;\n" +
            "varying vec2 vDy;\n" +
            "uniform samplerExternalOES sTex;\n" +
            "uniform vec4 uFx;\n" +      // 색 번짐, 주사선, 부드러움, 줄 흔들림
            "uniform vec4 uTone;\n" +    // 노출, 대비, 채도, 페이드
            "uniform vec4 uColor;\n" +   // 색온도, 틴트, 비네팅, 그레인
            "uniform vec3 uShadow;\n" +
            "uniform vec3 uHighlight;\n" +
            "uniform float uSeed;\n" +
            "uniform float uLines;\n" +  // 주사선 개수: 결과 프레임 4px마다 1줄
            "const vec3 LUMA = vec3(0.299, 0.587, 0.114);\n" +
            "void main() {\n" +
            "  vec2 tc = vTex;\n" +
            "  if (uFx.w > 0.0) {\n" +  // VHS식 가로 줄 흔들림
            "    float j = fract(sin(floor(vFrame.y * 90.0) * 91.7 + uSeed * 13.0) * 43758.5453);\n" +
            "    tc += vDx * (j - 0.5) * uFx.w;\n" +
            "  }\n" +
            "  vec3 c;\n" +
            "  if (uFx.z > 0.0) {\n" +  // 캠코더식 부드러움(5탭 블러)
            "    vec2 ox = vDx * (uFx.z / 1080.0);\n" +
            "    vec2 oy = vDy * (uFx.z / 1080.0);\n" +
            "    c = (texture2D(sTex, tc).rgb * 2.0 + texture2D(sTex, tc + ox).rgb + texture2D(sTex, tc - ox).rgb\n" +
            "       + texture2D(sTex, tc + oy).rgb + texture2D(sTex, tc - oy).rgb) / 6.0;\n" +
            "  } else {\n" +
            "    c = texture2D(sTex, tc).rgb;\n" +
            "  }\n" +
            "  if (uFx.x > 0.0) {\n" +  // 색 번짐(빨강·파랑 좌우 어긋남)
            "    c.r = mix(c.r, texture2D(sTex, tc + vDx * uFx.x).r, 0.7);\n" +
            "    c.b = mix(c.b, texture2D(sTex, tc - vDx * uFx.x).b, 0.7);\n" +
            "  }\n" +
            "  c *= uTone.x;\n" +
            "  c += vec3(uColor.x * 0.10, uColor.y * 0.05, -uColor.x * 0.10);\n" +
            "  float l = dot(c, LUMA);\n" +
            "  c = mix(vec3(l), c, uTone.z);\n" +
            "  c = (c - 0.5) * uTone.y + 0.5;\n" +
            "  l = clamp(dot(c, LUMA), 0.0, 1.0);\n" +
            "  c += uShadow * (1.0 - l) + uHighlight * l;\n" +
            "  c = uTone.w + c * (1.0 - uTone.w);\n" +
            "  float d = distance(vFrame, vec2(0.5));\n" +
            "  c *= mix(1.0, smoothstep(0.85, 0.30, d), uColor.z);\n" +
            "  float n = fract(sin(dot(vFrame + uSeed, vec2(12.9898, 78.233))) * 43758.5453);\n" +
            "  c += (n - 0.5) * uColor.w;\n" +
            "  c *= 1.0 - uFx.y * (0.5 + 0.5 * sin(vFrame.y * 3.14159 * uLines));\n" +
            "  gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);\n" +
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

    private static final String VERTEX_TEX =
            "attribute vec4 aPos;\n" +
            "attribute vec2 aTex;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "  gl_Position = aPos;\n" +
            "  vTex = aTex;\n" +
            "}\n";
    private static final String FRAGMENT_TEX =
            "precision mediump float;\n" +
            "varying vec2 vTex;\n" +
            "uniform sampler2D sTex;\n" +
            "void main() {\n" +
            "  gl_FragColor = texture2D(sTex, vTex);\n" +
            "}\n";

    private static final float[] QUAD = {-1, -1, 1, -1, -1, 1, 1, 1};
    /** 비트맵은 첫 줄이 t=0으로 올라가므로 BL=(0,1). */
    private static final float[] STAMP_TEX = {0, 1, 1, 1, 0, 0, 1, 0};
    private static final float[] GRID_COLOR = {1f, 1f, 1f, 0.45f};

    static final int STAMP_OFF = 0;
    static final int STAMP_AUTO = 1; // 캠코더 계열 필터일 때만
    static final int STAMP_ON = 2;
    private static final float[] FULL_TEX = {0, 0, 1, 0, 0, 1, 1, 1};
    private static final float[] YELLOW = {1f, 0.84f, 0.31f, 1f};
    private static final float[] CYAN = {0.30f, 0.82f, 0.88f, 1f};

    static final int MODE_SOURCE = 0; // 원본 전체 + 크롭 테두리
    static final int MODE_RESULT = 1; // 16:9·9:16 결과를 한 화면에

    private final HandlerThread thread;
    private final Handler handler;
    private final float[] texMatrix = new float[16];
    private final FloatBuffer quadBuf = GlUtil.floatBuffer(8);
    private final FloatBuffer texBuf = GlUtil.floatBuffer(8);
    private final FloatBuffer posBuf = GlUtil.floatBuffer(8);
    private final FloatBuffer frameBuf = GlUtil.floatBuffer(8);
    private final FloatBuffer lineBuf = GlUtil.floatBuffer(8);

    // 아래는 모두 GL 스레드 전용
    private EglCore egl;
    private EGLSurface pbuffer;
    private SurfaceTexture surfaceTexture;
    private Surface cameraSurface;
    private int oesProgram, oesPos, oesTex, oesFrame, oesMatrix;
    private int uTone, uColor, uShadow, uHighlight, uSeed, uLines, uFx, uDirX, uDirY;
    private int texProgram, texPos, texTex;
    private int stampTexture;
    private boolean stampReady;
    private long stampCheckedAtMs;
    private final DateStamp dateStamp = new DateStamp();
    private final FloatBuffer stampPosBuf = GlUtil.floatBuffer(8);
    private final FloatBuffer stampTexBuf = GlUtil.floatBuffer(8);
    private final FloatBuffer gridBuf = GlUtil.floatBuffer(16);
    private Surface previewTarget;
    private long previewRetryAtMs;
    private int colorProgram, colorPos, colorColor;
    private EGLSurface previewSurface;
    private int previewW, previewH;
    private int srcW = 1, srcH = 1;
    private boolean realtimeTimestamps;
    private DualRecorder recorder;
    private int recordRotation;
    private float[][] recordTexCoords;
    private long lastPtsNs;
    private PhotoCallback pendingPhoto;

    private volatile int deviceRotation;
    private volatile int previewMode = MODE_RESULT;
    private volatile Filters.Filter filter = Filters.ALL[0];
    private volatile long frameCount;
    private volatile boolean grid;
    private volatile int stampMode = STAMP_AUTO;

    Pipeline() {
        thread = new HandlerThread("gl");
        thread.start();
        handler = new Handler(thread.getLooper());
        runSync(this::init);
    }

    private void init() {
        egl = new EglCore();
        pbuffer = egl.createPbufferSurface();
        egl.makeCurrent(pbuffer);

        oesProgram = GlUtil.createProgram(VERTEX_OES, FRAGMENT_OES);
        oesPos = GLES20.glGetAttribLocation(oesProgram, "aPos");
        oesTex = GLES20.glGetAttribLocation(oesProgram, "aTex");
        oesFrame = GLES20.glGetAttribLocation(oesProgram, "aFrame");
        oesMatrix = GLES20.glGetUniformLocation(oesProgram, "uTexMatrix");
        uTone = GLES20.glGetUniformLocation(oesProgram, "uTone");
        uColor = GLES20.glGetUniformLocation(oesProgram, "uColor");
        uShadow = GLES20.glGetUniformLocation(oesProgram, "uShadow");
        uHighlight = GLES20.glGetUniformLocation(oesProgram, "uHighlight");
        uSeed = GLES20.glGetUniformLocation(oesProgram, "uSeed");
        uLines = GLES20.glGetUniformLocation(oesProgram, "uLines");
        uFx = GLES20.glGetUniformLocation(oesProgram, "uFx");
        uDirX = GLES20.glGetUniformLocation(oesProgram, "uDirX");
        uDirY = GLES20.glGetUniformLocation(oesProgram, "uDirY");
        texProgram = GlUtil.createProgram(VERTEX_TEX, FRAGMENT_TEX);
        texPos = GLES20.glGetAttribLocation(texProgram, "aPos");
        texTex = GLES20.glGetAttribLocation(texProgram, "aTex");
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        stampTexture = t[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, stampTexture);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        stampTexBuf.put(STAMP_TEX).position(0);
        colorProgram = GlUtil.createProgram(VERTEX_COLOR, FRAGMENT_COLOR);
        colorPos = GLES20.glGetAttribLocation(colorProgram, "aPos");
        colorColor = GLES20.glGetUniformLocation(colorProgram, "uColor");
        quadBuf.put(QUAD).position(0);
        frameBuf.put(FULL_TEX).position(0);

        int tex = GlUtil.createOesTexture();
        surfaceTexture = new SurfaceTexture(tex);
        surfaceTexture.setOnFrameAvailableListener(this, handler);
        cameraSurface = new Surface(surfaceTexture);
    }

    Surface getCameraSurface() {
        return cameraSurface;
    }

    /** 카메라 버퍼 크기(센서 방향 기준)와 센서 회전을 알려준다. 카메라 세션 생성 전에 호출. */
    void configureSource(int bufferW, int bufferH, int sensorOrientation, boolean realtime) {
        runSync(() -> {
            surfaceTexture.setDefaultBufferSize(bufferW, bufferH);
            boolean swap = sensorOrientation % 180 != 0;
            srcW = swap ? bufferH : bufferW;
            srcH = swap ? bufferW : bufferH;
            realtimeTimestamps = realtime;
        });
    }

    void setPreviewSurface(Surface surface, int width, int height) {
        handler.post(() -> {
            releasePreview();
            previewTarget = surface;
            previewW = width;
            previewH = height;
            ensurePreview();
        });
    }

    /** 미리보기 EGL Surface가 없으면 만든다. 실패하면 1초 뒤 다시 시도한다. */
    private void ensurePreview() {
        if (previewSurface != null || previewTarget == null || !previewTarget.isValid()) return;
        long now = SystemClock.uptimeMillis();
        if (now < previewRetryAtMs) return;
        try {
            previewSurface = egl.createWindowSurface(previewTarget);
        } catch (RuntimeException e) {
            Log.e(TAG, "preview surface failed, will retry", e);
            previewRetryAtMs = now + 1000;
        }
    }

    /** SurfaceView가 사라지기 전에 반드시 끝나야 하므로 동기 호출. */
    void clearPreviewSurface() {
        runSync(this::releasePreview);
    }

    private void releasePreview() {
        previewTarget = null;
        dropPreviewSurface();
    }

    private void dropPreviewSurface() {
        if (previewSurface != null) {
            egl.makeCurrent(pbuffer);
            egl.releaseSurface(previewSurface);
            previewSurface = null;
        }
    }

    /** 0/90/180/270. 녹화 중에는 녹화 시작 때 값으로 고정된다. */
    void setDeviceRotation(int rotation) {
        deviceRotation = rotation;
    }

    void setPreviewMode(int mode) {
        previewMode = mode;
    }

    void setFilter(Filters.Filter f) {
        filter = f;
    }

    void setGrid(boolean on) {
        grid = on;
    }

    void setStampMode(int mode) {
        stampMode = mode;
    }

    /** 다음 카메라 프레임을 16:9·9:16으로 잘라 필터를 입힌 픽셀로 돌려준다. */
    void takePhoto(PhotoCallback cb) {
        handler.post(() -> pendingPhoto = cb);
    }

    /** 지금까지 받은 카메라 프레임 수. 멈춤 감지용. */
    long frameCount() {
        return frameCount;
    }

    int[] sourceSize() {
        return new int[]{srcW, srcH};
    }

    void startRecording(DualRecorder r) {
        handler.post(() -> {
            if (recorder != null) return;
            try {
                for (VideoEncoder enc : r.encoders) {
                    enc.eglSurface = egl.createWindowSurface(enc.getInputSurface());
                }
            } catch (RuntimeException e) {
                Log.e(TAG, "encoder surface failed", e);
                egl.makeCurrent(pbuffer);
                for (VideoEncoder enc : r.encoders) {
                    if (enc.eglSurface != null) egl.releaseSurface(enc.eglSurface);
                    enc.eglSurface = null;
                }
                r.abort();
                return;
            }
            recordRotation = deviceRotation;
            recordTexCoords = new float[r.encoders.length][];
            for (int i = 0; i < r.encoders.length; i++) {
                recordTexCoords[i] = FrameGeometry.cropTexCoords(srcW, srcH, recordRotation, r.encoders[i].aspect);
            }
            lastPtsNs = 0;
            recorder = r;
            r.startAudio();
        });
    }

    void stopRecording() {
        handler.post(this::finishRecording);
    }

    private void finishRecording() {
        DualRecorder r = recorder;
        if (r == null) return;
        recorder = null;
        egl.makeCurrent(pbuffer);
        for (VideoEncoder enc : r.encoders) {
            enc.drain(true);
            if (enc.eglSurface != null) egl.releaseSurface(enc.eglSurface);
            enc.eglSurface = null;
            enc.release();
        }
        r.onVideoStopped();
    }

    void release() {
        runSync(() -> {
            finishRecording();
            releasePreview();
            surfaceTexture.setOnFrameAvailableListener(null);
            cameraSurface.release();
            surfaceTexture.release();
            egl.releaseSurface(pbuffer);
            egl.release();
        });
        thread.quitSafely();
    }

    @Override
    public void onFrameAvailable(SurfaceTexture st) {
        if (egl == null) return;
        try {
            // 프레임은 반드시 소비해야 카메라가 멈추지 않는다.
            egl.makeCurrent(pbuffer);
            surfaceTexture.updateTexImage();
            surfaceTexture.getTransformMatrix(texMatrix);
        } catch (RuntimeException e) {
            Log.e(TAG, "updateTexImage failed", e);
            return;
        }
        frameCount++;
        long ts = surfaceTexture.getTimestamp();
        Filters.Filter f = filter;
        boolean stamp = stampMode == STAMP_ON || (stampMode == STAMP_AUTO && f.camcorder);
        if (stamp) updateStampTexture();
        stamp = stamp && stampReady;

        ensurePreview();
        if (previewSurface != null) {
            try {
                egl.makeCurrent(previewSurface);
                drawPreview(f, stamp);
                if (!egl.swapBuffers(previewSurface)) throw new RuntimeException("swap failed");
            } catch (RuntimeException e) {
                Log.w(TAG, "preview draw failed, recreating", e);
                dropPreviewSurface();
                previewRetryAtMs = SystemClock.uptimeMillis() + 300;
            }
        }

        if (pendingPhoto != null) {
            PhotoCallback cb = pendingPhoto;
            pendingPhoto = null;
            try {
                capturePhoto(f, stamp, cb);
            } catch (RuntimeException e) {
                Log.e(TAG, "photo capture failed", e);
                cb.onPhotoCaptured(null, null);
            }
        }

        DualRecorder r = recorder;
        if (r == null) return;
        try {
            // 오디오와 같은 System.nanoTime() 기준으로 맞춘다.
            long rawNs = realtimeTimestamps
                    ? ts - (SystemClock.elapsedRealtimeNanos() - System.nanoTime())
                    : ts;
            long ptsNs = r.adjustNs(rawNs);   // 일시정지 중이면 -1
            if (ptsNs < 0 || ptsNs <= lastPtsNs) return;
            lastPtsNs = ptsNs;
            for (int i = 0; i < r.encoders.length; i++) {
                VideoEncoder enc = r.encoders[i];
                egl.makeCurrent(enc.eglSurface);
                GLES20.glViewport(0, 0, enc.width, enc.height);
                drawOes(quadBuf, recordTexCoords[i], f, enc.height);
                if (stamp) drawStamp(QUAD, enc.width, enc.height);
                egl.setPresentationTime(enc.eglSurface, ptsNs);
                egl.swapBuffers(enc.eglSurface);
                enc.drain(false);
            }
            r.onVideoFrame(ptsNs / 1000);
        } catch (RuntimeException e) {
            Log.e(TAG, "encode frame failed", e);
        }
    }

    /** 오프스크린 FBO에 크롭·필터를 그려 픽셀을 읽는다. */
    private void capturePhoto(Filters.Filter f, boolean stamp, PhotoCallback cb) {
        egl.makeCurrent(pbuffer);
        int rot = recorder != null ? recordRotation : deviceRotation;
        float[] aspects = {FrameGeometry.ASPECT_LANDSCAPE, FrameGeometry.ASPECT_PORTRAIT};
        ByteBuffer[] pixels = new ByteBuffer[2];
        int[] tex = new int[1];
        int[] fbo = new int[1];
        for (int i = 0; i < 2; i++) {
            int w = PHOTO_SIZES[i][0], h = PHOTO_SIZES[i][1];
            GLES20.glGenTextures(1, tex, 0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0]);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
            GLES20.glGenFramebuffers(1, fbo, 0);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0]);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, tex[0], 0);
            try {
                if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                    throw new RuntimeException("framebuffer incomplete");
                }
                GLES20.glViewport(0, 0, w, h);
                drawOes(quadBuf, FrameGeometry.cropTexCoords(srcW, srcH, rot, aspects[i]), f, h);
                if (stamp) drawStamp(QUAD, w, h);
                ByteBuffer buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder());
                GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf);
                pixels[i] = buf;
            } finally {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                GLES20.glDeleteFramebuffers(1, fbo, 0);
                GLES20.glDeleteTextures(1, tex, 0);
            }
        }
        cb.onPhotoCaptured(pixels, PHOTO_SIZES);
    }

    private void drawPreview(Filters.Filter f, boolean stamp) {
        GLES20.glViewport(0, 0, previewW, previewH);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        int rot = recorder != null ? recordRotation : deviceRotation;

        if (previewMode == MODE_RESULT) {
            // 상태 글자·설정 줄(위 16%)과 버튼·줌(아래 24%)을 피해 두 결과를 같은 배율로 배치
            float[][] panels = FrameGeometry.splitLayout(previewW, previewH, rot, 0.16f, 0.24f);
            float[] aspects = {FrameGeometry.ASPECT_LANDSCAPE, FrameGeometry.ASPECT_PORTRAIT};
            float[][] colors = {YELLOW, CYAN};
            for (int i = 0; i < 2; i++) {
                posBuf.position(0);
                posBuf.put(panels[i]).position(0);
                int fw = i == 0 ? 1920 : 1080, fh = i == 0 ? 1080 : 1920;
                drawOes(posBuf, FrameGeometry.cropTexCoords(srcW, srcH, rot, aspects[i]), f, fh);
                if (stamp) drawStamp(panels[i], fw, fh);
                if (grid) drawGrid(panels[i]);
                drawLoop(FrameGeometry.stripToLoop(panels[i]), colors[i], 3f);
            }
            return;
        }

        // 원본 전체를 화면에 맞춰(레터박스) 보여주고 크롭 테두리를 겹친다.
        float srcAspect = srcW / (float) srcH;
        float viewAspect = previewW / (float) previewH;
        int vw, vh;
        if (srcAspect > viewAspect) {
            vw = previewW;
            vh = Math.round(previewW / srcAspect);
        } else {
            vh = previewH;
            vw = Math.round(previewH * srcAspect);
        }
        GLES20.glViewport((previewW - vw) / 2, (previewH - vh) / 2, vw, vh);
        drawOes(quadBuf, FULL_TEX, f, srcH);
        drawOutline(FrameGeometry.cropOutline(srcW, srcH, rot, FrameGeometry.ASPECT_LANDSCAPE), YELLOW);
        drawOutline(FrameGeometry.cropOutline(srcW, srcH, rot, FrameGeometry.ASPECT_PORTRAIT), CYAN);
    }

    /** frameHeight: 결과 프레임 세로 픽셀(주사선 간격을 해상도와 무관하게 4px로 맞춘다). */
    private void drawOes(FloatBuffer positions, float[] texCoords, Filters.Filter f, int frameHeight) {
        GLES20.glUseProgram(oesProgram);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glUniformMatrix4fv(oesMatrix, 1, false, texMatrix, 0);
        GLES20.glUniform4f(uTone, f.exposure, f.contrast, f.saturation, f.fade);
        GLES20.glUniform4f(uColor, f.temperature, f.tint, f.vignette, f.grain);
        GLES20.glUniform3fv(uShadow, 1, f.shadow, 0);
        GLES20.glUniform3fv(uHighlight, 1, f.highlight, 0);
        GLES20.glUniform1f(uSeed, (frameCount % 97) * 0.013f);
        GLES20.glUniform1f(uLines, frameHeight / 4f);
        GLES20.glUniform4f(uFx, f.chroma, f.scanlines, f.soften, f.jitter);
        // 결과 프레임의 가로(BL→BR)·세로(BL→TL) 방향. 회전·크롭을 반영해 효과 방향을 맞춘다.
        GLES20.glUniform2f(uDirX, texCoords[2] - texCoords[0], texCoords[3] - texCoords[1]);
        GLES20.glUniform2f(uDirY, texCoords[4] - texCoords[0], texCoords[5] - texCoords[1]);
        texBuf.position(0);
        texBuf.put(texCoords).position(0);
        positions.position(0);
        GLES20.glEnableVertexAttribArray(oesPos);
        GLES20.glVertexAttribPointer(oesPos, 2, GLES20.GL_FLOAT, false, 0, positions);
        GLES20.glEnableVertexAttribArray(oesTex);
        GLES20.glVertexAttribPointer(oesTex, 2, GLES20.GL_FLOAT, false, 0, texBuf);
        GLES20.glEnableVertexAttribArray(oesFrame);
        GLES20.glVertexAttribPointer(oesFrame, 2, GLES20.GL_FLOAT, false, 0, frameBuf);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(oesPos);
        GLES20.glDisableVertexAttribArray(oesTex);
        GLES20.glDisableVertexAttribArray(oesFrame);
    }

    private void updateStampTexture() {
        long now = SystemClock.uptimeMillis();
        if (stampReady && now - stampCheckedAtMs < 1000) return;
        stampCheckedAtMs = now;
        android.graphics.Bitmap bmp = dateStamp.renderIfChanged();
        if (bmp == null) return;
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, stampTexture);
        android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        bmp.recycle();
        stampReady = true;
    }

    /** 결과 프레임(모서리 BL, BR, TL, TR의 NDC) 안 (u, v) 지점의 NDC. */
    private static void framePoint(float[] corners, float u, float v, float[] out, int off) {
        out[off] = corners[0] + u * (corners[2] - corners[0]) + v * (corners[4] - corners[0]);
        out[off + 1] = corners[1] + u * (corners[3] - corners[1]) + v * (corners[5] - corners[1]);
    }

    /** 결과 프레임 오른쪽 아래에 날짜 스탬프를 겹친다. fw×fh는 결과 프레임 픽셀 크기. */
    private void drawStamp(float[] corners, int fw, int fh) {
        float min = Math.min(fw, fh);
        float sh = 0.085f * min;
        float sw = sh * DateStamp.WIDTH / DateStamp.HEIGHT;
        float m = 0.045f * min;
        float u0 = (fw - m - sw) / fw, u1 = (fw - m) / fw;
        float v0 = m / fh, v1 = (m + sh) / fh;
        float[] pos = new float[8];
        framePoint(corners, u0, v0, pos, 0);
        framePoint(corners, u1, v0, pos, 2);
        framePoint(corners, u0, v1, pos, 4);
        framePoint(corners, u1, v1, pos, 6);
        stampPosBuf.position(0);
        stampPosBuf.put(pos).position(0);

        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA); // 비트맵은 premultiplied
        GLES20.glUseProgram(texProgram);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, stampTexture);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(texProgram, "sTex"), 1);
        GLES20.glEnableVertexAttribArray(texPos);
        GLES20.glVertexAttribPointer(texPos, 2, GLES20.GL_FLOAT, false, 0, stampPosBuf);
        GLES20.glEnableVertexAttribArray(texTex);
        GLES20.glVertexAttribPointer(texTex, 2, GLES20.GL_FLOAT, false, 0, stampTexBuf);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(texPos);
        GLES20.glDisableVertexAttribArray(texTex);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glDisable(GLES20.GL_BLEND);
    }

    /** 3분할 격자(미리보기 전용, 녹화에는 들어가지 않음). */
    private void drawGrid(float[] corners) {
        float[] lines = new float[16];
        framePoint(corners, 1f / 3f, 0f, lines, 0);
        framePoint(corners, 1f / 3f, 1f, lines, 2);
        framePoint(corners, 2f / 3f, 0f, lines, 4);
        framePoint(corners, 2f / 3f, 1f, lines, 6);
        framePoint(corners, 0f, 1f / 3f, lines, 8);
        framePoint(corners, 1f, 1f / 3f, lines, 10);
        framePoint(corners, 0f, 2f / 3f, lines, 12);
        framePoint(corners, 1f, 2f / 3f, lines, 14);
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        GLES20.glUseProgram(colorProgram);
        GLES20.glUniform4fv(colorColor, 1, GRID_COLOR, 0);
        gridBuf.position(0);
        gridBuf.put(lines).position(0);
        GLES20.glLineWidth(2f);
        GLES20.glEnableVertexAttribArray(colorPos);
        GLES20.glVertexAttribPointer(colorPos, 2, GLES20.GL_FLOAT, false, 0, gridBuf);
        GLES20.glDrawArrays(GLES20.GL_LINES, 0, 8);
        GLES20.glDisableVertexAttribArray(colorPos);
        GLES20.glDisable(GLES20.GL_BLEND);
    }

    /** source 좌표(0..1) 사각형 테두리를 현재 viewport에 그린다. */
    private void drawOutline(float[] srcCoords, float[] color) {
        float[] ndc = new float[8];
        for (int i = 0; i < 8; i++) ndc[i] = srcCoords[i] * 2f - 1f;
        drawLoop(ndc, color, 6f);
    }

    private void drawLoop(float[] ndc, float[] color, float width) {
        GLES20.glUseProgram(colorProgram);
        GLES20.glUniform4fv(colorColor, 1, color, 0);
        lineBuf.position(0);
        lineBuf.put(ndc).position(0);
        GLES20.glLineWidth(width);
        GLES20.glEnableVertexAttribArray(colorPos);
        GLES20.glVertexAttribPointer(colorPos, 2, GLES20.GL_FLOAT, false, 0, lineBuf);
        GLES20.glDrawArrays(GLES20.GL_LINE_LOOP, 0, 4);
        GLES20.glDisableVertexAttribArray(colorPos);
    }

    private void runSync(Runnable r) {
        CountDownLatch latch = new CountDownLatch(1);
        RuntimeException[] error = new RuntimeException[1];
        handler.post(() -> {
            try {
                r.run();
            } catch (RuntimeException e) {
                error[0] = e;
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (error[0] != null) throw error[0];
    }
}
