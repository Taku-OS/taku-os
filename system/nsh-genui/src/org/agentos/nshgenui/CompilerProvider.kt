package org.agentos.nshgenui

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Isolated compiler worker process (`android:process=":compiler"`).
 * Compiles validated NSH TSX project snapshots on-device via the ARM64 Rust JNI bundler
 * (`nsh_bundler::bundle` with `split = false`), enforcing quotas, single-active-compile queueing,
 * cancellation, and atomic artifact commits.
 */
class CompilerProvider : ContentProvider() {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "taku-nsh-compiler").apply { isDaemon = true }
    }
    private val queuedCount = AtomicInteger(0)
    private val activeJobs = ConcurrentHashMap<String, Future<*>>()
    private val cancelledIds = ConcurrentHashMap.newKeySet<String>()
    private val inFlightBuildId = AtomicReference<String?>(null)
    private val killHandler = Handler(Looper.getMainLooper())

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
            val resultJson = when (method) {
                "capabilities" -> handleCapabilities(ctx)
                "bundle" -> handleBundle(ctx, payload)
                "ensureBuiltin" -> handleEnsureBuiltin(ctx, payload)
                "compileModule" -> handleCompileModule(payload)
                "cancel" -> handleCancel(payload)
                "pruneArtifacts" -> handlePruneArtifacts(ctx, payload)
                else -> err("UNKNOWN_METHOD", "Unknown compiler method: $method")
            }
            out.putString("result", resultJson)
        } catch (q: CompilerQuotaException) {
            out.putString("result", err(q.code, q.message))
        } catch (e: Exception) {
            out.putString("result", err("INTERNAL_ERROR", e.message ?: e.javaClass.simpleName))
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
        return out
    }

    private fun handleCapabilities(ctx: Context): String {
        val nativeRaw = NshNativeCompiler.nativeDescribeCapabilities()
        val nativeJson = JSONObject(nativeRaw)
        if (!nativeJson.optBoolean("ok", false)) return nativeRaw

        val takuUiReadme = readAssetText(ctx, "taku-ui/README.md").orEmpty()
        val takuUiDts = readAssetText(ctx, "taku-ui/index.d.ts").orEmpty()
        val takuUiTokens = readAssetText(ctx, "taku-ui/tokens.json")?.let { JSONObject(it) } ?: JSONObject()

        val result = JSONObject()
            .put("nshVersion", nativeJson.optString("nshVersion", CompilerQuotas.NSH_VERSION))
            .put("bundlerFeature", nativeJson.optString("bundlerFeature", "bundle"))
            .put("split", nativeJson.optBoolean("split", false))
            .put("uiSets", nativeJson.optJSONArray("uiSets") ?: JSONArray())
            .put("optionalModules", nativeJson.optJSONArray("optionalModules") ?: JSONArray())
            .put("approvedModules", CompilerQuotas.approvedModulesList())
            .put("sdkDeclarationFiles", nativeJson.optJSONArray("sdkDeclarationFiles") ?: JSONArray())
            .put("limits", CompilerQuotas.limitsJson())
            .put(
                "takuUi",
                JSONArray().put(
                    JSONObject()
                        .put("version", CompilerQuotas.TAKU_UI_VERSION)
                        .put("importSpecifier", "taku-ui")
                        .put("docs", takuUiReadme)
                        .put("declarations", takuUiDts)
                        .put("tokens", takuUiTokens),
                ),
            )
        return ok(result)
    }

    private fun handleCompileModule(payload: JSONObject): String {
        val name = payload.optString("name").ifBlank { "App.tsx" }
        val source = payload.optString("source")
        if (source.isBlank()) throw CompilerQuotaException("INVALID_PROJECT", "source is required")
        CompilerQuotas.validateSourceFile(CompilerQuotas.sanitizeRelativePath(name), source)
        val raw = NshNativeCompiler.nativeCompileModule(name, source)
        val parsed = JSONObject(raw)
        if (!parsed.optBoolean("ok", false)) return raw
        return ok(JSONObject().put("code", parsed.getString("code")))
    }

    private fun handleCancel(payload: JSONObject): String {
        val buildId = payload.optString("buildId").trim()
        if (buildId.isEmpty()) throw CompilerQuotaException("INVALID_ARGUMENT", "buildId is required")
        cancelledIds.add(buildId)
        val existed = activeJobs.remove(buildId)?.cancel(true) ?: false
        val runningNow = inFlightBuildId.get() == buildId
        if (runningNow) {
            // Synchronous Rust JNI cannot be interrupted by Java thread interruption; terminate the
            // isolated :compiler worker shortly after replying so subsequent builds are not blocked.
            killHandler.postDelayed({
                if (inFlightBuildId.get() == buildId) {
                    Process.killProcess(Process.myPid())
                }
            }, 80L)
        }
        return ok(JSONObject().put("buildId", buildId).put("cancelled", true).put("wasActive", existed || runningNow))
    }

    private fun handlePruneArtifacts(ctx: Context, payload: JSONObject): String {
        val keep = HashSet<String>()
        val arr = payload.optJSONArray("keepKeys")
        if (arr != null) {
            for (i in 0 until arr.length()) keep.add(arr.optString(i))
        }
        val root = File(ctx.filesDir, ARTIFACTS_DIR)
        var removed = 0
        if (root.isDirectory) {
            root.listFiles()?.forEach { dir ->
                if (dir.name !in keep && dir.deleteRecursively()) removed++
            }
        }
        return ok(JSONObject().put("removedCount", removed))
    }

    private fun handleEnsureBuiltin(ctx: Context, payload: JSONObject): String {
        val artifactKey = payload.optString("artifactKey").trim()
            .ifBlank { throw CompilerQuotaException("INVALID_ARGUMENT", "artifactKey is required") }
        val files = BuiltinTemplates.loadTemplateFiles(ctx, artifactKey)
            ?: return err("ARTIFACT_NOT_FOUND", "Unknown built-in template: $artifactKey")
        val bundleReq = JSONObject()
            .put("buildId", "builtin-$artifactKey")
            .put("projectId", BuiltinTemplates.projectIdFor(artifactKey))
            .put("projectRevision", 1L)
            .put("artifactKey", artifactKey)
            .put("entry", "App.tsx")
            .put("files", files)
        return handleBundle(ctx, bundleReq)
    }

    private fun handleBundle(ctx: Context, payload: JSONObject): String {
        val buildId = payload.optString("buildId").ifBlank { UUID.randomUUID().toString() }
        val projectId = payload.optString("projectId").ifBlank { "taku.genui.$buildId" }
        val artifactKey = payload.optString("artifactKey").trim()
            .ifBlank { throw CompilerQuotaException("INVALID_ARGUMENT", "artifactKey is required") }
        if (!ARTIFACT_KEY_RE.matches(artifactKey)) {
            throw CompilerQuotaException("INVALID_ARGUMENT", "Invalid artifactKey")
        }
        val minify = payload.optBoolean("minify", false)
        val requestedCaps = payload.optJSONObject("grantedCapabilities")

        // Reuse existing committed artifact if present.
        val artifactDir = File(File(ctx.filesDir, ARTIFACTS_DIR), artifactKey)
        val committedManifest = File(artifactDir, "manifest.json")
        if (committedManifest.isFile && File(artifactDir, "bundle.js").isFile) {
            val existing = JSONObject(committedManifest.readText(StandardCharsets.UTF_8))
            existing.put("reused", true)
            existing.put("artifactDir", artifactDir.absolutePath)
            return ok(existing)
        }

        if (cancelledIds.remove(buildId)) {
            return err("CANCELLED", "Build was cancelled before starting")
        }
        if (queuedCount.incrementAndGet() > CompilerQuotas.MAX_QUEUE_DEPTH) {
            queuedCount.decrementAndGet()
            throw CompilerQuotaException("COMPILER_BUSY", "Compiler queue depth exceeded (${CompilerQuotas.MAX_QUEUE_DEPTH})")
        }

        try {
            val future = executor.submit<String> {
                inFlightBuildId.set(buildId)
                try {
                    runCompileTask(ctx, buildId, projectId, artifactKey, payload, minify, requestedCaps)
                } finally {
                    inFlightBuildId.compareAndSet(buildId, null)
                }
            }
            activeJobs[buildId] = future
            return try {
                future.get(CompilerQuotas.COMPILE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                future.cancel(true)
                // Reply with COMPILER_TIMEOUT first, then recycle the isolated :compiler worker
                // process so runaway native code cannot linger or starve subsequent builds.
                killHandler.postDelayed({ Process.killProcess(Process.myPid()) }, 50L)
                err("COMPILER_TIMEOUT", "Compilation exceeded ${CompilerQuotas.COMPILE_TIMEOUT_MS}ms")
            } catch (_: InterruptedException) {
                err("CANCELLED", "Compilation was interrupted")
            } finally {
                activeJobs.remove(buildId)
            }
        } finally {
            queuedCount.decrementAndGet()
        }
    }

    private fun runCompileTask(
        ctx: Context,
        buildId: String,
        projectId: String,
        artifactKey: String,
        payload: JSONObject,
        minify: Boolean,
        requestedCaps: JSONObject?,
    ): String {
        if (cancelledIds.remove(buildId)) {
            return err("CANCELLED", "Build cancelled")
        }
        val filesObj = payload.optJSONObject("files")
            ?: throw CompilerQuotaException("INVALID_PROJECT", "files map is required")
        val assetsObj = payload.optJSONObject("assets")

        val requestedEntry = payload.optString("entry").ifBlank { "App.tsx" }
        val entryPath = CompilerQuotas.sanitizeRelativePath(requestedEntry)

        var fileCount = 0
        var sourceBytes = 0L
        var assetBytes = 0L
        var rawNshJson: String? = null

        val workRoot = File(ctx.cacheDir, "compile-$buildId-${System.nanoTime()}")
        if (!workRoot.mkdirs()) {
            throw CompilerQuotaException("STORAGE_UNAVAILABLE", "Cannot create compile workspace")
        }
        try {
            // Unpack fixed on-device `taku-ui` dependency into `.taku-deps/taku-ui/`.
            val takuDepsDir = File(workRoot, ".taku-deps/taku-ui")
            takuDepsDir.mkdirs()
            val takuUiSrc = readAssetText(ctx, "taku-ui/index.tsx")
                ?: throw CompilerQuotaException("STORAGE_UNAVAILABLE", "Missing bundled taku-ui library")
            File(takuDepsDir, "index.tsx").writeText(takuUiSrc, StandardCharsets.UTF_8)

            // Write validated source files.
            val keys = filesObj.keys()
            while (keys.hasNext()) {
                val rawKey = keys.next()
                val rel = CompilerQuotas.sanitizeRelativePath(rawKey)
                val content = filesObj.optString(rawKey)
                val bytes = content.toByteArray(StandardCharsets.UTF_8)
                fileCount++
                sourceBytes += bytes.size
                if (fileCount > CompilerQuotas.MAX_FILES) {
                    throw CompilerQuotaException("PROJECT_TOO_LARGE", "Exceeds ${CompilerQuotas.MAX_FILES} files")
                }
                if (sourceBytes > CompilerQuotas.MAX_SOURCE_BYTES) {
                    throw CompilerQuotaException("PROJECT_TOO_LARGE", "Source exceeds ${CompilerQuotas.MAX_SOURCE_BYTES} bytes")
                }
                if (rel == "nsh.json") {
                    rawNshJson = content
                    continue
                }
                CompilerQuotas.validateSourceFile(rel, content)
                val target = File(workRoot, rel)
                target.parentFile?.mkdirs()
                target.writeBytes(bytes)
            }

            // Write validated binary assets (base64 encoded or pre-staged file paths inside app private dir).
            if (assetsObj != null) {
                val aKeys = assetsObj.keys()
                while (aKeys.hasNext()) {
                    val rawKey = aKeys.next()
                    val rel = CompilerQuotas.sanitizeRelativePath(rawKey)
                    val encoded = assetsObj.optString(rawKey)
                    val decoded = try {
                        Base64.decode(encoded, Base64.DEFAULT)
                    } catch (_: Exception) {
                        throw CompilerQuotaException("INVALID_ASSET", "Asset $rel is not valid base64")
                    }
                    CompilerQuotas.validateAssetFile(rel, decoded.size)
                    fileCount++
                    assetBytes += decoded.size
                    if (fileCount > CompilerQuotas.MAX_FILES) {
                        throw CompilerQuotaException("PROJECT_TOO_LARGE", "Exceeds ${CompilerQuotas.MAX_FILES} files")
                    }
                    if (assetBytes > CompilerQuotas.MAX_ASSET_BYTES) {
                        throw CompilerQuotaException("ASSET_TOO_LARGE", "Total assets exceed ${CompilerQuotas.MAX_ASSET_BYTES} bytes")
                    }
                    val target = File(workRoot, rel)
                    target.parentFile?.mkdirs()
                    target.writeBytes(decoded)
                }
            }

            val entryFile = File(workRoot, entryPath)
            if (!entryFile.isFile) {
                throw CompilerQuotaException("INVALID_PROJECT", "Entry file not found: $entryPath")
            }
            CompilerQuotas.validateEntryMount(entryPath, entryFile.readText(StandardCharsets.UTF_8))

            // Write Taku-controlled nsh.json.
            val controlledNsh = CompilerQuotas.buildControlledNshConfig(
                rawProjectNshJson = rawNshJson,
                projectId = projectId,
                entryPath = entryPath,
                takuUiEntryRelPath = "./.taku-deps/taku-ui/index.tsx",
            )
            File(workRoot, "nsh.json").writeText(controlledNsh.toString(2), StandardCharsets.UTF_8)

            val appInfoJson = JSONObject()
                .put("id", projectId)
                .put("name", controlledNsh.optString("name", "Taku GenUI"))
                .put("version", controlledNsh.optString("version", "1.0.0"))
                .put("build", payload.optLong("projectRevision", 1L))
                .toString()

            val startedMs = System.currentTimeMillis()
            val rawOut = NshNativeCompiler.nativeBundleProject(
                workRoot.absolutePath,
                entryPath,
                appInfoJson,
                minify,
            )
            val wallMs = System.currentTimeMillis() - startedMs
            if (cancelledIds.remove(buildId)) {
                return err("CANCELLED", "Build cancelled before artifact commit")
            }

            val parsed = JSONObject(rawOut)
            if (!parsed.optBoolean("ok", false)) {
                return rawOut
            }
            val code = parsed.getString("code")
            val codeBytes = code.toByteArray(StandardCharsets.UTF_8)
            if (codeBytes.size > CompilerQuotas.MAX_OUTPUT_BYTES) {
                throw CompilerQuotaException("OUTPUT_TOO_LARGE", "Bundle exceeds ${CompilerQuotas.MAX_OUTPUT_BYTES} bytes")
            }
            val sourceMap = parsed.optString("sourceMap", "")
            val assetsArr = parsed.optJSONArray("assets") ?: JSONArray()
            val nativesArr = parsed.optJSONArray("natives") ?: JSONArray()
            val assetRoot = File(parsed.optString("assetRoot", workRoot.absolutePath))

            // Atomically stage and commit artifact directory.
            val artifactsRoot = File(ctx.filesDir, ARTIFACTS_DIR)
            artifactsRoot.mkdirs()
            val staging = File(artifactsRoot, ".staging-$artifactKey-${System.nanoTime()}")
            staging.mkdirs()
            try {
                File(staging, "bundle.js").writeBytes(codeBytes)
                if (sourceMap.isNotEmpty()) {
                    File(staging, "bundle.js.map").writeText(sourceMap, StandardCharsets.UTF_8)
                }
                val safeCaps = CompilerQuotas.sanitizeGrantedCapabilities(requestedCaps)
                File(staging, "capabilities.json").writeText(safeCaps, StandardCharsets.UTF_8)
                File(staging, "app.json").writeText(appInfoJson, StandardCharsets.UTF_8)

                val outAssets = File(staging, "assets")
                val copiedAssets = JSONArray()
                for (i in 0 until assetsArr.length()) {
                    val rel = CompilerQuotas.sanitizeRelativePath(assetsArr.getString(i))
                    val srcFile = File(assetRoot, rel)
                    if (!srcFile.isFile) continue
                    val dstFile = File(outAssets, rel)
                    dstFile.parentFile?.mkdirs()
                    srcFile.copyTo(dstFile, overwrite = true)
                    copiedAssets.put(rel)
                }

                val bundleSha = sha256Hex(codeBytes)
                val manifest = JSONObject()
                    .put("artifactKey", artifactKey)
                    .put("projectId", projectId)
                    .put("nshVersion", CompilerQuotas.NSH_VERSION)
                    .put("takuUiVersion", CompilerQuotas.TAKU_UI_VERSION)
                    .put("bundleSha256", bundleSha)
                    .put("bundleBytes", codeBytes.size)
                    .put("hasSourceMap", sourceMap.isNotEmpty())
                    .put("assets", copiedAssets)
                    .put("natives", nativesArr)
                    .put("compileMs", parsed.optDouble("elapsedMs", wallMs.toDouble()))
                    .put("wallMs", wallMs)
                    .put("reused", false)
                File(staging, "manifest.json").writeText(manifest.toString(2), StandardCharsets.UTF_8)

                val finalDir = File(artifactsRoot, artifactKey)
                if (finalDir.exists()) finalDir.deleteRecursively()
                if (!staging.renameTo(finalDir)) {
                    throw CompilerQuotaException("STORAGE_UNAVAILABLE", "Atomic artifact commit failed")
                }
                manifest.put("artifactDir", finalDir.absolutePath)
                return ok(manifest)
            } catch (e: Exception) {
                staging.deleteRecursively()
                throw e
            }
        } finally {
            workRoot.deleteRecursively()
        }
    }

    private fun readAssetText(ctx: Context, path: String): String? = runCatching {
        ctx.assets.open(path).use { it.readBytes().toString(StandardCharsets.UTF_8) }
    }.getOrNull()

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    private fun ok(result: JSONObject): String = JSONObject().put("ok", true).put("result", result).toString()
    private fun err(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()

    override fun query(u: Uri, p: Array<out String>?, s: String?, sa: Array<out String>?, so: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val ARTIFACTS_DIR = "genui-artifacts"
        private val ARTIFACT_KEY_RE = Regex("^[A-Za-z0-9._-]{8,128}$")
    }
}
