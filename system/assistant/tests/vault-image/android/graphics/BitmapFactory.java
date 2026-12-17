package android.graphics;

/** Host fake: decoding throws, returns null, or yields a mutable or read-only picture. */
public final class BitmapFactory {
    public enum Decode { THROWS, NULL, READ_ONLY, MUTABLE }
    public static Decode mode = Decode.MUTABLE;
    public static int calls;

    public static final class Options { public boolean inMutable; }

    public static Bitmap decodeByteArray(byte[] data, int offset, int length, Options options) {
        calls++;
        switch (mode) {
            case THROWS: throw new IllegalArgumentException("bad image");
            case NULL: return null;
            case READ_ONLY: return new Bitmap(false);
            default: return new Bitmap(true);
        }
    }
}
