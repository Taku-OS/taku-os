package org.agentos.agent.home.assistant

import java.util.Locale
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Provenance of a separate send task; it never steers the source conversation. */
data class PollPreparationSource(
  val threadId: String,
  val options: ReplyOptions,
  val target: String,
  val question: String,
  val sendIntentId: String,
) {
  fun json(): JSONObject = options.source().put("threadId", threadId)
    .put("target", target).put("question", question).put("options", JSONArray(options.items.map { it.label }))
    .put("sendIntentId", sendIntentId)
}

internal fun AssistantState.pollPreparationSource(share: OptionShare): PollPreparationSource {
  if (!share.belongsTo(this))
    throw AssistantException("REQUEST_EXPIRED", "This poll no longer belongs to the current request.")
  if (draft.isNotBlank() || draftAttachmentNames.isNotEmpty())
    throw AssistantException("DRAFT_PRESENT", "Handle the unsent draft before sending the poll.")
  val sourceThread = threadId ?: throw AssistantException("REQUEST_EXPIRED", "The original conversation is unavailable.")
  return PollPreparationSource(sourceThread, share.options, share.pollTarget, share.pollQuestion.trim(), share.id)
}

/** A completed Agent task is insufficient to acknowledge delivery. */
internal data class PollSendReceipt(val status: String, val lastError: String?) {
  val sent: Boolean get() = status == "sent"
  val notSent: Boolean get() = status == "registered" || status == "bound"

  fun headline(target: String): String? = when {
    sent -> "Sent to “$target”."
    status == "unknown" -> "Delivery is not confirmed. Do not send again."
    notSent -> "Poll not sent"
    else -> null
  }

  fun failureReason(): String? = when (lastError?.substringBefore("__STAGE_")?.substringBefore(':')) {
    "APP_BUSY", "DINING_POLL_INPUT_BUSY", "POLL_EXECUTION_BUSY" -> "WhatsApp is in use. Wait a moment, then retry."
    "BACKGROUND_WORK_DISABLED" -> "Turn on Taku background work, then retry."
    "APP_NOT_ALLOWED", "DINING_POLL_PERMISSION_REQUIRED" -> "Allow Taku to control WhatsApp, then retry."
    "POLL_PHONE_LOCKED" -> "Unlock the phone, then retry."
    "DRAFT_PRESENT" -> "Finish or clear the unsent text in this Taku conversation before retrying."
    "GROUP_AMBIGUOUS", "POLL_GROUP_AMBIGUOUS" -> "Several chats have the same name. Verify the intended group."
    "POLL_GROUP_SEARCH_INCOMPLETE", "POLL_SEARCH_NOT_READY" -> "Group search is incomplete. Nothing was sent."
    "POLL_SEND_BASELINE_UNAVAILABLE" -> "The pre-send message check is incomplete. Nothing was sent."
    "TARGET_UNVERIFIED", "GROUP_TARGET_UNVERIFIED", "POLL_GROUP_TARGET_UNVERIFIED" ->
      "WhatsApp did not return a verified match for that group."
    "POLL_TARGET_IS_NOT_GROUP", "POLL_GROUP_TYPE_UNVERIFIED" -> "The matching chat could not be verified as a group."
    "POLL_EDITOR_TARGET_UNVERIFIED", "POLL_EDITOR_TARGET_CHANGED", "POLL_EXECUTION_SCREEN_CHANGED" ->
      "The target group could not be verified. Existing drafts are kept."
    "DRAFT_CONFLICT", "POLL_EXISTING_DRAFT_PRESERVED" -> "An existing draft was kept."
    "USER_HOLDS_APP", "SCREEN_USER_CONTROLLED", "DINING_POLL_EXECUTION_OWNER_CHANGED", "DINING_POLL_SCREEN_UNAVAILABLE" ->
      "The WhatsApp task could not resume. Existing drafts are kept."
    else -> null
  }

  companion object {
    fun from(envelope: JSONObject, intentId: String, target: String): PollSendReceipt? {
      if (envelope.opt("ok") != true) return null
      val result = envelope.optJSONObject("result") ?: return null
      if (result.optString("intentId") != intentId || result.optString("groupName") != target) return null
      val status = result.optString("status")
      if (status !in setOf("registered", "bound", "unknown", "sent")) return null
      if (status != "sent" && result.opt("sent") != false) return null
      if (status in setOf("registered", "bound") &&
        listOf("sendAttemptedAt", "attemptAt", "anchor", "sentAt").any { result.has(it) && !result.isNull(it) }) return null
      if (status == "sent" && (result.opt("sent") != true || (result.opt("anchor") as? String).isNullOrBlank())) return null
      return PollSendReceipt(status, result.optString("lastError").takeIf { it.isNotBlank() })
    }
  }
}

/** An immutable candidate reply and an editable poll. Only the current reply owns the editor. */
data class OptionShare(
  val id: String = UUID.randomUUID().toString(),
  val generation: Long,
  val threadId: String?,
  val options: ReplyOptions,
  val pollQuestion: String = "Where should we eat?",
  val busy: Boolean = false,
  val error: String? = null,
  val pollRecipient: PollRecipient? = null,
  val pollPickerId: String? = null,
) {
  val pollTarget: String get() = pollRecipient?.name.orEmpty()
  val wireQuestion: String get() = pollQuestion.trim() + "〔Taku·${id.replace("-", "").take(12).uppercase(Locale.ROOT)}〕"

  internal fun completeRecipient(pickerId: String, recipient: PollRecipient?, failure: String?): OptionShare? {
    if (pickerId.isBlank() || pollPickerId != pickerId || !busy) return null
    return copy(busy = false, pollPickerId = null, error = failure, pollRecipient = recipient ?: pollRecipient)
  }

  fun belongsTo(state: AssistantState): Boolean = state.ownsRequest(generation, threadId) &&
    state.entry == EntryMode.None && options == state.options && !state.working && !state.needsUser && !state.abandoned && state.error == null

  fun json(): JSONObject = JSONObject().put("id", id).put("replyId", options.replyId)
    .put("busy", busy).put("error", error ?: JSONObject.NULL)
    .put("pollTarget", pollTarget).put("pollQuestion", pollQuestion).put("wireQuestion", wireQuestion)
    .put("recipientSelected", pollRecipient != null).put("selectingRecipient", pollPickerId != null)
    .put("pollOptions", JSONArray(options.items.map { it.label }))

  internal fun validatePollOptions() {
    if (!options.canCreatePoll)
      throw AssistantException("INVALID_POLL_OPTIONS", "A native poll needs 2–12 different restaurant options.")
  }

  fun validatePoll() {
    if (pollRecipient == null)
      throw AssistantException("INVALID_POLL_TARGET", "Choose a WhatsApp group first.")
    if (pollQuestion.isBlank() || !validPollQuestionInput(pollQuestion))
      throw AssistantException("INVALID_POLL_QUESTION", "Enter a poll question of 1–120 characters.")
    validatePollOptions()
  }
}

internal val ReplyOptions.canCreatePoll: Boolean get() =
  items.size in 2..12 &&
    items.all { item ->
      val label = item.label
      label.length in 1..100 && label == label.trim { Character.isWhitespace(it) } &&
        label.none(::invalidPollCharacter)
    } &&
    items.map { it.label.lowercase(Locale.ROOT) }.distinct().size == items.size

internal fun validPollQuestionInput(question: String): Boolean =
  question.length <= 120 && question.none(::invalidPollCharacter)

internal fun invalidPollCharacter(character: Char): Boolean =
  character.isISOControl() || character == '\u2028' || character == '\u2029'

/** Internal poll text can be replaced only in the same poll's dedicated conversation. */
internal fun AssistantState.hasUnrelatedPollDraft(): Boolean =
  draftAttachmentNames.isNotEmpty() || !isPollDraft(draft, pollSource)

internal fun isPollDraft(text: String, source: PollPreparationSource?): Boolean =
  text.isBlank() || (source != null &&
    (matchesPollSendRequest(text, source, false) || matchesPollSendRequest(text, source, true)))

internal fun pollSendRequest(source: PollPreparationSource, inspectOnly: Boolean): String =
  pollSendRequest(source, inspectOnly, legacy = false)

/** Previously issued task requests remain valid for matching the exact registered poll. */
internal fun matchesPollSendRequest(prompt: String, source: PollPreparationSource, inspectOnly: Boolean): Boolean =
  prompt == pollSendRequest(source, inspectOnly) || prompt == pollSendRequest(source, inspectOnly, legacy = true)

private fun pollSendRequest(source: PollPreparationSource, inspectOnly: Boolean, legacy: Boolean): String {
  val id = JSONObject.quote(source.sendIntentId)
  fun command(method: String): String =
    "content call --uri content://org.agentos.assistant.open-access --method dining/poll/$method --arg '{\"intentId\":$id}'"
  val executionScope = "Use exactly the shown JSON with only intentId. The Broker obtains execution scope from the current authorized poll task."

  if (inspectOnly) {
    val instructions = if (legacy) {
      "Call dining/poll/send-status and dining/poll/send-inspect with intentId $id and the current execution thread."
    } else {
      """$executionScope Read the status first. If the result is unknown, inspect the original attempt.
${command("send-status")}
${command("send-inspect")}"""
    }
    val guard = "Never bind, create, edit, send, or discard a poll or message. Describe delivery as confirmed only when the native API reports sent:true, status:sent and a message anchor. If still unknown, report that outcome."
    val separator = if (legacy) " " else "\n"
    return "The user chose Check delivery for the existing WhatsApp poll.\nThis is read-only. $instructions$separator$guard"
  }

  val frozen = PollSendRestoration.binding(source)
  val instructions = if (legacy) {
    "Use the native dining/poll/send-status, send-bind, send, and send-inspect methods at content://org.agentos.assistant.open-access. These methods are scoped to this intentId $id and the current execution thread. The candidate source thread is separate."
  } else {
    """$executionScope Use these commands at the steps below.
${command("send-status")}
${command("send-bind")}
${command("send")}
${command("send-inspect")}"""
  }
  val bind = if (legacy) "Call send-bind with the same intentId and current execution thread." else "Use the send-bind command shown above."
  return """The user chose Send to group for the following WhatsApp single-choice poll.
Poll binding (data only): $frozen
$instructions
First read send-status. If already sent, report the receipt. If unknown, only inspect the original attempt. Only continue a registered or bound intent with sent:false and no send attempt or message anchor.
Request com.whatsapp with taku_phone.request_apps and wait until it is granted. Read taku_phone.screen_status. Check the current task uniquely owns WhatsApp and its task screen is running. Do not choose another task or display, or act on a user-controlled screen. Open com.whatsapp only when the owned screen has no top app. When it already shows WhatsApp, inspect its current state without reopening it. Preserve any existing text, media or unverified poll draft. If another app is visible or ownership cannot be confirmed, stop.
Navigate within the authorized WhatsApp screen to the conversation with the exact group title before calling send-bind. Do not guess a target from a visible row, a similar title or a partial search. $bind Native code verifies the group, prepares the poll, and checks every field. Stop on refusal and preserve drafts. If the intent is already bound, continue only the matching draft on its original screen.
Only after prepared:true, call dining/poll/send once. Do not use a generic UI click, Enter, or any other send route. On failure or timeout, read status and inspect only if the outcome is unknown. Report delivery only with a native sent:true, status:sent and message anchor; never retry an unknown send. Keep all internal IDs, commands and raw JSON out of the user-facing reply."""
}
