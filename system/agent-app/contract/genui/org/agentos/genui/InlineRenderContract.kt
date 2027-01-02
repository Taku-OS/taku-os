package org.agentos.genui

import android.os.Bundle

/**
 * The messages between a view that shows an NSH project (`NshGenUiHostView`) and the service that
 * renders it in its own window (`InlineRenderService`). Both compile this file.
 *
 * Every message names its mount, except [MSG_HOST_ACTION_REPLY], which answers one action request.
 */
object InlineRenderContract {
  const val MSG_MOUNT = 1
  const val MSG_MOUNT_REPLY = 2
  const val MSG_RELAYOUT = 3
  const val MSG_PUSH_DATA = 4
  const val MSG_RELEASE = 5
  /** What the content of the mounted project takes in its surface, as `widthPx` and `heightPx`. */
  const val MSG_CONTENT_SIZE = 6
  const val MSG_HOST_ACTION = 7
  const val MSG_HOST_ACTION_REPLY = 8
  const val MSG_MOUNT_ERROR = 9
  /** The mounted card stands on another [CardGround] and stays as it is, in the colors of that one. */
  const val MSG_GROUND = 10
  /** The mounted project has drawn content of its own, by the measure [CAPABILITY_VERSION] stands for. */
  const val MSG_FIRST_FRAME = 11
  /** The user has the mounted card before them, which [KEY_ON_SCREEN] denied when it was mounted. */
  const val MSG_ON_SCREEN = 12
  /** The user held a finger still on the mounted card for [LONG_PRESS_MS]. The card's part in that touch is over. */
  const val MSG_LONG_PRESS = 13
  /** The user tapped the mounted card, which has the tap too. */
  const val MSG_TAP = 14
  /** Optional [CardControl] snapshots and clicks, scoped to the same mount as the surface. */
  const val MSG_CONTROLS = 15
  const val MSG_CLICK_CONTROL = 16
  /**
   * Another view shows the presentation now, and this mount is over. One presentation has one session, which goes to
   * whoever asked last: the same Panel is on Home, in the list of Panels and in its detail. The view that lost it
   * mounts again when the user turns back to it, or at [MSG_FREE].
   */
  const val MSG_TAKEN = 17
  /** The view that took the presentation in [MSG_TAKEN] has let go of it. Names the mount that was taken. */
  const val MSG_FREE = 18
  /**
   * Asks for the mounted card as it looks now, and answers with it as `picture`, a bitmap no longer than
   * [PICTURE_MAX_PX] pixels in all. The card's own layer lies below the app's window, where nothing of the window
   * blurs, fades, scales or dissolves it; the app draws the picture wherever one of those is to happen.
   * A host from before this does not answer, and the app goes without.
   */
  const val MSG_PICTURE = 19
  const val PICTURE_MAX_PX = 2_400_000

  const val LONG_PRESS_MS = 500L

  /** In [MSG_MOUNT]: whether the user has the card before them. A page is prepared before it is turned to. */
  const val KEY_ON_SCREEN = "onScreen"

  /**
   * In [MSG_MOUNT]: the app wants [MSG_LONG_PRESS] and [MSG_TAP], since the card's window has the whole touch and its
   * own sees none of it. Without it a card keeps a touch however long it is held. A host from before these two sends
   * neither, which takes nothing else from a card, so they are no [CAPABILITY_VERSION] of their own.
   */
  const val KEY_REPORTS_TOUCHES = "reportsTouches"

  /**
   * What the render host's answers mean. The host and the apps that embed it are updated apart, so it
   * says its version in [MSG_MOUNT_REPLY] and [MSG_FIRST_FRAME]; hosts from before this say none.
   *
   * 2: a first frame has visible content nodes and pixels that differ from the ground. Before that it
   * was any frame, also an empty one, and must not count as a project that works.
   *
   * 3: a mounted card follows [CardGround.dark]. Before that it kept the appearance it was mounted in.
   */
  const val CAPABILITY_VERSION = 3
  const val KEY_CAPABILITY_VERSION = "capabilityVersion"

  /** Why a mount failed: the card was compiled by an earlier version and is being compiled again. */
  const val ARTIFACT_OUTDATED = "ARTIFACT_OUTDATED"
  /** The render host does not have the bundle at all. */
  const val ARTIFACT_NOT_FOUND = "ARTIFACT_NOT_FOUND"
  /** The project itself could not be mounted. */
  const val MOUNT_FAILED = "MOUNT_FAILED"
}

/**
 * One mount of a project. A view is reused for other projects and mounts the same one again, so
 * neither the project nor the view ([instanceId]) tells a late reply from a current one; [mountId]
 * does, because the view never uses a number twice.
 */
data class MountIdentity(val presentationRef: String, val instanceId: String, val mountId: Long) {
  /** This mount as one string, for scripts and inspection. */
  val key: String get() = "$instanceId-$mountId"

  fun writeTo(data: Bundle) {
    data.putString(PRESENTATION_REF, presentationRef)
    data.putString(INSTANCE_ID, instanceId)
    data.putLong(MOUNT_ID, mountId)
  }

  companion object {
    private const val PRESENTATION_REF = "presentationRef"
    private const val INSTANCE_ID = "instanceId"
    private const val MOUNT_ID = "mountId"

    /** Null unless [data] names its mount completely. */
    fun from(data: Bundle): MountIdentity? {
      val ref = data.getString(PRESENTATION_REF).orEmpty().trim()
      val instance = data.getString(INSTANCE_ID).orEmpty().trim()
      val mount = data.getLong(MOUNT_ID, 0L)
      return if (ref.isEmpty() || instance.isEmpty() || mount <= 0L) null else MountIdentity(ref, instance, mount)
    }
  }
}

/**
 * What a card is shown on. Only the view that shows it knows: Chat has an appearance setting of its
 * own and Home is always light, whatever the system's is. A card's surface below the app's window shows
 * through a hole in it, so [argb] is what the window would have drawn there; transparent where the view paints that
 * itself, below the card.
 */
data class CardGround(val dark: Boolean, val argb: Int) {
  fun writeTo(data: Bundle) {
    data.putBoolean(DARK, dark)
    data.putInt(ARGB, argb)
  }

  companion object {
    private const val DARK = "groundDark"
    private const val ARGB = "groundArgb"

    fun from(data: Bundle) = CardGround(data.getBoolean(DARK, false), data.getInt(ARGB, 0))
  }
}

/**
 * Proof that the user activated something in a card's window: a completed tap, an accessibility
 * click or a confirm key. The render service attaches it to the one action request it admits.
 * [number] grows within a mount, so the view can refuse one it has already accepted; [at] is
 * `SystemClock.uptimeMillis`, which all processes share.
 */
data class UserActivation(val number: Long, val at: Long) {
  fun isRecent(now: Long) = now - at in 0..WINDOW_MS

  fun writeTo(data: Bundle) {
    data.putLong(NUMBER, number)
    data.putLong(AT, at)
  }

  companion object {
    /** How long after the user's touch a script may still act on it. */
    const val WINDOW_MS = 5_000L
    private const val NUMBER = "userActivation"
    private const val AT = "userActivationAt"

    fun from(data: Bundle): UserActivation? =
      data.getLong(NUMBER, 0L).takeIf { it > 0L }?.let { UserActivation(it, data.getLong(AT, 0L)) }
  }
}
