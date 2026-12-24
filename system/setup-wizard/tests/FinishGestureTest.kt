// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import kotlin.math.abs

internal fun testFinishGesture() {
    val drag = FinishDrag(2f, gestures = true)
    check(!drag.release())
    drag.begin(4, 10f, 800f)
    check(!drag.acceptsWheel(0f, 32f, false))
    check(drag.move(4, 22f, 788f) && !drag.moved)
    check(drag.move(4, 23f, 800f) && drag.moved)
    check(drag.move(4, 10f, 800f) && drag.moved)
    check(!drag.release())

    drag.begin(0, 200f, 1000f)
    check(!drag.moved)
    check(drag.move(0, 200f, 912f) && drag.moved)
    check(abs(drag.translationY + 54.56f) < .001f && abs(drag.alpha - .870588f) < .00001f)
    check(!drag.release()) // The threshold is strictly greater than 44dp.
    drag.begin(0, 200f, 1000f)
    drag.move(0, 690f, 300f)
    check(abs(drag.translationY + 297.6f) < .001f && abs(drag.alpha - (1f - 240f / 340f)) < .00001f)
    check(drag.release() && !drag.release()) // The full vertical distance is used when judging direction.

    drag.begin(0, 0f, 800f)
    drag.move(0, -140f, 670f)
    check(!drag.release())
    drag.begin(0, 0f, 800f)
    drag.move(0, 0f, 820f)
    check(drag.translationY == 0f && drag.alpha == 1f && !drag.release())
    drag.begin(2, 0f, 800f)
    drag.move(2, 0f, 550f)
    drag.cancel()
    check(!drag.move(2, 0f, 400f) && !drag.release())
    drag.begin(1, 0f, 800f)
    check(!drag.move(2, 0f, 200f) && !drag.release())

    check(!drag.acceptsWheel(0f, 16f, false))
    check(!drag.acceptsWheel(0f, 18f, true))
    check(!drag.acceptsWheel(-18f, 18f, false))
    check(!drag.acceptsWheel(0f, -18f, false))
    check(drag.acceptsWheel(-15f, 18f, false))

    val buttons = FinishDrag(1f, gestures = false)
    buttons.begin(0, 300f, 800f)
    buttons.move(0, 300f, 80f)
    check(buttons.moved && buttons.translationY == 0f && buttons.alpha == 1f)
    check(!buttons.release() && !buttons.acceptsWheel(0f, 32f, false))
}
