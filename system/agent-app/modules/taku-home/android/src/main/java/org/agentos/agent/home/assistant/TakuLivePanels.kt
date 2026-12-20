package org.agentos.agent.home.assistant

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.agentos.agent.home.panels.LivePanel
import org.agentos.agent.home.panels.LivePanels
import org.agentos.agent.home.panels.PanelNavigation
import org.agentos.live.panel.DraftHtml
import org.agentos.live.panel.DraftPanel
import org.agentos.live.skydive.HomeAsk
import org.agentos.live.skydive.SkydiveRejected
import java.io.IOException

/**
 * `@taku panel`: shapes the live panels of this phone with the user. A panel is one page of the home screen from its
 * first word: a draft that is rewritten on every request, then the same thing made to work. What the user says is about
 * the panel they are looking at; when they are looking at none, it starts a new one and goes there.
 *
 * Main thread, the callbacks of [LivePanels.Listener] included. [tell] gives the model a line about what the user did
 * by hand or what came of a request.
 */
internal class TakuLivePanels(
  private val scope: CoroutineScope,
  private val writer: () -> DraftPanel.Writer,
  private val tell: (String) -> Unit,
  /** Bring the page of this panel to the front. */
  private val open: (String) -> Unit,
  /** The live panel the user is looking at, or null. */
  private val shown: () -> String? = { PanelNavigation.state.value.let { now -> now.selectedPanelId?.takeIf { it in now.visible && LivePanels.isLive(it) } } },
) : LivePanels.Listener {
  private val drafts = HashMap<String, DraftPanel>()
  private val building = HashMap<String, Job>()
  /** What each draft of this session became when it was made to work, so going back needs no model. */
  private val works = HashMap<String, String>()
  private var shut = false

  init {
    LivePanels.listener = this
  }

  /** A new panel when [fresh] or when none is on screen, else a change to the one that is. */
  fun write(request: String, fresh: Boolean): String {
    val current = if (fresh) null else current()
    val panel = current ?: LivePanels.create(request.trim().take(TITLE))
    // What works goes on working while its next form is written.
    stopBuilding(panel.id)
    draft(panel).request(request)
    if (current == null) open(panel.id)
    return if (current == null) "A new panel is being made on its own page of the home screen. It works as soon as it is there. Wait for what the user says next."
    else "The panel \"${panel.title}\" is being changed in place. Wait for what the user says next."
  }

  fun undo(): String {
    val panel = current() ?: throw SkydiveRejected(NONE)
    if (!draft(panel).undo()) throw SkydiveRejected("there is nothing earlier to go back to")
    return "The panel is back to how it was before."
  }

  /** Removes the panel the user is looking at. */
  fun close(): String {
    val panel = current() ?: throw SkydiveRejected(NONE)
    remove(panel.id)
    return "The panel \"${panel.title}\" is removed."
  }

  /** Panels work without being told to. Kept for a model that still says it. */
  fun done(): String {
    val panel = current() ?: throw SkydiveRejected(NONE)
    return if (panel.done) "The panel \"${panel.title}\" works already. Nothing to do." else "The panel \"${panel.title}\" is being made to work by itself. Nothing to do."
  }

  /** The order among the live panels, or null when [ask] is not about one of them. */
  fun reorder(ask: HomeAsk.Panel): String? {
    val moved = LivePanels.find(ask.title) ?: return null
    val all = LivePanels.state.value
    val before = when {
      ask.first -> all.first()
      ask.before != null -> LivePanels.find(ask.before) ?: throw SkydiveRejected("no live panel is called \"${ask.before.take(40)}\". They are: ${all.joinToString { it.title }}")
      else -> null
    }
    if (before?.id == moved.id) return "The panel ${moved.title} is already there."
    LivePanels.move(moved.id, before?.id)
    return "The panel ${moved.title} is now " + (before?.let { "before ${it.title}." } ?: "the last one.")
  }

  /** The session is over. The panels stay; nothing more is written. */
  fun shut() {
    shut = true
    if (LivePanels.listener === this) LivePanels.listener = null
    building.values.forEach(Job::cancel)
    building.clear()
    // A first draft that is dropped takes its panel with it, and with that its entry here.
    for ((id, draft) in drafts.toList()) if (draft.isWriting) {
      // What was being written is dropped, the last whole draft stays.
      if (!draft.undo()) LivePanels.remove(id)
    }
    drafts.clear()
    LivePanels.state.value.filter { it.writing || it.building }.forEach { panel -> LivePanels.update(panel.id) { it.copy(writing = false, building = false) } }
  }

  override fun selected(id: String, element: String?) {
    LivePanels.get(id)?.let { draft(it).select(element) }
  }

  override fun pressed(id: String, button: String) {
    val panel = LivePanels.get(id) ?: return
    when (button) {
      "undo" -> draft(panel).undo()
      "close" -> {
        remove(id)
        tell("The user removed the panel \"${panel.title}\" by hand.")
      }
    }
  }

  private fun current(): LivePanel? = shown()?.let(LivePanels::get)

  /** What was being made to work is no longer the draft. */
  private fun stopBuilding(id: String) {
    building.remove(id)?.cancel() ?: return
    LivePanels.update(id) { it.copy(building = false) }
  }

  private fun remove(id: String) {
    building.remove(id)?.cancel()
    drafts.remove(id)?.close() ?: LivePanels.remove(id)
  }

  /**
   * The draft of [id] has settled as [html]: have the panel work as that. What it was before is reused when only looks
   * and words changed, so a running panel goes on running; otherwise the model writes what runs it.
   */
  private fun settled(id: String, html: String) {
    if (shut) return
    val panel = LivePanels.get(id) ?: return
    stopBuilding(id)
    val known = works[html]
    val running = panel.built
    val reused = known ?: running?.takeIf { DraftHtml.sameShape(DraftHtml.markup(it), html) }?.let { html + "\n" + DraftHtml.script(it) }
    if (reused != null) {
      works[html] = reused
      LivePanels.update(id) { it.copy(built = reused) }
      return
    }
    val revision = drafts[id]?.settled() ?: return
    LivePanels.update(id) { it.copy(building = true) }
    lateinit var mine: Job
    // Known under its own name before it runs, so it can tell whether it is still the one that counts.
    mine = scope.launch(start = CoroutineStart.LAZY) {
      var why = ""
      val built = try {
        DraftHtml.built(writer().build(revision)) ?: throw IOException("the model wrote nothing that can run")
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (error: Exception) {
        why = error.message ?: "the model did not answer"
        null
      }
      // A writer that does not stop when told may answer after the panel has moved on.
      if (building[id] !== mine) return@launch
      if (built == null) tell("The panel \"${panel.title}\" shows the change but could not be made to work: $why. Tell the user in one sentence.")
      building.remove(id)
      if (built != null) works[html] = built
      // Without something that runs it, it is shown as it was written rather than as it was before the change.
      LivePanels.update(id) { it.copy(building = false, built = built) }
    }
    building[id] = mine
    mine.start()
  }

  private fun draft(panel: LivePanel): DraftPanel = drafts.getOrPut(panel.id) {
    val id = panel.id
    panel.built?.let { works[panel.draft] = it }
    val surface = object : DraftPanel.Surface {
      override fun show(html: String, writing: Boolean) {
        LivePanels.update(id) { it.copy(draft = html.ifEmpty { it.draft }, writing = writing, title = DraftHtml.title(html) ?: it.title) }
        if (!writing && DraftHtml.usable(html)) settled(id, html)
      }

      override fun close() {
        drafts.remove(id)
        LivePanels.remove(id)
      }
    }
    DraftPanel(
      scope, writer(), surface,
      { why -> tell("The panel was not changed: $why. Tell the user in one sentence.") },
      panel.draft.takeIf(DraftHtml::usable)?.let { DraftPanel.Revision(it, emptyList()) },
    )
  }

  internal companion object {
    const val TITLE = 16
    const val NONE = "no live panel is on screen. The user opens its page first, or asks for a new one"

    /** Opens the home screen on the page of [id]. */
    fun opener(context: Context): (String) -> Unit = { id ->
      runCatching {
        context.startActivity(
          Intent(PanelNavigation.ACTION_OPEN_PANEL).setClassName(context.packageName, "org.agentos.agent.home.HomeActivity")
            .putExtra(PanelNavigation.EXTRA_PANEL_ID, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
      }
    }
  }
}
