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

import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;

/**
 * GL 스레드. 카메라 프레임(OES 텍스처) 하나를
 * ① 미리보기(전체 + 크롭 테두리) ② 16:9 인코더 ③ 9:16 인코더에 각각 그린다.
 */
final class Pipeline implements SurfaceTexture.OnFrameAvailableListener {
    private static final String TAG = "Pipeline";

    private static final String VERTEX_OES =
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

    private static final float[] QUAD = {-1, -1, 1, -1, -1, 1, 1, 1};
    private static final float[] FULL_TEX = {0, 0, 1, 0, 0, 1, 1, 1};
    private static final float[] YELLOW = {1f, 0.84f, 0.31f, 1f};
    private static final float[] CYAN = {0.30f, 0.82f, 0.88f, 1f};

    private final HandlerThread thread;
    private final Handler handler;
    private final float[] texMatrix = new float[16];
    private final FloatBuffer quadBuf = GlUtil.floatBuffer(8);
    private final FloatBuffer texBuf = GlUtil.floatBuffer(8);
    private final FloatBuffer lineBuf = GlUtil.floatBuffer(8);

    // 아래는 모두 GL 스레드 전용
    private EglCore egl;
    private EGLSurface pbuffer;
    private SurfaceTexture surfaceTexture;
    private Surface cameraSurface;
    private int oesProgram, oesPos, oesTex, oesMatrix;
    private int colorProgram, colorPos, colorColor;
    private EGLSurface previewSurface;
    private int previewW, previewH;
    private int srcW = 1, srcH = 1;
    private boolean realtimeTimestamps;
    private DualRecorder recorder;
    private int recordRotation;
    private float[][] recordTexCoords;
    private long lastPtsNs;

    private volatile int deviceRotation;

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
        oesMatrix = GLES20.glGetUniformLocation(oesProgram, "uTexMatrix");
        colorProgram = GlUtil.createProgram(VERTEX_COLOR, FRAGMENT_COLOR);
        colorPos = GLES20.glGetAttribLocation(colorProgram, "aPos");
        colorColor = GLES20.glGetUniformLocation(colorProgram, "uColor");
        quadBuf.put(QUAD).position(0);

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
            try {
                previewSurface = egl.createWindowSurface(surface);
                previewW = width;
                previewH = height;
            } catch (RuntimeException e) {
                Log.e(TAG, "preview surface failed", e);
            }
        });
    }

    /** SurfaceView가 사라지기 전에 반드시 끝나야 하므로 동기 호출. */
    void clearPreviewSurface() {
        runSync(this::releasePreview);
    }

    private void releasePreview() {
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
            egl.makeCurrent(previewSurface != null ? previewSurface : pbuffer);
            surfaceTexture.updateTexImage();
            surfaceTexture.getTransformMatrix(texMatrix);
            long ts = surfaceTexture.getTimestamp();

            if (previewSurface != null) {
                drawPreview();
                egl.swapBuffers(previewSurface);
            }

            DualRecorder r = recorder;
            if (r != null) {
                // 오디오와 같은 System.nanoTime() 기준으로 맞춘다.
                long ptsNs = realtimeTimestamps
                        ? ts - (SystemClock.elapsedRealtimeNanos() - System.nanoTime())
                        : ts;
                if (ptsNs <= lastPtsNs) return;
                lastPtsNs = ptsNs;
                for (int i = 0; i < r.encoders.length; i++) {
                    VideoEncoder enc = r.encoders[i];
                    egl.makeCurrent(enc.eglSurface);
                    GLES20.glViewport(0, 0, enc.width, enc.height);
                    drawOes(recordTexCoords[i]);
                    egl.setPresentationTime(enc.eglSurface, ptsNs);
                    egl.swapBuffers(enc.eglSurface);
                    enc.drain(false);
                }
                r.onVideoFrame(ptsNs / 1000);
            }
        } catch (RuntimeException e) {
            Log.e(TAG, "frame failed", e);
        }
    }

    private void drawPreview() {
        GLES20.glViewport(0, 0, previewW, previewH);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        // 원본 전체를 화면에 맞춰(레터박스) 보여준다.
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
        drawOes(FULL_TEX);

        int rot = recorder != null ? recordRotation : deviceRotation;
        drawOutline(FrameGeometry.cropOutline(srcW, srcH, rot, FrameGeometry.ASPECT_LANDSCAPE), YELLOW);
        drawOutline(FrameGeometry.cropOutline(srcW, srcH, rot, FrameGeometry.ASPECT_PORTRAIT), CYAN);
    }

    private void drawOes(float[] texCoords) {
        GLES20.glUseProgram(oesProgram);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glUniformMatrix4fv(oesMatrix, 1, false, texMatrix, 0);
        texBuf.position(0);
        texBuf.put(texCoords).position(0);
        GLES20.glEnableVertexAttribArray(oesPos);
        GLES20.glVertexAttribPointer(oesPos, 2, GLES20.GL_FLOAT, false, 0, quadBuf);
        GLES20.glEnableVertexAttribArray(oesTex);
        GLES20.glVertexAttribPointer(oesTex, 2, GLES20.GL_FLOAT, false, 0, texBuf);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(oesPos);
        GLES20.glDisableVertexAttribArray(oesTex);
    }

    /** source 좌표(0..1) 사각형 테두리를 현재 viewport에 그린다. */
    private void drawOutline(float[] srcCoords, float[] color) {
        float[] ndc = new float[8];
        for (int i = 0; i < 8; i++) ndc[i] = srcCoords[i] * 2f - 1f;
        GLES20.glUseProgram(colorProgram);
        GLES20.glUniform4fv(colorColor, 1, color, 0);
        lineBuf.position(0);
        lineBuf.put(ndc).position(0);
        GLES20.glLineWidth(6f);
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
