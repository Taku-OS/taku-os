package org.agentos.assistant

import android.content.ContentResolver
import android.content.Context
import org.json.JSONObject
import java.io.IOException
import java.util.WeakHashMap

/** Stands in for the Panels screen: it keeps the panels of each phone, and takes a build unless a test has it fail. A removed panel leaves its version. */
internal class PanelRegistry private constructor(private val panels: MutableMap<String, JSONObject>) {
    fun nshPanel(rawPanelId: String): JSONObject? = panels[rawPanelId]?.takeIf { it.has("nshGenUi") }?.let { JSONObject(it.toString()) }

    fun nshPanelVersion(rawPanelId: String): Long = panels[rawPanelId]?.let { if (it.has("nshGenUi")) it.getLong("sourceVersion") else -it.getLong("sourceVersion") } ?: 0L

    fun unpin(rawPanelId: String) {
        panels[rawPanelId] = JSONObject().put("sourceVersion", panels.getValue(rawPanelId).getLong("sourceVersion"))
    }

    fun upsertNshPanel(rawPanelId: String, rawTitle: String, originThreadId: String, project: JSONObject, replaces: Long, originTurnId: String = ""): JSONObject {
        failBefore?.let { throw IOException(it) }
        if (nshPanel(rawPanelId)?.getJSONObject("nshGenUi")?.getString("buildId") != project.getString("buildId")) {
            val version = nshPanelVersion(rawPanelId)
            if (version != replaces) throw IOException("VERSION_CONFLICT")
            panels[rawPanelId] = JSONObject().put("panelId", rawPanelId).put("title", rawTitle).put("sourceVersion", Math.abs(version) + 1)
                .put("originThreadId", originThreadId).put("updatedTurnId", originTurnId)
                .put("nshGenUi", JSONObject(project.toString()).put("inPlaceOf", replaces))
        }
        failAfter?.let { throw IOException(it) }
        return JSONObject().put("panel", nshPanel(rawPanelId))
    }

    fun restoreNshPanel(panelId: String, project: JSONObject) {
        restored += "$panelId ${project.getString("projectId")}@${project.getLong("projectRevision")} ${project.getString("artifactKey")} ${project.getString("buildId")}"
    }

    fun call(method: String, input: JSONObject): JSONObject = throw UnsupportedOperationException()

    companion object {
        @JvmField val restored = ArrayList<String>()
        /** Codes a panel fails with: before it took the build, or after, so that only the answer is lost. */
        @JvmField var failBefore: String? = null
        @JvmField var failAfter: String? = null
        private val stores = WeakHashMap<ContentResolver, MutableMap<String, JSONObject>>()

        /** Of the test's phone, whose providers outlive the coordinator. */
        fun get(context: Context) = PanelRegistry(stores.getOrPut(context.contentResolver) { HashMap() })
        fun nshPanelUuid(rawPanelId: String): String = rawPanelId
    }
}
