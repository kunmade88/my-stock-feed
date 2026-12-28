package com.max.dualframe;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * 타임라인 소리 = 클립 원본 소리(자른 구간) + 배경음악(반복, 페이드) + 효과음.
 * 48kHz 스테레오로 섞어 AAC로 인코딩하고, 결과를 메모리에 모아 둔다(영상과 함께 mp4에 쓴다).
 */
final class AudioMixer {
    interface Progress {
        /** 처리한 타임라인 위치(us). false면 중단. */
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

    private static final int RATE = PcmStream.RATE;
    private static final int BLOCK = 1024;
    private static final long BOUNDARY_FADE_US = 15_000;   // 클립 경계의 '틱' 소리 방지
    private static final long BGM_FADE_IN_US = 800_000;
    private static final long BGM_FADE_OUT_US = 2_500_000;

    final List<Sample> samples = new ArrayList<>();
    MediaFormat outputFormat;

    private final MediaCodec encoder;
    private final MediaCodec.BufferInfo encInfo = new MediaCodec.BufferInfo();
    private long framesQueued;

    AudioMixer() throws IOException {
        MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 2);
        f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        f.setInteger(MediaFormat.KEY_BIT_RATE, 192_000);
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, BLOCK * 4);
        encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        encoder.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        encoder.start();
    }

    /** 전체 타임라인을 섞어 인코딩한다. 중단되면 false. */
    boolean mix(Context context, Project p, Progress progress) {
        int n = p.clips.size();
        long[] clipStartFrames = new long[n + 1];
        for (int i = 0; i < n; i++) {
            clipStartFrames[i + 1] = clipStartFrames[i] + p.clips.get(i).durationUs() * RATE / 1_000_000L;
        }
        long totalFrames = clipStartFrames[n];
        long fadeFrames = BOUNDARY_FADE_US * RATE / 1_000_000L;

        PcmStream bgm = p.bgm != null && p.bgmVolume > 0
                ? new PcmStream(context, p.bgm, 0, -1, true) : null;
        List<Project.Sfx> sfxList = new ArrayList<>(p.sfx);
        sfxList.sort((a, b) -> Long.compare(a.atUs, b.atUs));
        List<PcmStream> activeSfx = new ArrayList<>();
        List<Float> activeGain = new ArrayList<>();
        int nextSfx = 0;

        int clipIndex = -1;
        PcmStream clipStream = null;
        float[] mixBuf = new float[BLOCK * 2];
        float[] clipBuf = new float[BLOCK * 2];
        short[] pcm = new short[BLOCK * 2];
        try {
            long frame = 0;
            while (frame < totalFrames) {
                int count = (int) Math.min(BLOCK, totalFrames - frame);
                java.util.Arrays.fill(mixBuf, 0, count * 2, 0f);

                // 1) 클립 원본 소리: 블록이 클립 경계를 넘을 수 있으므로 나눠서 채운다.
                int done = 0;
                while (done < count) {
                    long f = frame + done;
                    while (clipIndex + 1 < n && f >= clipStartFrames[clipIndex + 1]) {
                        clipIndex++;
                        if (clipStream != null) clipStream.release();
                        Project.Clip c = p.clips.get(clipIndex);
                        clipStream = c.type == Project.Clip.VIDEO && p.originalVolume > 0
                                ? new PcmStream(context, c.uri, c.trimStartUs, c.trimEndUs, false) : null;
                    }
                    long clipEnd = clipStartFrames[clipIndex + 1];
                    int part = (int) Math.min(count - done, clipEnd - f);
                    if (part <= 0) break;
                    if (clipStream != null) {
                        java.util.Arrays.fill(clipBuf, 0, part * 2, 0f);
                        clipStream.mixInto(clipBuf, part, p.originalVolume);
                        long cs = clipStartFrames[clipIndex];
                        for (int i = 0; i < part; i++) {
                            long into = f + i - cs, left = clipEnd - (f + i);
                            float g = 1f;
                            if (into < fadeFrames) g = into / (float) fadeFrames;
                            if (left < fadeFrames) g = Math.min(g, left / (float) fadeFrames);
                            mixBuf[(done + i) * 2] += clipBuf[i * 2] * g;
                            mixBuf[(done + i) * 2 + 1] += clipBuf[i * 2 + 1] * g;
                        }
                    }
                    done += part;
                }

                // 2) 배경음악: 처음 페이드 인, 마지막 페이드 아웃.
                if (bgm != null) {
                    java.util.Arrays.fill(clipBuf, 0, count * 2, 0f);
                    bgm.mixInto(clipBuf, count, p.bgmVolume);
                    long inF = BGM_FADE_IN_US * RATE / 1_000_000L;
                    long outF = BGM_FADE_OUT_US * RATE / 1_000_000L;
                    for (int i = 0; i < count; i++) {
                        long fr = frame + i;
                        float g = Math.min(1f, fr / (float) inF);
                        g = Math.min(g, (totalFrames - fr) / (float) outF);
                        mixBuf[i * 2] += clipBuf[i * 2] * g;
                        mixBuf[i * 2 + 1] += clipBuf[i * 2 + 1] * g;
                    }
                }

                // 3) 효과음: 이미 울리고 있는 것을 먼저 섞고, 이번 블록에서 시작하는 것을 켠다.
                for (int k = activeSfx.size() - 1; k >= 0; k--) {
                    PcmStream ps = activeSfx.get(k);
                    ps.mixInto(mixBuf, count, activeGain.get(k));
                    if (ps.isFinished()) {
                        activeSfx.remove(k);
                        activeGain.remove(k);
                    }
                }
                long blockEndUs = (frame + count) * 1_000_000L / RATE;
                while (nextSfx < sfxList.size() && sfxList.get(nextSfx).atUs < blockEndUs) {
                    Project.Sfx s = sfxList.get(nextSfx++);
                    PcmStream ps = new PcmStream(context, s.uri, 0, -1, false);
                    long startFrame = s.atUs * RATE / 1_000_000L;
                    int lead = (int) Math.max(0, Math.min(count, startFrame - frame));
                    float[] tmp = new float[(count - lead) * 2];
                    ps.mixInto(tmp, count - lead, s.volume);
                    for (int i = 0; i < tmp.length; i++) mixBuf[lead * 2 + i] += tmp[i];
                    if (!ps.isFinished()) {
                        activeSfx.add(ps);
                        activeGain.add(s.volume);
                    }
                }

                // 4) 클리핑 방지(부드러운 리미터) 후 인코딩.
                for (int i = 0; i < count * 2; i++) {
                    float v = mixBuf[i] / 32768f;
                    float a = Math.abs(v);
                    if (a > 0.85f) v = Math.signum(v) * (0.85f + 0.15f * (float) Math.tanh((a - 0.85f) / 0.15f));
                    pcm[i] = (short) Math.round(v * 32767f);
                }
                queue(pcm, count, false);
                frame += count;
                if (!progress.onProgress(frame * 1_000_000L / RATE)) return false;
            }
            queue(pcm, 0, true);
            drain(true);
            return true;
        } finally {
            if (clipStream != null) clipStream.release();
            if (bgm != null) bgm.release();
            for (PcmStream ps : activeSfx) ps.release();
        }
    }

    private void queue(short[] pcm, int frames, boolean endOfStream) {
        int idx;
        while ((idx = encoder.dequeueInputBuffer(10_000)) < 0) drain(false);
        ByteBuffer in = encoder.getInputBuffer(idx);
        in.clear();
        in.order(ByteOrder.nativeOrder()).asShortBuffer().put(pcm, 0, frames * 2);
        long ptsUs = framesQueued * 1_000_000L / RATE;
        encoder.queueInputBuffer(idx, 0, frames * 4, ptsUs, endOfStream ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
        framesQueued += frames;
        drain(false);
    }

    void release() {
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
