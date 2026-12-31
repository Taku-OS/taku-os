package android.media;
public final class AudioAttributes {
    public static final class Builder {
        public Builder setUsage(int usage) { if (usage != 1) throw new AssertionError("USAGE_MEDIA required"); return this; }
        public Builder setContentType(int type) { if (type != 1) throw new AssertionError("CONTENT_TYPE_SPEECH required"); return this; }
        public AudioAttributes build() { return new AudioAttributes(); }
    }
}
