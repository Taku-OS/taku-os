package org.agentos.agent.home

import android.content.Intent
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
import kotlinx.coroutines.withContext
import org.agentos.agent.home.feed.FeedGeneration
import org.agentos.agent.home.onboarding.OnboardingRepository
import org.agentos.agent.home.panels.PanelDirectory
import org.json.JSONObject

/**
 * What the app's JavaScript uses of Taku Home (see CONTRACT.md "Native module TakuHome"): bundled
 * card assets, Feed generation, AI setup, and when to reread the Panel directory. Home draws its own
 * Feed cards and Panel pages; nothing of them is bridged here.
 */
class TakuHomeModule : Module() {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var panelWatcher: Job? = null

  private val context: ReactContext
    get() = appContext.reactContext as? ReactContext ?: throw Exceptions.ReactContextLost()

  override fun definition() = ModuleDefinition {
    Name("TakuHome")
    Events("onPanelsChanged")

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

    /**
     * Reopens the Jev or Fal setup page (Figma 2-3 / 2-5) from the chat, as for dictation that needs
     * a fal key. Answers `{ok}` or `{ok:false, code}`.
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

    AsyncFunction("canResumeSetup") Coroutine { ->
      withContext(Dispatchers.IO) { OnboardingRepository.get(context).canResume() }
    }

    AsyncFunction("resumeSetup") Coroutine { ->
      val app = context
      withContext(Dispatchers.IO) { OnboardingRepository.get(app).resumeSetup() }
      withContext(Dispatchers.Main) {
        app.startActivity(Intent(app, HomeActivity::class.java).setAction(Intent.ACTION_MAIN)
          .addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
      }
      true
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

    OnDestroy { panelWatcher?.cancel() }
  }
}
