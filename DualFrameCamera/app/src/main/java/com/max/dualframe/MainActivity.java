package com.max.dualframe;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.OrientationEventListener;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowManager;
import android.widget.ImageButton;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

public class MainActivity extends Activity implements SurfaceHolder.Callback,
        CameraController.Listener, DualRecorder.Listener {
    private static final String TAG = "MainActivity";
    private static final int REQ_PERMISSIONS = 1;

    private final Handler main = new Handler(Looper.getMainLooper());
    private TextView status;
    private ImageButton recordButton;
    private OrientationEventListener orientationListener;
    private CameraController camera;
    private Pipeline pipeline;
    private SurfaceHolder holder;
    private int surfaceW, surfaceH;
    private int rotation;
    private boolean recording;
    private boolean saving;
    private long recordStartMs;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (!recording) return;
            long sec = (SystemClock.elapsedRealtime() - recordStartMs) / 1000;
            status.setText(String.format(Locale.US, "● REC  %02d:%02d", sec / 60, sec % 60));
            main.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        status = findViewById(R.id.status);
        recordButton = findViewById(R.id.record);
        recordButton.setOnClickListener(v -> toggleRecording());
        SurfaceView preview = findViewById(R.id.preview);
        preview.getHolder().addCallback(this);

        camera = new CameraController(this, this);
        orientationListener = new OrientationEventListener(this) {
            @Override
            public void onOrientationChanged(int orientation) {
                if (orientation == ORIENTATION_UNKNOWN) return;
                int snapped = ((orientation + 45) / 90 * 90) % 360;
                if (snapped != rotation) {
                    rotation = snapped;
                    if (pipeline != null) pipeline.setDeviceRotation(rotation);
                    if (!recording) updateIdleStatus();
                }
            }
        };
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO},
                    REQ_PERMISSIONS);
            status.setText("카메라 권한이 필요합니다");
            return;
        }
        orientationListener.enable();
        startCamera();
    }

    @Override
    protected void onPause() {
        if (recording) stopRecording();
        orientationListener.disable();
        camera.close();
        if (pipeline != null) {
            pipeline.release();
            pipeline = null;
        }
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode != REQ_PERMISSIONS) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            status.setText("카메라 권한이 거부되었습니다. 설정에서 허용해 주세요.");
        }
        // 권한이 허용되면 onResume이 다시 불리며 카메라가 시작된다.
    }

    private void startCamera() {
        if (pipeline != null) return;
        try {
            pipeline = new Pipeline();
            pipeline.setDeviceRotation(rotation);
            CameraController.Config cfg = camera.chooseConfig();
            pipeline.configureSource(cfg.size.getWidth(), cfg.size.getHeight(),
                    cfg.sensorOrientation, cfg.realtimeTimestamps);
            if (holder != null) pipeline.setPreviewSurface(holder.getSurface(), surfaceW, surfaceH);
            camera.open(cfg, pipeline.getCameraSurface());
            updateIdleStatus();
        } catch (Exception e) {
            Log.e(TAG, "camera start failed", e);
            status.setText("카메라 시작 실패: " + e.getMessage());
        }
    }

    private void updateIdleStatus() {
        if (pipeline == null) return;
        int[] src = pipeline.sourceSize();
        int[] l = FrameGeometry.cropPixels(src[0], src[1], rotation, FrameGeometry.ASPECT_LANDSCAPE);
        int[] p = FrameGeometry.cropPixels(src[0], src[1], rotation, FrameGeometry.ASPECT_PORTRAIT);
        status.setText(String.format(Locale.US, "원본 %d×%d  ·  16:9 %d×%d  ·  9:16 %d×%d",
                src[0], src[1], l[0], l[1], p[0], p[1]));
    }

    private void toggleRecording() {
        if (recording) {
            stopRecording();
        } else {
            startRecording();
        }
    }

    private void startRecording() {
        if (pipeline == null || saving) return;
        boolean audio = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        try {
            DualRecorder recorder = DualRecorder.create(this, audio, this);
            pipeline.startRecording(recorder);
        } catch (Exception e) {
            Log.e(TAG, "record start failed", e);
            Toast.makeText(this, "녹화 시작 실패: " + e.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }
        recording = true;
        recordButton.setSelected(true);
        recordStartMs = SystemClock.elapsedRealtime();
        main.post(ticker);
    }

    private void stopRecording() {
        if (!recording) return;
        recording = false;
        saving = true;
        recordButton.setSelected(false);
        recordButton.setEnabled(false);
        status.setText("저장 중…");
        if (pipeline != null) pipeline.stopRecording();
    }

    @Override
    public void onRecordingSaved(int saved) {
        saving = false;
        recordButton.setEnabled(true);
        if (saved < 0) {
            // GL 스레드에서 시작 자체가 실패한 경우
            recording = false;
            recordButton.setSelected(false);
            Toast.makeText(this, "녹화를 시작하지 못했습니다", Toast.LENGTH_LONG).show();
        } else if (saved == 2) {
            Toast.makeText(this, "16:9 · 9:16 두 영상 저장 완료 (Movies/DualFrame)", Toast.LENGTH_LONG).show();
        } else {
            Toast.makeText(this, "저장된 파일 " + saved + "개", Toast.LENGTH_LONG).show();
        }
        updateIdleStatus();
    }

    @Override
    public void onCameraError(String message) {
        main.post(() -> status.setText(message));
    }

    @Override
    public void surfaceCreated(SurfaceHolder h) {
    }

    @Override
    public void surfaceChanged(SurfaceHolder h, int format, int width, int height) {
        holder = h;
        surfaceW = width;
        surfaceH = height;
        if (pipeline != null) pipeline.setPreviewSurface(h.getSurface(), width, height);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder h) {
        holder = null;
        if (pipeline != null) pipeline.clearPreviewSurface();
    }
}
