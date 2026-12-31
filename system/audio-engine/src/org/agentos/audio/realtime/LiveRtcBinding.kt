// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio.realtime

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.os.SharedMemory
import android.util.Log
import org.agentos.audio.realtime.LiveRtcProtocol.data
import org.agentos.audio.realtime.LiveRtcProtocol.message
import org.agentos.audio.realtime.LiveRtcProtocol.putData
import org.agentos.audio.realtime.LiveRtcProtocol.stats

/**
 * Binds one peer to the `:live_rtc` process. The process has no life of its own: it runs while bound,
 * and its death ends the peer instead of being restarted behind the session's back.
 */
internal class LiveRtcBinding private constructor(
    private val context: Context,
    private val memory: SharedMemory,
    private val events: PeerWorkerEvents,
) : PeerWorker {
    private val main = Handler(Looper.getMainLooper())
    private val replies = Messenger(Handler(Looper.getMainLooper()) { receive(it); true })
    private val lock = Any()
    private var service: Messenger? = null
    private var pid = 0
    private var released = false
    /** Requests made before the process answered, in order. */
    private val waiting = mutableListOf<Message>()
    private val death = IBinder.DeathRecipient { main.post { events.onFailed(CloseReason.WORKER_DIED, null) } }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            try {
                binder.linkToDeath(death, 0)
                synchronized(lock) {
                    if(released) return
                    service = Messenger(binder)
                    waiting.forEach(::deliver)
                    waiting.clear()
                }
            } catch (_: RemoteException) {
                events.onFailed(CloseReason.WORKER_DIED, "died while connecting")
            }
        }
        // linkToDeath reports the same death; whichever arrives first ends the peer.
        override fun onServiceDisconnected(name: ComponentName) = events.onFailed(CloseReason.WORKER_DIED, null)
        override fun onBindingDied(name: ComponentName) = events.onFailed(CloseReason.WORKER_DIED, "binding died")
        override fun onNullBinding(name: ComponentName) = events.onFailed(CloseReason.WORKER_UNAVAILABLE, "no binding")
    }

    override fun prepare(spec: PeerSpec, media: SharedMedia) {
        request(message(LiveRtcProtocol.PREPARE) {
            putString(LiveRtcProtocol.SPEC, spec.toJson())
            putParcelable(LiveRtcProtocol.MEMORY, memory)
        })
        val bound = runCatching { context.bindService(Intent(context, LiveRtcService::class.java), connection, Context.BIND_AUTO_CREATE) }
        if(bound.getOrNull() != true) main.post { events.onFailed(CloseReason.WORKER_UNAVAILABLE, bound.exceptionOrNull()?.javaClass?.simpleName) }
    }

    override fun createOffer(deadlineMs: Long) = request(message(LiveRtcProtocol.CREATE_OFFER) { putLong(LiveRtcProtocol.DEADLINE_MS, deadlineMs) })
    override fun setAnswer(sdp: String) = request(message(LiveRtcProtocol.SET_ANSWER) { putString(LiveRtcProtocol.SDP, sdp) })
    override fun send(message: DataFrame) = request(message(LiveRtcProtocol.SEND) { putData(message) })
    override fun sampleStats() = request(message(LiveRtcProtocol.SAMPLE_STATS))
    override fun publish(frame: FrameHandle) = request(message(LiveRtcProtocol.FRAME) {
        putLong(LiveRtcProtocol.ID, frame.id); putLong(LiveRtcProtocol.EPOCH, frame.epoch)
        putInt(LiveRtcProtocol.WIDTH, frame.width); putInt(LiveRtcProtocol.HEIGHT, frame.height)
        putInt(LiveRtcProtocol.ROTATION, frame.rotation); putLong(LiveRtcProtocol.CAPTURED_AT_NS, frame.capturedAtNs)
        putParcelable(LiveRtcProtocol.MEMORY, frame.pixels as SharedMemory)
    })

    override fun release() {
        synchronized(lock) {
            released = true
            waiting.clear()
            service?.let {
                deliver(message(LiveRtcProtocol.CLOSE))
                it.binder.unlinkToDeath(death, 0)
            }
            service = null
        }
        // Not bound when the bind itself was refused. The mapping stays valid until it is collected.
        runCatching { context.unbindService(connection) }
        memory.close()
    }

    override fun kill() {
        val target = synchronized(lock) { pid }
        if(target > 0 && target != Process.myPid()) Process.killProcess(target)
    }

    private fun request(message: Message) = synchronized(lock) {
        when {
            released -> Unit
            service == null -> waiting += message
            else -> deliver(message)
        }
    }

    /** A dead process is reported by [death]; a message lost with it needs no second report. */
    private fun deliver(message: Message) {
        message.replyTo = replies
        try { service?.send(message) } catch (error: RemoteException) { Log.w("LiveRtc", "worker gone ${error.javaClass.simpleName}") }
    }

    private fun receive(message: Message) {
        val body = message.data.apply { classLoader = LiveRtcBinding::class.java.classLoader }
        when(message.what) {
            LiveRtcProtocol.PID -> synchronized(lock) { pid = message.arg1 }
            LiveRtcProtocol.LOCAL_OFFER -> events.onLocalOffer(body.getString(LiveRtcProtocol.SDP)!!)
            LiveRtcProtocol.ICE_STATE -> events.onIceState(IceState.valueOf(body.getString(LiveRtcProtocol.STATE)!!))
            LiveRtcProtocol.CHANNEL_OPEN -> events.onChannelOpen()
            LiveRtcProtocol.DATA -> events.onData(body.data())
            LiveRtcProtocol.DATA_SENT -> events.onDataSent(message.arg1)
            LiveRtcProtocol.FRAME_RELEASED -> events.onFrameReleased(body.getLong(LiveRtcProtocol.ID))
            LiveRtcProtocol.STATS -> events.onStats(body.stats())
            LiveRtcProtocol.AUDIO_STARVED -> events.onAudioStarved(message.arg1.toLong())
            LiveRtcProtocol.FAILED -> events.onFailed(CloseReason.valueOf(body.getString(LiveRtcProtocol.REASON)!!), body.getString(LiveRtcProtocol.DETAIL))
        }
    }

    companion object {
        /** A peer in its own process, reporting on the main thread. */
        fun transport(context: Context, sampleRate: Int = 16_000): WebRtcPeerTransport {
            val memory = SharedMemory.create("live-rtc-media", SharedMedia.bytes(sampleRate))
            val media = SharedMedia(memory.mapReadWrite(), sampleRate)
            val main = Handler(Looper.getMainLooper())
            return IsolatedPeerTransport(media, { LiveRtcBinding(context.applicationContext, memory, it) }, { delay, task -> main.postDelayed(task, delay) })
        }
    }
}
