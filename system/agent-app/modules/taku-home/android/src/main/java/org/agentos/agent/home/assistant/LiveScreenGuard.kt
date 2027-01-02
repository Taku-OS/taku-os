package org.agentos.agent.home.assistant

/** A place on the screen in physical pixels; [right] and [bottom] are no longer part of it. */
internal data class ScreenArea(val left: Int, val top: Int, val right: Int, val bottom: Int) {
  fun contains(x: Int, y: Int) = x in left until right && y in top until bottom
}

/**
 * What a step is meant for, as the phone knew it when the step arrived: the window in front, the app it belongs to
 * and the field that had the input ([LiveScreenGuard.fieldStarted]). None of them is ever swapped for another one.
 */
internal data class LiveScreenAim(val window: Int?, val owner: String?, val field: Int?)

/**
 * What the phone knows about its default display while a Live call shares it: whose window is in front, which field
 * has the input, and when anything last moved. Pure, so host tests check the rules without Android. Every time is
 * elapsed realtime. Main thread.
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
  /** One stretch of input into one field of [pkg]. */
  private class Field(val id: Int, val pkg: String, val since: Long)
  /**
   * The last step of the model that can move the input, in [window] of [owner], which was drawn at [drawnAt]: a tap at
   * [at], or without a place the key for the next field. The model names a field by the tap that opens it, before it
   * has a picture of that field. [end] is when the step was over.
   */
  private class Lead(val from: Long, val window: Int?, val owner: String?, val drawnAt: Long, val at: Pair<Int, Int>?) {
    var end = Long.MAX_VALUE
    /** The one window or page it opened. */
    var opened: Int? = null
    /** The one field it is for. Once there is one, the input moving on to another is somebody else's doing. */
    var field: Int? = null
  }

  /** Window ids are never reused, so a remembered owner cannot describe another window. */
  private val owners = LinkedHashMap<Int, String>(16, .75f, true)
  var focused: Int? = null
    private set
  /** When the window in front last changed. */
  var windowAt = 0L
    private set
  private var sizeAt = 0L
  private var handAt = 0L
  private var size = 0 to 0
  private val scrolls = ArrayDeque<Scroll>()
  private var field: Field? = null
  private var fields = 0
  private var lead: Lead? = null

  val owner: String? get() = focused?.let(owners::get)
  /** What a step that arrives now is meant for. */
  val aim get() = LiveScreenAim(focused, owner, field?.id)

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

  /** The window in front shows something else since [time], as when an app opens another page in it. */
  fun redrawn(time: Long) {
    windowAt = time
    scrolls.clear()
    // Only a tap opens a window for what is typed next, only one, and only right away. Any other change, a second one
    // included, was somebody else's.
    lead?.run {
      val another = opened != null && opened != window && opened != focused
      if (at != null && !another && time >= from && (end == Long.MAX_VALUE || time <= end + OPENS_MS)) opened = focused else lead = null
    }
  }

  /** True when the display was turned or resized. */
  fun resized(width: Int, height: Int, at: Long): Boolean {
    if (size == width to height) return false
    val first = size == 0 to 0
    size = width to height
    if (!first) sizeAt = at
    return !first
  }

  fun touched(at: Long) { handAt = at; lead = null }

  /** Another field of [pkg] takes the input since [at]. The first one in the app the model just touched is what that led to. */
  fun fieldStarted(pkg: String?, at: Long) {
    val started = Field(++fields, pkg.orEmpty(), at)
    field = started
    lead?.run { if (field == null && started.pkg == owner && at >= from) field = started.id }
  }
  fun fieldEnded() { field = null }

  /**
   * The model touches the screen at [place], or presses the key that goes on to the next field when that is null. A
   * touch within [area], where the field with the input lies, is for that one: it starts no other.
   */
  fun leads(place: Pair<Int, Int>?, at: Long, area: ScreenArea? = null) {
    lead = Lead(at, focused, owner, windowAt, place).also { if (place != null && area?.contains(place.first, place.second) == true) it.field = field?.id }
  }
  /** That step was over at [at]. */
  fun led(at: Long) { lead?.end = at }
  /** A step of the model that neither opens a field nor types into one: nothing typed later belongs to an earlier tap. */
  fun leadsNowhere() { lead = null }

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

  private fun since(change: Long, seenAt: Long) = change != 0L && change + EVENT_SLACK_MS > seenAt

  /** The last such step, if the model took it after the picture from [seenAt] and so knows of no field it opened. */
  private fun blindLead(seenAt: Long) = lead?.takeIf { it.from > seenAt }

  /** The app whose tap opened the page in front, as far as the model's own last tap did; null when it did not. */
  private fun openedFrom(seenAt: Long): String? =
    blindLead(seenAt)?.takeIf { it.at != null && it.opened == focused && !since(it.drawnAt, seenAt) }?.owner?.takeIf(String::isNotEmpty)

  /**
   * Whether something waiting to be typed may go on waiting, now that another window is in front. A window can be there
   * before anybody has said whose it is; [stale] and [front] do not let anything land in it until then.
   */
  fun mayFollow(aim: LiveScreenAim, seenAt: Long): Boolean =
    stale(aim, seenAt, typed = true) == null || owner == null && !since(handAt, seenAt) && !since(sizeAt, seenAt) && openedFrom(seenAt) != null

  /**
   * Why a step meant for [aim] and decided on a picture from [seenAt] may not land any more, or null. Whatever it is,
   * it needs the same window with the same page, the same size and a user who keeps their hand off; points [at] of that
   * picture need to be unscrolled too. Only what is [typed] may follow the model's own tap into the page it opened
   * ([typing] then looks at the field). A picture nobody can date proves nothing.
   */
  fun stale(aim: LiveScreenAim, seenAt: Long, at: List<Pair<Int, Int>>? = null, typed: Boolean = false): String? {
    if (seenAt <= 0L) return LiveScreenActions.SCREEN_CHANGED
    if (since(handAt, seenAt)) return LiveScreenActions.TAKEN_OVER
    val elsewhere = since(windowAt, seenAt) || aim.window != focused || aim.owner != owner
    val changed = since(sizeAt, seenAt) || elsewhere && !(typed && owner != null && openedFrom(seenAt) == owner) ||
      at != null && scrolls.any { scroll -> since(scroll.at, seenAt) && at.any { (x, y) -> scroll.area?.contains(x, y) != false } }
    return if (changed) LiveScreenActions.SCREEN_CHANGED else null
  }

  /** Whether the field that the model's last tap opens may still be on its way at [now]. */
  fun fieldComing(seenAt: Long, now: Long): Boolean = blindLead(seenAt)?.run {
    (this@LiveScreenGuard.field?.since ?: 0L) < from && (end == Long.MAX_VALUE || now < end + FIELD_MS)
  } == true

  /**
   * Why nothing may be typed into the field that has the input now, or null; asked together with [stale]. It is the
   * field the model saw with the input, or the one its own later tap led to, and it belongs to the app in front.
   */
  fun typing(aim: LiveScreenAim, seenAt: Long): String? {
    val now = field ?: return NO_FIELD
    val tap = blindLead(seenAt)
    val meant = if (tap == null) now.id == aim.field && !since(now.since, seenAt) else now.id == tap.field
    return if (meant && now.pkg == owner) null else LiveScreenActions.SCREEN_CHANGED
  }

  companion object {
    const val UNKNOWN_WINDOW = "the phone cannot tell which app is in front"
    const val PROTECTED_WINDOW = "this window is for the user only"
    const val SENSITIVE_APP = "this app is protected"
    const val SECURE_WINDOW = "this window does not allow being seen"
    const val CREDENTIALS = "there is a password field on the screen, which is for the user only"
    const val LOCKED = "the phone is locked"
    const val SERVICE_OFF = "the screen service is off"
    const val NO_FIELD = "no text field is focused, tap one first"
    const val SCREENSHOTS_OFF = "assistant screenshots are turned off"

    private const val MAX_OWNERS = 64
    private const val MAX_SCROLLS = 16
    /** A picture shows the screen a little before it counts as taken. */
    private const val EVENT_SLACK_MS = 100L
    /** A page that a tap opens has opened by then. */
    private const val OPENS_MS = 1_500L
    /** A field that a tap opens without leaving the page has the input by then. */
    private const val FIELD_MS = 400L

    /** Shade, permission, install, credential and account windows: what they ask is asked of the user. */
    fun protectedOwner(pkg: String): Boolean = pkg in PROTECTED || PROTECTED_ENDINGS.any(pkg::endsWith)

    private val PROTECTED = setOf("android", "com.android.systemui", "com.android.keychain", "com.android.certinstaller",
      "com.google.android.gms")
    private val PROTECTED_ENDINGS = listOf(".permissioncontroller", ".packageinstaller", ".credentialmanager")
  }
}
