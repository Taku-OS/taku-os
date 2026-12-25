package org.agentos.nshgenui

import android.content.Context
import android.content.pm.PackageManager
import android.os.Process

internal object CallerAuth {
    private val TRUSTED_PACKAGES = setOf(
        "org.agentos.assistant",
        "org.agentos.agent",
    )

    fun isTrusted(context: Context, callingUid: Int): Boolean {
        if (callingUid == 0 ||
            callingUid == Process.SYSTEM_UID ||
            callingUid == Process.SHELL_UID ||
            callingUid == Process.myUid()
        ) {
            return true
        }
        val pm = context.packageManager
        val packages = pm.getPackagesForUid(callingUid) ?: return false
        for (pkg in packages) {
            if (pkg in TRUSTED_PACKAGES &&
                pm.checkSignatures("android", pkg) == PackageManager.SIGNATURE_MATCH
            ) {
                return true
            }
        }
        return false
    }
}
