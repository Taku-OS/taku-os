package org.taku.tryon.realtime;

import android.content.Context;
import android.content.SharedPreferences;
import org.taku.tryon.BuildConfig;

/** One authoritative settings path for the visible controls and the local Agent API. */
final class CosplaySettings {
    private CosplaySettings() { }
    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(MeetingLegacyRealtimeCallConfiguration.COSPLAY_PREFERENCES, Context.MODE_PRIVATE);
    }
    static boolean enabled(Context context) { return preferences(context).getBoolean("enabled", false); }
    static boolean voiceOnly(Context context) { return preferences(context).getBoolean("voiceOnly", true); }
    static String speechLanguage(Context context) {
        String selected = preferences(context).getString("speechLanguage", "zh-CN");
        return "en-US".equals(selected) ? "en-US" : "zh-CN";
    }

    /** Returns a fixed explanation on failure; saving never records, captures or starts a model. */
    static synchronized String configure(Context context, Boolean enabled, Boolean voiceOnly) {
        return configure(context, enabled, voiceOnly, null, null);
    }
    static synchronized String configure(Context context, Boolean enabled, Boolean voiceOnly,
                                         String provider, String environment) {
        return configure(context, enabled, voiceOnly, provider, environment, null);
    }
    static synchronized String configure(Context context, Boolean enabled, Boolean voiceOnly,
                                         String provider, String environment, String speechLanguage) {
        boolean modelChange = provider != null || environment != null;
        if (enabled == null && voiceOnly == null && !modelChange && speechLanguage == null)
            return "Choose a voice character setting to change.";
        if (speechLanguage != null && !"zh-CN".equals(speechLanguage) && !"en-US".equals(speechLanguage))
            return "Choose en-US for English or zh-CN for Mandarin.";
        if (provider != null && !"lucy".equals(provider) && !"xmax".equals(provider))
            return "Choose lucy or xmax as the character provider.";
        if (environment != null && !MeetingLegacyRealtimeCallConfiguration.GLOBAL.equals(environment)
                && !MeetingLegacyRealtimeCallConfiguration.CHINA.equals(environment))
            return "Choose global or china as the XMax account region.";
        if (modelChange && MeetingLegacyCallTryOnService.observationBlocked())
            return "Stop live effects and close the camera before changing the character model.";
        MeetingLegacyRealtimeCallConfiguration current = MeetingLegacyRealtimeCallConfiguration.loadCosplay(context);
        MeetingLegacyRealtimeCallConfiguration selected = new MeetingLegacyRealtimeCallConfiguration(provider == null ? current.provider
                : "lucy".equals(provider) ? MeetingLegacyRealtimeCallConfiguration.Provider.LUCY : MeetingLegacyRealtimeCallConfiguration.Provider.XMAX,
                environment == null ? current.environment : environment);
        SharedPreferences settings = preferences(context);
        boolean nextEnabled = enabled == null ? settings.getBoolean("enabled", false) : enabled;
        boolean nextVoiceOnly = voiceOnly == null ? settings.getBoolean("voiceOnly", true) : voiceOnly;
        if (nextEnabled && !nextVoiceOnly && (enabled != null || voiceOnly != null)) {
            if (!ShoppingSetupActivity.previewPermissionsReady(context))
                return "Allow camera access, notifications, and display over other apps before enabling live preview.";
            if (!BuildConfig.MOCK && !selected.hasKey(context))
                return "Save your " + (selected.provider == MeetingLegacyRealtimeCallConfiguration.Provider.LUCY ? "Lucy (fal) key" : "XMax key and account region")
                        + " before enabling live preview.";
        }
        // Model, language and route modes share one editor so a failed commit cannot
        // expose a partially applied batch to the GUI, Agent, or next session.
        SharedPreferences.Editor edit = settings.edit();
        if (modelChange) edit.putString("cosplay_provider", selected.provider.name())
                .putString("cosplay_environment", selected.environment);
        if (enabled != null || voiceOnly != null)
            edit.putBoolean("enabled", nextEnabled).putBoolean("voiceOnly", nextVoiceOnly);
        if (speechLanguage != null) edit.putString("speechLanguage", speechLanguage);
        if (!edit.commit())
            return "Could not save this change. Please try again.";
        if ((enabled != null || voiceOnly != null) && (!nextEnabled || nextVoiceOnly)) MeetingLegacyCallTryOnService.stopCosplay();
        return null;
    }
}
