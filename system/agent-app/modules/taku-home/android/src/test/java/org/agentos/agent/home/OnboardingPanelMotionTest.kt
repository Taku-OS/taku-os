package org.agentos.agent.home

import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import org.agentos.agent.home.design.TakuColors
import org.agentos.agent.home.onboarding.Connection
import org.agentos.agent.home.onboarding.OnboardingService
import org.agentos.agent.home.ui.onboarding.EyeBlink
import org.agentos.agent.home.ui.onboarding.PanelReveal
import org.agentos.agent.home.ui.onboarding.showConnectionPanel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingPanelMotionTest {
  @Test fun expandedIslandKeepsTheDesignSurfaceAndDisabledInkInEitherTheme() {
    for (colors in listOf(TakuColors.light, TakuColors.dark)) {
      assertEquals(Color.Black.copy(alpha = .92f), colors.onboardingPanel)
      assertEquals(Color.White.copy(alpha = .04f), colors.islandActionDisabled)
      assertEquals(Color.White.copy(alpha = .36f), colors.islandActionDisabledText)
      assertEquals(Color(0xFFE3E3E3), colors.onboardingAction)
    }
    assertEquals(Color(0xFF353940), TakuColors.light.onboardingHint)
  }

  @Test fun aWaitingPanelRequiresAnActiveServiceAndNeverCoversTheDeviceCodeOrRenewal() {
    val chat = OnboardingService.CHATGPT
    for (service in OnboardingService.entries) {
      assertFalse(showConnectionPanel(service, Connection.UNKNOWN, false, false, false))
      assertFalse(showConnectionPanel(service, Connection.NOT_CONNECTED, false, false, false))
      assertTrue(showConnectionPanel(service, Connection.NOT_CONNECTED, true, false, false))
      assertTrue(showConnectionPanel(service, Connection.CONNECTING, false, false, false))
      assertFalse(showConnectionPanel(service, Connection.CONNECTED, true, false, false))
    }
    assertFalse(showConnectionPanel(chat, Connection.CONNECTING, true, true, false))
    assertFalse(showConnectionPanel(chat, Connection.CONNECTING, false, false, true))
    assertTrue(showConnectionPanel(OnboardingService.JEV, Connection.CONNECTING, false, true, true))
  }

  @Test fun revealUsesTheMeasuredPanelAndCapsCornersOnShortCards() {
    fun shape(remaining: Float) = (PanelReveal(remaining)
      .createOutline(Size(800f, 400f), LayoutDirection.Rtl, Density(2f)) as Outline.Rounded).roundRect
    val first = shape(1f)
    assertEquals(328f, first.left, .001f)
    assertEquals(472f, first.right, .001f)
    assertEquals(0f, first.top, .001f)
    assertEquals(60f, first.bottom, .001f)
    assertEquals(30f, first.topLeftCornerRadius.x, .001f)
    assertEquals(90f, shape(.5f).topLeftCornerRadius.x, .001f)
    val last = shape(0f)
    assertEquals(800f, last.width, .001f)
    assertEquals(400f, last.height, .001f)
    assertEquals(80f, last.topLeftCornerRadius.x, .001f)
  }

  @Test fun bothEyesShareOneEasedBlinkPerFourSeconds() {
    val track = TargetBasedAnimation(infiniteRepeatable(EyeBlink), Float.VectorConverter, 1f, 1f)
    fun scale(ms: Long) = track.getValueFromNanos(ms * 1_000_000L)
    for (start in listOf(0L, 4_000L)) {
      assertEquals(1f, scale(start + 1_800), .001f)
      assertEquals(.535f, scale(start + 1_840), .001f)
      assertEquals(.07f, scale(start + 1_880), .001f)
      assertEquals(.535f, scale(start + 1_940), .001f)
      assertEquals(1f, scale(start + 2_000), .001f)
      assertEquals(1f, scale(start + 3_999), .001f)
    }
  }
}
