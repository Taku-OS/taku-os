package org.taku.vault

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.view.autofill.AutofillManager
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Envelope encryption and device-lock state, backed by Android Keystore on the device. */
internal interface VaultCipher {
    fun ensureDeviceUnlocked()
    fun isDeviceSecure(): Boolean
    fun keystoreBackend(): String
    fun encryptSecrets(vaultId: String, kind: String, version: Int, secrets: Map<String, String>): JSONObject
    fun decryptSecrets(vaultId: String, kind: String, version: Int, envelope: JSONObject): LinkedHashMap<String, String>
}

/**
 * Everything [VaultStore] needs from Android. The store itself holds the rules, so host tests run
 * the same rules against a fake host instead of a device.
 */
internal interface VaultHost {
    val filesDir: File
    val cipher: VaultCipher
    fun autofillEnabled(): Boolean

    /** Shows [VaultConfirmActivity] for this confirmation; false when it could not be started. */
    fun showConfirmation(confirmationId: String): Boolean

    /**
     * SHA-256 digests of the installed [packageName]'s signing certificates, oldest first and the
     * current one last, so a binding recorded before a key rotation still matches. Null when the
     * package is not installed.
     */
    fun packageSigners(packageName: String): List<String>?

    /** Called before each write to Vault storage; host tests use it to simulate a crash. */
    fun beforeWrite(target: File) {}
}

internal class AndroidVaultHost(private val context: Context) : VaultHost {
    override val filesDir: File = context.filesDir
    override val cipher: VaultCipher = VaultCrypto(context)

    override fun autofillEnabled(): Boolean =
        context.getSystemService(AutofillManager::class.java)?.hasEnabledAutofillServices() == true

    override fun showConfirmation(confirmationId: String): Boolean = runCatching {
        context.startActivity(
            // By name, so the store and this host compile for host tests without the UI classes.
            Intent().setClassName(context, "org.taku.vault.VaultConfirmActivity")
                .putExtra("confirmationId", confirmationId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK),
        )
    }.isSuccess

    override fun packageSigners(packageName: String): List<String>? {
        val info = try {
            context.packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        } catch (_: PackageManager.NameNotFoundException) {
            return null
        }
        val signing = info.signingInfo ?: return null
        // A multi-signer APK has no rotation history: all of its signers together are its identity.
        if (signing.hasMultipleSigners()) {
            return listOf(signing.apkContentsSigners.map { digest(it.toByteArray()) }.sorted().joinToString(","))
        }
        return signing.signingCertificateHistory?.map { digest(it.toByteArray()) }?.takeIf { it.isNotEmpty() }
    }

    private fun digest(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
