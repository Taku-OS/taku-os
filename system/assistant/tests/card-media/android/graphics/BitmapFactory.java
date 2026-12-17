package android.graphics;

public final class BitmapFactory {
    public static class Options {
        public int outWidth, outHeight;
        public boolean inJustDecodeBounds;
    }
    public static Bitmap decodeByteArray(byte[] bytes, int off, int count, Options... options) {
        throw new AssertionError("This path should use ImageDecoder");
    }
}
