// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.data;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import java.io.*;

/** Bounded, private staging shared by image preview and durable asset normalization. */
public final class BoundedImage implements AutoCloseable {
    private final File raw;
    public final Bitmap preview;
    public final String mimeType;
    private boolean closed;

    private BoundedImage(File raw, Bitmap preview, String mimeType) {
        this.raw = raw; this.preview = preview; this.mimeType = mimeType;
    }

    public static BoundedImage stage(Context context, Uri uri, String expectedMime) throws IOException {
        if (uri == null || !"content".equals(uri.getScheme())) throw new IOException("请选择已授权的图片");
        File directory = new File(context.getCacheDir(), "tryon-import");
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("无法准备本地图片");
        File raw = File.createTempFile("source-", ".tmp", directory);
        try {
            try (InputStream in = context.getContentResolver().openInputStream(uri); OutputStream out = new FileOutputStream(raw)) {
                if (in == null) throw new IOException("无法读取所选图片");
                HttpTransport.copyBounded(in, out, 20 * 1024 * 1024);
            }
            BitmapFactory.Options bounds = bounds(raw);
            if (expectedMime != null && !expectedMime.equals(bounds.outMimeType))
                throw new IOException("图片实际格式与分享类型不一致");
            return new BoundedImage(raw, decode(raw, bounds), bounds.outMimeType);
        } catch (IOException | RuntimeException | OutOfMemoryError e) { raw.delete(); throw e; }
    }

    public synchronized Bitmap decodeForImport(Context context) throws IOException {
        File directory = new File(context.getCacheDir(), "tryon-import");
        if (closed || !raw.isFile() || !raw.getCanonicalFile().getParentFile().equals(directory.getCanonicalFile()))
            throw new IOException("图片预览已失效，请重新分享");
        return decode(raw, bounds(raw));
    }

    static BitmapFactory.Options bounds(File file) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options(); options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), options);
        if (options.outWidth < 1 || options.outHeight < 1 || (long) options.outWidth * options.outHeight > 64000000L
                || !("image/jpeg".equals(options.outMimeType) || "image/png".equals(options.outMimeType) || "image/webp".equals(options.outMimeType)))
            throw new IOException("请选择有效的 JPG、PNG 或 WebP 图片（最大 20MB、6400 万像素）");
        return options;
    }

    private static Bitmap decode(File raw, BitmapFactory.Options bounds) throws IOException {
        int sample = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / sample > 2200) sample *= 2;
        BitmapFactory.Options options = new BitmapFactory.Options(); options.inSampleSize = sample;
        Bitmap decoded = BitmapFactory.decodeFile(raw.getAbsolutePath(), options);
        if (decoded == null) throw new IOException("无法解码图片");
        Matrix matrix = new Matrix();
        try {
            int orientation = new ExifInterface(raw.getAbsolutePath()).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            switch (orientation) {
                case 2: matrix.setScale(-1, 1); break;
                case 3: matrix.setRotate(180); break;
                case 4: matrix.setRotate(180); matrix.postScale(-1, 1); break;
                case 5: matrix.setRotate(90); matrix.postScale(-1, 1); break;
                case 6: matrix.setRotate(90); break;
                case 7: matrix.setRotate(-90); matrix.postScale(-1, 1); break;
                case 8: matrix.setRotate(-90); break;
                default: break;
            }
        } catch (IOException ignored) { /* Valid PNG/WebP inputs may have no EXIF. */ }
        if (matrix.isIdentity()) return decoded;
        Bitmap oriented = Bitmap.createBitmap(decoded, 0, 0, decoded.getWidth(), decoded.getHeight(), matrix, true);
        if (oriented != decoded) decoded.recycle();
        return oriented;
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true; raw.delete(); preview.recycle();
    }
}
