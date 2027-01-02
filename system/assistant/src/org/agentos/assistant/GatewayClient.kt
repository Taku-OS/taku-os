package org.agentos.assistant

import android.content.Context
import android.content.pm.PackageManager

/** Which callers the gateway takes for the chat, whatever package name an app gave itself. */
internal object GatewayClient {
    private const val SYSTEM_UID = 1000

    /** The one package in [uid], which is not the system UID, signed as the Assistant; else null. */
    fun signed(context: Context, uid: Int): String? {
        if (uid == SYSTEM_UID) return null
        val manager = context.packageManager
        val name = manager.getPackagesForUid(uid)?.singleOrNull() ?: return null
        return name.takeIf { manager.checkSignatures(context.packageName, it) == PackageManager.SIGNATURE_MATCH }
    }

    @JvmStatic
    fun require(context: Context, uid: Int) {
        if (signed(context, uid) != AgentGatewayProtocol.CLIENT_PACKAGE) throw SecurityException("Agent client identity mismatch")
    }
}
