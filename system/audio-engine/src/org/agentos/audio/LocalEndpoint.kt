// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import okhttp3.Call
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSource
import org.json.JSONObject
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * The address of a model server in the user's own network. The broker checked its form when it was saved;
 * here every address a name resolves to is checked again, on each connection, because a name can start to
 * lead elsewhere. There is no proxy and no redirect, so a key goes nowhere else either. The way there is TLS;
 * plain HTTP is only for a server on the phone itself, as res/xml/network_security_config.xml also has it.
 *
 * [credential] reads the key the user saved for this address, null for a server that needs none. It is asked
 * once for each connection, never on the main thread.
 */
internal class LocalEndpoint(address: String, private val modelName: String, private val credential: () -> String? = { null },
    lookup: (String) -> List<InetAddress> = Dns.SYSTEM::lookup) {
    private val realtime = address.trim().startsWith("wss://", ignoreCase = true)
    private val base: HttpUrl = address.trim().let { if(realtime) "https" + it.drop(3) else it }.toHttpUrlOrNull()
        ?.takeIf { it.username.isEmpty() && it.password.isEmpty() && it.query == null && modelName.isNotBlank() && (it.isHttps || it.host in ON_THIS_PHONE) && !farLiteral(it.host) }
        ?.let { url -> url.newBuilder().encodedPath(url.encodedPath.removeSuffix("/chat/completions").ifEmpty { "/" }).build() }
        ?: throw AudioFailure("PROVIDER_NOT_CONFIGURED", "Enter the address of your model server again in Taku Audio")
    /** Speaks the realtime protocol over TLS; any other address is a chat server asked turn by turn. */
    val isRealtime get() = realtime

    private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .dns(object : Dns {
            override fun lookup(hostname: String) = lookup(hostname).filter { if(base.isHttps) near(it) else it.isLoopbackAddress }.ifEmpty { throw UnknownHostException("not in a private network") }
        })
        .connectTimeout(4, TimeUnit.SECONDS).pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(if(realtime) 0 else 30, TimeUnit.SECONDS).build()

    val realtimeClient get() = client

    fun realtimeRequest(): OmniEndpoint = object : OmniEndpoint {
        override fun request() = Request.Builder().url(base.newBuilder().setQueryParameter("model", modelName).build()).authorized(credential()).build()
        override fun cancel() = Unit
    }

    fun model(): LocalModel = object : LocalModel {
        private val key by lazy(credential)
        /** Also the lock that [closed] is decided under: a request is either cancelled by [close] or never made. */
        private val calls = HashSet<Call>()
        private var closed = false

        private fun call(path: String, body: JSONObject?): Call {
            val chat = base.newBuilder().apply {
                if(base.encodedPath == "/") encodedPath("/v1")
                addPathSegments(path)
            }.build()
            return client.newCall(Request.Builder().url(chat).apply { body?.let { post(it.toString().toRequestBody("application/json".toMediaType())) } }.authorized(key).build())
                .also { synchronized(calls) { if(closed) throw IOException("The call to the model server has ended"); calls += it } }
        }

        override fun check() = call("models", null).run {
            execute().use { response ->
                val list = JSONObject(response.checked().limited()).optJSONArray("data")
                    ?: throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "The address is not a model server")
                val names = (0 until list.length()).map { list.optJSONObject(it)?.optString("id") }
                if(modelName !in names) throw AudioFailure("PROVIDER_REJECTED", "The server does not have that model")
            }
        }

        override fun ask(request: JSONObject): LocalModel.Answer {
            val call = call("chat/completions", request)
            return object : LocalModel.Answer {
                override fun read(part: (JSONObject) -> Unit) = call.execute().use { response ->
                    if(request.has("tools") && response.code in REFUSES_TOOLS && "tool" in response.peekBody(MAX_ERROR_BYTES).string()) throw LocalToolsRefused()
                    parts(response.checked().body!!.source(), part)
                }
                override fun close() { call.cancel(); synchronized(calls) { calls -= call } }
            }
        }

        override fun close() { synchronized(calls) { closed = true; calls.toList() }.forEach(Call::cancel) }
    }

    private fun parts(source: BufferedSource, part: (JSONObject) -> Unit) {
        var left = MAX_ANSWER_BYTES
        while(true) {
            val line = source.readUtf8LineStrict(minOf(left, MAX_LINE_BYTES))
            left -= line.length + 1
            if(left <= 0) throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "The model server sent too much")
            val data = line.substringAfter("data:", "").trim()
            if(data == "[DONE]") return
            if(data.isEmpty()) continue
            val event = JSONObject(data)
            if(event.optJSONObject("error") != null) throw AudioFailure("PROVIDER_REJECTED", "The model server reported an error")
            event.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")?.let(part)
        }
    }

    private fun Request.Builder.authorized(key: String?) = apply { if(key != null) header("Authorization", "Bearer $key") }

    private fun Response.checked(): Response = when(code) {
        in 200..299 -> this
        401, 403 -> throw AudioFailure("PROVIDER_AUTH_FAILED", "The model server refused the key, or wants one")
        429 -> throw AudioFailure("PROVIDER_RATE_LIMITED", "The model server is busy")
        // It is loading the model, or something in between cannot reach it.
        in 500..599 -> throw IOException("HTTP $code")
        else -> throw AudioFailure("PROVIDER_REJECTED", "The model server refused the request")
    }

    private fun Response.limited(): String {
        val buffer = Buffer()
        val source = body!!.source()
        while(source.read(buffer, 8192) >= 0) if(buffer.size > MAX_LINE_BYTES) throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "The model server sent too much")
        return buffer.readUtf8()
    }

    companion object {
        private const val MAX_LINE_BYTES = 256 * 1024L
        private const val MAX_ANSWER_BYTES = 1024 * 1024L
        private const val MAX_ERROR_BYTES = 4096L
        private val REFUSES_TOOLS = setOf(400, 422, 500, 501)
        private val ON_THIS_PHONE = setOf("localhost", "127.0.0.1")

        /**
         * Inside the unique local range, but served by a cloud to its own machines: AWS (instances and pods), Google
         * Cloud, Oracle Cloud and Scaleway. LocalLiveEndpoint in the broker holds the same list.
         */
        private val CLOUD_METADATA = listOf("fd00:ec2::254", "fd00:ec2::23", "fd20:ce::254", "fd00:c1::a9fe:a9fe", "fd00:42::42").map(InetAddress::getByName)

        /** An address, not a name, that may not be used. OkHttp connects to an address without asking [Dns]. */
        private fun farLiteral(host: String) = (':' in host || host.all { it.isDigit() || it == '.' }) &&
            !runCatching { near(InetAddress.getByName(host)) }.getOrDefault(false)

        /** 100.64/10 is left out: carriers share it, and Alibaba Cloud serves its metadata there. */
        fun near(address: InetAddress): Boolean {
            // Link-local addresses belong to devices that were given none, and to the metadata services of clouds.
            if(address.isLinkLocalAddress || address.isMulticastAddress || address.isAnyLocalAddress) return false
            return address.isLoopbackAddress || address.isSiteLocalAddress ||
                address is Inet6Address && address.address[0].toInt() and 0xfe == 0xfc && address !in CLOUD_METADATA
        }
    }
}
