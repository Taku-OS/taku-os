package org.agentos.assistant

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import org.agentos.lab.ComposerInput
import org.json.JSONObject

/**
 * The latest assistant invocation capture and the single decision of whether a composer message
 * carries it. [reserve] is that decision: a message is sent with the screenshot only when a usable
 * image exists and was saved for it; otherwise it goes as plain text and is never refused for it.
 *
 * Android stays outside ([AssistantInvocationCapture]): decoding, files and timers. [now] is the
 * elapsed-realtime clock, and an image older than [maxAgeMs] is never attached. Every read takes
 * `allowed`, the assistant screenshot policy, and checks it under the same lock as the image it
 * returns, so a capture is never handed out after the policy turned off while the read waited.
 */
internal class InvocationScreenshots<I : Any>(private val maxAgeMs: Long, private val now: () -> Long) {
    data class Invocation<I : Any>(
        val token: String,
        val capturedAt: Long,
        val received: Boolean = false,
        val foreground: String = "Current app",
        val image: I? = null,
        /** The power-key one-shot screenshot; only a submit naming [id] can claim it. */
        val grant: InvocationGrant = InvocationGrant.NONE,
        /** The invoking client's ID for this invocation; a submit naming it may read this capture. */
        val id: String? = null,
    )

    private var invocation: Invocation<I>? = null
    /** An invocation a message was already sent for before its capture arrived: it forfeits the grant. */
    private var forfeited: String? = null

    @Synchronized
    fun clear() { invocation = null }

    /** The held invocation, none once screenshots are not [allowed], its image dropped once older than [maxAgeMs]. */
    @Synchronized
    fun current(allowed: () -> Boolean): Invocation<I>? {
        if (!allowed()) invocation = null
        val current = invocation ?: return null
        if (current.image != null && now() - current.capturedAt > maxAgeMs) invocation = current.copy(image = null)
        return invocation
    }

    /** Starts an invocation captured at [capturedAt]; returns the token its capture is received with. */
    @Synchronized
    fun begin(capturedAt: Long, id: String?, autoScreenshot: Boolean): String {
        if (now() - capturedAt !in 0..RECEIVE_WINDOW_MS) throw IOException("CAPTURE_EXPIRED")
        // A grant needs an invocation ID to be claimed by, and is lost to a message sent first.
        val granted = autoScreenshot && id != null && id != forfeited
        val started = Invocation<I>(UUID.randomUUID().toString(), capturedAt,
            grant = if (granted) InvocationGrant(true) else InvocationGrant.NONE, id = id)
        if (id != null && id == forfeited) forfeited = null
        invocation = started
        return started.token
    }

    /**
     * Receives the capture of the invocation [token] names. A [sensitive] foreground loses the grant;
     * [decode] runs only for one that is not. Returns whether an image is held.
     */
    @Synchronized
    fun receive(token: String, foreground: String, sensitive: Boolean, decode: () -> I?): Boolean {
        val current = invocation
        if (current == null || current.received || token != current.token || now() - current.capturedAt > RECEIVE_WINDOW_MS)
            throw IOException("CAPTURE_EXPIRED")
        invocation = current.copy(received = true)
        val image = if (sensitive) null else decode()
        invocation = current.copy(
            received = true,
            foreground = foreground,
            image = image,
            grant = if (sensitive) InvocationGrant.NONE else current.grant,
        )
        return image != null
    }

    /** Releases the image of the invocation [token] names once it is too old to attach. */
    @Synchronized
    fun expire(token: String) {
        invocation?.takeIf { it.token == token }?.let { invocation = it.copy(image = null) }
    }

    /**
     * Decides whether the message [requestId] carries the invocation screenshot and freezes that in
     * [options] (`includeScreenshot`, as the composer switch set it on entry). It is true only after
     * [save] stored the image for this request; every other outcome sends the message as text:
     * - screenshots not [allowed], no invocation, or its image expired or was never taken
     *   (sensitive app, screenshots off);
     * - with [invocationId] (the overlay's own invocation): any other invocation's capture, or one
     *   not received yet, which also loses that invocation's grant so a quick send never carries
     *   the previous screen; without it, the latest capture only when the switch is on;
     * - a sticker claw [prompt] over WhatsApp ([ComposerInput.omitStickerClawScreenshot]): that
     *   workflow uses authorized sticker files, never the invoking conversation;
     * - [save] failing. A grant claimed by then stays with this request and settles with its
     *   delivery ([settle]), so a text message that was sent still spends it.
     *
     * Returns whether the screenshot it attached rides on the power-key grant this request claimed;
     * false for one only the composer switch asked for, or for none.
     */
    fun reserve(requestId: String, options: JSONObject, invocationId: String?, prompt: String, allowed: () -> Boolean, save: (I) -> Boolean): Boolean {
        val requested = options.optBoolean("includeScreenshot")
        options.put("includeScreenshot", false)
        if (invocationId == null && !requested) return false
        // Claim the grant and take its image together; a concurrent invocation may replace the capture.
        val chosen = synchronized(this) {
            val capture = current(allowed)
            if (invocationId != null && (capture == null || capture.id != invocationId || !capture.received)) {
                if (capture != null && capture.id == invocationId) invocation = capture.copy(grant = InvocationGrant.NONE)
                else forfeited = invocationId
                return false
            }
            val image = capture?.image ?: return false
            val claim = invocationId?.let { capture.grant.claim(requestId) }
            if (!requested && claim == null) return false
            if (claim != null) invocation = capture.copy(grant = claim)
            // After the claim, so an accepted sticker claw request still spends the one-shot grant.
            if (ComposerInput.omitStickerClawScreenshot(capture.foreground, prompt)) return false
            Triple(image, capture.foreground, claim != null)
        }
        if (!save(chosen.first)) return false
        options.put("includeScreenshot", true)
            .put("invocationScreenshot", requestId).put("invocationForeground", chosen.second)
        return chosen.third
    }

    /** Returns a grant [requestId] claimed: that request will not be sent. */
    @Synchronized
    fun release(requestId: String) {
        invocation?.let { invocation = it.copy(grant = it.grant.release(requestId)) }
    }

    /** Settles a grant [requestId] claimed with the delivery [state] of that request. */
    @Synchronized
    fun settle(requestId: String, state: String) {
        invocation?.let { invocation = it.copy(grant = it.grant.settle(requestId, state)) }
    }

    /** Whether the next message from the overlay of the current invocation would carry its screenshot. */
    @Synchronized
    fun grantPending(allowed: () -> Boolean): Boolean = current(allowed)?.let { it.grant.pending && it.received && it.image != null } ?: false

    companion object {
        /** How long after capture an invocation may begin and its capture be received. */
        const val RECEIVE_WINDOW_MS = 10_000L
    }
}

/**
 * A submission's screenshot decision ([InvocationScreenshots.reserve] into [decision]) with the
 * chosen image already written to [staged], made before the composer reservation so that encoding
 * and syncing the image never hold the composer lock. [commit], inside the reservation, freezes the
 * decision into the request and moves the image to [target]; closing drops an image never moved.
 * [granted]: the image rides on the power-key one-shot grant, not on the composer switch.
 */
internal class StagedScreenshot(
    private val decision: JSONObject,
    private val staged: File?,
    private val target: File?,
    private val granted: Boolean,
) : AutoCloseable {
    private var attached: Boolean? = null

    /**
     * Freezes into [options] whether the request carries the screenshot: only once its image is in
     * place. [options] arrive with `includeScreenshot` as the reservation read the composer switch,
     * under the composer lock. The switch may have been turned off while the image was written: a
     * screenshot only the switch asked for is then dropped, its file deleted. A granted one stands.
     */
    fun commit(options: JSONObject) {
        val carried = attached ?: (decision.optBoolean("includeScreenshot") && (granted || options.optBoolean("includeScreenshot"))
            && moved()).also { attached = it }
        options.put("includeScreenshot", carried)
        if (carried) for (key in FROZEN) options.put(key, decision.get(key)) else staged?.delete()
    }

    private fun moved(): Boolean {
        if (staged == null || target == null || !staged.isFile) return false
        return try {
            Files.move(staged.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            true
        } catch (_: Exception) { false }
    }

    override fun close() { staged?.delete() }

    companion object {
        private val FROZEN = arrayOf("invocationScreenshot", "invocationForeground")
        /** For a request that carries no invocation screenshot (a replay, a dining poll send). */
        @JvmField val NONE = StagedScreenshot(JSONObject().put("includeScreenshot", false), null, null, false)
    }
}
