package org.agentos.live.handoff

import android.content.Context
import org.agentos.agent.home.ScreenState
import org.agentos.agent.home.assistant.SystemTakuLive
import org.agentos.live.TakuLiveHost
import org.agentos.live.auth.SecretStore
import org.agentos.live.local.LanPermission
import org.agentos.live.service.SessionNotice
import org.json.JSONArray
import org.json.JSONObject

/** Only a successfully authenticated, reusable Mac pairing enters the encrypted store.
 * A phone's one-time invitation is neither retained here nor returned by ordinary reads. */
internal object HandoffPairing {
    private const val KEY = "handoff.peer.v1"
    const val MAX_CODE = 128
    const val MAX_PEERS = 3

    fun saved(context: Context): Boolean = SecretStore(context).read(KEY) != null

    private fun available(app: Context): Boolean {
        val state = Handoff.state.value
        return !SystemTakuLive.active.value && state.canAddPeer && ScreenState.usable(app) && LanPermission.granted(app)
    }

    fun invite(context: Context, mic: Boolean): Boolean {
        val app = context.applicationContext
        if (!available(app)) return false
        TakuLiveHost.get(app).controller
        Handoff.invite(app, mic)
        HandoffConnectionService.start(app)
        return Handoff.state.value.inviting
    }

    fun activate(context: Context, code: String, mic: Boolean): Boolean {
        val app = context.applicationContext
        if (!available(app)) return false
        val store = SecretStore(app)
        val secret = code.trim().ifBlank { store.read(KEY) ?: return false }
        if (!Handoff.validCode(secret)) return false
        TakuLiveHost.get(app).controller
        if (secret.startsWith("taku1:")) {
            if (Handoff.state.value.peers.any { it.id == "mac" }) return false
            Handoff.onPaired = {
                Handoff.onPaired = null
                runCatching { store.write(KEY, secret) }.onFailure {
                    SessionNotice.show(app, "已连接，未能保存配对。下次请再次扫码。")
                }
            }
        }
        Handoff.enable(app, secret, mic)
        HandoffConnectionService.start(app)
        return Handoff.state.value.connecting
    }

    fun disconnect(context: Context, forget: Boolean = false) {
        // Fence capture before switching back to standalone mode (where canAct becomes true).
        if (Handoff.state.value.enabled && SystemTakuLive.active.value) SystemTakuLive.stop()
        Handoff.onPaired = null
        Handoff.disable()
        if (forget) SecretStore(context).clear(KEY)
    }

    fun status(context: Context): JSONObject {
        val state = Handoff.state.value
        val quiet = TakuLiveHost.current?.controller?.quiet() ?: state.quiet(LiveFacts())
        return describe(state, saved(context), TakuLiveHost.current?.controller?.waitingForHandoff == true)
            .put("relayRequested", state.enabled && Handoff.wantsMic)
            .put("refusal", state.refusal)
            .put("quiet", JSONObject().put("code", quiet.code).put("detail", quiet.detail))
            .put("events", Handoff.journal.recent(30))
    }

    fun describe(state: HandoffState, saved: Boolean, waiting: Boolean): JSONObject =
        JSONObject()
            .put("enabled", state.enabled)
            .put("saved", saved)
            .put("connected", state.connected)
            .put("connecting", state.connecting)
            .put("inviting", state.inviting)
            .put("meshReady", state.meshReady)
            .put("waitingForHandoff", waiting)
            .put("role", state.role)
            .put("peer", state.peer)
            .put("peers", JSONArray().apply {
                for (peer in state.peers) put(JSONObject().put("id", peer.id).put("name", peer.displayName()))
            })
            .put("selfId", state.selfId)
            .put("selfName", state.localName())
            .put("ownerId", state.ownerId)
            .put("relayAllowed", state.mic)
            .put("error", state.error)
}
