package org.agentos.lab

import org.json.JSONObject

/**
 * Read-only Inspector adapter backed by [AndroidUiAccess].
 *
 * Preserves the exact `taku.ui-inspect/1` schema, timeout, protection rules, and zero-connection
 * behavior for `taku_phone.inspect_ui` and `workspaces/inspectUi`.
 */
object PhoneUiInspector {
    @JvmStatic
    @Throws(Exception::class)
    fun capture(screen: JSONObject, packageName: String, deadlineNanos: Long): JSONObject =
        AndroidUiAccess.captureInspectorSnapshot(screen, packageName, deadlineNanos)
}
