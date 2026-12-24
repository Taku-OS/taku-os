package org.agentos.agent.home.onboarding

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.agentos.agent.home.MainThread

internal enum class GooglePhase(val id: String) {
  READY("ready"), CONNECTING("connecting"), CONNECTED("connected"),
  FAILED("failed"), UNAVAILABLE("unavailable"),
}

/** Only the mounted Google page may launch the system chooser or accept its result.
 * No account name, credential or authorization token enters the onboarding store. */
internal object GoogleSignIn {
  private val phase = MutableStateFlow(GooglePhase.READY)
  val status = phase.asStateFlow()
  private var host: (() -> Unit)? = null

  fun attach(launch: () -> Unit, pending: Boolean = false) {
    host = launch
    phase.value = if (pending) GooglePhase.CONNECTING else GooglePhase.READY
  }

  fun detach(launch: () -> Unit) {
    if (host !== launch) return
    host = null
    phase.value = GooglePhase.READY
  }

  fun request() = MainThread.mutate {
    val launch = host ?: throw OnboardingException("NOT_VISIBLE", "Open the Google step on Home first")
    if (phase.value == GooglePhase.CONNECTING || phase.value == GooglePhase.CONNECTED)
      throw OnboardingException("WRONG_STEP", "Google sign-in already started")
    phase.value = GooglePhase.CONNECTING
    launch()
  }

  fun result(launch: () -> Unit, value: GooglePhase) {
    if (host === launch && phase.value == GooglePhase.CONNECTING) phase.value = value
  }

}
