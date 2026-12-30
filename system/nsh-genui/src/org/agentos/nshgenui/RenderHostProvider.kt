package org.agentos.nshgenui

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import org.agentos.genui.GenUiToolchain
import org.agentos.genui.InlineRenderContract
import org.agentos.genui.RenderTarget
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CompletableFuture

/**
 * Main-process render host control and inspection provider (`content://org.agentos.nshgenui.host`).
 * Exposes live mounted view state, data pushing, operation dispatch, dedicated screen launch,
 * and runtime capability verification to Taku Assistant and device acceptance tests, and a restart of
 * this process ([HostRestart]) to the apps whose mounts it no longer answers.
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
                "view/pushDataV2" -> handlePushData(payload)
                "view/dispatchV2" -> handleDispatch(payload)
                "view/open" -> handleOpen(ctx, payload)
                "view/close" -> handleClose(payload)
                "host/instance" -> ok(JSONObject().put("instanceId", HostRestart.instanceId))
                "host/restart" -> handleRestart(ctx, payload)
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
            .put("nshVersion", compilerResult.optString("nshVersion", GenUiToolchain.NSH_VERSION))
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
            .put(InlineRenderContract.KEY_CAPABILITY_VERSION, InlineRenderContract.CAPABILITY_VERSION)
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
        val target = RenderTarget.from(payload)
        val data = payload.optJSONObject("data")
        val dataRevision = payload.optLong("dataRevision", 0L)
        if (target == null || data == null || dataRevision <= 0L) {
            return err("INVALID_ARGUMENT", "$TARGET_FIELDS, dataRevision and data are required")
        }
        val delivery = RenderSessionRegistry.sendIfCurrent(target) { it.pushData(dataRevision, data) }
        return if (delivery == Delivery.SENT) ok(JSONObject().put("delivered", true).put("dataRevision", dataRevision)) else undelivered(delivery, target)
    }

    private fun handleDispatch(payload: JSONObject): String {
        val target = RenderTarget.from(payload)
        val requestId = payload.optString("requestId").trim()
        val operationId = payload.optString("operationId").trim()
        val args = payload.optJSONObject("args") ?: JSONObject()
        if (target == null || requestId.isEmpty() || operationId.isEmpty()) {
            return err("INVALID_ARGUMENT", "$TARGET_FIELDS, requestId and operationId are required")
        }
        var started: Pair<RenderHostSession, CompletableFuture<JSONObject>>? = null
        val delivery = RenderSessionRegistry.sendIfCurrent(target) { session ->
            started = session.startOperation(requestId, operationId, args)?.let { session to it }
            started != null
        }
        val (session, answer) = started ?: return undelivered(delivery, target)
        val reply = session.awaitOperation(requestId, answer)
        return if (reply.optBoolean("ok", true)) ok(reply) else reply.toString()
    }

    private fun undelivered(delivery: Delivery, target: RenderTarget) = err(delivery.code, "Nothing was sent to ${target.presentationRef}")

    private fun handleOpen(ctx: Context, payload: JSONObject): String {
        val artifactKey = payload.optString("artifactKey").trim()
        val ref = payload.optString("presentationRef").trim().ifBlank { "dedicated:$artifactKey" }
        if (artifactKey.isEmpty()) return err("INVALID_ARGUMENT", "artifactKey is required")
        if (CompiledArtifacts.directory(ctx.filesDir, artifactKey) == null) {
            return err("ARTIFACT_NOT_FOUND", "Compiled artifact not found: $artifactKey")
        }
        val intent = Intent(ctx, RenderActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(RenderActivity.EXTRA_ARTIFACT_KEY, artifactKey)
            putExtra(RenderActivity.EXTRA_PRESENTATION_REF, ref)
            putExtra(RenderActivity.EXTRA_PROJECT_ID, payload.optString("projectId", "taku.genui"))
            putExtra(RenderActivity.EXTRA_PROJECT_REVISION, payload.optLong("projectRevision", 1L))
            putExtra(RenderActivity.EXTRA_BUILD_ID, payload.optString("buildId"))
            putExtra(RenderActivity.EXTRA_PUBLICATION, payload.optString("publication"))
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

    private fun handleRestart(ctx: Context, payload: JSONObject): String {
        val instanceId = payload.optString("instanceId")
        val mountId = payload.optString("mountId")
        if (instanceId.isEmpty() || mountId.isEmpty()) return err("INVALID_ARGUMENT", "instanceId and mountId are required")
        val refusal = HostRestart.request(ctx, instanceId, mountId) ?: return ok(JSONObject().put("restarting", true))
        return err(refusal, "The render host is not restarted")
    }

    private fun handleArtifactGet(ctx: Context, payload: JSONObject): String {
        val artifactKey = payload.optString("artifactKey").trim()
        if (artifactKey.isEmpty()) return err("INVALID_ARGUMENT", "artifactKey is required")
        val manifest = CompiledArtifacts.manifest(ctx.filesDir, artifactKey)
            ?: return err("ARTIFACT_NOT_FOUND", "Artifact not found: $artifactKey")
        return ok(manifest)
    }

    private fun ok(result: JSONObject): String = JSONObject().put("ok", true).put("result", result).toString()
    private fun err(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()

    override fun query(u: Uri, p: Array<out String>?, s: String?, sa: Array<out String>?, so: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    private companion object {
        const val TARGET_FIELDS = "presentationRef, projectId, projectRevision, artifactKey, buildId"
    }
}
