package org.agentos.agent.home.panels

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

/**
 * A panel the user shaped by voice in Taku Live. It is one thing from its first word on: a draft while it is being
 * shaped ([built] is null), then the same content made to work. [draft] is always the static fragment; [built] is that
 * fragment with the script that runs it.
 */
data class LivePanel(
  val id: String,
  val title: String,
  val draft: String = "",
  val built: String? = null,
  /** A rewrite of the draft is on its way. */
  val writing: Boolean = false,
  /** The draft is being made to work. */
  val building: Boolean = false,
) {
  val done get() = built != null
}

/** The order and the lookups of [LivePanels], apart from Android. */
internal object LivePanelList {
  /** [id] to just before [before], or to the end. Unknown ids change nothing. */
  fun move(panels: List<LivePanel>, id: String, before: String?): List<LivePanel> {
    val moved = panels.firstOrNull { it.id == id } ?: return panels
    if (before == id) return panels
    val rest = panels - moved
    val at = before?.let { b -> rest.indexOfFirst { it.id == b }.takeIf { it >= 0 } ?: return panels } ?: rest.size
    return rest.take(at) + moved + rest.drop(at)
  }

  /** By its whole title, else by the only title that contains [title]. */
  fun find(panels: List<LivePanel>, title: String): LivePanel? {
    val asked = title.trim()
    return panels.singleOrNull { it.title.equals(asked, ignoreCase = true) } ?: panels.singleOrNull { it.title.contains(asked, ignoreCase = true) }
  }

  fun toJson(panels: List<LivePanel>): String =
    JSONArray(panels.filter { it.draft.isNotEmpty() }.map { JSONObject().put("id", it.id).put("title", it.title).put("draft", it.draft).put("built", it.built ?: JSONObject.NULL) }).toString()

  fun fromJson(text: String): List<LivePanel> = runCatching {
    val list = JSONArray(text)
    List(list.length()) { list.getJSONObject(it) }.map { LivePanel(it.getString("id"), it.optString("title"), it.optString("draft"), if (it.isNull("built")) null else it.optString("built")) }
      .filter { it.id.startsWith(LivePanels.PREFIX) && it.draft.isNotEmpty() }.distinctBy { it.id }
  }.getOrDefault(emptyList())
}

/**
 * The live panels of this phone, in the order of their pages. They are Home's own: the Panel directory of the
 * Assistant does not know them. Kept in one private file, so they are there again after a restart.
 */
object LivePanels {
  const val PREFIX = "live-"

  /** What the page of a panel hears from the user's hand. Main thread. */
  interface Listener {
    /** A tap on an element of the draft, given as its HTML, or on nothing. */
    fun selected(id: String, element: String?)

    /** One of the page's own buttons: "undo", "close" or "done". */
    fun pressed(id: String, button: String)
  }

  private val flow = MutableStateFlow<List<LivePanel>>(emptyList())
  private val disk = Executors.newSingleThreadExecutor()
  private var file: File? = null
  private var saved = ""

  val state: StateFlow<List<LivePanel>> = flow.asStateFlow()

  /** Whoever is shaping panels now, or nobody. */
  @Volatile var listener: Listener? = null

  fun isLive(id: String) = id.startsWith(PREFIX)

  /** Reads the saved panels once. Any thread. */
  @Synchronized
  fun start(context: Context) {
    if (file != null) return
    val store = File(context.applicationContext.filesDir, "live-panels.json")
    file = store
    saved = runCatching { store.readText() }.getOrDefault("")
    if (saved.isEmpty()) return
    val read = LivePanelList.fromJson(saved)
    // The next change overwrites the file. What could not be read is set aside first instead of lost.
    if (read.isEmpty() && saved.trim() != "[]") runCatching { store.copyTo(File(store.path + ".unread"), overwrite = true) }
    flow.value = read
  }

  fun get(id: String): LivePanel? = flow.value.firstOrNull { it.id == id }

  fun find(title: String): LivePanel? = LivePanelList.find(flow.value, title)

  @Synchronized
  fun create(title: String): LivePanel {
    val panel = LivePanel(PREFIX + UUID.randomUUID().toString().take(8), title)
    publish(flow.value + panel)
    return panel
  }

  @Synchronized
  fun update(id: String, change: (LivePanel) -> LivePanel) {
    publish(flow.value.map { if (it.id == id) change(it).copy(id = id) else it })
  }

  @Synchronized
  fun remove(id: String) = publish(flow.value.filterNot { it.id == id })

  @Synchronized
  fun move(id: String, before: String?) = publish(LivePanelList.move(flow.value, id, before))

  private fun publish(next: List<LivePanel>) {
    if (next == flow.value) return
    flow.value = next
    // What is half written is not worth keeping: the last whole draft is.
    if (next.any { it.writing }) return
    val text = LivePanelList.toJson(next)
    if (text == saved) return
    saved = text
    val store = file ?: return
    disk.execute { runCatching { File(store.path + ".new").apply { writeText(text) }.renameTo(store) } }
  }
}
