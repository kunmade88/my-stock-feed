package com.max.dualframe;

import android.Manifest;
import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.OrientationEventListener;
import android.view.ScaleGestureDetector;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity implements SurfaceHolder.Callback,
        CameraController.Listener, DualRecorder.Listener {
    private static final String TAG = "MainActivity";
    private static final int REQ_PERMISSIONS = 1;
    private static final int[] TIMER_STEPS = {0, 3, 10};

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService photoExecutor = Executors.newSingleThreadExecutor();
    private SharedPreferences prefs;

    private TextView status, filterName, countdownText;
    private ImageButton recordButton;
    private TextView viewModeButton, filterButton, switchButton, photoButton;
    private TextView gridChip, stabChip, timerChip, stampChip;
    private LinearLayout zoomBar;
    private View flash;

    private OrientationEventListener orientationListener;
    private CameraController camera;
    private CameraController.Config cameraConfig;
    private Pipeline pipeline;
    private SurfaceHolder holder;
    private int surfaceW, surfaceH;
    private int rotation;

    // 녹화 상태
    private boolean recording;
    private boolean saving;
    private long recordStartMs;
    private DualRecorder activeRecorder;
    private TextView pauseButton;
    private boolean recPaused;
    private long pausedAtMs, pausedTotalMs;

    // 사용자 설정 (앱을 다시 열어도 유지)
    private int previewMode;
    private int filterIndex;
    private boolean useFront;
    private boolean grid;
    private boolean stabilization;
    private int timerSeconds;
    private int stampMode;

    // 줌
    private final List<Float> zoomPresets = new ArrayList<>();
    private long lastScaleMs;

    // 타이머
    private Runnable pendingShot;
    private int countdownLeft;

    // 검은 화면 감시
    private boolean resumed;
    private long lastFrameCount = -1;
    private int stalledSeconds;
    private int restarts;

    private final Runnable photoTimeout = () -> photoButton.setEnabled(true);
    private final Runnable hideOverlay = () -> filterName.setVisibility(View.GONE);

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

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (!recording) return;
            long now = SystemClock.elapsedRealtime();
            long sec = (now - recordStartMs - pausedTotalMs - (recPaused ? now - pausedAtMs : 0)) / 1000;
            String t = String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60);
            if (recPaused) {
                // 깜빡이는 일시정지 표시
                boolean on = (now / 500) % 2 == 0;
                status.setText((on ? "❚❚ 일시정지  " : "     일시정지  ") + t);
            } else {
                status.setText("● REC  " + t);
            }
            main.postDelayed(this, 500);
        }
    };

    private final Runnable countdownTick = new Runnable() {
        @Override
        public void run() {
            if (pendingShot == null) return;
            if (countdownLeft <= 0) {
                Runnable shot = pendingShot;
                cancelCountdown();
                shot.run();
                return;
            }
            countdownText.setText(String.valueOf(countdownLeft));
            countdownText.setVisibility(View.VISIBLE);
            countdownLeft--;
            main.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        previewMode = prefs.getInt("previewMode", Pipeline.MODE_RESULT);
        filterIndex = Math.min(prefs.getInt("filter", 0), Filters.ALL.length - 1);
        useFront = prefs.getBoolean("front", false);
        grid = prefs.getBoolean("grid", true);
        stabilization = prefs.getBoolean("stab", true);
        timerSeconds = prefs.getInt("timer", 0);
        stampMode = prefs.getInt("stamp", Pipeline.STAMP_AUTO);

        camera = new CameraController(this, this);

        status = findViewById(R.id.status);
        filterName = findViewById(R.id.filter_name);
        countdownText = findViewById(R.id.countdown);
        flash = findViewById(R.id.flash);
        zoomBar = findViewById(R.id.zoom_bar);

        recordButton = findViewById(R.id.record);
        recordButton.setOnClickListener(v -> onRecordPressed());
        pauseButton = findViewById(R.id.pause);
        pauseButton.setOnClickListener(v -> togglePause());
        photoButton = findViewById(R.id.photo);
        photoButton.setOnClickListener(v -> onPhotoPressed());
        findViewById(R.id.editor).setOnClickListener(v -> {
            if (recording || saving) return;
            startActivity(new android.content.Intent(this, EditorActivity.class));
        });

        viewModeButton = findViewById(R.id.view_mode);
        viewModeButton.setOnClickListener(v -> {
            previewMode = previewMode == Pipeline.MODE_RESULT ? Pipeline.MODE_SOURCE : Pipeline.MODE_RESULT;
            if (pipeline != null) pipeline.setPreviewMode(previewMode);
            saveSettings();
            updateButtons();
        });
        filterButton = findViewById(R.id.filter);
        filterButton.setOnClickListener(v -> changeFilter(1));
        switchButton = findViewById(R.id.switch_camera);
        switchButton.setOnClickListener(v -> {
            if (recording || saving || pendingShot != null) return;
            useFront = !useFront;
            camera.resetZoom();
            restarts = 0;
            saveSettings();
            restartCamera();
            updateButtons();
        });
        try {
            if (!camera.hasCamera(true)) switchButton.setVisibility(View.GONE);
        } catch (Exception e) {
            switchButton.setVisibility(View.GONE);
        }

        gridChip = findViewById(R.id.opt_grid);
        gridChip.setOnClickListener(v -> {
            grid = !grid;
            if (pipeline != null) pipeline.setGrid(grid);
            saveSettings();
            updateButtons();
        });
        stabChip = findViewById(R.id.opt_stab);
        stabChip.setOnClickListener(v -> {
            stabilization = !stabilization;
            camera.setStabilization(stabilization);
            saveSettings();
            updateButtons();
            showOverlay(stabilization ? "손떨림 보정 켬" : "손떨림 보정 끔");
        });
        timerChip = findViewById(R.id.opt_timer);
        timerChip.setOnClickListener(v -> {
            int i = 0;
            while (i < TIMER_STEPS.length && TIMER_STEPS[i] != timerSeconds) i++;
            timerSeconds = TIMER_STEPS[(i + 1) % TIMER_STEPS.length];
            saveSettings();
            updateButtons();
        });
        stampChip = findViewById(R.id.opt_stamp);
        stampChip.setOnClickListener(v -> {
            stampMode = (stampMode + 1) % 3;
            if (pipeline != null) pipeline.setStampMode(stampMode);
            saveSettings();
            updateButtons();
            showOverlay(stampMode == Pipeline.STAMP_AUTO ? "날짜 스탬프: 캠코더 필터에서만"
                    : stampMode == Pipeline.STAMP_ON ? "날짜 스탬프: 항상" : "날짜 스탬프: 끔");
        });

        SurfaceView preview = findViewById(R.id.preview);
        preview.getHolder().addCallback(this);
        setupGestures(preview);
        updateButtons();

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

    /** 한 손가락 좌우 스와이프 = 필터, 두 손가락 벌리기/오므리기 = 줌. */
    private void setupGestures(SurfaceView preview) {
        ScaleGestureDetector pinch = new ScaleGestureDetector(this,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScale(ScaleGestureDetector d) {
                        float z = camera.setZoom(camera.getZoom() * d.getScaleFactor());
                        lastScaleMs = SystemClock.uptimeMillis();
                        showOverlay(formatZoom(z));
                        updateZoomBar();
                        return true;
                    }
                });
        GestureDetector swipe = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                if (pinch.isInProgress() || SystemClock.uptimeMillis() - lastScaleMs < 400) return false;
                // 폰을 가로로 들면 화면 기준으로는 위아래 스와이프가 되므로 더 큰 축을 쓴다.
                float v = Math.abs(vx) >= Math.abs(vy) ? vx : -vy;
                if (Math.abs(v) < 600) return false;
                changeFilter(v < 0 ? 1 : -1);
                return true;
            }
        });
        preview.setOnTouchListener((v, e) -> {
            pinch.onTouchEvent(e);
            if (e.getPointerCount() == 1) swipe.onTouchEvent(e);
            return true;
        });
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
        cancelCountdown();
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
    protected void onDestroy() {
        photoExecutor.shutdown();
        super.onDestroy();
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
            pipeline.setGrid(grid);
            pipeline.setStampMode(stampMode);
            lastFrameCount = -1;
            stalledSeconds = 0;
            CameraController.Config cfg = camera.chooseConfig(useFront);
            cameraConfig = cfg;
            pipeline.configureSource(cfg.size.getWidth(), cfg.size.getHeight(),
                    cfg.sensorOrientation, cfg.realtimeTimestamps);
            if (holder != null) pipeline.setPreviewSurface(holder.getSurface(), surfaceW, surfaceH);
            camera.setStabilization(stabilization);
            camera.open(cfg, pipeline.getCameraSurface());
            stabChip.setVisibility(cfg.eisAvailable || cfg.oisAvailable ? View.VISIBLE : View.GONE);
            buildZoomBar(cfg);
            updateIdleStatus();
        } catch (Exception e) {
            Log.e(TAG, "camera start failed", e);
            status.setText("카메라 시작 실패: " + e.getMessage());
        }
    }

    private void restartCamera() {
        camera.close();
        if (pipeline != null) {
            pipeline.release();
            pipeline = null;
        }
        startCamera();
    }

    // ---------- 줌 ----------

    /** 초광각(1 미만, 지원 시) · 1× · 2× · 5× 바로가기. */
    private void buildZoomBar(CameraController.Config cfg) {
        zoomPresets.clear();
        if (cfg.zoomMin < 0.95f) zoomPresets.add(Math.round(cfg.zoomMin * 10f) / 10f);
        zoomPresets.add(1f);
        if (cfg.zoomMax >= 2f) zoomPresets.add(2f);
        if (cfg.zoomMax >= 5f) zoomPresets.add(5f);
        zoomBar.removeAllViews();
        if (zoomPresets.size() < 2) return;
        for (float z : zoomPresets) {
            TextView chip = new TextView(this, null, 0, R.style.Chip);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(32));
            lp.setMarginStart(dp(4));
            lp.setMarginEnd(dp(4));
            chip.setLayoutParams(lp);
            chip.setText(formatZoom(z));
            chip.setOnClickListener(v -> {
                float applied = camera.setZoom(z);
                showOverlay(formatZoom(applied));
                updateZoomBar();
            });
            zoomBar.addView(chip);
        }
        updateZoomBar();
    }

    private void updateZoomBar() {
        float z = camera.getZoom();
        int nearest = -1;
        float best = Float.MAX_VALUE;
        for (int i = 0; i < zoomPresets.size(); i++) {
            float d = Math.abs(zoomPresets.get(i) - z);
            if (d < best) {
                best = d;
                nearest = i;
            }
        }
        for (int i = 0; i < zoomBar.getChildCount(); i++) {
            TextView chip = (TextView) zoomBar.getChildAt(i);
            boolean exact = i == nearest && best < 0.05f;
            chip.setSelected(exact);
            chip.setText(i == nearest && !exact ? formatZoom(z) : formatZoom(zoomPresets.get(i)));
        }
    }

    private static String formatZoom(float z) {
        if (Math.abs(z - Math.round(z)) < 0.05f) return Math.round(z) + "×";
        return String.format(Locale.US, "%.1f×", z);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ---------- 촬영 (타이머 포함) ----------

    private void onPhotoPressed() {
        if (pendingShot != null) {
            cancelCountdown();
            return;
        }
        runWithTimer(this::takePhoto);
    }

    private void onRecordPressed() {
        if (pendingShot != null) {
            cancelCountdown();
            return;
        }
        if (recording) {
            stopRecording(); // 정지는 즉시
        } else {
            runWithTimer(this::startRecording);
        }
    }

    /** 녹화 일시정지 ↔ 계속. 같은 파일에 이어서 기록된다. */
    private void togglePause() {
        if (!recording || activeRecorder == null) return;
        long now = SystemClock.elapsedRealtime();
        if (recPaused) {
            activeRecorder.resume();
            recPaused = false;
            pausedTotalMs += now - pausedAtMs;
            pauseButton.setSelected(false);
            pauseButton.setText("❚❚");
            pauseButton.setTextColor(0xFFFFFFFF);
            pauseButton.setContentDescription("일시정지");
        } else {
            activeRecorder.pause();
            recPaused = true;
            pausedAtMs = now;
            pauseButton.setSelected(true);
            pauseButton.setText("▶");
            pauseButton.setTextColor(0xFF1A1A1A);
            pauseButton.setContentDescription("계속 녹화");
            Toast.makeText(this, "일시정지 · ▶ 를 누르면 같은 영상에 이어서 찍힙니다", Toast.LENGTH_SHORT).show();
        }
        main.removeCallbacks(ticker);
        main.post(ticker);
    }

    private void runWithTimer(Runnable shot) {
        if (timerSeconds <= 0) {
            shot.run();
            return;
        }
        pendingShot = shot;
        countdownLeft = timerSeconds;
        main.post(countdownTick);
    }

    private void cancelCountdown() {
        pendingShot = null;
        main.removeCallbacks(countdownTick);
        countdownText.setVisibility(View.GONE);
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

    private void startRecording() {
        if (pipeline == null || saving || recording) return;
        boolean audio = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        try {
            DualRecorder recorder = DualRecorder.create(this, audio, this);
            pipeline.startRecording(recorder);
            activeRecorder = recorder;
        } catch (Exception e) {
            Log.e(TAG, "record start failed", e);
            Toast.makeText(this, "녹화 시작 실패: " + e.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }
        recording = true;
        recordButton.setSelected(true);
        switchButton.setEnabled(false);
        recordStartMs = SystemClock.elapsedRealtime();
        recPaused = false;
        pausedTotalMs = 0;
        pauseButton.setSelected(false);
        pauseButton.setText("❚❚");
        pauseButton.setTextColor(0xFFFFFFFF);
        pauseButton.setVisibility(View.VISIBLE);
        main.post(ticker);
    }

    private void stopRecording() {
        if (!recording) return;
        recording = false;
        saving = true;
        if (recPaused && activeRecorder != null) activeRecorder.resume();   // 쉬던 중 정지해도 그대로 저장
        recPaused = false;
        activeRecorder = null;
        pauseButton.setVisibility(View.GONE);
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
            activeRecorder = null;
            recPaused = false;
            pauseButton.setVisibility(View.GONE);
            Toast.makeText(this, "녹화를 시작하지 못했습니다", Toast.LENGTH_LONG).show();
        } else if (saved == 2) {
            Toast.makeText(this, "16:9 · 9:16 두 영상 저장 완료 (Movies/DualFrame)", Toast.LENGTH_LONG).show();
        } else {
            Toast.makeText(this, "저장된 파일 " + saved + "개", Toast.LENGTH_LONG).show();
        }
        updateIdleStatus();
    }

    // ---------- 필터·화면 ----------

    private void changeFilter(int step) {
        int n = Filters.ALL.length;
        filterIndex = ((filterIndex + step) % n + n) % n;
        Filters.Filter f = Filters.ALL[filterIndex];
        if (pipeline != null) pipeline.setFilter(f);
        showOverlay(f.name);
        saveSettings();
        updateButtons();
    }

    private void showOverlay(String text) {
        filterName.setText(text);
        filterName.setVisibility(View.VISIBLE);
        main.removeCallbacks(hideOverlay);
        main.postDelayed(hideOverlay, 1000);
    }

    private void updateButtons() {
        viewModeButton.setText(previewMode == Pipeline.MODE_RESULT ? "결과 보기" : "원본 보기");
        filterButton.setText(Filters.ALL[filterIndex].name);
        switchButton.setText(useFront ? "후면으로" : "전면으로");
        gridChip.setSelected(grid);
        stabChip.setSelected(stabilization);
        stabChip.setText(stabilization ? "보정 켬" : "보정 끔");
        timerChip.setSelected(timerSeconds > 0);
        timerChip.setText(timerSeconds > 0 ? "타이머 " + timerSeconds + "초" : "타이머 끔");
        stampChip.setSelected(stampMode != Pipeline.STAMP_OFF);
        stampChip.setText(stampMode == Pipeline.STAMP_AUTO ? "날짜 자동"
                : stampMode == Pipeline.STAMP_ON ? "날짜 켬" : "날짜 끔");
    }

    private void saveSettings() {
        prefs.edit()
                .putInt("previewMode", previewMode)
                .putInt("filter", filterIndex)
                .putBoolean("front", useFront)
                .putBoolean("grid", grid)
                .putBoolean("stab", stabilization)
                .putInt("timer", timerSeconds)
                .putInt("stamp", stampMode)
                .apply();
    }

    private void updateIdleStatus() {
        if (pipeline == null) return;
        int[] src = pipeline.sourceSize();
        int[] l = FrameGeometry.cropPixels(src[0], src[1], rotation, FrameGeometry.ASPECT_LANDSCAPE);
        int[] p = FrameGeometry.cropPixels(src[0], src[1], rotation, FrameGeometry.ASPECT_PORTRAIT);
        status.setText(String.format(Locale.US, "원본 %d×%d  ·  16:9 %d×%d  ·  9:16 %d×%d",
                src[0], src[1], l[0], l[1], p[0], p[1]));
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
