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
import org.agentos.agent.home.feed.ReplyOutcome.Next
import org.json.JSONArray
import org.json.JSONObject

/**
 * Taku's reply sheet for an automatic reminders card's suggested reply (`reply-email`): who it goes
 * to and its subject, an optional Cc, and the suggested reply to edit. The sheet shows what the
 * system assistant says it will send (`connectors` `reply-target`), and Send carries that answer's
 * confirmation handle, so it replies only in the thread, to the recipient, of the card revision and
 * the action shown here, on the same Taku account and connection; a changed card is shown again.
 * Nothing is sent until the user taps Send. A failure that sent nothing keeps the sheet open with the
 * reason. A send that may have gone through ([ReplyOutcome]) never offers Send again: the sheet asks
 * the user whether the reply is in their sent mail (`reply-resolve`) first.
 */
class EmailReplyActivity : AppCompatActivity() {
  private var dialog: AlertDialog? = null
  private var busy = false
  private var uncertain = false
  /** The last `reply-target` answer that offered the reply: what the sheet shows, and the handle Send carries. */
  private var target: JSONObject? = null
  private lateinit var app: String
  private lateinit var cardId: String
  private lateinit var actionId: String
  private lateinit var toLine: TextView
  private lateinit var subjectLine: TextView
  private lateinit var cc: EditText
  private lateinit var body: EditText
  private lateinit var status: TextView

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    cardId = intent.getStringExtra(CARD_ID) ?: return finish()
    actionId = intent.getStringExtra(ACTION_ID) ?: return finish()
    val repo = FeedRepository.get(this)
    val card = repo.card(cardId) ?: return finish()
    val reply = card.actions[actionId]?.intent as? Intent.ReplyEmail ?: return finish()
    if (repo.isRemoved(cardId) || card.expired(System.currentTimeMillis())) return finish()
    app = reply.app
    lifecycleScope.launch {
      val opened = try { read() } catch (failed: GatewayException) { return@launch close(closing(failed.code)) }
      show(opened, ReplyOutcome.opened(opened), null)
    }
  }

  private suspend fun read(): JSONObject = withContext(Dispatchers.IO) {
    AgentGateway(contentResolver).call("connectors", JSONObject().put("operation", "reply-target").put("id", app)
      .put("cardId", cardId).put("actionId", actionId))
  }

  /** Shows [answer] as [next] says, building the sheet the first time. */
  private fun show(answer: JSONObject, next: Next, message: String?) {
    when (next) {
      Next.SENT -> return close(R.string.home_reply_already_sent)
      Next.GONE -> return close(R.string.home_reply_gone)
      Next.NOT_CONNECTED -> return close(R.string.home_reply_not_connected)
      else -> Unit
    }
    uncertain = next == Next.UNCERTAIN
    val first = target == null
    if (answer.optBoolean("available")) target = answer
    val current = target ?: return close(R.string.home_reply_gone)
    if (first) build(current)
    toLine.text = getString(R.string.home_reply_to, current.optString("to"))
    subjectLine.text = getString(R.string.home_reply_subject, current.optString("subject"))
    say(if (uncertain) getString(R.string.home_reply_uncertain) else message)
    buttons()
  }

  /** Send, or while a send is in doubt "It wasn't sent" and "It was sent"; none while a request runs. */
  private fun buttons() {
    val shown = dialog ?: return
    shown.getButton(DialogInterface.BUTTON_POSITIVE)?.apply {
      setText(if (uncertain) R.string.home_reply_not_sent else R.string.home_reply_send)
      isEnabled = !busy
    }
    shown.getButton(DialogInterface.BUTTON_NEUTRAL)?.apply {
      visibility = if (uncertain) View.VISIBLE else View.GONE
      isEnabled = !busy
    }
  }

  private fun build(first: JSONObject) {
    val pad = dp(20)
    val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, dp(8), pad, 0) }
    fun line() = TextView(this).apply { setPadding(0, dp(4), 0, dp(4)) }
    toLine = line().also(form::addView)
    subjectLine = line().also(form::addView)
    cc = EditText(this).apply {
      hint = getString(R.string.home_reply_cc)
      inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
      isSingleLine = true
    }
    form.addView(cc)
    body = EditText(this).apply {
      setText(first.optString("text"))
      inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
      minLines = 4
      maxLines = 10
      isSingleLine = false
      contentDescription = getString(R.string.home_reply_body)
    }
    form.addView(body)
    status = TextView(this).apply {
      visibility = View.GONE
      setTextColor(0xFFF14E42.toInt())
      setPadding(0, dp(6), 0, 0)
      accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    form.addView(status)

    val shown = AlertDialog.Builder(this)
      .setTitle(R.string.home_reply_title)
      .setView(form)
      .setPositiveButton(R.string.home_reply_send, null)
      .setNeutralButton(R.string.home_reply_was_sent, null)
      .setNegativeButton(R.string.home_cancel) { _, _ -> finish() }
      .setOnCancelListener { finish() }
      .create()
    shown.setOnShowListener {
      shown.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener { if (!busy) { if (uncertain) resolve(false) else send() } }
      shown.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener { if (!busy && uncertain) resolve(true) }
      buttons()
    }
    dialog = shown
    shown.show()
  }

  private fun send() {
    val shownTarget = target ?: return
    val text = body.text.toString().trim()
    val copies = cc.text.toString().split(Regex("[,;\\s]+")).filter { it.isNotBlank() }
    val problem = when {
      text.isEmpty() -> getString(R.string.home_reply_empty)
      text.length > Intent.ReplyEmail.MAX_TEXT -> getString(R.string.home_reply_too_long, Intent.ReplyEmail.MAX_TEXT)
      copies.size > MAX_CC -> getString(R.string.home_reply_cc_invalid)
      copies.any { !it.matches(Intent.ReplyEmail.EMAIL) } -> getString(R.string.home_reply_cc_invalid)
      else -> null
    }
    if (problem != null) return say(problem)
    working(true)
    say(null)
    lifecycleScope.launch {
      val code = try {
        withContext(Dispatchers.IO) {
          AgentGateway(contentResolver).call("connectors", JSONObject().put("operation", "reply").put("id", app)
            .put("cardId", cardId).put("actionId", actionId).put("confirmation", shownTarget.getString("confirmation"))
            .put("text", text).put("cc", JSONArray(copies)))
        }
        null
      } catch (failed: GatewayException) {
        failed.code
      }
      var next = ReplyOutcome.afterSend(code)
      var latest: JSONObject? = null
      if (next == Next.RECONCILE || next == Next.REVIEW_AGAIN) {
        latest = try { read() } catch (_: GatewayException) { null }
        if (next == Next.RECONCILE) next = ReplyOutcome.reconciled(latest, shownTarget.optLong("revision"))
      }
      working(false)
      when (next) {
        Next.SENT -> close(R.string.home_reply_sent)
        Next.UNCERTAIN -> show(latest ?: shownTarget, Next.UNCERTAIN, null)
        Next.REVIEW_AGAIN -> {
          val now = latest?.let(ReplyOutcome::opened)
          if (latest == null || now == null) show(shownTarget, Next.RETRY, getString(R.string.home_reply_failed))
          else show(latest, now, if (now == Next.READY) getString(R.string.home_reply_changed) else null)
        }
        Next.RETRY -> show(shownTarget, Next.RETRY, getString(R.string.home_reply_failed))
        else -> show(shownTarget, next, null)
      }
    }
  }

  /** The user's word on a send whose outcome is unknown: [sent] closes the sheet; not sent offers Send again. */
  private fun resolve(sent: Boolean) {
    val current = target ?: return
    val revision = current.optJSONObject("attempt")?.optLong("revision")?.takeIf { it > 0 } ?: current.optLong("revision")
    working(true)
    lifecycleScope.launch {
      val done = try {
        withContext(Dispatchers.IO) {
          AgentGateway(contentResolver).call("connectors", JSONObject().put("operation", "reply-resolve").put("id", app)
            .put("cardId", cardId).put("revision", revision).put("sent", sent))
        }
        true
      } catch (_: GatewayException) {
        false
      }
      if (done && sent) return@launch close(R.string.home_reply_sent)
      val latest = if (done) try { read() } catch (_: GatewayException) { null } else null
      working(false)
      if (latest == null) {
        show(current, Next.UNCERTAIN, null)
        say(getString(R.string.home_reply_failed))
      } else show(latest, ReplyOutcome.opened(latest), null)
    }
  }

  private fun working(on: Boolean) {
    busy = on
    buttons()
  }

  private fun closing(code: String) = when (code) {
    "NOT_CONNECTED", "SIGN_IN_REQUIRED" -> R.string.home_reply_not_connected
    "NO_REPLY", "UNKNOWN_CONNECTOR" -> R.string.home_reply_gone
    else -> R.string.home_reply_failed
  }

  private fun close(message: Int) {
    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    finish()
  }

  private fun say(text: String?) {
    if (!::status.isInitialized) return
    status.text = text ?: ""
    status.visibility = if (text == null) View.GONE else View.VISIBLE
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
