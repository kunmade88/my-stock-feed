package com.max.dualframe;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.net.Uri;
import android.provider.MediaStore;
import android.util.Log;

import java.io.OutputStream;
import java.nio.ByteBuffer;

/** GL에서 읽은 RGBA 픽셀을 JPEG로 저장한다. 백그라운드 스레드에서 호출. */
final class PhotoSaver {
    private static final String TAG = "PhotoSaver";

    private PhotoSaver() {}

    static boolean save(ContentResolver resolver, String displayName, ByteBuffer pixels, int width, int height) {
        Bitmap raw = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        pixels.position(0);
        raw.copyPixelsFromBuffer(pixels);
        // glReadPixels는 아래 줄부터 읽으므로 위아래를 뒤집는다.
        Matrix flip = new Matrix();
        flip.preScale(1f, -1f);
        Bitmap bitmap = Bitmap.createBitmap(raw, 0, 0, width, height, flip, false);
        raw.recycle();

        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, displayName);
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        values.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/DualFrame");
        values.put(MediaStore.Images.Media.IS_PENDING, 1);
        Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) {
            bitmap.recycle();
            return false;
        }
        boolean ok = false;
        try (OutputStream out = resolver.openOutputStream(uri)) {
            ok = out != null && bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out);
        } catch (Exception e) {
            Log.e(TAG, "save failed", e);
        } finally {
            bitmap.recycle();
        }
        if (ok) {
            ContentValues done = new ContentValues();
            done.put(MediaStore.Images.Media.IS_PENDING, 0);
            resolver.update(uri, done, null, null);
        } else {
            resolver.delete(uri, null, null);
        }
        return ok;
    }
}
