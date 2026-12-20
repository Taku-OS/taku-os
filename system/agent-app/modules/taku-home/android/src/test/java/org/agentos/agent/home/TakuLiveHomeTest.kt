package org.agentos.agent.home

import org.agentos.agent.home.assistant.TakuLiveApps
import org.agentos.agent.home.assistant.TakuLiveHome
import org.agentos.agent.home.panels.PanelCall
import org.agentos.agent.home.panels.PanelReadException
import org.agentos.live.skydive.HomeAsk
import org.agentos.live.skydive.SkydiveRejected
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TakuLiveHomeTest {
  /** A home screen that follows the rules the commands rely on: insert before an index, drop onto an item, a folder of one dissolves. */
  private class Screen(vararg pages: List<Any>) : PanelCall {
    class Folder(val id: String, var name: String, val apps: MutableList<String>)

    val pages = pages.map { it.toMutableList() }.toMutableList()
    val hidden = HashSet<String>()
    val calls = ArrayList<String>()
    var refuse: String? = null
    private var made = 0

    override fun call(method: String, arg: JSONObject): JSONObject {
      if (method != "layout/get") calls += "$method $arg"
      refuse?.takeIf { method != "layout/get" }?.let { throw PanelReadException(it, it) }
      return when (method) {
        "layout/get" -> JSONObject().put("pages", JSONArray(pages.mapIndexed { p, page ->
          JSONObject().put("page", p).put("items", JSONArray(page.mapIndexed { i, slot ->
            when (slot) {
              is Folder -> JSONObject().put("type", "folder").put("id", slot.id).put("name", slot.name).put("apps", JSONArray(slot.apps)).put("index", i)
              else -> JSONObject().put("type", "app").put("key", slot).put("index", i)
            }
          }))
        }))
        "layout/move" -> {
          val page = arg.getInt("page")
          val folderId = arg.optString("folderId").ifEmpty { null }
          val moved: Any = folderId?.let { id -> pages.flatten().first { it is Folder && it.id == id } } ?: arg.getString("key")
          val target = pages.getOrNull(page)?.getOrNull(arg.optInt("index", -1)).takeIf { arg.has("index") }
          for (one in pages) {
            one.remove(moved)
            one.filterIsInstance<Folder>().forEach { it.apps.remove(moved) }
          }
          while (pages.size <= page) pages += mutableListOf<Any>()
          val result = JSONObject().put("page", page)
          if (arg.optBoolean("into")) {
            val folder = target as? Folder ?: Folder("f${++made}", "Folder", mutableListOf(target as String)).also { new -> pages[page][pages[page].indexOf(target)] = new }
            folder.apps += moved as String
            result.put("effect", if (target is Folder) "added-to-folder" else "folder-created").put("folderId", folder.id)
          } else {
            val at = target?.let { pages[page].indexOf(it) }?.takeIf { it >= 0 } ?: pages[page].size
            pages[page].add(at, moved)
            result.put("effect", "moved").put("index", at)
          }
          result
        }
        "layout/ungroup" -> JSONObject().also {
          val id = arg.getString("folderId")
          for (page in pages) {
            val at = page.indexOfFirst { it is Folder && it.id == id }
            if (at >= 0) { val folder = page.removeAt(at) as Folder; page.addAll(at, folder.apps) }
          }
        }
        "layout/rename-folder" -> JSONObject().also { pages.flatten().filterIsInstance<Folder>().first { f -> f.id == arg.getString("id") }.name = arg.getString("name") }
        "apps/hide" -> JSONObject().also { hidden += arg.getString("key") }
        "apps/show" -> JSONObject().also { hidden -= arg.getString("key") }
        "apps/uninstall" -> JSONObject().put("effect", "uninstall-confirmation-shown")
        else -> throw PanelReadException("UNKNOWN_METHOD", method)
      }
    }

    fun shown() = pages.map { page -> page.map { if (it is Folder) "${it.name}${it.apps}" else it } }
  }

  private class Panels(vararg titles: String) : PanelCall {
    val order = titles.toMutableList()
    var revision = 7L
    var moves = 0

    override fun call(method: String, arg: JSONObject): JSONObject = when (method) {
      "panels/describe" -> JSONObject().put("version", "taku.panels/1")
      "panels/list" -> JSONObject().put("listRevision", revision).put("nextCursor", JSONObject.NULL)
        .put("items", JSONArray(order.mapIndexed { i, title -> JSONObject().put("panelId", "id-$title").put("title", title).put("position", i) }))
      "panels/move" -> {
        if (arg.getLong("expectedListRevision") != revision) throw PanelReadException("LIST_CHANGED", "changed")
        assertTrue(arg.getString("requestId").length == 36)
        val title = arg.getString("panelId").removePrefix("id-")
        order.remove(title)
        if (arg.isNull("beforePanelId")) order += title else order.add(order.indexOf(arg.getString("beforePanelId").removePrefix("id-")), title)
        revision++
        moves++
        JSONObject()
      }
      else -> throw PanelReadException("UNKNOWN_METHOD", method)
    }
  }

  private val names = mapOf("微信" to "wechat", "WeChat" to "wechat", "地图" to "maps", "相机" to "camera", "备忘录" to "notes", "滴滴" to "didi", "携程" to "ctrip")
  private val screen = Screen(listOf("wechat", "maps", "camera"), listOf("notes", "didi", "ctrip"))
  private val panels = Panels("东京行程", "番茄钟", "本周运动")
  private val home = TakuLiveHome(
    screen, panels,
    { name -> names[name]?.let { TakuLiveApps.Named(it, "pkg.$it", name, listOf(name)) } },
    { "No installed app is called \"$it\"." },
  )

  private fun refusal(ask: HomeAsk) = (runCatching { home.arrange(ask) }.exceptionOrNull() as? SkydiveRejected)?.reason

  @Test
  fun `an app moves to the end of a page, to a new page, or to just before another`() {
    assertEquals("Moved 微信 to page 2.", home.arrange(HomeAsk.Move("微信", 2, null)))
    assertEquals(listOf(listOf("maps", "camera"), listOf("notes", "didi", "ctrip", "wechat")), screen.shown())
    assertEquals("Moved 微信 to page 1.", home.arrange(HomeAsk.Move("微信", null, "相机")))
    assertEquals(listOf("maps", "wechat", "camera"), screen.shown()[0])
    assertEquals("Moved 滴滴 to page 3.", home.arrange(HomeAsk.Move("滴滴", 3, null)))
    assertEquals(listOf("didi"), screen.shown()[2])

    assertEquals("the home screen has 3 pages. Page 4 would be a new one", refusal(HomeAsk.Move("微信", 5, null)))
    assertEquals("No installed app is called \"支付宝\".", refusal(HomeAsk.Move("支付宝", 1, null)))
  }

  @Test
  fun `apps are put in a new folder with its name, and more can join it later`() {
    assertEquals("滴滴, 携程, 地图 are in the folder 出行.", home.arrange(HomeAsk.Group(listOf("滴滴", "携程", "地图"), "出行")))
    assertEquals(listOf(listOf("wechat", "camera"), listOf("notes", "出行[didi, ctrip, maps]")), screen.shown())

    assertEquals("相机 is in the folder 出行.", home.arrange(HomeAsk.Group(listOf("相机"), "出行")))
    assertEquals(listOf("notes", "出行[didi, ctrip, maps, camera]"), screen.shown()[1])
    assertEquals("a new folder needs at least two apps", refusal(HomeAsk.Group(listOf("微信"), "社交")))
  }

  @Test
  fun `a folder is moved, renamed and dissolved by its name`() {
    home.arrange(HomeAsk.Group(listOf("滴滴", "携程"), "出行"))
    assertEquals("Moved the folder 出行 to page 1.", home.arrange(HomeAsk.Move("出行", null, "微信")))
    assertEquals(listOf("出行[didi, ctrip]", "wechat", "maps", "camera"), screen.shown()[0])
    assertEquals("滴滴 is inside the folder 出行. Name the folder, or an app that is on the page itself", refusal(HomeAsk.Move("相机", null, "滴滴")))

    assertEquals("The folder 出行 is now called 旅行.", home.arrange(HomeAsk.Rename("出行", "旅行")))
    assertEquals("a folder name has 1 to 24 characters", refusal(HomeAsk.Rename("旅行", "x".repeat(25))))
    assertEquals("no folder is called \"社交\". The folders are: 旅行", refusal(HomeAsk.Ungroup("社交")))
    assertEquals("The folder 旅行 is dissolved. Its apps are on the page where it was.", home.arrange(HomeAsk.Ungroup("旅行")))
    assertEquals(listOf("didi", "ctrip", "wechat", "maps", "camera"), screen.shown()[0])
    assertEquals("there is no folder on the home screen", refusal(HomeAsk.Ungroup("旅行")))
  }

  @Test
  fun `hiding, showing and uninstalling say what the user will see`() {
    assertEquals("备忘录 no longer shows on the home screen. It is still installed.", home.arrange(HomeAsk.Hide("备忘录")))
    assertEquals(setOf("notes"), screen.hidden)
    assertEquals("备忘录 is back on the home screen, on the last page.", home.arrange(HomeAsk.Show("备忘录")))
    assertTrue(home.arrange(HomeAsk.Uninstall("滴滴")).startsWith("Android is asking the user to confirm removing 滴滴."))

    screen.refuse = "SYSTEM_APP"
    assertEquals("it is a system app and cannot be removed. It can be hidden with @taku home hide", refusal(HomeAsk.Uninstall("相机")))
    screen.refuse = "APP_HIDDEN"
    assertEquals("that app is hidden from the home screen. Bring it back first with @taku home show", refusal(HomeAsk.Move("微信", 2, null)))
    screen.refuse = "STATE_WRITE_FAILED"
    assertEquals("the phone refused it (STATE_WRITE_FAILED)", refusal(HomeAsk.Hide("微信")))
  }

  @Test
  fun `a panel goes first, last or before another, against the list it was read from`() {
    assertEquals("The panel 本周运动 is now before 东京行程.", home.arrange(HomeAsk.Panel("本周运动", null, first = true)))
    assertEquals(listOf("本周运动", "东京行程", "番茄钟"), panels.order)
    assertEquals("The panel 本周运动 is now the last one.", home.arrange(HomeAsk.Panel("运动", null)))
    assertEquals("The panel 番茄钟 is now before 东京行程.", home.arrange(HomeAsk.Panel("番茄钟", "东京")))
    assertEquals(listOf("番茄钟", "东京行程", "本周运动"), panels.order)

    assertEquals("The panel 番茄钟 is already there.", home.arrange(HomeAsk.Panel("番茄钟", null, first = true)))
    assertEquals(3, panels.moves)
    assertEquals("no single panel is called \"购物\". The panels are: 番茄钟, 东京行程, 本周运动", refusal(HomeAsk.Panel("购物", null)))
  }
}
