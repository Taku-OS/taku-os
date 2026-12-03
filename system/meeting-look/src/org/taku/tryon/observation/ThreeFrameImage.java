// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.observation;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.Base64;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** A contact sheet, not a video input. All regions remain relative to the original frame. */
public final class ThreeFrameImage {
    public static final int MAX_DATA_URL_CHARS = 300_000;
    private static final String PREFIX = "data:image/jpeg;base64,";
    // Base64 is four characters per three bytes, including padding.
    private static final int MAX_JPEG_BYTES = (MAX_DATA_URL_CHARS - PREFIX.length()) / 4 * 3;
    private static final int PANEL_WIDTH = 420, PANEL_HEIGHT = 748, HEADER = 44, GAP = 8;
    private static final int[] QUALITIES = {82, 68, 54};

    private ThreeFrameImage() {}

    public static String dataUrl(List<ObservationFrame> frames) throws IOException {
        if (frames == null || frames.size() != 3) throw new IOException("观察需要恰好三帧画面");
        frames = new ArrayList<>(frames);
        validate(frames);
        Bitmap sheet = null;
        try {
            ObservationFrame.checkInterrupted();
            sheet = Bitmap.createBitmap(3 * PANEL_WIDTH + 4 * GAP, PANEL_HEIGHT + HEADER + 2 * GAP,
                    Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(sheet);
            canvas.drawColor(Color.rgb(22, 22, 22));
            Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
            text.setColor(Color.WHITE);
            text.setTextSize(24f);
            Paint image = new Paint(Paint.FILTER_BITMAP_FLAG);
            long first = frames.get(0).capturedAtMs;
            for (int index = 0; index < 3; index++) {
                ObservationFrame.checkInterrupted();
                ObservationFrame frame = frames.get(index);
                float left = GAP + index * (PANEL_WIDTH + GAP);
                canvas.drawText(index + "   t+" + (frame.capturedAtMs - first) + " ms", left + 8, GAP + 29, text);
                byte[] bytes = frame.jpeg();
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inPreferredConfig = Bitmap.Config.ARGB_8888;
                options.inSampleSize = 1;
                while (frame.width / options.inSampleSize > PANEL_WIDTH * 2
                        || frame.height / options.inSampleSize > PANEL_HEIGHT * 2)
                    options.inSampleSize *= 2;
                Bitmap decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
                if (decoded == null) throw new IOException("观察画面无法解码");
                try {
                    double scale = Math.min((double) PANEL_WIDTH / decoded.getWidth(),
                            (double) PANEL_HEIGHT / decoded.getHeight());
                    float width = (float) (decoded.getWidth() * scale);
                    float height = (float) (decoded.getHeight() * scale);
                    float x = left + (PANEL_WIDTH - width) / 2f;
                    float y = GAP + HEADER + (PANEL_HEIGHT - height) / 2f;
                    canvas.drawBitmap(decoded, null, new RectF(x, y, x + width, y + height), image);
                } finally { decoded.recycle(); }
            }
            for (int size = 0; size < 3; size++) {
                for (int quality : QUALITIES) {
                    ObservationFrame.checkInterrupted();
                    byte[] jpeg = ObservationFrame.compress(sheet, quality, MAX_JPEG_BYTES);
                    if (jpeg == null) continue;
                    String data = PREFIX + Base64.encodeToString(jpeg, Base64.NO_WRAP);
                    if (data.length() <= MAX_DATA_URL_CHARS) return data;
                }
                if (size == 2) break;
                Bitmap smaller = Bitmap.createScaledBitmap(sheet, sheet.getWidth() * 4 / 5,
                        sheet.getHeight() * 4 / 5, true);
                if (smaller != sheet) { sheet.recycle(); sheet = smaller; }
            }
            throw new IOException("三帧画面超过系统 AI 图片预算");
        } catch (IllegalStateException failure) {
            throw new IOException("观察帧已经关闭", failure);
        } catch (RuntimeException | OutOfMemoryError failure) {
            throw new IOException("无法准备三帧观察画面", failure);
        } finally { if (sheet != null) sheet.recycle(); }
    }

    private static void validate(List<ObservationFrame> frames) throws IOException {
        if (frames == null || frames.size() != 3) throw new IOException("观察需要恰好三帧画面");
        long previous = -1;
        int total = 0;
        for (ObservationFrame frame : frames) {
            if (frame == null || frame.width < 1 || frame.height < 1
                    || frame.width > ObservationFrame.MAX_EDGE || frame.height > ObservationFrame.MAX_EDGE
                    || frame.capturedAtMs <= previous)
                throw new IOException("观察帧时间或尺寸无效");
            byte[] jpeg;
            try { jpeg = frame.jpeg(); }
            catch (IllegalStateException closed) { throw new IOException("观察帧已经关闭", closed); }
            if (jpeg.length < 3 || jpeg.length > ObservationFrame.MAX_JPEG_BYTES)
                throw new IOException("观察帧超过图片预算");
            total += jpeg.length;
            previous = frame.capturedAtMs;
        }
        if (total > 3 * ObservationFrame.MAX_JPEG_BYTES)
            throw new IOException("三帧画面超过缓存预算");
        // Scheduling and freshness are owned by the observer; this only rejects a malformed batch.
        if (frames.get(2).capturedAtMs - frames.get(0).capturedAtMs > 15_000)
            throw new IOException("观察帧间隔过长");
    }
}
