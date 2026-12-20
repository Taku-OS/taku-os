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

    private fun settings(app: Context) = TakuLiveHost.get(app).settings

    /** Pairing is part of 多设备接续: with the switch off this phone neither invites nor joins. */
    private fun available(app: Context): Boolean {
        val state = Handoff.state.value
        return settings(app).current.continuity && !SystemTakuLive.active.value && state.canAddPeer &&
            ScreenState.usable(app) && LanPermission.granted(app)
    }

    /**
     * The one switch. On: this phone may pair, stays linked, reconnects to its saved Mac and can be handed
     * control. Off: it leaves the group, and a Live session running for the group ends here.
     * False when an Agent asks for on before the user ever switched it on.
     */
    fun setContinuity(context: Context, enabled: Boolean, byUser: Boolean): Boolean {
        val app = context.applicationContext
        val store = settings(app)
        if (byUser) store.setContinuityByUser(enabled) else if (!store.setContinuityByAgent(enabled)) return false
        Handoff.journal.note("continuity", "on" to enabled, "by" to if (byUser) "user" else "agent")
        if (!enabled) disconnect(app) else restore(app)
        return true
    }

    /** With the switch on and a Mac remembered, link up again without being asked. Safe to call at any time. */
    fun restore(context: Context) {
        val app = context.applicationContext
        if (!settings(app).current.continuity || Handoff.state.value.enabled || !saved(app)) return
        if (!LanPermission.granted(app) || SystemTakuLive.active.value) return
        Handoff.journal.note("restore", "how" to "saved_mac")
        // Not a new pairing: the user made this one. So it does not need the phone unlocked.
        connect(app, "")
    }

    fun invite(context: Context): Boolean {
        val app = context.applicationContext
        if (!available(app)) return false
        TakuLiveHost.get(app).controller
        Handoff.invite(app)
        HandoffConnectionService.start(app)
        return Handoff.state.value.inviting
    }

    fun activate(context: Context, code: String): Boolean {
        val app = context.applicationContext
        if (!available(app)) return false
        return connect(app, code)
    }

    private fun connect(app: Context, code: String): Boolean {
        val store = SecretStore(app)
        val secret = code.trim().ifBlank { store.read(KEY) ?: return false }
        if (!Handoff.validCode(secret)) return false
        TakuLiveHost.get(app).controller
        if (secret.startsWith("taku1:")) {
            if (Handoff.state.value.peers.any { it.id == "mac" }) return false
            Handoff.onPaired = null
            if (code.isNotBlank()) Handoff.onPaired = {
                Handoff.onPaired = null
                runCatching { store.write(KEY, secret) }.onFailure {
                    SessionNotice.show(app, "已连接，未能保存配对。下次请再次扫码。")
                }
            }
        }
        Handoff.enable(app, secret, restoring = code.isBlank())
        HandoffConnectionService.start(app)
        return Handoff.state.value.let { it.connecting || it.reconnecting }
    }

    fun disconnect(context: Context, forget: Boolean = false) {
        // Fence capture before switching back to standalone mode (where canAct becomes true).
        if (Handoff.state.value.enabled && SystemTakuLive.active.value) SystemTakuLive.stop()
        Handoff.onPaired = null
        Handoff.disable()
        if (forget) SecretStore(context).clear(KEY)
    }

    fun status(context: Context): JSONObject {
        val host = TakuLiveHost.current
        val settings = host?.settings?.current ?: org.agentos.live.data.TakuLiveSettings(context).current
        val state = Handoff.state.value.let {
            if (host == null) it.copy(selfMuted = settings.handoffMuted, singleSession = settings.singleSession) else it
        }
        val quiet = host?.controller?.quiet() ?: state.quiet(LiveFacts())
        return describe(state, saved(context), host?.controller?.waitingForHandoff == true)
            .put("continuity", settings.continuity)
            .put("continuityConsent", settings.continuityConsent)
            .put("refusal", state.refusal)
            .put("quiet", JSONObject().put("code", quiet.code).put("detail", quiet.detail))
            .put("events", Handoff.journal.recent(30))
    }

    fun describe(state: HandoffState, saved: Boolean, waiting: Boolean): JSONObject =
        JSONObject()
            .put("enabled", state.enabled)
            .put("refusalDeviceId", state.refusalDeviceId)
            .put("saved", saved)
            .put("connected", state.connected)
            .put("connecting", state.connecting)
            .put("reconnecting", state.reconnecting)
            .put("inviting", state.inviting)
            .put("meshReady", state.meshReady)
            .put("waitingForHandoff", waiting)
            .put("role", state.role)
            .put("peer", state.peer)
            .put("peers", JSONArray().apply {
                for (peer in state.peers) put(JSONObject().put("id", peer.id).put("name", peer.displayName()).put("slot", peer.slot)
                    .put("muted", peer.muted ?: JSONObject.NULL)
                    .put("keepsMic", state.keepsMic(peer.id)))
            })
            .put("selfId", state.selfId)
            .put("selfName", state.localName())
            .put("selfSlot", state.selfSlot)
            .put("selfMuted", state.selfMuted)
            .put("ownerMuted", state.ownerMuted ?: JSONObject.NULL)
            .put("listening", state.listening)
            .put("keepsMic", state.keepsMic(state.selfId))
            .put("pendingTargetId", state.pendingTargetId)
            .put("confirmationTargetId", state.confirmationTargetId)
            .put("confirmationId", state.confirmationId)
            .put("canCancel", state.canCancel)
            .put("ownerId", state.ownerId)
            // The phone the model sees and operates while the holder keeps listening. Empty: the holder itself.
            .put("bodyId", state.bodyId)
            .put("bodySlot", when (state.bodyId) {
                "" -> -1
                state.selfId -> state.selfSlot
                else -> state.peers.singleOrNull { it.id == state.bodyId }?.slot ?: -1
            })
            .put("takingOver", state.takingOver)
            .put("holderLost", state.holderLost)
            .put("error", state.error)
}
