package org.agentos.agent.home.assistant

/** A place on the screen in physical pixels; [right] and [bottom] are no longer part of it. */
internal data class ScreenArea(val left: Int, val top: Int, val right: Int, val bottom: Int) {
  fun contains(x: Int, y: Int) = x in left until right && y in top until bottom
}

/**
 * What the phone knows about its default display while a Live call shares it: whose window is in front, and when
 * anything last moved. Pure, so host tests check the rules without Android. Every time is elapsed realtime. Main thread.
 *
 * The window in front is the one that holds the input focus, not the one that last sent an event: SystemUI's
 * microphone dot opens a window too and never takes the focus, while the shade, permission dialogs and the power
 * menu all do.
 */
internal class LiveScreenGuard(
  private val ownPackage: String,
  /** Whether Taku's own window in front is the launcher. Its chat and its confirmations are the user's alone. */
  private val launcherInFront: () -> Boolean,
) {
  private class Scroll(val at: Long, /** Null until it is known, which counts as everywhere. */ var area: ScreenArea?)

  /** Window ids are never reused, so a remembered owner cannot describe another window. */
  private val owners = LinkedHashMap<Int, String>(16, .75f, true)
  var focused: Int? = null
    private set
  /** When the window in front last changed. */
  var windowAt = 0L
    private set
  private var sizeAt = 0L
  private var handAt = 0L
  /** When a step of this phone itself opens windows: from its start until shortly after its end. */
  private var stepping = LongRange.EMPTY
  /** When the window last changed for any other reason. */
  private var foreignAt = 0L
  private var size = 0 to 0
  private val scrolls = ArrayDeque<Scroll>()

  val owner: String? get() = focused?.let(owners::get)

  /** [window] belongs to [pkg], which an app that hides from this service leaves out. */
  fun opened(window: Int, pkg: String?) {
    owners[window] = pkg.orEmpty()
    if (owners.size > MAX_OWNERS) owners.remove(owners.keys.first())
  }

  /** The focus is on [window] since [at]; null while it moves between two. True when it moved. */
  fun focus(window: Int?, at: Long): Boolean {
    if (window == null || window == focused) return false
    focused = window
    redrawn(at)
    return true
  }

  /** The window in front shows something else since [at], as when an app opens another page in it. */
  fun redrawn(at: Long) {
    windowAt = at
    if (at !in stepping) foreignAt = at
    scrolls.clear()
  }

  /** True when the display was turned or resized. */
  fun resized(width: Int, height: Int, at: Long): Boolean {
    if (size == width to height) return false
    val first = size == 0 to 0
    size = width to height
    if (!first) sizeAt = at
    return !first
  }

  fun touched(at: Long) { handAt = at }
  fun stepBegins(at: Long) { stepping = at..Long.MAX_VALUE }
  fun stepEnded(at: Long) { stepping = stepping.first..at + OWN_STEP_MS }

  /** Something scrolled at [at]. The returned function takes its area once the app has said where that is. */
  fun scrolled(at: Long): (ScreenArea?) -> Unit {
    val scroll = Scroll(at, null)
    scrolls.addLast(scroll)
    if (scrolls.size > MAX_SCROLLS) scrolls.removeFirst()
    return { scroll.area = it }
  }

  /** Why nothing may be read or done in the window in front, or null. An owner nobody named is not trusted. */
  fun front(): String? {
    val pkg = owner ?: return UNKNOWN_WINDOW
    return when {
      pkg.isEmpty() -> UNKNOWN_WINDOW
      protectedOwner(pkg) || pkg == ownPackage && !launcherInFront() -> PROTECTED_WINDOW
      else -> null
    }
  }

  /**
   * Why a step decided on a picture from [seenAt] may not land any more, or null. One [at] points of that picture
   * needs the same window, the same size and those places unscrolled. One for the focused field has no place: only a
   * window that no step of this phone opened, a turned display or the user's hand stand in its way.
   */
  fun stale(seenAt: Long, at: List<Pair<Int, Int>>?): String? {
    if (seenAt <= 0L) return if (at == null && handAt == 0L) null else LiveScreenActions.SCREEN_CHANGED
    fun since(change: Long) = change != 0L && change + EVENT_SLACK_MS > seenAt
    if (since(handAt)) return LiveScreenActions.TAKEN_OVER
    val changed = since(sizeAt) || if (at == null) since(foreignAt) else
      since(windowAt) || scrolls.any { scroll -> since(scroll.at) && at.any { (x, y) -> scroll.area?.contains(x, y) != false } }
    return if (changed) LiveScreenActions.SCREEN_CHANGED else null
  }

  companion object {
    const val UNKNOWN_WINDOW = "the phone cannot tell which app is in front"
    const val PROTECTED_WINDOW = "this window is for the user only"
    const val SENSITIVE_APP = "this app is protected"
    const val SECURE_WINDOW = "this window does not allow being seen"
    const val CREDENTIALS = "there is a password field on the screen, which is for the user only"
    const val LOCKED = "the phone is locked"
    const val SERVICE_OFF = "the screen service is off"
    const val SCREENSHOTS_OFF = "assistant screenshots are turned off"

    private const val MAX_OWNERS = 64
    private const val MAX_SCROLLS = 16
    /** A picture shows the screen a little before it counts as taken. */
    private const val EVENT_SLACK_MS = 100L
    /** A window that opens this soon after a step is what the step was for. */
    private const val OWN_STEP_MS = 1_500L

    /** Shade, permission, install, credential and account windows: what they ask is asked of the user. */
    fun protectedOwner(pkg: String): Boolean = pkg in PROTECTED || PROTECTED_ENDINGS.any(pkg::endsWith)

    private val PROTECTED = setOf("android", "com.android.systemui", "com.android.keychain", "com.android.certinstaller",
      "com.google.android.gms")
    private val PROTECTED_ENDINGS = listOf(".permissioncontroller", ".packageinstaller", ".credentialmanager")
  }
}
