package org.agentos.agent.shared.nsh

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * What became of the builds this app was given, on its way to Taku Assistant. Each event of a build is a
 * receipt of its own, stored until it is answered, so none is lost to a gateway that is away or an app
 * that ends, and none stands in for another. One presentation's receipts arrive in the order they were
 * made: a first frame means nothing before the adoption it belongs to.
 *
 * [later] runs a task after a delay in milliseconds, one at a time and never on the calling thread.
 */
class NshReceipts internal constructor(
  private val store: SharedPreferences,
  private val reports: NshProjectReports,
  private val later: (Long, Runnable) -> Unit,
  private val clock: () -> Long = System::currentTimeMillis,
) {
  enum class Event(val wire: String) {
    /** Home put a designed build on the card. */
    ADOPTED("adopted"),
    DRAWN("drawn"),
    /** The build ended before it drew. */
    REFUSED("refused"),
  }

  /** [applied]: false when something newer has taken the build's place. [stable]: the version to show instead of a refused one. */
  class Answer(val applied: Boolean, val stable: NshProject?)

  fun interface Observer {
    /** On a background thread, and again if this app ends before the receipt is forgotten. */
    fun answered(event: Event, project: NshProject, answer: Answer)
  }

  private val observers = CopyOnWriteArraySet<Observer>()
  /** Who waits for the next answer to one receipt, which is null while Taku Assistant does not give one. */
  private val waiting = HashMap<String, (Answer?) -> Unit>()
  /** Taken in this process already; a card that is mounted again has nothing new to say. */
  private val applied = object : LinkedHashMap<String, Unit>() {
    override fun removeEldestEntry(eldest: Map.Entry<String, Unit>) = size > MAX_KEPT
  }
  private var round = 0
  private var failures = 0

  fun observe(observer: Observer) {
    observers += observer
    flush()
  }

  /** [accountGeneration]: the signed-in account a design was made under, which Taku Assistant numbers. */
  fun send(event: Event, project: NshProject, code: String = "", message: String = "", accountGeneration: Long = 0L, onAnswer: ((Answer?) -> Unit)? = null) {
    val id = UUID.nameUUIDFromBytes("${event.wire}|${project.attemptKey}".toByteArray()).toString()
    synchronized(this) {
      if (event != Event.REFUSED && id in applied) return
      if (onAnswer != null) waiting[id] = onAnswer
      if (stored().none { (_, receipt) -> receipt.getString(ID) == id }) {
        val order = store.getLong(NEXT, 0L)
        val receipt = project.toJson().put(ID, id).put(OUTCOME, event.wire).put(AT, clock())
        if (accountGeneration > 0L) receipt.put("accountGeneration", accountGeneration)
        if (code.isNotEmpty()) receipt.put("code", code).put("message", message.take(MAX_MESSAGE))
        store.edit().putString("$RECEIPT%016d".format(order), receipt.toString()).putLong(NEXT, order + 1).commit()
      }
    }
    flush()
  }

  /** Sends what is still unanswered, now. */
  fun flush() {
    val current = synchronized(this) {
      failures = 0
      ++round
    }
    later(0L, Runnable { run(current) })
  }

  private fun run(current: Int) {
    if (synchronized(this) { current != round }) return
    val held = HashSet<String>()
    for ((key, receipt) in synchronized(this) { stored() }) {
      val ref = receipt.getString("presentationRef")
      if (ref in held) continue
      if (!deliver(key, receipt)) held += ref
    }
    synchronized(this) {
      if (current != round || held.isEmpty()) return
      later(WAITS_MS[failures.coerceAtMost(WAITS_MS.lastIndex)], Runnable { run(current) })
      failures++
    }
  }

  /** False while the receipt has to be sent again. */
  private fun deliver(key: String, receipt: JSONObject): Boolean {
    val id = receipt.getString(ID)
    val event = Event.entries.first { it.wire == receipt.getString(OUTCOME) }
    val project = NshProject.parse(receipt)
    val reply = if (project == null || receipt.getLong(AT) < clock() - KEEP_MS) NshProjectReports.Reply.Rejected("EXPIRED") else reports.settle(receipt)
    val answer = when (reply) {
      is NshProjectReports.Reply.Taken -> when (reply.result.optString("state")) {
        "applied", "superseded" -> Answer(
          applied = reply.result.getString("state") == "applied",
          // Shown in place of the refused build, so as the same publication.
          stable = NshProject.parse(reply.result.optJSONObject("project"))?.copy(publication = project!!.publication)?.takeIf { it.buildId != project!!.buildId },
        )
        else -> null
      }
      is NshProjectReports.Reply.Rejected -> Answer(applied = false, stable = null)
      null -> null
    }
    if (answer == null) {
      synchronized(this) { waiting.remove(id) }?.invoke(null)
      return false
    }
    // Told first and forgotten after: if this app ends in between, it is told again.
    if (project != null) for (observer in observers) observer.answered(event, project, answer)
    val waiter = synchronized(this) {
      store.edit().remove(key).commit()
      if (answer.applied) applied[id] = Unit
      waiting.remove(id)
    }
    waiter?.invoke(answer)
    return true
  }

  private fun stored(): List<Pair<String, JSONObject>> = store.all.filterKeys { it.startsWith(RECEIPT) }.toSortedMap().map { (key, value) -> key to JSONObject(value as String) }

  companion object {
    private const val RECEIPT = "receipt."
    private const val NEXT = "next"
    private const val ID = "receiptId"
    private const val OUTCOME = "outcome"
    private const val AT = "at"
    private const val MAX_MESSAGE = 1_000
    private const val MAX_KEPT = 512
    /** As long as Taku Assistant keeps the projects themselves. */
    private const val KEEP_MS = 7 * 86_400_000L
    private val WAITS_MS = longArrayOf(2_000L, 5_000L, 30_000L, 120_000L, 600_000L, 1_800_000L)

    /** The one of the running app, with that app. */
    private var instance: Pair<Context, NshReceipts>? = null

    fun get(context: Context): NshReceipts = synchronized(this) {
      val app = context.applicationContext
      instance?.takeIf { it.first === app }?.second ?: run {
        val thread = Executors.newSingleThreadScheduledExecutor { Thread(it, "nsh-receipts").apply { isDaemon = true } }
        NshReceipts(
          app.getSharedPreferences("nsh-receipts", Context.MODE_PRIVATE), NshProjectReports(app.contentResolver),
          { delayMs, work -> thread.schedule(work, delayMs, TimeUnit.MILLISECONDS) },
        ).also { instance = app to it }
      }
    }

    /** Forgets it as the end of the process would, for tests. */
    internal fun reset() = synchronized(this) { instance = null }
  }
}
