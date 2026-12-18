package org.agentos.live.handoff

import android.content.Context
import org.agentos.agent.home.ScreenState
import org.agentos.agent.home.assistant.SystemTakuLive
import org.agentos.live.TakuLiveHost
import org.agentos.live.auth.SecretStore
import org.agentos.live.local.LanPermission
import org.agentos.live.service.SessionNotice
import org.json.JSONObject

/** Private enrollment on the phone. Only an authenticated welcome persists the QR secret. */
internal object HandoffPairing {
    private const val KEY = "handoff.peer.v1"

    fun saved(context: Context): Boolean = SecretStore(context).read(KEY) != null

    fun activate(context: Context, code: String, mic: Boolean): Boolean {
        val app = context.applicationContext
        if (SystemTakuLive.active.value || Handoff.state.value.enabled ||
            !ScreenState.usable(app) || !LanPermission.granted(app)) return false
        val store = SecretStore(app)
        val secret = code.trim().ifBlank { store.read(KEY) ?: return false }
        if (Wire.parse(secret) == null) return false
        // Install ownership handlers before the first network event.
        TakuLiveHost.get(app).controller
        Handoff.onPaired = {
            Handoff.onPaired = null
            runCatching { store.write(KEY, secret) }.onFailure {
                SessionNotice.show(app, "已连接，未能保存配对。下次请再次扫码。")
            }
        }
        Handoff.enable(app, secret, mic)
        return true
    }

    fun disconnect(context: Context, forget: Boolean = false) {
        Handoff.onPaired = null
        Handoff.disable()
        if (forget) SecretStore(context).clear(KEY)
    }

    fun status(context: Context): JSONObject {
        val state = Handoff.state.value
        return JSONObject()
            .put("enabled", state.enabled)
            .put("saved", saved(context))
            .put("connected", state.connected)
            .put("role", state.role)
            .put("peer", state.peer)
            .put("relayAllowed", state.mic)
            .put("error", state.error)
    }
}

internal const val HANDOFF_TITLE = "多设备交接"

internal fun HandoffState.statusText(): String =
    when (role) {
        "host" -> "本机控制"
        // Never truncate the ownership verb behind a long machine name. The panel lists the full name.
        "standby" -> "Mac 控制"
        "transferring" -> "正在交接"
        "paused" -> "已暂停"
        "waiting" -> if (error == "disconnected") "正在重连" else "正在连接"
        else -> HANDOFF_TITLE
    }

internal fun handoffError(error: String): String? =
    when (error) {
        "" -> null
        "invalid" -> "配对码无效，请扫描 Mac 上的二维码。"
        "disconnected" -> "连接中断。请检查同一局域网和 Mac 上的配对状态。"
        "denied" -> "对方拒绝了请求，请检查设备的授权。"
        "busy" -> "对方正在使用，稍后再试。"
        "timeout" -> "设备未响应，交接已暂停。"
        else -> "暂时无法交接。请检查对方设备。"
    }
