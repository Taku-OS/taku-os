package org.agentos.agent.home.feed

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.agentos.agent.home.R

/** Presents the Feed card's own attestation when an Agent requests it. */
class DiningShareConfirmationActivity : AppCompatActivity() {
  private var dialog: AlertDialog? = null

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val cardId = intent.getStringExtra(CARD_ID) ?: return finish()
    intent.getStringExtra("webAction")?.let { return confirmWeb(cardId,it) }
    val requested = try {
      FeedCursor.parse(intent.getStringExtra(REQUESTED_CURSOR) ?: return finish())
    } catch (_: FeedException) {
      return finish()
    }
    val repo = FeedRepository.get(this)
    val card = repo.card(cardId) ?: return finish()
    val expectedShare = card.actions["share"]?.intent as? Intent.ShareText ?: return finish()
    if (card.actions[Intent.ConfirmDiningShare.ID]?.intent != Intent.ConfirmDiningShare ||
      repo.isRemoved(cardId) || card.expired(System.currentTimeMillis()) ||
      expectedShare.text != intent.getStringExtra(SHARE_TEXT)) return finish()

    fun respond(confirmed: Boolean) {
      lifecycleScope.launch {
        try {
          withContext(Dispatchers.IO) { repo.recordDiningShareDecision(cardId, expectedShare, requested, confirmed) }
        } catch (_: FeedException) {
          Toast.makeText(this@DiningShareConfirmationActivity, R.string.home_dining_share_unavailable, Toast.LENGTH_SHORT).show()
        }
        finish()
      }
    }
    dialog = AlertDialog.Builder(this)
      .setTitle(R.string.home_dining_share_title)
      .setMessage(getString(R.string.home_dining_share_message, card.summary))
      .setPositiveButton(R.string.home_dining_share_confirm) { _, _ -> respond(true) }
      .setNegativeButton(R.string.home_cancel) { _, _ -> respond(false) }
      .setOnCancelListener { respond(false) }
      .show()
  }

  private fun confirmWeb(id: String,name: String) {
    val web = FeedRepository.get(this).web
    val revision = intent.getStringExtra("revision") ?: return finish()
    val event = intent.getStringExtra("eventId") ?: return finish()
    fun target(): Intent.ShareText? {
      val row = web.get(id) ?: return null
      if (!web.enabled || row.optBoolean("removed") || row.optString("revision") != revision ||
        row.optString("lastEvent") != event || row.optJSONObject("shareDecision")?.optString("eventId") == event) return null
      val action = row.getJSONObject("card").getJSONObject("actions").optJSONObject(name) ?: return null
      if (action.getString("capability") != "send") return null
      val args = action.getJSONObject("args")
      return runCatching { Intent.ShareText(args.getString("package"),args.getString("text")) }.getOrNull()
    }
    val expected = target() ?: return finish()
    fun decide(yes: Boolean) {
      if (target() == expected) {
        val decision = org.json.JSONObject().put("eventId",event).put("confirmed",yes)
        web.record(id,revision,"shareDecision",decision)
        if (yes) {
          val result = runCatching { FeedActions.shareText(this,expected) }
          web.record(id,revision,"shareDecision",decision.put("handedOff",result.isSuccess))
          if (result.isFailure) Toast.makeText(this,"应用无法接收分享",Toast.LENGTH_SHORT).show()
        }
      }
      finish()
    }
    dialog = AlertDialog.Builder(this)
      .setTitle("允许把以下文字交给 ${expected.packageName}？")
      .setMessage(expected.text)
      .setPositiveButton("交给应用") { _,_ -> decide(true) }
      .setNegativeButton("取消") { _,_ -> decide(false) }
      .setOnCancelListener { decide(false) }.show()
    dialog?.window?.decorView?.filterTouchesWhenObscured = true
  }

  override fun onDestroy() {
    dialog?.dismiss()
    super.onDestroy()
  }

  internal companion object {
    const val CARD_ID = "cardId"
    const val SHARE_TEXT = "shareText"
    const val REQUESTED_CURSOR = "requestedCursor"
  }
}
