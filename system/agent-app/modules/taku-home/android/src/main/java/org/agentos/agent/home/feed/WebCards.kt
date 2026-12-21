package org.agentos.agent.home.feed

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** The same DB and Feed projection as native cards. Old APKs ignore both the switch and rows. */
internal class WebCards(private val store: FeedStore, private val changed: () -> Unit) {
  private val rows = LinkedHashMap<String,JSONObject>()
  private val db get() = store.writableDatabase
  @Volatile var enabled = false
    private set

  init {
    db.rawQuery("SELECT id,json FROM web_cards ORDER BY rowid",null).use { cur ->
      while (cur.moveToNext()) {
        val id = cur.getString(0)
        runCatching {
          val row = JSONObject(cur.getString(1))
          if (id == MODE) enabled = row.getBoolean("enabled") else rows[id] = row
        }
      }
    }
  }

  private fun save(id: String, obj: JSONObject) {
    val values = ContentValues().apply { put("id",id); put("json",obj.toString()) }
    if (db.update("web_cards",values,"id=?",arrayOf(id)) == 0) db.insertOrThrow("web_cards",null,values)
    if (id == MODE) enabled = obj.getBoolean("enabled") else rows[id] = obj
  }

  @Synchronized fun projection(): List<FeedCard> = if (!enabled) emptyList() else rows.values.filterNot { it.optBoolean("removed") }.map { row ->
    val doc = row.getJSONObject("card")
    val title = doc.getString("title")
    val place = CardPlacement.entries.single { it.wire == row.getString("placement") }
    FeedCard(row.getString("id"),"web","Taku",null,CardSpan.FULL,CardSurface.CARD,place,
      row.getLong("created").toDouble(),row.getLong("created"),null,false,title,
      Pin(title,null,null,PinIcon.Pixel("list"),null),emptyMap(),
      JSONObject().put("revision",row.getString("revision")).put("document",doc))
  }

  @Synchronized fun get(id: String): JSONObject? = rows[id]?.let { JSONObject(it.toString()) }

  @Synchronized fun record(id: String, revision: String, field: String, value: JSONObject) {
    val row = get(id) ?: return
    if (!enabled || row.optBoolean("removed") || row.optString("revision") != revision) return
    save(id,row.put(field,value))
  }

  fun call(method: String,p: JSONObject): JSONObject {
    val result = synchronized(this) {
      if (method == "feed/webMode") {
        if (p.has("enabled")) save(MODE,JSONObject().put("enabled",p.getBoolean("enabled")))
        JSONObject().put("enabled",enabled).put("ids",JSONArray(rows.keys))
      } else {
        if (!enabled) throw FeedException("WEB_DISABLED","网页卡片已关闭")
        val id = p.optString("id").ifEmpty { "live."+UUID.randomUUID().toString().take(12) }
        val old = get(id)
        val row = old ?: JSONObject().put("id",id).put("created",System.currentTimeMillis()).put("placement","page")
        if (p.has("base") && p.getString("base") != row.optString("revision")) throw FeedException("CONFLICT","卡片已更改")
        when (method) {
          "feed/get" -> return old ?: missing()
          "feed/state" -> return JSONObject().put("state",(old ?: missing()).getJSONObject("state"))
          "feed/skeleton" -> {
            if (p.has("id") && old == null) missing()
            val doc = p.getJSONObject("skeleton")
            validate(doc)
            row.put("card",doc).put("state",old?.optJSONObject("state") ?: doc.getJSONObject("initial"))
            row.put("removed",false)
          }
          "feed/place" -> if (old == null) missing()
          "feed/remove","feed/restore" -> (old ?: missing()).put("removed",method == "feed/remove")
          "feed/undo" -> {
            val previous = old?.optJSONObject("previous") ?: throw FeedException("NO_HISTORY","没有可撤销的更改")
            previous.keys().forEach { row.put(it,previous.get(it)) }
            if (!previous.has("previous")) row.remove("previous")
          }
          else -> throw FeedException("UNKNOWN_METHOD","不支持此操作")
        }
        if (method == "feed/place" || method == "feed/skeleton" && p.has("placement")) {
          val place = p.getString("placement")
          require(place == "page" || place == "feed")
          row.put("placement",place)
        }
        if (method != "feed/undo" && old != null) {
          val previous = get(id)!!
          previous.remove("ledger")
          previous.remove("status")
          previous.optJSONObject("previous")?.remove("previous")
          row.put("previous",previous)
        }
        row.put("revision",UUID.randomUUID().toString()).remove("ledger")
        row.put("status",JSONObject().put("phase","skeleton"))
        save(id,row)
        JSONObject().put("id",id).put("revision",row.getString("revision")).put("placement",row.getString("placement"))
      }
    }
    changed()
    return result
  }

  companion object {
    private const val MODE = "_enabled"
    private fun missing(): Nothing = throw FeedException("NOT_FOUND","找不到卡片")
    fun validate(doc: JSONObject) {
      require(doc.getString("format") == "taku-web-1" && doc.toString().toByteArray().size <= 128*1024)
      require(doc.getString("title").isNotBlank() && doc.getString("title").length <= 80)
      require(doc.getString("html").isNotBlank())
      doc.getJSONObject("initial")
      doc.getJSONArray("unmet")
      val needs = doc.getJSONObject("needs")
      require(needs.length() <= 4)
      needs.keys().forEach { name ->
        require(name.matches(Regex("[a-zA-Z][a-zA-Z0-9_]{0,39}")))
        val need = needs.getJSONObject(name)
        require(need.getString("source") in setOf("sensor.heading","usage.apps"))
        require(need.getString("mode") in setOf("read","watch","stream"))
      }
    }
  }
}
