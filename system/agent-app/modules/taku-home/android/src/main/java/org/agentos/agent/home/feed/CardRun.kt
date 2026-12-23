package org.agentos.agent.home.feed

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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
  /** The whole job is one wait for the person looking, with one deadline. */
  val since = SystemClock.elapsedRealtime()

  fun enter(next: Step, note: String? = null) {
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
  /** [parts] says that a program put the text together from prepared parts, so what they start with can be shown. */
  data class Text(val round: Int, val text: String, val parts: Boolean = false) {
    /** What a page that has read [seen] still has to be told, or null. */
    fun after(seen: Text?): JSONObject? {
      val from = if (seen?.round == round) seen.text.length else 0
      if (from >= text.length) return null
      return JSONObject().put("event","draft").put("round",round).put("text",text.substring(from)).apply { if (parts) put("parts",true) }
    }
  }

  private val written = MutableStateFlow(Text(0,""))
  val text: StateFlow<Text> = written.asStateFlow()
  @Volatile var revision: String? = null
  /** The size the author gave, as the page read it. */
  @Volatile var size: String? = null
  /** How tall it was on screen, or 0. */
  @Volatile var height = 0

  fun restart() = written.update { Text(it.round+1,"") }
  /** All of the next round at once, from prepared parts. */
  fun assemble(whole: String) = written.update { Text(it.round+1,whole,true) }
  fun append(chunk: String) = written.update { it.copy(text=it.text+chunk) }
}
