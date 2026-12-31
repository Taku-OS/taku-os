package org.agentos.assistant

import org.json.JSONObject

/** Stands in for the gateway's request rules, of which [PanelProtocol] needs these to be compiled; no panel request is parsed here. */
internal object AgentGatewayProtocol {
    const val MAX_REQUEST = 0

    fun matterIdentity(matterId: String): Unit = throw UnsupportedOperationException(matterId)

    fun request(method: String, arg: String): JSONObject = throw UnsupportedOperationException(method)
}
