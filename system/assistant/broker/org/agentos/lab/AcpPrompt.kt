package org.agentos.lab

import java.io.File
import java.io.IOException
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/**
 * The transcript keeps local references only. Only the wire payload contains image bytes. The
 * pictures' identities are taken before those bytes are read (see TurnMedia.capture).
 */
internal data class AcpPrompt(val input: JSONArray, val blocks: JSONArray, val pictures: List<GeneratedFiles.Submitted>) {
    companion object {
        const val IMAGE_ERROR = "The current model does not support images. Select a model that supports images, or remove images and screenshots before sending."
        const val FILE_ERROR = "This runtime does not support this attachment. Remove it before sending."
        const val SIZE_ERROR = "The selected images are too large for this runtime. Send fewer or smaller images."
        private const val MAX_IMAGES_BYTES = 5_900_000L

        fun permissionMode(request: JSONObject): String = when (val mode = request.optString("permissionMode", "full")) {
            "ask", "readOnly", "full" -> mode
            else -> throw IOException("INVALID_PERMISSION_MODE")
        }

        fun compose(root: File, directory: File, thread: String, request: JSONObject, images: Boolean): AcpPrompt {
            val text = request.getString("prompt")
            val input = ComposerInput.text(text)
            if (request.has("panelUpdate")) ComposerInput.appendPanelContext(input, request.optString("panelContext"))
            ComposerInput.appendQuote(input, request.optJSONObject("quote"))
            ComposerInput.appendPlugins(input, request.optJSONArray("plugins"))
            val screen = request.optString("screenshot")
            val screenshot = if (screen.isNotEmpty() && (!request.has("conversationId") || request.optBoolean("includeScreenshot"))) {
                val file = File(directory, "context.png").canonicalFile
                if (file != File(screen).canonicalFile || file.parentFile != directory.canonicalFile) throw IOException("ATTACHMENT_UNAVAILABLE")
                input.put(JSONObject().put("type", "localImage").put("path", file.path))
                file
            } else null
            val attachments = request.optJSONArray("attachments")
            if (attachments != null) for (i in 0 until attachments.length()) {
                if (!attachments.getJSONObject(i).optString("mime").startsWith("image/")) throw IOException(FILE_ERROR)
            }
            val params = ComposerInput.turnParams(root, thread, text, input, attachments)
            val pictures = NativeBridge.pictures(input)
            return AcpPrompt(input, encode(root, params, images, screenshot), pictures)
        }

        fun encode(root: File, params: JSONObject, images: Boolean, screenshot: File? = null): JSONArray {
            val input = params.getJSONArray("input")
            val blocks = JSONArray()
            var remaining = MAX_IMAGES_BYTES
            for (i in 0 until input.length()) {
                val part = input.getJSONObject(i)
                when (part.getString("type")) {
                    "text" -> {
                        val text = part.getString("text")
                        if (text.startsWith("User-selected attachment: ") && text.contains("\nLocal path: ")) throw IOException(FILE_ERROR)
                        blocks.put(JSONObject().put("type", "text").put("text", text))
                    }
                    "localImage" -> {
                        if (!images) throw IOException(IMAGE_ERROR)
                        val path = File(part.getString("path")).canonicalFile
                        if (path != screenshot && path.parentFile != File(root, "composer-attachments").canonicalFile)
                            throw IOException("ATTACHMENT_UNAVAILABLE")
                        if (!path.isFile || !path.canRead()) throw IOException("ATTACHMENT_UNAVAILABLE")
                        val length = path.length()
                        if (length > remaining) throw IOException(SIZE_ERROR)
                        val bytes = ByteArray(length.toInt())
                        path.inputStream().buffered().use { stream ->
                            java.io.DataInputStream(stream).readFully(bytes)
                            if (stream.read() != -1) throw IOException("ATTACHMENT_UNAVAILABLE")
                        }
                        remaining -= length
                        val mime = when {
                            bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(byteArrayOf(-119,80,78,71,13,10,26,10)) -> "image/png"
                            bytes.size >= 3 && bytes[0] == (-1).toByte() && bytes[1] == (-40).toByte() && bytes[2] == (-1).toByte() -> "image/jpeg"
                            bytes.size >= 6 && String(bytes, 0, 6, Charsets.US_ASCII) in setOf("GIF87a", "GIF89a") -> "image/gif"
                            bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                                String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP" -> "image/webp"
                            else -> throw IOException(FILE_ERROR)
                        }
                        blocks.put(JSONObject().put("type", "image").put("mimeType", mime)
                            .put("data", Base64.getEncoder().encodeToString(bytes)))
                    }
                    else -> throw IOException(FILE_ERROR)
                }
            }
            params.optJSONObject("additionalContext")?.let {
                blocks.put(JSONObject().put("type", "text").put("text", "Attachment context:\n$it"))
            }
            if (blocks.length() == 0) throw IOException("INVALID_TEXT")
            return blocks
        }
    }
}
