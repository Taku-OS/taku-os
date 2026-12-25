package org.agentos.agent.home.ui.onboarding

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.caverock.androidsvg.SVG
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.onboarding.GooglePhase
import org.agentos.agent.home.onboarding.GoogleSignIn
import org.agentos.agent.home.onboarding.OnboardingAction
import org.agentos.agent.home.onboarding.OnboardingException
import org.agentos.agent.home.onboarding.OnboardingRepository
import org.agentos.agent.home.onboarding.OnboardingRules
import org.agentos.agent.home.onboarding.OnboardingStep
import org.agentos.agent.home.onboarding.OnboardingSuggestion
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.BitmapFactory
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import android.os.Build
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import kotlinx.coroutines.delay
import org.agentos.agent.home.design.TakuIcon
import org.agentos.agent.home.design.TakuIcons
import org.agentos.agent.home.onboarding.Connection
import org.agentos.agent.home.onboarding.AiAccess
import org.agentos.agent.home.onboarding.OnboardingService
import org.agentos.agent.home.onboarding.Services
import org.agentos.agent.home.ui.assistant.WorkingDots

/**
 * First-run onboarding over the Home wallpaper (Figma 1155:527 "0 empty", 1379:1785 "1-name",
 * 1379:2012 "1-name_input", 1379:2239–1379:2907 "2-x connect AI" pages, 1341:782 "6-proactive"). It is not a Feed item and not the SystemUI island: a Compose card
 * with the expanded island's look that can take keyboard input. The AI step can be dismissed; the
 * Feed, home pages and AI entry stay behind it until [OnboardingRepository] says it is done.
 */
@Composable
fun BoxScope.OnboardingLayer(
  state: OnboardingRepository.State,
  repository: OnboardingRepository,
  hasFeedContent: Boolean,
  scene: GraphicsLayer,
  onFeedPanelBottom: (Int) -> Unit,
) {
  if (state.facts.stored == OnboardingStep.COMPLETED && state.facts.phoneReady) {
    val pending by repository.completionNotice.collectAsStateWithLifecycle()
    pending?.let { notice ->
      key(notice) {
        OnboardingDialog(
          title = "Setup complete",
          description = notice.description(hasFeedContent),
          dismissLabel = null,
          confirmLabel = "Got it",
          onDismiss = { repository.completion.dismiss(notice, confirmed = false) },
          onConfirm = { repository.completion.dismiss(notice, confirmed = true) },
        )
      }
    }
    return
  }
  val step = state.step ?: return
  val context = LocalContext.current
  val scope = key(step) { rememberCoroutineScope() }
  val actions = remember(repository, scope) { OnboardingActions(context.applicationContext, repository, scope) }
  HiddenStatusBar()
  BackHandler { if (step == OnboardingStep.NEXT) actions.perform(OnboardingAction.BACK) }
  if (!OnboardingRules.takesOverHome(step)) {
    // A separate hit target *behind* the panel also catches long presses and swipes without
    // intercepting the panel's controls or exposing a fake accessibility action.
    Box(Modifier.fillMaxSize().pointerInput(Unit) {
      awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
    })
  }
  // The outer bounds include the panel's 8 dp top inset and its full measured height.
  val panel = Modifier.align(Alignment.TopCenter)
    .then(if (OnboardingRules.overFeed(step)) Modifier.onSizeChanged { onFeedPanelBottom(it.height) } else Modifier)
  OnboardingCard(step, state, actions, hasFeedContent, scene, panel)
}

/**
 * What a Jev or Fal key page needs from its host: the onboarding card ([OnboardingActions]) or the
 * same page reopened later ([ServiceSetupActivity]).
 */
internal interface ServiceKeyActions {
  val busy: Boolean
  fun copy(label: String, text: String): Boolean
  fun saveKey(service: OnboardingService, key: String, onSaved: () -> Unit, onError: (String) -> Unit)
}

/** Runs card actions off the main thread, one at a time, through the shared repository. */
@Stable
internal class OnboardingActions(val context: Context, val repository: OnboardingRepository, val scope: CoroutineScope) : ServiceKeyActions {
  private var operationBusy by mutableStateOf(false)
  private var startingLogin by mutableStateOf<Long?>(null)
  // The generic busy flag can belong to another page or to a local availability check.
  private var savingService by mutableStateOf<OnboardingService?>(null)
  fun waitingFor(service: OnboardingService): Boolean =
    if (service == OnboardingService.CHATGPT) startingLogin != null else savingService == service
  override val busy: Boolean get() = operationBusy || startingLogin != null

  fun perform(action: OnboardingAction, argument: String? = null) = launchAction {
    withContext(Dispatchers.IO) { repository.perform(action, argument) }
  }

  /** Always available, even while a network-dependent Connect operation is busy. */
  fun setUpLater() {
    scope.launch {
      try { withContext(Dispatchers.IO) { repository.perform(OnboardingAction.GOOGLE_LATER) } }
      catch (e: CancellationException) { throw e }
      catch (e: Exception) {
        Log.w(TAG, "deferring AI setup failed", e)
        toast(message((e as? OnboardingException)?.code.orEmpty()))
      }
    }
  }

  /**
   * Starts device-code sign-in; Home stays in front and the ChatGPT page shows the official link
   * and the code ([ChatGptPage]) until the account lands on the user's other device.
   */
  fun connectChatGpt() {
    if (busy) return
    val ticket = repository.loginGeneration
    startingLogin = ticket
    scope.launch {
      try {
        withContext(Dispatchers.IO) { repository.connectChatGpt(ticket) }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        if (repository.loginGeneration == ticket) toast(message((e as? OnboardingException)?.code.orEmpty()))
      } finally {
        if (startingLogin == ticket) startingLogin = null
      }
    }
  }

  fun leaveChatGpt() {
    startingLogin = null
    repository.leaveChatGpt()
  }

  /**
   * Saves a pasted Jev (TypeSafe or OpenRouter) or Fal key through the same store as its settings
   * page. Failures go to [onError] so the key field can say why in place, not in a toast the
   * keyboard covers.
   */
  override fun saveKey(service: OnboardingService, key: String, onSaved: () -> Unit, onError: (String) -> Unit) =
    launchAction(onError) {
      savingService = service
      try {
        withContext(Dispatchers.IO) { repository.connect(service, key) }
        onSaved()
      } finally {
        savingService = null
      }
    }

  /**
   * Jev without a key, on arriving at the Jev page: switches on a Jev model Magpie already serves,
   * and the page then shows Jev connected. When there is none the page keeps its key steps; that
   * is the normal first-time path, so it is not reported as an error.
   */
  fun enableJev() {
    if (busy) return
    operationBusy = true
    scope.launch {
      try {
        withContext(Dispatchers.IO) { repository.connect(OnboardingService.JEV) }
      } catch (e: OnboardingException) {
        Log.w(TAG, "${e.code}: ${e.message}")
        if (e.code != "NO_DECISION_MODEL" && e.code != "MAGPIE_UNAVAILABLE") toast(message(e.code))
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        // Anything unexpected is a failed action, never a crashed Home.
        Log.w(TAG, "Jev enable failed", e)
        toast(message(""))
      } finally {
        operationBusy = false
      }
    }
  }

  override fun copy(label: String, text: String): Boolean = copyText(context, label, text)

  /** Runs [block] as the one card action; a failure is shown through [onError], else a toast. */
  private fun launchAction(onError: ((String) -> Unit)? = null, block: suspend () -> Unit) {
    if (busy) return
    operationBusy = true
    val report: (String) -> Unit = onError ?: { toast(it) }
    scope.launch {
      try {
        block()
      } catch (e: OnboardingException) {
        Log.w(TAG, "${e.code}: ${e.message}")
        report(message(e.code))
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        // Anything unexpected is a failed action, never a crashed Home.
        Log.w(TAG, "onboarding action failed", e)
        report(message(""))
      } finally {
        operationBusy = false
      }
    }
  }

  fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

  private fun message(code: String) = onboardingMessage(code)

  private companion object {
    const val TAG = "TakuOnboarding"
  }
}

/** The card's words for a repository failure code. */
internal fun onboardingMessage(code: String) = when (code) {
  "NAME_NOT_SAVED" -> "Couldn’t save your name. Try again, or tap Skip for now."
  "INVALID_KEY" -> "That key doesn’t look right. Jev takes a TypeSafe (apikey_…) or OpenRouter (sk-or-…) key."
  "KEY_NOT_SAVED", "SETTINGS_WRITE_FAILED" -> "Couldn’t save the key. Try again."
  "NO_DECISION_MODEL" -> "No Jev model is available for this key yet. Try again in a moment."
  "JEV_MODEL_UNAVAILABLE" -> "Your chosen Jev model isn’t available. Choose another in Settings › Developer."
  "JEV_IMAGE_MODEL_REQUIRED" -> "None of the available Jev models accepts images. Add one that does in Magpie."
  "SETTINGS_CHANGED" -> "Jev’s settings changed meanwhile. Try again."
  "MAGPIE_UNAVAILABLE" -> "The model service isn’t ready yet. Try again in a moment."
  "AUDIO_UNAVAILABLE" -> "Taku Audio isn’t available right now."
  "TASK_RUNNING" -> "Taku is still finishing a task. Try again in a moment."
  "ASSISTANT_BUSY" -> "Taku is busy. Try again when the current task finishes."
  "DRAFT_PRESENT" -> "You have a draft. Finish it before starting a suggestion."
  "SUGGESTION_PENDING" -> "Still checking your previous request. Tap the same suggestion to check again."
  "SUGGESTION_UNAVAILABLE" -> "Taku couldn’t start that request. Try again or go back to explore."
  "GOOGLE_NOT_CONNECTED" -> "Google sign-in wasn’t confirmed. Try again or skip for now."
  "AI_NOT_CONNECTED" -> "Connect ChatGPT first."
  "LOGIN_UNAVAILABLE", "ACCOUNT_UNAVAILABLE", "GATEWAY_UNAVAILABLE" -> "ChatGPT sign-in isn’t available right now. Try again."
  else -> "Something went wrong. Try again."
}

/**
 * Puts [text] on the clipboard. Android 13+ confirms with its own clipboard preview, so the card
 * only marks the copied item; older releases get a short toast.
 */
internal fun copyText(context: Context, label: String, text: String): Boolean {
  val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return false
  return try {
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) Toast.makeText(context, "$label copied", Toast.LENGTH_SHORT).show()
    true
  } catch (e: RuntimeException) {
    Log.w("TakuOnboarding", "could not copy $label", e)
    Toast.makeText(context, "Couldn’t copy. Try again.", Toast.LENGTH_SHORT).show()
    false
  }
}

/** The design shows no status bar while the card covers the top; a swipe still reveals it. */
@Composable
internal fun HiddenStatusBar() {
  val view = LocalView.current
  DisposableEffect(view) {
    val window = view.context.findActivity()?.window
    val controller = window?.let { WindowCompat.getInsetsController(it, view) }
    controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    controller?.hide(WindowInsetsCompat.Type.statusBars())
    onDispose { controller?.show(WindowInsetsCompat.Type.statusBars()) }
  }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
  is Activity -> this
  is ContextWrapper -> baseContext.findActivity()
  else -> null
}

/** Motion keys reflect visible pages, not account polls, input edits or button state. */
@Composable
private fun BoxScope.OnboardingCard(
  step: OnboardingStep,
  state: OnboardingRepository.State,
  actions: OnboardingActions,
  hasFeedContent: Boolean,
  scene: GraphicsLayer,
  modifier: Modifier,
) {
  var requested by rememberSaveable(step) { mutableStateOf(AiPage.INTRO) }
  val page = if (requested == AiPage.FAL && state.services.fal == null) AiPage.JEV else requested
  val connected = page != AiPage.INTRO && connectionOf(state.services, page.service) == Connection.CONNECTED
  val panel = Triple(step, page, connected)
  val connecting = step == OnboardingStep.CONNECT_AI && page != AiPage.INTRO &&
    showConnectionPanel(page.service, connectionOf(state.services, page.service), actions.waitingFor(page.service),
      state.signIn != null, state.needsNewCode)
  // The Google launcher must retain the same owner through its result, even as A04 replays.
  val googleConnected = step == OnboardingStep.GOOGLE &&
    GoogleSignIn.status.collectAsStateWithLifecycle().value == GooglePhase.CONNECTED
  // Full service instructions take the place of the empty Feed. Returning to the
  // introduction must not start another dot animation.
  if (OnboardingRules.takesOverHome(step) && (page == AiPage.INTRO || connected)) {
    val intro = step == OnboardingStep.INTRO
    EmptyHome(Modifier.align(Alignment.Center), intro, animateStar = intro)
  }
  val card = modifier
    .imePadding()
    .padding(horizontal = PanelInset)
    .padding(top = PanelInset)
    .fillMaxWidth()
    .panelEntrance(panel to googleConnected, step, connecting)
    .then(if (connecting) Modifier.background(TakuTheme.colors.connectingPanel)
      else Modifier.panelBackdrop(scene, OnboardingRules.overFeed(step)))

  // Drop the old subtree synchronously, including its focus, copy timers and touch handlers.
  key(panel) {
    Column(
      card.verticalScroll(rememberScrollState()).padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      when (step) {
        OnboardingStep.INTRO -> IntroStep(actions)
        OnboardingStep.NAME -> NameStep(actions)
        OnboardingStep.CONNECT_AI -> ConnectAiStep(state, actions, page, connecting) { requested = it }
        OnboardingStep.GOOGLE -> GoogleStep(actions)
        OnboardingStep.ALL_SET -> AllSetStep(state.userName, hasFeedContent, actions)
        OnboardingStep.NEXT -> SuggestionsStep(actions)
        OnboardingStep.COMPLETED, OnboardingStep.DISMISSED -> Unit
      }
    }
  }
}

/** 1155:527 — the only way forward is "Set up Taku". */
@Composable
private fun IntroStep(actions: OnboardingActions) {
  Message("Hi, I’m Taku, your AI agent. I can answer questions, help you plan, and get things done.")
  Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    IslandButton("Set up Taku", IslandButtonStyle.Brand, enabled = true) { actions.perform(OnboardingAction.SET_UP) }
  }
}

/** 1379:1785 (empty: Continue disabled) and 1379:2012 (a name entered: Continue enabled). */
@Composable
private fun NameStep(actions: OnboardingActions) {
  val c = TakuTheme.colors
  val type = TakuTheme.type
  var draft by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
  var tooLong by remember { mutableStateOf(false) }
  val focus = remember { FocusRequester() }
  val keyboard = LocalSoftwareKeyboardController.current
  val ready = OnboardingRules.canContinue(draft.text, composing = draft.composition != null)
  fun submit() { if (ready) actions.perform(OnboardingAction.SUBMIT_NAME, draft.text) }
  // The frames show the keyboard already up for this step.
  LaunchedEffect(Unit) { withFrameNanos {}; focus.requestFocus(); keyboard?.show() }

  // 16.3 uses the same 216 dp panel as 16. Keep the full field width for long names
  // and IME composition. At large font scales the header may grow independently.
  Header(trailing = {
    val limit = OnboardingRules.NAME_MAX
    if (tooLong || draft.text.length == limit) {
      val count = draft.text.length
      BasicText(
        if (count == limit) "$count/$limit" else "Up to $limit characters",
        modifier = Modifier.semantics {
          liveRegion = LiveRegionMode.Polite
          contentDescription = "$count of $limit characters. Use up to $limit characters."
        },
        style = type.bodyMd.copy(color = c.islandText),
      )
    }
  }) {
    BasicText("What should I call you?", style = type.bodyXl.copy(color = c.islandText))
  }
  BasicTextField(
    value = draft,
    onValueChange = {
      tooLong = it.text.length > OnboardingRules.NAME_MAX
      if (!tooLong) draft = it
    },
    singleLine = true,
    textStyle = type.bodyLg.copy(color = c.islandTextStrong),
    cursorBrush = SolidColor(c.islandInk),
    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, autoCorrectEnabled = false, imeAction = ImeAction.Done),
    keyboardActions = KeyboardActions(onDone = { submit() }),
    modifier = Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = "Your name" },
    decorationBox = { field ->
      Box(Modifier.fillMaxWidth().clip(CircleShape).background(c.islandField).padding(12.dp), contentAlignment = Alignment.CenterStart) {
        if (draft.text.isEmpty()) BasicText("Your name...", style = type.bodyLg.copy(color = c.islandPlaceholder), maxLines = 1)
        field()
      }
    },
  )
  Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    // "Skip for now" skips only the name; onboarding continues with the AI connection (2-0).
    IslandButton("Skip for now", IslandButtonStyle.Secondary, enabled = true) { actions.perform(OnboardingAction.SKIP_NAME) }
    IslandButton("Continue", IslandButtonStyle.Canvas, enabled = ready, animateEnabled = true) { submit() }
  }
}

/**
 * The AI step's pages (Figma 1379:2239 "2-0 connect AI", then one page per service: ChatGPT
 * 1379:2331/2454, Jev 1379:2556/2680, fal 1379:2782/2907). They are the card's own navigation:
 * the stored step stays `connect_ai` throughout, every connection goes through the same
 * [OnboardingRepository] calls as before, and only Continue on the last page moves on
 * (FINISH, Google sign-in). A service that is already connected shows its connected state
 * with the way forward; it is not managed here.
 */
private enum class AiPage { INTRO, CHATGPT, JEV, FAL }

@Composable
private fun ConnectAiStep(
  state: OnboardingRepository.State,
  actions: OnboardingActions,
  page: AiPage,
  connecting: Boolean,
  show: (AiPage) -> Unit,
) {
  val services = state.services
  // Fal is null when Taku Audio is not installed: the flow then ends at Jev.
  val pages = listOfNotNull(AiPage.CHATGPT, AiPage.JEV, AiPage.FAL.takeIf { services.fal != null })

  fun open(next: AiPage) {
    when (next) {
      // Arriving at ChatGPT asks for a device code right away, as the frame shows it, but only when
      // there is no AI yet: starting a sign-in switches a working Magpie away (and is refused while
      // a task runs), so with Magpie serving, Connect waits to be tapped.
      AiPage.CHATGPT -> if (services.chatgpt == Connection.NOT_CONNECTED && state.signIn == null && !state.needsNewCode &&
        state.facts.ai == AiAccess.UNAVAILABLE) actions.connectChatGpt()
      // Arriving at Jev first tries a Jev model Magpie already serves (no key needed).
      AiPage.JEV -> if (services.jev == Connection.NOT_CONNECTED) actions.enableJev()
      else -> Unit
    }
    show(next)
  }
  fun forward(from: AiPage) {
    val next = pages.getOrNull(pages.indexOf(from) + 1)
    if (next != null) open(next)
    else if (state.canFinish) actions.perform(OnboardingAction.FINISH)
    else actions.setUpLater()
  }
  fun back() {
    when (page) {
      AiPage.CHATGPT -> {
        // Leaving a sign-in in progress cancels it, as Cancel did; coming back starts a new one.
        actions.leaveChatGpt()
        show(AiPage.INTRO)
      }
      AiPage.JEV -> show(AiPage.CHATGPT)
      AiPage.FAL -> show(AiPage.JEV)
      AiPage.INTRO -> Unit
    }
  }
  // System back follows the card's chevron; on the first page it stays a no-op (OnboardingLayer).
  BackHandler(enabled = page != AiPage.INTRO) { back() }

  if (page == AiPage.INTRO) {
    AiIntro(state.userName, actions::setUpLater) { open(AiPage.CHATGPT) }
  } else {
    val service = page.service
    if (connecting) {
      // Only ChatGPT exposes real cancellation. Leaving key setup is not a rollback.
      if (service == OnboardingService.CHATGPT) ConnectingCard(service, "Cancel") { back() }
      else ConnectingCard(service, "Set up later", actions::setUpLater)
    } else {
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        BackChevron { back() }
        LaterAction(actions::setUpLater)
      }
      ServiceProgress(pages, page, services)
    }
    // Retry and sign-in notices belong only to the page that is still showing that service.
    LaunchedEffect(actions, service) {
      actions.repository.notices.collect { if (it.service == service) actions.toast(it.text) }
    }
    val connection = connectionOf(services, service)
    if (connection == Connection.CONNECTED) {
      ServiceTitle(service, connected = true)
      val next = pages.getOrNull(pages.indexOf(page) + 1)
      val label = next?.let { "Next: ${it.service.label}" } ?: "Continue"
      Row(Modifier.fillMaxWidth()) {
        IslandButton(label, IslandButtonStyle.Primary, enabled = !actions.busy) { forward(page) }
      }
    } else when (service) {
      OnboardingService.CHATGPT -> if (!connecting) ChatGptPage(state, actions) {
        actions.leaveChatGpt()
        forward(page)
      }
      else -> KeyPageContent(service, connection, actions, connecting) { forward(page) }
    }
  }
}

/** 17.8, 17.11, 17.14. A device challenge or renewal always takes precedence over the wait. */
internal fun showConnectionPanel(
  service: OnboardingService, connection: Connection, inFlight: Boolean, hasCode: Boolean, expired: Boolean,
): Boolean = connection != Connection.CONNECTED && (inFlight || connection == Connection.CONNECTING) &&
  (service != OnboardingService.CHATGPT || (!hasCode && !expired))

@Composable
private fun ConnectingCard(service: OnboardingService, action: String, onAction: () -> Unit) {
  val colors = TakuTheme.colors
  val type = TakuTheme.type
  Column(Modifier.fillMaxWidth().heightIn(min = 166.dp)) {
    Eyes(colors.connectingEyes)
    Spacer(Modifier.height(10.dp))
    BasicText(
      "Connecting to ${service.label}…", Modifier.padding(horizontal = 6.dp),
      style = type.bodyXlMedium.copy(color = colors.islandInk, lineHeight = 25.sp, letterSpacing = 0.sp),
    )
    Spacer(Modifier.height(20.dp))
    val position = waitingIndicator()
    androidx.compose.foundation.Canvas(
      Modifier.padding(horizontal = 6.dp).fillMaxWidth().height(3.dp).clip(CircleShape)
        .background(colors.connectingTrack).progressSemantics(),
    ) {
      val width = size.width * (188f / 350f)
      drawRoundRect(
        colors.connectingIndicator, androidx.compose.ui.geometry.Offset((size.width - width) * position, 0f),
        androidx.compose.ui.geometry.Size(width, size.height), androidx.compose.ui.geometry.CornerRadius(size.height / 2f),
      )
    }
    Spacer(Modifier.height(if (service == OnboardingService.CHATGPT) 20.dp else 22.dp))
    Box(
      Modifier.padding(horizontal = 4.dp).fillMaxWidth().heightIn(min = 48.dp)
        .clip(CircleShape).background(colors.islandChip).clickable(role = Role.Button, onClick = onAction),
      contentAlignment = Alignment.Center,
    ) {
      BasicText(action, style = type.bodyLgMedium.copy(color = colors.islandChipText))
    }
  }
}

/** Keep the escape hatch accessible during pending network operations without adding a footer. */
@Composable
private fun LaterAction(onLater: () -> Unit) {
  Box(
    Modifier.heightIn(min = 32.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onLater)
      .padding(horizontal = 8.dp),
    contentAlignment = Alignment.Center,
  ) {
    BasicText("Set up later", style = TakuTheme.type.bodyMd.copy(color = TakuTheme.colors.islandText))
  }
}

private val AiPage.service: OnboardingService get() = when (this) {
  AiPage.JEV -> OnboardingService.JEV
  AiPage.FAL -> OnboardingService.FAL
  else -> OnboardingService.CHATGPT
}

private val OnboardingService.label: String get() = when (this) {
  OnboardingService.CHATGPT -> "ChatGPT"
  OnboardingService.JEV -> "Jev"
  OnboardingService.FAL -> "Fal"
}

private fun connectionOf(services: Services, service: OnboardingService): Connection = when (service) {
  OnboardingService.CHATGPT -> services.chatgpt
  OnboardingService.JEV -> services.jev
  OnboardingService.FAL -> services.fal ?: Connection.NOT_CONNECTED
}

/** 1379:2239: the greeting and "Connect AI Agent", which opens the ChatGPT page. */
@Composable
private fun AiIntro(userName: String?, onLater: () -> Unit, onStart: () -> Unit) {
  val c = TakuTheme.colors
  val type = TakuTheme.type
  val greeting = buildAnnotatedString {
    if (userName == null) append("Nice to meet you.")
    else {
      append("Nice to meet you, ")
      withStyle(SpanStyle(fontFamily = type.bodyXlMedium.fontFamily, fontWeight = type.bodyXlMedium.fontWeight, color = c.islandTextStrong)) { append(userName) }
      append(".")
    }
    append("\nSet up AI connections so I can answer and help with tasks.")
  }
  // The frame draws a back chevron here; there is no step to return to from the AI step (the name
  // is saved or skipped for good), so this page keeps the eyes like the other first pages.
  Header(trailing = { LaterAction(onLater) }) { BasicText(greeting, style = type.bodyXl.copy(color = c.islandText), minLines = 3) }
  Row(Modifier.fillMaxWidth()) {
    IslandButton("Connect AI Agent", IslandButtonStyle.Primary, enabled = true, onClick = onStart)
  }
}

/** The 32 dp back chevron at the top of each service page. */
@Composable
internal fun BackChevron(onBack: () -> Unit) {
  Box(
    Modifier
      .size(32.dp)
      .clip(CircleShape)
      .clickable(onClick = onBack)
      .semantics { role = Role.Button; contentDescription = "Back" },
    contentAlignment = Alignment.Center,
  ) {
    SvgAsset("onboarding/chevron-back.svg", 32.dp, 32.dp)
  }
}

/**
 * One 2 dp segment per service, 4 dp apart: Green/300 once that service is connected, Main/Surface/
 * Secondary for the page being shown, Surface/200 otherwise.
 */
@Composable
private fun ServiceProgress(pages: List<AiPage>, current: AiPage, services: Services) {
  val c = TakuTheme.colors
  Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
    for (page in pages) {
      val color = when {
        connectionOf(services, page.service) == Connection.CONNECTED -> c.accentPositive
        page == current -> c.islandProgress
        else -> c.islandChip
      }
      Box(Modifier.weight(1f).height(2.dp).clip(CircleShape).background(color))
    }
  }
}

/**
 * The service mark (or, once connected, the check in a solid white disc) and Heading/lg title,
 * over its Body/md line.
 */
@Composable
internal fun ServiceTitle(service: OnboardingService, connected: Boolean) {
  val c = TakuTheme.colors
  val type = TakuTheme.type
  val subtitle = when (service) {
    OnboardingService.CHATGPT -> "Answer questions, write and plan"
    OnboardingService.JEV -> "Help you make decisions"
    OnboardingService.FAL -> "Create images, video and audio"
  }
  Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
      if (connected) ConnectedDisc() else ServiceMark(service)
      BasicText(
        if (connected) "${service.label} Connected" else "Connect ${service.label}",
        style = type.headingLg.copy(color = c.islandTextStrong),
      )
    }
    BasicText(subtitle, style = type.bodyMd.copy(color = c.islandText))
  }
}

/** Connected: the existing check in a solid white 20 dp disc (the primary button's colours). */
@Composable
private fun ConnectedDisc() {
  val c = TakuTheme.colors
  Box(Modifier.size(20.dp).background(c.islandAction, CircleShape), contentAlignment = Alignment.Center) {
    TakuIcon(TakuIcons.Check, 12.dp, tint = c.islandActionText)
  }
}

/** The Figma title marks, 20 dp: OpenAI in white, Jev centre-cropped into a circle, fal. */
@Composable
private fun ServiceMark(service: OnboardingService) {
  when (service) {
    OnboardingService.CHATGPT -> SvgAsset("onboarding/chatgpt-openai.svg", 20.dp, 20.dp, tint = TakuTheme.colors.islandInk)
    OnboardingService.JEV -> AssetBitmap("onboarding/jev-mark.png", 20.dp, Modifier.size(20.dp).clip(CircleShape), ContentScale.Crop)
    OnboardingService.FAL -> SvgAsset("onboarding/fal-mark.svg", 20.dp, 20.dp)
  }
}

/**
 * 1379:2331: ChatGPT device-code sign-in, with the broker's real link and one-time code. Arriving
 * here starts the sign-in; Connect stays disabled while it waits for approval on the user's other
 * device, and asks again if a sign-in failed or was never started. The page turns into the
 * connected state (1379:2454) when the account lands.
 */
@Composable
private fun ChatGptPage(state: OnboardingRepository.State, actions: OnboardingActions, onSkip: () -> Unit) {
  val chatgpt = state.services.chatgpt
  var handled by remember(state.needsNewCode) { mutableStateOf(false) }
  if (state.needsNewCode && !actions.busy && !handled) {
    OnboardingDialog(
      title = "Code expired or not approved",
      description = "Request a new code to continue. Your other connections won’t change.",
      dismissLabel = "Skip for now",
      confirmLabel = "New code",
      onDismiss = { handled = true; onSkip() },
      onConfirm = { handled = true; actions.connectChatGpt() },
    )
  }
  val waiting = chatgpt == Connection.CONNECTING || actions.busy
  // Never keep a previous code in the copy wells during verification or a subsequent attempt.
  val signIn = state.signIn
  var copied by remember(signIn) { mutableStateOf<String?>(null) }
  LaunchedEffect(copied) { if (copied != null) { delay(COPIED_MS); copied = null } }
  val type = TakuTheme.type
  val strong = TakuTheme.colors.islandTextStrong

  ServiceTitle(OnboardingService.CHATGPT, connected = false)
  Step(1, "Open this link below") {
    CopyWell("link", signIn?.displayUrl, type.bodyLg.copy(color = strong), copied == "link", waiting) {
      if (signIn != null && actions.copy("Link", signIn.url)) copied = "link"
    }
  }
  Step(2, "Sign in to ChatGPT")
  Step(3, "Enter the code and approve") {
    CopyWell("code", signIn?.code, type.subHeadingLg.copy(color = strong), copied == "code", waiting) {
      if (signIn != null && actions.copy("Code", signIn.code)) copied = "code"
    }
  }
  Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    if (waiting) ConnectionNotice("Connecting to ChatGPT…")
    else Row(Modifier.fillMaxWidth()) {
      IslandButton("Connect", IslandButtonStyle.Primary, enabled = true) { actions.connectChatGpt() }
    }
    Row(Modifier.fillMaxWidth()) {
      IslandButton("Skip for now", IslandButtonStyle.Secondary, enabled = true, onClick = onSkip)
    }
  }
}

/**
 * 1379:2556 (Jev) and 1379:2782 (fal): where to get a key, then the key itself. The key is shown
 * by default and the eye masks it. While it saves (Jev can take up to ~30 s while Magpie lists the
 * model, and may keep connecting in the background after that) the field locks and Connect reads
 * "Connecting…". A failure opens a retry dialog in onboarding and stays inline in Settings.
 */
@Composable
internal fun KeyPage(service: OnboardingService, connection: Connection, actions: ServiceKeyActions, onSkip: () -> Unit) {
  KeyPageContent(service, connection, actions, waitingPanel = false, onSkip)
}

@Composable
private fun KeyPageContent(
  service: OnboardingService, connection: Connection, actions: ServiceKeyActions, waitingPanel: Boolean, onSkip: () -> Unit,
) {
  val c = TakuTheme.colors
  val type = TakuTheme.type
  val (who, keysUrl) = when (service) {
    OnboardingService.JEV -> "Jev" to JEV_KEYS_URL
    else -> "fal" to FAL_KEYS_URL
  }
  // The key itself is never put in saved instance state.
  var draft by remember(service) { mutableStateOf("") }
  var shown by rememberSaveable(service) { mutableStateOf(true) }
  var error by remember(service) { mutableStateOf<String?>(null) }
  var copied by remember(service) { mutableStateOf(false) }
  LaunchedEffect(copied) { if (copied) { delay(COPIED_MS); copied = false } }
  val keyboard = LocalSoftwareKeyboardController.current
  val connecting = actions.busy || connection == Connection.CONNECTING
  val ready = OnboardingRules.canSaveKey(service, draft) && !connecting
  fun save() {
    if (!ready) return
    error = null
    keyboard?.hide()
    actions.saveKey(service, draft, onSaved = {}, onError = { error = it })
  }

  // Keep the draft and error callback in this composition while a key is validated.
  if (waitingPanel) return
  ServiceTitle(service, connected = false)
  val saved = connection == Connection.SAVED_PENDING
  if (saved) ConnectionNotice("Saved · verification pending")
  Step(1, "Sign up or sign in to $who") {
    CopyWell("link", keysUrl, type.bodyLg.copy(color = c.islandTextStrong), copied, waiting = false) {
      if (actions.copy("Link", keysUrl)) copied = true
    }
  }
  Step(2, "Create and copy an API key")
  Step(3, if (saved) "Edit or paste the key to retry" else "Paste the key below") {
    BasicTextField(
      value = draft,
      onValueChange = { if (it.length <= 4096) { draft = it; error = null } },
      enabled = !connecting,
      singleLine = true,
      textStyle = type.bodyLg.copy(color = c.islandText),
      cursorBrush = SolidColor(c.islandInk),
      visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
      keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Done),
      keyboardActions = KeyboardActions(onDone = { save() }),
      modifier = Modifier.fillMaxWidth().semantics { contentDescription = "$who API key" },
      decorationBox = { field ->
        Well {
          Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (draft.isEmpty()) BasicText("API key", style = type.bodyLg.copy(color = c.islandPlaceholder), maxLines = 1)
            field()
          }
          // The eye shows the key's state: open while shown (the default), slashed while masked.
          Box(
            Modifier
              .size(32.dp)
              .clip(CircleShape)
              .clickable { shown = !shown }
              .semantics { role = Role.Button; contentDescription = if (shown) "Hide key" else "Show key" },
            contentAlignment = Alignment.Center,
          ) {
            if (shown) SvgAsset("onboarding/eye.svg", 18.1495.dp, 18.dp) else SvgAsset("onboarding/eye-off.svg", 18.dp, 18.dp)
          }
        }
      },
    )
    error?.let { message ->
      if (actions is OnboardingActions) {
        // 17.12 / 17.15. Return to the same key for editing. The dialog never
        // receives its value, and only the explicit skip button advances.
        OnboardingDialog(
          title = "Couldn’t connect to ${service.label}",
          description = message,
          dismissLabel = "Skip for now",
          confirmLabel = "Try again",
          onDismiss = { error = null; onSkip() },
          onConfirm = { error = null },
          onCancel = { error = null },
        )
      } else {
        BasicText(message, style = type.bodyMd.copy(color = c.islandTextStrong), modifier = Modifier.padding(horizontal = 12.dp))
      }
    }
  }
  Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    if (connecting) ConnectionNotice("Connecting to $who…")
    else Row(Modifier.fillMaxWidth()) {
      IslandButton(if (saved) "Retry" else "Connect", IslandButtonStyle.Primary, enabled = ready) { save() }
    }
    // A text action, 40 dp tall: Body/Medium/lg in Surface/800, no fill.
    Box(
      Modifier
        .fillMaxWidth()
        .heightIn(min = 40.dp)
        .clip(CircleShape)
        .clickable(enabled = !actions.busy, onClick = onSkip)
        .semantics { role = Role.Button; if (actions.busy) disabled() },
      contentAlignment = Alignment.Center,
    ) {
      BasicText("Skip for now", style = type.bodyLgMedium.copy(color = c.islandText), maxLines = 1)
    }
  }
}

/** A numbered step: the number in a 28 dp Surface/200 ring, 8 dp, the instruction; then its well. */
@Composable
private fun Step(number: Int, text: String, content: (@Composable () -> Unit)? = null) {
  val c = TakuTheme.colors
  val type = TakuTheme.type
  Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
      Box(Modifier.size(28.dp).border(1.dp, c.islandChip, CircleShape), contentAlignment = Alignment.Center) {
        BasicText(number.toString(), style = type.bodyLgMedium.copy(color = c.islandTextStrong, textAlign = TextAlign.Center))
      }
      BasicText(text, style = type.bodyLg.copy(color = c.islandText))
    }
    content?.invoke()
  }
}

/** Surface/50 row, radius 24, 12 dp in at the start and 8 dp elsewhere, at least 48 dp tall. */
@Composable
private fun Well(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
  Row(
    modifier
      .fillMaxWidth()
      .heightIn(min = 48.dp)
      .clip(RoundedCornerShape(24.dp))
      .background(TakuTheme.colors.islandWell)
      .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(10.dp),
    content = content,
  )
}

/**
 * A value to use on another device with its copy button (32 dp, Surface/200). Working dots stand
 * in until the value arrives; the button shows the white check disc for a moment once copied.
 */
@Composable
private fun CopyWell(what: String, value: String?, style: TextStyle, copied: Boolean, waiting: Boolean, onCopy: () -> Unit) {
  val c = TakuTheme.colors
  Well {
    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
      when {
        value != null -> BasicText(value, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
        waiting -> WorkingDots(ink = c.islandInk)
        else -> BasicText("—", style = style.copy(color = c.islandPlaceholder), maxLines = 1)
      }
    }
    Box(
      Modifier
        .size(32.dp)
        .clip(CircleShape)
        .background(if (copied) c.islandAction else c.islandChip)
        .clickable(enabled = value != null, onClick = onCopy)
        .semantics { role = Role.Button; contentDescription = "Copy $what"; if (value == null) disabled() },
      contentAlignment = Alignment.Center,
    ) {
      if (copied) TakuIcon(TakuIcons.Check, 16.dp, tint = c.islandActionText)
      else SvgAsset("onboarding/copy.svg", 18.dp, 18.dp)
    }
  }
}

/** 19.1 / 19.4 — both paths require an explicit choice on the greeting. */
@Composable
private fun AllSetStep(userName: String?, hasFeedContent: Boolean, actions: OnboardingActions) {
  val c = TakuTheme.colors
  val type = TakuTheme.type
  val text = buildAnnotatedString {
    append("You’re all set")
    if (userName != null) {
      append(", ")
      withStyle(SpanStyle(fontFamily = type.bodyXlMedium.fontFamily, fontWeight = type.bodyXlMedium.fontWeight, color = c.islandTextStrong)) { append(userName) }
    }
    append(".\n")
    append(if (hasFeedContent) "Hold a card to pin it or ask Taku."
      else "Your Feed is ready. Connect your apps later, or try a suggestion now.")
  }
  Header { BasicText(text, style = type.bodyXl.copy(color = c.islandText), minLines = 3) }
  Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    IslandButton("I’ll explore", IslandButtonStyle.Secondary, enabled = !actions.busy, compact = true) {
      actions.perform(OnboardingAction.EXPLORE)
    }
    IslandButton("Let’s do something", IslandButtonStyle.Canvas, enabled = !actions.busy, compact = true) {
      actions.perform(OnboardingAction.NEXT)
    }
  }
}

/** 19.2 / 19.5 — each explicit tap starts a real assistant request. */
@Composable
private fun SuggestionsStep(actions: OnboardingActions) {
  Message("Let’s make today a little easier.\nWhat shall we start with?")
  // Keep the design widths when all labels fit. At large font scales a wrapped
  // label can otherwise run into the rounded ends of the pill.
  val measurer = rememberTextMeasurer()
  val style = TakuTheme.type.bodyLgMedium
  val gap = 8.dp
  val density = LocalDensity.current
  val suggestions = OnboardingSuggestion.entries
  fun weightOf(suggestion: OnboardingSuggestion) = when (suggestion) {
    OnboardingSuggestion.CATCH_UP -> 114f
    OnboardingSuggestion.PLAN_DAY -> 110f
    OnboardingSuggestion.COMMUTE -> 116f
  }
  BoxWithConstraints(Modifier.widthIn(max = 356.dp).fillMaxWidth()) {
    val usable = constraints.maxWidth - (suggestions.size - 1) * with(density) { gap.roundToPx() }
    val stack = suggestions.any { suggestion ->
      val label = measurer.measure(suggestion.label, style, softWrap = false)
      label.size.width + 2 * with(density) { 6.dp.roundToPx() } > usable * weightOf(suggestion) / 340f
    }
    if (stack) {
      Column(verticalArrangement = Arrangement.spacedBy(gap)) {
        for (suggestion in suggestions) SuggestionPill(Modifier.fillMaxWidth(), suggestion, actions)
      }
    } else {
      Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(gap)) {
        for (suggestion in suggestions) {
          SuggestionPill(Modifier.weight(weightOf(suggestion)).fillMaxHeight(), suggestion, actions)
        }
      }
    }
  }
}

@Composable
private fun SuggestionPill(modifier: Modifier, suggestion: OnboardingSuggestion, actions: OnboardingActions) {
  IslandPill(
    modifier, suggestion.label, IslandButtonStyle.Secondary,
    enabled = !actions.busy, animateEnabled = false, compact = true,
  ) {
    actions.perform(OnboardingAction.SUGGEST, suggestion.id)
  }
}

@Composable
internal fun Message(text: String) = Message(text, minLines = 1)

@Composable
internal fun Message(text: String, minLines: Int) {
  val c = TakuTheme.colors
  Header { BasicText(text, style = TakuTheme.type.bodyXl.copy(color = c.islandText), minLines = minLines) }
}

/** Eyes over the message, 4 dp apart (Figma 1155:531). */
@Composable
private fun Header(trailing: (@Composable () -> Unit)? = null, message: @Composable () -> Unit) {
  Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
      Eyes()
      trailing?.invoke()
    }
    message()
  }
}

/** Two 6×12 Main/Surface/Default pills, 4 dp apart, centred in a 32 dp box (Figma "Eyes"). */
@Composable
private fun Eyes(ink: Color = TakuTheme.colors.islandInk) {
  Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
    Row(Modifier.blink(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
      repeat(2) { Box(Modifier.width(6.dp).height(12.dp).clip(CircleShape).background(ink)) }
    }
  }
}

internal enum class IslandButtonStyle { Brand, Primary, Canvas, Google, Secondary }

/** Full-width pill action: 12/8 dp padding, Body/Medium/lg (Figma 1155:539, 1155:861, 1155:863). */
@Composable
internal fun RowScope.IslandButton(
  label: String,
  style: IslandButtonStyle,
  enabled: Boolean,
  animateEnabled: Boolean = false,
  compact: Boolean = false,
  onClick: () -> Unit,
) {
  IslandPill(Modifier.weight(1f), label, style, enabled, animateEnabled, compact, onClick)
}

@Composable
private fun IslandPill(
  modifier: Modifier,
  label: String,
  style: IslandButtonStyle,
  enabled: Boolean,
  animateEnabled: Boolean,
  compact: Boolean,
  onClick: () -> Unit,
) {
  val c = TakuTheme.colors
  val (fill, ink) = when (style) {
    IslandButtonStyle.Brand -> c.islandBrand to c.islandActionText
    IslandButtonStyle.Canvas -> c.onboardingAction to c.islandActionText
    IslandButtonStyle.Google, IslandButtonStyle.Primary -> c.islandAction to c.islandActionText
    IslandButtonStyle.Secondary -> c.islandChip to c.islandChipText
  }
  val progress = if (animateEnabled) buttonProgress(enabled) else if (enabled) 1f else 0f
  Row(
    modifier
      .clip(CircleShape)
      .background(lerp(c.islandActionDisabled, fill, progress))
      .clickable(enabled = enabled, onClick = onClick)
      .semantics { role = Role.Button; if (!enabled) disabled() }
      .heightIn(min = 40.dp)
      .padding(horizontal = if (compact) 6.dp else 12.dp, vertical = 8.dp),
    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    if (style == IslandButtonStyle.Google) SvgAsset("onboarding/google.svg", 16.dp, 16.dp)
    BasicText(
      label,
      style = TakuTheme.type.bodyLgMedium.copy(color = lerp(c.islandActionDisabledText, ink, progress), textAlign = TextAlign.Center),
    )
  }
}

/**
 * A bundled raster asset, decoded once and downsampled (by powers of two) to no less than [drawn]
 * on its short side, so a large source costs only what it shows. The file itself is unchanged.
 */
@Composable
private fun AssetBitmap(path: String, drawn: Dp, modifier: Modifier, contentScale: ContentScale = ContentScale.FillBounds) {
  val context = LocalContext.current
  val target = with(LocalDensity.current) { drawn.roundToPx() }.coerceAtLeast(1)
  val bitmap = remember(path, target) {
    runCatching {
      val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      context.assets.open(path).use { BitmapFactory.decodeStream(it, null, bounds) }
      var sample = 1
      while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= target) sample *= 2
      val options = BitmapFactory.Options().apply { inSampleSize = sample }
      context.assets.open(path).use { BitmapFactory.decodeStream(it, null, options) }?.asImageBitmap()
    }.onFailure { Log.w("TakuOnboarding", "could not draw $path", it) }.getOrNull()
  }
  if (bitmap != null) Image(bitmap, contentDescription = null, contentScale = contentScale, modifier = modifier)
  else Spacer(modifier)
}

/** Rasterizes a bundled SVG at display density without changing its geometry; [tint] recolours it. */
@Composable
private fun SvgAsset(path: String, width: Dp, height: Dp, tint: Color? = null) {
  val context = LocalContext.current
  val density = LocalDensity.current
  val w = with(density) { width.roundToPx() }
  val h = with(density) { height.roundToPx() }
  val bitmap = remember(path, w, h) {
    runCatching {
      val svg = context.assets.open(path).use { SVG.getFromInputStream(it) }
      Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
        val canvas = Canvas(it)
        canvas.scale(w / svg.documentWidth, h / svg.documentHeight)
        svg.renderToCanvas(canvas)
      }.asImageBitmap()
    }.onFailure { Log.w("TakuOnboarding", "could not draw $path", it) }.getOrNull()
  }
  if (bitmap != null) Image(bitmap, contentDescription = null, colorFilter = tint?.let { ColorFilter.tint(it) }, modifier = Modifier.size(width, height))
  else Spacer(Modifier.size(width, height))
}

internal val CARD_RADIUS = 40.dp
/** How long a copied link or code keeps its check mark. */
private const val COPIED_MS = 2_000L
/** Where each service's API keys are made (Figma 1379:2659, 1382:3245). */
private const val JEV_KEYS_URL = "https://console.typesafe.ai/keys"
private const val FAL_KEYS_URL = "https://fal.ai/dashboard/keys"
