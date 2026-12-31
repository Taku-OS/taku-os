package org.agentos.agent.home.feed

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileNotFoundException

/**
 * Device-local Agent access to the home feed:
 * `content call --uri content://org.agentos.agent.home-feed --method feed/list --arg '{}'`.
 * Every method calls the same [FeedRepository] operation the home screen uses.
 * The Feed is shared owner data, not a collection of per-UID cards. Only trusted callers may
 * use it; an App Permission Center scope grant does not confer ownership of another card.
 */
class HomeFeedProvider : ContentProvider() {
  override fun onCreate() = true

  override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
    val out = Bundle()
    val callerUid = Binder.getCallingUid()
    val appCtx = context
    if (appCtx == null || !org.agentos.agent.home.TakuCallerAccess.isTrusted(appCtx, callerUid)) {
      out.putString("result", JSONObject().put("ok", false).put("code", "PERMISSION_DENIED").put("message", "Home feed requires a trusted caller").toString())
      return out
    }
    val identity = Binder.clearCallingIdentity()
    try {
      val ctx = context ?: throw FeedException("UNAVAILABLE", "provider not attached")
      if (method == "feed/generate") {
        val result = FeedGeneration.generate(ctx, arg)
        out.putString("result", JSONObject().put("ok", true).put("result", result).toString())
        return out
      }
      val p = if (arg.isNullOrBlank()) JSONObject() else JSONObject(arg)
      val repo = FeedRepository.get(ctx)
      val invitation = method in CARD_OPERATIONS && id(p).startsWith(MemoryFeed.PREFIX)
      if (invitation) repo.awaitInvitations()
      val result: Any = when (method) {
        "feed/list" -> { awaitFirstPage(repo); repo.snapshot() }
        "feed/projects" -> { repo.awaitInvitations(); repo.projects() }
        "feed/connector-actions" -> connectorActions(repo, p)
        "feed/get" -> {
          if (!invitation) awaitFirstPage(repo)
          val card = repo.card(id(p)) ?: throw FeedException("NOT_FOUND", "no loaded card ${id(p)}")
          JSONObject().put("card", card.json).put("pinned", repo.state.value.pins.any { it.id == card.id })
            .put("removed", repo.isRemoved(card.id))
        }
        "feed/load-more" -> { repo.loadMore(); awaitIdle(repo); repo.snapshot() }
        "feed/remove" -> repo.remove(id(p), ORIGIN)
        "feed/restore" -> repo.restore(id(p), ORIGIN)
        "feed/pin" -> repo.pin(id(p), ORIGIN, if (p.has("index")) p.getInt("index") else null)
        "feed/unpin" -> repo.unpin(id(p), ORIGIN)
        "feed/reorder-pins" -> {
          val ids = p.optJSONArray("ids")?.strings() ?: throw FeedException("INVALID_ARGUMENT", "ids is required")
          if (ids.any { it.startsWith(MemoryFeed.PREFIX) }) repo.awaitInvitations()
          repo.reorderPins(ids, ORIGIN)
        }
        "feed/publish" -> repo.publishCard(p.optJSONObject("card") ?: throw FeedException("INVALID_ARGUMENT", "card is required"), ORIGIN,
          if (p.has("unlessRemovedSince")) p.getLong("unlessRemovedSince") else null, if (p.has("replaces")) p.getString("replaces") else null,
          p.optBoolean("restores"))
        "feed/retract" -> repo.retract(id(p), ORIGIN)
        "feed/action" -> runBlocking {
          val values = if (!p.has("values")) JSONObject() else p.optJSONObject("values")
            ?: throw FeedException("INVALID_ARGUMENT", "values must be an object")
          FeedActions.dispatch(ctx, id(p), p.optString("actionId").ifBlank { throw FeedException("INVALID_ARGUMENT", "actionId is required") },
            values, FeedOrigin.ofCaller(callerUid, Process.myUid()), SeenCard(if (p.has("publication")) p.getString("publication") else null, if (p.has("revision")) p.getLong("revision") else null))
        }
        "feed/ask-taku" -> runBlocking { FeedActions.askAbout(ctx, id(p), ORIGIN) }
        "feed/reset" -> repo.reset(ORIGIN)
        else -> throw FeedException("UNKNOWN_METHOD", "unknown method $method")
      }
      out.putString("result", JSONObject().put("ok", true).put("result", result).toString())
    } catch (e: FeedException) {
      out.putString("result", JSONObject().put("ok", false).put("code", e.code).put("message", e.message).toString())
    } catch (e: Exception) {
      out.putString("result", JSONObject().put("ok", false).put("code", "INVALID_ARGUMENT").put("message", e.message ?: e.javaClass.simpleName).toString())
    } finally {
      Binder.restoreCallingIdentity(identity)
    }
    return out
  }

  // The system Broker can call this provider but cannot read a platform app's FIFO.
  // Reuse the stream snapshot and cursor, projecting only the fields needed for accounting.
  private fun connectorActions(repo: FeedRepository, p: JSONObject): JSONObject {
    val after = p.opt("after") as? String ?: throw FeedException("INVALID_ARGUMENT", "after is required")
    val start = if (after == "0") FeedStart.Beginning else FeedStart.After(FeedCursor.parse(after))
    val filter = FeedEventFilter(FeedCardFilter.Prefix("rec.connector."), FeedOrigin.GUI)
    // revision: the card publication acted on, so an action on a card that was since replaced is not applied to the new one.
    val fields = arrayOf("cardId", "at", "op", "origin", "actionId", "phase", "intentType", "revision")
    val events = JSONArray()
    fun page(cursor: String, more: Boolean) = JSONObject().put("events", events)
      .put("nextCursor", cursor).put("hasMore", more)
    repo.openEventReader(FeedEventRequest(start, false, filter)).use { reader ->
      while (true) {
        when (val read = reader.next()) {
          is FeedRepository.EventRead.Checkpoint -> return page(read.through.toString(), false)
          FeedRepository.EventRead.End -> throw FeedException("STATE_READ_FAILED", "Missing Feed checkpoint")
          is FeedRepository.EventRead.Event -> {
            val event = read.stored
            if (event.byteCount !in 1L..1048576L) throw FeedException("STATE_READ_FAILED", "Invalid event size")
            val bytes = ByteArray(event.byteCount.toInt())
            var offset = 0
            while (offset < bytes.size) {
              val chunk = reader.chunk(event, offset.toLong())
              if (chunk.isEmpty()) throw FeedException("STATE_READ_FAILED", "Incomplete Feed event")
              chunk.copyInto(bytes, offset)
              offset += chunk.size
            }
            val frame = JSONObject(bytes.toString(Charsets.UTF_8))
            events.put(JSONObject(frame, fields))
            if (events.length() == 64) return page(frame.getString("cursor"), true)
          }
        }
      }
    }
  }

  private fun id(p: JSONObject) = p.optString("id").also { if (!FeedCard.isValidId(it)) throw FeedException("INVALID_ARGUMENT", "id is required") }

  private fun awaitFirstPage(repo: FeedRepository) { repo.ensureLoaded(); awaitIdle(repo) }

  private fun awaitIdle(repo: FeedRepository) {
    val deadline = SystemClock.elapsedRealtime() + 5_000
    while (repo.state.value.loading && SystemClock.elapsedRealtime() < deadline) Thread.sleep(20)
  }


  override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
    val callerUid = Binder.getCallingUid()
    val appCtx = context
    if (appCtx == null || !org.agentos.agent.home.TakuCallerAccess.isTrusted(appCtx, callerUid)) {
      throw FileNotFoundException("PERMISSION_DENIED: Home feed events require a trusted caller")
    }
    val identity = Binder.clearCallingIdentity()
    try {
      if (mode != "r") throw FeedException("INVALID_ARGUMENT", "Feed events are read-only")
      val request = FeedEventRequest.parse(uri.toString())
      val ctx = context ?: throw FeedException("UNAVAILABLE", "provider not attached")
      return FeedEventStreams.open(FeedRepository.get(ctx), request)
    } catch (e: FeedException) {
      throw FileNotFoundException("${e.code}: ${e.message}")
    } catch (_: Exception) {
      throw FileNotFoundException("STREAM_OPEN_FAILED: Could not open Feed events")
    } finally {
      Binder.restoreCallingIdentity(identity)
    }
  }

  override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? =
    throw UnsupportedOperationException("Use content call; see feed/list")
  override fun getType(uri: Uri) = if (uri.authority == FeedEventRequest.AUTHORITY && uri.path == "/events") "application/x-ndjson" else "application/json"
  override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("Use feed/publish")
  override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = throw UnsupportedOperationException()
  override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = throw UnsupportedOperationException("Use feed/remove")

  private companion object {
    val ORIGIN = FeedOrigin.AGENT
    val CARD_OPERATIONS = setOf("feed/get", "feed/pin", "feed/unpin", "feed/remove", "feed/restore", "feed/action", "feed/ask-taku")
  }
}
