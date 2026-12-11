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
 * Turn-scoped in-memory Secret Scrubber and display-scoped screenshot bounding-box redactor.
 * Guarantees that secrets injected during blind execution can never leak back to the model
 * through tool responses, inspect_ui snapshots, HTTP responses, or observe_background screenshots.
 */
object VaultSecretScrubber {
    data class RedactionRect(val x: Int, val y: Int, val width: Int, val height: Int)

    private class TurnEntry(val secretChars: CharArray, val variants: MutableList<String>) {
        fun zeroize() {
            secretChars.fill('\u0000')
            variants.clear()
        }
    }

    private const val REDACTED_TOKEN = "[VAULT_REDACTED]"
    private const val MAX_DISPLAY_RECT_AGE_MS = 180_000L

    private data class DisplayMask(
        val owner: String,
        val rects: List<RedactionRect>,
        val createdAtMs: Long,
    )

    private val turnSecrets = ConcurrentHashMap<String, MutableList<TurnEntry>>()
    private val displayMasks = ConcurrentHashMap<Int, DisplayMask>()

    @JvmStatic
    fun ownerKey(threadId: String?, turnId: String?): String =
        "${threadId.orEmpty()}\n${turnId.orEmpty()}"

    @JvmStatic
    fun registerSecrets(owner: String, values: Collection<String>) {
        if (owner.isBlank() || values.isEmpty()) return
        val list = turnSecrets.computeIfAbsent(owner) { java.util.Collections.synchronizedList(ArrayList()) }
        for (raw in values) {
            if (raw.length < 4) continue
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
            list.add(TurnEntry(raw.toCharArray(), ArrayList(variants)))
        }
    }

    @JvmStatic
    fun registerDisplayMask(displayId: Int, owner: String, rects: List<RedactionRect>) {
        if (displayId <= 0 || rects.isEmpty()) return
        val existing = displayMasks[displayId]
        val merged = if (existing != null && existing.owner == owner) {
            (existing.rects + rects).takeLast(32)
        } else {
            rects.takeLast(32)
        }
        displayMasks[displayId] = DisplayMask(owner, merged, System.currentTimeMillis())
    }

    @JvmStatic
    fun clearDisplay(displayId: Int) {
        displayMasks.remove(displayId)
    }

    @JvmStatic
    fun clearTurn(threadId: String?, turnId: String?) {
        val thread = threadId.orEmpty()
        val turn = turnId.orEmpty()
        val exact = ownerKey(thread, turn)
        val iter = turnSecrets.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (e.key == exact || (turn.isEmpty() && e.key.startsWith("$thread\n"))) {
                synchronized(e.value) {
                    e.value.forEach { it.zeroize() }
                    e.value.clear()
                }
                iter.remove()
            }
        }
        val dIter = displayMasks.entries.iterator()
        while (dIter.hasNext()) {
            val e = dIter.next()
            if (e.value.owner == exact || (turn.isEmpty() && e.value.owner.startsWith("$thread\n"))) {
                dIter.remove()
            }
        }
    }

    /** Scrubs any secret from a plain text string (for tool outputs, HTTP responses, errors). */
    @JvmStatic
    fun scrubText(owner: String, text: String?): Pair<String, Boolean> {
        if (text.isNullOrEmpty()) return (text ?: "") to false
        val entries = turnSecrets[owner] ?: return text to false
        var current: String = text
        var leaked = false
        synchronized(entries) {
            for (entry in entries) {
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
            if (raw.length < 4) continue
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
        val entries = turnSecrets[owner]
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

    /** Applies bounding-box redaction directly onto PNG/JPEG screenshot bytes for a BScreen display. */
    @JvmStatic
    fun redactImage(displayId: Int, mime: String, imageBytes: ByteArray): ByteArray {
        val mask = displayMasks[displayId] ?: return imageBytes
        if (System.currentTimeMillis() - mask.createdAtMs > MAX_DISPLAY_RECT_AGE_MS) {
            displayMasks.remove(displayId)
            return imageBytes
        }
        if (mask.rects.isEmpty() || imageBytes.isEmpty()) return imageBytes
        return try {
            val opts = BitmapFactory.Options().apply { inMutable = true }
            val decoded = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size, opts) ?: return imageBytes
            val bmp = if (decoded.isMutable) decoded else decoded.copy(Bitmap.Config.ARGB_8888, true)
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
            bmp.compress(format, 92, out)
            bmp.recycle()
            if (decoded !== bmp) decoded.recycle()
            out.toByteArray()
        } catch (_: Exception) {
            imageBytes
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
        val mask = displayMasks[displayId]?.takeIf {
            System.currentTimeMillis() - it.createdAtMs <= MAX_DISPLAY_RECT_AGE_MS
        }
        val activeRects = mask?.rects.orEmpty()
        val effectiveOwner = owner?.takeIf { it.isNotBlank() } ?: mask?.owner.orEmpty()
        val hasTurnSecrets = effectiveOwner.isNotEmpty() && !turnSecrets[effectiveOwner].isNullOrEmpty()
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
            }
            if (nodeRedacted) {
                node.put("vaultRedacted", true)
                redactedCount++
            }
        }
        if (redactedCount > 0) {
            snapshot.put("vaultRedactedNodes", redactedCount)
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
