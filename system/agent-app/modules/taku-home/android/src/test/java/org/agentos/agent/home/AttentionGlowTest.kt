package org.agentos.agent.home

import org.agentos.agent.home.feed.CardSelection
import org.agentos.agent.home.feed.LiveStatus
import org.agentos.agent.home.ui.effects.Attention
import org.agentos.agent.home.ui.effects.AttentionGlowSpec
import org.agentos.agent.home.ui.effects.LiveEdgeGlowSpec
import org.agentos.agent.home.ui.effects.ScreenEdgeGlow
import org.agentos.agent.home.ui.effects.WorkingGlowClock
import org.junit.Assert.*
import org.junit.Test

/** The aurora around a card or one element: the screen-edge renderer, scaled with its target. */
class AttentionGlowTest {
  private fun live(draft: Boolean = true, writing: Boolean = false, finalizing: Boolean = false, selection: CardSelection? = null) =
    LiveStatus(draft, !draft, writing, finalizing, null, selection)

  @Test fun theScreenIsDrawnAsBefore() {
    // 1080×2400 px at density 3 with 48 dp corners: a unit is a dp and nothing is scaled.
    val screen = ScreenEdgeGlow.units(1080f, 2400f, floatArrayOf(144f, 144f, 144f, 144f), 3f)
    assertEquals(listOf(360f, 800f, 48f, 48f, 48f, 48f, 3f), screen)
    assertEquals(screen, ScreenEdgeGlow.units(1080f, 2400f, floatArrayOf(144f, 144f, 144f, 144f), 3f, scale = 1f))
    assertEquals("a missing radius follows the first", listOf(360f, 800f, 10f, 10f, 10f, 10f, 3f), ScreenEdgeGlow.units(1080f, 2400f, floatArrayOf(30f), 3f))
  }

  @Test fun aSmallerTargetSeesTheSpecShrunk() {
    // At scale 0.5 the same pixels are twice as many units, so every length of the spec is half as many dp.
    val card = ScreenEdgeGlow.units(1080f, 600f, floatArrayOf(72f, 72f, 72f, 72f), 3f, scale = 0.5f)
    assertEquals(listOf(720f, 400f, 48f, 48f, 48f, 48f, 1.5f), card)
    val pill = ScreenEdgeGlow.units(300f, 100f, floatArrayOf(500f), 2f, scale = 0.25f)
    assertEquals("corners never exceed half the short side", 100f, pill[2], 0f)
  }

  @Test fun theScaleFollowsTheTargetsShortSideWithinBounds() {
    assertEquals(AttentionGlowSpec.SCALE_MIN, AttentionGlowSpec.scale(40f), 0f)
    assertEquals(200f / AttentionGlowSpec.REFERENCE_DP, AttentionGlowSpec.scale(200f), 1e-6f)
    assertEquals(AttentionGlowSpec.SCALE_MAX, AttentionGlowSpec.scale(380f), 0f)
    assertTrue(AttentionGlowSpec.scale(120f) < AttentionGlowSpec.scale(180f))
  }

  @Test fun theLightStaysAroundItsTarget() {
    val widest = AttentionGlowSpec.haloDp(AttentionGlowSpec.SCALE_MAX)
    assertTrue("it never passes the 16 dp gutter into the next card or off the page: $widest", widest <= 16f)
    assertTrue("around one line of text it is still a visible band", AttentionGlowSpec.haloDp(AttentionGlowSpec.SCALE_MIN) >= 6f)
    val peak = LiveEdgeGlowSpec.SIGMA_DP * LiveEdgeGlowSpec.REACH_MAX
    assertTrue("the drawn rectangle ends where the light has faded out (2.6 σ)", AttentionGlowSpec.HALO >= 2.6f * peak)
    assertTrue("inside the target it fades faster than outside", AttentionGlowSpec.INNER > 1f)
    assertTrue("inside a card it covers less than the 12 dp padding", peak * AttentionGlowSpec.SCALE_MAX * 2.6f / AttentionGlowSpec.INNER < 12f)
  }

  @Test fun workIsFasterAndBrighterThanResting() {
    assertTrue(AttentionGlowSpec.WORKING_SPEED > 2 * AttentionGlowSpec.CALM_SPEED)
    assertTrue(AttentionGlowSpec.WORKING_INTENSITY > AttentionGlowSpec.CALM_INTENSITY)
    assertTrue("resting on a draft is softer than the screen edge", AttentionGlowSpec.CALM_INTENSITY < LiveEdgeGlowSpec.INTENSITY)
    val calm = WorkingGlowClock().apply { working = true; speed = AttentionGlowSpec.CALM_SPEED }
    val busy = WorkingGlowClock().apply { working = true; speed = AttentionGlowSpec.WORKING_SPEED }
    repeat(50) { calm.advance(20f); busy.advance(20f) }
    assertEquals(AttentionGlowSpec.CALM_SPEED, calm.timeSeconds, 1e-3f)
    assertEquals(AttentionGlowSpec.WORKING_SPEED, busy.timeSeconds, 1e-3f)
    assertEquals("the envelope does not depend on the pace", calm.level, busy.level, 0f)
    val before = busy.timeSeconds
    busy.speed = AttentionGlowSpec.CALM_SPEED
    busy.advance(20f)
    assertEquals("a change of pace never jumps", before + 0.02f * AttentionGlowSpec.CALM_SPEED, busy.timeSeconds, 1e-4f)
  }

  @Test fun theLightIsWhereTheAttentionIs() {
    assertEquals(Attention.None, Attention.on(null, focused = true))
    assertEquals(Attention.Working, Attention.on(live(writing = true), focused = false))
    assertEquals(Attention.Working, Attention.on(live(finalizing = true), focused = false))
    assertEquals(Attention.Working, Attention.on(live(selection = CardSelection("{}", 0f, 0f, 10f, 10f)), focused = false))
    assertEquals(Attention.Calm, Attention.on(live(), focused = true))
    assertEquals("a draft that is not in view has no light", Attention.None, Attention.on(live(), focused = false))
    assertEquals("when it is finalised the light leaves", Attention.None, Attention.on(live(draft = false), focused = true))
  }
}
