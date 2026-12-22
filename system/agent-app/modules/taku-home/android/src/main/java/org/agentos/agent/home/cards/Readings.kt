package org.agentos.agent.home.cards

import org.json.JSONArray
import org.json.JSONObject

/** The phone's sources that a request asks for. Which there are, and how their values read, comes from the directory. */
internal class Readings(sources: Collection<JSONObject>) {
  /** One value of a source: its place in the source's JSON Schema, and [how] it is written. */
  class Field(source: String, how: JSONObject, schema: JSONObject) {
    val display = coded(how,schema)
    val alias = source.replace('.','_')
    val path: String = how.getString("path")
    private val about = at(schema,path)
    val key = question(source)+"-"+path.trim('/').replace(Regex("[^A-Za-z0-9]"),"-")
    val variable = key.replace('-','_')
    val name: String = about.getString("title")
    val means: String = about.getString("description")
    val per = display.optDouble("per",1.0)
    val percent = display.optString("unit") == "%"
    /** What a formula gets it in, or null when only the reading says so. */
    val unit: String? = if (display.optString("as") == "duration") "ms" else if (display.has("unitAt")) null else display.optString("unit")
    /** Something to calculate with. */
    val number = !display.has("codes") && display.optString("as").let { it.isEmpty() || it == "duration" } && (display.has("unit") || display.has("unitAt") || display.has("of") || display.has("as"))
  }

  private class Source(val id: String, val display: JSONObject, spec: JSONObject) {
    private val values = spec.getJSONObject("valueSchema")
    val title: String = values.getString("title")
    val fields = display.optJSONArray("fields")?.let { all -> List(all.length()) { Field(id,all.getJSONObject(it),values) } }.orEmpty()
    /** What a request for the source in general means. */
    val main = display.optJSONArray("main")?.let { all -> List(all.length()) { i -> fields.first { it.path == all.getString(i) } } }.orEmpty()
    val rows: JSONObject? = display.optJSONObject("rows")?.let { rows ->
      val row = at(values,rows.getString("path")).getJSONObject("items")
      JSONObject(rows.toString()).put("name",coded(rows.getJSONObject("name"),row))
        .put("detail",JSONArray(rows.getJSONArray("detail").let { all -> List(all.length()) { coded(all.getJSONObject(it),row) } }))
    }
    /** Path of what the values turned out to be about. */
    val about = display.optString("about")
    /** What only the request can say, such as a place: arg and missing. */
    val asks: JSONObject? = display.optJSONObject("asks")
    private val args = spec.getJSONObject("argsSchema")
    val required = args.getJSONArray("required").let { all -> List(all.length()) { all.getString(it) } }
    fun wants(arg: String): String = args.getJSONObject("properties").getJSONObject(arg).optString("description")
    val question = question(id)
    val alias = id.replace('.','_')
    val means get() = if (rows != null) values.getString("description") else fields.joinToString { it.means }
  }

  /** A source that wants an argument nobody can be asked for cannot be bound. */
  private val sources = sources.mapNotNull { spec -> spec.optJSONObject("display")?.let { Source(spec.getString("id"),it,spec) } }
    .filter { it.asks != null || it.required.isEmpty() }

  /** All it can show, so that a request for something else is not taken for one of these. */
  val noun = "readings and lists the phone can get ("+this.sources.joinToString { it.title+(if (it.rows == null) "" else ": "+it.means)+(if (it.asks == null) "" else " of a place, which the card asks for when the request names none") }+")"

  fun questions(): JSONObject = JSONObject().also { all ->
    for (source in sources) {
      // The first alone also takes what is only needed on the way, a clock for a calendar. The second alone takes what is merely related.
      all.put("source_"+source.question,statement("The card must show, or calculate with, ${if (source.rows == null) "a reading" else "a list"} the phone has: ${source.title} (${source.means}). "+
        "False if the user will type or press this in, or did not ask for it. Words like now or today alone do not ask for it."))
      all.put("wanted_"+source.question,statement("The user names this and wants to see it on the card, or have it calculated with: ${source.title} (${source.means}). False for anything that is only needed to look up another thing."))
      if (source.fields.size > 1) for (field in source.fields) all.put("field_"+field.key,statement("The request asks for this value from the phone: ${field.means} (${field.name})."))
      // Asked in general, a source shows its main values and not the one that sounds most like the request.
      if (source.main.isNotEmpty()) for (field in source.fields) all.put("named_"+field.key,statement("The request names this value in particular, more than ${source.title} in general: ${field.means} (${field.name})."))
    }
    if (sources.any { it.rows != null }) {
      all.put("rows_order",JSONObject().put("type","choice").put("instructions","If the card shows a list from the phone, in which order?").put("criteria",JSONObject()
        .put("none","no order asked for").put("newest","newest or latest first").put("oldest","oldest first")
        .put("largest","largest, longest or most used first").put("smallest","smallest or shortest first")))
      all.put("rows_one",statement("Of a list from the phone only a single entry is asked for, such as the next, the latest or the most used one."))
    }
  }

  /** What [chosen] binds. A reading nobody asked for would be read and shown, so more than one, or one beside other [parts], has to be sure. */
  inner class Bound(private val chosen: Choices, private val parts: List<Part>) {
    private fun sure(source: Source): Double {
      val used = chosen.sure("source_"+source.question)
      val wanted = chosen.sure("wanted_"+source.question)
      // A calculation needs numbers the user does not ask to see.
      return if (Calculation in parts && wanted >= Choices.LIKELY && source.fields.any { it.number }) used else minOf(used,wanted)
    }
    private val picked: List<Pair<Source,List<Field>>> = sources.filter { sure(it) >= Choices.LIKELY }.let { likely ->
      likely.filter { sure(it) >= SURE }.ifEmpty { if (parts.isNotEmpty()) emptyList() else listOfNotNull(likely.maxByOrNull(::sure)) }
    }.map { source -> source to if (source.fields.size <= 1) source.fields else if (source.main.isNotEmpty() && source.fields.none { chosen.on("named_"+it.key) }) source.main else chosen.surest(source.fields,true) { "field_"+it.key } }

    val any get() = picked.isNotEmpty()
    val lists get() = picked.any { it.first.rows != null }
    val fields get() = picked.flatMap { it.second }
    val aliases get() = picked.map { it.first.alias }
    val title get() = picked.singleOrNull()?.let { (source,fields) -> fields.singleOrNull()?.name ?: source.title } ?: picked.joinToString("和") { it.first.title }
    private val asking get() = picked.map { it.first }.filter { it.asks != null }

    /** What the request has to say before these can be read, as properties of a JSON schema. */
    val words: List<Pair<String,JSONObject>> get() = asking.map { source ->
      source.alias to Part.fields(*source.required.map { it to Part.text(source.wants(it)+" Empty if the request names none.") }.toTypedArray())
    }

    /** What the request itself says, letter for letter. */
    private fun named(source: Source, words: JSONObject, said: Said) = words.getJSONObject(source.alias).getString(source.asks!!.getString("arg")).trim().takeIf { name -> name.isNotEmpty() && said.asked.any { name in it } }
    private fun blank(source: Source, words: JSONObject) = source.required.firstOrNull { words.getJSONObject(source.alias).getString(it).isBlank() }

    /** What was named without all that the source needs to find it. */
    fun left(words: JSONObject, said: Said): List<String> = asking.filter { named(it,words,said) != null }
      .mapNotNull { source -> blank(source,words)?.let { "An earlier answer left $it empty in ${source.alias}, although the request names ${named(source,words,said)}." } }

    val needs = JSONObject()
    val items = JSONArray()
    val unmet = JSONArray()
    private val html = StringBuilder()
    /** By itself it can be a square card. */
    val compact get() = picked.size == 1 && picked[0].first.rows == null && picked[0].first.about.isEmpty() && fields.size <= 2 && unmet.length() == 0

    /** [words] is null until they are written. */
    fun build(words: JSONObject?, said: Said, alone: Boolean): String {
      val values = StringBuilder()
      var count = 0
      for ((source,fields) in picked) {
        val asks = source.asks
        val named = if (asks == null || words == null) "" else named(source,words,said).orEmpty()
        if (named.isNotEmpty()) blank(source,words!!)?.let { throw Unfit("no $it for $named") }
        if (asks != null && words != null && named.isEmpty()) {
          val missing = asks.getString("missing")
          unmet.put(JSONObject().put("request",source.title).put("reason",missing))
          html.append("<section>${Part.head(source.title)}<p class=\"part-missing\">${Part.escape(missing)}</p></section>")
          continue
        }
        needs.put(source.alias,JSONObject().put("source",source.id).put("args",JSONObject().apply {
          if (named.isNotEmpty()) for (arg in source.required) put(arg,words!!.getJSONObject(source.alias).getString(arg).trim())
        }))
        if (source.about.isNotEmpty()) {
          // The name that was said, until the source has said what it found for it.
          val id = "about-"+source.question
          items.put(JSONObject().put("source",source.alias).put("id",id).put("about",source.about).put("said",named))
          values.append("<h3 id=\"$id\" class=\"part-about\">${Part.escape(named)}</h3>")
        }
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
          val name = "<span>${Part.escape(field.name)}</span>"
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
    /** How sure a reading is that is not the only thing on its card. */
    const val SURE = .8
    private const val ROWS = 5
    /** The schema of the value at a JSON Pointer, by the schema of the whole. */
    private fun at(schema: JSONObject, path: String): JSONObject = path.trim('/').split('/').fold(schema) { here,key ->
      key.toIntOrNull()?.let { here.getJSONArray("prefixItems").getJSONObject(it) } ?: here.getJSONObject("properties").getJSONObject(key)
    }
    /** [how] a value is written, with the words its schema has for codes. */
    private fun coded(how: JSONObject, schema: JSONObject) = JSONObject(how.toString()).apply { at(schema,getString("path")).optJSONArray("oneOf")?.let { put("codes",it) } }
    private fun question(source: String) = source.replace('.','-')
    fun statement(text: String): JSONObject = JSONObject().put("type","noul").put("instructions",text)
  }
}
