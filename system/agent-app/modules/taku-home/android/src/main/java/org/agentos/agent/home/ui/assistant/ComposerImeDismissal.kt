package org.agentos.agent.home.ui.assistant

/** One focused text entry. Visibility and insets can arrive in either order. */
internal class ComposerImeDismissal {
  private var raised = false

  fun hiddenAfterShow(visible: Boolean, aboveNavigation: Boolean, listening: Boolean): Boolean {
    if (listening) {
      raised = false
      return false
    }
    if (visible && aboveNavigation) raised = true
    if (!raised || visible || aboveNavigation) return false
    raised = false
    return true
  }
}
