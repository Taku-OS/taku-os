package org.agentos.lab;

import android.provider.Settings;
import java.io.File;
import java.nio.file.Files;
import java.util.Map;
import org.json.JSONObject;

/** The broker's actual key import and onboarding's key, on the settings table the app uses and files of its own. */
public final class HostMagpie {
    public interface Hook { void run() throws Exception; }

    private final File directory;
    public HostMagpie() throws Exception {
        directory = Files.createTempDirectory("jev-settings-magpie").toFile();
        directory.deleteOnExit();
    }

    private interface Change<T> { T on(SystemAiSettings.Store store, File source, File secrets) throws Exception; }

    /** [beforeWrite] runs when the import has read the configuration and is about to write it, if it ever does. */
    public JSONObject importLegacy(String key, Hook beforeWrite) throws Exception {
        return change(beforeWrite, (store, source, secrets) -> MagpieSettings.importLegacy(store, source, secrets, key));
    }
    /** The provider that holds onboarding's OpenRouter [key]. */
    public String connect(String key) throws Exception {
        return change(() -> {}, (store, source, secrets) -> MagpieSettings.addDecisionProvider(store, source, secrets, "openrouter", key));
    }
    /** The ids of the stored credentials. */
    public java.util.Set<String> credentials() throws Exception {
        return MagpieSettings.file(new File(directory, "credentials.json")).keySet();
    }

    private <T> T change(Hook beforeWrite, Change<T> change) throws Exception {
        SystemAiSettings.Store table = new SystemAiSettings.Store() {
            public String get(String name) { return Settings.Global.values.get(name); }
            public void put(String name, String value) throws Exception { beforeWrite.run(); Settings.Global.values.put(name, value); }
            public void delete(String name) { Settings.Global.values.remove(name); }
            public Map<String, String> list() { return Settings.Global.values; }
        };
        try {
            return change.on(SystemAiSettings.unified(table), new File(directory, "providers.json"), new File(directory, "credentials.json"));
        } finally {
            for (File file : directory.listFiles()) file.deleteOnExit();
        }
    }
}
