package org.agentos.agent.home.feed

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Both ways a card comes into the Feed name the retired format as the reason they refuse it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class RetiredFormatTest {
  private val provider = Robolectric.setupContentProvider(HomeFeedProvider::class.java, "org.agentos.agent.home-feed")

  private fun refusal(method: String, ui: String): String {
    val card = JSONObject("""
      {"schema":"taku.feed-card/1","id":"note","source":{"id":"agent","app":"Notes"},"summary":"A note.",
       "pin":{"label":"Note","icon":{"kind":"pixel","glyph":"chat"}},"ui":$ui,
       "actions":{"confirm":{"label":"Confirm","intent":{"type":"none"}}}}
    """)
    // The provider answers on a Binder thread, never on the main one.
    val reply = CompletableFuture.supplyAsync { provider.call(method, JSONObject().put("card", card).toString(), null) }.get(30, TimeUnit.SECONDS)
    val answer = JSONObject(reply.getString("result")!!)
    assertFalse(method, answer.getBoolean("ok"))
    return answer.getString("code")
  }

  @Test fun publishAndGenerateRefuseTheRetiredFormatByName() {
    val retired = """{"catalog":"taku-feed-1","state":{},"spec":{"root":"text","elements":{"text":{"type":"Text","props":{"text":"A note."},"children":[]}}}}"""
    for (method in listOf("feed/publish", "feed/generate")) assertEquals(method, "LEGACY_FORMAT_RETIRED", refusal(method, retired))
  }

  @Test fun anyOtherBodyWithoutAProjectIsAnInvalidCard() {
    for (method in listOf("feed/publish", "feed/generate")) for (catalog in listOf("taku-nsh-1", "other")) {
      assertEquals("$method $catalog", "INVALID_CARD", refusal(method, """{"catalog":"$catalog"}"""))
    }
  }
}
