package android.webkit;
/** Only Android's MIME lookup boundary is replaced, after compiling against the SDK. */
public final class MimeTypeMap {
    public static MimeTypeMap getSingleton() { return new MimeTypeMap(); }
    public String getMimeTypeFromExtension(String extension) {
        return switch (extension) { case "txt" -> "text/plain"; case "csv" -> "text/csv"; case "pdf" -> "application/pdf"; default -> null; };
    }
}
