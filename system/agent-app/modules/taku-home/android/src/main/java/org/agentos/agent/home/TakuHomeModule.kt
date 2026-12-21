package org.agentos.agent.home

import com.facebook.react.bridge.ReactContext
import expo.modules.kotlin.exception.Exceptions
import expo.modules.kotlin.functions.Coroutine
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.agentos.agent.home.feed.FeedActions
import org.agentos.agent.home.feed.FeedException
import org.agentos.agent.home.feed.FeedGeneration
import org.agentos.agent.home.feed.FeedOrigin
import org.agentos.agent.home.feed.FeedRepository
import org.agentos.agent.home.panels.PanelDirectory
import org.agentos.agent.home.panels.PanelNavigation
import org.json.JSONObject

/**
 * JavaScript bridge for `TakuFeedCard` and `TakuPanel` surfaces (see CONTRACT.md "Native module
 * TakuHome"). Panel content is not bridged here: pages read the native matter through the
 * Assistant Interface. This module only projects the desktop's directory and navigation state so
 * a root knows which Panel it shows and when to reread the list.
 */
class TakuHomeModule : Module() {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var watcher: Job? = null
  private var panelWatcher: Job? = null
  private var navigationWatcher: Job? = null

  private val context: ReactContext
    get() = appContext.reactContext as? ReactContext ?: throw Exceptions.ReactContextLost()

  override fun definition() = ModuleDefinition {
    Name("TakuHome")
    Events("onCardChanged", "onCardState", "onPanelsChanged", "onPanelNavigation")

    View(VoiceEffectExpoView::class) {
      Prop("kind") { view: VoiceEffectExpoView, value: String -> view.effect.kind = value }
      Prop("target") { view: VoiceEffectExpoView, value: String -> view.effect.target = value }
      Prop("level") { view: VoiceEffectExpoView, value: Float -> view.effect.level = value }
      Prop("flat") { view: VoiceEffectExpoView, value: Boolean -> view.effect.flat = value }
      OnViewDidUpdateProps { view: VoiceEffectExpoView -> view.effect.update() }
    }


    Function("beginFeedGeneration") { attemptId: String ->
      FeedGeneration.begin(attemptId, context)
    }

    Function("completeFeedGeneration") { attemptId: String, receiptJson: String ->
      FeedGeneration.complete(attemptId, receiptJson, context)
    }

    Function("getCard") { cardId: String ->
      val repo = FeedRepository.get(context)
      val card = repo.card(cardId) ?: return@Function null
      // A live card says whether it is a draft; the body may then offer to point at its elements.
      repo.live(cardId)?.let { JSONObject(card.json.toString()).put("live", it.describe()).toString() } ?: card.json.toString()
    }

    Function("getCardState") { cardId: String ->
      try {
        FeedRepository.get(context).cardState(cardId).let { JSONObject().put("state", it.opt("state")).put("revision", it.opt("stateRevision")).toString() }
      } catch (_: FeedException) { null }
    }

    Function("cardInput") { cardId: String, path: String, valueJson: String ->
      try {
        val value = org.json.JSONTokener(valueJson).nextValue()
        FeedRepository.get(context).cardInput(cardId, path, if (value == JSONObject.NULL) null else value, FeedOrigin.GUI)
        true
      } catch (_: Exception) { false }
    }

    Function("reportCardIssues") { cardId: String, issuesJson: String ->
      val issues = runCatching { org.json.JSONArray(issuesJson) }.getOrNull() ?: return@Function
      FeedRepository.get(context).liveIssues(cardId, List(issues.length()) { index ->
        issues.optJSONObject(index)?.let { "${it.optString("element")}: ${it.optString("message")}" } ?: issues.optString(index)
      }.take(32))
    }

    Function("touchCard") { cardId: String, id: String, rectJson: String ->
      val target = runCatching { JSONObject(rectJson) }.getOrNull()?.let { rect ->
        org.agentos.agent.home.feed.CardSelection(id, rect.getDouble("x").toFloat(), rect.getDouble("y").toFloat(),
          rect.getDouble("width").toFloat(), rect.getDouble("height").toFloat())
      }
      val repo = FeedRepository.get(context)
      if (repo.live(cardId)?.needsLogic == true) {
        repo.liveTarget(cardId, target)
        org.agentos.agent.home.cards.LiveCards.get(context).settle(listOf(cardId), FeedOrigin.GUI)
      }
    }

    Function("selectCardElement") { cardId: String, elementJson: String, rectJson: String ->
      val rect = runCatching { JSONObject(rectJson) }.getOrNull()
      val selection = if (elementJson == "null" || rect == null) null else org.agentos.agent.home.feed.CardSelection(
        elementJson.take(org.agentos.agent.home.cards.LiveCards.MAX_SELECTED),
        rect.optDouble("x", 0.0).toFloat(), rect.optDouble("y", 0.0).toFloat(), rect.optDouble("width", 0.0).toFloat(), rect.optDouble("height", 0.0).toFloat(),
      )
      FeedRepository.get(context).liveSelect(cardId, selection)
    }

    Function("readAssetText") { path: String ->
      if (!path.startsWith("feed/") || path.contains("..") || !path.endsWith(".svg")) return@Function null
      try {
        context.assets.open(path).bufferedReader().use { it.readText() }
      } catch (_: java.io.IOException) {
        null
      }
    }

    Function("reportCardHeight") { cardId: String, heightDp: Double ->
      if (heightDp > 0 && heightDp < 4000) FeedRepository.get(context).setHeight(cardId, heightDp.toFloat())
    }

    /**
     * Reopens the Jev or Fal setup page (Figma 2-3 / 2-5) from the chat: a GUI card Jev could not
     * compose, or dictation that needs a fal key. Answers `{ok}` or `{ok:false, code}`.
     */
    Function("openAiSetup") { service: String ->
      try {
        val target = org.agentos.agent.home.onboarding.OnboardingService.parse(service)
          ?: throw org.agentos.agent.home.onboarding.OnboardingException("INVALID_SERVICE", "service must be jev or fal")
        org.agentos.agent.home.onboarding.ServiceSetup.open(context, target)
        JSONObject().put("ok", true).toString()
      } catch (e: org.agentos.agent.home.onboarding.OnboardingException) {
        JSONObject().put("ok", false).put("code", e.code).put("message", e.message).toString()
      }
    }

    /** The desktop's actual navigation state; the same projection the native provider serves. */
    Function("panelNavigation") { PanelNavigation.state.value.toJson().toString() }

    AsyncFunction("dispatchAction") Coroutine { cardId: String, actionId: String, valuesJson: String ->
      try {
        val values = if (valuesJson.isBlank()) JSONObject() else JSONObject(valuesJson)
        JSONObject().put("ok", true).put("result", FeedActions.dispatch(context, cardId, actionId, values, FeedOrigin.GUI)).toString()
      } catch (e: FeedException) {
        JSONObject().put("ok", false).put("code", e.code).put("message", e.message).toString()
      }
    }

    OnStartObserving {
      watcher?.cancel()
      watcher = scope.launch {
        launch { FeedRepository.get(context).stateChanges.collect { id -> sendEvent("onCardState", mapOf("cardId" to id)) } }
        FeedRepository.get(context).changes.collect { id -> sendEvent("onCardChanged", mapOf("cardId" to id)) }
      }
    }

    OnStopObserving {
      watcher?.cancel()
      watcher = null
    }

    // A committed directory change is only an invalidation token; the list rereads its pages.
    OnStartObserving("onPanelsChanged") {
      val directory = PanelDirectory.get(context)
      directory.start()
      panelWatcher?.cancel()
      panelWatcher = scope.launch {
        directory.state.collect { state ->
          if (state.listRevision >= 0) sendEvent("onPanelsChanged", mapOf("listRevision" to state.listRevision))
        }
      }
    }

    OnStopObserving("onPanelsChanged") {
      panelWatcher?.cancel()
      panelWatcher = null
    }

    OnStartObserving("onPanelNavigation") {
      navigationWatcher?.cancel()
      navigationWatcher = scope.launch {
        PanelNavigation.state.collect { snapshot ->
          sendEvent(
            "onPanelNavigation",
            mapOf("available" to snapshot.available, "visible" to snapshot.visible, "selectedPanelId" to snapshot.selectedPanelId),
          )
        }
      }
    }

    OnStopObserving("onPanelNavigation") {
      navigationWatcher?.cancel()
      navigationWatcher = null
    }

    OnDestroy {
      watcher?.cancel()
      panelWatcher?.cancel()
      navigationWatcher?.cancel()
    }
  }
}
