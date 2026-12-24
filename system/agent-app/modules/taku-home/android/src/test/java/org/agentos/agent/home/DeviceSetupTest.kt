package org.agentos.agent.home

import android.content.ContentResolver
import android.content.ContextWrapper
import android.os.UserManager
import android.provider.Settings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class DeviceSetupTest {
  private val app = RuntimeEnvironment.getApplication()

  @Test fun readinessTracksBothFlagsAndTheCurrentUserWithoutCaching() {
    val resolver = app.contentResolver
    val users = shadowOf(app.getSystemService(UserManager::class.java)!!)
    users.setUserUnlocked(true)
    Settings.Global.putInt(resolver, Settings.Global.DEVICE_PROVISIONED, 0)
    Settings.Secure.putInt(resolver, DeviceSetup.USER_SETUP_COMPLETE, 1)
    assertFalse(DeviceSetup.isReady(app))
    Settings.Global.putInt(resolver, Settings.Global.DEVICE_PROVISIONED, 1)
    assertTrue(DeviceSetup.isReady(app))
    users.setUserUnlocked(false)
    assertFalse(DeviceSetup.isReady(app))
    users.setUserUnlocked(true)
    Settings.Secure.putInt(resolver, DeviceSetup.USER_SETUP_COMPLETE, 0)
    assertFalse(DeviceSetup.isReady(app))
  }

  @Test fun unreadableSettingsKeepTheAssistantClosed() {
    val unavailable = object : ContextWrapper(app) {
      override fun getContentResolver(): ContentResolver = throw SecurityException("settings unavailable")
    }
    assertFalse(DeviceSetup.isReady(unavailable))
  }
}
