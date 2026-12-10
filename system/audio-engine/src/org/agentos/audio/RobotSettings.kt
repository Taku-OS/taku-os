// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONObject

/** Phone-side robot error codes surfaced to the model, the GUI and the Agent. */
internal object RobotCodes {
    const val DISABLED = "ROBOT_DISABLED"
    const val NOT_CONFIGURED = "ROBOT_NOT_CONFIGURED"
    const val UNREACHABLE = "ROBOT_UNREACHABLE"
    const val UNAUTHORIZED = "ROBOT_UNAUTHORIZED"
    const val STOPPED = "ROBOT_STOPPED"
    const val NOT_READY = "ROBOT_NOT_READY"
    const val REJECTED = "ROBOT_REJECTED"
    /**
     * A command the gateway accepted whose end cannot be read any more (`unknown_task`: the gateway lost the task's
     * record, as after a restart). Nothing refused it: MOZI may have moved, partly or fully. Never [REJECTED].
     */
    const val OUTCOME_UNKNOWN = "ROBOT_OUTCOME_UNKNOWN"
}

/**
 * Live Talk robot remote control (`live.robot` in the settings snapshot). The pairing token itself
 * never leaves the configuration service; only whether one is saved and its masked tail are read.
 */
internal data class AudioRobotSettings(val enabled: Boolean = false, val endpoint: String = "", val tokenConfigured: Boolean = false,
    val tokenMasked: String? = null, val fps: Int = DEFAULT_FPS) {
    /**
     * Robot mode runs with a Live provider that supports it ([LiveProviderCapabilities.supportsRobot]), an
     * endpoint and a saved token. The settings belong to the phone, not to a provider: switching between
     * two providers that support robot mode keeps the address, the token and the frame rate.
     */
    fun active(liveProfileId: String): Boolean = unavailable(liveProfileId).isEmpty()

    /** Why robot mode is off, or "" when it can run. */
    fun unavailable(liveProfileId: String): String = when {
        !enabled || !AudioProfiles.liveCapabilities(liveProfileId).supportsRobot -> RobotCodes.DISABLED
        endpoint.isEmpty() || !tokenConfigured -> RobotCodes.NOT_CONFIGURED
        else -> ""
    }

    /** Identifies the gateway and token a Live session was opened with; a change of either ends that session's robot mode. */
    fun sessionKey(): String = "$endpoint|${tokenMasked.orEmpty()}"

    fun toJson(): JSONObject = JSONObject().put("enabled", enabled).put("endpoint", endpoint)
        .put("tokenConfigured", tokenConfigured).put("tokenMasked", tokenMasked ?: JSONObject.NULL).put("fps", fps)

    companion object {
        const val DEFAULT_FPS = 4
        val FPS_RANGE = 1..5

        /** A snapshot that predates the robot settings, or carries an unusable value, reads as off. */
        fun from(value: JSONObject?): AudioRobotSettings {
            value ?: return AudioRobotSettings()
            val endpoint = (value.opt("endpoint") as? String)?.let(RobotEndpoint::normalize) ?: return AudioRobotSettings()
            val fps = (value.opt("fps") as? Int)?.takeIf { it in FPS_RANGE } ?: DEFAULT_FPS
            return AudioRobotSettings(value.opt("enabled") as? Boolean ?: false, endpoint, value.opt("tokenConfigured") as? Boolean ?: false,
                (value.opt("tokenMasked") as? String)?.takeIf { it.isNotEmpty() }, fps)
        }
    }
}

/** The one endpoint rule GUI, Agent and the HTTP client share. */
internal object RobotEndpoint {
    const val MAX_CHARS = 200
    private val IPV4 = Regex("""(0|[1-9]\d{0,2})\.(0|[1-9]\d{0,2})\.(0|[1-9]\d{0,2})\.(0|[1-9]\d{0,2})""")
    private val TOKEN = Regex("""[\x21-\x7E]{1,256}""")

    /**
     * `http|https://host[:port]` without path, query, fragment or user info, at most [MAX_CHARS];
     * `""` clears. Cleartext `http` is accepted only for loopback, RFC 1918, link-local and `.local`
     * hosts, so the pairing token never crosses the public internet unencrypted. Returns the
     * canonical form, or null when [value] is not acceptable.
     */
    fun normalize(value: String): String? {
        if(value.isEmpty()) return ""
        if(value.length > MAX_CHARS || value.any { it.isWhitespace() || it.code < 0x21 || it.code > 0x7e }) return null
        val uri = runCatching { java.net.URI(value) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        if(scheme !in setOf("http", "https") || uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
        if(!uri.rawPath.isNullOrEmpty() && uri.rawPath != "/") return null
        if(uri.port == 0 || uri.port > 65535) return null
        if(scheme == "http" && !local(host)) return null
        return "$scheme://$host" + if(uri.port > 0) ":${uri.port}" else ""
    }

    /** Loopback, RFC 1918, link-local or mDNS: decided from the literal host, never from a DNS lookup. */
    fun local(host: String): Boolean {
        val name = host.lowercase().removeSuffix(".")
        if(name == "localhost" || name.endsWith(".local")) return true
        if(name.startsWith("[") && name.endsWith("]")) {
            // Hex digits, colons and dots only, so this parses a literal and never resolves a name.
            if(!Regex("""\[[0-9a-f:.]{2,45}]""").matches(name)) return false
            val bytes = runCatching { java.net.InetAddress.getByName(name).address }.getOrNull() ?: return false
            if(bytes.size == 4) return local(bytes.joinToString(".") { (it.toInt() and 255).toString() })
            return bytes.dropLast(1).all { it.toInt() == 0 } && bytes.last().toInt() == 1 ||
                (bytes[0].toInt() and 255) == 0xfe && (bytes[1].toInt() and 0xc0) == 0x80
        }
        // A dotted number that is not a plain IPv4 literal (leading zeros, too few parts) is never local.
        if(Regex("[0-9.]+").matches(name) && !IPV4.matches(name)) return false
        val parts = IPV4.matchEntire(name)?.groupValues?.drop(1)?.map { it.toInt() } ?: return false
        if(parts.any { it > 255 }) return false
        val (a, b) = parts
        return a == 127 || a == 10 || a == 172 && b in 16..31 || a == 192 && b == 168 || a == 169 && b == 254
    }

    /** A token that can travel in an `Authorization` header: 1-256 visible ASCII characters. */
    fun tokenValid(token: String): Boolean = TOKEN.matches(token)
}
