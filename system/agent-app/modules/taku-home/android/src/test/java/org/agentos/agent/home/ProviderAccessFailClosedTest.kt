package org.agentos.agent.home

import android.content.ContentProvider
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
      assertDenied(onboarding, "ai-setup/connect", """{"service":"fal","key":"secret"}""")
      assertDenied(layout, "apps/list")
      assertDenied(layout, "webapps/place")
    } finally {
      ShadowBinder.reset()
    }
  }
}
