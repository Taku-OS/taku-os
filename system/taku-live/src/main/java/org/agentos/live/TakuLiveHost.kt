package org.agentos.live

import android.app.Application
import android.content.Context
import android.util.Log
import org.agentos.live.handoff.HandoffJournal
import org.agentos.live.auth.ChatGptAccountStore
import org.agentos.live.data.TakuLiveSettings
import org.agentos.live.log.SessionLogFiles
import org.agentos.live.service.TakuLiveService
import org.agentos.live.service.TakuLiveServiceHost
import org.agentos.live.service.NotificationSnapshot
import org.agentos.live.skydive.ScreenWebRtcFactory
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

// One lazy host inside TakuAgent. State queries must not create an account store.
internal class TakuLiveHost private constructor(private val context: Application) : TakuLiveServiceHost {
    companion object {
        var current: TakuLiveHost? = null
            private set

        @Synchronized
        fun get(context: Context): TakuLiveHost =
            current ?: TakuLiveHost(context.applicationContext as Application).also { current = it }

        /** Reading them needs no host. */
        fun logs(context: Context) =
            SessionLogFiles(File(context.filesDir, SessionLogFiles.DIRECTORY)) { Log.w("TakuLive", "log: cannot write, ${it.javaClass.simpleName}") }
    }

    init {
        // Before anything can pair: every link, transfer and refusal from here on reaches the file and logcat.
        HandoffJournal.device.attach(File(context.filesDir, SessionLogFiles.DIRECTORY), { Log.i("TakuHandoff", it) })
    }

    /** Set while the panel is on screen: starts a session the way its own button does. */
    var panelStart: (() -> Unit)? = null
    val panelVisible get() = panelStart != null

    /** Set while the panel is on screen: sends it to the back, after which sharing begins. */
    var panelLeave: (() -> Unit)? = null

    /** Null while sharing is paused, otherwise the time of the last explicit resume. */
    val backgroundSince = MutableStateFlow<Long?>(null)

    val settings by lazy { TakuLiveSettings(context) }
    val accountStore by lazy { ChatGptAccountStore(context) }
    val webRtcFactory by lazy { ScreenWebRtcFactory(context) }
    val logs by lazy { logs(context) }

    val controller: TakuLiveController by lazy {
        TakuLiveController(
            app = context,
            settings = settings,
            accountStore = accountStore,
            webRtcFactory = webRtcFactory,
            logs = logs,
            backgroundSince = backgroundSince,
        )
    }

    init {
        TakuLiveService.ensureChannel(context)
    }

    override fun isSessionActive(): Boolean = controller.isSessionActive()

    override fun wantsMicrophone(): Boolean = controller.wantsMicrophone()

    override fun notificationSnapshot(): NotificationSnapshot = controller.notificationSnapshot()

    override fun onEndFromNotification() = controller.endSession()

    override fun onToggleMuteFromNotification() = controller.toggleMute()

    override fun onServiceStoppedUnexpectedly(reason: String) = controller.interruptSession(reason)
}
