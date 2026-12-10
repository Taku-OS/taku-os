package org.agentos.agent.home.assistant

import java.text.Normalizer
import java.util.Locale
import org.taku.cosplay.api.CosplayContract

/** Invocation-scoped reference and safety policy for Agent-triggered screen try-on previews. */
internal object CharacterTryOnPolicy {
  private val packagePattern = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")
  private val excludedPackages = setOf(
    "org.agentos.agent",
    "org.agentos.assistant",
    "org.taku.tryon",
    "com.android.systemui",
    "com.android.settings",
    "com.android.launcher3",
    "com.google.android.apps.nexuslauncher",
    "com.android.packageinstaller",
    "com.google.android.packageinstaller",
    "com.android.permissioncontroller",
    "com.google.android.permissioncontroller",
    "com.android.vending",
  )
  private val sensitiveSegments = setOf(
    "keyguard", "wallet", "bank", "banking", "paypal", "venmo", "cashapp",
    "alipay", "1password", "bitwarden", "lastpass", "keepass", "authenticator",
    "authy", "passkey", "credential", "credentials", "password", "passwords",
  )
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
    "thisoutfitofhis", "thisoutfitofhers",
  )
  private val outfitCommand = Regex(
    "(?:please)?(?:helpme)?(?:puton|tryon)(?:thisoutfit(?:of(?:his|her|hers))?|(?:his|her)outfit)"
  )

  fun isTikTokSource(source: String): Boolean = source in tikTokPackages

  /** Pointing commands only consume a fresh reference owned by the same system input. */
  fun matchesTikTokCommand(text: String, source: String, referenceInvocation: String, systemInput: String?): Boolean {
    return !systemInput.isNullOrEmpty() && systemInput == referenceInvocation && isTikTokSource(source) &&
      isPointingCommand(text)
  }

  fun isPointingCommand(text: String): Boolean {
    if (text.length > 160) return false
    val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).trim().lowercase(Locale.ROOT)
      .replace(whitespace, "")
    val command = if (normalized.lastOrNull() in setOf('.', '!', '。')) normalized.dropLast(1) else normalized
    return command in characterCommands || outfitCommand.matches(command)
  }

  /** Accepts any valid non-sensitive foreground package; excludes system/Taku/payment/credential apps. */
  fun source(foreground: String?): String? {
    val pkg = foreground?.takeIf { it.length <= 256 }?.substringBefore('/')?.trim() ?: return null
    if (!packagePattern.matches(pkg)) return null
    val lower = pkg.lowercase(Locale.ROOT)
    if (lower in excludedPackages) return null
    if (lower.split('.').any { it in sensitiveSegments }) return null
    return pkg
  }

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

enum class CharacterTryOnPhase { Checking, Confirming, Starting, Failed }

/** Public projection deliberately excludes the screenshot and the one-use capability ticket. */
data class CharacterTryOnState(
  val requestId: String,
  val phase: CharacterTryOnPhase,
  val message: String? = null,
  val label: String? = null,
  val useSystemIsland: Boolean = false,
) {
  internal val title: String get() = when (phase) {
    CharacterTryOnPhase.Checking -> "Checking character preview…"
    CharacterTryOnPhase.Confirming -> label?.let { "Try $it?" } ?: "Try this look?"
    CharacterTryOnPhase.Starting -> "Opening preview…"
    CharacterTryOnPhase.Failed -> message?.takeIf { it.isNotBlank() } ?: "Character preview could not open."
  }
  internal val dismissLabel: String get() = if (phase == CharacterTryOnPhase.Failed) "Close" else "Not now"
  internal val confirmLabel: String? get() = "Try on".takeIf { phase == CharacterTryOnPhase.Confirming }
}
