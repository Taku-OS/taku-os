package org.agentos.lab

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory Secret Scrubber and display-scoped screenshot bounding-box redactor. Guarantees that
 * secrets injected during blind execution can never leak back to the model through tool
 * responses, inspect_ui snapshots, HTTP responses, or observe_background screenshots.
 *
 * A filled value stays on screen after the turn that filled it, so both protections belong to
 * the conversation (thread), not the turn: they last until the thread ends or the runtime
 * restarts. Neither expires on a timer while the value may still be visible, and opening another
 * app or address keeps a screen's masks: a failed or same-app launch, Back, or a frame drawn before
 * the new app leaves the filled screen showing. Masking part of a later app is the safe failure.
 */
object VaultSecretScrubber {
    data class RedactionRect(val x: Int, val y: Int, val width: Int, val height: Int)

    /**
     * One filled secret. A short one (a CVV, a PIN) has no [variants]: matched as a substring it
     * would hit every longer number that contains it, so it is matched only as a whole [token].
     */
    private class TurnEntry(val secretChars: CharArray, val variants: MutableList<String>, var token: Regex? = null) {
        fun zeroize() {
            secretChars.fill('\u0000')
            variants.clear()
            token = null
        }
    }

    private const val REDACTED_TOKEN = "[VAULT_REDACTED]"
    private const val MAX_SECRETS_PER_THREAD = 64
    private const val MAX_MASK_RECTS = 48
    /** Secrets this long or shorter are matched as whole tokens only. */
    private const val SHORT_SECRET_MAX = 3

    /**
     * [raw] standing alone: not preceded or followed by a letter or digit, so a CVV "123" is
     * found in "cvv 123" or "123/" but not inside "41234".
     */
    private fun wholeToken(raw: String): Regex =
        Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(raw) + "(?![\\p{L}\\p{N}])")

    private data class DisplayMask(
        val owner: String,
        val rects: List<RedactionRect>,
        val createdAtMs: Long,
    )

    /** Keyed by thread id. */
    private val turnSecrets = ConcurrentHashMap<String, MutableList<TurnEntry>>()
    private val displayMasks = ConcurrentHashMap<Int, DisplayMask>()

    @JvmStatic
    fun ownerKey(threadId: String?, turnId: String?): String =
        "${threadId.orEmpty()}\n${turnId.orEmpty()}"

    /** Secrets and masks are kept per conversation: the thread part of an owner key. */
    private fun threadOf(owner: String): String = owner.substringBefore('\n')

    @JvmStatic
    fun registerSecrets(owner: String, values: Collection<String>) {
        val thread = threadOf(owner)
        if (thread.isBlank() || values.isEmpty()) return
        val list = turnSecrets.computeIfAbsent(thread) { java.util.Collections.synchronizedList(ArrayList()) }
        for (raw in values) {
            if (raw.isEmpty()) continue
            if (raw.length <= SHORT_SECRET_MAX) {
                synchronized(list) {
                    list.add(TurnEntry(raw.toCharArray(), ArrayList(), wholeToken(raw)))
                    while (list.size > MAX_SECRETS_PER_THREAD) list.removeAt(0).zeroize()
                }
                continue
            }
            val variants = LinkedHashSet<String>()
            variants.add(raw)
            val compactDigits = raw.replace(Regex("[\\s-]"), "")
            if (compactDigits.length >= 6) {
                variants.add(compactDigits)
                // Grouped 4-digit card formatting (e.g. "4242 4242 4242 4242" & "4242-4242-4242-4242")
                if (compactDigits.all { it.isDigit() } && compactDigits.length in 12..19) {
                    val chunks = compactDigits.chunked(4)
                    variants.add(chunks.joinToString(" "))
                    variants.add(chunks.joinToString("-"))
                }
            }
            runCatching {
                val urlEnc = URLEncoder.encode(raw, "UTF-8")
                if (urlEnc.length >= 4) variants.add(urlEnc)
            }
            runCatching {
                val b64 = Base64.getEncoder().encodeToString(raw.toByteArray(StandardCharsets.UTF_8))
                if (b64.length >= 6) variants.add(b64)
            }
            synchronized(list) {
                list.add(TurnEntry(raw.toCharArray(), ArrayList(variants)))
                while (list.size > MAX_SECRETS_PER_THREAD) list.removeAt(0).zeroize()
            }
        }
    }

    @JvmStatic
    fun sidekickSensitive(text: String): Boolean =
        text.isNotEmpty() && turnSecrets.keys.any { scrubText(it, text).second }

    @JvmStatic
    fun registerDisplayMask(displayId: Int, owner: String, rects: List<RedactionRect>) {
        if (displayId <= 0 || rects.isEmpty()) return
        val thread = threadOf(owner)
        displayMasks.compute(displayId) { _, existing ->
            val merged = if (existing != null && existing.owner == thread) {
                (existing.rects + rects).distinct().takeLast(MAX_MASK_RECTS)
            } else {
                rects.takeLast(MAX_MASK_RECTS)
            }
            DisplayMask(thread, merged, System.currentTimeMillis())
        }
    }

    /**
     * A turn ending keeps the thread's protections: what it filled may still be on screen for the
     * next turn. Only the end of the whole thread (empty [turnId]) drops them.
     */
    @JvmStatic
    fun clearTurn(threadId: String?, turnId: String?) {
        val thread = threadId.orEmpty()
        if (thread.isEmpty() || !turnId.isNullOrEmpty()) return
        turnSecrets.remove(thread)?.let { list ->
            synchronized(list) {
                list.forEach { it.zeroize() }
                list.clear()
            }
        }
        displayMasks.values.removeIf { it.owner == thread }
    }

    /** The runtime restarted: no thread from before it continues. */
    @JvmStatic
    fun clearAll() {
        for (list in turnSecrets.values) synchronized(list) { list.forEach { it.zeroize() }; list.clear() }
        turnSecrets.clear()
        displayMasks.clear()
    }

    /** Scrubs any secret from a plain text string (for tool outputs, HTTP responses, errors). */
    @JvmStatic
    fun scrubText(owner: String, text: String?): Pair<String, Boolean> {
        if (text.isNullOrEmpty()) return (text ?: "") to false
        val entries = turnSecrets[threadOf(owner)] ?: return text to false
        var current: String = text
        var leaked = false
        synchronized(entries) {
            for (entry in entries) {
                entry.token?.let { token ->
                    if (token.containsMatchIn(current)) {
                        current = token.replace(current, REDACTED_TOKEN)
                        leaked = true
                    }
                }
                for (variant in entry.variants) {
                    if (variant.length >= 4 && current.contains(variant)) {
                        current = current.replace(variant, REDACTED_TOKEN)
                        leaked = true
                    }
                }
            }
        }
        return current to leaked
    }

    /** Scrubs a standalone list of secrets (e.g., for Shortcut HTTP steps outside a model turn). */
    @JvmStatic
    fun scrubWithExplicitSecrets(secrets: Collection<String>, text: String?): String {
        if (text.isNullOrEmpty() || secrets.isEmpty()) return text ?: ""
        var current: String = text
        for (raw in secrets) {
            if (raw.isEmpty()) continue
            if (raw.length <= SHORT_SECRET_MAX) {
                current = wholeToken(raw).replace(current, REDACTED_TOKEN)
                continue
            }
            current = current.replace(raw, REDACTED_TOKEN)
            val compact = raw.replace(Regex("[\\s-]"), "")
            if (compact.length >= 6) current = current.replace(compact, REDACTED_TOKEN)
            runCatching {
                val enc = URLEncoder.encode(raw, "UTF-8")
                if (enc.length >= 4) current = current.replace(enc, REDACTED_TOKEN)
            }
            runCatching {
                val b64 = Base64.getEncoder().encodeToString(raw.toByteArray(StandardCharsets.UTF_8))
                if (b64.length >= 6) current = current.replace(b64, REDACTED_TOKEN)
            }
        }
        return current
    }

    /**
     * Scrubs a `PhoneNativeTools` response envelope before sending it back to the LLM.
     * If a leak was detected in an observation/evaluation tool, replaces leaked text and flags it.
     */
    @JvmStatic
    fun scrubToolReply(owner: String, reply: JSONObject?): JSONObject? {
        if (reply == null) return null
        val entries = turnSecrets[threadOf(owner)]
        if (entries == null || entries.isEmpty()) return reply
        val items = reply.optJSONArray("contentItems") ?: return reply
        var anyLeaked = false
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            if (item.optString("type") == "inputText") {
                val raw = item.optString("text", "")
                val (cleaned, leaked) = scrubText(owner, raw)
                if (leaked) {
                    anyLeaked = true
                    item.put("text", cleaned)
                }
            }
        }
        if (anyLeaked) {
            reply.put("vaultRedacted", true)
        }
        return reply
    }

    const val REDACTION_FAILED = "VAULT_REDACTION_FAILED"

    /**
     * The documented code with no cause attached: callers report a failure's deepest cause
     * (`NativeBridge.publicError`), which would replace the code with a decoder's message.
     */
    private fun redactionFailed(cause: Exception?): java.io.IOException {
        if (cause != null) System.err.println("$REDACTION_FAILED: ${cause.javaClass.name}: ${cause.message}")
        return java.io.IOException(REDACTION_FAILED)
    }

    /**
     * Applies bounding-box redaction directly onto PNG/JPEG screenshot bytes for a BScreen display.
     * A screen with masks never yields its frame unmasked: if the image cannot be decoded, drawn on or
     * encoded again, this throws `VAULT_REDACTION_FAILED` and the caller sends no picture at all.
     */
    @JvmStatic
    @Throws(java.io.IOException::class)
    fun redactImage(displayId: Int, mime: String, imageBytes: ByteArray): ByteArray {
        val mask = displayMasks[displayId] ?: return imageBytes
        if (mask.rects.isEmpty() || imageBytes.isEmpty()) return imageBytes
        val decoded = try {
            BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size, BitmapFactory.Options().apply { inMutable = true })
        } catch (error: Exception) {
            throw redactionFailed(error)
        } ?: throw redactionFailed(null)
        var bmp: Bitmap? = null
        try {
            bmp = if (decoded.isMutable) decoded else decoded.copy(Bitmap.Config.ARGB_8888, true) ?: throw redactionFailed(null)
            val canvas = Canvas(bmp)
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#1B1B1B")
                style = Paint.Style.FILL
            }
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#FF5A1F")
                style = Paint.Style.STROKE
                strokeWidth = 2f
            }
            val pad = 4f
            for (r in mask.rects) {
                val left = (r.x - pad).coerceAtLeast(0f)
                val top = (r.y - pad).coerceAtLeast(0f)
                val right = (r.x + r.width + pad).coerceAtMost(bmp.width.toFloat())
                val bottom = (r.y + r.height + pad).coerceAtMost(bmp.height.toFloat())
                if (right > left && bottom > top) {
                    val rf = RectF(left, top, right, bottom)
                    canvas.drawRoundRect(rf, 8f, 8f, fillPaint)
                    canvas.drawRoundRect(rf, 8f, 8f, borderPaint)
                }
            }
            val out = ByteArrayOutputStream(imageBytes.size)
            val format = if (mime.contains("jpeg", ignoreCase = true) || mime.contains("jpg", ignoreCase = true)) {
                Bitmap.CompressFormat.JPEG
            } else {
                Bitmap.CompressFormat.PNG
            }
            if (!bmp.compress(format, 92, out) || out.size() == 0) throw redactionFailed(null)
            return out.toByteArray()
        } catch (error: java.io.IOException) {
            throw error
        } catch (error: Exception) {
            throw redactionFailed(error)
        } finally {
            bmp?.recycle()
            if (decoded !== bmp) decoded.recycle()
        }
    }

    /**
     * Bounds-based + value-based UI tree redaction for `inspect_ui` snapshots (`taku.ui-inspect/1`).
     * Redacts any accessibility node whose screen bounds overlap an active Vault fill region on
     * [displayId] (catching reformatted/partial values) AND scrubs any echoed secret text across
     * all nodes on screen.
     */
    @JvmStatic
    fun redactUiSnapshot(displayId: Int, owner: String?, snapshot: JSONObject): JSONObject {
        val nodes = snapshot.optJSONArray("nodes") ?: return snapshot
        val mask = displayMasks[displayId]
        val activeRects = mask?.rects.orEmpty()
        val effectiveOwner = owner?.let(::threadOf)?.takeIf { it.isNotBlank() } ?: mask?.owner.orEmpty()
        val hasTurnSecrets = effectiveOwner.isNotEmpty() && !turnSecrets[effectiveOwner].isNullOrEmpty()
        val movedRects = ArrayList<RedactionRect>()
        if (activeRects.isEmpty() && !hasTurnSecrets) return snapshot

        var redactedCount = 0
        val tol = 6
        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            var nodeRedacted = false
            val bounds = node.optJSONObject("bounds")
            if (bounds != null && activeRects.isNotEmpty()) {
                val left = bounds.optInt("left", 0)
                val top = bounds.optInt("top", 0)
                val right = bounds.optInt("right", 0)
                val bottom = bounds.optInt("bottom", 0)
                if (right > left && bottom > top) {
                    val overlaps = activeRects.any { r ->
                        val rLeft = r.x - tol
                        val rTop = r.y - tol
                        val rRight = r.x + r.width + tol
                        val rBottom = r.y + r.height + tol
                        left < rRight && right > rLeft && top < rBottom && bottom > rTop
                    }
                    if (overlaps) {
                        for (field in listOf("text", "contentDescription")) {
                            val existing = node.optString(field, "")
                            if (existing.isNotEmpty()) {
                                node.put(field, REDACTED_TOKEN)
                            }
                        }
                        nodeRedacted = true
                    }
                }
            }
            if (!nodeRedacted && hasTurnSecrets) {
                for (field in listOf("text", "contentDescription")) {
                    val existing = node.optString(field, "")
                    if (existing.isNotEmpty()) {
                        val (cleaned, leaked) = scrubText(effectiveOwner, existing)
                        if (leaked) {
                            node.put(field, cleaned)
                            nodeRedacted = true
                        }
                    }
                }
                // The value moved (scroll, relayout): mask its current place in screenshots too.
                if (nodeRedacted && bounds != null) {
                    val left = bounds.optInt("left", 0)
                    val top = bounds.optInt("top", 0)
                    val right = bounds.optInt("right", 0)
                    val bottom = bounds.optInt("bottom", 0)
                    if (right > left && bottom > top) movedRects.add(RedactionRect(left, top, right - left, bottom - top))
                }
            }
            if (nodeRedacted) {
                node.put("vaultRedacted", true)
                redactedCount++
            }
        }
        if (redactedCount > 0) {
            snapshot.put("vaultRedactedNodes", redactedCount)
        }
        if (movedRects.isNotEmpty() && effectiveOwner.isNotEmpty()) {
            registerDisplayMask(displayId, effectiveOwner, movedRects)
        }
        return snapshot
    }

    @JvmStatic
    fun parseRedactionRects(arr: JSONArray?): List<RedactionRect> {
        if (arr == null) return emptyList()
        val out = ArrayList<RedactionRect>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val w = obj.optInt("width", 0)
            val h = obj.optInt("height", 0)
            if (w > 0 && h > 0) {
                out.add(RedactionRect(obj.optInt("x", 0), obj.optInt("y", 0), w, h))
            }
        }
        return out
    }
}
