package org.agentos.lab

import java.io.IOException
import java.nio.charset.StandardCharsets
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject

/**
 * Strict RFC 8259 JSON parser, canonicalizer, and keyed HMAC-SHA256 digester.
 *
 * Rejects duplicate object keys at any nesting depth, trailing tokens, non-finite numbers,
 * control characters inside strings, and excessive nesting so Shortcut definitions and requests
 * have a single unambiguous interpretation across GUI, Agent, and Broker.
 */
internal object ShortcutJson {
    const val MAX_DEFINITION_BYTES = 32 * 1024
    const val MAX_REQUEST_BYTES = 64 * 1024
    private const val MAX_DEPTH = 24

    val UUID_PATTERN = Regex("^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$")
    val IDENTIFIER_PATTERN = Regex("^[a-z][a-z0-9_]{0,31}$")
    val COMPONENT_PATTERN = Regex("^[A-Za-z0-9_.$]+/[A-Za-z0-9_.$]+$")

    @JvmStatic
    @Throws(IOException::class)
    fun parseObjectStrict(raw: String, maxBytes: Int = MAX_REQUEST_BYTES): JSONObject {
        val bytes = raw.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > maxBytes) throw IOException("INVALID_ARGUMENT")
        val value = Parser(raw).parseRoot()
        return value as? JSONObject ?: throw IOException("INVALID_ARGUMENT")
    }

    @JvmStatic
    fun codePointCount(text: String): Int = text.codePointCount(0, text.length)

    @JvmStatic
    fun isLowercaseUuid(value: String?): Boolean = value != null && UUID_PATTERN.matches(value)

    @JvmStatic
    fun isIdentifier(value: String?): Boolean = value != null && IDENTIFIER_PATTERN.matches(value)

    /** Deterministic canonical JSON (sorted keys) for HMAC-SHA256 request deduplication. */
    @JvmStatic
    fun canonicalize(value: Any?): String {
        val sb = StringBuilder()
        appendCanonical(sb, value)
        return sb.toString()
    }

    @JvmStatic
    fun hmacSha256Hex(key: ByteArray, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        val digest = mac.doFinal(message.toByteArray(StandardCharsets.UTF_8))
        val hex = CharArray(digest.size * 2)
        val digits = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xff
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0f]
        }
        return String(hex)
    }

    @JvmStatic
    fun requireOnlyKeys(obj: JSONObject, allowed: Set<String>) {
        val keys = obj.keys()
        while (keys.hasNext()) {
            if (keys.next() !in allowed) throw IOException("INVALID_ARGUMENT")
        }
    }

    @JvmStatic
    fun requireString(obj: JSONObject, key: String): String {
        if (!obj.has(key)) throw IOException("INVALID_ARGUMENT")
        val value = obj.get(key)
        if (value !is String) throw IOException("INVALID_ARGUMENT")
        return value
    }

    @JvmStatic
    fun optionalString(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val value = obj.get(key)
        if (value !is String) throw IOException("INVALID_ARGUMENT")
        return value
    }

    @JvmStatic
    fun requireBoolean(obj: JSONObject, key: String): Boolean {
        if (!obj.has(key)) throw IOException("INVALID_ARGUMENT")
        val value = obj.get(key)
        if (value !is Boolean) throw IOException("INVALID_ARGUMENT")
        return value
    }

    @JvmStatic
    fun optionalBoolean(obj: JSONObject, key: String, default: Boolean = false): Boolean {
        if (!obj.has(key)) return default
        val value = obj.get(key)
        if (value !is Boolean) throw IOException("INVALID_ARGUMENT")
        return value
    }

    @JvmStatic
    fun requirePositiveInt(obj: JSONObject, key: String): Int {
        val value = requireInt(obj, key)
        if (value <= 0) throw IOException("INVALID_ARGUMENT")
        return value
    }

    @JvmStatic
    fun requireInt(obj: JSONObject, key: String): Int {
        if (!obj.has(key)) throw IOException("INVALID_ARGUMENT")
        val raw = obj.get(key)
        return when (raw) {
            is Int -> raw
            is Long -> {
                if (raw < Int.MIN_VALUE || raw > Int.MAX_VALUE) throw IOException("INVALID_ARGUMENT")
                raw.toInt()
            }
            else -> throw IOException("INVALID_ARGUMENT")
        }
    }

    @JvmStatic
    fun requireObject(obj: JSONObject, key: String): JSONObject {
        if (!obj.has(key)) throw IOException("INVALID_ARGUMENT")
        val value = obj.get(key)
        if (value !is JSONObject) throw IOException("INVALID_ARGUMENT")
        return value
    }

    @JvmStatic
    fun requireArray(obj: JSONObject, key: String): JSONArray {
        if (!obj.has(key)) throw IOException("INVALID_ARGUMENT")
        val value = obj.get(key)
        if (value !is JSONArray) throw IOException("INVALID_ARGUMENT")
        return value
    }

    private fun appendCanonical(sb: StringBuilder, value: Any?) {
        when (value) {
            null, JSONObject.NULL -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is Int, is Long -> sb.append(value.toString())
            is Number -> {
                val d = value.toDouble()
                if (d.isNaN() || d.isInfinite()) throw IOException("INVALID_ARGUMENT")
                sb.append(value.toString())
            }
            is String -> appendQuoted(sb, value)
            is JSONObject -> {
                sb.append('{')
                val keys = ArrayList<String>()
                val it = value.keys()
                while (it.hasNext()) keys.add(it.next())
                keys.sort()
                for (i in keys.indices) {
                    if (i > 0) sb.append(',')
                    val k = keys[i]
                    appendQuoted(sb, k)
                    sb.append(':')
                    appendCanonical(sb, value.get(k))
                }
                sb.append('}')
            }
            is JSONArray -> {
                sb.append('[')
                for (i in 0 until value.length()) {
                    if (i > 0) sb.append(',')
                    appendCanonical(sb, value.get(i))
                }
                sb.append(']')
            }
            is Map<*, *> -> {
                sb.append('{')
                val keys = value.keys.map { it.toString() }.sorted()
                for (i in keys.indices) {
                    if (i > 0) sb.append(',')
                    val k = keys[i]
                    appendQuoted(sb, k)
                    sb.append(':')
                    appendCanonical(sb, value[k])
                }
                sb.append('}')
            }
            is List<*> -> {
                sb.append('[')
                for (i in value.indices) {
                    if (i > 0) sb.append(',')
                    appendCanonical(sb, value[i])
                }
                sb.append(']')
            }
            else -> appendQuoted(sb, value.toString())
        }
    }

    private fun appendQuoted(sb: StringBuilder, s: String) {
        sb.append('"')
        for (i in s.indices) {
            val c = s[i]
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (c.code < 0x20) {
                        sb.append("\\u")
                        val hex = Integer.toHexString(c.code)
                        for (pad in hex.length until 4) sb.append('0')
                        sb.append(hex)
                    } else {
                        sb.append(c)
                    }
                }
            }
        }
        sb.append('"')
    }

    private class Parser(private val src: String) {
        private var pos = 0

        fun parseRoot(): Any? {
            skipWhitespace()
            val result = parseValue(0)
            skipWhitespace()
            if (pos != src.length) throw IOException("INVALID_ARGUMENT")
            return result
        }

        private fun parseValue(depth: Int): Any? {
            if (depth > MAX_DEPTH) throw IOException("INVALID_ARGUMENT")
            skipWhitespace()
            if (pos >= src.length) throw IOException("INVALID_ARGUMENT")
            return when (src[pos]) {
                '{' -> parseObject(depth + 1)
                '[' -> parseArray(depth + 1)
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", JSONObject.NULL)
                '-', in '0'..'9' -> parseNumber()
                else -> throw IOException("INVALID_ARGUMENT")
            }
        }

        private fun parseObject(depth: Int): JSONObject {
            pos++ // '{'
            skipWhitespace()
            val obj = JSONObject()
            val seen = HashSet<String>()
            if (pos < src.length && src[pos] == '}') {
                pos++
                return obj
            }
            while (true) {
                skipWhitespace()
                if (pos >= src.length || src[pos] != '"') throw IOException("INVALID_ARGUMENT")
                val key = parseString()
                if (!seen.add(key)) throw IOException("INVALID_ARGUMENT")
                skipWhitespace()
                if (pos >= src.length || src[pos] != ':') throw IOException("INVALID_ARGUMENT")
                pos++
                val value = parseValue(depth)
                obj.put(key, value)
                skipWhitespace()
                if (pos >= src.length) throw IOException("INVALID_ARGUMENT")
                when (src[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return obj
                    }
                    else -> throw IOException("INVALID_ARGUMENT")
                }
            }
        }

        private fun parseArray(depth: Int): JSONArray {
            pos++ // '['
            skipWhitespace()
            val arr = JSONArray()
            if (pos < src.length && src[pos] == ']') {
                pos++
                return arr
            }
            while (true) {
                val value = parseValue(depth)
                arr.put(value)
                skipWhitespace()
                if (pos >= src.length) throw IOException("INVALID_ARGUMENT")
                when (src[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return arr
                    }
                    else -> throw IOException("INVALID_ARGUMENT")
                }
            }
        }

        private fun parseString(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < src.length) {
                val c = src[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (pos >= src.length) throw IOException("INVALID_ARGUMENT")
                        when (val esc = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) throw IOException("INVALID_ARGUMENT")
                                val hex = src.substring(pos, pos + 4)
                                val code = try {
                                    Integer.parseInt(hex, 16)
                                } catch (_: NumberFormatException) {
                                    throw IOException("INVALID_ARGUMENT")
                                }
                                pos += 4
                                sb.append(code.toChar())
                            }
                            else -> throw IOException("INVALID_ARGUMENT")
                        }
                    }
                    c.code < 0x20 -> throw IOException("INVALID_ARGUMENT")
                    else -> sb.append(c)
                }
            }
            throw IOException("INVALID_ARGUMENT")
        }

        private fun parseLiteral(expected: String, result: Any): Any {
            if (!src.startsWith(expected, pos)) throw IOException("INVALID_ARGUMENT")
            pos += expected.length
            return result
        }

        private fun parseNumber(): Number {
            val start = pos
            if (src[pos] == '-') pos++
            if (pos >= src.length) throw IOException("INVALID_ARGUMENT")
            if (src[pos] == '0') {
                pos++
            } else if (src[pos] in '1'..'9') {
                while (pos < src.length && src[pos] in '0'..'9') pos++
            } else {
                throw IOException("INVALID_ARGUMENT")
            }
            var isFloat = false
            if (pos < src.length && src[pos] == '.') {
                isFloat = true
                pos++
                if (pos >= src.length || src[pos] !in '0'..'9') throw IOException("INVALID_ARGUMENT")
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                if (pos >= src.length || src[pos] !in '0'..'9') throw IOException("INVALID_ARGUMENT")
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            val token = src.substring(start, pos)
            return if (!isFloat) {
                val longVal = token.toLongOrNull() ?: throw IOException("INVALID_ARGUMENT")
                if (longVal in Int.MIN_VALUE..Int.MAX_VALUE) longVal.toInt() else longVal
            } else {
                val d = token.toDoubleOrNull() ?: throw IOException("INVALID_ARGUMENT")
                if (d.isNaN() || d.isInfinite()) throw IOException("INVALID_ARGUMENT")
                d
            }
        }

        private fun skipWhitespace() {
            while (pos < src.length) {
                when (src[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }
    }
}
