package com.android.systemui.settings

class UserTracker {
    var userId = 0
    interface Callback { fun onUserChanged(newUser: Int, userContext: android.content.Context) }
    lateinit var listener: Callback
    fun addCallback(callback: Callback, executor: java.util.concurrent.Executor) { listener = callback }
}
