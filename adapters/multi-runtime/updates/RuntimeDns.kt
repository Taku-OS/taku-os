package org.taku.acphost

import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

/**
 * FlClash may return only synthetic IPv4 addresses. Never dial those addresses.
 * Only the fixed release hosts can be looked up again, over the phone's current
 * route. Query the host name alone, without paths, account data or release IDs.
 */
internal object RuntimeDns {
    private val hosts = setOf("nightly.taku.ai", "downloads.claude.ai", "storage.googleapis.com")
    private const val MAX_BYTES = 65536

    fun needsLookup(host: String, port: Int, answers: List<InetAddress>) =
        port == 443 && host in hosts && answers.isNotEmpty() && answers.all { ip ->
            val b = ip.address
            ip is Inet4Address && (b[0].toInt() and 255) == 198 && b[1].toInt() in 18..19
        }

    fun lookup(host: String): List<InetAddress> {
        if (host !in hosts) throw IOException("RUNTIME_ADDRESS_REFUSED")
        val url = URL("https://1.1.1.1/dns-query?type=A&name=$host")
        val connection = url.openConnection() as HttpsURLConnection
        try {
            connection.connectTimeout = 8000
            connection.readTimeout = 8000
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/dns-json")
            if (connection.responseCode != 200) throw IOException("RUNTIME_DOWNLOAD_FAILED")
            return parse(host, connection.inputStream.use { it.readNBytes(MAX_BYTES + 1) })
        } finally {
            connection.disconnect()
        }
    }

    // Validate the whole answer. Do not accept unrelated records, a second
    // question, an alias loop, or input that would require another DNS lookup.
    fun parse(host: String, body: ByteArray): List<InetAddress> {
        try {
            require(body.size <= MAX_BYTES)
            val reply = JSONObject(String(body, Charsets.UTF_8))
            // A temporary server failure or truncated reply should use the updater's retry schedule.
            if (reply.get("Status") == 2 || reply.get("TC") == true) throw IOException("RUNTIME_DOWNLOAD_FAILED")
            require(reply.get("Status") == 0 && reply.get("TC") == false)
            val questions = reply.getJSONArray("Question")
            require(questions.length() == 1)
            val question = questions.getJSONObject(0)
            require(question.get("type") == 1 && name(question, "name") == host)
            val answers = reply.getJSONArray("Answer")
            require(answers.length() in 1..32)
            val aliases = mutableMapOf<String, String>()
            val addresses = mutableMapOf<String, MutableList<InetAddress>>()
            for (i in 0 until answers.length()) {
                val record = answers.getJSONObject(i)
                val owner = name(record, "name")
                when (record.get("type")) {
                    5 -> require(aliases.put(owner, name(record, "data")) == null)
                    1 -> {
                        val parts = record.getString("data").split('.')
                        require(parts.size == 4)
                        val bytes = ByteArray(4) { j ->
                            val octet = parts[j].toInt()
                            require(octet in 0..255 && octet.toString() == parts[j])
                            octet.toByte()
                        }
                        addresses.getOrPut(owner) { mutableListOf() }.add(InetAddress.getByAddress(host, bytes))
                    }
                    else -> throw IOException("RUNTIME_ADDRESS_REFUSED")
                }
            }
            var owner = host
            val visited = mutableSetOf<String>()
            while (owner in aliases) {
                require(visited.add(owner))
                owner = aliases.getValue(owner)
            }
            require(visited.size == aliases.size && addresses.keys == setOf(owner))
            return addresses.getValue(owner).distinct()
        } catch (failure: IOException) {
            throw failure
        } catch (_: Exception) {
            throw IOException("RUNTIME_ADDRESS_REFUSED")
        }
    }

    private fun name(record: JSONObject, key: String): String {
        val value = (record.get(key) as String).removeSuffix(".").lowercase()
        require(value.length in 1..253 && value.split('.').all { label ->
            label.length in 1..63 && label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
        })
        return value
    }
}
