package com.max.dualframe;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * 1단계: 모든 클립의 소리를 48kHz 스테레오로 맞춰 이어 붙이고 AAC로 인코딩해 메모리에 모은다.
 * 클립마다 정확히 영상 길이만큼 채우거나(무음) 잘라서 영상과 어긋나지 않게 한다.
 */
final class AudioTrackBuilder {
    interface Progress {
        /** 처리한 타임라인 위치(us). false를 돌려주면 중단. */
        boolean onProgress(long timelineUs);
    }

    static final class Sample {
        final ByteBuffer data;
        final MediaCodec.BufferInfo info;

        Sample(ByteBuffer data, MediaCodec.BufferInfo info) {
            this.data = data;
            this.info = info;
        }
    }

    private static final String TAG = "AudioTrackBuilder";
    private static final int RATE = 48_000;
    private static final int CHANNELS = 2;
    private static final int FRAMES_PER_CHUNK = 1024;

    private final MediaCodec encoder;
    private final MediaCodec.BufferInfo encInfo = new MediaCodec.BufferInfo();
    private final short[] chunk = new short[FRAMES_PER_CHUNK * CHANNELS];
    private int chunkFrames;
    private long framesQueued;
    final List<Sample> samples = new ArrayList<>();
    MediaFormat outputFormat;

    AudioTrackBuilder() throws IOException {
        MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, CHANNELS);
        f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        f.setInteger(MediaFormat.KEY_BIT_RATE, 192_000);
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAMES_PER_CHUNK * CHANNELS * 2);
        encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        encoder.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        encoder.start();
    }

    /** 클립 하나의 소리를 정확히 durationUs 길이로 추가한다. */
    boolean appendClip(Context context, Uri uri, long durationUs, long timelineStartUs, Progress progress) {
        long targetFrames = durationUs * RATE / 1_000_000L;
        long written = 0;
        MediaExtractor ex = new MediaExtractor();
        MediaCodec decoder = null;
        try {
            ex.setDataSource(context, uri, null);
            int track = -1;
            MediaFormat inFormat = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat tf = ex.getTrackFormat(i);
                String mime = tf.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    track = i;
                    inFormat = tf;
                    break;
                }
            }
            if (track >= 0) {
                ex.selectTrack(track);
                decoder = MediaCodec.createDecoderByType(inFormat.getString(MediaFormat.KEY_MIME));
                decoder.configure(inFormat, null, null, 0);
                decoder.start();
                int inRate = inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                int inCh = inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                Resampler rs = new Resampler(inRate);
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                boolean inputDone = false, outputDone = false;
                while (!outputDone && written < targetFrames) {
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
                    if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat of = decoder.getOutputFormat();
                        inRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                        inCh = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                        rs = new Resampler(inRate);
                    } else if (out >= 0) {
                        if (info.size > 0) {
                            ByteBuffer buf = decoder.getOutputBuffer(out);
                            buf.position(info.offset).limit(info.offset + info.size);
                            ShortBuffer sb = buf.order(ByteOrder.nativeOrder()).asShortBuffer();
                            int frames = sb.remaining() / inCh;
                            short[] stereo = new short[frames * 2];
                            for (int i = 0; i < frames; i++) {
                                short l = sb.get(i * inCh);
                                short r = inCh > 1 ? sb.get(i * inCh + 1) : l;
                                stereo[i * 2] = l;
                                stereo[i * 2 + 1] = r;
                            }
                            written = rs.process(stereo, frames, written, targetFrames);
                        }
                        decoder.releaseOutputBuffer(out, false);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true;
                        long pos = timelineStartUs + written * 1_000_000L / RATE;
                        if (!progress.onProgress(pos)) return false;
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "audio decode failed, filling with silence: " + uri, e);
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
        // 모자란 만큼 무음으로 채운다(소리 없는 클립 포함).
        short[] silence = new short[2];
        while (written < targetFrames) {
            pushFrame(silence[0], silence[1]);
            written++;
        }
        return true;
    }

    /** 스트리밍 선형 보간 리샘플러(입력 → 48kHz). 48kHz면 그대로 통과. */
    private final class Resampler {
        private final double step;
        private double pos;
        private short carryL, carryR;
        private boolean hasCarry;

        Resampler(int inRate) {
            step = inRate / (double) RATE;
        }

        long process(short[] stereo, int frames, long written, long target) {
            if (step == 1.0) {
                for (int i = 0; i < frames && written < target; i++, written++) {
                    pushFrame(stereo[i * 2], stereo[i * 2 + 1]);
                }
                return written;
            }
            int offset = hasCarry ? 1 : 0;
            int m = frames + offset;
            while (pos + 1 < m && written < target) {
                int i = (int) pos;
                double frac = pos - i;
                short l0 = i == 0 && hasCarry ? carryL : stereo[(i - offset) * 2];
                short r0 = i == 0 && hasCarry ? carryR : stereo[(i - offset) * 2 + 1];
                short l1 = stereo[(i + 1 - offset) * 2];
                short r1 = stereo[(i + 1 - offset) * 2 + 1];
                pushFrame((short) (l0 + (l1 - l0) * frac), (short) (r0 + (r1 - r0) * frac));
                written++;
                pos += step;
            }
            if (frames > 0) {
                carryL = stereo[(frames - 1) * 2];
                carryR = stereo[(frames - 1) * 2 + 1];
                hasCarry = true;
                pos -= (m - 1);
            }
            return written;
        }
    }

    private void pushFrame(short l, short r) {
        chunk[chunkFrames * 2] = l;
        chunk[chunkFrames * 2 + 1] = r;
        chunkFrames++;
        if (chunkFrames == FRAMES_PER_CHUNK) flushChunk(false);
    }

    private void flushChunk(boolean endOfStream) {
        int idx;
        while ((idx = encoder.dequeueInputBuffer(10_000)) < 0) drain(false);
        ByteBuffer in = encoder.getInputBuffer(idx);
        in.clear();
        in.order(ByteOrder.nativeOrder()).asShortBuffer().put(chunk, 0, chunkFrames * 2);
        long ptsUs = framesQueued * 1_000_000L / RATE;
        encoder.queueInputBuffer(idx, 0, chunkFrames * 4, ptsUs,
                endOfStream ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
        framesQueued += chunkFrames;
        chunkFrames = 0;
        drain(false);
    }

    /** 남은 소리를 내보내고 인코더를 닫는다. */
    void finish() {
        flushChunk(true);
        drain(true);
        try {
            encoder.stop();
        } catch (RuntimeException ignored) {
        }
        encoder.release();
    }

    void cancel() {
        try {
            encoder.stop();
        } catch (RuntimeException ignored) {
        }
        encoder.release();
    }

    private void drain(boolean endOfStream) {
        int idle = 0;
        while (true) {
            int out = encoder.dequeueOutputBuffer(encInfo, endOfStream ? 10_000 : 0);
            if (out == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream || ++idle > 300) return;
            } else if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                outputFormat = encoder.getOutputFormat();
            } else if (out >= 0) {
                ByteBuffer buf = encoder.getOutputBuffer(out);
                boolean config = (encInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                if (buf != null && !config && encInfo.size > 0) {
                    ByteBuffer copy = ByteBuffer.allocateDirect(encInfo.size);
                    buf.position(encInfo.offset).limit(encInfo.offset + encInfo.size);
                    copy.put(buf).flip();
                    MediaCodec.BufferInfo ci = new MediaCodec.BufferInfo();
                    ci.set(0, encInfo.size, encInfo.presentationTimeUs, encInfo.flags);
                    samples.add(new Sample(copy, ci));
                }
                encoder.releaseOutputBuffer(out, false);
                if ((encInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
            }
        }
    }
}
