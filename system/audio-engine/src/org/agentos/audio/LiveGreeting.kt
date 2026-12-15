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
 */
internal class LiveOpening(private val capture: WakeCapture?, private val greet: Boolean) {
    sealed interface Action {
        class Preroll(val pcm: ByteArray) : Action
        object Greet : Action
        object None : Action
    }
    private var taken = false

    /** The wake listener may still be recording this call's first words; the driver plays no dialing pulse over them. */
    val waitingForWake: Boolean get() = !taken && capture != null

    /**
     * Once, right before the driver starts its own microphone: ends the wake capture and decides. Speech
     * after the keyword becomes the first user audio; otherwise the model greets when asked to.
     */
    fun take(): Action {
        if (taken) return Action.None
        taken = true
        val audio = capture?.finish()
        return when {
            audio != null && audio.speech -> Action.Preroll(audio.pcm)
            greet -> Action.Greet
            else -> Action.None
        }
    }

    /** The session ended before its first ready: the capture is dropped unused. */
    fun discard() {
        if (taken) return
        taken = true
        capture?.drop()
    }

    companion object {
        /** Claims the request's wake capture at open (on the engine's main thread, before the session counts as running). */
        fun of(request: AudioRequest, now: Long): LiveOpening =
            LiveOpening(WakeCaptures.claim(request.wake, now), request.greet || request.wake != null)
    }
}
