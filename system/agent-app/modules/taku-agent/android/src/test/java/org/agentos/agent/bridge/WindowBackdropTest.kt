package org.agentos.agent.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowBackdropTest {
  private val dark = BackdropSpec(sigmaDp = 12.0, tint = 0xE0000000.toInt(), fallback = 0xFF121212.toInt())
  private val light = BackdropSpec(sigmaDp = 64.0, tint = 0x3DFFFFFF, fallback = 0xFFE3E3E3.toInt())

  @Test fun identicalSpecOnSameActivityIsNoop() {
    val copy = BackdropSpec(sigmaDp = 12.0, tint = 0xE0000000.toInt(), fallback = 0xFF121212.toInt())
    assertEquals(
      BackdropAction.NOOP,
      decideBackdropTransition(
        previousSpec = dark,
        previousAttachedToTarget = true,
        previousAttachedAnywhere = true,
        nextSpec = copy,
        hasTargetActivity = true,
        supportsCrossWindowBlur = true,
      ),
    )
  }

  @Test fun appearanceChangeOnAttachedActivityRetintsWithoutRebuildingFlags() {
    assertEquals(
      BackdropAction.RETINT,
      decideBackdropTransition(
        previousSpec = dark,
        previousAttachedToTarget = true,
        previousAttachedAnywhere = true,
        nextSpec = light,
        hasTargetActivity = true,
        supportsCrossWindowBlur = true,
      ),
    )
  }

  @Test fun firstMountOrRecreatedActivityAttachesBackdrop() {
    assertEquals(
      BackdropAction.ATTACH,
      decideBackdropTransition(
        previousSpec = null,
        previousAttachedToTarget = false,
        previousAttachedAnywhere = false,
        nextSpec = dark,
        hasTargetActivity = true,
        supportsCrossWindowBlur = true,
      ),
    )
    assertEquals(
      BackdropAction.ATTACH,
      decideBackdropTransition(
        previousSpec = dark,
        previousAttachedToTarget = false,
        previousAttachedAnywhere = true,
        nextSpec = dark,
        hasTargetActivity = true,
        supportsCrossWindowBlur = true,
      ),
    )
  }

  @Test fun opaqueScreenReleaseClearsBackdropOnceAndRepeatsNoop() {
    assertEquals(
      BackdropAction.RELEASE,
      decideBackdropTransition(
        previousSpec = dark,
        previousAttachedToTarget = false,
        previousAttachedAnywhere = true,
        nextSpec = null,
        hasTargetActivity = false,
        supportsCrossWindowBlur = true,
      ),
    )
    assertEquals(
      BackdropAction.NOOP,
      decideBackdropTransition(
        previousSpec = null,
        previousAttachedToTarget = false,
        previousAttachedAnywhere = false,
        nextSpec = null,
        hasTargetActivity = false,
        supportsCrossWindowBlur = true,
      ),
    )
  }

  @Test fun mountBeforeActivityResumeStoresPendingWithoutAttaching() {
    assertEquals(
      BackdropAction.NOOP,
      decideBackdropTransition(
        previousSpec = null,
        previousAttachedToTarget = false,
        previousAttachedAnywhere = false,
        nextSpec = dark,
        hasTargetActivity = false,
        supportsCrossWindowBlur = true,
      ),
    )
    assertEquals(
      BackdropAction.RELEASE,
      decideBackdropTransition(
        previousSpec = dark,
        previousAttachedToTarget = false,
        previousAttachedAnywhere = true,
        nextSpec = dark,
        hasTargetActivity = false,
        supportsCrossWindowBlur = true,
      ),
    )
  }

  @Test fun blurRadiusAndDiffGuardsMatchExpectedValues() {
    assertEquals(54, blurRadiusPx(12.0, 2.625f))
    assertEquals(0, blurRadiusPx(-1.0, 2.625f))
    assertFalse(shouldUpdateBlurRadius(54, 54))
    assertTrue(shouldUpdateBlurRadius(54, 290))
    assertFalse(shouldUpdateRecentsColor(dark.fallback, dark.fallback))
    assertTrue(shouldUpdateRecentsColor(dark.fallback, light.fallback))
  }
}
