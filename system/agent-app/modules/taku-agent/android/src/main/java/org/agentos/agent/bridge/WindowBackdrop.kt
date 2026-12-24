package org.agentos.agent.bridge

/** Immutable window backdrop parameters; compared by value so duplicate JS calls never churn WindowManager. */
internal data class BackdropSpec(val sigmaDp: Double, val tint: Int, val fallback: Int)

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
