package org.agentos.assistant;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.provider.Settings;
import android.speech.SpeechRecognizer;

/** Shared Android recognition selection for the composer and short voice commands. */
public final class SpeechRecognitionProvider {
    private static final ComponentName WHISPER = new ComponentName(
            "org.woheller69.whisper", "com.whispertflite.WhisperRecognitionService");
    private static final ComponentName STREAMING = new ComponentName(
            "org.agentos.audio.recognition",
            "org.agentos.audio.recognition.TakuStreamingRecognitionService");

    private SpeechRecognitionProvider() { }

    /** Provider presence only; language/model readiness and recognition may still fail. */
    public static boolean isAvailable(Context context) {
        return !"unavailable".equals(providerKind(context));
    }

    /** Fixed diagnostic identity, without reading or changing the system default. */
    public static String providerKind(Context context) {
        if (streamingSelected(context)) return serviceAvailable(context, STREAMING)
                ? "taku_streaming" : "unavailable";
        if (SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) return "on_device";
        if (whisperAvailable(context)) return "whisper_ime";
        return SpeechRecognizer.isRecognitionAvailable(context) ? "system_default" : "unavailable";
    }

    /** Must be called on the main thread, as required by Android SpeechRecognizer. */
    public static SpeechRecognizer create(Context context) {
        switch (providerKind(context)) {
            case "taku_streaming":
                return SpeechRecognizer.createSpeechRecognizer(context, STREAMING);
            case "on_device":
                return SpeechRecognizer.createOnDeviceSpeechRecognizer(context);
            case "whisper_ime":
                return SpeechRecognizer.createSpeechRecognizer(context, WHISPER);
            case "system_default":
                return SpeechRecognizer.createSpeechRecognizer(context);
            default:
                throw new UnsupportedOperationException("No Android speech recognition provider is available.");
        }
    }

    private static boolean whisperAvailable(Context context) {
        return serviceAvailable(context, WHISPER);
    }

    private static boolean streamingSelected(Context context) {
        try {
            String selected = Settings.Secure.getString(context.getContentResolver(),
                    "voice_recognition_service");
            return selected != null && STREAMING.equals(ComponentName.unflattenFromString(selected));
        } catch (SecurityException unavailable) {
            return false;
        }
    }

    private static boolean serviceAvailable(Context context, ComponentName component) {
        try {
            ServiceInfo service = context.getPackageManager().getServiceInfo(component, 0);
            return service.enabled && service.exported && service.applicationInfo != null
                    && service.applicationInfo.enabled;
        } catch (PackageManager.NameNotFoundException | SecurityException unavailable) {
            return false;
        }
    }
}
