package com.max.dualframe;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 녹화 한 번: 16:9 / 9:16 영상 인코더 두 개 + 오디오 하나 + mp4 두 개. */
final class DualRecorder implements AudioCapture.VideoClock, MuxerSink.Listener {
    interface Listener {
        /** 메인 스레드에서 호출. saved = 실제로 저장된 파일 수(0~2). */
        void onRecordingSaved(int saved);
    }

    private static final String TAG = "DualRecorder";
    static final int FRAME_RATE = 30;
    private static final int BIT_RATE = 16_000_000; // 유튜브 1080p30 권장(8Mbps)보다 여유 있게

    final VideoEncoder[] encoders;
    private final MuxerSink[] sinks;
    private final AudioCapture audio;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile long firstVideoPtsUs = -1;
    private int finishedSinks;
    private int savedSinks;

    private DualRecorder(VideoEncoder[] encoders, MuxerSink[] sinks, AudioCapture audio, Listener listener) {
        this.encoders = encoders;
        this.sinks = sinks;
        this.audio = audio;
        this.listener = listener;
    }

    static DualRecorder create(Context context, boolean withAudio, Listener listener) throws IOException {
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        MuxerSink[] sinks = new MuxerSink[2];
        VideoEncoder[] encoders = new VideoEncoder[2];
        AudioCapture audio = null;
        DualRecorder[] self = new DualRecorder[1];
        MuxerSink.Listener relay = (sink, saved) -> self[0].onFinished(sink, saved);
        try {
            if (withAudio) {
                try {
                    audio = new AudioCapture(sinks, () -> self[0].firstVideoPtsUs());
                } catch (IOException | RuntimeException e) {
                    Log.w(TAG, "audio unavailable, recording video only", e);
                    audio = null;
                }
            }
            int tracks = audio != null ? 2 : 1;
            sinks[0] = new MuxerSink(context.getContentResolver(),
                    "DualFrame_" + stamp + "_16x9.mp4", "16:9", tracks, relay);
            sinks[1] = new MuxerSink(context.getContentResolver(),
                    "DualFrame_" + stamp + "_9x16.mp4", "9:16", tracks, relay);
            encoders[0] = new VideoEncoder(1920, 1080, FrameGeometry.ASPECT_LANDSCAPE, BIT_RATE, FRAME_RATE, sinks[0]);
            encoders[1] = new VideoEncoder(1080, 1920, FrameGeometry.ASPECT_PORTRAIT, BIT_RATE, FRAME_RATE, sinks[1]);
        } catch (IOException | RuntimeException e) {
            for (MuxerSink s : sinks) if (s != null) s.abort();
            for (VideoEncoder v : encoders) if (v != null) v.release();
            if (audio != null) audio.cancel();
            throw e instanceof IOException ? (IOException) e : new IOException(e);
        }
        self[0] = new DualRecorder(encoders, sinks, audio, listener);
        return self[0];
    }

    /** GL 스레드가 인코더 Surface를 준비한 뒤 호출. */
    void startAudio() {
        if (audio != null) audio.start();
    }

    /** GL 스레드: 프레임을 인코더에 넣을 때마다. */
    void onVideoFrame(long ptsUs) {
        if (firstVideoPtsUs < 0) firstVideoPtsUs = ptsUs;
    }

    /** GL 스레드: 영상 인코더를 모두 닫은 뒤. */
    void onVideoStopped() {
        if (audio != null) audio.requestStop();
    }

    /** GL 스레드에서 시작 자체가 실패했을 때. */
    void abort() {
        for (MuxerSink s : sinks) s.abort();
        for (VideoEncoder v : encoders) v.release();
        if (audio != null) audio.cancel();
        main.post(() -> listener.onRecordingSaved(-1));
    }

    @Override
    public long firstVideoPtsUs() {
        return firstVideoPtsUs;
    }

    @Override
    public void onFinished(MuxerSink sink, boolean saved) {
        boolean done;
        int savedCount;
        synchronized (this) {
            finishedSinks++;
            if (saved) savedSinks++;
            done = finishedSinks == sinks.length;
            savedCount = savedSinks;
        }
        Log.i(TAG, sink.label + (saved ? " saved" : " discarded"));
        if (done) main.post(() -> listener.onRecordingSaved(savedCount));
    }
}
