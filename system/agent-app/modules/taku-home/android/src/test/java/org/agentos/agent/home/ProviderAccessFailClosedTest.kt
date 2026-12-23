package org.agentos.agent.home

import android.content.ContentProvider
import android.provider.Settings
import org.agentos.agent.home.apps.HomeLayoutProvider
import org.agentos.agent.home.assistant.HomeAssistantProvider
import org.agentos.agent.home.feed.HomeFeedProvider
import org.agentos.agent.home.onboarding.OnboardingProvider
import org.agentos.agent.home.panels.PanelNavigationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ProviderAccessFailClosedTest {
  private fun assertDenied(provider: ContentProvider, method: String, arg: String? = "{}") {
    val reply = provider.call(method, arg, null)
    assertNotNull("Expected JSON error bundle for $method", reply)
    val json = JSONObject(reply!!.getString("result")!!)
    assertFalse("Expected ok=false for $method", json.optBoolean("ok", true))
    assertEquals("PERMISSION_DENIED", json.optString("code"))
  }

  @Test fun detachedProvidersFailClosedWithoutContext() {
    assertDenied(HomeLayoutProvider(), "apps/list")
    assertDenied(HomeLayoutProvider(), "webapps/place")
    assertDenied(OnboardingProvider(), "onboarding/get")
    assertDenied(OnboardingProvider(), "ai-setup/connect", """{"service":"fal","key":"secret"}""")
    assertDenied(HomeFeedProvider(), "feed/list")
    assertDenied(PanelNavigationProvider(), "navigation")
    assertDenied(HomeAssistantProvider(), "assistant/get")
  }

  @Test fun setupBlocksTrustedAssistantInvocationsButNeverOverridesCallerChecks() {
    val provider = Robolectric.setupContentProvider(
      HomeAssistantProvider::class.java,
      "org.agentos.agent.home-assistant",
    )
    val resolver = provider.context!!.contentResolver
    Settings.Global.putInt(resolver, Settings.Global.DEVICE_PROVISIONED, 1)
    Settings.Secure.putInt(resolver, DeviceSetup.USER_SETUP_COMPLETE, 0)
    ShadowBinder.setCallingUid(2000)
    try {
      for (method in listOf("system/open", "system/capture", "assistant/open", "assistant/voice-start",
          "assistant/live-start", "gesture/event", "gesture/activate")) {
        val json = JSONObject(provider.call(method, "{}", null).getString("result")!!)
        assertFalse(method, json.optBoolean("ok", true))
        assertEquals(method, "PHONE_NOT_READY", json.optString("code"))
      }
      assertDenied(provider, "assistant/live-wake")
      ShadowBinder.setCallingUid(10099)
      assertDenied(provider, "system/open")
    } finally {
      ShadowBinder.reset()
    }
  }

  @Test fun attachedProvidersDenyUntrustedThirdPartyUidWhenPermissionCenterDenies() {
    val onboarding = Robolectric.setupContentProvider(
      OnboardingProvider::class.java,
      "org.agentos.agent.home-onboarding",
    )
    val layout = Robolectric.setupContentProvider(
      HomeLayoutProvider::class.java,
      "org.agentos.agent.home-layout",
    )
    ShadowBinder.setCallingUid(10099)
    try {
      assertDenied(onboarding, "onboarding/get")
      assertDenied(onboarding, "onboarding/google-connect")
      assertDenied(onboarding, "onboarding/google-connected")
      assertDenied(onboarding, "onboarding/suggest", """{"id":"plan_day"}""")
      assertDenied(onboarding, "onboarding/acknowledge")
      assertDenied(onboarding, "onboarding/close-completion")
      assertDenied(onboarding, "ai-setup/connect", """{"service":"fal","key":"secret"}""")
      assertDenied(layout, "apps/list")
      assertDenied(layout, "webapps/place")
    } finally {
      ShadowBinder.reset()
    }
  }
}
