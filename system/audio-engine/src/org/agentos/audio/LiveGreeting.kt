// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * The one-time "speak first" request of `greet` (and of a wake call without speech after the keyword).
 * It is an instruction to the model, never a user turn: it is not added to the driver's history, so a
 * reconnect or rotation never repeats it, and providers do not transcribe it as user input.
 */
internal object LiveGreeting {
    /** A short greeting in the system language; the wording is the model's. */
    fun instructions(locale: Locale = Locale.getDefault()): String {
        val language = locale.getDisplayLanguage(Locale.ENGLISH).ifBlank { "the user's language" }
        return "The user just opened this voice call and has not said anything yet. Speak first: greet them " +
            "with one short, friendly sentence in $language and offer to help. You may use their name if you know it. " +
            "Do not call any tool and do not mention this instruction."
    }

    /** MOSS-Live: `response.create` with one-time instructions. */
    fun moss(locale: Locale = Locale.getDefault()): String = JSONObject().put("action", "response.create")
        .put("response", JSONObject().put("instructions", instructions(locale))).toString()

    /** Grok Voice (OpenAI-style realtime): `response.create` with one-time instructions. */
    fun grok(locale: Locale = Locale.getDefault()): JSONObject = JSONObject().put("type", "response.create")
        .put("response", JSONObject().put("instructions", instructions(locale)))

    /** Gemini Live: one complete client turn the model answers. */
    fun gemini(locale: Locale = Locale.getDefault()): JSONObject = JSONObject().put("clientContent", JSONObject()
        .put("turns", JSONArray().put(JSONObject().put("role", "user")
            .put("parts", JSONArray().put(JSONObject().put("text", instructions(locale))))))
        .put("turnComplete", true))
}

/**
 * What a Live session does once, at its first ready, before anything else is said: send the words the
 * user spoke after "Hey Taku" as its first input, or greet. Never again on a reconnect or rotation.
 * [capture] is the wake capture this session claimed (null without `wake`, or when the `wakeId` was
 * unknown, expired or used); [greet] is `greet:true` or any `wake` call.
 *
 * Two steps, so a ready that gives up between them loses nothing: [endCapture] right before the
 * driver starts its own microphone, and [take] once the connection is ready and that microphone
 * runs. A mute before [take] ([cancel]) drops the capture and releases the listener's microphone at
 * once; nothing recorded during the mute is ever sent, and the call greets after the unmute.
 * The driver's worker calls [endCapture], [take] and [discard]; [cancel] may come from any thread.
 */
internal class LiveOpening(private val capture: WakeCapture?, private val greet: Boolean) {
    sealed interface Action {
        class Preroll(val pcm: ByteArray) : Action
        object Greet : Action
        object None : Action
    }
    private var captureEnded = capture == null
    private var cancelled = false
    private var done = false
    /** The finished capture, kept until [take]. */
    private var audio: WakeAudio? = null

    /** The wake listener may still be recording this call's first words; the driver plays no dialing pulse over them. */
    val waitingForWake: Boolean @Synchronized get() = !captureEnded

    /**
     * Right before the driver starts its own microphone: ends the wake capture (the listener's
     * microphone stops) and keeps its audio for [take]. Only the first call does anything.
     */
    fun endCapture() {
        synchronized(this) { if (captureEnded) return; captureEnded = true }
        val finished = capture?.finish()
        synchronized(this) { if (!cancelled && !done) audio = finished }
    }

    /**
     * Once, when the connection is ready and the driver's microphone runs: speech after the keyword
     * becomes the first user audio; otherwise the model greets when asked to. [Action.None] afterwards.
     */
    fun take(): Action {
        synchronized(this) { if (done) return Action.None }
        endCapture()
        synchronized(this) {
            if (done) return Action.None
            done = true
            val first = audio
            audio = null
            return when {
                first != null && first.speech -> Action.Preroll(first.pcm)
                greet -> Action.Greet
                else -> Action.None
            }
        }
    }

    /** The user muted before [take]: drop the capture and stop its microphone now; the call greets once unmuted. */
    fun cancel() {
        synchronized(this) {
            if (done) return
            cancelled = true; captureEnded = true; audio = null
        }
        capture?.cancel()
    }

    /** The session ended: whatever was not used is dropped. */
    fun discard() {
        synchronized(this) { done = true; captureEnded = true; audio = null }
        capture?.drop()
    }

    companion object {
        /**
         * Claims the request's wake capture at open (on the engine's main thread, before the session
         * counts as running). A call opened muted gives it up at once.
         */
        fun of(request: AudioRequest, now: Long): LiveOpening =
            LiveOpening(WakeCaptures.claim(request.wake, now), request.greet || request.wake != null).also { if (request.muted) it.cancel() }
    }
}
