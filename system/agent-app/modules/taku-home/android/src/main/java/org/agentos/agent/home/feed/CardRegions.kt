package org.agentos.agent.home.feed

import android.content.Context
import org.agentos.agent.home.MainThread
import org.agentos.agent.home.assistant.AgentGateway
import org.agentos.agent.home.widgets.HomeWidgetHost
import org.json.JSONObject

internal object CardRegions {
  fun execute(context: Context, card: JSONObject, params: JSONObject): JSONObject {
    val slot = params.getString("slot")
    val operation = params.getString("operation")
    val declaration = card.getJSONObject("card").getJSONObject("regions").getJSONObject(slot)
    if (declaration.getString("kind") == "widget") {
      return MainThread.call(onTimeout = { FeedException("BUSY","桌面忙") }) {
        val key = card.getString("id") + "/" + slot
        HomeWidgetHost.get(context).cardWidget(key,declaration.getString("provider"),operation)
      }
    }
    val allocation = declaration.getString("workspaceId")
    val gateway = AgentGateway(context.contentResolver)
    val screens = gateway.call("getWorkspaces",JSONObject().put("scope","home")).getJSONArray("screens")
    val target = (0 until screens.length()).map { screens.getJSONObject(it) }.singleOrNull {
      it.getString("allocationId") == allocation && !it.getBoolean("stopping")
    } ?: throw FeedException("UNAVAILABLE","工作区已结束")
    if (operation == "inspect") return JSONObject().put("allocationId",allocation).put("status",target.getString("status"))
    if (operation != "open") throw FeedException("INVALID_ARGUMENT","只支持打开工作区")
    val request = JSONObject().put("source","home")
    for (key in listOf("allocationId","threadId","screenKey","generation")) request.put(key,target.getString(key))
    return gateway.call("openWorkspace",request)
  }
}
