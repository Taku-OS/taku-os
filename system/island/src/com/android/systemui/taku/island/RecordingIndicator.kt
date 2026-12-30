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
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Button

/** Safety control independent of island ranking, shade visibility and lock-screen previews.
 * A per-capture Messenger can acknowledge visibility, stop, or interrupt. It cannot open an
 * activity or unlock the device. Losing SystemUI also expires the lease in the recorder. */
internal class RecordingIndicator(
    private val context: Context,
    private val handler: Handler,
    private val collect: (MotionEvent) -> Unit,
    private val falseTap: () -> Boolean,
) {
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
                send(3)
                return clear()
            }
            starting = notice.extras.getBoolean("taku.mic.starting")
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
        val type = WindowManager.LayoutParams.TYPE_STATUS_BAR_ADDITIONAL
        val window = context.createWindowContext(context.display, type, null)
        val wm = window.getSystemService(WindowManager::class.java)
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
            setOnTouchListener { _, event -> collect(event); false }
            setOnClickListener {
                if (control == session && !stopping && !falseTap()) {
                    stopping = true
                    text = stoppingLabel
                    send(2)
                }
            }
        }
        val params = WindowManager.LayoutParams(-2, -2, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.END
            x = (8 * density).toInt()
            y = (8 * density).toInt()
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
        params.x = ((8 + next % 3 * 4) * density).toInt()
        params.y = ((8 + next / 3 * 4) * density).toInt()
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
                    send(3)
                    return clear()
                }
                if (view.isAttachedToWindow && view.isShown) {
                    position(view)
                    send(1)
                }
                if (button === view) handler.postDelayed(this, 1000)
            } catch (_: Exception) { clear() }
        }
    }

    private fun clear() {
        handler.removeCallbacks(renew)
        control = null
        button?.let { runCatching { manager?.removeViewImmediate(it) } }
        layout = null
        position = -1
        stopping = false
        button = null
        manager = null
    }
}
