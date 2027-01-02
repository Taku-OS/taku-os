package android.media;
public final class MediaFormat {
    private final String mime;
    MediaFormat(String mime){this.mime=mime;}
    public String getString(String key){return mime;}
}
