package org.agentos.agent.shared.nsh

import android.os.SystemClock
import android.view.MotionEvent
import org.agentos.genui.TapRecognizer
import org.agentos.genui.UserActivation

/**
 * Decides whether the script of one mounted card may run an action now, the way a browser's
 * transient activation does: only just after the user activated the card, once per activation.
 *
 * A finger going down proves nothing yet, it may become a swipe. A gesture this window keeps counts
 * once it completes a tap here. A gesture handed to the card's own window ends here with the finger
 * still down, so only that window can tell, and its proof comes with the action request.
 */
internal class NshTouchGate(touchSlopPx: Int, private val now: () -> Long = SystemClock::uptimeMillis) {
  private val taps = TapRecognizer(touchSlopPx)
  private var tappedAt: Long? = null
  private var lastFromCard = 0L

  fun onTouch(event: MotionEvent) {
    if (taps.onTouch(event)) tappedAt = now()
  }

  fun onHandedOver() = taps.reset()

  /** Whether an action may run now; a true answer uses up what admitted it. [fromCard] came with the request. */
  fun admit(fromCard: UserActivation?): Boolean {
    if (fromCard != null && fromCard.number > lastFromCard && fromCard.isRecent(now())) {
      lastFromCard = fromCard.number
      return true
    }
    val tapped = tappedAt ?: return false
    tappedAt = null
    return now() - tapped <= UserActivation.WINDOW_MS
  }
}
