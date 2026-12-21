package org.agentos.agent.home.assistant

/**
 * Where a dictation's microphone open stands. An open is in flight ([request]) until the Engine
 * answers it; after a RESOURCE_BUSY answer ([refused]) nothing is outstanding while the input waits
 * to ask again ([retrying], TAKU-587). Only an open in flight makes a release wait for the Engine:
 * during the retry delay there is no session to cancel, so a Live Talk takeover ends it at once.
 */
internal class DictationOpen {
  /** The `audio.session.open` request in flight, or "". */
  var request = ""
    private set

  /** Waiting to ask again after RESOURCE_BUSY. */
  var retrying = false
    private set

  fun sent(id: String) { request = id; retrying = false }

  /** The Engine refused [request] as busy: it is answered, and a retry is due. */
  fun refused() { request = ""; retrying = true }

  /** The recording ended or was released: no open, and no retry. */
  fun clear() { request = ""; retrying = false }

  /** Whether the Engine's answer must be awaited before the microphone counts as released. */
  val awaitsEngine: Boolean get() = request.isNotEmpty()
}
