package org.agentos.assistant

import android.content.Context
import android.util.Log
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * Jev's switch, decision-model binding (`jev` scene route) and connection test, for the settings page,
 * onboarding and Agents. Every failure is an error code, because the gateway replaces any other text
 * with `RUNTIME_UNAVAILABLE`. Call off the main thread.
 */
internal object JevSettings {
    private const val TAG = "TakuJevSettings"

    /** For a whole operation, which covers one failed projection, repeated by the broker after 5 s. */
    private const val OPERATION_MS = 10_000
    private const val GROUP_POLL_MS = 250

    private val migratingKey = ReentrantLock()

    /** How often Jev was switched off; guarded by [exclusively]. */
    private var switchOffs = 0

    /**
     * Notices Jev being switched off from when this is made. Whatever switches Jev on makes it before waiting for
     * anything, and asks it under the monitor it then writes under, so the user's later choice stands.
     */
    class SwitchOffWatch {
        private val switchOffsBefore = exclusively { switchOffs }

        internal fun requireNone() = exclusively {
            if (switchOffs != switchOffsBefore) throw IOException("SETTINGS_CHANGED")
        }
    }

    /**
     * Jev's switch and group as an operation found them. Whatever the operation waited for, it asks here
     * whether they still stand before it acts on them.
     */
    class Snapshot internal constructor(
        private val context: Context,
        @JvmField val enabled: Boolean,
        @JvmField val group: String,
        internal val switchOffWatch: SwitchOffWatch,
    ) {
        /** For switching Jev on: the group is still the one that was checked, and nobody switched Jev off meanwhile. */
        internal fun requireUndisturbed() = exclusively {
            switchOffWatch.requireNone()
            requireSameGroup()
        }

        private fun requireSameGroup() {
            if (SceneRoutes.get(context, "jev") != group) throw IOException("SETTINGS_CHANGED")
        }

        /** For everything Jev itself does: it is still on, with the same group. */
        @Throws(Exception::class)
        fun requireActive() {
            if (!enabled(context)) throw IOException("JEV_DISABLED")
            requireSameGroup()
            if (group.isEmpty()) throw IOException("JEV_MODEL_REQUIRED")
        }
    }

    /**
     * Jev's settings now, after moving any pre-Magpie model choice over. That may wait for a turn, which switching
     * Jev off does not, so switch-offs count from before it.
     */
    @JvmStatic
    @JvmOverloads
    fun current(context: Context, deadline: Deadline = Deadline(OPERATION_MS)): Snapshot {
        val switchOffWatch = SwitchOffWatch()
        migrateLegacyModel(context, deadline)
        return exclusively { Snapshot(context, enabled(context), SceneRoutes.get(context, "jev"), switchOffWatch) }
    }

    /** `{models,selected,enabled}` after moving any pre-Magpie key and model choice over. */
    @JvmStatic
    @JvmOverloads
    fun read(context: Context, deadline: Deadline = Deadline(OPERATION_MS)): JSONObject {
        migrateLegacyKey(context, deadline)
        val models = models(deadline)
        val jev = current(context, deadline)
        return JSONObject().put("models", models).put("selected", jev.group).put("enabled", jev.enabled)
    }

    /**
     * Switches Jev on or off. Switching on without a chosen model takes [preferredModel]; a chosen model
     * that Magpie no longer lists is reported, never replaced. Switching off waits for nothing, and ends any
     * switching on still under way.
     */
    @JvmStatic
    @JvmOverloads
    fun setEnabled(context: Context, enabled: Boolean, deadline: Deadline = Deadline(OPERATION_MS)): JSONObject {
        if (enabled) {
            val jev = current(context, deadline)
            jev.requireUndisturbed()
            migrateLegacyKey(context, deadline)
            val groups = SceneRoutes.groups(context)
            val models = models(deadline)
            val default = if (jev.group.isEmpty()) preferredModel(models) else null
            if (default == null) {
                awaitListed(context, jev.group, models, deadline, jev::requireUndisturbed)
                exclusively {
                    jev.requireUndisturbed()
                    saveEnabled(context, true)
                }
            } else SceneRoutes.change(deadline.remainingMs()) {
                jev.requireUndisturbed()
                requireSameMembers(context, default, groups)
                switchOn(context, default, jev.switchOffWatch)
            }
        } else saveEnabled(context, false)
        return JSONObject().put("enabled", enabled)
    }

    /** For taking [model] unasked: a group must still have the members it had in [before], when the catalog was asked about it. */
    private fun requireSameMembers(context: Context, model: String, before: JSONArray) {
        if (!model.startsWith("group/")) return
        val members = members(SceneRoutes.groups(context), model)
        if (members == null || members.toString() != members(before, model)?.toString()) throw IOException("SETTINGS_CHANGED")
    }

    /** The members of the group [binding] names, or null when [groups] does not have it. */
    private fun members(groups: JSONArray, binding: String): JSONArray? =
        entries(groups).firstOrNull { "group/" + it.optString("id") == binding }?.optJSONArray("members")

    /** Binds Jev to [model] and switches it on, as one change, unless [switchOffWatch] noticed Jev being switched off. */
    fun switchOn(context: Context, model: String, switchOffWatch: SwitchOffWatch): Unit = SceneRoutes.change(OPERATION_MS) {
        switchOffWatch.requireNone()
        SceneRoutes.bind(context, "jev", model, true)
        saveEnabled(context, true)
    }

    /** Sends a synthetic text decision through the chosen model of a Jev that is on. */
    @JvmStatic
    @JvmOverloads
    fun testConnection(context: Context, deadline: Deadline = Deadline(OPERATION_MS)): JSONObject {
        val jev = current(context, deadline)
        jev.requireActive()
        migrateLegacyKey(context, deadline)
        awaitListed(context, jev.group, models(deadline), deadline, jev::requireActive)
        try {
            JevApiClient().testConnection(jev.group, deadline)
        } catch (e: Exception) {
            throw IOException("JEV_TEST_FAILED", e)
        }
        jev.requireActive()
        return JSONObject().put("connected", true)
    }

    /**
     * Returns once the decision catalog, starting from [listed], has [group]. Settings holds a new group before
     * Magpie does, so a group that only waits for that ([awaitsSync]) is looked up again until [deadline].
     * [requireCurrent] fails when the settings no longer ask for this group.
     */
    private fun awaitListed(context: Context, group: String, listed: JSONArray, deadline: Deadline, requireCurrent: () -> Unit) {
        var models = listed
        var unreachable: IOException? = null
        while (true) {
            requireCurrent()
            if (entries(models).any { it.getString("id") == group }) return
            if (!awaitsSync(context, group, models)) throw IOException("JEV_MODEL_UNAVAILABLE")
            // A read cut short by the deadline would blame Magpie, so the last one gets a poll's time to answer.
            if (deadline.remainingMs() < 2 * GROUP_POLL_MS) throw unreachable ?: IOException("JEV_MODEL_UNAVAILABLE")
            Thread.sleep(GROUP_POLL_MS.toLong())
            try {
                models = models(deadline)
                unreachable = null
            } catch (e: IOException) {
                unreachable = e
            }
        }
    }

    /** Whether Settings has the group [binding] names and [models] lists all its members, so Magpie will list it too. */
    private fun awaitsSync(context: Context, binding: String, models: JSONArray): Boolean {
        val members = members(SceneRoutes.groups(context), binding) ?: return false
        val listed = entries(models).map { it.getString("id") }
        return members.length() > 0 && (0 until members.length()).all { members.getString(it) in listed }
    }

    /** The decision models Magpie serves. */
    private fun models(deadline: Deadline): JSONArray = try {
        JevApiClient().models(deadline).getJSONArray("models")
    } catch (e: Exception) {
        Log.w(TAG, "decision catalog unavailable: ${e.message}")
        throw IOException("MAGPIE_UNAVAILABLE", e)
    }

    /**
     * The model Jev uses when none was chosen: jev-latest, else any Jev. It must take text, as a chosen one must,
     * and images, because Jev is sent the screen itself.
     */
    private fun preferredModel(models: JSONArray): String {
        val jevs = entries(models).filter { it.optBoolean("textInput") && it.getString("id").contains("jev", ignoreCase = true) }
        if (jevs.isEmpty()) throw IOException("JEV_MODEL_REQUIRED")
        val seeing = jevs.filter { it.optBoolean("imageInput") }.map { it.getString("id") }
        return seeing.firstOrNull { it.lowercase().endsWith("jev-latest") }
            ?: seeing.firstOrNull() ?: throw IOException("JEV_IMAGE_MODEL_REQUIRED")
    }

    @JvmStatic
    fun enabled(context: Context): Boolean = preferences(context).getBoolean("jevEnabled", false)

    fun saveEnabled(context: Context, enabled: Boolean) = exclusively {
        if (!enabled) switchOffs++
        if (!preferences(context).edit().putBoolean("jevEnabled", enabled).commit()) throw IOException("SETTINGS_WRITE_FAILED")
    }

    /** One import at a time; waiting for another caller's import counts against [deadline] too. */
    private fun migrateLegacyKey(context: Context, deadline: Deadline) {
        val credentials = JevCredentialStore(context.filesDir)
        if (!awaitsImport(context, credentials)) return
        if (!migratingKey.tryLock(deadline.remainingMs().toLong(), TimeUnit.MILLISECONDS)) throw IOException("KEY_NOT_SAVED")
        try {
            if (awaitsImport(context, credentials)) importLegacyKey(context, credentials, deadline)
        } finally {
            migratingKey.unlock()
        }
    }

    private fun awaitsImport(context: Context, credentials: JevCredentialStore): Boolean =
        credentials.configured() && !preferences(context).getBoolean("jevLegacyMigrated", false)

    /**
     * The broker stores the key but leaves the provider's record to this process, which adds it in turn with its
     * other changes to the configuration, so neither overwrites the other. Asked again, the broker has Magpie load it.
     */
    private fun importLegacyKey(context: Context, credentials: JevCredentialStore, deadline: Deadline) {
        val receipt = try {
            val key = credentials.read()
            val first = JevApiClient().importLegacy(key, deadline)
            val provider = first.optJSONObject("add")
            if (provider == null) first else {
                SceneRoutes.addProvider(context, provider, deadline.remainingMs())
                JevApiClient().importLegacy(key, deadline)
            }
        } catch (e: Exception) {
            throw IOException("KEY_NOT_SAVED", e)
        }
        if (!receipt.optBoolean("imported")) throw IOException("KEY_NOT_SAVED")
        if (!preferences(context).edit().putBoolean("jevLegacyMigrated", true).putString("jevImportedProvider", receipt.getString("provider")).commit())
            throw IOException("SETTINGS_WRITE_FAILED")
        // The key is in Magpie now; a leftover private copy is harmless and is not imported again.
        try { credentials.clear() } catch (e: Exception) { Log.w(TAG, "legacy key not removed: ${e.message}") }
    }

    private fun migrateLegacyModel(context: Context, deadline: Deadline) {
        val preferences = preferences(context)
        fun legacy() = preferences.getString("jevModel", "").orEmpty()
        if (legacy().isEmpty()) return
        SceneRoutes.change(deadline.remainingMs()) {
            val legacy = legacy()
            if (legacy.isNotEmpty()) {
                SceneRoutes.bind(context, "jev", legacy, false)
                if (!preferences.edit().remove("jevModel").commit()) throw IOException("SETTINGS_WRITE_FAILED")
            }
        }
    }

    /**
     * Runs [change] with no other change to Jev's switch or the configuration between its checks and its writes.
     * Only for the switch: what writes the configuration as well goes through [SceneRoutes.change].
     */
    private inline fun <T> exclusively(change: () -> T): T = synchronized(SceneRoutes::class.java, change)

    private fun entries(array: JSONArray): List<JSONObject> = (0 until array.length()).map(array::getJSONObject)

    private fun preferences(context: Context) = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE)
}
