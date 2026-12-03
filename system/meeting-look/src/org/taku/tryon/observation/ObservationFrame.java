// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.observation;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/** An owned, bounded JPEG. Input bitmaps are borrowed and are never recycled here. */
public final class ObservationFrame implements AutoCloseable {
    public static final int MAX_EDGE = 1600;
    public static final int MAX_JPEG_BYTES = 512 * 1024;
    private static final long MAX_INPUT_PIXELS = 32_000_000L;
    private static final int[] QUALITIES = {86, 72, 58};

    public final int width, height;
    /** Monotonic capture time, using the observer's elapsed-realtime clock. */
    public final long capturedAtMs;
    private byte[] encoded;

    private ObservationFrame(int width, int height, long capturedAtMs, byte[] jpeg) {
        this.width = width;
        this.height = height;
        this.capturedAtMs = capturedAtMs;
        this.encoded = jpeg;
    }

    public static ObservationFrame fromBitmap(Bitmap input, long capturedAtMs) throws IOException {
        if (input == null || input.isRecycled() || capturedAtMs < 0)
            throw new IOException("观察画面已失效");
        int sourceWidth = input.getWidth(), sourceHeight = input.getHeight();
        if (sourceWidth < 1 || sourceHeight < 1
                || (long) sourceWidth * sourceHeight > MAX_INPUT_PIXELS)
            throw new IOException("观察画面尺寸无效");
        Bitmap software = null, working = null;
        try {
            checkInterrupted();
            Bitmap source = input;
            if (input.getConfig() == Bitmap.Config.HARDWARE) {
                software = input.copy(Bitmap.Config.ARGB_8888, false);
                if (software == null) throw new IOException("无法读取观察画面");
                source = software;
            }
            double scale = Math.min(1d, (double) MAX_EDGE / Math.max(sourceWidth, sourceHeight));
            int width = Math.max(1, (int) Math.round(sourceWidth * scale));
            int height = Math.max(1, (int) Math.round(sourceHeight * scale));
            working = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(working);
            canvas.drawColor(Color.WHITE);
            canvas.drawBitmap(source, null, new Rect(0, 0, width, height),
                    new Paint(Paint.FILTER_BITMAP_FLAG));
            if (software != null) { software.recycle(); software = null; }
            // Both dimensions and encoding attempts have hard bounds, including noisy captures.
            for (int size = 0; size < 4; size++) {
                for (int quality : QUALITIES) {
                    checkInterrupted();
                    byte[] jpeg = compress(working, quality, MAX_JPEG_BYTES);
                    if (jpeg != null)
                        return new ObservationFrame(working.getWidth(), working.getHeight(), capturedAtMs, jpeg);
                }
                if (size == 3) break;
                int smallerWidth = Math.max(1, working.getWidth() * 3 / 4);
                int smallerHeight = Math.max(1, working.getHeight() * 3 / 4);
                if (smallerWidth == working.getWidth() && smallerHeight == working.getHeight()) break;
                Bitmap smaller = Bitmap.createScaledBitmap(working, smallerWidth, smallerHeight, true);
                if (smaller != working) { working.recycle(); working = smaller; }
            }
            throw new IOException("观察画面压缩后仍然过大");
        } catch (RuntimeException | OutOfMemoryError failure) {
            throw new IOException("无法准备观察画面", failure);
        } finally {
            if (software != null) software.recycle();
            if (working != null) working.recycle();
        }
    }

    /** Borrowed read-only bytes; callers must not mutate or retain them beyond this frame's owner. */
    public synchronized byte[] jpeg() {
        if (encoded == null) throw new IllegalStateException("observation_frame_closed");
        return encoded;
    }

    /** The caller owns and must recycle the returned bitmap. */
    public Bitmap decode() throws IOException {
        byte[] bytes = jpeg();
        checkInterrupted();
        try {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
            if (decoded == null) throw new IOException("观察画面无法解码");
            if (decoded.getWidth() != width || decoded.getHeight() != height) {
                decoded.recycle();
                throw new IOException("观察画面尺寸不匹配");
            }
            return decoded;
        } catch (RuntimeException | OutOfMemoryError failure) {
            throw new IOException("观察画面无法解码", failure);
        }
    }

    @Override public synchronized void close() { encoded = null; }

    static void checkInterrupted() throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new IOException("观察画面准备已取消");
    }

    /** Null means the byte budget was exceeded, rather than an unbounded temporary encoding. */
    static byte[] compress(Bitmap bitmap, int quality, int maximum) throws IOException {
        JpegBuffer output = new JpegBuffer(maximum);
        try {
            boolean completed = bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output);
            if (output.overflow) return null;
            if (!completed || output.bytes.size() == 0) throw new IOException("观察画面编码失败");
            return output.bytes.toByteArray();
        } catch (RuntimeException failure) {
            if (output.overflow) return null;
            throw failure;
        } catch (IOException failure) {
            if (output.overflow) return null;
            throw failure;
        }
    }

    private static final class JpegBuffer extends OutputStream {
        final int maximum;
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream(16 * 1024);
        boolean overflow;
        JpegBuffer(int maximum) { this.maximum = maximum; }
        @Override public void write(int value) throws IOException {
            if (bytes.size() >= maximum) { overflow = true; throw new IOException("jpeg_budget"); }
            bytes.write(value);
        }
        @Override public void write(byte[] values, int offset, int count) throws IOException {
            if (count < 0 || count > maximum - bytes.size()) {
                overflow = true;
                throw new IOException("jpeg_budget");
            }
            bytes.write(values, offset, count);
        }
    }
}
