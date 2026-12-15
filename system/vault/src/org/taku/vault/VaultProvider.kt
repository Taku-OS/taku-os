package org.taku.vault

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Open-Access metadata/policy/audit provider (`content://org.taku.vault.open-access`) plus
 * strictly broker-gated internal blind execution methods.
 *
 * Plaintext secret reading is NEVER exposed on any open-access method (always returns
 * `SECRET_READ_DISALLOWED`). Internal execution methods require UID 0 (taku_broker) or
 * platform-signed `org.agentos.assistant`.
 *
 * Trusted callers (UID 0, 1000, 2000 and platform-signed components) see every item, but any
 * change that loosens protection, adds an item or deletes one waits for the user in
 * [VaultConfirmActivity]. An ordinary app (UID >= 10000 with a Permission Center grant) is
 * limited to reading the items bound to its own packages and revoking their approved origins.
 */
class VaultProvider : ContentProvider() {
    override fun onCreate() = true

    /** [appPackages] is null for a trusted caller, otherwise the packages of the calling app. */
    private class Caller(val uid: Int, val tag: String, val appPackages: Set<String>?)

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val context = requireNotNull(context)
        val uid = Binder.getCallingUid()
        val callerPkg = callingPackage
        return try {
            val appPackages = authorize(context, uid, callerPkg, method)
            if (!context.getSystemService(UserManager::class.java).isUserUnlocked) {
                vaultFail("VAULT_LOCKED", "Unlock this Android user to access Taku Vault")
            }
            if (extras != null && !extras.isEmpty) {
                vaultFail("INVALID_ARGUMENT", "Pass Vault arguments as JSON")
            }
            val args = parseArgs(arg)
            val callerTag = when {
                uid == Process.ROOT_UID -> "broker"
                uid == Process.SHELL_UID -> "shell"
                uid == Process.SYSTEM_UID -> "system"
                uid == Process.myUid() -> "gui"
                !callerPkg.isNullOrEmpty() -> callerPkg
                else -> "uid:$uid"
            }
            val token = Binder.clearCallingIdentity()
            try {
                val store = VaultStore.get(context)
                val result = dispatch(store, method, args, Caller(uid, callerTag, appPackages))
                response(JSONObject().put("ok", true).put("result", result))
            } finally {
                Binder.restoreCallingIdentity(token)
            }
        } catch (error: VaultError) {
            response(JSONObject().put("ok", false).put("code", error.code).put("message", error.message))
        } catch (_: Exception) {
            response(JSONObject().put("ok", false).put("code", "INTERNAL_ERROR").put("message", "Vault operation failed"))
        }
    }

    private fun dispatch(
        store: VaultStore,
        method: String,
        args: JSONObject,
        caller: Caller,
    ): JSONObject {
        // Hard security invariant: plaintext secret reads are always disallowed over open-access
        if (method in DISALLOWED_SECRET_READ_METHODS || method.contains("secret", ignoreCase = true) ||
            method.contains("plaintext", ignoreCase = true) || method.contains("export", ignoreCase = true)
        ) {
            vaultFail("SECRET_READ_DISALLOWED", "Plaintext secret reads are disallowed on the open-access interface")
        }

        val uid = caller.uid
        val callerTag = caller.tag
        val app = caller.appPackages
        if (app != null && method !in APP_METHODS) {
            vaultFail("PERMISSION_DENIED", "Apps can only read Vault items bound to their own package")
        }
        val isSelfGui = uid == Process.myUid()
        return when (method) {
            "capabilities" -> store.capabilities(ownerPackages = app)
            "items/list" -> {
                val includeHidden = isSelfGui && args.optBoolean("includeHidden", false)
                val list = store.listItems(
                    kind = args.optString("kind", "").takeIf { it.isNotEmpty() },
                    domain = args.optString("domain", "").takeIf { it.isNotEmpty() },
                    packageName = args.optString("packageName", "").takeIf { it.isNotEmpty() },
                    query = args.optString("query", "").takeIf { it.isNotEmpty() },
                    includeHidden = includeHidden,
                    ownerPackages = app,
                )
                JSONObject()
                    .put("count", list.size)
                    .put("items", JSONArray().apply { list.forEach { put(view(it, app)) } })
            }
            "items/get" -> {
                val id = args.optString("vaultId", "").trim()
                if (id.isEmpty()) vaultFail("INVALID_ARGUMENT", "vaultId is required")
                view(store.getItem(id, includeHidden = isSelfGui, ownerPackages = app), app)
            }
            "items/generate" -> store.generateLogin(args, callerTag).toJson()
            "items/upsert" -> if (isSelfGui) store.upsertFromArgs(args, "gui").toJson()
                else store.requestUpsert(args, callerTag, uid)
            "items/updatePolicy" -> if (isSelfGui) store.updatePolicy(args, "gui").toJson()
                else store.requestPolicyUpdate(args, callerTag, uid)
            "items/revokeOrigin" -> {
                val id = args.optString("vaultId", "").trim()
                val origin = args.optString("origin", "").trim()
                if (id.isEmpty() || origin.isEmpty()) vaultFail("INVALID_ARGUMENT", "vaultId and origin are required")
                if (app != null) store.getItem(id, ownerPackages = app)
                view(store.revokeApprovedOrigin(id, origin, callerTag), app)
            }
            "health/summary" -> store.healthSummary(includeHidden = isSelfGui, ownerPackages = app)
            "items/delete" -> {
                val id = args.optString("vaultId", "").trim()
                if (id.isEmpty()) vaultFail("INVALID_ARGUMENT", "vaultId is required")
                if (isSelfGui) JSONObject().put("deleted", store.deleteItem(id, "gui")).put("vaultId", id)
                else store.requestDelete(id, callerTag, uid)
            }
            "settings/read" -> store.readSettings().toJson()
            "settings/set" -> if (isSelfGui) store.updateSettings(args, "gui").toJson()
                else store.requestSettingsUpdate(args, callerTag, uid)
            "audit/list" -> {
                val vaultId = args.optString("vaultId", "").takeIf { it.isNotEmpty() }
                val limit = args.optInt("limit", 50)
                val entries = store.listAudit(vaultId, limit, app)
                JSONObject()
                    .put("count", entries.size)
                    .put("entries", JSONArray().apply { entries.forEach { put(it.toJson()) } })
            }
            "confirmations/await" -> {
                val id = args.optString("confirmationId", "").trim()
                if (id.isEmpty()) vaultFail("INVALID_ARGUMENT", "confirmationId is required")
                store.awaitConfirmation(id, uid, args.optLong("waitMs", 0L))
            }

            // Strictly broker-only / platform-assistant internal methods
            "internal/prepareFill" -> store.prepareFill(args)
            "internal/authorizeFill" -> store.authorizeFill(args, uid)
            "internal/resolveFill" -> store.resolveFill(args)
            "internal/captureSmsOtp" -> store.captureSmsOtp(args)
            "internal/resolveHttpVault" -> store.resolveHttpVault(args)
            // Device-owner provisioning helper (root / self only, used for automated verification & GUI backup restore)
            "internal/upsertItem" -> store.upsertFromArgs(args, callerTag).toJson()
            "internal/deleteItem" -> {
                val id = args.optString("vaultId", "").trim()
                if (id.isEmpty()) vaultFail("INVALID_ARGUMENT", "vaultId is required")
                JSONObject().put("deleted", store.deleteItem(id, callerTag)).put("vaultId", id)
            }
            else -> vaultFail("UNKNOWN_METHOD", "Unknown Vault method: $method")
        }
    }

    /** An app sees only its own package among an item's bindings, and no approvals or hosts. */
    private fun view(meta: VaultMeta, app: Set<String>?): JSONObject =
        if (app == null) meta.toJson()
        else meta.copy(
            bindings = meta.bindings.copy(
                packages = meta.bindings.packages.filter { it in app },
                approvedOrigins = emptyList(),
                allowedHttpHosts = emptyList(),
                packageSigners = meta.bindings.packageSigners.filterKeys { it in app },
            ),
        ).toJson()

    /** Returns null for a trusted caller, or the calling app's packages; throws when denied. */
    private fun authorize(context: Context, uid: Int, pkg: String?, method: String): Set<String>? {
        if (method in DISALLOWED_SECRET_READ_METHODS || method.contains("secret", ignoreCase = true) ||
            method.contains("plaintext", ignoreCase = true) || method.contains("export", ignoreCase = true)
        ) {
            vaultFail("SECRET_READ_DISALLOWED", "Plaintext secret reads are disallowed on the open-access interface")
        }

        if (method.startsWith("internal/")) {
            if (uid == Process.ROOT_UID || uid == Process.myUid()) return null
            if (method == "internal/captureSmsOtp" && isPlatformAssistant(context, uid, pkg)) return null
            if (isPlatformAssistant(context, uid, pkg) && (method == "internal/prepareFill" || method == "internal/authorizeFill")) return null
            vaultFail("PERMISSION_DENIED", "Internal Vault execution requires trusted broker identity")
        }

        if (uid == Process.ROOT_UID || uid == Process.SHELL_UID || uid == Process.SYSTEM_UID || uid == Process.myUid()) return null
        if (UserHandle.getUserHandleForUid(uid) != Process.myUserHandle()) {
            vaultFail("PERMISSION_DENIED", "Android user mismatch")
        }
        if (isPlatformSigned(context, uid)) return null
        if (uid >= Process.FIRST_APPLICATION_UID && method in APP_METHODS &&
            permissionCenterAllows(context, uid, scopeFor(method))
        ) {
            val packages = context.packageManager.getPackagesForUid(uid)?.toSet().orEmpty()
            if (packages.isNotEmpty()) return packages
        }
        vaultFail("PERMISSION_DENIED", "Caller is not authorized for Taku Vault")
    }

    private fun isPlatformSigned(context: Context, uid: Int): Boolean =
        context.packageManager.checkSignatures(uid, Process.SYSTEM_UID) == PackageManager.SIGNATURE_MATCH

    private fun isPlatformAssistant(context: Context, uid: Int, pkg: String?): Boolean {
        if (pkg != ASSISTANT_PACKAGE) return false
        return context.packageManager.checkSignatures(uid, Process.SYSTEM_UID) == PackageManager.SIGNATURE_MATCH
    }

    private fun scopeFor(method: String): String =
        if (method in CONTROL_METHODS) "taku.control" else "taku.root"

    private fun permissionCenterAllows(context: Context, uid: Int, scope: String): Boolean = try {
        val raw = context.contentResolver.call(
            PERMISSION_CENTER,
            "check",
            JSONObject().put("uid", uid).put("scope", scope).toString(),
            null,
        )?.getString("result")
        val verdict = raw?.let(::JSONObject)
        verdict != null && verdict.optBoolean("ok") && verdict.optBoolean("allowed")
    } catch (_: Exception) {
        false
    }

    private fun parseArgs(arg: String?): JSONObject {
        val trimmed = arg?.trim().orEmpty()
        if (trimmed.isEmpty()) return JSONObject()
        return try {
            JSONObject(trimmed)
        } catch (_: Exception) {
            vaultFail("INVALID_ARGUMENT", "Vault arguments must be a JSON object")
        }
    }

    private fun response(envelope: JSONObject): Bundle {
        val json = envelope.toString()
        val bounded = if (json.length <= MAX_WIRE_CHARS) json else JSONObject()
            .put("ok", false)
            .put("code", "RESULT_TOO_LARGE")
            .put("message", "Vault response is too large")
            .toString()
        return Bundle().apply { putString("result", bounded) }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? =
        throw UnsupportedOperationException("Use ContentProvider.call")
    override fun getType(uri: Uri): String? = throw UnsupportedOperationException("Use ContentProvider.call")
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("Use ContentProvider.call")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("Use ContentProvider.call")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("Use ContentProvider.call")

    companion object {
        private const val ASSISTANT_PACKAGE = "org.agentos.assistant"
        private val PERMISSION_CENTER = Uri.parse("content://org.agentos.assistant.permissions")
        private val CONTROL_METHODS = setOf("capabilities", "settings/read", "health/summary")

        /** All an ordinary app may call; every result is limited to its own packages' items. */
        private val APP_METHODS = setOf(
            "capabilities", "settings/read", "health/summary", "items/list", "items/get", "audit/list", "items/revokeOrigin",
        )
        private val DISALLOWED_SECRET_READ_METHODS = setOf(
            "items/secret", "items/secrets", "items/reveal", "secrets/read", "secrets/get", "items/export",
        )
        private const val MAX_WIRE_CHARS = 256 * 1024
    }
}
