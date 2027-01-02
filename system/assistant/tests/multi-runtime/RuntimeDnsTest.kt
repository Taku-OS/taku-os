package org.agentos.lab

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import java.net.UnknownHostException
import org.taku.acphost.CheckedTransport
import org.taku.acphost.RuntimeDns

/** All DNS answers and sockets are local fixtures. */
internal object RuntimeDnsTest {
    private const val HOST = "nightly.taku.ai"
    private val publicIp = InetAddress.getByName("8.8.4.4")
    private val privateIp = InetAddress.getByName("10.0.0.2")
    private val synthetic = listOf("198.18.0.50", "198.19.255.254").map { InetAddress.getByName(it) }

    fun run() {
        for (host in listOf(HOST, "downloads.claude.ai", "storage.googleapis.com")) {
            request("https://$host/release", fallback = true, success = true)
        }
        request(system = listOf(publicIp), success = true)
        request(system = null)
        request(system = emptyList())
        request(system = listOf(privateIp))
        request(system = synthetic + publicIp)
        request(system = synthetic + privateIp)
        request("https://$HOST.example/release")
        request("https://$HOST:8443/release")
        request("http://$HOST/release")
        request(doh = null, fallback = true)
        request(doh = emptyList(), fallback = true)
        request(doh = synthetic, fallback = true)
        request(doh = listOf(publicIp, privateIp), fallback = true)
        testAnswers()
        println("Runtime DNS passed: synthetic answers, public destinations, TLS host and DNS response validation")
    }

    private fun request(
        target: String = "https://$HOST/release",
        system: List<InetAddress>? = synthetic,
        doh: List<InetAddress>? = listOf(publicIp),
        fallback: Boolean = false,
        success: Boolean = false,
    ) {
        val url = URL(target)
        val lookups = mutableListOf<String>()
        val connections = mutableListOf<Pair<InetAddress, Int>>()
        val tls = mutableListOf<Pair<String, Int>>()
        val transport = CheckedTransport(
            resolve = { system ?: throw UnknownHostException(it) },
            dnsFallback = { lookups += it; doh ?: throw IOException("offline") },
            connect = { address, port ->
                connections += address to port
                object : Socket() {
                    override fun getOutputStream() = ByteArrayOutputStream()
                    override fun getInputStream() = ByteArrayInputStream(
                        "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray())
                }
            },
            secure = { socket, host, port -> tls += host to port; socket },
        )
        val error = runCatching { transport.get(url, 0).use { check(it.code == 200) } }.exceptionOrNull()
        val context = "$target system=$system doh=$doh lookups=$lookups connections=$connections error=$error"
        check(if (success) error == null else error is IOException) { context }
        check(lookups == if (fallback) listOf(url.host) else emptyList()) { context }
        check(connections == if (success) listOf(publicIp to 443) else emptyList()) { context }
        check(tls == if (success) listOf(url.host to 443) else emptyList()) { context }
    }

    private fun testAnswers() {
        val question = """{"name":"$HOST.","type":1}"""
        val a = """{"name":"$HOST.","type":1,"data":"8.8.4.4"}"""
        val alias = """{"name":"$HOST.","type":5,"data":"cdn.example."}"""
        val other = a.replace(HOST, "cdn.example")
        fun reply(records: String, query: String = question) =
            """{"Status":0,"TC":false,"Question":[$query],"Answer":[$records]}"""
        fun parse(json: String) = RuntimeDns.parse(HOST, json.toByteArray())
        check(parse(reply(a)) == listOf(publicIp))
        check(parse(reply("$alias,$other")) == listOf(publicIp))
        val valid = reply(a)
        for (temporary in listOf(valid.replace("\"Status\":0", "\"Status\":2"), valid.replace("\"TC\":false", "\"TC\":true"))) {
            check(runCatching { parse(temporary) }.exceptionOrNull()?.message == "RUNTIME_DOWNLOAD_FAILED")
        }
        for (invalid in listOf(
            "{", reply(""), reply(a, "$question,$question"), reply(a, question.replace(HOST, "other.example")),
            reply(a, question.replace(":1", ":28")), valid.replace("\"Status\":0", "\"Status\":3"),
            valid.replace("8.8.4.4", "8.8.4.256"),
            reply("$a,$other"), reply(alias), reply("$alias,{\"name\":\"cdn.example.\",\"type\":5,\"data\":\"$HOST.\"}"),
            reply(List(33) { a }.joinToString(",")), valid + " ".repeat(65536),
        )) {
            check(runCatching { parse(invalid) }.exceptionOrNull()?.message == "RUNTIME_ADDRESS_REFUSED") { "Invalid DNS answer: ${invalid.take(150)}" }
        }
    }
}
