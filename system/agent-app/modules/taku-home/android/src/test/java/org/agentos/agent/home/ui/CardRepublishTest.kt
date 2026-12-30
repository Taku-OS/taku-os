package org.agentos.agent.home.ui

import android.content.ComponentName
import android.graphics.Bitmap
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import android.view.SurfaceControlViewHost
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.agentos.agent.home.design.Backdrop
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.feed.FeedException
import org.agentos.agent.home.feed.FeedOrigin
import org.agentos.agent.home.feed.FeedRepository
import org.agentos.agent.home.feed.HomeFeedProvider
import org.agentos.agent.home.feed.SeenCard
import org.agentos.agent.home.feed.SettlingGateway
import org.agentos.agent.shared.nsh.NshCardActions
import org.agentos.agent.shared.nsh.FeedCardActions
import org.agentos.agent.shared.nsh.NshGenUiHostView
import org.agentos.genui.CardGround
import org.agentos.genui.InlineRenderContract
import org.agentos.genui.MountIdentity
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowSurfaceView
import java.time.Duration

/** Robolectric windows have no input channel, so the surface has no token of its own to embed with. */
@Implements(SurfaceView::class)
class EmbeddableSurfaceView : ShadowSurfaceView() {
  @Implementation fun getHostToken(): IBinder = Binder()
  @Implementation fun setChildSurfacePackage(child: SurfaceControlViewHost.SurfacePackage) = Unit
}

/**
 * An automatic reminder published again: the same card and compiled project, with a new `revision`,
 * `params` and `actions`. Runs the real Feed repository and provider against a stand-in render service.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, shadows = [EmbeddableSurfaceView::class])
class CardRepublishTest {
  private val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
  private val scope = MainScope()
  private val repo = FeedRepository(activity.get(), emptyList()) { JSONObject("""{"cards":[]}""") }
  private val controller = HomeController(activity.get(), repo, ReactCardPool(activity.get()), scope)
  private val sent = mutableListOf<Pair<Int, Bundle>>()
  /** When set, the render service has no bundle of any project. */
  private var bundleGone = false
  private val renderService = Messenger(object : Handler(Looper.getMainLooper()) {
    override fun handleMessage(msg: Message) {
      sent += msg.what to Bundle(msg.data)
      if (bundleGone && msg.what == InlineRenderContract.MSG_MOUNT) msg.replyTo.send(Message.obtain(null, InlineRenderContract.MSG_MOUNT_REPLY).apply {
        data = Bundle().apply {
          MountIdentity.from(sent.last().second)!!.writeTo(this)
          putBoolean("ok", false)
          putString("code", InlineRenderContract.ARTIFACT_NOT_FOUND)
        }
      })
    }
  })

  private fun publish(revision: Int, text: String, action: String) = repo.publishCard(JSONObject("""
    {"schema":"taku.feed-card/1","id":"note","revision":$revision,"source":{"id":"agent","app":"Notes"},"summary":"$text","pinned":true,
     "pin":{"label":"Note","icon":{"kind":"pixel","glyph":"chat"}},
     "actions":{"done":{"label":"Done","intent":{"type":"dismiss"}},"$action":{"label":"$action","intent":{"type":"none"}}},
     "ui":{"catalog":"taku-nsh-1","project":{"projectId":"taku.test","projectRevision":1,"artifactKey":"key","params":{"text":"$text"}}}}
  """), FeedOrigin.AGENT)

  private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
  private fun views(view: View = activity.get().window.decorView): List<View> =
    listOf(view) + ((view as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { views(group.getChildAt(it)) } } ?: emptyList())
  private fun host() = views().filterIsInstance<NshGenUiHostView>().single()
  private fun mountedTexts() = sent.filter { it.first == InlineRenderContract.MSG_MOUNT }
    .map { JSONObject(it.second.getString("paramsJson")!!).getString("text") }.distinct()

  private fun show(content: @Composable () -> Unit) {
    activity.get().setContent { TakuTheme { content() } }
    settle()
    val surface = host().getChildAt(0) as SurfaceView
    val callbacks = shadowOf(surface).fakeSurfaceHolder.callbacks
    callbacks.forEach { it.surfaceCreated(surface.holder) }
    settle()
  }

  private fun showInFeed() = show {
    repo.state.collectAsState().value.pins.firstOrNull()?.let { card ->
      Box(Modifier.width(300.dp).height(280.dp)) { CardBody(card, 280f, Color.White, {}) }
    }
  }

  private fun setHomeFeed(value: FeedRepository?) =
    FeedRepository::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, value)

  @Before fun publishFirst() {
    setHomeFeed(repo)
    Robolectric.setupContentProvider(HomeFeedProvider::class.java, "org.agentos.agent.home-feed")
    shadowOf(activity.get().application).setComponentNameAndServiceForBindService(
      ComponentName("org.agentos.nshgenui", "org.agentos.nshgenui.InlineRenderService"), renderService.binder)
    publish(1, "Pay Ada", action = "pay")
  }

  @After fun close() {
    activity.pause().stop().destroy()
    scope.cancel()
    settle()
    setHomeFeed(null)
  }

  /** Publishes again under a body showing the first publication; returns the actions that body had. */
  private fun publishAgain(): NshCardActions {
    val seen = host().actions!!
    assertEquals(listOf("Pay Ada"), mountedTexts())
    publish(2, "Call Grace", action = "call")
    settle()
    assertEquals(listOf("Pay Ada", "Call Grace"), mountedTexts())
    return seen
  }

  private fun texts() = views().filterIsInstance<RootForTest>().flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false) }
    .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }.distinct()

  /** A card of an earlier release: neither its bundle nor its source is left, so its buttons must not wait for them. */
  @Test fun aCardNobodyCanCompileAgainShowsItsButtonsWithoutWaiting() {
    Robolectric.setupContentProvider(SettlingGateway::class.java, "org.agentos.assistant.agent-gateway")
    bundleGone = true
    showInFeed()
    val deadline = System.currentTimeMillis() + 5_000
    val started = SystemClock.uptimeMillis()
    while ("Done" !in texts() && System.currentTimeMillis() < deadline) { Thread.sleep(5); shadowOf(Looper.getMainLooper()).idle() }
    assertEquals(listOf("Pay Ada", "Done"), texts())
    assertTrue("${SystemClock.uptimeMillis() - started} ms", SystemClock.uptimeMillis() - started < 2_000)
    assertEquals(1, sent.count { it.first == InlineRenderContract.MSG_MOUNT })
  }

  /** The surface covers a hole in the window, so a translucent ground would be mixed with the black below it. */
  @Test fun aProjectStandsOnTheFramesOpaqueColorOverTheWallpaper() {
    val wallpaper = Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF6080A0.toInt()) }.asImageBitmap()
    val backdrop = Backdrop(wallpaper, wallpaper, IntSize(320, 470))
    // Surface/900, white at 0xEB, over the wallpaper.
    val expected = 0xFFF3F5F8.toInt()
    show {
      repo.state.collectAsState().value.pins.firstOrNull()?.let { card ->
        CardFrame(card, 280f, {}, backdrop, cardSizing(card))
      }
    }
    assertEquals(expected, sentGrounds().last())

    sent.clear()
    controller.openMenu("note", fromPin = true)
    show { CardMenu(controller, backdrop, 1f, 0f) }
    assertEquals(expected, sentGrounds().last())
  }

  private fun sentGrounds() = sent
    .filter { it.first == InlineRenderContract.MSG_MOUNT || it.first == InlineRenderContract.MSG_GROUND }
    .map { CardGround.from(it.second).argb }

  @Test fun thePinnedPreviewMountsTheNewPublication() {
    controller.openMenu("note", fromPin = true)
    show { CardMenu(controller, null, 1f, 0f) }
    publishAgain()
    assertTrue(host().actions!!.run("call", "{}").ok)
  }

  @Test fun theFeedCardMountsTheNewPublication() {
    showInFeed()
    publishAgain()
    assertTrue(host().actions!!.run("call", "{}").ok)
  }

  @Test fun anActionChosenOnTheEarlierPublicationLeavesTheNewOneAlone() {
    showInFeed()
    val seen = publishAgain()
    val refused = seen.run("done", "{}")
    assertFalse(refused.ok)
    assertEquals("CARD_CHANGED", refused.code)
    assertFalse(repo.isRemoved("note"))
    assertEquals(2L, repo.card("note")!!.revision)

    assertTrue(host().actions!!.run("done", "{}").ok)
    assertTrue(repo.isRemoved("note"))
  }

  @Test fun aDismissalAcceptedOnTheEarlierPublicationDoesNotRemoveTheNewOne() {
    publish(2, "Call Grace", action = "call")
    val code = runCatching { repo.remove("note", FeedOrigin.CARD, SeenCard(revision = 1L)) }
      .exceptionOrNull().let { (it as FeedException).code }
    assertEquals("CARD_CHANGED", code)
    assertFalse(repo.isRemoved("note"))
  }

  /** The buttons Home draws below a designed body, on a publisher that numbers nothing. */
  @Test fun aNativeButtonActsOnlyOnThePublicationItWasDrawnFor() {
    fun publish(text: String) = repo.publishCard(JSONObject("""
      {"schema":"taku.feed-card/1","id":"brief","source":{"id":"agent","app":"Notes"},"summary":"$text","pin":{"label":"Note","icon":{"kind":"pixel","glyph":"chat"}},
       "actions":{"done":{"label":"Done","intent":{"type":"dismiss"}}},"ui":{"catalog":"taku-nsh-1","brief":"A note."}}
    """), FeedOrigin.AGENT).getString("publication")
    val first = publish("Pay Ada")
    val second = publish("Call Grace")
    val refused = FeedCardActions(activity.get(), "brief", first).run("done", "{}")
    assertEquals("CARD_CHANGED", refused.code)
    assertFalse(repo.isRemoved("brief"))
    assertTrue(FeedCardActions(activity.get(), "brief", second).run("done", "{}").ok)
    assertTrue(repo.isRemoved("brief"))
  }

  @Test fun aCallThatNamesNoPublicationActsOnTheCurrentOne() {
    publish(2, "Call Grace", action = "call")
    fun call(arg: String) = JSONObject(activity.get().contentResolver
      .call(Uri.parse("content://org.agentos.agent.home-feed"), "feed/action", arg, null)!!.getString("result")!!)
    assertTrue(call("""{"id":"note","actionId":"call"}""").getBoolean("ok"))
    assertEquals("INVALID_ARGUMENT", call("""{"id":"note","actionId":"call","revision":"two"}""").getString("code"))
    assertNotNull(repo.card("note"))
  }
}
