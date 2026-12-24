package org.agentos.agent.home

import android.provider.Settings
import org.agentos.agent.home.onboarding.OnboardingProvider
import org.agentos.agent.home.onboarding.OnboardingRepository
import org.agentos.agent.home.onboarding.OnboardingRules
import org.agentos.agent.home.onboarding.OnboardingStep
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class OnboardingCompletionProviderTest {
  @Test fun exploreIsTerminalAndOnlyExplicitReplayNeedsAcknowledgement() {
    val provider = Robolectric.setupContentProvider(OnboardingProvider::class.java, "org.agentos.agent.home-onboarding")
    val context = checkNotNull(provider.context)
    val resolver = context.contentResolver
    Settings.Global.putInt(resolver, Settings.Global.DEVICE_PROVISIONED, 1)
    Settings.Secure.putInt(resolver, DeviceSetup.USER_SETUP_COMPLETE, 1)
    Settings.Secure.putString(resolver, OnboardingRules.SETTING, OnboardingStep.ALL_SET.id)
    val repo = OnboardingRepository.get(context)
    fun call(action: String) = JSONObject(provider.call("onboarding/$action", "{}", null).getString("result")!!)
    ShadowBinder.setCallingUid(2000)
    try {
      repo.setForeground(true)
      val first = call("explore").getJSONObject("result")
      assertEquals("completed", first.getString("stored"))
      assertFalse(first.getBoolean("completionNotice"))
      assertNull(repo.completionNotice.value)
      assertEquals("WRONG_STEP", call("acknowledge").getString("code"))

      Settings.Secure.putString(resolver, OnboardingRules.TEST_SETTING, "1")
      for (close in listOf("acknowledge", "close-completion")) {
        Settings.Secure.putString(resolver, OnboardingRules.SETTING, OnboardingStep.ALL_SET.id)
        val replay = call("explore").getJSONObject("result")
        assertTrue(replay.getBoolean("testMode"))
        assertTrue(replay.getBoolean("completionNotice"))
        assertTrue(call("get").getJSONObject("result").getBoolean("completionNotice"))
        assertFalse(call(close).getJSONObject("result").getBoolean("completionNotice"))
        assertNull(repo.completionNotice.value)
        assertEquals("completed", Settings.Secure.getString(resolver, OnboardingRules.SETTING))
        assertEquals("WRONG_STEP", call(close).getString("code"))
      }
    } finally {
      repo.setForeground(false)
      ShadowBinder.reset()
    }
  }
}
