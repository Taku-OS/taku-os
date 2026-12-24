package android.content;
public class Intent {
    public static final int FLAG_ACTIVITY_NEW_TASK = 1, FLAG_ACTIVITY_CLEAR_TASK = 2;
    String request;
    public Intent(Context context, Class<?> target) {}
    public Intent addFlags(int flags) { return this; }
    public Intent putExtra(String key, String value) { if ("requestId".equals(key)) request = value; return this; }
}
