package org.agentos.agent.home.onboarding

/**
 * 19.6 / 19.7 are a one-shot confirmation over the finished Feed. The durable step is already
 * COMPLETED. A pause, a reset or a process restart discards presentation, never the actual task.
 * This lock is separate from the repository's blocking IPC lock so Home can always leave.
 */
internal class OnboardingCompletion(private val publish: (Notice?) -> Unit) {
  class Notice internal constructor() {
    fun description(hasFeedContent: Boolean): String = if (hasFeedContent)
      "Your Feed is ready. Hold a card to pin it or ask Taku."
    else "Connect your apps later to see upcoming plans and messages here."
  }

  @Volatile var visit: Any? = null
    private set
  private var pending: Notice? = null
  private var openConversation: (() -> Unit)? = null

  @Synchronized fun setForeground(active: Boolean) {
    if (active) {
      if (visit == null) visit = Any()
    } else {
      visit = null
      clear()
    }
  }

  /** A normal Explore goes straight home. Explicit replay also summarizes a run with no task. */
  @Synchronized fun finish(owner: Any?, action: OnboardingAction, replay: Boolean, open: (() -> Unit)?) {
    if (owner == null || owner !== visit) return
    openConversation = when {
      action == OnboardingAction.SUGGEST && open != null -> open
      action == OnboardingAction.EXPLORE && replay -> null
      else -> return
    }
    pending = Notice()
    publish(pending)
  }

  @Synchronized fun clear() {
    if (pending == null) return
    pending = null
    openConversation = null
    publish(null)
  }

  /** Only Got it expands the conversation. Back and scrim leave the task in history. */
  fun dismiss(notice: Notice, confirmed: Boolean): Boolean {
    val open = synchronized(this) {
      if (notice !== pending) return false
      val callback = openConversation
      clear()
      callback
    }
    if (confirmed) open?.invoke()
    return true
  }
}
