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
 */
class VaultProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val context = requireNotNull(context)
        val uid = Binder.getCallingUid()
        val callerPkg = callingPackage
        return try {
            authorize(context, uid, callerPkg, method)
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
                val result = dispatch(store, method, args, uid, callerTag)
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
        uid: Int,
        callerTag: String,
    ): JSONObject {
        // Hard security invariant: plaintext secret reads are always disallowed over open-access
        if (method in DISALLOWED_SECRET_READ_METHODS || method.contains("secret", ignoreCase = true) ||
            method.contains("plaintext", ignoreCase = true) || method.contains("export", ignoreCase = true)
        ) {
            vaultFail("SECRET_READ_DISALLOWED", "Plaintext secret reads are disallowed on the open-access interface")
        }

        val isSelfGui = uid == Process.myUid()
        return when (method) {
            "capabilities" -> store.capabilities()
            "items/list" -> {
                val includeHidden = isSelfGui && args.optBoolean("includeHidden", false)
                val list = store.listItems(
                    kind = args.optString("kind", "").takeIf { it.isNotEmpty() },
                    domain = args.optString("domain", "").takeIf { it.isNotEmpty() },
                    packageName = args.optString("packageName", "").takeIf { it.isNotEmpty() },
                    query = args.optString("query", "").takeIf { it.isNotEmpty() },
                    includeHidden = includeHidden,
                )
                JSONObject()
                    .put("count", list.size)
                    .put("items", JSONArray().apply { list.forEach { put(it.toJson()) } })
            }
            "items/get" -> {
                val id = args.optString("vaultId", "").trim()
                if (id.isEmpty()) vaultFail("INVALID_ARGUMENT", "vaultId is required")
                store.getItem(id, includeHidden = isSelfGui).toJson()
            }
            "items/generate" -> store.generateLogin(args, callerTag).toJson()
            "items/updatePolicy" -> store.updatePolicy(args, callerTag).toJson()
            "items/revokeOrigin" -> {
                val id = args.optString("vaultId", "").trim()
                val origin = args.optString("origin", "").trim()
                if (id.isEmpty() || origin.isEmpty()) vaultFail("INVALID_ARGUMENT", "vaultId and origin are required")
                store.revokeApprovedOrigin(id, origin, callerTag).toJson()
            }
            "health/summary" -> store.healthSummary(includeHidden = isSelfGui)
            "items/delete" -> {
                val id = args.optString("vaultId", "").trim()
                if (id.isEmpty()) vaultFail("INVALID_ARGUMENT", "vaultId is required")
                if (!isSelfGui && !args.optBoolean("userConfirmed", false)) {
                    vaultFail("USER_CONFIRMATION_REQUIRED", "Deleting a Vault item requires user confirmation")
                }
                JSONObject().put("deleted", store.deleteItem(id, callerTag)).put("vaultId", id)
            }
            "settings/read" -> store.readSettings().toJson()
            "settings/set" -> store.updateSettings(args, callerTag).toJson()
            "audit/list" -> {
                val vaultId = args.optString("vaultId", "").takeIf { it.isNotEmpty() }
                val limit = args.optInt("limit", 50)
                val entries = store.listAudit(vaultId, limit)
                JSONObject()
                    .put("count", entries.size)
                    .put("entries", JSONArray().apply { entries.forEach { put(it.toJson()) } })
            }

            // Strictly broker-only / platform-assistant internal methods
            "internal/prepareFill" -> store.prepareFill(args)
            "internal/authorizeFill" -> store.authorizeFill(args)
            "internal/resolveFill" -> store.resolveFill(args)
            "internal/captureSmsOtp" -> store.captureSmsOtp(args)
            "internal/resolveHttpVault" -> store.resolveHttpVault(args)
            // Device-owner provisioning helper (root / self only, used for automated verification & GUI backup restore)
            "internal/upsertItem" -> {
                val kind = args.optString("kind", "").trim()
                val label = args.optString("label", "").trim()
                val existingId = args.optString("vaultId", "").takeIf { it.isNotEmpty() }
                val pub = jsonMap(args.optJSONObject("publicFields"))
                val sec = jsonMap(args.optJSONObject("secretFields"))
                val origins = stringList(args.optJSONArray("origins"))
                val packages = stringList(args.optJSONArray("packages"))
                val hosts = stringList(args.optJSONArray("allowedHttpHosts"))
                val settings = store.readSettings()
                val defaultMode = VaultPolicyMode.defaultFor(kind, settings)
                val policy = VaultPolicy.fromJson(args.optJSONObject("policy"), defaultMode, kind == VaultKind.CARD)
                store.saveItemFromGui(
                    existingId = existingId,
                    kind = kind,
                    label = label,
                    publicFields = pub,
                    secretFields = sec,
                    origins = origins,
                    packages = packages,
                    allowedHttpHosts = hosts,
                    policy = policy,
                    agentVisible = args.optBoolean("agentVisible", policy.mode != VaultPolicyMode.NEVER_AGENT),
                    caller = callerTag,
                ).toJson()
            }
            else -> vaultFail("UNKNOWN_METHOD", "Unknown Vault method: $method")
        }
    }

    private fun authorize(context: Context, uid: Int, pkg: String?, method: String) {
        if (method in DISALLOWED_SECRET_READ_METHODS || method.contains("secret", ignoreCase = true) ||
            method.contains("plaintext", ignoreCase = true) || method.contains("export", ignoreCase = true)
        ) {
            vaultFail("SECRET_READ_DISALLOWED", "Plaintext secret reads are disallowed on the open-access interface")
        }

        if (method.startsWith("internal/")) {
            if (uid == Process.ROOT_UID || uid == Process.myUid()) return
            if (method == "internal/captureSmsOtp" && isPlatformAssistant(context, uid, pkg)) return
            if (isPlatformAssistant(context, uid, pkg) && (method == "internal/prepareFill" || method == "internal/authorizeFill")) return
            vaultFail("PERMISSION_DENIED", "Internal Vault execution requires trusted broker identity")
        }

        if (uid == Process.ROOT_UID || uid == Process.SHELL_UID || uid == Process.SYSTEM_UID || uid == Process.myUid()) return
        if (UserHandle.getUserHandleForUid(uid) != Process.myUserHandle()) {
            vaultFail("PERMISSION_DENIED", "Android user mismatch")
        }
        if (isPlatformAssistant(context, uid, pkg)) return
        if (uid >= Process.FIRST_APPLICATION_UID && permissionCenterAllows(context, uid, scopeFor(method))) return
        vaultFail("PERMISSION_DENIED", "Caller is not authorized for Taku Vault")
    }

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

    private fun jsonMap(obj: JSONObject?): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        if (obj == null) return out
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optString(k, "")
            if (v.isNotEmpty()) out[k] = v
        }
        return out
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
        private val DISALLOWED_SECRET_READ_METHODS = setOf(
            "items/secret", "items/secrets", "items/reveal", "secrets/read", "secrets/get", "items/export",
        )
        private const val MAX_WIRE_CHARS = 256 * 1024
    }
}
