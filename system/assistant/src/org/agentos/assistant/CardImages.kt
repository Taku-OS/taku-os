package org.agentos.assistant

import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Whose a fetched picture is: the Taku account it was fetched for. Whatever hands one on asks here first,
 * each time: a submit that names it, a stored project that is used or compiled again, and the gateway.
 * A picture that names no account is nobody's, and nobody gets it.
 */
internal class CardImageOwnership(
    /** Names who is signed in to Taku; empty when nobody is. */
    private val account: () -> String,
) {
    class Denied : IOException("PERMISSION_DENIED")

    /**
     * One reading of who is signed in, with [owner] as the broker writes it beside a picture
     * (`TakuServices.cardImageOwner`). What belongs together is checked and recorded with the same one, since
     * the account may change at any time.
     */
    class Account(val owner: String) {
        fun require(owner: String?) {
            if (owner != this.owner) throw Denied()
        }
    }

    /** Who is signed in now. Refused when nobody is. */
    fun current(): Account {
        val subject = account().ifEmpty { throw Denied() }
        return Account(sha256(subject.toByteArray(StandardCharsets.UTF_8)))
    }

    companion object {
        fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

/** The pictures the broker's CardMedia keeps under [root], as the gateway serves them to the chat. */
internal class CardImages(private val root: File, private val ownership: CardImageOwnership) {
    /** The picture [id] of [kind]: a `crop` of the phone's own screen, or one from the `cache` of fetched ones. */
    @Throws(IOException::class)
    fun read(kind: String, id: String): ByteArray {
        val directory = File(root, kind)
        if (kind == FETCHED) requireOwn(File(directory, "$id.json"))
        val file = FORMATS.map { File(directory, "$id.$it") }.firstOrNull(File::isFile)
        if (file == null || file.length() > MAX_BYTES) throw IOException("MEDIA_UNAVAILABLE")
        return file.readBytes()
    }

    private fun requireOwn(record: File) {
        val saved = try {
            JSONObject(record.readText(StandardCharsets.UTF_8))
        } catch (_: JSONException) {
            throw IOException("MEDIA_UNAVAILABLE")
        }
        ownership.current().require(saved.opt("owner") as? String)
    }

    private companion object {
        const val FETCHED = "cache"
        const val MAX_BYTES = 4_000_000
        val FORMATS = listOf("jpg", "png")
    }
}
