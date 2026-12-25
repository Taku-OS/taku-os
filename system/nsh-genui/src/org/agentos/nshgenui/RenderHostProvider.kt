package org.agentos.nshgenui

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Main-process render host control and inspection provider (`content://org.agentos.nshgenui.host`).
 * Exposes live mounted view state, data pushing, operation dispatch, dedicated screen launch,
 * and runtime capability verification to Taku Assistant and device acceptance tests.
 */
class RenderHostProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val out = Bundle()
        val ctx = context ?: return out.apply { putString("result", err("UNAVAILABLE", "Context unavailable")) }
        val caller = Binder.getCallingUid()
        if (!CallerAuth.isTrusted(ctx, caller)) {
            return out.apply { putString("result", err("PERMISSION_DENIED", "Caller is not trusted")) }
        }
        val identity = Binder.clearCallingIdentity()
        try {
            val payload = if (arg.isNullOrBlank()) JSONObject() else JSONObject(arg)
            val result = when (method) {
                "capabilities" -> handleCapabilities(ctx)
                "view/get" -> handleViewGet(payload)
                "view/list" -> ok(JSONObject().put("views", RenderSessionRegistry.list()))
                "view/pushData" -> handlePushData(payload)
                "view/dispatch" -> handleDispatch(payload)
                "view/open" -> handleOpen(ctx, payload)
                "view/close" -> handleClose(payload)
                "artifact/get" -> handleArtifactGet(ctx, payload)
                else -> err("UNKNOWN_METHOD", "Unknown host method: $method")
            }
            out.putString("result", result)
        } catch (e: Exception) {
            out.putString("result", err("INTERNAL_ERROR", e.message ?: e.javaClass.simpleName))
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
        return out
    }

    private fun handleCapabilities(ctx: Context): String {
        val compilerBundle = ctx.contentResolver.call(
            Uri.parse("content://org.agentos.nshgenui.compiler"),
            "capabilities",
            "{}",
            null,
        )
        val compilerEnvelope = compilerBundle?.getString("result")?.let { runCatching { JSONObject(it) }.getOrNull() }
        val compilerResult = compilerEnvelope?.optJSONObject("result") ?: JSONObject()

        val result = JSONObject()
            .put("renderHostPackage", ctx.packageName)
            .put("nshVersion", compilerResult.optString("nshVersion", CompilerQuotas.NSH_VERSION))
            .put("bundlerFeature", compilerResult.optString("bundlerFeature", "bundle"))
            .put("split", compilerResult.optBoolean("split", false))
            .put("uiSets", compilerResult.optJSONArray("uiSets") ?: JSONArray())
            .put("optionalModules", compilerResult.optJSONArray("optionalModules") ?: JSONArray())
            .put("approvedModules", compilerResult.optJSONArray("approvedModules") ?: CompilerQuotas.approvedModulesList())
            .put("sdkDeclarationFiles", compilerResult.optJSONArray("sdkDeclarationFiles") ?: JSONArray())
            .put("limits", compilerResult.optJSONObject("limits") ?: CompilerQuotas.limitsJson())
            .put("takuUi", compilerResult.optJSONArray("takuUi") ?: JSONArray())
            .put("surfaces", JSONArray(listOf("chat", "panels", "feed", "dedicated")))
            .put("inlineEmbedding", "SurfaceControlViewHost")
            .put("networkPermissionsStripped", true)
        return ok(result)
    }

    private fun handleViewGet(payload: JSONObject): String {
        val ref = payload.optString("presentationRef").trim()
        if (ref.isEmpty()) return err("INVALID_ARGUMENT", "presentationRef is required")
        val session = RenderSessionRegistry.get(ref)
            ?: return ok(
                JSONObject()
                    .put("presentationRef", ref)
                    .put("mountOutcome", "unmounted")
                    .put("visible", false),
            )
        return ok(session.snapshot())
    }

    private fun handlePushData(payload: JSONObject): String {
        val ref = payload.optString("presentationRef").trim()
        val dataRevision = payload.optLong("dataRevision", 0L)
        val data = payload.optJSONObject("data") ?: JSONObject()
        val session = RenderSessionRegistry.get(ref)
            ?: return err("VIEW_NOT_MOUNTED", "Presentation is not mounted: $ref")
        val delivered = session.pushData(dataRevision, data)
        return ok(JSONObject().put("delivered", delivered).put("dataRevision", dataRevision))
    }

    private fun handleDispatch(payload: JSONObject): String {
        val ref = payload.optString("presentationRef").trim()
        val requestId = payload.optString("requestId").trim()
        val operationId = payload.optString("operationId").trim()
        val args = payload.optJSONObject("args") ?: JSONObject()
        if (ref.isEmpty() || requestId.isEmpty() || operationId.isEmpty()) {
            return err("INVALID_ARGUMENT", "presentationRef, requestId, and operationId are required")
        }
        val session = RenderSessionRegistry.get(ref)
            ?: return err("VIEW_NOT_MOUNTED", "Presentation is not mounted: $ref")
        val reply = session.dispatchOperation(requestId, operationId, args)
        return if (reply.optBoolean("ok", true)) ok(reply) else reply.toString()
    }

    private fun handleOpen(ctx: Context, payload: JSONObject): String {
        val artifactKey = payload.optString("artifactKey").trim()
        val ref = payload.optString("presentationRef").trim().ifBlank { "dedicated:$artifactKey" }
        if (artifactKey.isEmpty()) return err("INVALID_ARGUMENT", "artifactKey is required")
        val artifactDir = BuiltinTemplates.ensureArtifactDir(ctx, artifactKey)
        if (artifactDir == null) {
            return err("ARTIFACT_NOT_FOUND", "Compiled artifact not found: $artifactKey")
        }
        val intent = Intent(ctx, RenderActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(RenderActivity.EXTRA_ARTIFACT_KEY, artifactKey)
            putExtra(RenderActivity.EXTRA_PRESENTATION_REF, ref)
            putExtra(RenderActivity.EXTRA_PROJECT_ID, payload.optString("projectId", "taku.genui"))
            putExtra(RenderActivity.EXTRA_PROJECT_REVISION, payload.optLong("projectRevision", 1L))
            putExtra(RenderActivity.EXTRA_SURFACE, payload.optString("surface", "dedicated"))
            payload.optJSONObject("params")?.let { putExtra(RenderActivity.EXTRA_PARAMS_JSON, it.toString()) }
            payload.optJSONObject("grantedCapabilities")?.let { putExtra(RenderActivity.EXTRA_GRANTS_JSON, it.toString()) }
            payload.optString("fallbackText").takeIf { it.isNotEmpty() }?.let {
                putExtra(RenderActivity.EXTRA_FALLBACK_TEXT, it)
            }
        }
        ctx.startActivity(intent)
        return ok(JSONObject().put("status", "opening").put("presentationRef", ref).put("artifactKey", artifactKey))
    }

    private fun handleClose(payload: JSONObject): String {
        val ref = payload.optString("presentationRef").trim()
        if (ref.isEmpty()) return err("INVALID_ARGUMENT", "presentationRef is required")
        val closed = RenderSessionRegistry.close(ref)
        return ok(JSONObject().put("closed", closed).put("presentationRef", ref))
    }

    private fun handleArtifactGet(ctx: Context, payload: JSONObject): String {
        val artifactKey = payload.optString("artifactKey").trim()
        if (artifactKey.isEmpty()) return err("INVALID_ARGUMENT", "artifactKey is required")
        val artifactDir = BuiltinTemplates.ensureArtifactDir(ctx, artifactKey)
            ?: return err("ARTIFACT_NOT_FOUND", "Artifact not found: $artifactKey")
        val manifest = File(artifactDir, "manifest.json")
        if (!manifest.isFile) return err("ARTIFACT_NOT_FOUND", "Artifact not found: $artifactKey")
        return ok(JSONObject(manifest.readText(StandardCharsets.UTF_8)))
    }

    private fun ok(result: JSONObject): String = JSONObject().put("ok", true).put("result", result).toString()
    private fun err(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()

    override fun query(u: Uri, p: Array<out String>?, s: String?, sa: Array<out String>?, so: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
