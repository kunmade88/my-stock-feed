package com.max.dualframe;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.opengl.EGLSurface;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;

/** H.264 Surface 입력 인코더 하나. GL 스레드에서만 다룬다. */
final class VideoEncoder {
    private static final String TAG = "VideoEncoder";
    private static final String MIME = MediaFormat.MIMETYPE_VIDEO_AVC;

    final int width;
    final int height;
    final float aspect;
    private final MediaCodec codec;
    private final Surface inputSurface;
    private final MuxerSink sink;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private int track = -1;
    private boolean released;

    /** GL 스레드가 만드는 이 인코더의 EGL 창 Surface. */
    EGLSurface eglSurface;

    VideoEncoder(int width, int height, float aspect, int bitRate, int frameRate, MuxerSink sink)
            throws IOException {
        this.width = width;
        this.height = height;
        this.aspect = aspect;
        this.sink = sink;
        MediaFormat format = MediaFormat.createVideoFormat(MIME, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        codec = MediaCodec.createEncoderByType(MIME);
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            inputSurface = codec.createInputSurface();
            codec.start();
        } catch (RuntimeException e) {
            codec.release();
            throw e;
        }
    }

    Surface getInputSurface() {
        return inputSurface;
    }

    /** 인코더 출력을 muxer로 넘긴다. endOfStream이면 EOS가 나올 때까지 기다린다. */
    void drain(boolean endOfStream) {
        if (released) return;
        if (endOfStream) {
            try {
                codec.signalEndOfInputStream();
            } catch (RuntimeException e) {
                Log.w(TAG, "signalEndOfInputStream failed", e);
                return;
            }
        }
        int idleLoops = 0;
        while (true) {
            int index = codec.dequeueOutputBuffer(info, endOfStream ? 10_000 : 0);
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream || ++idleLoops > 200) break; // 최대 약 2초 대기
            } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = sink.addTrack(codec.getOutputFormat());
            } else if (index >= 0) {
                ByteBuffer buf = codec.getOutputBuffer(index);
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    info.size = 0; // csd는 output format으로 이미 전달됨
                }
                if (buf != null && info.size > 0) {
                    sink.writeSample(track, buf, info);
                }
                codec.releaseOutputBuffer(index, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
        }
    }

    void release() {
        if (released) return;
        released = true;
        try {
            codec.stop();
        } catch (RuntimeException e) {
            Log.w(TAG, "codec stop failed", e);
        }
        codec.release();
        inputSurface.release();
        sink.finishTrack();
    }
}
