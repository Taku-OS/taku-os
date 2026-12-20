package org.agentos.agent.home

import org.agentos.agent.home.panels.LivePanel
import org.agentos.agent.home.panels.LivePanelList
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LivePanelListTest {
  private val timer = LivePanel("live-a", "Timer", "<div>25:00</div>")
  private val tea = LivePanel("live-b", "Tea Timer", "<div>Tea</div>", "<div>Tea</div><script>brew()</script>")
  private val list = LivePanel("live-c", "Shopping", "<div>Milk</div>")
  private val panels = listOf(timer, tea, list)

  @Test
  fun `a panel moves just before another or to the end`() {
    assertEquals(listOf(timer, list, tea), LivePanelList.move(panels, list.id, tea.id))
    assertEquals(listOf(tea, list, timer), LivePanelList.move(panels, timer.id, null))
  }

  @Test
  fun `unknown ids and dropping onto itself leave the order alone`() {
    assertEquals(panels, LivePanelList.move(panels, "live-missing", tea.id))
    assertEquals(panels, LivePanelList.move(panels, timer.id, "live-missing"))
    assertEquals(panels, LivePanelList.move(panels, timer.id, timer.id))
  }

  @Test
  fun `a whole title wins over a substring and partial matches must be unique`() {
    assertEquals(timer, LivePanelList.find(panels, " timer "))
    assertEquals(tea, LivePanelList.find(panels, "TEA"))
    assertNull(LivePanelList.find(panels, "time"))
    assertNull(LivePanelList.find(panels, "clock"))
  }

  @Test
  fun `drafts and finished panels round trip in order without transient flags or empty drafts`() {
    val text = LivePanelList.toJson(listOf(timer.copy(writing = true), LivePanel("live-d", "Empty"), tea, list.copy(building = true)))
    val saved = JSONArray(text)
    assertEquals(3, saved.length())
    for (i in 0 until saved.length()) {
      assertFalse(saved.getJSONObject(i).has("writing"))
      assertFalse(saved.getJSONObject(i).has("building"))
    }
    assertEquals(panels, LivePanelList.fromJson(text))
  }

  @Test
  fun `loading skips foreign ids and empty drafts and tolerates a broken file`() {
    val text = """[{"id":"other","draft":"abc"},{"id":"live-b","draft":""},{"id":"live-a","title":"Timer","draft":"<div>25:00</div>"}]"""
    assertEquals(listOf(timer), LivePanelList.fromJson(text))
    assertTrue(LivePanelList.fromJson("garbage").isEmpty())
  }
}
