package org.agentos.agent.shared.nsh

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class FeedCardActionsTest {
  private class HomeFeed : ContentProvider() {
    val calls = mutableListOf<Pair<String, JSONObject>>()
    var answer: String? = """{"ok":true,"result":{"effect":"open-url"}}"""
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
      calls += method to JSONObject(arg!!)
      return Bundle().apply { putString("result", answer) }
    }
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
    override fun getType(uri: Uri) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?) = 0
  }

  private val context = RuntimeEnvironment.getApplication()
  private val feed = HomeFeed()

  @Before fun register() = ShadowContentResolver.registerProviderInternal("org.agentos.agent.home-feed", feed)

  @Test fun anActionGoesThroughHomesProviderForTheHostsOwnCard() {
    val reply = FeedCardActions(context, "note").run("open", """{"choice":"a","id":"other"}""")
    assertTrue(reply.ok)
    assertEquals("""{"effect":"open-url"}""", reply.resultJson)
    val (method, payload) = feed.calls.single()
    assertEquals("feed/action", method)
    assertEquals("note", payload.getString("id"))
    assertEquals("open", payload.getString("actionId"))
    assertEquals("a", payload.getJSONObject("values").getString("choice"))
  }

  @Test fun anActionNamesThePublicationItWasChosenOn() {
    FeedCardActions(context, "note", "e:7").run("open", "{}")
    FeedCardActions(context, "note").run("open", "{}")
    assertEquals("e:7", feed.calls[0].second.getString("publication"))
    assertFalse("a caller that knows none names none", feed.calls[1].second.has("publication"))
  }

  @Test fun homesRefusalReachesTheCard() {
    feed.answer = """{"ok":false,"code":"UNKNOWN_ACTION","message":"no such action"}"""
    val reply = FeedCardActions(context, "note").run("open", "{}")
    assertFalse(reply.ok)
    assertEquals("UNKNOWN_ACTION", reply.code)
    feed.answer = null
    assertEquals("FEED_UNAVAILABLE", FeedCardActions(context, "note").run("open", "{}").code)
  }

  @Test fun onlyAFeedPresentationHasFeedActions() {
    assertNull(FeedCardActions.forPresentation(context, "chat:thread:turn"))
    assertNull(FeedCardActions.forPresentation(context, "panel:p"))
    assertNull(FeedCardActions.forPresentation(context, "feed: "))
    FeedCardActions.forPresentation(context, "feed:note")!!.run("open", "{}")
    assertEquals("note", feed.calls.single().second.getString("id"))
  }
}
