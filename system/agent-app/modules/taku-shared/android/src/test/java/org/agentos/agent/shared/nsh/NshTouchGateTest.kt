package org.agentos.agent.shared.nsh

import android.view.MotionEvent
import org.agentos.genui.UserActivation
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class NshTouchGateTest {
  private var time = 10_000L
  private val gate = NshTouchGate(SLOP) { time }

  private fun touch(action: Int, x: Float = 50f) = MotionEvent.obtain(time, time, action, x, 50f, 0).let { gate.onTouch(it); it.recycle() }
  private fun tap() {
    touch(MotionEvent.ACTION_DOWN)
    touch(MotionEvent.ACTION_UP)
  }

  @Test fun anActionWithoutATouchIsRefused() = assertFalse(gate.admit(null))

  @Test fun aFingerThatIsOnlyDownAdmitsNothing() {
    touch(MotionEvent.ACTION_DOWN)
    assertFalse(gate.admit(null))
  }

  @Test fun aCompletedTapAdmitsOneAction() {
    tap()
    assertTrue(gate.admit(null))
    assertFalse("the tap was used up", gate.admit(null))
  }

  @Test fun aSwipeIsNotATapWhereverItEnds() {
    touch(MotionEvent.ACTION_DOWN)
    touch(MotionEvent.ACTION_MOVE, 50f + SLOP + 1)
    touch(MotionEvent.ACTION_MOVE)
    touch(MotionEvent.ACTION_UP)
    assertFalse(gate.admit(null))
    touch(MotionEvent.ACTION_DOWN)
    touch(MotionEvent.ACTION_UP, 50f + SLOP + 1)
    assertFalse(gate.admit(null))
  }

  @Test fun aSwipeBatchedIntoOneMoveIsStillASwipe() {
    touch(MotionEvent.ACTION_DOWN)
    val move = MotionEvent.obtain(time, time, MotionEvent.ACTION_MOVE, 50f + SLOP + 1, 50f, 0)
    move.addBatch(time + 8, 50f, 50f, 1f, 1f, 0)
    gate.onTouch(move)
    touch(MotionEvent.ACTION_UP)
    assertFalse(gate.admit(null))
  }

  @Test fun aTremorWithinTheSlopIsATap() {
    touch(MotionEvent.ACTION_DOWN)
    touch(MotionEvent.ACTION_MOVE, 50f + SLOP)
    touch(MotionEvent.ACTION_UP)
    assertTrue(gate.admit(null))
  }

  @Test fun aSecondFingerOrACancelledGestureIsNotATap() {
    for (interruption in listOf(MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL)) {
      touch(MotionEvent.ACTION_DOWN)
      touch(interruption)
      touch(MotionEvent.ACTION_UP)
      assertFalse(gate.admit(null))
    }
  }

  @Test fun aGestureHandedToTheCardAdmitsNothingByItself() {
    touch(MotionEvent.ACTION_DOWN)
    gate.onHandedOver()
    touch(MotionEvent.ACTION_CANCEL)
    assertFalse(gate.admit(null))
    touch(MotionEvent.ACTION_UP)
    assertFalse(gate.admit(null))
  }

  @Test fun theCardsProofAdmitsOneActionAndIsNotAcceptedAgain() {
    val proof = UserActivation(number = 2, at = time)
    assertTrue(gate.admit(proof))
    assertFalse("used", gate.admit(proof))
    assertFalse("older than a used one", gate.admit(UserActivation(number = 1, at = time)))
    assertTrue(gate.admit(UserActivation(number = 3, at = time)))
  }

  @Test fun anOldTapOrProofIsRefused() {
    tap()
    val proof = UserActivation(number = 1, at = time)
    time += UserActivation.WINDOW_MS + 1
    assertFalse(gate.admit(proof))
    assertFalse(gate.admit(null))
    assertFalse("from the future", gate.admit(UserActivation(number = 2, at = time + 1)))
  }

  private companion object {
    const val SLOP = 8
  }
}
