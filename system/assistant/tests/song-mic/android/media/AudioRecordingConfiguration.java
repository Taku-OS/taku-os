package android.media;
public record AudioRecordingConfiguration(int source, boolean silenced) {
    public boolean isClientSilenced() { return silenced; }
    public int getClientAudioSource() { return source; }
}
