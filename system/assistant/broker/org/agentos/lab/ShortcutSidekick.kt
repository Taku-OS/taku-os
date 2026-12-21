package org.agentos.lab

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/**
 * Authoritative AI Sidekick coordinator built directly on [ShortcutEngine] and [AndroidUiAccess].
 *
 * Watches real-time foreground accessibility interactions (`window`, `text_selected`, `click`,
 * `long_click`, `text`), resolves matching Shortcuts for the active app/screen, surfaces
 * context-aware suggestions (e.g. "Save highlighted passage to Taku Notebook?"), and executes
 * confirmed or manually tapped Quick Action Bar shortcuts with live context inputs.
 */
internal class ShortcutSidekick(
    private val stateFile: File,
    private val listShortcuts: () -> List<ShortcutStore.ShortcutRecord>,
    private val startLiveWatch: ((JSONObject) -> Unit) -> AndroidUiAccess.LiveWatcher,
    private val readClipboard: () -> String,
    private val resolveAppLabel: (String) -> String,
    private val executeShortcut: (ShortcutStore.ShortcutRecord, Int, JSONObject, Boolean) -> JSONObject,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val resolveForegroundApp: () -> JSONObject? = { null },
    private val resolveAppContext: (String, String, Long, Long) -> JSONObject? = { _, _, _, _ -> null },
) {
    companion object {
        private const val MAX_RECENT_INTERACTIONS = 12
        private const val DISMISS_COOLDOWN_MS = 20_000L
        private const val SUGGESTION_TTL_MS = 90_000L
        private val IGNORED_PACKAGES = setOf(
            "org.taku.actionrecorder",
            "com.android.systemui",
            "com.android.launcher3",
            "org.agentos.agent",
        )
    }

    data class Interaction(
        val type: String,
        val packageName: String,
        val screenName: String,
        val elementText: String,
        val resourceId: String,
        val className: String,
        val selection: String,
        val ts: Long,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("type", type)
            .put("packageName", packageName)
            .put("screenName", screenName)
            .put("elementText", elementText)
            .put("resourceId", resourceId)
            .put("className", className)
            .put("selection", selection)
            .put("ts", ts)
    }

    data class Suggestion(
        val suggestionId: String,
        val shortcutId: String,
        val revision: Int,
        val title: String,
        val icon: String,
        val prompt: String,
        val confirmLabel: String,
        val snippet: String,
        val packageName: String,
        val screenName: String,
        val inputs: JSONObject,
        val dedupKey: String,
        val createdAtMs: Long,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("suggestionId", suggestionId)
            .put("shortcutId", shortcutId)
            .put("revision", revision)
            .put("title", title)
            .put("icon", icon)
            .put("prompt", prompt)
            .put("confirmLabel", confirmLabel)
            .put("snippet", snippet)
            .put("packageName", packageName)
            .put("screenName", screenName)
            .put("inputs", JSONObject(inputs.toString()))
            .put("createdAtMs", createdAtMs)
    }

    private val lock = Any()
    @Volatile private var enabled: Boolean = false
    @Volatile private var pausedForRecording: Boolean = false
    private var watcher: AndroidUiAccess.LiveWatcher? = null

    private var activePackage: String = ""
    private var activeScreen: String = ""
    private var activeAppLabel: String = ""
    private var activeSourceUrl: String = ""
    private var lastSelection: String = ""
    private var lastSelectionPackage: String = ""
    private var lastSelectionAtMs: Long = 0L
    private var lastContextCommitTs: Long = 0L
    private var lastClipboardText: String = ""
    private var lastElementText: String = ""
    private val recent = ArrayDeque<Interaction>(MAX_RECENT_INTERACTIONS)
    private var pendingSuggestion: Suggestion? = null
    private var lastExecution: JSONObject? = null
    private val dismissedCooldowns = ConcurrentHashMap<String, Long>()

    fun initialize() {
        val persisted = readPersistedEnabled()
        if (persisted) {
            setEnabled(true)
        }
    }

    fun isEnabled(): Boolean = enabled

    fun setEnabled(next: Boolean): JSONObject {
        val fg = if (next) runCatching { resolveForegroundApp() }.getOrNull() else null
        synchronized(lock) {
            enabled = next
            persistEnabled(next)
            if (next) {
                if (fg != null) {
                    val fgPkg = fg.optString("packageName").trim()
                    val fgScreen = fg.optString("screenName").trim()
                    if (fgPkg.isNotEmpty() && fgPkg !in IGNORED_PACKAGES) {
                        activePackage = fgPkg
                        activeAppLabel = resolveAppLabel(fgPkg)
                        if (fgScreen.isNotEmpty()) activeScreen = fgScreen
                    }
                }
                if (!pausedForRecording) ensureWatcherLocked()
            } else {
                stopWatcherLocked()
                clearContextLocked()
            }
        }
        return status()
    }

    /** Clears all ephemeral Sidekick context on device lock or Android user switch. */
    fun onOwnerUnavailable() {
        synchronized(lock) {
            clearContextLocked()
        }
    }

    /** Purges captured context for blocked packages. */
    fun onPackagesBlocked(blockedPackages: Set<String>) {
        if (blockedPackages.isEmpty()) return
        synchronized(lock) {
            if (activePackage in blockedPackages || lastSelectionPackage in blockedPackages) {
                lastSelection = ""
                lastSelectionPackage = ""
                lastSelectionAtMs = 0L
                lastContextCommitTs = 0L
                lastElementText = ""
            }
            if (activePackage in blockedPackages) {
                activePackage = ""
                activeScreen = ""
                activeAppLabel = ""
                activeSourceUrl = ""
            }
            if (pendingSuggestion?.packageName in blockedPackages) {
                pendingSuggestion = null
            }
            val it = recent.iterator()
            while (it.hasNext()) {
                if (it.next().packageName in blockedPackages) it.remove()
            }
        }
    }

    private fun clearContextLocked() {
        activePackage = ""
        activeScreen = ""
        activeAppLabel = ""
        activeSourceUrl = ""
        lastSelection = ""
        lastSelectionPackage = ""
        lastSelectionAtMs = 0L
        lastContextCommitTs = 0L
        lastClipboardText = ""
        lastElementText = ""
        recent.clear()
        pendingSuggestion = null
        lastExecution = null
        dismissedCooldowns.clear()
    }

    fun pauseForLiveRecording() {
        synchronized(lock) {
            pausedForRecording = true
            stopWatcherLocked()
        }
    }

    fun resumeAfterLiveRecording() {
        synchronized(lock) {
            pausedForRecording = false
            if (enabled) ensureWatcherLocked()
        }
    }

    fun shutdown() {
        synchronized(lock) {
            stopWatcherLocked()
        }
    }

    fun status(): JSONObject {
        val now = clockMs()
        val records = listShortcuts()
        return synchronized(lock) {
            expireSuggestionLocked(now)
            val matched = matchShortcutsLocked(records, activePackage, activeScreen)
            val matchedArr = JSONArray()
            for (rec in matched) {
                val sk = rec.definition.sidekick
                matchedArr.put(
                    JSONObject()
                        .put("shortcutId", rec.shortcutId)
                        .put("revision", rec.revision)
                        .put("title", rec.definition.title)
                        .put("shortLabel", sk?.shortLabel?.takeIf { it.isNotEmpty() } ?: rec.definition.title.take(16))
                        .put("icon", sk?.icon ?: inferDefaultIcon(rec.definition))
                        .put("hasSidekickConfig", sk != null),
                )
            }
            val recentArr = JSONArray()
            for (item in recent) recentArr.put(item.toJson())

            val sidekickCount = records.count { it.definition.sidekick?.enabled == true }
            JSONObject()
                .put("enabled", enabled)
                .put("watching", watcher != null && !pausedForRecording)
                .put("pausedForRecording", pausedForRecording)
                .put("activePackage", activePackage)
                .put("activeScreen", activeScreen)
                .put("activeAppLabel", activeAppLabel)
                .put("activeSourceUrl", activeSourceUrl)
                .put("lastSelection", lastSelection)
                .put("sidekickShortcutCount", sidekickCount)
                .put("matchedShortcuts", matchedArr)
                .put("pendingSuggestion", pendingSuggestion?.toJson() ?: JSONObject.NULL)
                .put("recentInteractions", recentArr)
                .put("lastExecution", lastExecution ?: JSONObject.NULL)
        }
    }

    /**
     * Ingests a live accessibility event (either from [AndroidUiAccess.LiveWatcher] or from
     * `shortcuts/sidekick/context` for authoritative CLI/test verification) and updates
     * foreground screen context, matched shortcuts, and pending suggestions.
     */
    fun onEvent(event: JSONObject): JSONObject {
        val now = event.optLong("ts", clockMs()).let { if (it > 0L) it else clockMs() }
        val type = event.optString("type").trim()
        val pkg = event.optString("packageName").trim()
        if (pkg.isEmpty() || pkg in IGNORED_PACKAGES) return status()

        val selector = event.optJSONObject("selector")
        val className = event.optString("className").ifEmpty { selector?.optString("className").orEmpty() }
        val resourceId = event.optString("resourceId").ifEmpty { selector?.optString("resourceId").orEmpty() }
        val rawScreen = event.optString("screenName").ifEmpty {
            if (type == "window" && className.isNotEmpty()) className.substringAfterLast('.') else ""
        }
        val elementText = event.optString("elementText")
            .ifEmpty { event.optString("label") }
            .ifEmpty { selector?.optString("text").orEmpty() }
            .ifEmpty { selector?.optString("contentDescription").orEmpty() }
            .trim()
        val selection = when (type) {
            "text_selected" -> event.optString("selection").ifEmpty { event.optString("text") }.trim()
            else -> event.optString("selection").trim()
        }

        val records = listShortcuts()
        var autoRunTarget: Pair<ShortcutStore.ShortcutRecord, JSONObject>? = null
        var matchedCandidate: Pair<ShortcutStore.ShortcutRecord, ShortcutDefinition.SidekickTrigger>? = null
        var interactionForEval: Interaction? = null
        var needsAppContext = false
        var minNoteTsForLookup = 0L
        var priorClipSnapshot = ""

        synchronized(lock) {
            if (!enabled) return@synchronized
            expireSuggestionLocked(now)

            val explicitAppLabel = event.optString("appLabel").trim()
            val rawSourceUrl = event.optString("sourceUrl").trim()
            val packageChanged = pkg != activePackage
            if (packageChanged) {
                activePackage = pkg
                activeAppLabel = explicitAppLabel.ifEmpty { resolveAppLabel(pkg) }
                activeScreen = rawScreen.ifEmpty { activeScreen.takeIf { !packageChanged }.orEmpty() }
                activeSourceUrl = rawSourceUrl
                pendingSuggestion = null
                if (lastSelectionPackage != pkg) {
                    lastSelection = ""
                    lastSelectionPackage = ""
                    lastContextCommitTs = 0L
                }
            } else if (explicitAppLabel.isNotEmpty()) {
                activeAppLabel = explicitAppLabel
            }
            if (rawScreen.isNotEmpty()) {
                activeScreen = rawScreen
            }
            if (rawSourceUrl.isNotEmpty()) {
                activeSourceUrl = rawSourceUrl
            }
            if (selection.isNotEmpty()) {
                lastSelection = selection
                lastSelectionPackage = pkg
                lastSelectionAtMs = now
            }
            if (elementText.isNotEmpty()) {
                lastElementText = elementText
            }

            val interaction = Interaction(
                type = type.ifEmpty { "window" },
                packageName = pkg,
                screenName = activeScreen,
                elementText = elementText,
                resourceId = resourceId,
                className = className,
                selection = selection,
                ts = now,
            )
            if (recent.size >= MAX_RECENT_INTERACTIONS) recent.removeFirst()
            recent.addLast(interaction)
            interactionForEval = interaction

            val matched = matchShortcutsLocked(records, activePackage, activeScreen)
            for (rec in matched) {
                val sk = rec.definition.sidekick ?: continue
                if (!sk.enabled) continue
                for (trig in sk.triggers) {
                    if (!matchesTrigger(trig, interaction, selector)) continue
                    matchedCandidate = rec to trig
                    // Always query fresh app context on click triggers that feed a "selection"
                    // input (when the event itself carries no selection), rather than reusing a
                    // stale cached highlight from an earlier passage.
                    needsAppContext = (trig.event == "click") && interaction.selection.isEmpty() &&
                        sk.contextInputs.values.any { it == "selection" }
                    minNoteTsForLookup = lastContextCommitTs
                    priorClipSnapshot = lastClipboardText
                    break
                }
                if (matchedCandidate != null) break
            }
        }

        // For custom-canvas apps (e.g. Moon+ Reader) whose highlight or Copy commits right after
        // the click, poll briefly outside the lock for a freshly committed highlight or clipboard update.
        var enrichedContext: JSONObject? = null
        var freshClipText = ""
        val candidate = matchedCandidate
        val evalInteraction = interactionForEval
        if (needsAppContext && candidate != null && evalInteraction != null) {
            val isCopyTrigger = evalInteraction.resourceId.contains("hb0", ignoreCase = true) ||
                evalInteraction.elementText.equals("Copy", ignoreCase = true)
            val delaysMs = longArrayOf(80L, 150L, 250L)
            for (delay in delaysMs) {
                try {
                    Thread.sleep(delay)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
                if (isCopyTrigger) {
                    val clip = runCatching { readClipboard() }.getOrDefault("").trim()
                    if (clip.isNotEmpty() && clip != priorClipSnapshot) {
                        freshClipText = clip
                        break
                    }
                }
                val ctx = runCatching {
                    resolveAppContext(pkg, evalInteraction.type, evalInteraction.ts, minNoteTsForLookup)
                }.getOrNull()
                if (ctx != null && ctx.optString("selection").trim().isNotEmpty()) {
                    enrichedContext = ctx
                    break
                }
            }
        }

        if (candidate != null && evalInteraction != null) {
            val (rec, trig) = candidate
            val sk = rec.definition.sidekick!!
            val interaction = evalInteraction
            synchronized(lock) {
                if (!enabled) return@synchronized
                val enrichedSel = enrichedContext?.optString("selection")?.trim().orEmpty()
                val enrichedScreen = enrichedContext?.optString("screenName")?.trim().orEmpty()
                val enrichedTs = enrichedContext?.optLong("ts", 0L) ?: 0L
                if (enrichedSel.isNotEmpty()) {
                    lastSelection = enrichedSel
                    lastSelectionPackage = pkg
                    lastSelectionAtMs = clockMs()
                    if (enrichedTs > lastContextCommitTs) lastContextCommitTs = enrichedTs
                } else if (freshClipText.isNotEmpty()) {
                    lastSelection = freshClipText
                    lastSelectionPackage = pkg
                    lastSelectionAtMs = clockMs()
                    lastClipboardText = freshClipText
                }
                if (enrichedScreen.isNotEmpty()) {
                    activeScreen = enrichedScreen
                }

                // For click triggers that requested fresh app context, ONLY accept a freshly
                // resolved passage from THIS interaction (never silently reuse an old 60s selection).
                val wantsSelection = sk.contextInputs.values.any { it == "selection" }
                val resolvedSelection = if (needsAppContext) {
                    enrichedSel.ifEmpty { freshClipText }
                } else {
                    effectiveSelectionLocked(clockMs())
                }
                if (trig.event == "click" && wantsSelection && resolvedSelection.isEmpty()) {
                    return@synchronized
                }

                val dedupKey = "${rec.shortcutId}:${trig.event}:${resolvedSelection.take(64)}:${interaction.resourceId.ifEmpty { interaction.elementText }.take(32)}"
                val cooldownUntil = dismissedCooldowns[dedupKey] ?: 0L
                val evalNow = clockMs()
                if (evalNow < cooldownUntil) return@synchronized
                if (pendingSuggestion?.dedupKey == dedupKey) return@synchronized

                val inputs = buildContextInputsLocked(rec.definition, interaction, resolvedSelection)
                // Security boundary: autoRun must NEVER bypass appInput confirmation; downgrade
                // appInput shortcuts to an interactive confirmation card.
                val canAutoRun = trig.autoRun && rec.definition.effect == ShortcutDefinition.Effect.READ
                if (canAutoRun) {
                    autoRunTarget = rec to inputs
                    dismissedCooldowns[dedupKey] = evalNow + DISMISS_COOLDOWN_MS
                } else {
                    val snippet = resolvedSelection.ifEmpty {
                        if (interaction.type == "click") "" else interaction.elementText
                    }.take(180)
                    pendingSuggestion = Suggestion(
                        suggestionId = UUID.randomUUID().toString(),
                        shortcutId = rec.shortcutId,
                        revision = rec.revision,
                        title = rec.definition.title,
                        icon = sk.icon,
                        prompt = trig.prompt,
                        confirmLabel = trig.confirmLabel,
                        snippet = snippet,
                        packageName = activePackage,
                        screenName = activeScreen,
                        inputs = inputs,
                        dedupKey = dedupKey,
                        createdAtMs = evalNow,
                    )
                }
            }
        }

        autoRunTarget?.let { (rec, inputs) ->
            runAndTrackExecution(rec, rec.revision, inputs, confirmedByUser = false)
        }
        return status()
    }

    @Throws(IOException::class)
    fun respond(suggestionId: String, action: String): JSONObject {
        val normalizedAction = action.trim().lowercase(Locale.US)
        if (normalizedAction !in setOf("confirm", "dismiss")) throw IOException("INVALID_ARGUMENT")
        val now = clockMs()
        val chosen: Suggestion
        synchronized(lock) {
            expireSuggestionLocked(now)
            val current = pendingSuggestion
            if (current == null || current.suggestionId != suggestionId) {
                throw IOException("SIDEKICK_SUGGESTION_EXPIRED")
            }
            chosen = current
            pendingSuggestion = null
            dismissedCooldowns[chosen.dedupKey] = now + DISMISS_COOLDOWN_MS
        }
        if (normalizedAction == "dismiss") {
            return JSONObject()
                .put("action", "dismiss")
                .put("suggestionId", suggestionId)
                .put("status", status())
        }
        val rec = listShortcuts().firstOrNull { it.shortcutId == chosen.shortcutId }
            ?: throw IOException("SHORTCUT_NOT_FOUND")
        if (rec.revision != chosen.revision) {
            throw IOException("REVISION_CHANGED")
        }
        val exec = runAndTrackExecution(rec, chosen.revision, chosen.inputs, confirmedByUser = true)
        return JSONObject()
            .put("action", "confirm")
            .put("suggestionId", suggestionId)
            .put("execution", exec)
            .put("status", status())
    }

    @Throws(IOException::class)
    fun runShortcut(shortcutId: String, explicitInputs: JSONObject?): JSONObject {
        val rec = listShortcuts().firstOrNull { it.shortcutId == shortcutId }
            ?: throw IOException("SHORTCUT_NOT_FOUND")
        val now = clockMs()
        val currentPkg = synchronized(lock) { activePackage }
        val needsManualContext = synchronized(lock) {
            rec.definition.sidekick?.contextInputs?.values?.any { it == "selection" } == true &&
                currentPkg.isNotEmpty()
        }
        val manualCtx = if (needsManualContext) {
            runCatching { resolveAppContext(currentPkg, "manual", now, 0L) }.getOrNull()
        } else null
        val inputs = synchronized(lock) {
            val manualSel = manualCtx?.optString("selection")?.trim().orEmpty()
            val manualScreen = manualCtx?.optString("screenName")?.trim().orEmpty()
            val manualTs = manualCtx?.optLong("ts", 0L) ?: 0L
            if (manualSel.isNotEmpty()) {
                lastSelection = manualSel
                lastSelectionPackage = currentPkg
                lastSelectionAtMs = now
                if (manualTs > lastContextCommitTs) lastContextCommitTs = manualTs
            }
            if (manualScreen.isNotEmpty()) {
                activeScreen = manualScreen
            }
            val base = buildContextInputsLocked(
                rec.definition,
                recent.lastOrNull() ?: Interaction("manual", activePackage, activeScreen, lastElementText, "", "", lastSelection, now),
                effectiveSelectionLocked(now),
            )
            if (explicitInputs != null) {
                val ks = explicitInputs.keys()
                while (ks.hasNext()) {
                    val k = ks.next()
                    base.put(k, explicitInputs.get(k))
                }
            }
            base
        }
        val exec = runAndTrackExecution(rec, rec.revision, inputs, confirmedByUser = true)
        return JSONObject()
            .put("execution", exec)
            .put("status", status())
    }

    private fun runAndTrackExecution(
        rec: ShortcutStore.ShortcutRecord,
        expectedRevision: Int,
        inputs: JSONObject,
        confirmedByUser: Boolean,
    ): JSONObject {
        val now = clockMs()
        synchronized(lock) {
            lastExecution = JSONObject()
                .put("shortcutId", rec.shortcutId)
                .put("title", rec.definition.title)
                .put("status", "running")
                .put("startedAtMs", now)
        }
        return try {
            val runReceipt = executeShortcut(rec, expectedRevision, inputs, confirmedByUser)
            val statusStr = runReceipt.optString("status", "succeeded")
            val isTerminal = statusStr in ShortcutStore.TERMINAL_STATUSES
            val done = JSONObject()
                .put("shortcutId", rec.shortcutId)
                .put("title", rec.definition.title)
                .put("status", statusStr)
                .put("runId", runReceipt.optString("runId"))
                .put("outputs", runReceipt.optJSONObject("outputs") ?: JSONObject())
            if (isTerminal) {
                done.put("completedAtMs", clockMs())
            } else {
                done.put("startedAtMs", now)
            }
            synchronized(lock) { lastExecution = done }
            done
        } catch (failure: Exception) {
            val failed = JSONObject()
                .put("shortcutId", rec.shortcutId)
                .put("title", rec.definition.title)
                .put("status", "failed")
                .put("error", ShortcutEngine.normalizeErrorCode(failure))
                .put("completedAtMs", clockMs())
            synchronized(lock) { lastExecution = failed }
            failed
        }
    }

    private fun matchShortcutsLocked(
        records: List<ShortcutStore.ShortcutRecord>,
        pkg: String,
        screen: String,
    ): List<ShortcutStore.ShortcutRecord> {
        if (pkg.isEmpty()) return emptyList()
        val explicit = ArrayList<ShortcutStore.ShortcutRecord>()
        val general = ArrayList<ShortcutStore.ShortcutRecord>()
        for (rec in records) {
            val def = rec.definition
            val sk = def.sidekick
            if (sk != null) {
                if (!sk.enabled) continue
                val pkgMatches = pkg == def.packageName || pkg in sk.packages
                if (!pkgMatches) continue
                if (sk.screens.isNotEmpty() && screen.isNotEmpty()) {
                    val screenOk = sk.screens.any { screen.contains(it, ignoreCase = true) }
                    if (!screenOk) continue
                }
                explicit.add(rec)
            } else if (def.packageName == pkg) {
                general.add(rec)
            }
        }
        return explicit + general
    }

    private fun matchesTrigger(
        trig: ShortcutDefinition.SidekickTrigger,
        ev: Interaction,
        selector: JSONObject?,
    ): Boolean {
        val eventOk = when (trig.event) {
            "text_selected" -> ev.type == "text_selected" && ev.selection.length >= trig.minLength
            "click" -> ev.type == "click" || ev.type == "long_click"
            "text_changed" -> ev.type == "text" && ev.elementText.length >= trig.minLength
            "screen_enter" -> ev.type == "window"
            "content_match" -> ev.selection.isNotEmpty() || ev.elementText.isNotEmpty()
            else -> false
        }
        if (!eventOk) return false

        if (trig.textContains != null) {
            val hay = "${ev.selection} ${ev.elementText} ${ev.screenName}"
            if (!hay.contains(trig.textContains, ignoreCase = true)) return false
        }
        val sel = trig.selector
        if (sel != null) {
            val pred = sel.predicate
            if (pred.resourceId != null) {
                val rid = ev.resourceId.ifEmpty { selector?.optString("resourceId").orEmpty() }
                if (!rid.contains(pred.resourceId, ignoreCase = true)) return false
            }
            if (pred.className != null) {
                val cls = ev.className.ifEmpty { selector?.optString("className").orEmpty() }
                if (!cls.contains(pred.className, ignoreCase = true)) return false
            }
            if (pred.text != null) {
                val txt = ev.elementText.ifEmpty { selector?.optString("text").orEmpty() }
                if (!txt.contains(pred.text, ignoreCase = true)) return false
            }
            if (pred.contentDescription != null) {
                val desc = selector?.optString("contentDescription").orEmpty().ifEmpty { ev.elementText }
                if (!desc.contains(pred.contentDescription, ignoreCase = true)) return false
            }
        }
        return true
    }

    private fun effectiveSelectionLocked(now: Long): String {
        if (lastSelection.isNotEmpty() && lastSelectionPackage == activePackage && now - lastSelectionAtMs < 60_000L) {
            return lastSelection
        }
        return ""
    }

    private fun buildContextInputsLocked(
        def: ShortcutDefinition,
        ev: Interaction,
        resolvedSelection: String,
    ): JSONObject {
        val inputs = JSONObject()
        val mapping = def.sidekick?.contextInputs.orEmpty()
        for ((inputName, source) in mapping) {
            if (!def.inputs.containsKey(inputName)) continue
            val value = when (source) {
                "selection" -> resolvedSelection
                    .ifEmpty { runCatching { readClipboard() }.getOrDefault("").trim() }
                    .ifEmpty { if (ev.type == "click" || ev.type == "long_click") "" else ev.elementText }
                "elementText" -> ev.elementText
                "screenName" -> activeScreen
                "packageName" -> activePackage
                "sourceUrl" -> activeSourceUrl
                "clipboard" -> runCatching { readClipboard() }.getOrDefault("")
                "treeSummary" -> buildTreeSummaryLocked()
                else -> ""
            }
            if (value.isNotEmpty()) inputs.put(inputName, value.take(ShortcutDefinition.MAX_INPUT_VALUE_CODE_POINTS))
        }
        // Apply defaults for any declared inputs not filled by context mapping.
        for ((name, spec) in def.inputs) {
            if (!inputs.has(name) && spec.defaultValue != null) {
                inputs.put(name, spec.defaultValue)
            }
        }
        return inputs
    }

    private fun buildTreeSummaryLocked(): String = buildString {
        append("app=").append(activeAppLabel.ifEmpty { activePackage })
        if (activeScreen.isNotEmpty()) append(" screen=").append(activeScreen)
        if (lastSelection.isNotEmpty()) append(" selection=").append(lastSelection.take(240))
    }

    private fun expireSuggestionLocked(now: Long) {
        val cur = pendingSuggestion ?: return
        if (now - cur.createdAtMs > SUGGESTION_TTL_MS) {
            pendingSuggestion = null
        }
    }

    private fun ensureWatcherLocked() {
        if (watcher != null) return
        runCatching {
            watcher = startLiveWatch { ev ->
                runCatching { onEvent(ev) }
            }
        }
    }

    private fun stopWatcherLocked() {
        watcher?.let { w -> runCatching { w.close() } }
        watcher = null
    }

    private fun inferDefaultIcon(def: ShortcutDefinition): String {
        val lower = def.title.lowercase(Locale.US)
        return when {
            lower.contains("note") || lower.contains("notebook") || lower.contains("highlight") || lower.contains("save") -> "bookmark"
            lower.contains("translate") -> "translate"
            lower.contains("search") || lower.contains("find") -> "search"
            lower.contains("copy") || lower.contains("clip") -> "copy"
            lower.contains("share") -> "share"
            lower.contains("chat") || lower.contains("ask") -> "chat"
            else -> "sparkles"
        }
    }

    private fun readPersistedEnabled(): Boolean {
        if (!stateFile.isFile) return false
        return runCatching {
            JSONObject(stateFile.readText(StandardCharsets.UTF_8)).optBoolean("enabled", false)
        }.getOrDefault(false)
    }

    private fun persistEnabled(value: Boolean) {
        runCatching {
            stateFile.parentFile?.mkdirs()
            val tmp = File(stateFile.parentFile, "${stateFile.name}.tmp")
            FileOutputStream(tmp).use { out ->
                out.write(JSONObject().put("enabled", value).put("updatedAtMs", clockMs()).toString().toByteArray(StandardCharsets.UTF_8))
                out.fd.sync()
            }
            tmp.setReadable(false, false)
            tmp.setReadable(true, true)
            tmp.setWritable(false, false)
            tmp.setWritable(true, true)
            tmp.renameTo(stateFile)
        }
    }
}
