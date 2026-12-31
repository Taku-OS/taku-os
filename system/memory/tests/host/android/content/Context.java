package android.content;

/** The strings and package name FeedCards reads; the SDK's Context only throws on the host. */
public class Context {
    public String getString(int id) { return "string " + id; }
    public String getString(int id, Object... args) { return "string " + id + " " + String.join(" ", java.util.Arrays.stream(args).map(String::valueOf).toList()); }
    public String getPackageName() { return "org.agentos.memory"; }
}
