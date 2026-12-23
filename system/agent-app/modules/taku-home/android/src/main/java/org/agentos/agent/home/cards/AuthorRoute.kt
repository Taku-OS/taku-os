package org.agentos.agent.home.cards

import org.json.JSONArray
import org.json.JSONObject

/** One author of web cards and everything that is particular to asking it. Nothing else looks at a model's name. */
internal data class AuthorRoute(val role: String, val model: String, val provider: String?, val effort: String,
  /** html is streamed and shown while it is written, json and schema come whole. decision is a batch of typed answers. */
  val reply: String,
  /** An answer that takes longer counts as stalled and is asked for again. Null waits for the job's deadline. */
  val patienceMs: Long?,
  /** A layout author is offered the design library's components. Withdrawn by default, see "Why a simple counter is refused" in WEB-CARDS-PLAN.md. */
  val components: Boolean = false,
) {
  fun json(): JSONObject = JSONObject().put("role",role).put("model",model).put("provider",provider).put("effort",effort)
    .put("reply",reply).put("patienceMs",patienceMs)
    .put("components",components.takeIf { role == LAYOUT })

  companion object {
    const val LAYOUT = "layout"
    const val BEHAVIOR = "behavior"
    /** Says which prepared parts a card is made of. With [WORDS] it is asked before any layout author, see [PartsAuthor]. */
    const val CHOICE = "choice"
    /** Writes a plain page, all of a card in one answer, see [PageAuthor]. */
    const val PAGE = "page"
    /** Fills in the words and numbers of the parts. */
    const val WORDS = "words"
    /** 190 of 199 recorded answers of the fast model took under 4 s. The others stalled for up to 21 s (2026-12-22). */
    private const val PATIENCE_MS = 6_000L
    /**
     * An answer about parts that does not come by then is asked for again, once. Over the owner's phone three of four choices took
     * more than 1.8 s, and the answers of the other authors up to 4.4 s (2026-12-22, few of them). On a fast network it is under a second.
     */
    const val PARTS_MS = 5_000L

    /** As it was measured on 2026-12-23. */
    val page = AuthorRoute(PAGE,"meta/muse-ember-1.1","google-vertex","low","html",10_000L)

    /** [saved] with the default author of plain pages when it names none. */
    fun withPage(saved: JSONArray) = saved.apply { if ((0 until length()).none { getJSONObject(it).getString("role") == PAGE }) put(page.json()) }

    /**
     * In the order they are asked. The first of a role writes and repairs its own files. The second is asked once, when
     * the first has run out of rounds.
     */
    val defaults = listOf(
      AuthorRoute(CHOICE,"google/gemini-decision-2",null,"low","decision",PARTS_MS),
      AuthorRoute(WORDS,OpenRouterCardModel.MODEL,"cerebras","low","schema",PARTS_MS),
      AuthorRoute(LAYOUT,OpenRouterCardModel.MODEL,"cerebras","low","html",PATIENCE_MS),
      AuthorRoute(LAYOUT,OpenRouterCardModel.HELIUM,null,"low","html",null),
      AuthorRoute(BEHAVIOR,OpenRouterCardModel.MODEL,"cerebras","low","json",PATIENCE_MS),
      AuthorRoute(BEHAVIOR,OpenRouterCardModel.HELIUM,null,"low","json",null),
      page,
    )

    fun parse(array: JSONArray): List<AuthorRoute> {
      val routes = List(array.length()) { i ->
        val item = array.getJSONObject(i)
        require(item.keys().asSequence().all { it in setOf("role","model","provider","effort","reply","patienceMs","components") })
        val role = item.getString("role")
        val model = item.getString("model")
        val provider = if (item.isNull("provider")) null else item.getString("provider")
        val effort = item.getString("effort")
        val reply = item.getString("reply")
        val components = item.has("components") && item.getBoolean("components")
        val patience = if (item.isNull("patienceMs")) null else item.getLong("patienceMs")
        require(role == LAYOUT && reply in setOf("html","json","schema") || role == BEHAVIOR && reply == "json" ||
          role == PAGE && reply == "html" || role == CHOICE && reply == "decision" || role == WORDS && reply == "schema")
        require(!item.has("components") || role == LAYOUT)
        require(model.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.:-]+")) && model.length <= 120)
        require(provider == null || provider.matches(Regex("[A-Za-z0-9_.-]{1,64}")))
        require(effort in setOf("minimal","low","medium","high"))
        require(patience == null || patience in 1_000..WebAuthor.JOB_MS)
        AuthorRoute(role,model,provider,effort,reply,patience,components)
      }
      require(routes.count { it.role == LAYOUT } in 1..2 && routes.count { it.role == BEHAVIOR } in 1..2)
      require(routes.count { it.role == PAGE } <= 1)
      // Both or neither: without them every card is written as HTML.
      require(routes.count { it.role == CHOICE } == routes.count { it.role == WORDS } && routes.count { it.role == CHOICE } <= 1)
      return routes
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
