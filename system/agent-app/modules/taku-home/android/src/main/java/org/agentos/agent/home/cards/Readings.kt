package org.agentos.agent.home.cards

import org.json.JSONArray
import org.json.JSONObject

/** The phone's sources that a request asks for. Which there are, and how their values read, comes from the directory. */
internal class Readings(sources: Collection<JSONObject>) {
  /** One value of a source. */
  class Field(source: String, val display: JSONObject) {
    val alias = source.replace('.','_')
    val path: String = display.getString("path")
    val key = question(source)+"-"+path.trim('/').replace(Regex("[^A-Za-z0-9]"),"-")
    val variable = key.replace('-','_')
    val name: String = display.getString("name")
    val means: String = display.getString("means")
    val per = display.optDouble("per",1.0)
    val percent = display.optString("unit") == "%"
    /** Something to calculate with. */
    val number = !display.has("words") && display.optString("as").let { it.isEmpty() || it == "duration" } && (display.has("unit") || display.has("unitAt") || display.has("of") || display.has("as"))
  }

  private class Source(val id: String, val display: JSONObject, spec: JSONObject) {
    val title: String = display.getString("title")
    val fields = display.optJSONArray("fields")?.let { all -> List(all.length()) { Field(id,all.getJSONObject(it)) } }.orEmpty()
    /** What a request for the source in general means. */
    val main = display.optJSONArray("main")?.let { all -> List(all.length()) { i -> fields.first { it.path == all.getString(i) } } }.orEmpty()
    val rows: JSONObject? = display.optJSONObject("rows")
    /** What only the request can say, such as a place: arg, means and missing. */
    val asks: JSONObject? = display.optJSONObject("asks")
    val required = spec.getJSONArray("required").let { all -> List(all.length()) { all.getString(it) } }
    val form: String = asks?.let { spec.getJSONObject("properties").getJSONObject(it.getString("arg")).optString("description") }.orEmpty()
    val question = question(id)
    val alias = id.replace('.','_')
    val means get() = if (rows != null) display.getString("means") else fields.joinToString { it.means }
  }

  /** A source that wants an argument nobody can be asked for cannot be bound. */
  private val sources = sources.mapNotNull { spec -> spec.optJSONObject("display")?.let { Source(spec.getString("id"),it,spec.getJSONObject("argsSchema")) } }
    .filter { it.required.all { arg -> arg == it.asks?.optString("arg") } }

  /** All it can show, so that a request for something else is not taken for one of these. */
  val noun = "readings and lists the phone can get ("+this.sources.joinToString { it.title+(if (it.asks == null) "" else " of a place, which the card asks for when the request names none") }+")"

  fun questions(): JSONObject = JSONObject().also { all ->
    for (source in sources) {
      all.put("source_"+source.question,statement("The card must show, or calculate with, ${if (source.rows == null) "a reading" else "a list"} the phone has: ${source.title} (${source.means}). "+
        "False if the user will type or press this in, did not ask for it, or it would only help to find something else. Words like now or today alone do not ask for it."))
      if (source.fields.size > 1) for (field in source.fields) all.put("field_"+field.key,statement("The request asks for this value from the phone: ${field.means} (${field.name})."))
    }
    if (sources.any { it.rows != null }) {
      all.put("rows_order",JSONObject().put("type","choice").put("instructions","If the card shows a list from the phone, in which order?").put("criteria",JSONObject()
        .put("none","no order asked for").put("newest","newest or latest first").put("oldest","oldest first")
        .put("largest","largest, longest or most used first").put("smallest","smallest or shortest first")))
      all.put("rows_one",statement("Of a list from the phone only a single entry is asked for, such as the next, the latest or the most used one."))
    }
  }

  /** What [chosen] binds. A reading nobody asked for would be read and shown, so more than one, or one [beside] other parts, has to be sure. */
  inner class Bound(private val chosen: Choices, beside: Boolean) {
    private val picked: List<Pair<Source,List<Field>>> = sources.filter { chosen.on("source_"+it.question) }.let { likely ->
      chosen.surest(likely,!beside) { "source_"+it.question }
    }.map { source -> source to if (source.fields.size <= 1) source.fields else chosen.surest(source.fields,source.main.isEmpty()) { "field_"+it.key }.ifEmpty { source.main } }

    val any get() = picked.isNotEmpty()
    val fields get() = picked.flatMap { it.second }
    val aliases get() = picked.map { it.first.alias }
    val title get() = picked.singleOrNull()?.let { (source,fields) -> fields.singleOrNull()?.name ?: source.title } ?: picked.joinToString("和") { it.first.title }
    private val asking get() = picked.map { it.first }.filter { it.asks != null }

    /** What the request has to say before these can be read, as properties of a JSON schema. */
    val words: List<Pair<String,JSONObject>> get() = asking.map { source ->
      source.alias to Part.fields("named" to Part.text("${source.asks!!.getString("means")}, only its name, spelled as in the request, empty if it names none"),
        "value" to Part.text(source.form+" Empty when named is empty."))
    }

    val needs = JSONObject()
    val items = JSONArray()
    val unmet = JSONArray()
    private val html = StringBuilder()
    /** By itself it can be a square card. */
    val compact get() = picked.size == 1 && picked[0].first.rows == null && fields.size <= 2 && unmet.length() == 0

    /** [words] is null until they are written. */
    fun build(words: JSONObject?, said: Said, alone: Boolean): String {
      val values = StringBuilder()
      var count = 0
      for ((source,fields) in picked) {
        val asks = source.asks
        val answer = asks?.let { words?.getJSONObject(source.alias) }
        val named = answer?.getString("named")?.trim().orEmpty()
        if (asks != null && words != null && (named.isEmpty() || said.asked.none { named in it } || answer!!.getString("value").isBlank())) {
          val missing = asks.getString("missing")
          unmet.put(JSONObject().put("request",source.title).put("reason",missing))
          html.append("<section>${Part.head(source.title)}<p class=\"part-missing\">${Part.escape(missing)}</p></section>")
          continue
        }
        needs.put(source.alias,JSONObject().put("source",source.id).put("args",JSONObject().apply { if (named.isNotEmpty()) put(asks!!.getString("arg"),answer!!.getString("value").trim()) }))
        val rows = source.rows
        if (rows != null) {
          val id = "rows-"+source.question
          val order = chosen.pick("rows_order").takeIf { it != "none" && chosen.sureOf("rows_order") >= Choices.LIKELY }
          items.put(JSONObject().put("source",source.alias).put("id",id).put("rows",rows).put("order",order ?: if (rows.has("size") && rows.opt("size") == rows.opt("order")) "largest" else "none")
            .put("most",if (chosen.on("rows_one")) 1 else said.rows?.takeIf { picked.size == 1 } ?: ROWS))
          html.append("<section>${Part.head(source.title)}<ol id=\"$id\" class=\"part-rows\"><li>–</li></ol></section>")
        }
        for (field in fields) {
          val look = when { !field.percent -> "value"; alone && picked.size == 1 && fields.size == 1 -> "ring"; else -> "bar" }
          val id = "reading-"+field.key
          items.put(JSONObject().put("source",source.alias).put("id",id).put("display",field.display).put("look",look))
          val name = "<span>${Part.escape(listOf(named,field.name).filter(String::isNotEmpty).joinToString(" "))}</span>"
          val value = "<p><b>–</b><small></small></p>"
          values.append(when (look) {
            "ring" -> "<div id=\"$id\" class=\"part-reading part-ring\"><svg viewBox=\"0 0 122 122\" aria-hidden=\"true\"><circle cx=\"61\" cy=\"61\" r=\"56\"></circle><circle cx=\"61\" cy=\"61\" r=\"56\" pathLength=\"100\"></circle></svg>$value$name<i class=\"part-bar\"><i></i></i></div>"
            "bar" -> "<div id=\"$id\" class=\"part-reading\">$name$value<i class=\"part-bar\"><i></i></i></div>"
            else -> "<div id=\"$id\" class=\"part-reading\">$name$value</div>"
          })
          count++
        }
      }
      if (count > 0) html.insert(0,"<div class=\"part-readings${if (count == 1) " part-one" else ""}\">$values</div>")
      return html.toString()
    }
  }

  companion object {
    private const val ROWS = 5
    private fun question(source: String) = source.replace('.','-')
    fun statement(text: String): JSONObject = JSONObject().put("type","noul").put("instructions",text)
  }
}
