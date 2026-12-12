package com.max.dualframe;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.OrientationEventListener;
import android.view.View;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowManager;
import android.widget.ImageButton;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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
    private TextView viewModeButton, filterButton, filterName, switchButton;
    private boolean useFront;
    private TextView photoButton;
    private View flash;
    private final ExecutorService photoExecutor = Executors.newSingleThreadExecutor();
    private final Runnable photoTimeout = () -> photoButton.setEnabled(true);
    private int previewMode = Pipeline.MODE_RESULT;
    private int filterIndex;
    private boolean resumed;
    private long lastFrameCount = -1;
    private int stalledSeconds;
    private int restarts;

    /** 카메라 프레임이 3초 이상 안 들어오면 카메라를 다시 연다(검은 화면 자동 복구). */
    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            if (!resumed) return;
            if (pipeline != null && !recording && !saving) {
                long count = pipeline.frameCount();
                if (count == lastFrameCount) {
                    stalledSeconds++;
                } else {
                    stalledSeconds = 0;
                    if (count > 30) restarts = 0;
                }
                lastFrameCount = count;
                if (stalledSeconds >= 3 && restarts < 3) {
                    restarts++;
                    Log.w(TAG, "no camera frames, restarting (" + restarts + ")");
                    status.setText("카메라 다시 연결 중…");
                    restartCamera();
                }
            }
            main.postDelayed(this, 1000);
        }
    };

    private final Runnable hideFilterName = () -> filterName.setVisibility(View.GONE);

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

        viewModeButton = findViewById(R.id.view_mode);
        filterButton = findViewById(R.id.filter);
        filterName = findViewById(R.id.filter_name);
        viewModeButton.setOnClickListener(v -> {
            previewMode = previewMode == Pipeline.MODE_RESULT ? Pipeline.MODE_SOURCE : Pipeline.MODE_RESULT;
            if (pipeline != null) pipeline.setPreviewMode(previewMode);
            updateButtons();
        });
        filterButton.setOnClickListener(v -> changeFilter(1));
        photoButton = findViewById(R.id.photo);
        flash = findViewById(R.id.flash);
        photoButton.setOnClickListener(v -> takePhoto());
        switchButton = findViewById(R.id.switch_camera);
        switchButton.setOnClickListener(v -> {
            if (recording || saving) return;
            useFront = !useFront;
            restarts = 0;
            restartCamera();
            updateButtons();
        });
        try {
            if (!camera.hasCamera(true)) switchButton.setVisibility(View.GONE);
        } catch (Exception e) {
            switchButton.setVisibility(View.GONE);
        }
        GestureDetector swipe = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                // 폰을 가로로 들면 화면 기준으로는 위아래 스와이프가 되므로 더 큰 축을 쓴다.
                float v = Math.abs(vx) >= Math.abs(vy) ? vx : -vy;
                if (Math.abs(v) < 600) return false;
                changeFilter(v < 0 ? 1 : -1);
                return true;
            }
        });
        preview.setOnTouchListener((v, e) -> swipe.onTouchEvent(e));
        updateButtons();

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
        resumed = true;
        restarts = 0;
        startCamera();
        main.postDelayed(watchdog, 1000);
    }

    @Override
    protected void onPause() {
        resumed = false;
        main.removeCallbacks(watchdog);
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
            pipeline.setPreviewMode(previewMode);
            pipeline.setFilter(Filters.ALL[filterIndex]);
            lastFrameCount = -1;
            stalledSeconds = 0;
            CameraController.Config cfg = camera.chooseConfig(useFront);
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

    private void takePhoto() {
        if (pipeline == null) return;
        photoButton.setEnabled(false);
        main.postDelayed(photoTimeout, 4000); // 프레임이 안 오면 버튼을 되살린다.
        flash.setAlpha(0.8f);
        flash.setVisibility(View.VISIBLE);
        flash.animate().alpha(0f).setDuration(250).withEndAction(() -> flash.setVisibility(View.GONE)).start();

        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String[] suffix = {"_16x9.jpg", "_9x16.jpg"};
        pipeline.takePhoto((pixels, sizes) -> photoExecutor.execute(() -> {
            int saved = 0;
            if (pixels != null) {
                for (int i = 0; i < pixels.length; i++) {
                    if (PhotoSaver.save(getContentResolver(), "DualFrame_" + stamp + suffix[i],
                            pixels[i], sizes[i][0], sizes[i][1])) {
                        saved++;
                    }
                }
            }
            int count = saved;
            main.post(() -> {
                main.removeCallbacks(photoTimeout);
                photoButton.setEnabled(true);
                Toast.makeText(this, count == 2
                        ? "16:9 · 9:16 사진 2장 저장 (Pictures/DualFrame)"
                        : "사진 저장 " + count + "장", Toast.LENGTH_SHORT).show();
            });
        }));
    }

    private void restartCamera() {
        camera.close();
        if (pipeline != null) {
            pipeline.release();
            pipeline = null;
        }
        startCamera();
    }

    private void changeFilter(int step) {
        int n = Filters.ALL.length;
        filterIndex = ((filterIndex + step) % n + n) % n;
        Filters.Filter f = Filters.ALL[filterIndex];
        if (pipeline != null) pipeline.setFilter(f);
        filterName.setText(f.name);
        filterName.setVisibility(View.VISIBLE);
        main.removeCallbacks(hideFilterName);
        main.postDelayed(hideFilterName, 1000);
        updateButtons();
    }

    private void updateButtons() {
        viewModeButton.setText(previewMode == Pipeline.MODE_RESULT ? "결과 보기" : "원본 보기");
        filterButton.setText(Filters.ALL[filterIndex].name);
        switchButton.setText(useFront ? "후면으로" : "전면으로");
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
        switchButton.setEnabled(false);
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
        switchButton.setEnabled(true);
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
