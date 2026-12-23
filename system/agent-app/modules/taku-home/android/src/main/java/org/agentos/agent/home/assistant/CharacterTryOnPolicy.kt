package org.agentos.agent.home.assistant

import java.text.Normalizer
import java.util.Locale
import org.taku.cosplay.api.CosplayContract
import org.taku.tryon.contract.OutfitContract

/** Invocation-scoped reference and safety policy for Agent-triggered screen try-on previews. */
internal object CharacterTryOnPolicy {
  private val excluded = setOf("page", "conversationId", "jevTestToken", "manualScreen", "nativeControlsOnly")
  private val controlChars = Regex("[\\p{Cntrl}]+")
  private val whitespace = Regex("\\s+")
  private val tikTokPackages = setOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill")
  private val characterCommands = setOf(
    "帮我变成这个角色", "把我变成这个角色", "变成这个角色",
    "帮我换成这个角色", "把我换成这个角色", "换成这个角色",
    "帮我变成屏幕里的角色", "把我变成屏幕里的角色",
    "帮我换成视频里的角色", "把我换成视频里的角色",
    "makemethischaracter", "helpmebecomethischaracter", "cosplaythischaracter",
    "turnmeintothischaracter", "changemeintothischaracter", "changemetothischaracter",
    // The local recognizer may repeat “character” once at the utterance boundary.
    "characterchangemetothischaracter", "changemetothischaractercharacter",
    "iwannacosplayashim", "iwannacosplayasher", "iwanttocosplayashim", "iwanttocosplayasher",
  )

  fun isTikTokSource(source: String): Boolean = source in tikTokPackages

  private fun normalizedCommand(text: String): String {
    if (text.length > 160) return ""
    return Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
      .replace(whitespace, "").trimEnd('.', '!', '。')
  }

  // Only explicit character requests have a local path. All clothing intent belongs to the Agent.
  fun isPointingCommand(text: String): Boolean = normalizedCommand(text) in characterCommands

  /** An input may only consume the screenshot of the same system invocation. */
  fun matchesCommand(text: String, source: String, referenceInvocation: String, systemInput: String?): Boolean =
    !systemInput.isNullOrEmpty() && systemInput == referenceInvocation && isTikTokSource(source) && isPointingCommand(text)

  fun source(foreground: String?): String? =
    foreground?.takeIf { it.length <= 256 }?.substringBefore('/')?.trim()?.takeIf(OutfitContract::allowedSource)

  fun acceptsEntry(trigger: String?, gestureId: String?, keys: Set<String>, systemGesture: Boolean): Boolean =
    systemGesture && keys.none { it in excluded }

  fun sanitizeLabel(raw: String?): String? {
    if (raw == null) return null
    val cleaned = controlChars.replace(raw, " ").replace(whitespace, " ").trim()
    if (cleaned.isEmpty()) return null
    return cleaned.take(48)
  }

  fun fresh(invoked: Long, captured: Long, now: Long): Boolean = invoked >= 0 && captured >= invoked &&
    now >= captured && now - invoked < CosplayContract.MAX_INVOCATION_AGE_MS &&
    now - captured < CosplayContract.MAX_CAPTURE_AGE_MS

  fun expiresAt(invoked: Long, captured: Long): Long =
    minOf(invoked + CosplayContract.MAX_INVOCATION_AGE_MS, captured + CosplayContract.MAX_CAPTURE_AGE_MS)

  fun ticketValid(ticket: String, expires: Long, now: Long): Boolean = ticket.matches(Regex("[a-f0-9]{32}")) &&
    now >= 0 && expires > now && expires - now <= CosplayContract.TICKET_TTL_MS

  fun boundedJpeg(jpeg: ByteArray): Boolean = jpeg.size in 4..CosplayContract.MAX_JPEG_BYTES &&
    jpeg[0] == 0xff.toByte() && jpeg[1] == 0xd8.toByte() &&
    jpeg[jpeg.lastIndex - 1] == 0xff.toByte() && jpeg.last() == 0xd9.toByte()
}

/** A constrained hint supplied by the Agent for on-device garment selection. */
enum class OutfitTarget(val noun: String) {
  Top("top"), Suit("suit jacket"), Jacket("jacket"), Shirt("shirt"), Sweatshirt("sweatshirt"), Cardigan("cardigan"),
}

enum class OutfitChoice { Automatic, Required, Manual }

data class OutfitCandidate(val left: Int, val top: Int, val right: Int, val bottom: Int)

/** The only reference metadata shared with callers. Coordinates are pixels of the bounded JPEG. */
data class OutfitSelection(
  val width: Int, val height: Int, val left: Int, val top: Int, val right: Int, val bottom: Int,
  val choice: OutfitChoice = OutfitChoice.Manual,
  val candidates: List<OutfitCandidate> = emptyList(),
) {
  fun valid(): Boolean = width in 128..CosplayContract.MAX_IMAGE_EDGE && height in 128..CosplayContract.MAX_IMAGE_EDGE &&
    left in 0..width - 128 && top in 0..height - 128 && right in left + 128..width && bottom in top + 128..height
}

enum class CharacterTryOnPhase { Checking, Confirming, Starting, Failed }

/** Public projection deliberately excludes the screenshot and the one-use capability ticket. */
data class CharacterTryOnState(
  val requestId: String,
  val phase: CharacterTryOnPhase,
  val message: String? = null,
  val label: String? = null,
  val useSystemIsland: Boolean = false,
  val outfit: Boolean = false,
  val target: OutfitTarget = OutfitTarget.Top,
  val selection: OutfitSelection? = null,
) {
  // Only the local selection UI can confirm a crop. The capsule never carries that action.
  internal val outfitPending: Boolean get() = outfit && when (phase) {
    CharacterTryOnPhase.Checking, CharacterTryOnPhase.Starting -> true
    CharacterTryOnPhase.Confirming -> selection == null
    CharacterTryOnPhase.Failed -> false
  }
  internal val title: String get() = when (phase) {
    CharacterTryOnPhase.Checking -> if (outfit) "Checking outfit preview…" else "Checking character preview…"
    CharacterTryOnPhase.Confirming -> if (outfit) "Try this on?" else label?.let { "Try $it?" } ?: "Try this look?"
    CharacterTryOnPhase.Starting -> if (outfit) "Preparing…" else "Opening preview…"
    CharacterTryOnPhase.Failed -> message?.takeIf { it.isNotBlank() } ?: if (outfit) "Outfit preview could not open." else "Character preview could not open."
  }
  internal val dismissLabel: String get() = if (phase == CharacterTryOnPhase.Failed) "Close" else "Not now"
  internal val confirmLabel: String? get() = "Try on".takeIf { phase == CharacterTryOnPhase.Confirming }
}
