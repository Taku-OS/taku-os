package org.agentos.agent.home.cards

import org.json.JSONArray
import org.json.JSONObject

internal data class LayoutRoute(val model: String, val provider: String?, val effort: String, val structured: Boolean) {
  fun json() = JSONObject().put("model",model).put("provider",provider).put("effort",effort).put("structured",structured)

  companion object {
    /** One fast author that repairs its own files. A second route in the setting makes the first round a race. */
    val defaults = listOf(LayoutRoute(OpenRouterCardModel.MODEL,"cerebras","low",false))

    fun parse(array: JSONArray): List<LayoutRoute> {
      require(array.length() in 1..3)
      return List(array.length()) { i ->
        val item = array.getJSONObject(i)
        require(item.keys().asSequence().all { it in setOf("model","provider","effort","structured") })
        val model = item.getString("model")
        val provider = if (item.has("provider")) item.getString("provider") else null
        val effort = item.getString("effort")
        require(model.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.:-]+")) && model.length <= 120)
        require(provider == null || provider.matches(Regex("[A-Za-z0-9_.-]{1,64}")))
        require(effort in setOf("minimal","low","medium","high"))
        LayoutRoute(model,provider,effort,item.get("structured") as? Boolean ?: throw IllegalArgumentException("structured must be boolean"))
      }
    }

    fun schema(sources: Collection<JSONObject>): JSONObject {
      val schema = JSONObject("""{
        "type":"object","additionalProperties":false,
        "required":["format","title","size","html","css","initial","actions","needs","regions","presentation","unmet"],
        "properties":{
          "format":{"type":"string","enum":["taku-web-1"]},"title":{"type":"string"},"size":{"type":"string","enum":["large","medium","small"]},
          "html":{"type":"string"},"css":{"type":"string"},"initial":{"type":"object"},
          "actions":{"type":"object","additionalProperties":{"type":"object","additionalProperties":false,
            "required":["capability","label"],"properties":{"label":{"type":"string"},
              "capability":{"type":"string"},"args":{"type":"object"}}}},
          "needs":{"type":"object"},"regions":{"type":"object","additionalProperties":{"type":"object"}},
          "presentation":{"type":"string"},"unmet":{"type":"array","items":{"type":"object","additionalProperties":false,
            "properties":{"request":{"type":"string"},"reason":{"type":"string"}},"required":["request","reason"]}}
        }
      }""")
      schema.getJSONObject("properties").getJSONObject("actions").getJSONObject("additionalProperties").getJSONObject("properties")
        .getJSONObject("capability").put("enum",JSONArray(org.agentos.agent.home.feed.WebCards.CAPABILITIES))
      val variants = sources.map { source ->
        val args = source.getJSONObject("argsSchema")
        val required = JSONArray().put("source")
        if (args.getJSONArray("required").length() > 0) required.put("args")
        val id = JSONObject().put("type","string").put("enum",JSONArray().put(source.getString("id")))
        JSONObject().put("type","object").put("additionalProperties",false).put("required",required)
          .put("properties",JSONObject().put("source",id).put("args",args).put("snapshot",JSONObject().put("type","boolean")))
      }
      val needs = schema.getJSONObject("properties").getJSONObject("needs")
      if (variants.isEmpty()) needs.put("maxProperties",0)
      else needs.put("additionalProperties",JSONObject().put("anyOf",JSONArray(variants)))
      return schema
    }
  }
}
