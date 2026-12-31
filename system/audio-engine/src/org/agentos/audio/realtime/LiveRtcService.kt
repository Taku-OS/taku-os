// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio.realtime

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SharedMemory
import android.util.Log
import org.agentos.audio.realtime.LiveRtcProtocol.data

/**
 * Hosts the native peer in `:live_rtc`, so that a native crash ends one call and nothing else. Bound
 * only by this app; it records nothing, plays nothing, holds no account and never runs in the foreground.
 */
class LiveRtcService : Service() {
    private var peer: RtcPeer? = null
    private val endpoint by lazy { Messenger(Handler(rtc.looper) { receive(it); true }) }

    override fun onBind(intent: Intent): IBinder = endpoint.binder

    override fun onDestroy() {
        Handler(rtc.looper).post { closePeer() }
        super.onDestroy()
    }

    private fun receive(message: Message) {
        val body = message.data.apply { classLoader = LiveRtcService::class.java.classLoader }
        when(message.what) {
            LiveRtcProtocol.PREPARE -> prepare(message)
            LiveRtcProtocol.CREATE_OFFER -> peer?.createOffer(body.getLong(LiveRtcProtocol.DEADLINE_MS))
            LiveRtcProtocol.SET_ANSWER -> peer?.setAnswer(body.getString(LiveRtcProtocol.SDP)!!)
            LiveRtcProtocol.SEND -> peer?.send(body.data())
            LiveRtcProtocol.FRAME -> peer?.publish(body)
            LiveRtcProtocol.SAMPLE_STATS -> peer?.sampleStats()
            LiveRtcProtocol.CLOSE -> closePeer()
        }
    }

    private fun prepare(message: Message) {
        val reply = PeerReply(message.replyTo)
        reply.send(LiveRtcProtocol.PID, Process.myPid())
        if(peer != null) return reply.failed(CloseReason.WORKER_UNAVAILABLE, "a peer is already open")
        val spec = PeerSpec.fromJson(message.data.getString(LiveRtcProtocol.SPEC)!!)
        val memory = message.data.getParcelable(LiveRtcProtocol.MEMORY, SharedMemory::class.java)!!
        val media = SharedMedia(memory.mapReadWrite(), spec.audio.sampleRate)
        memory.close()
        val next = RtcPeer(applicationContext, Handler(rtc.looper), spec, media, reply)
        peer = next
        try {
            next.open()
        } catch (error: Throwable) {
            // Includes LinkageError: a library that cannot load is an answer, not a crash loop.
            Log.e("LiveRtc", "peer could not open", error)
            closePeer()
            reply.failed(CloseReason.WORKER_UNAVAILABLE, error.toString())
        }
    }

    private fun closePeer() { peer?.close(); peer = null }

    private companion object {
        /** One thread per process creates, uses and disposes every native object, across service instances. */
        val rtc by lazy { HandlerThread("live-rtc").apply { start() } }
    }
}
