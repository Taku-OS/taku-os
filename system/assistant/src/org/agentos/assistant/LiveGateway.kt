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
     * Locked, as Live Talk and Taku Audio define it: the keyguard is locked or the screen is off. An
     * unknown state (a missing system service) counts as locked.
     */
    fun locked(keyguardLocked: Boolean?, interactive: Boolean?): Boolean = keyguardLocked != false || interactive != true

    /**
     * The published `live.allowLockedReads` of a Taku Audio settings snapshot: allowed only when it is
     * `true`. Taku Audio always publishes a boolean (on unless the user turned it off), so a missing
     * snapshot, key or boolean means the read failed or the data is damaged, and the privacy switch
     * then refuses. Taku Agent reads the same field with the same rule.
     */
    fun lockedReadsAllowed(snapshot: JSONObject?): Boolean = snapshot?.optJSONObject("live")?.opt("allowLockedReads") == true

    /**
     * Whether Live Talk may read task results, progress and chat history now. Unlocked: always, with no
     * settings read. Locked: per [lockedReadsAllowed], read through [settings] (a cross-process call)
     * at most once per [ttlMs] while the phone stays locked; unlocking forgets it, so the next lock reads
     * it again. A failed read is not kept, and refuses.
     */
    class LockedReads(private val clock: () -> Long, private val ttlMs: Long = 10_000L, private val settings: () -> JSONObject?) {
        private class Known(val at: Long, val allowed: Boolean)
        @Volatile private var known: Known? = null

        fun allowed(locked: Boolean): Boolean {
            if (!locked) { known = null; return true }
            val now = clock()
            known?.let { if (now - it.at in 0 until ttlMs) return it.allowed }
            val snapshot = settings()
            val allowed = lockedReadsAllowed(snapshot)
            known = if (snapshot == null) null else Known(now, allowed)
            return allowed
        }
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
        /** The reserved request goes on as text: its screenshot could not be written. */
        fun withoutScreen()
        fun settle(receipt: JSONObject)
    }

    /**
     * Checks, decodes, then reserves the request and only then writes its screenshot. A refusal
     * before the reservation is an error with no receipt, so the caller may send the same request
     * as text. After the reservation the request ID is spent, so a screenshot that cannot be written
     * there never fails it: the request goes on as text under the same ID ([ScreenSend.withoutScreen]).
     * Only the call that reserved the request writes `screen-<id>.png`: a concurrent or later replay
     * of the ID gets the existing receipt and never rewrites the file the first call is publishing,
     * nor deletes it. A screenshot this call wrote is removed if the submission fails.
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
                try {
                    send.store(image)
                    stored = true
                } catch (unsaved: Exception) {
                    // A partly written file is removed; the user's words still go.
                    send.discard()
                    send.withoutScreen()
                } finally { recycle() }
            }
        } catch (failure: Exception) {
            if (stored) send.discard()
            throw failure
        } finally { recycle() }
        send.settle(receipt)
        return receipt
    }
}
