// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.island

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.agentos.agent.home.R
import org.agentos.agent.home.assistant.AssistantException
import org.agentos.agent.home.assistant.AssistantSession

/**
 * Private target for the island's session-bound PendingIntent. Never start another call on retry. A
 * newer call's tap can arrive through [onNewIntent] while an earlier attempt or its Retry prompt is
 * still on screen: it replaces both and opens the newly named session ([LiveOpenFlow]).
 */
class LiveOpenActivity : Activity() {
  private val scope = MainScope()
  private val flow = LiveOpenFlow()
  private var job: Job? = null
  private var retry: Dialog? = null
  private var spinner: View? = null

  override fun onCreate(state: Bundle?) {
    super.onCreate(state)
    val attempt = flow.tap(intent.getStringExtra(LiveIslandCard.EXTRA_SESSION)) ?: run { finish(); return }
    val dark = isDarkMode()
    val root = FrameLayout(this).apply { setBackgroundColor(0x00000000) }
    val spinnerPill = FrameLayout(this).apply {
      background = pillDrawable(if (dark) 0xEB202020.toInt() else 0xEBFFFFFF.toInt(), dp(24f))
      val pad = dpInt(16f)
      setPadding(pad, pad, pad, pad)
      addView(
        ProgressBar(this@LiveOpenActivity).apply {
          indeterminateTintList = ColorStateList.valueOf(if (dark) 0xEBFFFFFF.toInt() else 0xEB1B1B1B.toInt())
        },
        FrameLayout.LayoutParams(dpInt(28f), dpInt(28f), Gravity.CENTER),
      )
    }
    spinner = spinnerPill
    root.addView(spinnerPill, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    setContentView(root)
    open(attempt)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    flow.tap(intent.getStringExtra(LiveIslandCard.EXTRA_SESSION))?.let(::open)
  }

  private fun open(attempt: LiveOpenFlow.Attempt) {
    // The previous attempt and its prompt belong to an earlier tap; only the newest may act.
    job?.cancel()
    retry?.dismiss()
    retry = null
    spinner?.visibility = View.VISIBLE
    job = scope.launch(Dispatchers.Main.immediate) {
      val failure = try {
        AssistantSession.get(this@LiveOpenActivity).openLiveConversation(attempt.sessionId)
        null
      } catch (e: CancellationException) {
        throw e
      } catch (e: AssistantException) {
        e.code
      }
      when (flow.finished(attempt, failure)) {
        LiveOpenFlow.Outcome.CLOSE -> finish()
        LiveOpenFlow.Outcome.PROMPT -> prompt()
        LiveOpenFlow.Outcome.STALE -> Unit
      }
    }
  }

  private fun prompt() {
    spinner?.visibility = View.GONE
    val dark = isDarkMode()
    val cardFill = if (dark) 0xFF202020.toInt() else 0xFFFFFFFF.toInt()
    val textPrimary = if (dark) 0xEBFFFFFF.toInt() else 0xEB1B1B1B.toInt()
    val secondaryFill = if (dark) 0x1AFFFFFF else 0x14000000
    val primaryFill = if (dark) 0xFFFFFFFF.toInt() else 0xFF1B1B1B.toInt()
    val primaryText = if (dark) 0xFF1B1B1B.toInt() else 0xFFFFFFFF.toInt()

    val dialog = Dialog(this)
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
    dialog.setCanceledOnTouchOutside(true)
    dialog.setOnCancelListener { finish() }

    val card = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      background = pillDrawable(cardFill, dp(32f))
      val pad = dpInt(20f)
      setPadding(pad, pad, pad, pad)
    }

    val message = TextView(this).apply {
      text = getString(R.string.live_island_open_failed)
      setTextColor(textPrimary)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
      setLineSpacing(dp(4f), 1f)
      gravity = Gravity.CENTER
    }
    card.addView(message, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
      bottomMargin = dpInt(20f)
    })

    val buttons = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }
    val cancelButton = pillButton(getString(android.R.string.cancel), secondaryFill, textPrimary) {
      dialog.dismiss()
      finish()
    }
    val retryButton = pillButton(getString(R.string.live_island_retry), primaryFill, primaryText) {
      dialog.dismiss()
      flow.retry()?.let(::open)
    }
    buttons.addView(cancelButton, LinearLayout.LayoutParams(0, dpInt(48f), 1f).apply { marginEnd = dpInt(8f) })
    buttons.addView(retryButton, LinearLayout.LayoutParams(0, dpInt(48f), 1f))
    card.addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

    dialog.setContentView(card)
    dialog.window?.apply {
      setBackgroundDrawable(ColorDrawable(0))
      addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
      setDimAmount(0.48f)
      val maxWidth = dpInt(332f)
      val screenMargin = dpInt(32f)
      val width = minOf(maxWidth, resources.displayMetrics.widthPixels - screenMargin)
      setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
    }
    dialog.show()
    retry = dialog
  }

  private fun pillButton(label: CharSequence, fill: Int, ink: Int, onClick: () -> Unit): TextView =
    TextView(this).apply {
      text = label
      setTextColor(ink)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
      typeface = Typeface.create(Typeface.SANS_SERIF, 500, false)
      gravity = Gravity.CENTER
      isClickable = true
      isFocusable = true
      background = pillDrawable(fill, dp(999f))
      setOnClickListener { onClick() }
    }

  private fun pillDrawable(color: Int, radiusPx: Float): GradientDrawable =
    GradientDrawable().apply {
      shape = GradientDrawable.RECTANGLE
      setColor(color)
      cornerRadius = radiusPx
    }

  private fun isDarkMode(): Boolean =
    (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

  private fun dp(value: Float): Float =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

  private fun dpInt(value: Float): Int = Math.round(dp(value))

  override fun onStop() {
    job?.cancel()
    flow.stop()
    if (!isChangingConfigurations) finish()
    super.onStop()
  }

  override fun onDestroy() {
    scope.cancel()
    retry?.dismiss()
    super.onDestroy()
  }
}
