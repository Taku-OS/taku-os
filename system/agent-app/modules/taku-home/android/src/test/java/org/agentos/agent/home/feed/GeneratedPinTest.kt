package org.agentos.agent.home.feed

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Cards TakuAssistant published before it named their pills itself, held by a Home that is updated. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class GeneratedPinTest {
  private val app = RuntimeEnvironment.getApplication()
  private val createdAt = 1_797_000_000_123L

  private fun home() = FeedRepository(app, emptyList()) { JSONObject("""{"cards":[]}""") }

  /** As `GenUiCoordinator.publishFeedCard` wrote them. */
  private fun generated(id: String, purpose: String, summary: String = purpose) = JSONObject()
    .put("schema", "taku.feed-card/1").put("id", id).put("source", JSONObject().put("id", "agent").put("app", "Taku"))
    .put("layout", JSONObject().put("span", "full").put("surface", "card")).put("rank", 1.5 + createdAt * 1e-14).put("createdAt", createdAt)
    .put("pinned", false).put("summary", summary).put("pin", pin(purpose.take(24), "sun")).put("actions", JSONObject())
    .put("ui", JSONObject().put("catalog", "taku-nsh-1").put("project", JSONObject().put("projectId", id).put("projectRevision", 1L)
      .put("artifactKey", "art-$id").put("buildId", "bld-$id").put("presentationRef", "feed:$id").put("params", JSONObject())))

  private fun pin(label: String, glyph: String) = JSONObject().put("label", label).put("icon", JSONObject().put("kind", "pixel").put("glyph", glyph))

  /** Home stops, and starts as an updated one that finds the database of the version before. */
  private fun update() = home().also {
    SQLiteDatabase.openDatabase(app.getDatabasePath("home-feed.db").path, null, SQLiteDatabase.OPEN_READWRITE)
      .use { db -> db.delete("feed_meta", "key = 'generated_pins_renamed'", null) }
  }.let { home() }

  private fun FeedRepository.pill(id: String) = card(id)!!.pin.let { "${(it.icon as PinIcon.Pixel).glyph} ${it.label} ${it.value.orEmpty()}".trim() }

  @Test fun aGeneratedPillGetsItsShortNameAndSign() {
    val before = home()
    before.publishCard(generated("route", "羽田至关西航线动画示意，非实时航班追踪"), FeedOrigin.AGENT)
    before.publishCard(generated("budget", "十二月底东京周末两日游每人每天的预算分配与调整，可拖动滑块", "东京预算"), FeedOrigin.AGENT)
    before.publishCard(generated("game", "Live basketball scoreboard with every quarter"), FeedOrigin.AGENT)
    val publications = listOf("route", "budget", "game").map { before.card(it)!!.publication }

    val after = update()
    assertEquals(listOf("plane 羽田 → 关西", "wallet 预算", "trophy Live basketball"), listOf("route", "budget", "game").map { after.pill(it) })
    assertEquals("no other publication of them", publications, listOf("route", "budget", "game").map { after.card(it)!!.publication })
    assertEquals("and stored", "plane 羽田 → 关西", home().pill("route"))
  }

  @Test fun whatIsPinnedStaysPinnedInItsOrder() {
    val before = home()
    for (id in listOf("one", "two", "three", "loose")) before.publishCard(generated(id, "七天习惯打卡"), FeedOrigin.AGENT)
    for (id in listOf("one", "two", "three")) before.pin(id, FeedOrigin.GUI)
    before.reorderPins(listOf("two", "three", "one"), FeedOrigin.GUI)

    val after = update()
    assertEquals(listOf("two", "three", "one"), after.state.value.pins.map { it.id })
    assertEquals(listOf("check 七天习惯打卡"), after.state.value.pins.map { after.pill(it.id) }.distinct())
    assertEquals(listOf("loose"), after.state.value.cards.map { it.id })
  }

  @Test fun aPillThatSomeoneChoseStaysAsItIs() {
    val before = home()
    val chosen = mapOf(
      "glyph" to generated("glyph", "晴天提醒").put("pin", pin("出门看看", "moon")),
      "value" to generated("value", "天气").put("pin", pin("东京", "sun").put("value", "23°")),
      // Published by an Agent itself, which put the sun there.
      "own" to generated("own", "东京周末天气").put("rank", 2).put("pin", pin("东京周末天气与穿衣", "sun")),
    )
    chosen.values.forEach { before.publishCard(it, FeedOrigin.AGENT) }
    val pills = chosen.keys.map { before.pill(it) }
    val after = update()
    assertEquals(pills, chosen.keys.map { after.pill(it) })
  }

  @Test fun aSunThatIsAskedForAfterTheUpdateStays() {
    update().publishCard(generated("sunrise", "海边日出时间，提前一小时提醒").put("pin", pin("看海去", "sun")), FeedOrigin.AGENT)
    assertEquals("sun 看海去", home().pill("sunrise"))
  }
}
