package org.agentos.agent.home.feed

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.runBlocking
import org.agentos.agent.home.cards.LiveCards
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
      val result: Any = repo.webOperation(method,p,ORIGIN)?.also { response ->
        if (p.optBoolean("open") && response.has("placement") && method in setOf("feed/write","feed/place","feed/restore","feed/undo")) {
          org.agentos.agent.home.assistant.TakuLivePanels.opener(ctx)(response.getString("id"))
        }
      } ?: when (method) {
        "feed/panel" -> LiveCards.get(ctx).panel(p,ORIGIN)
        "feed/list" -> { awaitFirstPage(repo); repo.snapshot() }
        "feed/get" -> {
          awaitFirstPage(repo)
          val card = repo.card(id(p)) ?: throw FeedException("NOT_FOUND", "no loaded card ${id(p)}")
          val state = repo.cardState(card.id)
          JSONObject().put("card", card.json).put("pinned", repo.state.value.pins.any { it.id == card.id })
            .put("removed", repo.isRemoved(card.id))
            .put("state", state.opt("state")).put("stateRevision", state.opt("stateRevision"))
            .also { o -> repo.live(card.id)?.let { o.put("live", it.describe()) } }
        }
        "feed/authors" -> JSONObject().put("route",org.agentos.agent.home.assistant.SystemTakuLive.webRoute(ctx,p))
          .put("authors",org.agentos.agent.home.assistant.SystemTakuLive.webAuthors(ctx,p))
          .put("draftKeySaved",org.agentos.agent.home.assistant.SystemTakuLive.draftKey(ctx) != null)
        "feed/clearDraftKey" -> {
          org.agentos.agent.home.assistant.SystemTakuLive.saveDraftKey(ctx,null)
          JSONObject().put("draftKeySaved",false)
        }
        "feed/describe" -> JSONObject().put("catalog", "taku-feed-1").put("webEnabled",repo.web.enabled).put("webFormat","taku-web-1")
          .apply {
            if (repo.web.enabled) {
              put("authors",org.agentos.agent.home.assistant.SystemTakuLive.webAuthors(ctx))
              put("webComponents",repo.web.components)
              put("webInstructions",org.agentos.agent.home.cards.WebAuthor.instructions(repo.web))
              put("webBehavior",org.agentos.agent.home.cards.WebAuthor.LOGIC)
            }
          }
          .put("instructions", asset(ctx, "card")).put("finalizeInstructions", asset(ctx, "finalize"))
        "feed/skeleton" -> LiveCards.get(ctx).publish(p.getJSONObject("skeleton"), placement(p, required = false) ?: CardPlacement.PAGE, ORIGIN, p.optBoolean("manual"))
        "feed/hydrate" -> if (p.has("logic")) LiveCards.get(ctx).attach(id(p), p.getJSONObject("logic"), ORIGIN)
          else LiveCards.get(ctx).hydrate(id(p), ORIGIN)
        "feed/draft" -> LiveCards.get(ctx).request(
          p.optString("prompt"), p.optString("id").takeIf(String::isNotEmpty)?.also { id(p) }, placement(p, required = false),
          (p.opt("selected") as? String)?.takeIf(String::isNotBlank), ORIGIN,
        )
        "feed/retry" -> LiveCards.get(ctx).retry(id(p), ORIGIN)
        "feed/undo" -> LiveCards.get(ctx).undo(id(p), ORIGIN)
        "feed/discard" -> LiveCards.get(ctx).discard(id(p), ORIGIN)
        "feed/finalize" -> if (p.has("card")) LiveCards.get(ctx).attach(id(p),
          p.optJSONObject("card") ?: throw FeedException("INVALID_ARGUMENT", "card must be an object"), ORIGIN)
          else LiveCards.get(ctx).hydrate(id(p), ORIGIN)
        "feed/place" -> repo.livePlace(id(p), placement(p, required = true)!!, ORIGIN)
        "feed/state" -> repo.cardState(id(p))
        "feed/input" -> {
          if (!p.has("value")) throw FeedException("INVALID_ARGUMENT", "value is required")
          val path = p.optString("path").ifBlank { throw FeedException("INVALID_ARGUMENT", "path is required") }
          repo.cardInput(id(p), path, p.opt("value").takeIf { it != JSONObject.NULL }, ORIGIN).also {
            LiveCards.get(ctx).settle(listOf(id(p)), ORIGIN)
          }
        }
        "feed/load-more" -> { repo.loadMore(); awaitIdle(repo); repo.snapshot() }
        "feed/remove" -> repo.remove(id(p), ORIGIN).also { LiveCards.get(ctx).stop(id(p)) }
        "feed/restore" -> repo.restore(id(p), ORIGIN)
        "feed/pin" -> repo.pin(id(p), ORIGIN, if (p.has("index")) p.getInt("index") else null)
        "feed/unpin" -> repo.unpin(id(p), ORIGIN)
        "feed/reorder-pins" -> repo.reorderPins(p.optJSONArray("ids")?.strings() ?: throw FeedException("INVALID_ARGUMENT", "ids is required"), ORIGIN)
        "feed/publish" -> repo.publishCard(p.optJSONObject("card") ?: throw FeedException("INVALID_ARGUMENT", "card is required"), ORIGIN)
        "feed/retract" -> repo.retract(id(p), ORIGIN)
        "feed/action" -> runBlocking {
          val values = if (!p.has("values")) JSONObject() else p.optJSONObject("values")
            ?: throw FeedException("INVALID_ARGUMENT", "values must be an object")
          FeedActions.dispatch(ctx, id(p), p.optString("actionId").ifBlank { throw FeedException("INVALID_ARGUMENT", "actionId is required") }, values, ORIGIN)
        }
        "feed/ask-taku" -> runBlocking { FeedActions.askAbout(ctx, id(p), ORIGIN) }
        "feed/reset" -> repo.reset(ORIGIN)
        else -> throw FeedException("UNKNOWN_METHOD", "unknown method $method")
      }
      out.putString("result", JSONObject().put("ok", true).put("result", result).toString())
    } catch (e: FeedException) {
      out.putString("result", JSONObject().put("ok", false).put("code", e.code).put("message", e.message)
        .put("expected", e.expected?.ifBlank { null }).put("fragment", e.fragment?.ifBlank { null }).toString())
    } catch (e: Exception) {
      out.putString("result", JSONObject().put("ok", false).put("code", "INVALID_ARGUMENT").put("message", e.message ?: e.javaClass.simpleName).toString())
    } finally {
      Binder.restoreCallingIdentity(identity)
    }
    return out
  }

  private fun id(p: JSONObject) = p.optString("id").also { if (!FeedCard.isValidId(it)) throw FeedException("INVALID_ARGUMENT", "id is required") }

  private fun placement(p: JSONObject, required: Boolean): CardPlacement? = when (val asked = p.optString("placement")) {
    "" -> if (required) throw FeedException("INVALID_ARGUMENT", "placement must be feed or page") else null
    else -> CardPlacement.entries.firstOrNull { it.wire == asked } ?: throw FeedException("INVALID_ARGUMENT", "placement must be feed or page")
  }

  /** What the models are told a card may contain: written at build time from the catalog. */
  private fun asset(context: android.content.Context, name: String): String = try {
    context.assets.open("feed/contract/$name-instructions.txt").bufferedReader().use { it.readText() }
  } catch (_: Exception) { throw FeedException("UNAVAILABLE", "the card instructions are not in this build") }

  private fun awaitFirstPage(repo: FeedRepository) { repo.ensureLoaded(); awaitIdle(repo) }

  private fun awaitIdle(repo: FeedRepository) {
    val deadline = System.currentTimeMillis() + 5_000
    while (repo.state.value.loading && System.currentTimeMillis() < deadline) Thread.sleep(20)
  }


  override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
    val callerUid = Binder.getCallingUid()
    val appCtx = context
    if (appCtx == null || !org.agentos.agent.home.TakuCallerAccess.isTrusted(appCtx, callerUid)) {
      throw FileNotFoundException("PERMISSION_DENIED: Home feed events require a trusted caller")
    }
    val identity = Binder.clearCallingIdentity()
    try {
      // Credentials travel on the trusted caller's pipe, never in an Intent, URI or process arguments.
      if (uri.path == "/draft-key" && mode in setOf("w","wt")) {
        val (reader,writer) = ParcelFileDescriptor.createReliablePipe()
        Thread {
          try {
            ParcelFileDescriptor.AutoCloseInputStream(reader).use { input ->
              val bytes = input.readNBytes(515)
              try {
                if (bytes.size < 515) org.agentos.agent.home.assistant.SystemTakuLive.saveDraftKey(appCtx,bytes.toString(Charsets.UTF_8))
              } finally { bytes.fill(0) }
            }
          } catch (_: Exception) { reader.close() }
        }.start()
        return writer
      }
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

  private companion object { val ORIGIN = FeedOrigin.AGENT }
}
