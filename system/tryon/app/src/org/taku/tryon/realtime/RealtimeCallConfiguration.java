// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import org.taku.tryon.data.FalKeyStore;
import org.taku.tryon.data.ViduKeyStore;
import org.taku.tryon.data.XmaxKeyStore;

/** Device-local selection. A running preview owns its own immutable snapshot. */
public final class RealtimeCallConfiguration {
    public enum Provider { LUCY, XMAX, VIDU }
    public enum Source { TAKU, BYOK }
    public static final String GLOBAL = "global", CHINA = "china";
    private static final String PREFERENCES = "realtime-call-configuration";
    static final String COSPLAY_PREFERENCES = "cosplay-settings";
    public final Provider provider;
    public final String environment;
    public final Source source;

    public RealtimeCallConfiguration(Provider provider, String environment) {
        this(provider, environment, defaultSource(provider));
    }

    public RealtimeCallConfiguration(Provider provider, String environment, Source source) {
        if (provider == null || !(GLOBAL.equals(environment) || CHINA.equals(environment)) || source == null)
            throw new IllegalArgumentException("invalid_realtime_configuration");
        this.provider = provider;
        this.environment = environment;
        this.source = supportsTakuAccount(provider) ? source : Source.BYOK;
    }

    static boolean supportsTakuAccount(Provider provider) {
        return provider == Provider.XMAX || provider == Provider.LUCY;
    }

    public boolean supportsTakuAccount() {
        return supportsTakuAccount(provider);
    }

    private static Source defaultSource(Provider provider) {
        return supportsTakuAccount(provider) ? Source.TAKU : Source.BYOK;
    }

    static Source parseSource(String raw, Provider provider) {
        if (!supportsTakuAccount(provider)) return Source.BYOK;
        if ("BYOK".equalsIgnoreCase(raw)) return Source.BYOK;
        return Source.TAKU;
    }

    static RealtimeCallConfiguration fromStored(String provider, String environment, String source) {
        Provider selected;
        try { selected = Provider.valueOf(provider); }
        catch (RuntimeException invalid) { selected = Provider.XMAX; }
        return new RealtimeCallConfiguration(selected, CHINA.equals(environment) ? CHINA : GLOBAL,
                parseSource(source, selected));
    }

    static RealtimeCallConfiguration fromStored(String provider, String environment) {
        return fromStored(provider, environment, "TAKU");
    }

    /** Shopping defaults to XMax via Taku DevKit (with BYOK fallback when signed out). */
    public static RealtimeCallConfiguration loadShopping(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
        return fromStored(prefs.getString("shopping_provider", "XMAX"),
                prefs.getString("shopping_environment", GLOBAL),
                prefs.getString("shopping_source", "TAKU"));
    }

    /** Character swap defaults to XMax via Taku DevKit (with BYOK fallback when signed out). */
    public static RealtimeCallConfiguration loadCosplay(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(COSPLAY_PREFERENCES, Context.MODE_PRIVATE);
        String selected = prefs.getString("cosplay_provider", "XMAX");
        String fallback = loadShopping(context).environment;
        String region = prefs.getString("cosplay_environment", fallback);
        String storedSource = prefs.getString("cosplay_source", "TAKU");
        Provider provider = "VIDU".equals(selected) ? Provider.VIDU :
                "LUCY".equals(selected) ? Provider.LUCY : Provider.XMAX;
        return new RealtimeCallConfiguration(provider, CHINA.equals(region) ? CHINA : GLOBAL,
                parseSource(storedSource, provider));
    }

    public void saveShopping(Context context) throws IOException {
        if (!context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
                .putString("shopping_provider", provider.name())
                .putString("shopping_environment", environment)
                .putString("shopping_source", source.name()).commit())
            throw new IOException("Could not save the try-on model.");
    }

    public void saveCosplay(Context context) throws IOException {
        if (!context.getSharedPreferences(COSPLAY_PREFERENCES, Context.MODE_PRIVATE).edit()
                .putString("cosplay_provider", provider.name())
                .putString("cosplay_environment", environment)
                .putString("cosplay_source", source.name()).commit())
            throw new IOException("Could not save the character model.");
    }

    /** Meeting looks default to XMax via Taku DevKit (with BYOK fallback when signed out). */
    public static RealtimeCallConfiguration loadMeeting(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
        return fromStored(prefs.getString("meeting_provider", "XMAX"),
                prefs.getString("meeting_environment", GLOBAL),
                prefs.getString("meeting_source", "TAKU"));
    }

    public void saveMeeting(Context context) throws IOException {
        if (!context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
                .putString("meeting_provider", provider.name())
                .putString("meeting_environment", environment)
                .putString("meeting_source", source.name()).commit())
            throw new IOException("Could not save the call model.");
    }

    public String providerId() { return provider.name().toLowerCase(java.util.Locale.ROOT); }
    public String sourceId() { return source.name().toLowerCase(java.util.Locale.ROOT); }

    public String displayName() {
        return switch (provider) { case LUCY -> "Lucy"; case XMAX -> "XMax"; case VIDU -> "Vidu"; };
    }

    public String cosplayModelLabel() { return provider == Provider.LUCY ? "Lucy 2.6" : englishLabel(); }

    public boolean hasOwnKey(Context context) {
        return switch (provider) {
            case LUCY -> new FalKeyStore(context).hasKey();
            case XMAX -> new XmaxKeyStore(context).hasKey();
            case VIDU -> new ViduKeyStore(context).hasKey();
        };
    }

    /**
     * Resolves whether a run uses Taku DevKit or the user's own API key.
     * - Explicit BYOK or Vidu always uses BYOK (never charges Taku Credits).
     * - Signed-in Taku account with TAKU source always uses TAKU (never silently falls back to BYOK).
     * - Signed-out user with TAKU source who saved their own key automatically runs in BYOK mode.
     */
    public Source effectiveSource(Context context) {
        if (source == Source.BYOK) return Source.BYOK;
        return resolveEffectiveSource(supportsTakuAccount(), source,
                TryOnDevkitClient.signInStatus(context), hasOwnKey(context));
    }

    /**
     * Taku DevKit's xmax-realtime backend currently provisions Global XMax credentials only;
     * pin Taku-account XMax runs to Global so leftover BYOK China preferences never trigger 503.
     * Explicit BYOK (XMax / Vidu) retains full Global/China selection.
     */
    public String effectiveEnvironment(Source activeSource) {
        if (provider == Provider.XMAX && activeSource == Source.TAKU) return GLOBAL;
        return environment;
    }

    public String effectiveEnvironment(Context context) {
        return effectiveEnvironment(effectiveSource(context));
    }

    static Source resolveEffectiveSource(boolean supportsTaku, Source configured,
            Boolean takuSignedIn, boolean hasOwnKey) {
        if (!supportsTaku || configured == Source.BYOK) return Source.BYOK;
        if (!Boolean.FALSE.equals(takuSignedIn)) return Source.TAKU;
        return hasOwnKey ? Source.BYOK : Source.TAKU;
    }

    public boolean hasKey(Context context) {
        if (source == Source.BYOK) return hasOwnKey(context);
        Boolean signedIn = TryOnDevkitClient.signInStatus(context);
        boolean ownKey = hasOwnKey(context);
        Source active = resolveEffectiveSource(supportsTakuAccount(), source, signedIn, ownKey);
        return active == Source.TAKU ? Boolean.TRUE.equals(signedIn) : ownKey;
    }

    /** Generation uses the Lucy fal key. Matting has a separate credential. */
    boolean canPrepareReference(Context context, boolean matting) {
        if (effectiveSource(context) == Source.TAKU) return TryOnDevkitClient.isSignedIn(context);
        return (matting ? FalKeyStore.forMatting(context) : new FalKeyStore(context)).hasKey();
    }

    public String label() { return englishLabel(); }
    public String englishLabel() { return displayName() + (provider == Provider.LUCY ? "" : " · " + (CHINA.equals(environment) ? "China" : "Global")); }
    public String missingKeyMessage() { return missingShoppingKeyMessage(); }
    public String missingShoppingKeyMessage() {
        if (supportsTakuAccount() && source == Source.TAKU) {
            return "Sign in to your Taku account or save your " + (provider == Provider.LUCY ? "fal" : displayName())
                    + " key in Try-On settings, then confirm again.";
        }
        return "Save your " + (provider == Provider.LUCY ? "fal" : displayName()) + " key in Try-On settings, then confirm again.";
    }
}
