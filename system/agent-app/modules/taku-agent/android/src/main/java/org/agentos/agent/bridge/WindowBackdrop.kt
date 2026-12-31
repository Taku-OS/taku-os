package org.agentos.agent.bridge

/** Immutable window backdrop parameters; compared by value so duplicate JS calls never churn WindowManager. */
internal data class BackdropSpec(val sigmaDp: Double, val tint: Int, val fallback: Int) {
  /** What the window is painted with: the tint over the system's blur, or the opaque color where it does not blur. */
  fun windowColor(blurs: Boolean): Int = if (blurs) tint else fallback
}

/** The window attributes a backdrop changes: its blur and dim flags, the dim amount and the blur radius. */
internal data class WindowBlur(val flags: Int, val dim: Float, val radius: Int)

internal enum class BackdropAction {
  NOOP,
  RELEASE,
  ATTACH,
  RETINT,
}

/**
 * Decides how to transition the conversation window's cross-window backdrop from its current
 * state to [nextSpec] without tearing down blur flags or dispatching redundant WindowManager
 * updates when the effective spec is unchanged.
 */
internal fun decideBackdropTransition(
  previousSpec: BackdropSpec?,
  previousAttachedToTarget: Boolean,
  previousAttachedAnywhere: Boolean,
  nextSpec: BackdropSpec?,
  hasTargetActivity: Boolean,
  supportsCrossWindowBlur: Boolean,
): BackdropAction {
  if (nextSpec == null) {
    return if (previousSpec != null || previousAttachedAnywhere) BackdropAction.RELEASE else BackdropAction.NOOP
  }
  if (!hasTargetActivity) {
    return if (previousAttachedAnywhere) BackdropAction.RELEASE else BackdropAction.NOOP
  }
  if (previousAttachedToTarget && previousSpec == nextSpec) {
    return BackdropAction.NOOP
  }
  if (previousAttachedToTarget && supportsCrossWindowBlur) {
    return BackdropAction.RETINT
  }
  return BackdropAction.ATTACH
}

/** Figma blur R is a Gaussian of σ = R/2; SurfaceFlinger's blur radius r gives σ ≈ 0.57735 r. */
internal fun blurRadiusPx(sigmaDp: Double, density: Float): Int =
  (sigmaDp * density / 0.57735).toInt().coerceAtLeast(0)

internal fun shouldUpdateBlurRadius(previousRadius: Int, nextRadius: Int): Boolean =
  previousRadius != nextRadius

internal fun shouldUpdateRecentsColor(previousFallback: Int, nextFallback: Int): Boolean =
  previousFallback != nextFallback

/**
 * Runs [change] with [after]. A window keeps the attributes it was given even when the window manager
 * refuses them; [putBack] then restores [before], so the next try does not take them for its originals.
 */
internal inline fun <T> changeOrPutBack(before: T, after: T, change: (T) -> Unit, putBack: (T) -> Unit) {
  try {
    change(after)
  } catch (failure: Throwable) {
    putBack(before)
    throw failure
  }
}

/**
 * Commits a backdrop only after the window took its [change] and Recents its color. The listener is
 * registered first, so a failure of any call leaves nothing registered and nothing committed; when
 * [recolorRecents] fails, the window has already taken the change and [changeBack] undoes it.
 */
internal inline fun commitAfterChange(
  follow: () -> Unit,
  change: () -> Unit,
  changeBack: () -> Unit,
  recolorRecents: () -> Unit,
  unfollow: () -> Unit,
  commit: () -> Unit,
) {
  follow()
  try {
    change()
    try {
      recolorRecents()
    } catch (failure: Throwable) {
      changeBack()
      throw failure
    }
  } catch (failure: Throwable) {
    unfollow()
    throw failure
  }
  commit()
}
