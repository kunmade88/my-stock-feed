package com.max.dualframe;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;

/**
 * 파일(영상·음악·효과음)의 소리를 48kHz 스테레오 16bit로 바꿔 필요한 만큼씩 꺼내 준다.
 * startUs~endUs 구간만 읽고, loop면 끝에서 처음으로 돌아간다. "asset:///경로"는 앱 내장 파일.
 */
final class PcmStream {
    static final int RATE = 48_000;
    private static final String TAG = "PcmStream";

    private final Context context;
    private final Uri uri;
    private final long startUs;
    private final long maxFrames;   // -1: 끝까지
    private final boolean loop;

    private MediaExtractor ex;
    private MediaCodec decoder;
    private boolean raw;            // audio/raw(WAV)는 디코더 없이 읽는다
    private int inRate = RATE, inCh = 2;
    private boolean inputDone, sourceDone, failed;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

    // 리샘플러 상태
    private double pos;
    private short carryL, carryR;
    private boolean hasCarry;

    // 출력 대기열(스테레오 프레임)
    private short[] queue = new short[8192 * 2];
    private int qStart, qEnd;       // 프레임 단위
    private long produced;          // 지금까지 내보낸 프레임
    private boolean finished;

    PcmStream(Context context, Uri uri, long startUs, long endUs, boolean loop) {
        this.context = context;
        this.uri = uri;
        this.startUs = Math.max(0, startUs);
        this.maxFrames = endUs < 0 ? -1 : Math.max(0, (endUs - this.startUs) * RATE / 1_000_000L);
        this.loop = loop;
    }

    boolean isFinished() {
        return finished;
    }

    /**
     * dst에 frames개 스테레오 프레임을 gain을 곱해 더한다(믹싱). 소리가 끝났으면 아무것도 더하지 않는다.
     */
    void mixInto(float[] dst, int frames, float gain) {
        int done = 0;
        while (done < frames && !finished) {
            if (qEnd == qStart && !fill()) break;
            int n = Math.min(frames - done, qEnd - qStart);
            if (maxFrames >= 0) n = (int) Math.min(n, maxFrames - produced);
            if (n <= 0) {
                finished = true;
                break;
            }
            for (int i = 0; i < n; i++) {
                int q = (qStart + i) * 2;
                int d = (done + i) * 2;
                dst[d] += queue[q] * gain;
                dst[d + 1] += queue[q + 1] * gain;
            }
            qStart += n;
            done += n;
            produced += n;
            if (maxFrames >= 0 && produced >= maxFrames) finished = true;
        }
        if (finished) release();
    }

    /** 대기열을 채운다. 더 나올 소리가 없으면 false. */
    private boolean fill() {
        if (failed) {
            finished = true;
            return false;
        }
        if (qStart == qEnd) {
            qStart = qEnd = 0;
        }
        int guard = 0;
        while (qEnd == qStart) {
            if (ex == null && !open()) {
                finished = true;
                return false;
            }
            if (sourceDone) {
                if (!loop || produced == 0 && guard > 0) {
                    finished = true;
                    return false;
                }
                closeSource();
                guard++;
                if (guard > 3) {
                    finished = true;
                    return false;
                }
                continue;
            }
            try {
                step();
            } catch (RuntimeException e) {
                Log.w(TAG, "decode error: " + uri, e);
                failed = true;
                finished = true;
                return false;
            }
        }
        return true;
    }

    private boolean open() {
        try {
            ex = new MediaExtractor();
            if ("asset".equals(uri.getScheme())) {
                String path = uri.getPath();
                if (path != null && path.startsWith("/")) path = path.substring(1);
                try (AssetFileDescriptor afd = context.getAssets().openFd(path)) {
                    ex.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
                }
            } else {
                ex.setDataSource(context, uri, null);
            }
            int track = -1;
            MediaFormat f = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat tf = ex.getTrackFormat(i);
                String mime = tf.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    track = i;
                    f = tf;
                    break;
                }
            }
            if (track < 0) {
                failed = true;
                ex.release();
                ex = null;
                return false;
            }
            ex.selectTrack(track);
            if (startUs > 0) ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            inRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            inCh = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            String mime = f.getString(MediaFormat.KEY_MIME);
            raw = MediaFormat.MIMETYPE_AUDIO_RAW.equals(mime);
            if (!raw) {
                decoder = MediaCodec.createDecoderByType(mime);
                decoder.configure(f, null, null, 0);
                decoder.start();
            }
            inputDone = false;
            sourceDone = false;
            pos = 0;
            hasCarry = false;
            return true;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "cannot open audio: " + uri, e);
            failed = true;
            if (ex != null) ex.release();
            ex = null;
            return false;
        }
    }

    private void step() {
        if (raw) {
            ByteBuffer buf = ByteBuffer.allocate(64 * 1024);
            int n = ex.readSampleData(buf, 0);
            if (n < 0) {
                sourceDone = true;
                return;
            }
            long pts = ex.getSampleTime();
            ex.advance();
            buf.position(0).limit(n);
            consume(buf, pts);
            return;
        }
        if (!inputDone) {
            int idx = decoder.dequeueInputBuffer(5_000);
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
        int out = decoder.dequeueOutputBuffer(info, 5_000);
        if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            MediaFormat of = decoder.getOutputFormat();
            inRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            inCh = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
        } else if (out >= 0) {
            if (info.size > 0) {
                ByteBuffer buf = decoder.getOutputBuffer(out);
                buf.position(info.offset).limit(info.offset + info.size);
                consume(buf, info.presentationTimeUs);
            }
            decoder.releaseOutputBuffer(out, false);
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) sourceDone = true;
        }
    }

    /** 디코딩된 PCM 한 덩어리 → (시작 구간 자르기) → 스테레오 → 48kHz → 대기열. */
    private void consume(ByteBuffer buf, long ptsUs) {
        ShortBuffer sb = buf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        int frames = sb.remaining() / Math.max(1, inCh);
        int skip = 0;
        if (startUs > 0 && ptsUs < startUs) {
            skip = (int) Math.min(frames, (startUs - ptsUs) * inRate / 1_000_000L);
        }
        if (skip >= frames) return;
        int n = frames - skip;
        short[] stereo = new short[n * 2];
        for (int i = 0; i < n; i++) {
            int s = (skip + i) * inCh;
            short l = sb.get(s);
            short r = inCh > 1 ? sb.get(s + 1) : l;
            stereo[i * 2] = l;
            stereo[i * 2 + 1] = r;
        }
        resample(stereo, n);
    }

    private void resample(short[] st, int frames) {
        if (inRate == RATE) {
            ensure(frames);
            System.arraycopy(st, 0, queue, qEnd * 2, frames * 2);
            qEnd += frames;
            return;
        }
        double step = inRate / (double) RATE;
        ensure((int) (frames / step) + 4);
        int off = hasCarry ? 1 : 0;
        int m = frames + off;
        while (pos + 1 < m) {
            int i = (int) pos;
            double fr = pos - i;
            short l0 = i == 0 && hasCarry ? carryL : st[(i - off) * 2];
            short r0 = i == 0 && hasCarry ? carryR : st[(i - off) * 2 + 1];
            short l1 = st[(i + 1 - off) * 2];
            short r1 = st[(i + 1 - off) * 2 + 1];
            ensure(1);
            queue[qEnd * 2] = (short) (l0 + (l1 - l0) * fr);
            queue[qEnd * 2 + 1] = (short) (r0 + (r1 - r0) * fr);
            qEnd++;
            pos += step;
        }
        if (frames > 0) {
            carryL = st[(frames - 1) * 2];
            carryR = st[(frames - 1) * 2 + 1];
            hasCarry = true;
            pos -= (m - 1);
        }
    }

    private void ensure(int moreFrames) {
        if ((qEnd + moreFrames) * 2 <= queue.length) return;
        int live = qEnd - qStart;
        if (qStart > 0 && (live + moreFrames) * 2 <= queue.length) {
            System.arraycopy(queue, qStart * 2, queue, 0, live * 2);
        } else {
            short[] bigger = new short[Math.max(queue.length * 2, (live + moreFrames) * 2 + 4096)];
            System.arraycopy(queue, qStart * 2, bigger, 0, live * 2);
            queue = bigger;
        }
        qStart = 0;
        qEnd = live;
    }

    private void closeSource() {
        if (decoder != null) {
            try {
                decoder.stop();
            } catch (RuntimeException ignored) {
            }
            decoder.release();
            decoder = null;
        }
        if (ex != null) {
            ex.release();
            ex = null;
        }
    }

    void release() {
        closeSource();
    }
}
