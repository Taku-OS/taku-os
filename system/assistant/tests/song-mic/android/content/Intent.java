package android.content;
public class Intent {
    private String action;
    public Intent(Context context, Class<?> type) {}
    public Intent setAction(String value) { action = value; return this; }
    public String getAction() { return action; }
}
