package com.android.systemui.statusbar.policy

class KeyguardStateController {
    var isShowing = false
    var isOccluded = false
    var isPrimaryBouncerShowing = false
    interface Callback {
        fun onKeyguardShowingChanged()
        fun onPrimaryBouncerShowingChanged()
    }
    lateinit var listener: Callback
    fun addCallback(callback: Callback) { listener = callback }
}
