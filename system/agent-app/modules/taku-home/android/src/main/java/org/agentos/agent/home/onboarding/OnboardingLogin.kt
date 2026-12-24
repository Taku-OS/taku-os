package org.agentos.agent.home.onboarding

/** A code seen in an account poll might belong to a different client. Only the direct reply to
 * this run's start can be cancelled. Never hold the generation lock across blocking IPC. */
internal class OnboardingLogin(
  private val read: () -> Status,
  private val issue: () -> DeviceCodeSignIn?,
  private val cancel: () -> Unit,
) {
  data class Status(val phase: String, val connected: Boolean, val challenge: DeviceCodeSignIn?)

  private val exchange = Any()
  private var owned: DeviceCodeSignIn? = null
  @Volatile var generation = 0L
    private set

  /** Capture generation on tap, before dispatch. A deferred start or a late result can never
   * publish on a new page. A pre-existing browser/device login remains owned by its initiator. */
  fun start(ticket: Long): Boolean = synchronized(exchange) {
    if (ticket != generation) return false
    val before = read()
    if (ticket != generation || before.connected || before.phase in setOf("starting", "pending", "verifying", "loading")) return false
    val challenge = issue() ?: return false
    synchronized(this) {
      if (generation == ticket) {
        owned = challenge
        return true
      }
    }
    // Skip raced the start. No code existed when the page was dismissed, so retire it here.
    cancelIfPending(challenge)
    false
  }

  /** Runs immediately even when start() is blocked. The returned cleanup belongs on IO. */
  @Synchronized fun leave(): DeviceCodeSignIn? {
    generation++
    return owned.also { owned = null }
  }

  fun cancelIfPending(challenge: DeviceCodeSignIn) = synchronized(exchange) {
    val current = read()
    if (!current.connected && current.phase == "pending" && current.challenge == challenge) cancel()
  }
}
