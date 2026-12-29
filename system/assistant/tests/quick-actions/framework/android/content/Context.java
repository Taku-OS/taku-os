package android.content;
public final class Context {
    public final java.util.Map<Class<?>,Object> services=new java.util.HashMap<>();
    public int clipboardPermission=0;
    private final ContentResolver resolver;
    public Context(ContentResolver resolver){this.resolver=resolver;}
    public <T>T getSystemService(Class<T> type){return type.cast(services.get(type));}
    public ContentResolver getContentResolver(){return resolver;}
    public int checkSelfPermission(String permission){return clipboardPermission;}
}
