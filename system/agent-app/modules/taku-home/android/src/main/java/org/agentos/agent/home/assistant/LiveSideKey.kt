package org.agentos.agent.home.assistant

/** What a physical long press of the side key does. Pure rules, so host tests check them without Android. */
internal object LiveSideKey {
  enum class Action {
    Start, HangUp,
    /** A locked phone starts no call by this key; it only ends one. */
    Refuse,
    /** Nobody can talk right now (no microphone access, no engine, other voice input): the assistant opens for text. */
    Text,
  }

  fun action(callOpen: Boolean, locked: Boolean, canTalk: Boolean): Action = when {
    callOpen -> Action.HangUp
    locked -> Action.Refuse
    canTalk -> Action.Start
    else -> Action.Text
  }

  /**
   * One press, which Android announces twice: it prepares the assistant's session, then shows it. What the press does
   * is settled at the first and done once at the second, so hanging up can never turn into calling again.
   */
  class Press {
    private var pending: Pair<Int, Action>? = null

    fun prepare(invocation: Int, action: Action?) { pending = action?.let { invocation to it } }

    /** The action of [invocation], once; null when it was no side key press or has been taken. */
    fun take(invocation: Int): Action? {
      val taken = pending?.takeIf { it.first == invocation }?.second
      pending = null
      return taken
    }
  }
}
