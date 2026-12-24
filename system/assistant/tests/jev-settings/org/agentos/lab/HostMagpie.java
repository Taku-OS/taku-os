package org.agentos.lab;

import android.provider.Settings;
import java.io.File;
import java.nio.file.Files;
import java.util.Map;
import org.json.JSONObject;

/** The broker's actual key import, on the settings table the app uses and files of its own. */
public final class HostMagpie {
    public interface Hook { void run() throws Exception; }

    private final File directory;
    public HostMagpie() throws Exception {
        directory = Files.createTempDirectory("jev-settings-magpie").toFile();
        directory.deleteOnExit();
    }

    /** [beforeWrite] runs when the import has read the configuration and is about to write it, if it ever does. */
    public JSONObject importLegacy(String key, Hook beforeWrite) throws Exception {
        SystemAiSettings.Store table = new SystemAiSettings.Store() {
            public String get(String name) { return Settings.Global.values.get(name); }
            public void put(String name, String value) throws Exception { beforeWrite.run(); Settings.Global.values.put(name, value); }
            public void delete(String name) { Settings.Global.values.remove(name); }
            public Map<String, String> list() { return Settings.Global.values; }
        };
        try {
            return MagpieSettings.importLegacy(SystemAiSettings.unified(table), new File(directory, "providers.json"), new File(directory, "credentials.json"), key);
        } finally {
            for (File file : directory.listFiles()) file.deleteOnExit();
        }
    }
}
