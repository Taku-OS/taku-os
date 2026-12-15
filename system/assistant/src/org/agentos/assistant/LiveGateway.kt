package org.agentos.assistant

import java.io.IOException
import org.agentos.lab.SensitiveAppPolicy
import org.json.JSONObject

/**
 * Live Talk's rules in the Agent gateway: what its reads may return while the phone is locked, and
 * the order in which `live/sendMessage` stores the shared screen. The provider supplies the device
 * state; nothing here touches Android, so the rules run as host tests.
 */
internal object LiveGateway {
    const val UNLOCK_REQUIRED = "UNLOCK_REQUIRED"
    const val SCREENSHOT_UNAVAILABLE = "SCREENSHOT_UNAVAILABLE"

    /** Live task snapshot fields that carry the task's content (result and progress text) rather than its state. */
    private val CONTENT = arrayOf("progress", "reply", "replyTruncated")

    /** Taku Audio's settings read, as any trusted app makes it; `live.allowLockedReads` is the switch. */
    const val AUDIO_SETTINGS = "content://org.agentos.audio.open-access"

    /**
     * Whether Live Talk may read task results, progress and chat history now. Unlocked: always.
     * Locked: only while Taku Audio's `live.allowLockedReads` is true. [settings] runs only when
     * locked and returns null when the read failed. A failed read counts as allowed because the
     * setting defaults to allowed: a phone whose user never turned locked reads off gets the same
     * answer whether or not the read succeeds, and the read can only fail while Taku Audio (which
     * runs Live Talk itself) is unavailable. A value that is present but not a boolean is not allowed.
     */
    fun lockedReadsAllowed(locked: Boolean, settings: () -> JSONObject?): Boolean {
        if (!locked) return true
        val snapshot = settings() ?: return true
        val value = snapshot.optJSONObject("live")?.opt("allowLockedReads") ?: return true
        return value == true
    }

    /** A live task snapshot without its content: state, ownership and step count only. */
    fun stateOnly(snapshot: JSONObject): JSONObject {
        for (key in CONTENT) snapshot.remove(key)
        return snapshot.put("unlockRequired", true)
    }

    /**
     * Live Talk may attach the shared screen only while assistant screenshots are on, the device is
     * unlocked and interactive, and the app on screen is known, not a sensitive app and not blocked
     * for workspaces. A failed foreground or policy lookup refuses.
     */
    fun screenshotAllowed(
        screenshotsEnabled: Boolean,
        keyguardLocked: Boolean?,
        interactive: Boolean?,
        foreground: () -> String,
        workspaceBlocked: (String) -> Boolean,
    ): Boolean = screenshotsEnabled && keyguardLocked == false && interactive == true &&
        runCatching { SensitiveAppPolicy.allowsLiveScreenshot(foreground()) { workspaceBlocked(it) } }.getOrDefault(false)

    /** The steps of one `live/sendMessage`; [I] is the decoded image. */
    interface ScreenSend<I> {
        fun allowed(): Boolean
        @Throws(Exception::class)
        fun decode(): I
        fun recycle(image: I)
        /** The ordinary durable `sendMessage`; [store] runs inside its preflight, after the reservation. */
        @Throws(Exception::class)
        fun submit(store: AgentGatewaySubmissions.Preflight): JSONObject
        @Throws(Exception::class)
        fun store(image: I)
        fun discard()
        fun settle(receipt: JSONObject)
    }

    /**
     * Checks, decodes, then reserves the request and only then writes its screenshot. A refusal
     * before the reservation is an error with no receipt, so the caller may send the same request
     * as text. Only the call that reserved the request writes `screen-<id>.png`: a concurrent or
     * later replay of the ID gets the existing receipt and never rewrites the file the first call is
     * publishing, nor deletes it. A screenshot this call wrote is removed if the submission fails.
     */
    @Throws(Exception::class)
    fun <I> sendScreen(hasScreenshot: Boolean, send: ScreenSend<I>): JSONObject {
        if (!hasScreenshot || !send.allowed()) throw IOException(SCREENSHOT_UNAVAILABLE)
        val image = send.decode()
        var recycled = false
        fun recycle() { if (!recycled) { recycled = true; send.recycle(image) } }
        var stored = false
        val receipt = try {
            if (!send.allowed()) throw IOException(SCREENSHOT_UNAVAILABLE)
            send.submit {
                try { send.store(image) } finally { recycle() }
                stored = true
            }
        } catch (failure: Exception) {
            if (stored) send.discard()
            throw failure
        } finally { recycle() }
        send.settle(receipt)
        return receipt
    }
}
