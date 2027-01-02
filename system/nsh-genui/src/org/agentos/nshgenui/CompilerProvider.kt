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
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import org.agentos.genui.GenUiToolchain
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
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
        val assetFiles = LinkedHashMap<String, ParcelFileDescriptor>()
        try {
            takeAssetFiles(extras, assetFiles)
            val payload = if (arg.isNullOrBlank()) JSONObject() else JSONObject(arg)
            val resultJson = when (method) {
                "capabilities" -> handleCapabilities(ctx)
                "bundle" -> handleBundle(ctx, payload, assetFiles)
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
            for (file in assetFiles.values) runCatching { file.close() }
            Binder.restoreCallingIdentity(identity)
        }
        return out
    }

    /**
     * Files that come beside a request, by their path in the project: a picture is too large for the request
     * itself. Each is in [taken] as soon as it is open, so that the caller closes it even when a later one is damaged.
     */
    private fun takeAssetFiles(extras: Bundle?, taken: MutableMap<String, ParcelFileDescriptor>) {
        val files = extras?.getBundle(ASSET_FILES) ?: return
        for (path in files.keySet()) files.getParcelable(path, ParcelFileDescriptor::class.java)?.let { taken[path] = it }
    }

    /** An open file is the only way a caller names one: no path or URI is ever opened for it here. */
    private fun requireReadOnlyFile(path: String, file: ParcelFileDescriptor) {
        val mode = Os.fcntlInt(file.fileDescriptor, OsConstants.F_GETFL, 0) and OsConstants.O_ACCMODE
        if (mode != OsConstants.O_RDONLY || !OsConstants.S_ISREG(Os.fstat(file.fileDescriptor).st_mode)) {
            throw CompilerQuotaException("INVALID_ASSET", "Asset $path is not a read-only file")
        }
    }

    private fun handleCapabilities(ctx: Context): String {
        val nativeRaw = NshNativeCompiler.nativeDescribeCapabilities()
        val nativeJson = JSONObject(nativeRaw)
        if (!nativeJson.optBoolean("ok", false)) return nativeRaw

        val takuUiReadme = readAssetText(ctx, "taku-ui/README.md").orEmpty()
        val takuUiDts = readAssetText(ctx, "taku-ui/index.d.ts").orEmpty()
        val takuUiTokens = readAssetText(ctx, "taku-ui/tokens.json")?.let { JSONObject(it) } ?: JSONObject()

        val result = JSONObject()
            .put("nshVersion", nativeJson.optString("nshVersion", GenUiToolchain.NSH_VERSION))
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
                        .put("version", GenUiToolchain.TAKU_UI_VERSION)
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
        val raw = NshNativeCompiler.nativeCompileModule(name, JsxSourceNormalizer.normalize(name, source))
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
        val keepKeys = payload.optJSONArray("keepKeys") ?: throw CompilerQuotaException("INVALID_ARGUMENT", "keepKeys is required")
        val minAgeMs = payload.optLong("minAgeMs", -1L)
        if (minAgeMs < CompilerQuotas.MIN_PRUNE_AGE_MS) {
            throw CompilerQuotaException("INVALID_ARGUMENT", "minAgeMs must be at least ${CompilerQuotas.MIN_PRUNE_AGE_MS}")
        }
        val keep = (0 until keepKeys.length()).mapTo(HashSet()) { keepKeys.getString(it) }
        val removed = CompiledArtifacts.prune(ctx.filesDir, keep, System.currentTimeMillis() - minAgeMs)
        return ok(JSONObject().put("removedCount", removed))
    }

    private fun handleBundle(ctx: Context, payload: JSONObject, assetFiles: Map<String, ParcelFileDescriptor>): String {
        val artifactKey = payload.optString("artifactKey").trim()
            .ifBlank { throw CompilerQuotaException("INVALID_ARGUMENT", "artifactKey is required") }
        if (!ARTIFACT_KEY_RE.matches(artifactKey)) {
            throw CompilerQuotaException("INVALID_ARGUMENT", "Invalid artifactKey")
        }
        val reply = try {
            bundle(ctx, payload, assetFiles, artifactKey)
        } catch (q: CompilerQuotaException) {
            err(q.code, q.message)
        }
        return CompiledArtifacts.answered(ctx.filesDir, artifactKey, JSONObject(reply)).toString()
    }

    private fun bundle(ctx: Context, payload: JSONObject, assetFiles: Map<String, ParcelFileDescriptor>, artifactKey: String): String {
        val buildId = payload.optString("buildId").ifBlank { UUID.randomUUID().toString() }
        val projectId = payload.optString("projectId").ifBlank { "taku.genui.$buildId" }
        val minify = payload.optBoolean("minify", false)
        val requestedCaps = payload.optJSONObject("grantedCapabilities")

        CompiledArtifacts.claim(ctx.filesDir, artifactKey)?.let { committed ->
            committed.put("reused", true)
            committed.put("artifactDir", File(CompiledArtifacts.root(ctx.filesDir), artifactKey).absolutePath)
            return ok(committed)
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
                    runCompileTask(ctx, buildId, projectId, artifactKey, payload, assetFiles, minify, requestedCaps)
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
            } catch (failed: ExecutionException) {
                // The task's own failure, whose code says whether the source is at fault.
                throw failed.cause as? Exception ?: failed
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
        assetFiles: Map<String, ParcelFileDescriptor>,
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
        var rawNshJson: String? = null

        val workRoot = File(ctx.cacheDir, "compile-$buildId-${System.nanoTime()}")
        if (!workRoot.mkdirs()) {
            throw CompilerQuotaException("STORAGE_UNAVAILABLE", "Cannot create compile workspace")
        }
        try {
            // Unpack fixed on-device `taku-ui` dependency.
            val takuDepsDir = File(workRoot, CompilerQuotas.TAKU_UI_DIRECTORY)
            takuDepsDir.mkdirs()
            for (name in TAKU_UI_FILES) {
                val content = readAsset(ctx, "taku-ui/$name")
                    ?: throw CompilerQuotaException("STORAGE_UNAVAILABLE", "Missing bundled taku-ui library")
                val target = File(takuDepsDir, name)
                target.parentFile?.mkdirs()
                target.writeBytes(content)
            }

            val propValidator = TakuUiPropValidator(readAssetText(ctx, "taku-ui/index.d.ts").orEmpty())
            val propProblems = ArrayList<String>()

            // Write validated source files.
            var hasCovers = false
            val keys = filesObj.keys()
            while (keys.hasNext()) {
                val rawKey = keys.next()
                val rel = CompilerQuotas.sanitizeRelativePath(rawKey)
                val content = filesObj.optString(rawKey)
                fileCount++
                sourceBytes += content.toByteArray(StandardCharsets.UTF_8).size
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
                val normalized = JsxSourceNormalizer.normalize(rel, content)
                if ("TakuCoverText" in normalized) hasCovers = true
                propValidator.problems(rel, normalized)?.let(propProblems::add)
                target.writeText(normalized, StandardCharsets.UTF_8)
            }
            // A card that is shown already is compiled again without its author, who alone could correct it.
            if (propProblems.isNotEmpty() && !payload.optBoolean("published", false)) {
                throw CompilerQuotaException("INVALID_PROPS", propProblems.joinToString("\n"))
            }

            // Write validated binary assets: base64 in the request, or files beside it.
            val assets = ProjectAssets(workRoot, fileCount)
            for (path in assetsObj?.keys()?.asSequence().orEmpty()) {
                val decoded = try {
                    Base64.decode(assetsObj!!.optString(path), Base64.DEFAULT)
                } catch (_: Exception) {
                    throw CompilerQuotaException("INVALID_ASSET", "Asset $path is not valid base64")
                }
                assets.write(path, decoded)
            }
            for ((path, file) in assetFiles) {
                requireReadOnlyFile(path, file)
                assets.write(path, FileInputStream(file.fileDescriptor))
            }

            if (hasCovers) {
                val colors = JSONObject()
                for (path in assets.paths.sorted()) {
                    CoverColors.sample(File(workRoot, path))?.let { colors.put("asset:/$path", it) }
                }
                File(takuDepsDir, "cover-colors.json").writeText(colors.toString())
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
                takuUiDir = "./${CompilerQuotas.TAKU_UI_DIRECTORY}",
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
            val artifactsRoot = CompiledArtifacts.root(ctx.filesDir)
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
                    val rel = CompilerQuotas.sanitizeBundledAssetPath(assetsArr.getString(i))
                    val srcFile = File(assetRoot, rel)
                    if (!srcFile.isFile) continue
                    val dstFile = File(outAssets, rel)
                    dstFile.parentFile?.mkdirs()
                    srcFile.copyTo(dstFile, overwrite = true)
                    copiedAssets.put(rel)
                }

                val bundleSha = sha256Hex(codeBytes)
                val manifest = GenUiToolchain.stamp(JSONObject())
                    .put("artifactKey", artifactKey)
                    .put("projectId", projectId)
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

    private fun readAsset(ctx: Context, path: String): ByteArray? = runCatching {
        ctx.assets.open(path).use { it.readBytes() }
    }.getOrNull()

    private fun readAssetText(ctx: Context, path: String): String? = readAsset(ctx, path)?.toString(StandardCharsets.UTF_8)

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
        /** In the extras of `bundle`: a Bundle of read-only [ParcelFileDescriptor]s. Taku Assistant's GenUiImages fills it. */
        private const val ASSET_FILES = "assetFiles"
        /** What a compiled project takes from the library: its source, the version it reports, its theme, glyphs and pictures. */
        private val TAKU_UI_FILES = listOf("index.tsx", "amounts.ts", "rolling.ts", "dots.ts", "cover.ts", "cover-colors.json", "package.json", "tokens.json", "icons.json", "lines.json", "brands.json", "media/flight-sky.jpg", "media/plane.svg")
        private val ARTIFACT_KEY_RE = Regex("^[A-Za-z0-9._-]{8,128}$")
    }
}
