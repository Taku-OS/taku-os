package android.graphics;

/** Host fake: a picture whose copy and encode the test can make fail. */
public final class Bitmap {
    public enum Config { ARGB_8888 }
    public enum CompressFormat { JPEG, PNG }
    public static boolean copyFails, compressFails;
    public static int recycled;
    final boolean mutable;
    final StringBuilder drawn = new StringBuilder();

    Bitmap(boolean mutable) { this.mutable = mutable; }
    public boolean isMutable() { return mutable; }
    public int getWidth() { return 100; }
    public int getHeight() { return 100; }
    public Bitmap copy(Config config, boolean isMutable) { return copyFails ? null : new Bitmap(isMutable); }
    public boolean compress(CompressFormat format, int quality, java.io.OutputStream out) {
        if (compressFails) return false;
        try { out.write(("masked " + format + drawn).getBytes()); } catch (java.io.IOException e) { return false; }
        return true;
    }
    public void recycle() { recycled++; }
}
