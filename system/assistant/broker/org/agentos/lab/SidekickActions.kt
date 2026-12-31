package org.agentos.lab

import java.io.IOException
import org.agentos.ai.NotebookSocialSource
import org.json.JSONArray
import org.json.JSONObject

/** The provider executes Android-only deliveries. Nothing on the rail interprets a scene. */
internal object SidekickActions {
    const val TEXT = "selection"
    const val SHOT = "screenshot"
    const val POST = "bookmark"
    const val MANUAL = "manual"
    private val common = listOf("save", "translate")
    val defaults = mapOf(TEXT to common, SHOT to listOf("save", "send_to_agent"), POST to common, MANUAL to common)

    enum class Handler { SAVE, TRANSLATE, AGENT, EXTRACT, SHARE, EDIT }
    data class Action(
        val id: String, val en: String, val zh: String, val icon: String, val handler: Handler,
        val scenes: Set<String> = defaults.keys, val socialOnly: Boolean = false,
    ) {
        fun supports(scene: String, pkg: String) = scene in scenes &&
            (!socialOnly || pkg == "com.discord" || NotebookSocialSource.byPackage(pkg) != null)

        fun json() = JSONObject().put("id", id).put("label", en).put("labelZh", zh).put("icon", icon)
            .put("scenes", JSONArray(scenes)).put("socialOnly", socialOnly)
    }

    val registry = listOf(
        Action("save", "Save", "收藏", "bookmark", Handler.SAVE),
        Action("translate", "Translate", "翻译", "translate", Handler.TRANSLATE),
        Action("send_to_agent", "Ask Taku", "发给 Taku", "chat", Handler.AGENT),
        Action("extract_text", "Extract text", "提取文字", "copy", Handler.EXTRACT, setOf(SHOT)),
        Action("share", "Share", "分享", "share", Handler.SHARE, setOf(SHOT), true),
        Action("edit", "Edit", "编辑", "note", Handler.EDIT, setOf(SHOT), true),
    ).associateBy { it.id }

    fun invalid(): Nothing = throw IOException("INVALID_ARGUMENT")

    // Global choices are filtered by capability. Never offer share/edit outside the legacy allowlist.
    class Config(private val values: JSONObject = JSONObject()) {
        fun update(input: JSONObject): Config {
            ShortcutJson.requireOnlyKeys(input, setOf("scene", "position", "actions", "reset"))
            val scene = if (input.has("scene")) ShortcutJson.requireString(input, "scene") else "global"
            if (scene != "global" && scene !in defaults) invalid()
            val next = JSONObject(values.toString())
            if (ShortcutJson.optionalBoolean(input, "reset")) {
                if (input.has("actions") || input.has("position")) invalid()
                next.remove(scene)
            } else {
                if (!input.has("actions") && !input.has("position")) invalid()
                val entry = next.optJSONObject(scene) ?: JSONObject()
                if (input.has("position")) {
                    val position = ShortcutJson.requireString(input, "position")
                    if (position != "left" && position != "right") invalid()
                    entry.put("position", position)
                }
                if (input.has("actions")) {
                    val list = ShortcutJson.requireArray(input, "actions")
                    if (list.length() !in 1..5) invalid()
                    val ids = (0 until list.length()).map { list.opt(it) as? String ?: invalid() }
                    if (ids.distinct().size != ids.size) invalid()
                    for (id in ids) {
                        val action = registry[id] ?: invalid()
                        if (scene != "global" && scene !in action.scenes) invalid()
                    }
                    entry.put("actions", JSONArray(ids))
                }
                next.put(scene, entry)
            }
            return Config(next)
        }

        fun stored() = JSONObject(values.toString())
        fun position(scene: String): String = values.optJSONObject(scene)?.optString("position")?.takeIf { it.isNotEmpty() }
            ?: values.optJSONObject("global")?.optString("position", "right") ?: "right"

        fun actions(scene: String, pkg: String): List<Action> {
            val ids = values.optJSONObject(scene)?.optJSONArray("actions") ?: values.optJSONObject("global")?.optJSONArray("actions")
            val filtered = if (ids == null) emptyList() else (0 until ids.length()).mapNotNull {
                registry[ids.getString(it)]?.takeIf { action -> action.supports(scene, pkg) }
            }
            return filtered.ifEmpty { defaults.getValue(scene).map(registry::getValue) }
        }

        fun describe() = JSONObject().put("overrides", stored()).put("defaults", JSONObject(defaults))
            .put("position", position("global")).put("catalog", JSONArray(registry.values.map { it.json() }))
    }
}

/** Parse only the clicked post's accessibility subtree. Do not scrape adjacent feed items. */
internal object SidekickBookmark {
    private val url = Regex("""https?://[^\s<>"']+""")
    private val handle = Regex("""(?:^|\s)(@[\w.]{1,64})\b""")
    private val saved = setOf("remove bookmark", "remove from bookmarks", "unsave", "remove from saved",
        "取消收藏", "移除书签", "删除书签", "取消保存", "从收藏中移除")

    fun clicked(pkg: String, id: String, description: String, selected: Boolean): Boolean {
        if (pkg != "com.twitter.android" && pkg != "com.instagram.android") return false
        val label = description.trim().lowercase()
        val resource = id.substringAfterLast('/').lowercase()
        if (label in saved) return selected // post-click toggle now announces the inverse action
        return when (pkg) {
            "com.twitter.android" -> label in setOf("bookmark", "add bookmark", "add to bookmarks", "添加书签", "书签", "收藏") ||
                resource in setOf("bookmark", "bookmark_button", "tweet_bookmark")
            "com.instagram.android" -> label in setOf("save", "save post", "收藏", "保存", "收藏帖子") ||
                resource in setOf("row_feed_button_save", "clips_viewer_save_button", "save_button")
            else -> false
        }
    }

    data class Field(val id: String, val value: String)

    fun post(pkg: String, fields: List<Field>): JSONObject? {
        val social = NotebookSocialSource.byPackage(pkg) ?: return null
        if (social != NotebookSocialSource.X && social != NotebookSocialSource.INSTAGRAM) return null
        val values = fields.map { it.value }.distinct()
        val links = values.flatMap { url.findAll(it).mapNotNull { match -> social.canonicalUrl(match.value) } }.distinct()
        if (links.size > 1) return null
        val author = fields.firstOrNull { it.id.contains("username") || it.id.endsWith("author") || it.id.endsWith("screen_name") }
            ?.value ?: values.firstNotNullOfOrNull { handle.find(it)?.groupValues?.get(1) }.orEmpty()
        val text = fields.firstOrNull { it.id.endsWith("tweet_text") || it.id.contains("caption") || it.id.endsWith("comment_textview") }
            ?.value ?: values.filter { it != author && !it.startsWith("http") && it.lowercase() !in saved }
                .maxByOrNull { it.length }.orEmpty()
        if (text.isBlank() || text.all { it.isDigit() }) return null
        return JSONObject().put("type", "bookmark").put("packageName", pkg).put("appLabel", social.displayName())
            .put("elementText", text.take(3800)).put("author", author.take(160)).put("sourceUrl", links.singleOrNull().orEmpty())
    }
}
