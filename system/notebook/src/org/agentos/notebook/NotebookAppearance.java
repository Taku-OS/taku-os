package org.agentos.notebook;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.drawable.ColorDrawable;
import android.view.ContextThemeWrapper;
import android.view.WindowInsetsController;
import java.io.IOException;
import java.util.List;
import org.agentos.design.TakuTheme;
import org.json.JSONException;
import org.json.JSONObject;

final class NotebookAppearance {
    private static final String THEME = "theme";

    private NotebookAppearance() {}

    static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("notebook-appearance", Context.MODE_PRIVATE);
    }

    static String effectiveTheme(Context context) {
        return effectiveTheme(context, preferences(context).getString(THEME, "system"));
    }

    private static String effectiveTheme(Context context, String theme) {
        if (!"system".equals(theme)) return theme;
        int mode = context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return mode == Configuration.UI_MODE_NIGHT_YES ? "dark" : "light";
    }

    /**
     * The activity with Notebook's own appearance, which may differ from Android's: resources, shared
     * components and the windows of dialogs built with it all resolve to it.
     */
    static Context themed(Activity activity) {
        return themed(activity, "dark".equals(effectiveTheme(activity)));
    }

    /** A wrapper, not createConfigurationContext, so dialogs and overlays keep the base's window token. */
    static Context themed(Context base, boolean dark) {
        var appearance = new Configuration();
        appearance.uiMode = dark ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO;
        var themed = new ContextThemeWrapper(base, R.style.NotebookTheme);
        themed.applyOverrideConfiguration(appearance);
        return themed;
    }

    /** Gives the activity's window, system bars and next launch screen Notebook's appearance. */
    static void applyToWindow(Activity activity) {
        Context themed = themed(activity);
        var window = activity.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(TakuTheme.colors(themed).backgroundsCanvas));
        window.setNavigationBarContrastEnforced(false);
        int lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        // Through the decor view, which this creates: Window.getInsetsController() fails before setContentView.
        window.getDecorView().getWindowInsetsController()
                .setSystemBarsAppearance(TakuTheme.isDark(themed) ? 0 : lightBars, lightBars);
        activity.getSplashScreen().setSplashScreenTheme(switch (preferences(activity).getString(THEME, "system")) {
            case "light" -> R.style.NotebookLaunchLight;
            case "dark" -> R.style.NotebookLaunchDark;
            default -> Resources.ID_NULL;
        });
    }

    static JSONObject read(Context context) throws JSONException {
        String theme = preferences(context).getString(THEME, "system");
        return new JSONObject().put(THEME, theme).put("effectiveTheme", effectiveTheme(context, theme));
    }

    static void set(Context context, String theme) throws IOException {
        if (!List.of("light", "dark", "system").contains(theme)) {
            throw new IOException("INVALID_ARGUMENT");
        }
        if (!preferences(context).edit().putString(THEME, theme).commit()) {
            throw new IOException("NOTEBOOK_APPEARANCE_UNAVAILABLE");
        }
    }
}
