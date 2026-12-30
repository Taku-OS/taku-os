/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island

import android.app.Notification
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.SensorPrivacyManager
import android.media.AudioManager
import android.os.Handler
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserHandle
import android.service.notification.StatusBarNotification
import android.view.Gravity
import android.view.Display
import android.widget.FrameLayout
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.settings.UserTracker
import com.android.systemui.statusbar.policy.KeyguardStateController
import com.android.systemui.statusbar.notification.collection.NotifPipeline
import com.android.systemui.statusbar.notification.collection.NotificationEntry
import com.android.systemui.statusbar.notification.collection.notifcollection.NotifCollectionListener
import javax.inject.Inject
import android.view.WindowManager
import android.widget.Button

/** Safety control independent of island ranking, shade visibility and lock-screen previews.
 * A per-capture Messenger can acknowledge visibility, stop, or interrupt. It cannot open an
 * activity or unlock the device. Losing SystemUI also expires the lease in the recorder. */
@SysUISingleton
class RecordingIndicator @Inject constructor(
    private val context: Context,
    @Main private val handler: Handler,
    private val keyguard: KeyguardStateController,
) {
    // Per-session Messenger protocol shared with RecordingService.indicatorChannel.
    private companion object {
        const val VISIBLE = 1
        const val STOP = 2
        const val INTERRUPT = 3
        const val PANEL_OFF = 4
        const val MOUNTED = 5
        const val UNCONFIRMED = 6
    }

    private val recorder = "org.agentos.recording"
    private val engine = "org.agentos.audio"
    private var control: Messenger? = null
    private var button: Button? = null
    private var manager: WindowManager? = null
    private var starting = true
    private var stopping = false
    private var stoppingLabel = ""
    private var position = -1
    private var layout: WindowManager.LayoutParams? = null

    private var slot: FrameLayout? = null
    private var mounted: FrameLayout? = null
    private var exposure: RecordingExposure? = null
    private var label = ""

    fun bind(pipeline: NotifPipeline, users: UserTracker) {
        fun sync() = refresh(pipeline.getAllNotifs().map { it.sbn }, users.userId)
        pipeline.addCollectionListener(object : NotifCollectionListener {
            private fun changed(entry: NotificationEntry) {
                if (entry.sbn.packageName == recorder || entry.sbn.packageName == engine) sync()
            }
            override fun onEntryAdded(entry: NotificationEntry) = changed(entry)
            override fun onEntryUpdated(entry: NotificationEntry) = changed(entry)
            override fun onEntryRemoved(entry: NotificationEntry, reason: Int) = changed(entry)
        })
        users.addCallback(object : UserTracker.Callback {
            override fun onUserChanged(newUser: Int, userContext: Context) = sync()
        }, context.mainExecutor)
        // A short privacy toggle must revoke consent even between two periodic checks.
        context.getSystemService(SensorPrivacyManager::class.java)
            .addSensorPrivacyListener(SensorPrivacyManager.Sensors.MICROPHONE, context.mainExecutor) { _, blocked ->
                if (blocked && control != null) {
                    send(INTERRUPT)
                    clear()
                }
            }
        keyguard.addCallback(object : KeyguardStateController.Callback {
            override fun onKeyguardShowingChanged() = relocate()
            override fun onPrimaryBouncerShowingChanged() = relocate()
        })
        sync()
    }

    // The lock screen owns this slot. Never place a control underneath the bouncer,
    // expanded shade, or an occluding full-screen call.
    fun keyguardHost(host: FrameLayout, active: Boolean) {
        if (active) slot = host else if (slot === host) slot = null
        relocate()
    }

    private fun target() = slot?.takeIf {
        it.isAttachedToWindow && it.isShown && keyguard.isShowing &&
            !keyguard.isOccluded && !keyguard.isPrimaryBouncerShowing
    }

    private fun relocate() {
        val session = control ?: return
        if (mounted === target() && button != null) return
        try {
            detach()
            attach(session).text = if (stopping) stoppingLabel else label
            handler.post(renew)
        } catch (_: Exception) { clear() }
    }

    private fun trusted(row: StatusBarNotification, user: Int, pkg: String, id: Int, channel: String): Boolean {
        if (row.packageName != pkg || row.opPkg != pkg || row.userId != user || row.id != id ||
            row.tag != null || row.notification.channelId != channel ||
            row.notification.flags and Notification.FLAG_FOREGROUND_SERVICE == 0) return false
        val pm = context.createContextAsUser(UserHandle.of(user), 0).packageManager
        return pm.getPackageUid(pkg, 0) == row.uid &&
            pm.checkSignatures("android", pkg) == PackageManager.SIGNATURE_MATCH
    }

    fun refresh(rows: Collection<StatusBarNotification>, user: Int) {
        try {
            val notice = rows.singleOrNull { trusted(it, user, recorder, 1, "local_mic") }?.notification
            val next = notice?.extras?.getParcelable("taku.mic.control", Messenger::class.java)
            val label = notice?.extras?.getString("taku.mic.label")
            if (next == null || label.isNullOrBlank()) return clear()
            if (control != next) clear()
            control = next
            // Taku Audio promotes Live before opening its mic. Its other playback notices are private.
            if (rows.any { trusted(it, user, engine, 100, "audio-reading") &&
                    it.notification.visibility == Notification.VISIBILITY_PUBLIC }) {
                send(INTERRUPT)
                return clear()
            }
            starting = notice.extras.getBoolean("taku.mic.starting")
            this.label = label
            if (starting && exposure == null) exposure = RecordingExposure().also { it.start() }
            if (!starting) {
                exposure?.close()
                exposure = null
            }
            val view = button ?: attach(next)
            stoppingLabel = notice.extras.getString("taku.mic.stopping") ?: return clear()
            if (!stopping) view.text = label
            handler.removeCallbacks(renew)
            handler.post(renew)
        } catch (_: Exception) {
            clear()
        }
    }

    private fun attach(session: Messenger): Button {
        val host = target()
        // Layer 18, above the shade (17). The normal island window (16) is below it.
        val type = WindowManager.LayoutParams.TYPE_STATUS_BAR_SUB_PANEL
        val window = host?.context ?: context.createWindowContext(context.display, type, null)
        val density = window.resources.displayMetrics.density
        val view = Button(window).apply {
            isAllCaps = false
            minHeight = (48 * density).toInt()
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(0xff941c25.toInt())
                cornerRadius = 24 * density
            }
            val pad = (14 * density).toInt()
            setPadding(pad, 0, pad, 0)
            filterTouchesWhenObscured = true
            setOnClickListener {
                if (button === this && control == session && !stopping) {
                    stopping = true
                    text = stoppingLabel
                    send(STOP)
                }
            }
        }
        if (host != null) {
            host.addView(view)
            mounted = host
            button = view
            return view
        }
        val wm = window.getSystemService(WindowManager::class.java)
        val params = WindowManager.LayoutParams(-2, -2, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = (36 * density).toInt()
            title = "TakuMicStop"
        }
        layout = params
        wm.addView(view, params)
        manager = wm
        button = view
        return view
    }

    private fun send(code: Int) {
        try { control?.send(Message.obtain(null, code)) } catch (_: Exception) { clear() }
    }

    // Do not turn the display on. While dozing, dim and shift the small window once
    // a minute without holding a wake lock. The full touch target moves with the label.
    private fun position(view: Button) {
        val awake = context.getSystemService(PowerManager::class.java).isInteractive
        val next = if (awake) 0 else 1 + (SystemClock.elapsedRealtime() / 60_000 % 9).toInt()
        if (position == next) return
        position = next
        val params = layout ?: return
        val density = context.resources.displayMetrics.density
        params.x = ((next % 3 - (if (awake) 0 else 1)) * 4 * density).toInt()
        params.y = ((36 + next / 3 * 4) * density).toInt()
        params.alpha = if (awake) 1f else 0.6f
        manager?.updateViewLayout(view, params)
    }

    private val renew = object : Runnable {
        override fun run() {
            val view = button ?: return
            try {
                val privacy = context.getSystemService(SensorPrivacyManager::class.java)
                val audio = context.getSystemService(AudioManager::class.java)
                if (privacy.isSensorPrivacyEnabled(SensorPrivacyManager.Sensors.MICROPHONE) ||
                    !starting && audio.activeRecordingConfigurations.any { it.clientPackageName == engine }) {
                    send(INTERRUPT)
                    return clear()
                }
                if (mounted !== target()) return relocate()
                if (view.isAttachedToWindow) position(view)
                val dark = view.display?.state == Display.STATE_OFF
                when {
                    // Revoke an earlier acknowledgment if covered while waiting for the mic.
                    starting -> send(if (!dark && exposure?.visible(view) == true) VISIBLE else UNCONFIRMED)
                    // Neither heartbeat asserts visibility or authorizes opening a mic.
                    dark && view.isAttachedToWindow -> send(PANEL_OFF)
                    view.display != null && RecordingExposure.usable(view) -> send(MOUNTED)
                }
                if (button === view) handler.postDelayed(this, if (starting) 200 else 1000)
            } catch (_: Exception) { clear() }
        }
    }

    private fun clear() {
        control = null
        stopping = false
        exposure?.close()
        exposure = null
        detach()
    }

    private fun detach() {
        handler.removeCallbacks(renew)
        button?.let {
            try {
                mounted?.removeView(it)
                manager?.removeViewImmediate(it)
            } catch (_: IllegalArgumentException) { /* already detached */ }
        }
        mounted = null
        layout = null
        position = -1
        button = null
        manager = null
    }
}
