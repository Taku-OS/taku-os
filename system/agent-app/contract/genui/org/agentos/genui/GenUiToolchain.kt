package org.agentos.genui

import org.json.JSONObject

/**
 * What cards are compiled with: the NSH bundler and the `taku-ui` library the render host ships. A
 * compiled card has that `taku-ui` inside it, so these versions are part of every cache key, and an
 * artifact made with other ones is compiled again instead of shown.
 *
 * `nsh-genui/tests/test_contract.py` checks them against the library's package and the NSH pin.
 */
object GenUiToolchain {
  const val NSH_VERSION = "0.10.1"
  const val TAKU_UI_VERSION = "3.7.5"

  /** The compiler that answered is of another version: Taku Assistant and the render host update apart. */
  const val COMPILER_OUTDATED = "COMPILER_OUTDATED"

  /** Failures of the compiler or the phone, not of the source: the same project may compile later. */
  private val PASSING_FAILURES = setOf(
    COMPILER_OUTDATED, "COMPILER_BUSY", "COMPILER_TIMEOUT", "CANCELLED", "STORAGE_UNAVAILABLE", "UNAVAILABLE",
    "RENDER_HOST_UNAVAILABLE", "PERMISSION_DENIED", "INTERNAL_ERROR", "INTERRUPTED",
  )

  /** Whether compiling the same project again may get past [code]; any other failure is the source's own. */
  fun mayPass(code: String): Boolean = code in PASSING_FAILURES

  /** Whether [record], an artifact's manifest, a compiler's answer or a stored project, is of these versions. */
  fun compiled(record: JSONObject): Boolean =
    record.optString("nshVersion") == NSH_VERSION && record.optString("takuUiVersion") == TAKU_UI_VERSION

  /** Writes into [record] that it is of these versions. */
  fun stamp(record: JSONObject): JSONObject = record.put("nshVersion", NSH_VERSION).put("takuUiVersion", TAKU_UI_VERSION)

  /** Takes that back: whatever [record] was made with is gone, and it is compiled again. */
  fun unstamp(record: JSONObject) {
    record.remove("nshVersion")
    record.remove("takuUiVersion")
  }
}
