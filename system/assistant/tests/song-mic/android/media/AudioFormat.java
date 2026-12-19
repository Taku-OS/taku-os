package android.media;
public class AudioFormat {
    int rate;
    public static class Builder {
        private final AudioFormat format = new AudioFormat();
        public Builder setSampleRate(int rate) { format.rate = rate; return this; }
        public Builder setChannelMask(int mask) { return this; }
        public Builder setEncoding(int encoding) { return this; }
        public AudioFormat build() { return format; }
    }
}
