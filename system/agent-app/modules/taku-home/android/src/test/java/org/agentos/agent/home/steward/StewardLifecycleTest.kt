package org.agentos.agent.home.steward

import android.content.Context
import android.content.Intent
import android.os.Looper
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class StewardLifecycleTest {
  private val context: Context get() = RuntimeEnvironment.getApplication()

  @Test fun feedTracksNativePairingAcrossRemovalAndColdStart() = runBlocking {
    val flow = StewardComputers.paired(context)
    assertFalse(flow.first())
    StewardComputers.importLegacy(context, """[{"computerId":"one","token":"test","pairedUrl":"http://one.local","urls":[]}]""")
    assertTrue(flow.first())
    StewardComputers.removeLocal(context, "one")
    assertFalse(flow.first())
  }

  @Test fun sessionLaunchReusesTheTopActivityAndKeepsTheTarget() {
    for (inActivity in listOf(true, false)) {
      val intent = StewardSessionActivity.intent(context, "one", "task", true, inActivity)
      assertTrue(intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
      assertEquals(!inActivity, intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
      assertEquals(StewardSessionActivity.Ids("one", "task", true), StewardSessionActivity.Ids.from(intent))
    }
  }

  @Test fun repeatedIntentKeepsTheMountedSessionAndDifferentIntentReplacesItsTarget() {
    val first = StewardSessionActivity.intent(context, "desk", "abc", false, true)
    val controller = org.robolectric.Robolectric.buildActivity(StewardSessionActivity::class.java, first)
    val activity = controller.get()
    controller.newIntent(Intent(first))
    assertSame(first, activity.intent)
    val next = StewardSessionActivity.intent(context, "desk", "def", true, true)
    controller.newIntent(next)
    assertEquals(StewardSessionActivity.Ids("desk", "def", true), StewardSessionActivity.Ids.from(activity.intent))
  }

  @Test fun aLockedDeviceCannotSubmitAnApprovalEvenIfSystemUiDeliversTheAction() {
    val keyguard = context.getSystemService(android.app.KeyguardManager::class.java)
    shadowOf(keyguard).setIsDeviceLocked(true)
    assertFalse(StewardActionReceiver.canApprove(context))
    shadowOf(keyguard).setIsDeviceLocked(false)
    assertTrue(StewardActionReceiver.canApprove(context))
  }

  @Test fun islandUpdatesAndHoldTimerShareOneBackgroundQueue() {
    assertNotSame(Looper.getMainLooper(), StewardIsland.handler.looper)
    val calls = java.util.concurrent.CopyOnWriteArrayList<Int>()
    StewardIsland.dispatch { calls.add(1) }
    StewardIsland.dispatch { calls.add(2) }
    shadowOf(StewardIsland.handler.looper).idle()
    assertEquals(listOf(1, 2), calls)
  }
}
