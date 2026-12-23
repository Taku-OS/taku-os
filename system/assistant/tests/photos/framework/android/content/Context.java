package android.content;
/** Host-only resolver adapter. */
public final class Context {
    private final ContentResolver resolver;
    public Context(ContentResolver resolver) { this.resolver = resolver; }
    public ContentResolver getContentResolver() { return resolver; }
}
