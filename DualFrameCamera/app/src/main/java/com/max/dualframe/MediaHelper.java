package com.max.dualframe;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 갤러리 선택, 파일 정보, 썸네일, 스티커 저장. */
final class MediaHelper {
    private static final String TAG = "MediaHelper";
    private static final String ACTION_PICK_IMAGES = "android.provider.action.PICK_IMAGES";
    private static final String EXTRA_PICK_IMAGES_MAX = "android.provider.extra.PICK_IMAGES_MAX";

    private MediaHelper() {}

    /**
     * 사진·영상 고르기. Android 13+는 체크해서 여러 개 고르는 갤러리형 선택기, 그 아래는 문서 선택기.
     * @param type "video/*,image/*"처럼 고를 종류, max 1이면 한 개
     */
    static Intent pickIntent(Context c, boolean images, boolean videos, int max) {
        if (Build.VERSION.SDK_INT >= 33) {
            Intent i = new Intent(ACTION_PICK_IMAGES);
            if (images && !videos) i.setType("image/*");
            else if (videos && !images) i.setType("video/*");
            if (max > 1) i.putExtra(EXTRA_PICK_IMAGES_MAX, Math.min(max, MediaStore.getPickImagesMaxLimit()));
            if (i.resolveActivity(c.getPackageManager()) != null) return i;
        }
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        List<String> types = new ArrayList<>();
        if (videos) types.add("video/*");
        if (images) types.add("image/*");
        i.setType(types.size() == 1 ? types.get(0) : "*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, types.toArray(new String[0]));
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, max > 1);
        return i;
    }

    static Intent pickAudioIntent() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("audio/*");
        return i;
    }

    static List<Uri> resultUris(Intent data) {
        List<Uri> uris = new ArrayList<>();
        if (data == null) return uris;
        ClipData cd = data.getClipData();
        if (cd != null) {
            for (int i = 0; i < cd.getItemCount(); i++) {
                Uri u = cd.getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        return uris;
    }

    /** 앱을 다시 켜도 파일을 읽을 수 있게 권한을 유지한다(가능한 경우). */
    static void persist(Context c, Uri uri) {
        try {
            c.getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {
        }
    }

    static boolean isImage(Context c, Uri uri) {
        String type = c.getContentResolver().getType(uri);
        return type != null && type.startsWith("image/");
    }

    /** 고른 파일 → 타임라인 클립(영상 길이·촬영 시각). 읽을 수 없으면 null. */
    static Project.Clip loadClip(Context c, Uri uri) {
        Project.Clip clip = new Project.Clip();
        clip.uri = uri;
        clip.modified = takenTime(c, uri);
        if (isImage(c, uri)) {
            clip.type = Project.Clip.PHOTO;
            return clip;
        }
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(c, uri);
            String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            String hasVideo = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO);
            if (d == null || !"yes".equals(hasVideo)) return null;
            clip.type = Project.Clip.VIDEO;
            clip.sourceUs = Long.parseLong(d) * 1000L;
            if (clip.sourceUs <= 0) return null;
            clip.trimStartUs = 0;
            clip.trimEndUs = clip.sourceUs;
            return clip;
        } catch (Exception e) {
            Log.w(TAG, "cannot read " + uri, e);
            return null;
        } finally {
            try {
                r.release();
            } catch (Exception ignored) {
            }
        }
    }

    private static long takenTime(Context c, Uri uri) {
        ContentResolver cr = c.getContentResolver();
        for (String col : new String[]{MediaStore.MediaColumns.DATE_TAKEN, DocumentsContract.Document.COLUMN_LAST_MODIFIED}) {
            try (Cursor cur = cr.query(uri, new String[]{col}, null, null, null)) {
                if (cur != null && cur.moveToFirst() && !cur.isNull(0)) {
                    long v = cur.getLong(0);
                    if (v > 0) return v;
                }
            } catch (Exception ignored) {
            }
        }
        return 0;
    }

    static String displayName(Context c, Uri uri) {
        if ("asset".equals(uri.getScheme())) return uri.getLastPathSegment();
        try (Cursor cur = c.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cur != null && cur.moveToFirst() && !cur.isNull(0)) return cur.getString(0);
        } catch (Exception ignored) {
        }
        return uri.getLastPathSegment();
    }

    /** 클립의 at 시각(원본 기준) 장면. 사진이면 사진 자체. */
    static Bitmap frame(Context c, Project.Clip clip, long atUs, int maxSide, boolean exact) {
        if (clip.type == Project.Clip.PHOTO) return decode(c, clip.uri, maxSide);
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(c, clip.uri);
            return r.getScaledFrameAtTime(Math.max(0, atUs),
                    exact ? MediaMetadataRetriever.OPTION_CLOSEST : MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    maxSide, maxSide);
        } catch (Exception e) {
            Log.w(TAG, "frame failed", e);
            return null;
        } finally {
            try {
                r.release();
            } catch (Exception ignored) {
            }
        }
    }

    static Bitmap decode(Context c, Uri uri, int maxSide) {
        if (BuiltinStickers.is(uri)) return BuiltinStickers.render(uri, maxSide);
        try {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.getContentResolver(), uri),
                    (decoder, info, source) -> {
                        decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                        int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                        float s = maxSide / (float) Math.max(w, h);
                        if (s < 1f) decoder.setTargetSize(Math.max(1, Math.round(w * s)), Math.max(1, Math.round(h * s)));
                    });
        } catch (Exception e) {
            Log.w(TAG, "decode failed: " + uri, e);
            return null;
        }
    }

    /**
     * 스티커 이미지를 앱 저장소에 PNG로 복사한다(투명 배경 유지). 갤러리 권한이 끊겨도 계속 쓸 수 있다.
     */
    static Uri saveSticker(Context c, Uri src) {
        Bitmap b = decode(c, src, 1024);
        if (b == null) return null;
        try {
            File dir = new File(c.getFilesDir(), "stickers");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File f = new File(dir, UUID.randomUUID() + ".png");
            try (FileOutputStream out = new FileOutputStream(f)) {
                b.compress(Bitmap.CompressFormat.PNG, 100, out);
            }
            return Uri.fromFile(f);
        } catch (Exception e) {
            Log.w(TAG, "save sticker failed", e);
            return null;
        } finally {
            b.recycle();
        }
    }

    /**
     * 클립보드의 이미지(갤럭시 갤러리에서 '대상 복사'한 누끼 등)를 스티커로 저장한다. 없으면 null.
     */
    static Uri stickerFromClipboard(Context c) {
        ClipboardManager cm = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip()) return null;
        ClipData clip = cm.getPrimaryClip();
        if (clip == null) return null;
        for (int i = 0; i < clip.getItemCount(); i++) {
            Uri u = clip.getItemAt(i).getUri();
            if (u == null) continue;
            String type = c.getContentResolver().getType(u);
            if (type == null || type.startsWith("image/")) {
                Uri saved = saveSticker(c, u);
                if (saved != null) return saved;
            }
        }
        return null;
    }
}
