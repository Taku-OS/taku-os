package org.agentos.agent.home.feed

import android.os.SystemClock
import kotlinx.coroutines.Job
import org.json.JSONObject

/**
 * The job that is changing one card. It is listed in [WebCards] for exactly as long as the job lives, so whatever says
 * that work is going on (the capsule, the aurora, `feed/get`) asks for the run and never for a stored word.
 */
internal class CardRun(val id: String) {
  enum class Step(val wire: String) { WRITING("writing"), REPAIRING("repairing"), ATTACHING("attaching") }

  @Volatile var job: Job? = null
  @Volatile var step = Step.WRITING
    private set
  /** What the step is about in the gate's own words. */
  @Volatile var note: String? = null
    private set
  /** Writing with its repairs is one wait for the person looking, attaching is the next. */
  @Volatile var since = SystemClock.elapsedRealtime()
    private set

  fun enter(next: Step, note: String? = null) {
    if (next == Step.ATTACHING) since = SystemClock.elapsedRealtime()
    this.note = note
    step = next
  }

  fun json(): JSONObject = JSONObject().put("step",step.wire).put("message",note ?: JSONObject.NULL)
    .put("elapsedMs",SystemClock.elapsedRealtime()-since)
}

/**
 * What an author has written so far, in memory and only to be looked at. A new round restarts the text. After admission
 * it stays on screen until the page of [revision], the card it became, shows itself.
 */
internal class CardDraft {
  private val text = StringBuilder()
  private var round = 0
  @Volatile var revision: String? = null
  /** The size the author gave, as the page read it. */
  @Volatile var size: String? = null

  @Synchronized fun restart() { text.setLength(0); round++ }
  @Synchronized fun append(chunk: String) { text.append(chunk) }
  @Synchronized fun whole() = text.toString()

  /** What a page that has read [offset] characters of [seen] still has to be told, or null. */
  @Synchronized fun after(seen: Int, offset: Int): JSONObject? {
    val from = if (seen == round) offset else 0
    if (from >= text.length) return null
    return JSONObject().put("event","draft").put("round",round).put("from",from).put("text",text.substring(from))
  }
}
