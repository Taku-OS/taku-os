package org.agentos.agent.home.ui.cards

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration

/**
 * Every word the home shell says about shaping a card: its menu, the text prompt and the status capsule, in English
 * and Chinese. Chosen by the first locale's language, as Taku Live's own titles are.
 */
internal data class CardWords(
  val remove: String, val unpin: String, val pinToTop: String, val askTaku: String,
  val discard: String, val undo: String, val finalise: String, val retry: String, val change: String,
  val moveToPage: String, val moveToFeed: String, val newPanel: String,
  val writing: String, val draft: String, val finalising: String, val finalised: String,
  val notFinalised: String, val notChanged: String,
  val writingHint: String, val draftHint: String, val finalisingHint: String,
  val promptNew: String, val promptNewHint: String, val promptChange: String, val promptChangeHint: String, val send: String,
  val notWritten: String, val nothingToUndo: String, val busy: String, val noDraft: String, val gone: String,
  val modelUnavailable: String, val emptyPrompt: String, val failed: String,
  val panel: String, val blocked: String, val consent: String, val unavailable: String, val sourceHint: String,
  val seconds: String,
  val opening: String, val openingHint: String, val notOpened: String,
  val stopped: String,
) {
  fun action(action: CardAction): String = when (action) {
    CardAction.Remove -> remove
    CardAction.Unpin -> unpin
    CardAction.PinToTop -> pinToTop
    CardAction.AskTaku -> askTaku
    CardAction.Discard -> discard
    CardAction.Undo -> undo
    CardAction.Finalise -> finalise
    CardAction.Retry -> retry
    CardAction.Change -> change
    CardAction.MoveToPage -> moveToPage
    CardAction.MoveToFeed -> moveToFeed
  }

  fun phase(phase: CardPhase, draft: Boolean): String = when (phase) {
    CardPhase.Opening -> opening
    CardPhase.NotOpened -> notOpened
    CardPhase.Blocked -> blocked
    CardPhase.Consent -> consent
    CardPhase.Unavailable -> unavailable
    CardPhase.Writing -> writing
    CardPhase.Draft -> this.draft
    CardPhase.Finalising -> finalising
    CardPhase.Finalised -> finalised
    // A rewrite of a formal card that came to nothing left it as it was; a draft stays a draft.
    CardPhase.Failed -> if (draft) notFinalised else notChanged
  }

  /** The phase of [line], or what it is about, which says more. */
  fun phase(line: CardStatusLine): String = when {
    line.busy && line.note != null -> line.note
    line.phase == CardPhase.Failed && !line.hasFormal -> notWritten.trimEnd('.', '。')
    else -> phase(line.phase, line.draft)
  }

  fun elapsed(seconds: Long): String = seconds.toString() + this.seconds

  /** What to say below the phase when the capsule is open. */
  fun hint(line: CardStatusLine): String = when (line.phase) {
    CardPhase.Blocked -> blocked
    CardPhase.Consent, CardPhase.Unavailable -> sourceHint
    CardPhase.Writing -> writingHint
    CardPhase.Draft -> draftHint
    CardPhase.Finalising -> finalisingHint
    CardPhase.Finalised -> ""
    CardPhase.Opening -> openingHint
    CardPhase.Failed, CardPhase.NotOpened -> line.reason.orEmpty()
  }

  fun promptTitle(title: String?): String = if (title == null) promptNew else promptChange.format(title)

  /** A refusal in the user's words. Codes without words of their own keep the repository's message. */
  fun error(code: String, message: String?): String = when (code) {
    "NOTHING_TO_UNDO" -> nothingToUndo
    "BUSY" -> busy
    "NO_DRAFT" -> noDraft
    "NOT_FOUND", "CARD_REMOVED" -> gone
    "MODEL_UNAVAILABLE" -> listOfNotNull(modelUnavailable, message?.takeIf(String::isNotBlank)).joinToString(" ")
    "INVALID_ARGUMENT" -> emptyPrompt
    else -> message?.takeIf(String::isNotBlank)?.let { "$failed $it" } ?: "$failed ($code)"
  }

  companion object {
    val en = CardWords(
      remove = "Remove", unpin = "Unpin", pinToTop = "Pin to top", askTaku = "Ask Taku",
      discard = "Discard", undo = "Undo", finalise = "Attach logic", retry = "Retry", change = "Change…",
      moveToPage = "Move to its own page", moveToFeed = "Move to the feed", newPanel = "New panel…",
      writing = "Writing", draft = "Skeleton", finalising = "Attaching logic", finalised = "Ready",
      notFinalised = "Could not attach", notChanged = "Not changed",
      writingHint = "The fast model is writing this panel.",
      draftHint = "Inputs are ready. Presses wait for their handlers.",
      finalisingHint = "Connecting controls. You can already enter values.",
      promptNew = "New panel", promptNewHint = "Describe the panel you want",
      promptChange = "Change “%s”", promptChangeHint = "Say what to change", send = "Send",
      notWritten = "The panel could not be written.", nothingToUndo = "There is nothing earlier to go back to.",
      busy = "It is still being written.", noDraft = "There is no draft.", gone = "This card is no longer here.",
      modelUnavailable = "No model is available.", emptyPrompt = "Say what you want in up to 4,000 characters.",
      failed = "That did not work.", panel = "Panel",
      blocked = "Action unavailable", consent = "Permission needed", unavailable = "Data unavailable", sourceHint = "Tap the source on the card to manage access.", seconds = " s",
      opening = "Opening the conversation", openingHint = "The question is put there as a draft. Nothing is sent.", notOpened = "Conversation not opened", stopped = "Stopped",
    )

    val zh = CardWords(
      remove = "移除", unpin = "取消置顶", pinToTop = "置顶", askTaku = "问 Taku",
      discard = "舍弃", undo = "撤销", finalise = "连接操作", retry = "重试", change = "修改…",
      moveToPage = "移到单独一页", moveToFeed = "移回 Feed", newPanel = "新建面板…",
      writing = "正在写", draft = "布局已就绪", finalising = "正在连接操作", finalised = "已就绪",
      notFinalised = "连接失败", notChanged = "未能修改",
      writingHint = "快速模型正在写这个面板。",
      draftHint = "可以输入，按钮操作会按顺序执行。",
      finalisingHint = "正在连接操作，可以先输入或点击。",
      promptNew = "新建面板", promptNewHint = "描述你想要的面板",
      promptChange = "修改“%s”", promptChangeHint = "说说要怎么改", send = "发送",
      notWritten = "面板没有写成。", nothingToUndo = "没有更早的版本可以回去。",
      busy = "还在写，请稍候。", noDraft = "没有布局已就绪。", gone = "这张卡片已经不在了。",
      modelUnavailable = "没有可用的模型。", emptyPrompt = "请用不超过 4000 个字说明你想要什么。",
      failed = "没有成功。", panel = "面板",
      blocked = "操作不可用", consent = "等待授权", unavailable = "数据不可用", sourceHint = "轻点卡片上的来源管理授权。", seconds = " 秒",
      opening = "正在打开对话", openingHint = "问题会作为草稿放进对话，不会自动发送。", notOpened = "对话没有打开", stopped = "已停止",
    )

    fun of(language: String): CardWords = if (language == "zh") zh else en
    fun of(context: Context): CardWords = of(context.resources.configuration.locales[0].language)
  }
}

@Composable
internal fun rememberCardWords(): CardWords {
  val configuration = LocalConfiguration.current
  return remember(configuration) { CardWords.of(configuration.locales[0].language) }
}
