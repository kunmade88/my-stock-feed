package com.max.dualframe;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;

/** 마이크 → AAC 인코더 하나 → 두 mp4에 같은 오디오를 기록한다. 자체 스레드에서 돈다. */
final class AudioCapture implements Runnable {
    interface VideoClock {
        /** 첫 영상 프레임 PTS(us). 아직 없으면 -1. */
        long firstVideoPtsUs();

        /** 원래 시각(ns)을 저장용 시각으로. 일시정지로 버릴 소리면 -1. */
        default long adjustNs(long rawNs) {
            return rawNs;
        }
    }

    private static final String TAG = "AudioCapture";
    private static final int SAMPLE_RATE = 48_000;
    private static final int BIT_RATE = 128_000;

    private final MuxerSink[] sinks;
    private final int[] tracks;
    private final VideoClock clock;
    private final AudioRecord record;
    private final MediaCodec codec;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private final Thread thread;
    private volatile boolean stopRequested;

    @SuppressLint("MissingPermission") // 호출 전에 RECORD_AUDIO 권한을 확인한다.
    AudioCapture(MuxerSink[] sinks, VideoClock clock) throws IOException {
        this.sinks = sinks;
        this.tracks = new int[sinks.length];
        java.util.Arrays.fill(tracks, -1);
        this.clock = clock;

        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        record = new AudioRecord(MediaRecorder.AudioSource.CAMCORDER, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                Math.max(minBuf * 4, 16_384));
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            record.release();
            throw new IOException("AudioRecord init failed");
        }

        MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1);
        format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE);
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384);
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
        } catch (RuntimeException e) {
            codec.release();
            record.release();
            throw e;
        }
        thread = new Thread(this, "audio");
    }

    void start() {
        thread.start();
    }

    void requestStop() {
        stopRequested = true;
    }

    /** start() 하지 않은 채 버릴 때. */
    void cancel() {
        record.release();
        codec.stop();
        codec.release();
    }

    @Override
    public void run() {
        long startNs = -1;
        long totalSamples = 0;
        try {
            record.startRecording();
            ByteBuffer scratch = ByteBuffer.allocateDirect(4096);
            long lastPtsUs = -1;
            while (!stopRequested) {
                // 소리를 먼저 읽고(마이크 버퍼가 넘치지 않게), 시각을 보고 버릴지 정한다.
                scratch.clear();
                int n = record.read(scratch, 4096);
                if (n > 0) {
                    int samples = n / 2;
                    if (startNs < 0) {
                        startNs = System.nanoTime() - samples * 1_000_000_000L / SAMPLE_RATE;
                    }
                    long rawNs = startNs + totalSamples * 1_000_000_000L / SAMPLE_RATE;
                    totalSamples += samples;
                    long adj = clock.adjustNs(rawNs);
                    if (adj >= 0 && adj / 1000 > lastPtsUs) {
                        int in = codec.dequeueInputBuffer(10_000);
                        if (in >= 0) {
                            ByteBuffer buf = codec.getInputBuffer(in);
                            buf.clear();
                            scratch.limit(n);
                            scratch.position(0);
                            if (buf.remaining() < n) scratch.limit(buf.remaining());
                            int len = scratch.remaining();
                            buf.put(scratch);
                            lastPtsUs = adj / 1000;
                            codec.queueInputBuffer(in, 0, len, lastPtsUs, 0);
                        }
                    }
                }
                drain(false);
            }
            int in = -1;
            for (int i = 0; i < 100 && in < 0; i++) {
                in = codec.dequeueInputBuffer(10_000);
                if (in < 0) drain(false);
            }
            if (in >= 0) {
                long lastUs = Math.max(0, lastPtsUs + 1000);
                codec.queueInputBuffer(in, 0, 0, lastUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                drain(true);
            }
        } catch (RuntimeException e) {
            Log.e(TAG, "audio loop failed", e);
        } finally {
            try {
                record.stop();
            } catch (RuntimeException ignored) {
            }
            record.release();
            try {
                codec.stop();
            } catch (RuntimeException ignored) {
            }
            codec.release();
            for (MuxerSink s : sinks) s.finishTrack();
        }
    }

    private void drain(boolean endOfStream) {
        int idleLoops = 0;
        while (true) {
            int index = codec.dequeueOutputBuffer(info, endOfStream ? 10_000 : 0);
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream || ++idleLoops > 200) return;
            } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat f = codec.getOutputFormat();
                for (int i = 0; i < sinks.length; i++) tracks[i] = sinks[i].addTrack(f);
            } else if (index >= 0) {
                ByteBuffer buf = codec.getOutputBuffer(index);
                boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                long firstVideo = clock.firstVideoPtsUs();
                // 첫 영상 프레임 이전 소리는 버려 두 파일 모두 영상과 동시에 시작하게 한다.
                if (buf != null && !config && info.size > 0
                        && firstVideo >= 0 && info.presentationTimeUs >= firstVideo) {
                    for (int i = 0; i < sinks.length; i++) sinks[i].writeSample(tracks[i], buf, info);
                }
                codec.releaseOutputBuffer(index, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
            }
        }
    }
}
