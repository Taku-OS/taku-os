package com.android.systemui.taku.lockscreen

import android.app.PendingIntent
import android.content.Context
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.RemoteViews
import java.lang.reflect.Proxy

/**
 * Inflates an app's own expanded notification layout (`setCustomBigContentView`) inside a lock-screen
 * card, as SystemUI does in the shade. Taps on the app's views do not start the app's intent directly
 * (behind the lock screen); they go to [onIntent], which runs them through the card's own path
 * (dismiss the lock screen, then launch).
 *
 * `RemoteViews.apply(Context, ViewGroup, InteractionHandler)` is platform API that the public SDK
 * hides; it is reached by reflection so this source also compiles against the SDK. Without it the
 * layout is applied with the public `apply`, whose taps start the intent themselves.
 */
object TakuRemoteViews {
    private const val TAG = "TakuRemoteViews"

    fun inflate(remoteViews: RemoteViews, context: Context, parent: ViewGroup, onIntent: (PendingIntent) -> Unit): View? =
        try {
            val handlerType = Class.forName("android.widget.RemoteViews\$InteractionHandler")
            val handler = Proxy.newProxyInstance(handlerType.classLoader, arrayOf(handlerType)) { proxy, method, args ->
                when (method.name) {
                    "onInteraction" -> {
                        (args?.getOrNull(1) as? PendingIntent)?.let(onIntent)
                        true
                    }
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.getOrNull(0)
                    "toString" -> "TakuRemoteViewsHandler"
                    else -> null
                }
            }
            RemoteViews::class.java
                .getMethod("apply", Context::class.java, ViewGroup::class.java, handlerType)
                .invoke(remoteViews, context, parent, handler) as View
        } catch (error: ReflectiveOperationException) {
            Log.w(TAG, "No interaction handler; using the public apply", error)
            applyPublic(remoteViews, context, parent)
        } catch (error: RuntimeException) {
            Log.w(TAG, "The app's expanded layout could not be inflated", error)
            null
        }

    private fun applyPublic(remoteViews: RemoteViews, context: Context, parent: ViewGroup): View? =
        try {
            remoteViews.apply(context, parent)
        } catch (error: RuntimeException) {
            Log.w(TAG, "The app's expanded layout could not be inflated", error)
            null
        }
}
