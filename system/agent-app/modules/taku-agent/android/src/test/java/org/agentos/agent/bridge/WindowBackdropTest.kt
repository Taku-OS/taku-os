package org.agentos.agent.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowBackdropTest {
  private val dark = BackdropSpec(sigmaDp = 12.0, tint = 0xE0000000.toInt(), fallback = 0xFF121212.toInt())
  private val light = BackdropSpec(sigmaDp = 64.0, tint = 0x3DFFFFFF, fallback = 0xFFE3E3E3.toInt())

  @Test fun theWindowIsTintedOverTheBlurAndOpaqueWithoutIt() {
    assertEquals(dark.tint, dark.windowColor(blurs = true))
    for (spec in listOf(dark, light)) assertEquals(0xFF, spec.windowColor(blurs = false) ushr 24)
  }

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

  /** Like an Android window: it keeps the attributes it was given even when the window manager refuses them. */
  private class FakeWindow {
    val untouched = WindowBlur(flags = 0, dim = 0.5f, radius = 0)
    var attributes = untouched
    var shown = untouched
    var refuses = false
    var refusesListener = false
    var refusesRecentsColor = false
    var recentsColor: Int? = null
    val listeners = mutableListOf<BackdropSpec>()
    var committed: BackdropSpec? = null

    /** The step of TakuAgentModule.showBackdrop, from the backdrop now committed to [next]. */
    fun show(next: BackdropSpec) {
      val previous = committed
      val before = attributes
      commitAfterChange(
        follow = {
          if (refusesListener) throw IllegalStateException("listener refused")
          listeners += next
        },
        change = {
          changeOrPutBack(
            before = attributes,
            after = WindowBlur(flags = 6, dim = 0.01f, radius = blurRadiusPx(next.sigmaDp, 2.625f)),
            change = {
              attributes = it
              if (refuses) throw IllegalArgumentException("window refused")
              shown = it
            },
            putBack = { attributes = it },
          )
        },
        changeBack = {
          attributes = before
          shown = before
        },
        recolorRecents = {
          if (refusesRecentsColor) throw SecurityException("task description refused")
          recentsColor = next.fallback
        },
        unfollow = { listeners -= next },
        commit = { committed = next },
      )
      previous?.let { listeners -= it }
    }

    fun actionFor(next: BackdropSpec) = decideBackdropTransition(
      previousSpec = committed,
      previousAttachedToTarget = committed != null,
      previousAttachedAnywhere = committed != null,
      nextSpec = next,
      hasTargetActivity = true,
      supportsCrossWindowBlur = true,
    )
  }

  @Test fun refusedAttachLeavesNothingBehindAndTheRetryAttaches() {
    val window = FakeWindow().apply { refuses = true }
    assertThrows(IllegalArgumentException::class.java) { window.show(dark) }
    assertEquals(null, window.committed)
    assertEquals(emptyList<BackdropSpec>(), window.listeners)
    // Otherwise the retry would take the refused blur for the window's originals.
    assertEquals(window.untouched, window.attributes)

    window.refuses = false
    assertEquals(BackdropAction.ATTACH, window.actionFor(dark))
    window.show(dark)
    assertEquals(BackdropAction.NOOP, window.actionFor(dark))
    assertEquals(listOf(dark), window.listeners)
    assertEquals(54, window.shown.radius)
  }

  @Test fun refusedRetintKeepsThePreviousBackdropAndTheRetryRetints() {
    val window = FakeWindow().apply { show(dark) }
    val before = window.attributes
    window.refuses = true
    assertThrows(IllegalArgumentException::class.java) { window.show(light) }
    assertEquals(dark, window.committed)
    assertEquals(listOf(dark), window.listeners)
    assertEquals(before, window.attributes)

    window.refuses = false
    assertEquals(BackdropAction.RETINT, window.actionFor(light))
    window.show(light)
    assertEquals(BackdropAction.NOOP, window.actionFor(light))
    assertEquals(listOf(light), window.listeners)
  }

  @Test fun refusedRecentsColorOnAttachTakesTheBlurBackAndTheRetryAttaches() {
    val window = FakeWindow().apply { refusesRecentsColor = true }
    assertThrows(SecurityException::class.java) { window.show(dark) }
    assertEquals(null, window.committed)
    assertEquals(emptyList<BackdropSpec>(), window.listeners)
    assertEquals(window.untouched, window.attributes)
    assertEquals(window.untouched, window.shown)

    window.refusesRecentsColor = false
    assertEquals(BackdropAction.ATTACH, window.actionFor(dark))
    window.show(dark)
    assertEquals(BackdropAction.NOOP, window.actionFor(dark))
    assertEquals(listOf(dark), window.listeners)
    assertEquals(dark.fallback, window.recentsColor)
  }

  @Test fun refusedRecentsColorOnRetintKeepsThePreviousBackdropAndTheRetryRetints() {
    val window = FakeWindow().apply { show(dark) }
    val before = window.shown
    window.refusesRecentsColor = true
    assertThrows(SecurityException::class.java) { window.show(light) }
    assertEquals(dark, window.committed)
    assertEquals(listOf(dark), window.listeners)
    assertEquals(before, window.attributes)
    assertEquals(before, window.shown)

    window.refusesRecentsColor = false
    assertEquals(BackdropAction.RETINT, window.actionFor(light))
    window.show(light)
    assertEquals(BackdropAction.NOOP, window.actionFor(light))
    assertEquals(listOf(light), window.listeners)
    assertEquals(light.fallback, window.recentsColor)
  }

  @Test fun refusedListenerLeavesTheWindowUntouched() {
    val window = FakeWindow().apply { refusesListener = true }
    assertThrows(IllegalStateException::class.java) { window.show(dark) }
    assertEquals(null, window.committed)
    assertEquals(window.untouched, window.attributes)
    assertEquals(BackdropAction.ATTACH, window.actionFor(dark))
  }
}
