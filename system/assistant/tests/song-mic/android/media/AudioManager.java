package android.media;
import java.util.List;
public class AudioManager {
    public static int mode;
    public static List<AudioRecordingConfiguration> active = List.of();
    public int getMode() { return mode; }
    public List<AudioRecordingConfiguration> getActiveRecordingConfigurations() { return active; }
    public static class AudioRecordingCallback {
        public void onRecordingConfigChanged(List<AudioRecordingConfiguration> configs) {}
    }
}
