// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.data;

import android.content.*;
import android.graphics.*;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.*;
import java.security.MessageDigest;
import java.util.UUID;
import org.taku.tryon.domain.Asset;
import org.taku.tryon.domain.AssetStore;

/** Imports selected content into durable, bounded private images. */
public final class AssetRepository {
    private final Context context;
    private final AssetStore store;
    private final File directory;
    public AssetRepository(Context context, AssetStore store) {
        this.context = context.getApplicationContext(); this.store = store;
        directory = new File(context.getFilesDir(), "images"); directory.mkdirs();
    }
    public File file(String id) throws IOException {
        Asset asset = store.get(id); if (asset == null) throw new IOException("找不到素材");
        File file = new File(asset.localPath);
        if (!file.getCanonicalFile().getParentFile().equals(directory.getCanonicalFile()) || !file.isFile()) throw new IOException("素材已不可用");
        return file;
    }
    public Asset importUri(Uri uri) throws IOException {
        try (BoundedImage image = BoundedImage.stage(context, uri, null)) {
            return importStaged(image, new double[]{0, 0, 1, 1});
        }
    }
    /** Imports only a validated private stage; public URI/API callers cannot supply file paths. */
    public Asset importStaged(BoundedImage image, double[] region) throws IOException {
        double[] box = org.taku.tryon.importing.ImportMetadata.validateRegion(region);
        Bitmap oriented = image.decodeForImport(context);
        Bitmap cropped = null, prepared = null;
        File target = new File(directory, UUID.randomUUID() + ".jpg");
        try {
            int left = Math.min(oriented.getWidth() - 1, (int) Math.floor(box[0] * oriented.getWidth()));
            int top = Math.min(oriented.getHeight() - 1, (int) Math.floor(box[1] * oriented.getHeight()));
            int right = Math.max(left + 1, Math.min(oriented.getWidth(), (int) Math.ceil(box[2] * oriented.getWidth())));
            int bottom = Math.max(top + 1, Math.min(oriented.getHeight(), (int) Math.ceil(box[3] * oriented.getHeight())));
            cropped = Bitmap.createBitmap(oriented, left, top, right - left, bottom - top);
            float scale = Math.min(1f, 1600f / Math.max(cropped.getWidth(), cropped.getHeight()));
            prepared = Bitmap.createBitmap(Math.max(1, Math.round(cropped.getWidth() * scale)), Math.max(1, Math.round(cropped.getHeight() * scale)), Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(prepared); canvas.drawColor(Color.WHITE);
            canvas.drawBitmap(cropped, null, new Rect(0, 0, prepared.getWidth(), prepared.getHeight()), new Paint(Paint.FILTER_BITMAP_FLAG));
            try (OutputStream out = new FileOutputStream(target)) {
                if (!prepared.compress(Bitmap.CompressFormat.JPEG, 86, out)) throw new IOException("压缩图片失败");
            }
            if (target.length() > 3 * 1024 * 1024) throw new IOException("处理后的图片仍然过大，请换一张较小的图片");
            return register(target, "image/jpeg");
        } catch (IOException | RuntimeException e) { target.delete(); throw e; }
        finally {
            if (prepared != null) prepared.recycle();
            if (cropped != null && cropped != oriented) cropped.recycle();
            oriented.recycle();
        }
    }
    private BitmapFactory.Options bounds(File file) throws IOException { return BoundedImage.bounds(file); }
    public Asset register(File file, String mime) throws IOException {
        BitmapFactory.Options options = bounds(file);
        Asset asset = new Asset(UUID.randomUUID().toString(), options.outMimeType, file.getAbsolutePath(), sha(file), file.length(), options.outWidth, options.outHeight, System.currentTimeMillis());
        store.put(asset); return asset;
    }
    public Asset download(String url, HttpTransport transport) throws IOException {
        File output = new File(directory, UUID.randomUUID() + ".image");
        try { transport.download(url, output); return register(output, "image/png"); }
        catch (IOException e) { output.delete(); throw e; }
    }
    public Asset mockResult(String sourceId) throws IOException {
        File output = new File(directory, UUID.randomUUID() + ".jpg");
        try (InputStream in = new FileInputStream(file(sourceId)); OutputStream out = new FileOutputStream(output)) { HttpTransport.copyBounded(in, out, 20 * 1024 * 1024); }
        return register(output, "image/jpeg");
    }
    public Asset sample(String role) throws IOException {
        Bitmap bitmap = Bitmap.createBitmap(500, 650, Bitmap.Config.ARGB_8888); Canvas c = new Canvas(bitmap);
        c.drawColor("person".equals(role) ? Color.rgb(237, 228, 216) : Color.rgb(223, 232, 225));
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG); p.setColor(Color.rgb(91, 109, 100));
        if ("person".equals(role)) { c.drawCircle(250, 165, 65, p); c.drawRoundRect(145, 245, 355, 590, 60, 60, p); }
        else { c.drawRect(160, 190, 340, 520, p); c.drawRect(85, 190, 160, 300, p); c.drawRect(340, 190, 415, 300, p); }
        File output = new File(directory, UUID.randomUUID() + ".jpg");
        try (OutputStream out = new FileOutputStream(output)) { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out); } finally { bitmap.recycle(); }
        return register(output, "image/jpeg");
    }
    public Uri export(String id) throws IOException {
        Asset asset = store.get(id); if (asset == null) throw new IOException("找不到结果");
        String extension = "image/png".equals(asset.mimeType) ? ".png" : "image/webp".equals(asset.mimeType) ? ".webp" : ".jpg";
        ContentValues values = new ContentValues(); values.put(MediaStore.Images.Media.DISPLAY_NAME, "Taku-TryOn-" + System.currentTimeMillis() + extension);
        values.put(MediaStore.Images.Media.MIME_TYPE, asset.mimeType); values.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Taku TryOn"); values.put(MediaStore.Images.Media.IS_PENDING, 1);
        ContentResolver resolver = context.getContentResolver(); Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("相册暂不可用");
        try {
            try (InputStream in = new FileInputStream(file(id)); OutputStream out = resolver.openOutputStream(uri)) { if (out == null) throw new IOException("无法写入相册"); HttpTransport.copyBounded(in, out, 20 * 1024 * 1024); }
            ContentValues ready = new ContentValues(); ready.put(MediaStore.Images.Media.IS_PENDING, 0);
            if (resolver.update(uri, ready, null, null) != 1) throw new IOException("无法完成相册保存"); return uri;
        } catch (Exception e) {
            try { resolver.delete(uri, null, null); } catch (Exception ignored) {}
            throw new IOException("保存到相册失败，请重试");
        }
    }
    private String sha(File file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256"); byte[] buffer = new byte[8192]; int read;
            try (InputStream in = new FileInputStream(file)) { while ((read = in.read(buffer)) != -1) digest.update(buffer, 0, read); }
            StringBuilder value = new StringBuilder(); for (byte b : digest.digest()) value.append(String.format("%02x", b & 255)); return value.toString();
        } catch (java.security.NoSuchAlgorithmException e) { throw new IOException("摘要不可用"); }
    }
}
