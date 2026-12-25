package org.agentos.agent.home.onboarding

/**
 * First-run onboarding progress, stored per Android user in `Settings.Secure`
 * [OnboardingRules.SETTING]. A factory reset clears it; a missing or unknown value means "not
 * started" ([INTRO]).
 */
enum class OnboardingStep(val id: String) {
  INTRO("intro"),
  NAME("name"),
  CONNECT_AI("connect_ai"),
  GOOGLE("google"),
  /** "You’re all set": Home shows the Feed and the expanded AI entry under the card (Figma 1341:782). */
  ALL_SET("all_set"),
  /** Three starter prompts. The Feed behind both panels stays mounted and inert. */
  NEXT("next"),
  COMPLETED("completed"),
  /** User chose to use Home now and configure AI later; never resumes automatically. */
  DISMISSED("dismissed");

  companion object {
    fun parse(raw: String?): OnboardingStep? = entries.firstOrNull { it.id == raw }
  }
}

/**
 * Whether the assistant's AI is usable, from the broker's account view (gateway `readAccount`
 * `aiAvailable`): a ChatGPT sign-in, or Magpie mode running with at least one model.
 */
enum class AiAccess(val id: String) {
  /** The broker is still reading or verifying the account, or it cannot be reached. */
  UNKNOWN("unknown"),
  UNAVAILABLE("unavailable"),
  AVAILABLE("available"),
}

/** One service's connection on the AI step (chips: not connected, animated dots, checkmark). */
enum class Connection(val id: String) {
  UNKNOWN("unknown"),
  NOT_CONNECTED("not_connected"),
  CONNECTING("connecting"),
  /** Key or model configuration is saved locally; remote connectivity has not been verified. */
  SAVED_PENDING("saved_pending"),
  CONNECTED("connected"),
}

/** The three services on the AI step. [fal] is null when Taku Audio is not installed. */
data class Services(val chatgpt: Connection, val jev: Connection, val fal: Connection?) {
  companion object { val UNKNOWN = Services(Connection.UNKNOWN, Connection.UNKNOWN, Connection.UNKNOWN) }
}

/**
 * A pending ChatGPT device-code sign-in as the card shows it: the official page to open on
 * another device where the user is signed in, and the one-time code to enter there.
 */
data class DeviceCodeSignIn(val url: String, val code: String) {
  /** The URL without its scheme, as the card prints it ("auth.openai.com/codex/device"). */
  val displayUrl: String get() = url.removePrefix("https://")
}

enum class OnboardingService(val id: String) {
  CHATGPT("chatgpt"),
  JEV("jev"),
  FAL("fal");

  companion object { fun parse(raw: String?) = entries.firstOrNull { it.id == raw } }
}

/** The authoritative inputs; GUI and Agents both decide from these. */
data class OnboardingFacts(
  val stored: OnboardingStep?,
  /** Setup wizard finished, device provisioned and this user unlocked, all confirmed. */
  val phoneReady: Boolean,
  val ai: AiAccess,
  /** Memory `userName` is set; null when Memory could not be read. */
  val nameSet: Boolean?,
  /** Explicit local replay; retains real accounts and never bypasses Continue validation. */
  val testMode: Boolean = false,
)

sealed interface OnboardingDecision {
  data class Hidden(val reason: String) : OnboardingDecision
  data class Show(val step: OnboardingStep) : OnboardingDecision
}

class OnboardingException(val code: String, message: String) : Exception(message)

/** The user's choices on the card. Agents send the same actions through the provider. */
enum class OnboardingAction(val id: String) {
  SET_UP("set-up"),
  SUBMIT_NAME("submit-name"),
  SKIP_NAME("skip-name"),
  /** Continue with connected AI or explicitly defer AI and still offer Google. */
  FINISH("finish"),
  GOOGLE_LATER("google-later"),
  GOOGLE_SKIP("google-skip"),
  GOOGLE_CONNECTED("google-connected"),
  /** "I’ll explore" on "You’re all set": onboarding is complete. */
  EXPLORE("explore"),
  NEXT("next"),
  BACK("back"),
  SUGGEST("suggest"),
}

/** Fixed starter chips shared by the GUI and provider. Never accept arbitrary requests here. */
enum class OnboardingSuggestion(val id: String, val label: String) {
  CATCH_UP("catch_up", "Catch me up"),
  PLAN_DAY("plan_day", "Plan my day"),
  COMMUTE("commute", "My commute");

  companion object {
    fun parse(id: String?): OnboardingSuggestion = entries.firstOrNull { it.id == id }
      ?: throw OnboardingException("INVALID_SUGGESTION", "id must be catch_up, plan_day or commute")
  }
}

object OnboardingRules {
  const val SETTING = "taku_onboarding_step"
  /** Per-user opt-in; only the exact value "1" enables replay. Defaults off. */
  const val TEST_SETTING = "taku_onboarding_test_mode"
  /** Memory's `userName` until the user picks one (`MemoryStore.userName()`). */
  const val MEMORY_UNSET_NAME = "我"
  /** Memory's own limit (`MemoryStore.configure`); Memory remains the authority. */
  const val NAME_MAX = 20

  const val HIDDEN_COMPLETED = "completed"
  const val HIDDEN_DISMISSED = "dismissed"
  const val HIDDEN_AI = "ai_available"
  const val HIDDEN_AI_UNKNOWN = "ai_unknown"
  const val HIDDEN_PHONE = "phone_not_ready"

  /**
   * Shown only when all three are confirmed: onboarding is not completed, AI is confirmed
   * unavailable, and the phone is ready. Anything uncertain keeps it hidden, so an existing user
   * never sees it while the broker is still starting.
   *
   * A user who has reached the AI step is mid-setup: the card stays there, through sign-in and
   * verification, until they tap Continue (which needs available AI), so Jev and Fal can still be
   * added after ChatGPT.
   */
  fun decide(facts: OnboardingFacts): OnboardingDecision = when {
    facts.stored == OnboardingStep.COMPLETED -> OnboardingDecision.Hidden(HIDDEN_COMPLETED)
    facts.stored == OnboardingStep.DISMISSED -> OnboardingDecision.Hidden(HIDDEN_DISMISSED)
    facts.stored != null && midSetup(facts.stored) ->
      if (facts.phoneReady) OnboardingDecision.Show(facts.stored) else OnboardingDecision.Hidden(HIDDEN_PHONE)
    facts.testMode -> if (facts.phoneReady)
      OnboardingDecision.Show(facts.stored ?: OnboardingStep.INTRO)
      else OnboardingDecision.Hidden(HIDDEN_PHONE)
    facts.ai == AiAccess.AVAILABLE -> OnboardingDecision.Hidden(HIDDEN_AI)
    facts.ai == AiAccess.UNKNOWN -> OnboardingDecision.Hidden(HIDDEN_AI_UNKNOWN)
    !facts.phoneReady -> OnboardingDecision.Hidden(HIDDEN_PHONE)
    else -> OnboardingDecision.Show(resolve(facts.stored ?: OnboardingStep.INTRO, facts.nameSet))
  }

  /**
   * Confirmed available AI completes onboarding for good when the user has not reached the AI
   * step (existing users, or AI set up elsewhere); there it waits for Continue.
   */
  fun shouldComplete(facts: OnboardingFacts): Boolean =
    !facts.testMode && !isTerminal(facts.stored) && !midSetup(facts.stored) && facts.ai == AiAccess.AVAILABLE

  private fun midSetup(step: OnboardingStep?): Boolean =
    step == OnboardingStep.CONNECT_AI || step == OnboardingStep.GOOGLE || overFeed(step)

  /** Settled onboarding stays hidden even after AI becomes unavailable. */
  fun isTerminal(step: OnboardingStep?): Boolean = step == OnboardingStep.COMPLETED || step == OnboardingStep.DISMISSED

  /** Keep the real Feed in place for both the greeting and its starter chips. */
  fun overFeed(step: OnboardingStep?): Boolean = step == OnboardingStep.ALL_SET || step == OnboardingStep.NEXT

  /** A03 on first mount or restarting setup. Entry from the Feed is always A04. */
  fun opensPanel(step: OnboardingStep, mounted: Boolean): Boolean =
    step == OnboardingStep.INTRO || (!mounted && !overFeed(step))

  /**
   * Whether the card's route still hangs on the one fact local state cannot answer: whether AI is
   * already available. Stored progress, test mode and the setup flags are read locally and route
   * at once; an unready phone shows the normal desktop (nothing may ever set its flag).
   */
  fun awaitsInitialRoute(facts: OnboardingFacts): Boolean =
    facts.phoneReady && !facts.testMode && !isTerminal(facts.stored) && !midSetup(facts.stored) &&
      facts.ai == AiAccess.UNKNOWN

  /**
   * The longest the first Home frame holds the wallpaper for [awaitsInitialRoute]. A broker that
   * answers within it routes straight into the intro, whose entrance starts from the wallpaper;
   * a slower one gets the normal desktop, and a card confirmed later takes over with its entrance.
   */
  const val INITIAL_ROUTE_WAIT_MS = 800L
  const val POLL_MS = 3_000L
  const val MAX_POLL_MS = 60_000L
  const val FAST_POLL_MS = 500L
  /** How long after Home comes to the foreground an open route is re-read every [FAST_POLL_MS]. */
  const val FAST_POLL_WINDOW_MS = 10_000L

  /**
   * The next account read while Home is in the foreground. An open route ([awaitsInitialRoute]) is
   * re-read every [FAST_POLL_MS] for the first [FAST_POLL_WINDOW_MS], failures or not (a broker
   * that is still starting must not push the card out by seconds), then backs off to at most 12 s.
   * Otherwise every [POLL_MS], doubling per consecutive failure up to 48 s ([MAX_POLL_MS] caps it).
   */
  fun pollDelayMs(sinceForegroundMs: Long, awaitingRoute: Boolean, failures: Int): Long = when {
    awaitingRoute && sinceForegroundMs < FAST_POLL_WINDOW_MS -> FAST_POLL_MS
    awaitingRoute -> POLL_MS shl failures.coerceIn(0, 2)
    else -> (POLL_MS shl failures.coerceIn(0, 4)).coerceAtMost(MAX_POLL_MS)
  }

  /** A local configuration read alone never proves the credential works. */
  fun configuredConnection(configured: Boolean): Connection =
    if (configured) Connection.SAVED_PENDING else Connection.NOT_CONNECTED

  fun takesOverHome(step: OnboardingStep?): Boolean = step != null && !overFeed(step) && !isTerminal(step)

  /** Local escape, including when AI is unavailable or still connecting. Repeats are harmless. */
  fun dismiss(current: OnboardingStep?): OnboardingStep = when (current) {
    OnboardingStep.CONNECT_AI, OnboardingStep.DISMISSED -> OnboardingStep.DISMISSED
    OnboardingStep.COMPLETED -> OnboardingStep.COMPLETED
    else -> throw OnboardingException("WRONG_STEP", "dismiss applies to step connect_ai")
  }

  /** Continue needs a working AI: a ChatGPT sign-in or Magpie with a model. */
  fun canFinish(facts: OnboardingFacts): Boolean = facts.ai == AiAccess.AVAILABLE

  /** Skips steps that are already done: the name step when Memory already has a name. */
  fun resolve(step: OnboardingStep, nameSet: Boolean?, testMode: Boolean = false): OnboardingStep =
    if (!testMode && step == OnboardingStep.NAME && nameSet == true) OnboardingStep.CONNECT_AI else step

  /** The step after [action]; throws `WRONG_STEP` when the card is not showing that step. */
  fun advance(current: OnboardingStep, action: OnboardingAction): OnboardingStep {
    val expected = when (action) {
      OnboardingAction.SET_UP -> OnboardingStep.INTRO
      OnboardingAction.SUBMIT_NAME, OnboardingAction.SKIP_NAME -> OnboardingStep.NAME
      OnboardingAction.FINISH, OnboardingAction.GOOGLE_LATER -> OnboardingStep.CONNECT_AI
      OnboardingAction.GOOGLE_SKIP, OnboardingAction.GOOGLE_CONNECTED -> OnboardingStep.GOOGLE
      OnboardingAction.EXPLORE, OnboardingAction.NEXT -> OnboardingStep.ALL_SET
      OnboardingAction.SUGGEST, OnboardingAction.BACK -> OnboardingStep.NEXT
    }
    if (current != expected)
      throw OnboardingException("WRONG_STEP", "${action.id} applies to step ${expected.id}; onboarding is at ${current.id}")
    return when (action) {
      OnboardingAction.SET_UP -> OnboardingStep.NAME
      OnboardingAction.SUBMIT_NAME, OnboardingAction.SKIP_NAME -> OnboardingStep.CONNECT_AI
      OnboardingAction.FINISH, OnboardingAction.GOOGLE_LATER -> OnboardingStep.GOOGLE
      OnboardingAction.GOOGLE_SKIP, OnboardingAction.GOOGLE_CONNECTED -> OnboardingStep.ALL_SET
      OnboardingAction.EXPLORE, OnboardingAction.SUGGEST -> OnboardingStep.COMPLETED
      OnboardingAction.NEXT -> OnboardingStep.NEXT
      OnboardingAction.BACK -> OnboardingStep.ALL_SET
    }
  }

  /** An API key as the key stores accept it (Taku Audio and the OpenRouter BYOK path). */
  fun key(raw: String?): String {
    val key = raw?.trim().orEmpty()
    if (key.isEmpty() || key.length > 4096 || key.any { it.isWhitespace() || it == ',' })
      throw OnboardingException("INVALID_KEY", "key must be one complete API key")
    return key
  }

  /**
   * A Jev key: an OpenRouter key (`sk-or-v1-…`) or a TypeSafe Jev API key (`apikey_…`), the two
   * Magpie providers that serve Jev (the broker's `MagpieDecisions.jevPreset`).
   */
  fun jevKey(raw: String?): String {
    val key = key(raw)
    if (!key.matches(OPENROUTER_KEY) && !key.matches(TYPESAFE_KEY))
      throw OnboardingException("INVALID_KEY", "use a TypeSafe (apikey_…) or OpenRouter (sk-or-v1-…) key")
    return key
  }

  fun keyFor(service: OnboardingService, raw: String?): String = if (service == OnboardingService.JEV) jevKey(raw) else key(raw)

  fun canSaveKey(service: OnboardingService, draft: String): Boolean = runCatching { keyFor(service, draft) }.isSuccess

  private val OPENROUTER_KEY = Regex("sk-or-v1-[A-Za-z0-9_-]{20,}")
  private val TYPESAFE_KEY = Regex("apikey_[A-Za-z0-9_-]{8,}")

  /**
   * The broker's pending device-code challenge, or null when there is none or it is not safe to
   * hand to the user: the URL must be an https page on OpenAI's own sign-in hosts (the hosts the
   * assistant opens for browser sign-in), and the code a short run of letters, digits and dashes.
   */
  fun deviceCode(url: String?, code: String?): DeviceCodeSignIn? {
    val u = url?.trim().orEmpty()
    val c = code?.trim().orEmpty()
    if (!c.matches(DEVICE_CODE)) return null
    val host = HTTPS_URL.matchEntire(u)?.groupValues?.get(1)?.lowercase() ?: return null
    if (host !in SIGN_IN_HOSTS) return null
    return DeviceCodeSignIn(u, c)
  }

  private val DEVICE_CODE = Regex("[A-Za-z0-9-]{4,32}")
  /** An https URL with a bare host (no port or user info); group 1 is the host. */
  private val HTTPS_URL = Regex("https://([^/?#:@]+)(?:[/?#].*)?")
  private val SIGN_IN_HOSTS = setOf("auth.openai.com", "chatgpt.com")

  /** The broker groups an expired code and an unsuccessful authorization into one final event.
   * A network failure or cancellation must never be presented as code expiry. */
  fun needsNewCode(phase: String, message: String): Boolean =
    phase == "expired" || (phase == "failed" && message.contains("expired", ignoreCase = true))

  /** Trimmed name, or `INVALID_NAME` (the same rule Memory enforces). */
  fun name(raw: String?): String {
    val name = raw?.trim().orEmpty()
    if (name.isEmpty() || name.length > NAME_MAX)
      throw OnboardingException("INVALID_NAME", "name must be 1–$NAME_MAX characters")
    return name
  }

  fun canContinue(draft: String, composing: Boolean = false): Boolean =
    !composing && draft.trim().let { it.isNotEmpty() && it.length <= NAME_MAX }

  fun isNameSet(userName: String?): Boolean =
    !userName.isNullOrBlank() && userName.trim() != MEMORY_UNSET_NAME
}
