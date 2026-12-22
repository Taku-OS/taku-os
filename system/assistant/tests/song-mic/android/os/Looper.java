package android.os;
public class Looper {
    public static boolean main;
    public static Looper getMainLooper() { return new Looper(); }
    public boolean isCurrentThread() { return main; }
}
