package org.agentos.agent.home.assistant

import android.content.Context
import android.net.Uri
import org.agentos.agent.home.panels.PanelCall
import org.agentos.agent.home.panels.PanelDirectory
import org.agentos.agent.home.panels.PanelDirectoryPages
import org.agentos.agent.home.panels.PanelReadException
import org.agentos.live.skydive.HomeAsk
import org.agentos.live.skydive.SkydiveRejected
import org.json.JSONObject
import java.util.UUID

/**
 * `@taku home`: rearranges the home screen and the order of the panels by name. It calls what the agent calls
 * (`home-layout` and the Panel Interface in system/assistant), so the pages on screen follow at once and the rules are
 * the same: full pages spill over, a folder of one dissolves, a hidden app stays installed.
 *
 * Everything blocks: call it off the main thread. A refusal is a [SkydiveRejected] with words for the model.
 */
internal class TakuLiveHome(
  private val layout: PanelCall,
  private val panels: PanelCall,
  /** The one installed app the user means, or null. */
  private val app: (String) -> TakuLiveApps.Named?,
  /** Why [app] found none. */
  private val unclear: (String) -> String,
) {
  constructor(context: Context) : this(
    provider(context, "content://org.agentos.agent.home-layout"),
    provider(context, "content://org.agentos.assistant.open-access"),
    { TakuLiveApps.find(it) },
    { TakuLiveApps.why(it) },
  )

  private class Folder(val id: String, val name: String, val page: Int, val index: Int, val apps: List<String>)
  private class Place(val page: Int, val index: Int, val folder: Folder?)

  private class Pages(json: JSONObject) {
    val count: Int
    val folders = ArrayList<Folder>()
    private val apps = HashMap<String, Place>()

    init {
      val pages = json.getJSONArray("pages")
      count = pages.length()
      for (p in 0 until count) {
        val items = pages.getJSONObject(p).getJSONArray("items")
        for (i in 0 until items.length()) {
          val item = items.getJSONObject(i)
          when (item.optString("type")) {
            "app", "webApp" -> apps[item.getString("key")] = Place(p, i, null)
            "folder" -> {
              val members = item.getJSONArray("apps").let { list -> List(list.length(), list::getString) }
              val folder = Folder(item.getString("id"), item.optString("name"), p, i, members)
              folders += folder
              members.forEach { apps[it] = Place(p, i, folder) }
            }
          }
        }
      }
    }

    fun where(key: String): Place? = apps[key]

    /** By its whole name, else by the only name that contains it. */
    fun folder(name: String): Folder? {
      val asked = name.trim()
      return folders.singleOrNull { it.name.equals(asked, ignoreCase = true) } ?: folders.singleOrNull { it.name.contains(asked, ignoreCase = true) }
    }
  }

  fun arrange(ask: HomeAsk): String = try {
    when (ask) {
      is HomeAsk.Move -> move(ask)
      is HomeAsk.Group -> group(ask)
      is HomeAsk.Ungroup -> {
        val folder = folder(pages(), ask.folder)
        layout.call("layout/ungroup", JSONObject().put("folderId", folder.id))
        "The folder ${folder.name} is dissolved. Its apps are on the page where it was."
      }
      is HomeAsk.Rename -> {
        val name = ask.name.trim()
        if (name.length !in 1..24) throw SkydiveRejected("a folder name has 1 to 24 characters")
        val folder = folder(pages(), ask.folder)
        layout.call("layout/rename-folder", JSONObject().put("id", folder.id).put("name", name))
        "The folder ${folder.name} is now called $name."
      }
      is HomeAsk.Hide -> named(ask.app).let {
        layout.call("apps/hide", JSONObject().put("key", it.key))
        "${it.label} no longer shows on the home screen. It is still installed."
      }
      is HomeAsk.Show -> named(ask.app).let {
        layout.call("apps/show", JSONObject().put("key", it.key))
        "${it.label} is back on the home screen, on the last page."
      }
      is HomeAsk.Uninstall -> named(ask.app).let {
        layout.call("apps/uninstall", JSONObject().put("key", it.key))
        "Android is asking the user to confirm removing ${it.label}. Only the user can answer that. Do not tap it."
      }
      is HomeAsk.Panel -> panel(ask)
    }
  } catch (refused: PanelReadException) {
    throw SkydiveRejected(reason(refused))
  }

  private fun pages() = Pages(layout.call("layout/get", JSONObject()))

  private fun named(name: String): TakuLiveApps.Named = app(name) ?: throw SkydiveRejected(unclear(name))

  private fun folder(pages: Pages, name: String): Folder =
    pages.folder(name) ?: throw SkydiveRejected(
      if (pages.folders.isEmpty()) "there is no folder on the home screen" else "no folder is called \"${name.trim().take(40)}\". The folders are: ${pages.folders.joinToString { it.name }}",
    )

  private fun move(ask: HomeAsk.Move): String {
    val pages = pages()
    val folder = pages.folder(ask.name)
    val moved = if (folder != null) null else named(ask.name)
    val label = folder?.let { "the folder ${it.name}" } ?: checkNotNull(moved).label
    val target = JSONObject()
    if (folder != null) target.put("folderId", folder.id) else target.put("key", checkNotNull(moved).key)
    val before = ask.before
    if (before != null) {
      val other = pages.folder(before)
      if (other != null) {
        target.put("page", other.page).put("index", other.index)
      } else {
        val neighbour = named(before)
        val place = pages.where(neighbour.key) ?: throw SkydiveRejected("${neighbour.label} is not on the home screen")
        place.folder?.let { throw SkydiveRejected("${neighbour.label} is inside the folder ${it.name}. Name the folder, or an app that is on the page itself") }
        target.put("page", place.page).put("index", place.index)
      }
    } else {
      val page = checkNotNull(ask.page)
      if (page !in 1..pages.count + 1) throw SkydiveRejected("the home screen has ${pages.count} pages. Page ${pages.count + 1} would be a new one")
      target.put("page", page - 1)
    }
    val done = layout.call("layout/move", target)
    return if (done.optString("effect") == "unchanged") "$label is already there." else "Moved $label to page ${done.optInt("page") + 1}."
  }

  private fun group(ask: HomeAsk.Group): String {
    val apps = ask.apps.map(::named).distinctBy { it.key }
    val pages = pages()
    val existing = ask.folder?.let(pages::folder)
    var folderId = existing?.id
    var rest = apps
    if (folderId == null) {
      if (apps.size < 2) throw SkydiveRejected("a new folder needs at least two apps")
      val first = apps.first()
      val place = pages.where(first.key) ?: throw SkydiveRejected("${first.label} is not on the home screen")
      if (place.folder != null) {
        // It is in a folder already: the others join that one.
        folderId = place.folder.id
        rest = apps.drop(1)
      } else {
        val made = layout.call("layout/move", JSONObject().put("key", apps[1].key).put("page", place.page).put("index", place.index).put("into", true))
        folderId = made.optString("folderId").ifEmpty { throw SkydiveRejected("the home screen made no folder of ${first.label} and ${apps[1].label}") }
        rest = apps.drop(2)
      }
    }
    for (one in rest) {
      // Every move shifts what comes after it.
      val now = pages().folders.firstOrNull { it.id == folderId } ?: throw SkydiveRejected("the folder is gone")
      if (one.key in now.apps) continue
      layout.call("layout/move", JSONObject().put("key", one.key).put("page", now.page).put("index", now.index).put("into", true))
    }
    val wanted = ask.folder?.trim()?.takeIf { existing == null }
    if (wanted != null) {
      if (wanted.length !in 1..24) throw SkydiveRejected("the apps are in one folder, but a folder name has 1 to 24 characters")
      layout.call("layout/rename-folder", JSONObject().put("id", folderId).put("name", wanted))
    }
    val name = existing?.name ?: wanted ?: pages().folders.firstOrNull { it.id == folderId }?.name.orEmpty()
    return "${apps.joinToString { it.label }} ${if (apps.size == 1) "is" else "are"} in the folder $name."
  }

  private fun panel(ask: HomeAsk.Panel): String {
    val directory = PanelDirectoryPages.read(panels)
    val entries = directory.entries
    fun entry(title: String): PanelDirectory.Entry {
      val asked = title.trim()
      return entries.singleOrNull { it.title.equals(asked, ignoreCase = true) } ?: entries.singleOrNull { it.title.contains(asked, ignoreCase = true) }
        ?: throw SkydiveRejected(if (entries.isEmpty()) "there are no panels yet" else "no single panel is called \"${asked.take(40)}\". The panels are: ${entries.joinToString { it.title }}")
    }
    val moved = entry(ask.title)
    val before = when {
      ask.first -> entries.first()
      ask.before != null -> entry(ask.before)
      else -> null
    }
    if (before?.panelId == moved.panelId) return "The panel ${moved.title} is already there."
    panels.call(
      "panels/move",
      JSONObject().put("panelId", moved.panelId).put("beforePanelId", before?.panelId ?: JSONObject.NULL)
        .put("expectedListRevision", directory.listRevision).put("requestId", UUID.randomUUID().toString()),
    )
    return "The panel ${moved.title} is now " + (before?.let { "before ${it.title}." } ?: "the last one.")
  }

  private fun reason(refused: PanelReadException): String = when (refused.code) {
    "APP_HIDDEN" -> "that app is hidden from the home screen. Bring it back first with @taku home show"
    "FOLDER_FULL" -> "a folder holds at most 12 apps"
    "SYSTEM_APP" -> "it is a system app and cannot be removed. It can be hidden with @taku home hide"
    "NOT_ON_HOME", "APP_NOT_FOUND", "NOT_FOUND" -> "it is not on the home screen any more"
    "LIST_CHANGED", "VERSION_CONFLICT" -> "the panels were being changed at the same moment. Try once more"
    else -> "the phone refused it (${refused.code})"
  }

  private companion object {
    fun provider(context: Context, address: String): PanelCall {
      val resolver = context.applicationContext.contentResolver
      val uri = Uri.parse(address)
      return PanelCall { method, arg ->
        val raw = try {
          resolver.call(uri, method, arg.toString(), null)?.getString("result")
        } catch (e: RuntimeException) {
          null
        } ?: throw PanelReadException("UNAVAILABLE", "no answer")
        val envelope = runCatching { JSONObject(raw) }.getOrNull() ?: throw PanelReadException("UNAVAILABLE", "unreadable answer")
        if (!envelope.optBoolean("ok")) throw PanelReadException(envelope.optString("code").ifBlank { "UNKNOWN" }, envelope.optString("message"))
        envelope.optJSONObject("result") ?: JSONObject()
      }
    }
  }
}
