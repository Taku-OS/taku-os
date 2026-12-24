package org.agentos.assistant;
import android.content.Context;
import android.media.AudioRecordingConfiguration;
public final class AudioSessionBridge {
    static boolean busy, wake;
    public static AudioSessionBridge get(Context context) { return new AudioSessionBridge(); }
    public boolean microphoneBusy() { return busy; }
    public static boolean isWakeListener(Context context, AudioRecordingConfiguration config) { return wake; }
}
