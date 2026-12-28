package com.max.dualframe;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.os.Build;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** 후면/전면 카메라를 열어 SurfaceTexture 하나로 프레임을 계속 보낸다. */
final class CameraController {
    interface Listener {
        void onCameraError(String message);
    }

    static final class Config {
        String cameraId;
        Size size;
        int sensorOrientation;
        boolean realtimeTimestamps;
        boolean front;
        boolean continuousAf;
        /** 줌: Android 11+ 이고 기기가 지원하면 CONTROL_ZOOM_RATIO(초광각 1 미만 포함), 아니면 크롭 영역. */
        boolean zoomRatioApi;
        float zoomMin = 1f;
        float zoomMax = 1f;
        Rect activeArray;
        boolean eisAvailable;
        boolean oisAvailable;
        Range<Integer> fpsRange;
    }

    private static final String TAG = "CameraController";
    private static final long MAX_FRAME_DURATION_NS = 33_400_000L; // 30fps 이상
    /** 4:3 원본 최대 폭. 1920×1440보다 크면 어느 방향으로 들어도 두 크롭이 1080p에 가까워진다. */
    private static final int MAX_SOURCE_WIDTH = 3264;

    private final CameraManager manager;
    private final Listener listener;
    private HandlerThread thread;
    private Handler handler;
    private CameraDevice device;
    private CameraCaptureSession session;
    private volatile boolean closed;
    private CaptureRequest.Builder builder;
    private Config config;
    private volatile float zoom = 1f;
    private volatile boolean stabilization = true;
    private CountDownLatch closedLatch;

    CameraController(Context context, Listener listener) {
        this.manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        this.listener = listener;
    }

    /** 해당 방향 카메라가 있는지. */
    boolean hasCamera(boolean front) throws CameraAccessException {
        return findCamera(front) != null;
    }

    private String findCamera(boolean front) throws CameraAccessException {
        int want = front ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
        for (String id : manager.getCameraIdList()) {
            Integer facing = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == want) return id;
        }
        return null;
    }

    /**
     * 전면 카메라도 카메라 서비스가 버퍼 transform에 '기본 방향 회전 + 좌우 반전(거울)'을 넣어준다.
     * 거울 영상에서도 기기 회전 보정 방향은 후면과 같으므로 크롭 계산은 그대로 쓴다.
     * 저장 영상도 미리보기와 똑같이 거울 모드로 저장된다.
     */
    Config chooseConfig(boolean front) throws CameraAccessException {
        String chosen = findCamera(front);
        if (chosen == null) chosen = manager.getCameraIdList()[0];

        CameraCharacteristics chars = manager.getCameraCharacteristics(chosen);
        StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Config cfg = new Config();
        cfg.cameraId = chosen;
        cfg.size = chooseSize(map);
        Integer so = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        cfg.sensorOrientation = so != null ? so : 90;
        Integer ts = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
        cfg.realtimeTimestamps = ts != null && ts == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME;
        cfg.fpsRange = chooseFps(chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES));
        Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
        cfg.front = facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT;
        // 전면 카메라는 고정 초점인 경우가 많아 지원할 때만 연속 AF를 켠다.
        cfg.activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (Build.VERSION.SDK_INT >= 30) {
            Range<Float> zr = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
            if (zr != null) {
                cfg.zoomRatioApi = true;
                cfg.zoomMin = zr.getLower();
                cfg.zoomMax = zr.getUpper();
            }
        }
        if (!cfg.zoomRatioApi) {
            Float maxDigital = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            cfg.zoomMax = maxDigital != null ? maxDigital : 1f;
        }
        cfg.zoomMax = Math.min(cfg.zoomMax, 10f); // 그 이상은 화질이 무너져 쓸모가 적다
        int[] eis = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES);
        if (eis != null) {
            for (int m : eis) if (m == CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) cfg.eisAvailable = true;
        }
        int[] ois = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
        if (ois != null) {
            for (int m : ois) if (m == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) cfg.oisAvailable = true;
        }
        int[] afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        if (afModes != null) {
            for (int m : afModes) {
                if (m == CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO) cfg.continuousAf = true;
            }
        }
        return cfg;
    }

    /**
     * 4:3 원본이 가장 유리하다. 2560×1920 이상이면 세로로 들든 가로로 들든
     * 16:9·9:16 크롭이 모두 1080p 이상으로 나온다. 30fps를 못 내는 크기는 제외.
     */
    private static Size chooseSize(StreamConfigurationMap map) {
        Size[] sizes = map.getOutputSizes(SurfaceTexture.class);
        Size best = null;
        for (Size s : sizes) {
            if (s.getWidth() * 3 != s.getHeight() * 4) continue;
            if (s.getWidth() > MAX_SOURCE_WIDTH || s.getWidth() < 1280) continue;
            if (!fast(map, s)) continue;
            if (best == null || area(s) > area(best)) best = s;
        }
        if (best != null) return best;
        for (Size s : sizes) {
            if (s.getWidth() * 9 != s.getHeight() * 16 || s.getWidth() > 1920) continue;
            if (!fast(map, s)) continue;
            if (best == null || area(s) > area(best)) best = s;
        }
        if (best != null) return best;
        for (Size s : sizes) {
            if (s.getWidth() > 1920) continue;
            if (best == null || area(s) > area(best)) best = s;
        }
        return best != null ? best : sizes[0];
    }

    private static boolean fast(StreamConfigurationMap map, Size s) {
        long d = map.getOutputMinFrameDuration(SurfaceTexture.class, s);
        return d <= MAX_FRAME_DURATION_NS;
    }

    private static long area(Size s) {
        return (long) s.getWidth() * s.getHeight();
    }

    /** 고정 30fps가 있으면 그것, 없으면 상한 30을 포함하는 가장 넓은 범위. */
    private static Range<Integer> chooseFps(Range<Integer>[] ranges) {
        if (ranges == null) return null;
        Range<Integer> best = null;
        for (Range<Integer> r : ranges) {
            if (r.getLower() == 30 && r.getUpper() == 30) return r;
            if (r.getUpper() == 30 && (best == null || r.getLower() < best.getLower())) best = r;
        }
        return best;
    }

    @SuppressLint("MissingPermission") // MainActivity가 CAMERA 권한을 확인한 뒤 호출한다.
    void open(Config cfg, Surface target) throws CameraAccessException {
        // 이전 close()에서 켜진 플래그를 되돌린다. (이게 남아 있으면 재개 시 카메라가 열리자마자 닫혀 검은 화면이 됨)
        closed = false;
        config = cfg;
        builder = null;
        zoom = Math.max(cfg.zoomMin, Math.min(cfg.zoomMax, zoom));
        closedLatch = new CountDownLatch(1);
        CountDownLatch latch = closedLatch;
        thread = new HandlerThread("camera");
        thread.start();
        handler = new Handler(thread.getLooper());
        manager.openCamera(cfg.cameraId, new CameraDevice.StateCallback() {
            @Override
            public void onOpened(CameraDevice camera) {
                if (closed) {
                    camera.close();
                    return;
                }
                device = camera;
                startSession(cfg, target);
            }

            @Override
            public void onClosed(CameraDevice camera) {
                latch.countDown();
            }

            @Override
            public void onDisconnected(CameraDevice camera) {
                camera.close();
                device = null;
                if (!closed) listener.onCameraError("카메라 연결이 끊겼습니다");
            }

            @Override
            public void onError(CameraDevice camera, int error) {
                camera.close();
                device = null;
                if (!closed) listener.onCameraError("카메라 오류 " + error);
            }
        }, handler);
    }

    @SuppressWarnings("deprecation")
    private void startSession(Config cfg, Surface target) {
        try {
            device.createCaptureSession(Collections.singletonList(target),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession s) {
                            if (device == null || closed) return;
                            session = s;
                            try {
                                CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                                b.addTarget(target);
                                b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
                                if (cfg.continuousAf) {
                                    b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                                }
                                if (cfg.fpsRange != null) {
                                    b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, cfg.fpsRange);
                                }
                                builder = b;
                                applyAndRepeat();
                            } catch (CameraAccessException | IllegalStateException e) {
                                Log.e(TAG, "repeating request failed", e);
                                listener.onCameraError("미리보기 시작 실패");
                            }
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession s) {
                            listener.onCameraError("카메라 세션 설정 실패");
                        }
                    }, handler);
        } catch (CameraAccessException | IllegalStateException e) {
            Log.e(TAG, "createCaptureSession failed", e);
            listener.onCameraError("카메라 세션 생성 실패");
        }
    }

    /** 카메라를 바꿀 때 1배로 되돌린다(다음 open에서 적용). */
    void resetZoom() {
        zoom = 1f;
    }

    float getZoom() {
        return zoom;
    }

    /** 줌 배율 변경. 범위 밖이면 잘라낸다. 실제 적용 배율을 돌려준다. */
    float setZoom(float ratio) {
        Config cfg = config;
        if (cfg == null) return zoom;
        zoom = Math.max(cfg.zoomMin, Math.min(cfg.zoomMax, ratio));
        postApply();
        return zoom;
    }

    void setStabilization(boolean on) {
        stabilization = on;
        postApply();
    }

    private void postApply() {
        Handler h = handler;
        if (h != null) h.post(this::applyAndRepeat);
    }

    /** 카메라 스레드: 줌·손떨림 보정을 반영해 반복 요청을 다시 건다. */
    private void applyAndRepeat() {
        CaptureRequest.Builder b = builder;
        CameraCaptureSession s = session;
        Config cfg = config;
        if (b == null || s == null || cfg == null || closed) return;
        if (cfg.zoomRatioApi && Build.VERSION.SDK_INT >= 30) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom);
        } else if (cfg.activeArray != null) {
            Rect a = cfg.activeArray;
            int w = Math.round(a.width() / zoom), h = Math.round(a.height() / zoom);
            int l = a.left + (a.width() - w) / 2, t = a.top + (a.height() - h) / 2;
            b.set(CaptureRequest.SCALER_CROP_REGION, new Rect(l, t, l + w, t + h));
        }
        if (cfg.eisAvailable) {
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, stabilization
                    ? CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                    : CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        }
        if (cfg.oisAvailable) {
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, stabilization
                    ? CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                    : CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF);
        }
        try {
            s.setRepeatingRequest(b.build(), null, handler);
        } catch (CameraAccessException | IllegalStateException e) {
            Log.e(TAG, "repeating request failed", e);
            listener.onCameraError("미리보기 시작 실패");
        }
    }

    /** 카메라 스레드에서 닫고 끝날 때까지 기다린다. */
    void close() {
        closed = true;
        if (thread == null) return;
        handler.post(() -> {
            builder = null;
            if (session != null) {
                try {
                    session.close();
                } catch (IllegalStateException ignored) {
                }
                session = null;
            }
            if (device != null) {
                device.close();
                device = null;
            } else {
                closedLatch.countDown(); // 아직 열리기 전: onOpened에서 바로 닫는다.
            }
        });
        // 다음 openCamera가 '사용 중' 오류를 내지 않도록 실제로 닫힐 때까지 기다린다.
        try {
            closedLatch.await(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        thread.quitSafely();
        try {
            thread.join(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        thread = null;
    }
}
