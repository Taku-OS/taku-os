package org.agentos.agent.home.steward

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Taku Home's built-in My projects surfaces: the Feed card (React root `TakuMyProjectsCard`) and
 * the page right after the home pages (React root `TakuMyProjects`). Both are part of Home itself,
 * not entries of the Assistant's Panel directory, so they need no Assistant change and never show
 * up in `panels/list` or the Panel navigation projection.
 */
object MyProjectsHome {
  /** Starts Home on the My projects page; used by the Feed card's Open Panel and by deep links. */
  const val ACTION_OPEN = "org.agentos.agent.action.OPEN_MY_PROJECTS"
  const val PAGE_KEY = "builtin:my-projects"
  const val PAGE_COMPONENT = "TakuMyProjects"
  const val CARD_COMPONENT = "TakuMyProjectsCard"

  private val height = MutableStateFlow<Float?>(null)
  /** The Feed card body's measured height in dp, reported by its React root. */
  val cardHeight: StateFlow<Float?> = height.asStateFlow()

  fun reportCardHeight(dp: Float) {
    if (dp > 0f && dp < 4000f && height.value != dp) height.value = dp
  }

  internal fun stageRelayCode(context: Context, code: String) {
    RelayPairHandoff(context).stage(code)
    StewardBridge.get(context).pairHandoffChanged()
  }

  fun openIntent(context: Context): Intent =
    Intent(context, org.agentos.agent.home.HomeActivity::class.java)
      .setAction(ACTION_OPEN)
      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}
