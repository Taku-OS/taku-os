package android.os;
public class Message { public Bundle data; public static Message obtain(Object handler, int what) { return new Message(); } public void setData(Bundle d) { data = d; } public Bundle getData() { return data; } }
