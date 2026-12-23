package org.agentos.assistant

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import java.io.IOException
import org.json.JSONObject

/**
 * The Taku AI page's Taku Credits card. Each action is the same [TakuAuthManager] call the
 * on-device Agent makes through `taku_account/` on open access, except that `takuAccountRefresh`
 * answers when the balance is in: Settings shows its loading state for as long as the call runs,
 * and the gateway bounds how many calls may wait ([GatewayAdmission]). The password arrives as the
 * secret field's descriptor and never passes through JavaScript.
 */
internal object TakuAccountUi {
    val ACTIONS = setOf(
        "takuAccountRead", "takuAccountLogin", "takuAccountSendCode", "takuAccountCodeLogin", "takuAccountGoogle", "takuAccountCancel",
        "takuAccountRefresh", "takuAccountLogout", "takuAccountClearExpired",
    )

    @JvmStatic
    fun execute(context: Context, action: String, input: JSONObject, extras: Bundle?): JSONObject {
        TakuAccountTokenServer.ensureStarted(context)
        val manager = TakuAuthManager.get(context)
        return when (action) {
            "takuAccountRead" -> manager.status()
            "takuAccountLogin" -> {
                val password = AssistantAccounts.credentialText(extras) ?: throw IOException("KEY_SOURCE_REQUIRED")
                if (password.isEmpty()) throw IOException("SECRET_EMPTY")
                manager.loginWithPassword(input.getString("email"), password)
            }
            "takuAccountSendCode" -> manager.sendEmailCode(input.getString("email"))
            "takuAccountCodeLogin" -> manager.loginWithEmailCode(input.getString("email"), input.getString("code"))
            "takuAccountGoogle" -> {
                val started = manager.startGoogleOAuth(null, input.optBoolean("fromConnectors"))
                try {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(started.getString("authorizeUrl")))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                } catch (_: ActivityNotFoundException) {
                    manager.cancelOAuth()
                    throw IOException("BROWSER_UNAVAILABLE")
                }
                manager.status()
            }
            "takuAccountCancel" -> { manager.cancelOAuth(); manager.status() }
            "takuAccountRefresh" -> manager.refreshAccount()
            "takuAccountLogout" -> manager.logout()
            "takuAccountClearExpired" -> { manager.clearExpired(); manager.status() }
            else -> throw IOException("UNSUPPORTED_ACTION")
        }
    }
}
