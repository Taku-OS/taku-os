package org.agentos.agent.home

import android.content.Context
import android.os.UserManager
import android.provider.Settings

/** Android setup is per user and precedes the independent Taku onboarding card. */
internal object DeviceSetup {
  // Settings.Secure.USER_SETUP_COMPLETE is hidden in the public SDK.
  const val USER_SETUP_COMPLETE = "user_setup_complete"

  // Read at each entry. UserManager reports the first unlock since boot, not a later screen lock.
  fun isReady(context: Context): Boolean = try {
    val resolver = context.contentResolver
    Settings.Global.getInt(resolver, Settings.Global.DEVICE_PROVISIONED, 0) == 1 &&
      Settings.Secure.getInt(resolver, USER_SETUP_COMPLETE, 0) == 1 &&
      context.getSystemService(UserManager::class.java)?.isUserUnlocked == true
  } catch (_: RuntimeException) {
    false
  }
}
