package org.agentos.agent.home.cards

import org.agentos.agent.home.feed.WebCards
import org.json.JSONObject

/** The whole card as one ordinary page from one answer. The texts in assets/page are the ones that were measured, word for word. */
internal class PageAuthor(val model: CardModel, private val described: Collection<JSONObject>, private val text: (String) -> String) {
  fun instructions() = text("page.txt")+text("design.txt")+"\nSources, each with an example that shows only the shape, never real content:\n"+sources(described)

  /** What is asked: a new card, or a change to the page [before]. */
  fun prompt(request: String, before: JSONObject?) =
    if (before == null) request else text("edit.txt")+"\nThe page:\n"+written(before)+"\n\nThe request: "+request

  companion object {
    /** How a new card is written: as a plain page, or of parts and by the authors of layout and behavior. The first is the default. */
    val ROUTES = listOf(AuthorRoute.PAGE,"parts")

    fun written(doc: JSONObject) = "<title>${doc.getString("title")}</title>\n${doc.getString("html")}\n"+
      doc.optString("css").let { if (it.isBlank()) "" else "<style>$it</style>\n" }+
      (if (doc.isNull("script")) "" else "<script${if (doc.optBoolean("module")) " type=module" else ""}>${doc.getString("script")}</script>")

    /** What [reply] of [WebCards.page] makes of the card [before]. Null when it is no card. */
    fun document(reply: JSONObject, before: JSONObject?, request: String): JSONObject? {
      val script = reply.getString("script")
      if (reply.getBoolean("empty") && script.isBlank()) return null
      return JSONObject().put("format",WebCards.PAGE).put("title",reply.getString("title").ifBlank { before?.getString("title") ?: request }.take(80))
        .put("size",reply.getString("size").takeIf { it in listOf("large","medium","small") } ?: "large")
        .put("html",reply.getString("html")).put("css",reply.getString("css")).put("script",script.ifBlank { null }).put("module",reply.getBoolean("module"))
        .put("unmet",reply.getJSONArray("unmet"))
        // An older build reads these of every card. The page asks for its sources itself, and [WebCards.amend] keeps what it asked for.
        .put("initial",JSONObject()).put("actions",JSONObject()).put("needs",JSONObject())
    }

    /** One line for each source of the phone: an example, and the names, units and codes of its fields. */
    fun sources(described: Collection<JSONObject>): String {
      // These two are about other things than the phone's own readings.
      val last = listOf("memory.query","shortcut.result")
      return (described.filter { it.getString("id") !in last }+last.mapNotNull { id -> described.firstOrNull { it.getString("id") == id } }).joinToString("\n",transform=::line)
    }

    private fun line(source: JSONObject): String {
      val value = source.getJSONObject("valueSchema")
      val units = units(source)
      val notes = notes(value,"").map { it+units[it.substringBefore(' ')].orEmpty() }
      val args = source.getJSONObject("argsSchema")
      val required = args.optJSONArray("required")?.let { all -> List(all.length()) { all.getString(it) } }.orEmpty()
      val fields = args.getJSONObject("properties")
      val takes = fields.keys().asSequence().map { key ->
        val field = fields.getJSONObject(key)
        val said = field.optString("description")
        key+(if (key in required) " (required)" else " (optional)")+(if (said.isNotEmpty()) ": "+said.trimEnd('.') else if (field.has("const")) " = "+json(field.get("const")) else "")
      }.joinToString("; ")
      return source.getString("id")+" ("+source.getString("title")+value.optString("description").let { if (it.isEmpty()) "" else ": $it" }+") "+
        json(source.getJSONArray("examples").get(0))+(if (notes.isEmpty()) "" else " "+notes.joinToString("; ")+".")+(if (takes.isEmpty()) "" else " Args $takes.")
    }

    private fun json(value: Any): String = WebAuthor.plain(if (value is String) JSONObject.quote(value) else value.toString())

    private fun notes(schema: JSONObject, before: String): List<String> {
      val fields = schema.optJSONObject("properties") ?: return emptyList()
      return fields.keys().asSequence().flatMap { key ->
        val field = fields.getJSONObject(key)
        val path = before+key
        val title = field.optString("title")
        val said = field.optString("description")
        val codes = field.optJSONArray("oneOf")?.let { all -> List(all.length()) { all.getJSONObject(it) } }.orEmpty()
        val note = when {
          codes.isNotEmpty() && codes.all { it.has("const") } ->
            if (codes.size < 16) path+" "+codes.joinToString(", ") { json(it.get("const"))+" "+it.getString("title") } else path+": "+said.ifEmpty { title }
          field.optString("type") in listOf("object","array") -> null
          title.isNotEmpty() && title != key -> "$path $title"
          said.isNotEmpty() && key != "accuracy" -> "$path: $said"
          else -> null
        }
        listOfNotNull(note)+notes(field,"$path.")+(field.optJSONObject("items")?.let { notes(it,"$path[].") }.orEmpty())
      }.toList()
    }

    private fun units(source: JSONObject): Map<String,String> {
      val fields = source.optJSONObject("display")?.optJSONArray("fields") ?: return emptyMap()
      return (0 until fields.length()).map(fields::getJSONObject).filter { it.optString("unit").isNotEmpty() || it.optDouble("per",0.0) != 0.0 }.associate { field ->
        val per = field.optDouble("per",0.0)
        val unit = field.optString("unit")
        field.getString("path").drop(1).replace('/','.') to
          if (per == 0.0) " $unit" else " (÷${if (per < 1000) field.get("per").toString() else "1e9"} = $unit)"
      }
    }
  }
}
