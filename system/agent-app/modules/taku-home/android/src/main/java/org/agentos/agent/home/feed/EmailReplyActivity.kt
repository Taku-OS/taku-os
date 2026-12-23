package org.agentos.agent.home.feed

import android.content.DialogInterface
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.agentos.agent.home.R
import org.agentos.agent.home.assistant.AgentGateway
import org.agentos.agent.home.assistant.GatewayException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Taku's reply sheet for an automatic reminders card's suggested reply (`reply-email`): who it goes
 * to and its subject, an optional Cc, and the suggested reply to edit. Nothing is sent until the user
 * taps Send; the system assistant then replies in the email's own thread (`connectors` `reply`) with
 * the thread and recipient the card was published with, and takes the card down. A failure keeps the
 * sheet open with the reason, so the user can try again or cancel.
 */
class EmailReplyActivity : AppCompatActivity() {
  private var dialog: AlertDialog? = null
  private var sending = false

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val cardId = intent.getStringExtra(CARD_ID) ?: return finish()
    val actionId = intent.getStringExtra(ACTION_ID) ?: return finish()
    val repo = FeedRepository.get(this)
    val card = repo.card(cardId) ?: return finish()
    val reply = card.actions[actionId]?.intent as? Intent.ReplyEmail ?: return finish()
    if (repo.isRemoved(cardId) || card.expired(System.currentTimeMillis())) return finish()

    val pad = dp(20)
    val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, dp(8), pad, 0) }
    fun line(text: String) = TextView(this).apply { this.text = text; setPadding(0, dp(4), 0, dp(4)) }
    form.addView(line(getString(R.string.home_reply_to, reply.to)))
    form.addView(line(getString(R.string.home_reply_subject, reply.subject)))
    val cc = EditText(this).apply {
      hint = getString(R.string.home_reply_cc)
      inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
      isSingleLine = true
    }
    form.addView(cc)
    val body = EditText(this).apply {
      setText(reply.text)
      inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
      minLines = 4
      maxLines = 10
      isSingleLine = false
      contentDescription = getString(R.string.home_reply_body)
    }
    form.addView(body)
    val error = TextView(this).apply {
      visibility = View.GONE
      setTextColor(0xFFF14E42.toInt())
      setPadding(0, dp(6), 0, 0)
      accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    form.addView(error)

    val shown = AlertDialog.Builder(this)
      .setTitle(R.string.home_reply_title)
      .setView(form)
      .setPositiveButton(R.string.home_reply_send, null)
      .setNegativeButton(R.string.home_cancel) { _, _ -> finish() }
      .setOnCancelListener { finish() }
      .create()
    shown.setOnShowListener {
      val send = shown.getButton(DialogInterface.BUTTON_POSITIVE)
      send.setOnClickListener {
        if (sending) return@setOnClickListener
        val text = body.text.toString().trim()
        val copies = cc.text.toString().split(Regex("[,;\\s]+")).filter { it.isNotBlank() }
        val problem = when {
          text.isEmpty() -> getString(R.string.home_reply_empty)
          text.length > Intent.ReplyEmail.MAX_TEXT -> getString(R.string.home_reply_too_long, Intent.ReplyEmail.MAX_TEXT)
          copies.size > MAX_CC -> getString(R.string.home_reply_cc_invalid)
          copies.any { !it.matches(Intent.ReplyEmail.EMAIL) } -> getString(R.string.home_reply_cc_invalid)
          else -> null
        }
        if (problem != null) { show(error, problem); return@setOnClickListener }
        sending = true
        send.isEnabled = false
        show(error, null)
        lifecycleScope.launch {
          val failure = try {
            withContext(Dispatchers.IO) {
              AgentGateway(contentResolver).call("connectors", JSONObject().put("operation", "reply").put("id", reply.app)
                .put("cardId", cardId).put("text", text).put("cc", JSONArray(copies)))
            }
            null
          } catch (failed: GatewayException) {
            failed.code
          }
          if (failure == null) {
            Toast.makeText(this@EmailReplyActivity, R.string.home_reply_sent, Toast.LENGTH_SHORT).show()
            finish()
          } else {
            sending = false
            send.isEnabled = true
            show(error, getString(when (failure) {
              "NOT_CONNECTED", "SIGN_IN_REQUIRED" -> R.string.home_reply_not_connected
              "NO_REPLY", "UNKNOWN_CONNECTOR" -> R.string.home_reply_gone
              else -> R.string.home_reply_failed
            }))
          }
        }
      }
    }
    dialog = shown
    shown.show()
  }

  private fun show(error: TextView, text: String?) {
    error.text = text ?: ""
    error.visibility = if (text == null) View.GONE else View.VISIBLE
  }

  private fun dp(value: Int): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

  override fun onDestroy() {
    dialog?.dismiss()
    super.onDestroy()
  }

  internal companion object {
    const val CARD_ID = "cardId"
    const val ACTION_ID = "actionId"
    const val MAX_CC = 10
  }
}
