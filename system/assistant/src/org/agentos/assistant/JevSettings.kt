package org.agentos.assistant

import android.content.Context
import android.util.Log
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Jev's switch, decision-model binding (`jev` scene route) and connection test, for the settings page,
 * onboarding and Agents. Every failure is an error code, because the gateway replaces any other text
 * with `RUNTIME_UNAVAILABLE`. Call off the main thread.
 */
internal object JevSettings {
    private const val TAG = "TakuJevSettings"

    /** Covers one failed projection, which the broker repeats after 5 s. */
    private const val GROUP_SYNC_MS = 10_000L
    private const val GROUP_POLL_MS = 250L

    /** `{models,selected,enabled}` after moving any pre-Magpie key and model choice over. */
    @JvmStatic
    fun read(context: Context): JSONObject {
        migrateLegacyKey(context)
        val models = models()
        migrateLegacyModel(context)
        return JSONObject().put("models", models)
            .put("selected", SceneRoutes.get(context, "jev"))
            .put("enabled", enabled(context))
    }

    /**
     * Switches Jev on or off. Switching on without a chosen model takes [preferredModel]; a chosen model
     * that Magpie no longer lists is reported, never replaced.
     */
    @JvmStatic
    fun setEnabled(context: Context, enabled: Boolean): JSONObject {
        if (enabled) {
            val config = read(context)
            if (config.getString("selected").isEmpty())
                SceneRoutes.bind(context, "jev", preferredModel(config.getJSONArray("models")) ?: throw IOException("JEV_MODEL_REQUIRED"), true)
            else selectedModel(context, config)
        }
        saveEnabled(context, enabled)
        return JSONObject().put("enabled", enabled)
    }

    /** Sends a synthetic text decision through the chosen model. */
    @JvmStatic
    fun testConnection(context: Context): JSONObject {
        val model = selectedModel(context).getString("id")
        try {
            JevApiClient().testConnection(model)
        } catch (e: Exception) {
            throw IOException("JEV_TEST_FAILED", e)
        }
        return JSONObject().put("connected", true)
    }

    /**
     * The chosen model's catalog entry, starting from [config], a [read] result. Settings holds a new group
     * before Magpie does, so a group that only waits for that ([awaitsSync]) is looked up again for [syncMs].
     */
    @JvmStatic
    fun selectedModel(context: Context, config: JSONObject = read(context), syncMs: Long = GROUP_SYNC_MS): JSONObject {
        val selected = config.getString("selected")
        if (selected.isEmpty()) throw IOException("JEV_MODEL_REQUIRED")
        val deadline = System.nanoTime() + syncMs * 1_000_000
        var models = config.getJSONArray("models")
        var unreachable: IOException? = null
        while (true) {
            entries(models).firstOrNull { it.getString("id") == selected }?.let { return it }
            if (!awaitsSync(context, selected, models)) throw IOException("JEV_MODEL_UNAVAILABLE")
            if (System.nanoTime() >= deadline) throw unreachable ?: IOException("JEV_MODEL_UNAVAILABLE")
            Thread.sleep(GROUP_POLL_MS)
            try {
                models = models()
                unreachable = null
            } catch (e: IOException) {
                unreachable = e
            }
        }
    }

    /** Whether Settings has the group [binding] names and [models] lists all its members, so Magpie will list it too. */
    private fun awaitsSync(context: Context, binding: String, models: JSONArray): Boolean {
        val group = entries(SceneRoutes.groups(context)).firstOrNull { "group/" + it.optString("id") == binding }
        val members = group?.optJSONArray("members") ?: return false
        val listed = entries(models).map { it.getString("id") }
        return members.length() > 0 && (0 until members.length()).all { members.getString(it) in listed }
    }

    /** The decision models Magpie serves. */
    fun models(): JSONArray = try {
        JevApiClient().models().getJSONArray("models")
    } catch (e: Exception) {
        Log.w(TAG, "decision catalog unavailable: ${e.message}")
        throw IOException("MAGPIE_UNAVAILABLE", e)
    }

    /** The model Jev uses when none was chosen: jev-latest, else any Jev, among those that take text as a chosen one must. */
    fun preferredModel(models: JSONArray): String? {
        val listed = entries(models).filter { it.optBoolean("textInput") }.map { it.getString("id") }
        return listed.firstOrNull { it.lowercase().endsWith("jev-latest") }
            ?: listed.firstOrNull { it.contains("jev", ignoreCase = true) }
    }

    @JvmStatic
    fun enabled(context: Context): Boolean = preferences(context).getBoolean("jevEnabled", false)

    fun saveEnabled(context: Context, enabled: Boolean) {
        if (!preferences(context).edit().putBoolean("jevEnabled", enabled).commit()) throw IOException("SETTINGS_WRITE_FAILED")
    }

    @Synchronized
    private fun migrateLegacyKey(context: Context) {
        val credentials = JevCredentialStore(context.filesDir)
        val preferences = preferences(context)
        if (!credentials.configured() || preferences.getBoolean("jevLegacyMigrated", false)) return
        val receipt = try {
            JevApiClient().importLegacy(credentials.read())
        } catch (e: Exception) {
            throw IOException("KEY_NOT_SAVED", e)
        }
        if (!receipt.optBoolean("imported")) throw IOException("KEY_NOT_SAVED")
        if (!preferences.edit().putBoolean("jevLegacyMigrated", true).putString("jevImportedProvider", receipt.getString("provider")).commit())
            throw IOException("SETTINGS_WRITE_FAILED")
        // The key is in Magpie now; a leftover private copy is harmless and is not imported again.
        try { credentials.clear() } catch (e: Exception) { Log.w(TAG, "legacy key not removed: ${e.message}") }
    }

    private fun migrateLegacyModel(context: Context) {
        val preferences = preferences(context)
        val legacy = preferences.getString("jevModel", "").orEmpty()
        if (legacy.isEmpty()) return
        SceneRoutes.bind(context, "jev", legacy, false)
        if (!preferences.edit().remove("jevModel").commit()) throw IOException("SETTINGS_WRITE_FAILED")
    }

    private fun entries(array: JSONArray): List<JSONObject> = (0 until array.length()).map(array::getJSONObject)

    private fun preferences(context: Context) = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE)
}
