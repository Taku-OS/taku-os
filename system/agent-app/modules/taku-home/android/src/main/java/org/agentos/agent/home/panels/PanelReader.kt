package org.agentos.agent.home.panels

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.withTimeoutOrNull
import org.agentos.agent.home.assistant.AgentGateway
import org.agentos.agent.home.assistant.GatewayException
import org.agentos.agent.shared.nsh.NshProject
import org.agentos.agent.shared.panels.MatterEventReader
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

/**
 * Reads what one Panel page shows: the directory record through the public Panel Interface, then its
 * NSH project or the matter it was pinned from through the Assistant gateway. Kept free of Android
 * types so the rules are testable; call off the main thread.
 */
internal class PanelReader(
  private val directory: PanelCall, private val gateway: PanelCall, private val pause: (Long) -> Unit = Thread::sleep,
) {
  private var verified = false

  fun read(panelId: String): PanelContent = try {
    if (!verified) {
      PanelDirectoryPages.verify(directory)
      verified = true
    }
    val detail = PanelDetail.parse(ask { directory.call("panels/get", JSONObject().put("panelId", panelId)) })
    PanelContent.Ready(detail, body(detail))
  } catch (e: PanelReadException) {
    if (e.code == "PANEL_NOT_FOUND") PanelContent.Missing else PanelContent.Failed(e.code)
  }

  private fun body(detail: PanelDetail): PanelBody {
    published("panel:${detail.panelId}")?.let { return it }
    // Such a record has no matter behind it, only the project that could not be read.
    if (detail.matterId.startsWith("nsh:")) return PanelBody.Unavailable
    val snapshot = ask { gateway.call("readMatter", JSONObject().put("matterId", detail.matterId)) }.optJSONObject("snapshot")
    val matter = PanelMatter.parse(snapshot, detail.matterId) ?: return PanelBody.Unavailable
    return PanelBody.Matter(if (matter.project != null) matter else matter.copy(publishedProject = published("panel:${matter.key}")?.project))
  }

  /** The project compiled for [presentationRef]; null when there is none or it cannot be read now. */
  private fun published(presentationRef: String): PanelBody.Project? {
    val view = try {
      ask { gateway.call("genui/views/get", JSONObject().put("presentationRef", presentationRef)) }
    } catch (_: PanelReadException) {
      return null
    }
    return NshProject.parse(view)?.let { PanelBody.Project(it, view.optString("fallbackText")) }
  }

  /**
   * One read; every way it can fail is a [PanelReadException]. The gateway refuses a call it has no
   * room for before running it, so that one is simply asked again.
   */
  private fun ask(read: () -> JSONObject): JSONObject {
    var attempt = 1
    while (true) {
      val failure = try {
        return read()
      } catch (e: PanelReadException) {
        e
      } catch (e: GatewayException) {
        PanelReadException(e.code, e.message)
      } catch (e: IOException) {
        // A large result comes as a stream, which breaks when the Assistant stops or restarts.
        PanelReadException("GATEWAY_UNAVAILABLE", e.message)
      } catch (e: JSONException) {
        PanelReadException("INVALID_RESPONSE", e.message)
      }
      if (failure.code != "BUSY" || attempt >= BUSY_ATTEMPTS) throw failure
      pause(BUSY_PAUSE_MS * attempt++)
    }
  }

  companion object {
    private const val BUSY_ATTEMPTS = 4
    private const val BUSY_PAUSE_MS = 150L

    fun of(context: Context): PanelReader {
      val gateway = AgentGateway(context.applicationContext.contentResolver)
      return PanelReader(PanelDirectory.get(context).interfaceCall, { action, params -> gateway.call(action, params) })
    }
  }
}

/**
 * Keeps a lease on [matterId] and hands its updates to [onUpdate] until cancelled. The lease is
 * what keeps the matter's sources refreshing, so only the panel the user looks at holds one. Each
 * lease starts with a full snapshot; a renewed or reopened one therefore misses nothing.
 */
internal suspend fun followMatter(context: Context, matterId: String, onUpdate: (PanelMatter) -> Unit) {
  while (true) {
    val expired = withTimeoutOrNull(LEASE_RENEWAL_MS) { matterUpdates(matterLease(context, matterId), matterId).collect { onUpdate(it) } } == null
    if (!expired) delay(LEASE_RETRY_MS)
  }
}

/**
 * The updates of [matterId] in [batches] of event lines. They are parsed off the collector's thread,
 * the page's: a running reply sends its whole text again and again. Every snapshot is complete, so
 * a slow collector gets only the latest.
 */
internal fun matterUpdates(batches: Flow<String>, matterId: String): Flow<PanelMatter> =
  batches.transform { batch ->
    for (line in batch.lineSequence().filter(String::isNotEmpty)) PanelMatter.parse(JSONObject(line).optJSONObject("snapshot"), matterId)?.let { emit(it) }
  }.flowOn(Dispatchers.Default).conflate()

private fun matterLease(context: Context, matterId: String): Flow<String> = callbackFlow {
  val reader = MatterEventReader(
    context.applicationContext.contentResolver, AgentGateway.AUTHORITY, Handler(Looper.getMainLooper()),
    UUID.randomUUID().toString(), JSONObject().put("matterIds", JSONArray().put(matterId)).toString(),
  ) { batch ->
    trySend(batch["events"] as String)
    if (batch["closed"] == true) close()
  }
  reader.start()
  awaitClose { reader.stop() }
}.buffer(Channel.UNLIMITED) // Dropping a batch could drop the only snapshot; the parser keeps up.

/** The Assistant ends a lease after 120 s; renewing earlier leaves no gap. */
private const val LEASE_RENEWAL_MS = 90_000L
private const val LEASE_RETRY_MS = 3_000L
