package org.agentos.agent.home.cards

import org.json.JSONArray
import org.json.JSONObject

/** The model never supplies executable edges in the skeleton, or a replacement graph in a logic chunk. */
internal object Hydration {
  private val inputs = mapOf("NumberInput" to "value", "Segmented" to "value", "Switch" to "on",
    "Checklist" to "checked", "Pager" to "index", "LevelTrack" to "value")
  private val buttons = setOf("Button", "IconButton", "Link", "SlideToAct")
  private fun JSONObject.ids() = keys().asSequence().toList()
  private fun JSONObject.only(vararg allowed: String) {
    for (key in ids()) require(key in allowed) { "意外字段 $key" }
  }

  private fun literal(value: Any?) {
    when (value) {
      is JSONObject -> for (key in value.ids()) {
        require(!key.startsWith('$')) { "布局不能包含表达式 $key" }
        literal(value.get(key))
      }
      is JSONArray -> for (i in 0 until value.length()) literal(value.get(i))
    }
  }

  fun skeleton(raw: JSONObject): JSONObject {
    raw.only("summary", "root", "elements")
    literal(raw)
    val elements = JSONObject(raw.getJSONObject("elements").toString())
    val values = JSONObject()
    val actions = JSONObject()
    val root = raw.getString("root")
    val paths = JSONArray()
    for (id in elements.ids()) {
      val node = elements.getJSONObject(id)
      node.only("type", "props", "children", "intent")
      if (!node.has("children")) node.put("children", JSONArray())
      val type = node.getString("type")
      val prop = inputs[type]
      if (prop == null && type !in buttons) continue
      require(id.matches(Regex("[A-Za-z0-9_-]{1,64}"))) { "控件名称无效 $id" }
      val props = node.getJSONObject("props")
      if (prop != null) {
        val path = "/ui/$id"
        paths.put(path)
        values.put(id, props.opt(prop) ?: JSONObject.NULL)
        props.put(prop, JSONObject().put("\$bindState", path))
      }
    }
    for (id in elements.ids()) {
      val node = elements.getJSONObject(id)
      val type = node.getString("type")
      val purpose = node.remove("intent") as? String
      if (type !in buttons && type !in inputs) continue
      require(type !in buttons || !purpose.isNullOrBlank()) { "$id 缺少操作说明" }
      val event = when (type) {
        "SlideToAct" -> "complete"
        "Switch" -> "press"
        in inputs -> "change"
        else -> "press"
      }
      val params = JSONObject().put("actionId", id)
      if (type in buttons && paths.length() > 0) params.put("select", paths)
      node.put("on", JSONObject().put(event, JSONObject().put("action", "dispatch").put("params", params)))
      actions.put(id, JSONObject().put("label", purpose ?: id).put("pending", true).put("intent", JSONObject().put("type", "none")))
    }
    // Reachability is checked by the catalog. Header and layout nodes alone have no body to show.
    require(elements.ids().any { id ->
      val node = elements.getJSONObject(id)
      when (node.getString("type")) {
        "Column", "Row", "Inset", "AppHeader", "Spacer", "Pager" -> false
        "Text" -> node.getJSONObject("props").optString("text").trim().let { it.isNotEmpty() && it != raw.optString("summary").trim() }
        else -> true
      }
    }) { "缺少卡片正文或控件" }
    val spec = JSONObject().put("root", root).put("elements", elements)
    return JSONObject().put("summary", raw.getString("summary")).put("actions", actions)
      .put("ui", JSONObject().put("catalog", "taku-feed-1").put("spec", spec).put("state", JSONObject().put("ui", values)))
  }

  /** Each line extends the last validated prefix. Later handlers cannot redefine shared state or a prior handler. */
  fun attach(base: JSONObject, chunk: JSONObject, first: Boolean): JSONObject {
    if (first) chunk.only("state", "bindings", "actions") else chunk.only("actions")
    val card = JSONObject(base.toString())
    val ui = card.getJSONObject("ui")
    val elements = ui.getJSONObject("spec").getJSONObject("elements")
    val actions = card.getJSONObject("actions")
    if (chunk.has("state")) {
      val state = chunk.getJSONObject("state")
      state.only("ui")
      val values = ui.getJSONObject("state").getJSONObject("ui")
      val added = state.optJSONObject("ui") ?: JSONObject()
      for (key in added.ids()) {
        if (values.has(key)) require(values.get(key).toString() == added.get(key).toString()) { "输入初值不一致 $key" }
        else values.put(key, added.get(key))
      }
    }
    if (chunk.has("bindings")) {
      val bindings = chunk.getJSONObject("bindings")
      for (id in bindings.ids()) {
        val node = elements.getJSONObject(id)
        val changes = bindings.getJSONObject(id)
        for (prop in changes.ids()) {
          // A restated input binding must name exactly the path the control already owns.
          if (prop == inputs[node.getString("type")]) {
            val binding = changes.getJSONObject(prop)
            require(binding.length() == 1 && binding.optString("\$bindState") == "/ui/$id") { "输入路径不一致 $id" }
            continue
          }
          require(prop in setOf("text", "label", "tone", "value", "index", "count", "trailing", "progress")) { "不能修改 $id.$prop" }
          val expr = changes.getJSONObject(prop)
          require(expr.length() == 1 && (expr.has("\$state") || expr.has("\$template"))) { "$id.$prop 需要数据绑定" }
          node.getJSONObject("props").put(prop, expr)
        }
      }
    }
    val handlers = chunk.getJSONObject("actions")
    for (id in handlers.ids()) {
      val action = actions.getJSONObject(id)
      require(action.optBoolean("pending")) { "重复操作 $id" }
      val intent = handlers.getJSONObject(id)
      val type = elements.getJSONObject(id).getString("type")
      val kind = intent.getString("type")
      require(kind == "local" || type == "SlideToAct" && kind == "task") { "$id 只允许本地操作，后台任务需要滑动确认" }
      action.remove("pending")
      action.put("intent", intent)
    }
    return card
  }

  fun complete(content: JSONObject) {
    val actions = content.getJSONObject("actions")
    val elements = content.getJSONObject("ui").getJSONObject("spec").getJSONObject("elements")
    for (id in actions.ids()) if (actions.getJSONObject(id).optBoolean("pending")) {
      require(elements.getJSONObject(id).getString("type") in inputs) { "缺少操作 $id" }
      actions.getJSONObject(id).remove("pending")
    }
  }
}
