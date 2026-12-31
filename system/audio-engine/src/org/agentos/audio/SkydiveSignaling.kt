// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONObject
import java.io.Closeable

/** One offer traded for one answer. [answer] blocks; [close] ends it from another thread. */
internal interface SkydiveExchange : Closeable {
    fun answer(): String
}

/** The broker holds the ChatGPT login and talks to the service. Neither the login nor an address passes through here. */
internal class BrokerSkydiveExchange(offer: JSONObject) : SkydiveExchange {
    private val operation = EngineConfig.Control(offer.put("op", "exchangeSkydiveOffer"))

    override fun answer(): String = try {
        operation.use { it.execute().getString("answerSdp") }
    } catch(error: AudioFailure) {
        throw AudioFailure(callCode(error.code), error.message.orEmpty())
    }

    override fun close() = operation.close()

    companion object {
        /** The broker's answer in the words every Live provider ends a call with. Only an unreachable service is worth another try. */
        fun callCode(code: String): String = when(code) {
            "LOGIN_REQUIRED" -> "PROVIDER_NOT_CONFIGURED"
            "REFRESH_FAILED", "FORBIDDEN", "ACCOUNT_CHANGED" -> "PROVIDER_AUTH_FAILED"
            "RATE_LIMITED" -> "PROVIDER_RATE_LIMITED"
            "BUSY" -> "RESOURCE_BUSY"
            "NETWORK_ERROR" -> "NETWORK_FAILED"
            "INVALID_SDP", "INVALID_ARGUMENT" -> "PROVIDER_PROTOCOL_ERROR"
            else -> code
        }
    }
}
