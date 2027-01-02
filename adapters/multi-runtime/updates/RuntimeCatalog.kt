package org.taku.acphost

import java.io.File
import java.io.IOException
import java.net.URL
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import org.json.JSONObject

internal const val CHANNEL_URL = "https://nightly.taku.ai/runtimes/stable-v2.json"
internal const val CODEX = "codex-aarch64-unknown-linux-musl"
internal const val MAX_CATALOG_BYTES = 128 * 1024
/** The signed manifest may select a version, never an executable path or a launcher. */
internal data class RuntimeLayout(
    val files: Set<String>,
    val cli: String,
    val acp: Boolean = true,
    val hostOnly: Boolean = false,
    val versionPrefix: String = "",
) {
    fun cliVersion(output: String) = output.trim().removePrefix(versionPrefix).substringBefore(" ")
    val modules get() = "modules.tar.gz" in files
}

internal val runtimeLayouts = mapOf(
    "codex" to RuntimeLayout(setOf(CODEX, "codex-code-mode-host"), "codex", acp = false, versionPrefix = "codex-cli "),
    "claude" to RuntimeLayout(setOf("node", "modules.tar.gz", "claude"), "claude"),
    "dsh" to RuntimeLayout(setOf("node", "modules.tar.gz"), "dsh"),
    "agy" to RuntimeLayout(setOf("agy.tar.gz"), "agy-acp", hostOnly = true),
    "opencode" to RuntimeLayout(setOf("opencode"), "opencode-acp", hostOnly = true, versionPrefix = "opencode v"),
)
// First install and signed offers use exactly the same vendor-only policy.
private val agyArchive = Regex("""https://storage\.googleapis\.com/antigravity-public/antigravity-cli/((?:0|[1-9][0-9]{0,6})(?:\.(?:0|[1-9][0-9]{0,6})){2})-[0-9]{1,20}/android-arm/cli_android_arm64\.tar\.gz""")
internal fun isAgyUrl(url: String, version: String? = null): Boolean {
    val match = agyArchive.matchEntire(url) ?: return false
    return version == null || match.groupValues[1] == version
}

internal val runtimeIds = runtimeLayouts.keys
internal val hashPattern = Regex("[a-f0-9]{64}")
internal fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
internal fun File.sha256(): String {
    val hash = MessageDigest.getInstance("SHA-256")
    inputStream().buffered().use { source ->
        val buffer = ByteArray(65536)
        while (true) {
            val n = source.read(buffer)
            if (n < 0) break
            hash.update(buffer, 0, n)
        }
    }
    return hash.digest().hex()
}

internal fun updateError(code: String): Nothing = throw IOException("RUNTIME_$code")

internal data class RuntimeFile(val name: String, val size: Long, val digest: String, val url: URL)
internal data class Release(
    val id: String, val version: String, val revision: Long, val compatible: Boolean,
    val requiredRom: String, val files: List<RuntimeFile>, val tree: String,
    val romFiles: Map<String, String>, val envelope: String, val expires: Long,
) {
    val layout get() = runtimeLayouts.getValue(id)
    val bytes = files.sumOf { it.size }
    // Immutable even when the same release is carried forward into a new catalog.
    val slot = MessageDigest.getInstance("SHA-256").digest(
        (listOf(id, version, revision, tree) + files.sortedBy { it.name }.map { it.digest }).joinToString(":").toByteArray()
    ).hex()
    // The confirmation binds both the payload and the declared download cost.
    val quote = MessageDigest.getInstance("SHA-256").digest(
        (slot + files.sortedBy { it.name }.joinToString { "${it.name}:${it.size}:${it.digest}" }).toByteArray()
    ).hex()
}

internal data class Catalog(val serial: Long, val releases: Map<String, Release>)

/** The only trust anchor is part of the verified system image, never a setting or a network field. */
internal class RuntimeChannel(
    private val config: JSONObject = runCatching {
        JSONObject(File("/system_ext/etc/taku-acp/runtime-channel.json").readText())
    }.getOrDefault(JSONObject()),
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    fun baseline(id: String): String = config.optJSONObject("versions")?.optString(id).orEmpty()
    fun configured() = config.optString("publicKey").isNotEmpty()

    fun fetch(transport: Transport): String {
        if (!configured()) updateError("UPDATE_UNAVAILABLE")
        return transport.get(URL(CHANNEL_URL), 0).use { response ->
            val size = response.header("content-length")?.toIntOrNull() ?: 0
            if (response.code != 200 || size !in 1..MAX_CATALOG_BYTES) updateError("DOWNLOAD_FAILED")
            val buf = ByteArray(size)
            java.io.DataInputStream(response.body).readFully(buf)
            String(buf, Charsets.UTF_8)
        }
    }

    // Expiry gates new installs. A device offline for weeks must still be able to start a
    // previously authenticated release or roll back without contacting any server.
    fun read(envelope: String, installed: Boolean = false): Catalog {
        if (!configured()) updateError("UPDATE_UNAVAILABLE")
        try {
            require(envelope.length <= MAX_CATALOG_BYTES)
            val outer = JSONObject(envelope)
            val decoder = Base64.getDecoder()
            val key = KeyFactory.getInstance("RSA").generatePublic(
                X509EncodedKeySpec(decoder.decode(config.getString("publicKey")))
            ) as RSAPublicKey
            require(key.modulus.bitLength() >= 2048)
            val payload = decoder.decode(outer.getString("payload"))
            val verifier = Signature.getInstance("SHA256withRSA")
            verifier.initVerify(key)
            verifier.update(payload)
            require(verifier.verify(decoder.decode(outer.getString("signature"))))
            val body = JSONObject(String(payload, Charsets.UTF_8))
            val expires = body.getLong("expires")
            require(body.getInt("schema") == 2 && (installed || expires > now()))
            val serial = body.getLong("serial")
            val rows = body.getJSONArray("releases")
            // The signed extension keeps the v2 array readable by four-profile builds.
            require(serial > 0 && rows.length() <= runtimeIds.size - 1)
            val releases = (0 until rows.length()).map { index ->
                parse(rows.getJSONObject(index), envelope, expires).also { require(it.id != "agy") }
            }.toMutableList()
            if (body.has("agy")) {
                releases += parse(body.getJSONObject("agy"), envelope, expires).also { require(it.id == "agy") }
            }
            require(releases.isNotEmpty())
            require(releases.distinctBy { it.id }.size == releases.size)
            return Catalog(serial, releases.associateBy { it.id })
        } catch (_: Exception) {
            updateError("UPDATE_SIGNATURE")
        }
    }

    private fun parse(row: JSONObject, envelope: String, expires: Long): Release {
        val id = row.getString("id")
        val version = row.getString("version")
        val revision = row.getLong("revision")
        require(id in runtimeIds && version.matches(Regex("""\d{1,8}\.\d{1,8}\.\d{1,8}(-[0-9a-zA-Z.-]{1,48})?""")) && revision > 0)
        val layout = runtimeLayouts.getValue(id)
        val expected = layout.files
        val array = row.getJSONArray("files")
        require(array.length() == expected.size)
        val files = (0 until array.length()).map { index ->
            val asset = array.getJSONObject(index)
            val name = asset.getString("name")
            val hash = asset.getString("sha256")
            val size = asset.getLong("bytes")
            require(hash.matches(hashPattern) && size in 1..1073741824L)
            val url = asset.getString("url")
            require(when (name) {
                "agy.tar.gz" -> isAgyUrl(url, version)
                "claude" -> url == "https://downloads.claude.ai/claude-code-releases/$version/linux-arm64-musl/claude"
                else -> url == "https://nightly.taku.ai/runtimes/sha256/$hash/$name"
            })
            RuntimeFile(name, size, hash, URL(url))
        }
        require(files.map { it.name }.toSet() == expected)
        val tree = row.optString("tree")
        val rom = mutableMapOf<String, String>()
        if (id == "agy") {
            require(hashPattern.matches(tree) && row.getJSONObject("romFiles").length() == 0)
        } else if (layout.acp) {
            if (layout.modules) require(hashPattern.matches(tree)) else require(tree.isEmpty())
            val pins = row.getJSONObject("romFiles")
            for (name in pins.keys()) {
                require(name.startsWith("etc/taku-acp/native/") || name.startsWith("bin/taku-acp-native/") ||
                    name in setOf("bin/ld-musl", "etc/taku-acp/lib/libgcc_s.so.1", "etc/taku-acp/lib/libstdc++.so.6"))
                require(name.split('/').none { it in setOf("", ".", "..") })
                rom[name] = pins.getString(name).also { require(hashPattern.matches(it)) }
            }
            val common = setOf("bin/ld-musl", "etc/taku-acp/lib/libgcc_s.so.1", "etc/taku-acp/lib/libstdc++.so.6")
            require(rom.keys.containsAll(common) && (layout.modules || rom.keys == common))
        }
        val compatible = row.getInt("minApi") == 1 && row.getInt("dataSchema") == 1 && row.getString("abi") == "arm64-v8a"
        return Release(id, version, revision, compatible, row.getString("requiredRom"), files, tree, rom, envelope, expires)
    }
}

internal fun Exception.updateCode(): String = message?.takeIf {
    it in setOf("RUNTIME_UPDATE_SIGNATURE", "RUNTIME_UPDATE_COMPATIBILITY", "RUNTIME_UPDATE_HEALTH",
        "RUNTIME_INTEGRITY_FAILED", "RUNTIME_STORAGE_ERROR", "RUNTIME_NOT_INSTALLED", "RUNTIME_UPDATE_BUSY",
        "RUNTIME_UPDATE_UNAVAILABLE", "RUNTIME_ADDRESS_REFUSED", "RUNTIME_UPDATE_CHANGED")
} ?: "RUNTIME_DOWNLOAD_FAILED"

// ROM updates must never bring back a cached runtime older than the newly flashed baseline.
internal fun compareVersion(left: String, right: String): Int {
    if (right.isEmpty()) return 1
    fun parts(text: String) = text.substringBefore('-').split('.').map { it.toInt() }
    for ((a, b) in parts(left).zip(parts(right))) if (a != b) return a.compareTo(b)
    if ('-' !in left || '-' !in right) return ('-' in right).compareTo('-' in left)
    val a = left.substringAfter('-').split('.')
    val b = right.substringAfter('-').split('.')
    for ((x, y) in a.zip(b)) {
        if (x == y) continue
        if (x.toLongOrNull() != null && y.toLongOrNull() != null) return x.toLong().compareTo(y.toLong())
        if (x.toLongOrNull() != null) return -1
        if (y.toLongOrNull() != null) return 1
        return x.compareTo(y)
    }
    return a.size.compareTo(b.size)
}
