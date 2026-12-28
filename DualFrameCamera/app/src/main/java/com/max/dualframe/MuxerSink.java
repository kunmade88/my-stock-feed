package com.max.dualframe;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;

/**
 * mp4 파일 하나. 여러 스레드(GL 스레드의 영상, 오디오 스레드의 소리)가 함께 쓰므로 synchronized.
 * 모든 트랙이 등록되기 전 도착한 샘플은 복사해 두었다가 muxer 시작 직후 기록한다.
 */
final class MuxerSink {
    interface Listener {
        void onFinished(MuxerSink sink, boolean saved);
    }

    private static final String TAG = "MuxerSink";

    final String label;
    private final ContentResolver resolver;
    private final Uri uri;
    private final java.io.File file;   // 미리보기: 갤러리가 아닌 앱 캐시 파일
    private final ParcelFileDescriptor pfd;
    private final MediaMuxer muxer;
    private final int expectedTracks;
    private final Listener listener;
    private final ArrayList<Pending> pending = new ArrayList<>();

    private int addedTracks;
    private int finishedTracks;
    private boolean started;
    private boolean released;
    private long samplesWritten;

    private static final class Pending {
        final int track;
        final ByteBuffer data;
        final MediaCodec.BufferInfo info;

        Pending(int track, ByteBuffer data, MediaCodec.BufferInfo info) {
            this.track = track;
            this.data = data;
            this.info = info;
        }
    }

    MuxerSink(ContentResolver resolver, String displayName, String label, int expectedTracks,
              Listener listener) throws IOException {
        this.resolver = resolver;
        this.label = label;
        this.expectedTracks = expectedTracks;
        this.listener = listener;
        this.file = null;

        ContentValues values = new ContentValues();
        values.put(MediaStore.Video.Media.DISPLAY_NAME, displayName);
        values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        values.put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/DualFrame");
        values.put(MediaStore.Video.Media.IS_PENDING, 1);
        uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("MediaStore insert failed");
        pfd = resolver.openFileDescriptor(uri, "rw");
        if (pfd == null) throw new IOException("openFileDescriptor failed");
        muxer = new MediaMuxer(pfd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
    }

    /** 앱 안 파일로 쓴다(미리보기용, 갤러리에 올리지 않음). */
    MuxerSink(java.io.File file, String label, int expectedTracks, Listener listener) throws IOException {
        this.resolver = null;
        this.uri = null;
        this.file = file;
        this.label = label;
        this.expectedTracks = expectedTracks;
        this.listener = listener;
        pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE
                | ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE);
        muxer = new MediaMuxer(pfd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
    }

    private void discard() {
        if (uri != null) resolver.delete(uri, null, null);
        //noinspection ResultOfMethodCallIgnored
        if (file != null) file.delete();
    }

    synchronized int addTrack(MediaFormat format) {
        if (released) return -1;
        int index = muxer.addTrack(format);
        addedTracks++;
        if (addedTracks == expectedTracks) {
            muxer.start();
            started = true;
            for (Pending p : pending) {
                muxer.writeSampleData(p.track, p.data, p.info);
                samplesWritten++;
            }
            pending.clear();
        }
        return index;
    }

    synchronized void writeSample(int track, ByteBuffer buffer, MediaCodec.BufferInfo info) {
        if (released || track < 0 || info.size <= 0) return;
        ByteBuffer src = buffer.duplicate();
        src.position(info.offset);
        src.limit(info.offset + info.size);
        if (!started) {
            ByteBuffer copy = ByteBuffer.allocateDirect(info.size);
            copy.put(src);
            copy.flip();
            MediaCodec.BufferInfo ci = new MediaCodec.BufferInfo();
            ci.set(0, info.size, info.presentationTimeUs, info.flags);
            pending.add(new Pending(track, copy, ci));
            return;
        }
        muxer.writeSampleData(track, src, info);
        samplesWritten++;
    }

    /** 녹화 시작에 실패했을 때 파일을 지운다. listener는 부르지 않는다. */
    synchronized void abort() {
        if (released) return;
        released = true;
        muxer.release();
        try {
            pfd.close();
        } catch (IOException ignored) {
        }
        discard();
    }

    /** 트랙 하나가 끝났음을 알린다. 모든 트랙이 끝나면 파일을 닫고 갤러리에 공개한다. */
    void finishTrack() {
        boolean saved;
        synchronized (this) {
            if (released) return;
            finishedTracks++;
            if (finishedTracks < expectedTracks) return;
            released = true;
            saved = started && samplesWritten > 0;
            try {
                if (started) muxer.stop();
            } catch (RuntimeException e) {
                Log.e(TAG, label + " muxer stop failed", e);
                saved = false;
            }
            muxer.release();
            try {
                pfd.close();
            } catch (IOException ignored) {
            }
            if (saved && uri != null) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Video.Media.IS_PENDING, 0);
                resolver.update(uri, values, null, null);
            } else if (!saved) {
                discard();
            }
        }
        listener.onFinished(this, saved);
    }
}
