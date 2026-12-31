package org.agentos.agent.home.steward

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.util.Log
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.facebook.react.ReactApplication
import com.facebook.react.ReactHost
import com.facebook.react.interfaces.fabric.ReactSurface
import com.facebook.react.modules.core.DefaultHardwareBackBtnHandler
import org.agentos.agent.home.R
import org.agentos.agent.home.design.drawBehindSystemBars

/**
 * One My projects session on its own window, in the system's light or dark: the React root `TakuStewardSession` on the
 * app's shared ReactHost, never MainActivity or the Expo Router stack. Opened from the My projects
 * page (stacked on Home's task) or from a lock-screen card (its own task), so one Back — the
 * header's back button or the system edge swipe — finishes it and lands where the person was.
 * Session sheets live in this window and get Back before the activity finishes.
 */
class StewardSessionActivity : AppCompatActivity(), DefaultHardwareBackBtnHandler {
  private var host: ReactHost? = null
  private var surface: ReactSurface? = null

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val container = FrameLayout(this)
    // React draws under the status and navigation bars (safe-area insets); only the keyboard
    // shrinks the root so the composer stays above it.
    ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
      view.setPadding(0, 0, 0, insets.getInsets(WindowInsetsCompat.Type.ime()).bottom)
      insets
    }
    setContentView(container)
    onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
      override fun handleOnBackPressed() {
        if (host?.onBackPressed() != true) finish()
      }
    })
    val ids = Ids.from(intent)
    if (ids == null) {
      finish()
      return
    }
    host = (application as? ReactApplication)?.reactHost
    followSystemAppearance()
    val reactHost = host ?: return finish()
    try {
      val created = reactHost.createSurface(this, COMPONENT, ids.props()).also { it.start() }
      surface = created
      created.view?.let { container.addView(it, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT) }
    } catch (e: RuntimeException) {
      Log.e(TAG, "cannot start the session surface", e)
      finish()
    }
  }

  /** The activity stays when the system changes its appearance (uiMode in the manifest). */
  override fun onConfigurationChanged(newConfig: Configuration) {
    super.onConfigurationChanged(newConfig)
    followSystemAppearance()
  }

  private fun followSystemAppearance() {
    drawBehindSystemBars(resources.configuration.isNightModeActive)
    window.setBackgroundDrawableResource(R.color.taku_steward_canvas)
    // React Native hears of it only from its activities, and keeps what it heard last.
    host?.onConfigurationChanged(this)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    val next = Ids.from(intent) ?: return
    if (next == Ids.from(this.intent)) return
    setIntent(intent)
    recreate()
  }

  override fun onResume() {
    super.onResume()
    // Back and the photo picker use React's current activity.
    host?.onHostResume(this, this)
  }

  override fun onPause() {
    host?.onHostPause(this)
    super.onPause()
  }

  override fun onDestroy() {
    surface?.let { runCatching { it.stop() } }
    surface = null
    host?.onHostDestroy(this)
    super.onDestroy()
  }

  /** React's default back action (BackHandler.exitApp, unhandled hardware back): leave the session. */
  override fun invokeDefaultOnBackPressed() = finish()

  internal data class Ids(val computerId: String, val sessionId: String, val openDiff: Boolean) {
    fun props() = Bundle().apply {
      putString(EXTRA_COMPUTER, computerId)
      putString(EXTRA_SESSION, sessionId)
      putBoolean(EXTRA_OPEN_DIFF, openDiff)
    }

    companion object {
      private val pattern = Regex("^[A-Za-z0-9._:@-]{1,160}$")

      private fun validSegment(value: String?) =
        value != null && value != "." && value != ".." && pattern.matches(value)

      fun valid(computerId: String?, sessionId: String?) = validSegment(computerId) && validSegment(sessionId)

      fun from(intent: Intent?): Ids? {
        val computerId = intent?.getStringExtra(EXTRA_COMPUTER)
        val sessionId = intent?.getStringExtra(EXTRA_SESSION)
        if (!valid(computerId, sessionId)) return null
        return Ids(computerId!!, sessionId!!, intent.getBooleanExtra(EXTRA_OPEN_DIFF, false))
      }
    }
  }

  companion object {
    const val COMPONENT = "TakuStewardSession"
    const val EXTRA_COMPUTER = "computerId"
    const val EXTRA_SESSION = "sessionId"
    const val EXTRA_OPEN_DIFF = "openDiff"
    private const val TAG = "TakuStewardSession"

    /**
     * Opens one session. From an activity (the My projects page on Home) it stacks on that task so
     * Back returns straight to it; from elsewhere (a notification) it starts its own task.
     */
    fun intent(context: Context, computerId: String, sessionId: String, openDiff: Boolean, fromActivity: Boolean): Intent =
      Intent(context, StewardSessionActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .putExtra(EXTRA_COMPUTER, computerId)
        .putExtra(EXTRA_SESSION, sessionId)
        .putExtra(EXTRA_OPEN_DIFF, openDiff)
        .apply { if (!fromActivity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
  }
}
