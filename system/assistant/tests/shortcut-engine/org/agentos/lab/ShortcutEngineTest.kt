package org.agentos.lab

import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

/**
 * Comprehensive host-JVM verification suite for Shortcut Engine, Action Recorder broker contract,
 * deterministic selector matcher, transactional store, crash recovery, model-tool parity, and
 * DedicatedScreens standalone ledger isolation.
 */
object ShortcutEngineTest {
    private var passed = 0

    @JvmStatic
    fun main(args: Array<String>) {
        testStrictJsonAndSchemaValidation()
        testSelectorMatchingAndDerivation()
        testPointerHitTesting()
        testStoreTransactionsIdempotencyAndZeroLeakage()
        testTerminalCleanupLifecycle()
        testWalletStandaloneReadUpdateAndLayoutInvariance()
        testClickWaitReadAndAppInputConfirmation()
        testCancelBeforeDispatchAndUncertainOutcome()
        testBrokerRestartRecoveryZeroReplay()
        testProtectedWindowAndSignInGuard()
        testRecordingLifecycleTokensExploreAndRepair()
        testModelToolsAndAccessRevocation()
        testDedicatedScreensStandaloneLedgerIsolation()
        testHeadingSelectorAndLiveSkippedReporting()
        testControlFlowTransformsLoopsAndSubroutines()
        testMultiAppSwitchAndCrossAppPiping()
        testSelfHealingFallbacksAndApplyHeal()
        testSystemAiMemoryNotifyTemplatesCompileAndExportImport()
        testAutonomousTriggersAndSafetyGates()
        testResilienceParallelKvHttpClipboardMediaTypedInputsAndTrace()
        testStoreRecoveryAndSizeLimits()
        testFlowSafetyGuards()
        testCompileGoalReportsAiFailure()
        testVaultPlaceholdersOnlyFromTemplate()
        testVaultScrubberAndDisplayParsing()
        testHttpDestinationAddresses()
        testSidekickAutoRun()
        testAiSidekickMoonReaderToNotebook()
        testAiSidekickSelectionQuickActions()
        runTest("Sidekick layouts, actions, delivery, screenshot isolation, post controls and sensitive contexts") {
            val env = FakeEnv()
            env.aiResponder = { "Translated" }
            val focus = SidekickTest.Focus()
            val live = object : ShortcutEngine.Environment by env {
                override val uiBackend = object : AndroidUiAccess.Backend by env.uiBackend {
                    override fun startLiveWatch(onEvent: (JSONObject) -> Unit) = object : AndroidUiAccess.LiveWatcher {
                        init { focus.emit = onEvent }
                        override fun safeSidekickFocus(expectedPackage: String, deadlineNanos: Long) = focus.check(expectedPackage)

                        override fun inspect(expectedPackage: String, deadlineNanos: Long): AndroidUiAccess.SnapshotResult {
                            val sample = walletSnapshot()
                            val safe = sample.nodes.first { !it.text.isNullOrBlank() && !it.editable }
                            val snap = sample.copy(packageName = expectedPackage,
                                nodes = listOf(safe.copy(text = "Visible article"),
                                    safe.copy(id = 100, text = "private input", editable = true),
                                    safe.copy(id = 101, text = "editable child", supportsSetText = true)))
                            return AndroidUiAccess.SnapshotResult(snapshotToInspectJson(snap), snap)
                        }

                        override fun close() {}
                    }
                }
            }
            SidekickTest(live, env.nowMs, focus).verify()
        }
        println("ALL $passed SHORTCUT ENGINE TESTS PASSED")
    }

    private fun check(condition: Boolean, message: String) {
        if (!condition) throw AssertionError("FAIL: $message")
    }

    private fun expectCode(expectedCode: String, block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected $expectedCode but succeeded")
        } catch (ex: IOException) {
            val code = ShortcutEngine.normalizeErrorCode(ex)
            check(code == expectedCode, "Expected error $expectedCode but got $code (${ex.message})")
        }
    }

    private fun runTest(name: String, body: () -> Unit) {
        body()
        passed++
        println("  [PASS] $name")
    }

    // ---- Helper builders ----

    private fun walletDefinition(
        title: String = "Check balance",
        appId: String = "org.taku.walletfixture/.MainActivity",
    ): JSONObject = JSONObject()
        .put("schema", "taku.shortcut/1")
        .put("title", title)
        .put("appId", appId)
        .put("inputs", JSONObject())
        .put(
            "steps",
            JSONArray()
                .put(JSONObject().put("id", "open").put("op", "launch"))
                .put(
                    JSONObject()
                        .put("id", "overview")
                        .put("op", "waitFor")
                        .put("selector", JSONObject().put("resourceId", "org.taku.walletfixture:id/account_overview"))
                        .put(
                            "stopIf",
                            JSONArray().put(
                                JSONObject()
                                    .put("selector", JSONObject().put("resourceId", "org.taku.walletfixture:id/sign_in"))
                                    .put("code", "SIGN_IN_REQUIRED"),
                            ),
                        )
                        .put("timeoutMs", 2000),
                )
                .put(
                    JSONObject()
                        .put("id", "balance")
                        .put("op", "read")
                        .put(
                            "selector",
                            JSONObject()
                                .put("resourceId", "org.taku.walletfixture:id/available_balance")
                                .put("ancestor", JSONObject().put("resourceId", "org.taku.walletfixture:id/account_overview")),
                        )
                        .put("field", "text")
                        .put("output", "balance")
                        .put("timeoutMs", 2000),
                ),
        )

    private fun walletSnapshot(
        balance: String = "$126.40",
        signInRequired: Boolean = false,
        shifted: Boolean = false,
        duplicateBalance: Boolean = false,
        truncated: Boolean = false,
        windowId: Int = 42,
        capturedAtMs: Long = 1796313600000L,
    ): ShortcutMatcher.Snapshot {
        val nodes = ArrayList<ShortcutMatcher.UiNode>()
        nodes.add(
            ShortcutMatcher.UiNode(
                id = 1,
                parentId = null,
                className = "android.widget.LinearLayout",
                resourceId = "org.taku.walletfixture:id/account_overview",
                text = null,
                contentDescription = null,
                bounds = ShortcutMatcher.Bounds(0, 0, 720, 1280),
                enabled = true,
                clickable = false,
                editable = false,
                focused = false,
                scrollable = false,
                selected = false,
                checkable = false,
                checked = null,
            ),
        )
        if (signInRequired) {
            nodes.add(
                ShortcutMatcher.UiNode(
                    id = 2,
                    parentId = 1,
                    className = "android.widget.TextView",
                    resourceId = "org.taku.walletfixture:id/sign_in",
                    text = "Sign in to continue",
                    contentDescription = null,
                    bounds = ShortcutMatcher.Bounds(40, 200, 680, 280),
                    enabled = true,
                    clickable = false,
                    editable = false,
                    focused = false,
                    scrollable = false,
                    selected = false,
                    checkable = false,
                    checked = null,
                ),
            )
        } else {
            val containerParent = if (shifted) {
                nodes.add(
                    ShortcutMatcher.UiNode(
                        id = 10,
                        parentId = 1,
                        className = "android.widget.FrameLayout",
                        resourceId = "org.taku.walletfixture:id/bottom_card",
                        text = null,
                        contentDescription = null,
                        bounds = ShortcutMatcher.Bounds(20, 900, 700, 1200),
                        enabled = true,
                        clickable = false,
                        editable = false,
                        focused = false,
                        scrollable = false,
                        selected = false,
                        checkable = false,
                        checked = null,
                    ),
                )
                10
            } else 1

            nodes.add(
                ShortcutMatcher.UiNode(
                    id = 2,
                    parentId = containerParent,
                    className = "android.widget.TextView",
                    resourceId = "org.taku.walletfixture:id/available_balance",
                    text = balance,
                    contentDescription = null,
                    bounds = if (shifted) ShortcutMatcher.Bounds(300, 980, 660, 1100) else ShortcutMatcher.Bounds(48, 120, 420, 220),
                    enabled = true,
                    clickable = false,
                    editable = false,
                    focused = false,
                    scrollable = false,
                    selected = false,
                    checkable = false,
                    checked = null,
                ),
            )
            if (duplicateBalance) {
                nodes.add(
                    ShortcutMatcher.UiNode(
                        id = 3,
                        parentId = 1,
                        className = "android.widget.TextView",
                        resourceId = "org.taku.walletfixture:id/available_balance",
                        text = "$999.00",
                        contentDescription = null,
                        bounds = ShortcutMatcher.Bounds(48, 240, 420, 320),
                        enabled = true,
                        clickable = false,
                        editable = false,
                        focused = false,
                        scrollable = false,
                        selected = false,
                        checkable = false,
                        checked = null,
                    ),
                )
            }
            nodes.add(
                ShortcutMatcher.UiNode(
                    id = 4,
                    parentId = 1,
                    className = "android.widget.Button",
                    resourceId = "org.taku.walletfixture:id/refresh_balance",
                    text = "Refresh balance",
                    contentDescription = "Refresh account balance",
                    bounds = ShortcutMatcher.Bounds(48, 360, 420, 460),
                    enabled = true,
                    clickable = true,
                    editable = false,
                    focused = false,
                    scrollable = false,
                    selected = false,
                    checkable = false,
                    checked = null,
                ),
            )
            nodes.add(
                ShortcutMatcher.UiNode(
                    id = 5,
                    parentId = 1,
                    className = "android.widget.EditText",
                    resourceId = "org.taku.walletfixture:id/memo_input",
                    text = null, // editable values excluded from snapshots
                    contentDescription = null,
                    bounds = ShortcutMatcher.Bounds(48, 500, 672, 600),
                    enabled = true,
                    clickable = true,
                    editable = true,
                    focused = false,
                    scrollable = false,
                    selected = false,
                    checkable = false,
                    checked = null,
                ),
            )
            nodes.add(
                ShortcutMatcher.UiNode(
                    id = 6,
                    parentId = 1,
                    className = "android.widget.ScrollView",
                    resourceId = "org.taku.walletfixture:id/account_scroll",
                    text = null,
                    contentDescription = null,
                    bounds = ShortcutMatcher.Bounds(0, 0, 720, 1280),
                    enabled = true,
                    clickable = false,
                    editable = false,
                    focused = false,
                    scrollable = true,
                    selected = false,
                    checkable = false,
                    checked = null,
                ),
            )
        }
        return ShortcutMatcher.Snapshot(windowId, "org.taku.walletfixture", capturedAtMs, nodes, truncated)
    }

    private fun snapshotToInspectJson(snap: ShortcutMatcher.Snapshot): JSONObject {
        val arr = JSONArray()
        for (n in snap.nodes) arr.put(n.toInspectJson())
        return JSONObject()
            .put("schema", "taku.ui-inspect/1")
            .put("screen", JSONObject().put("displayId", 9))
            .put("window", JSONObject().put("id", snap.windowId).put("packageName", snap.packageName))
            .put("capturedAtMs", snap.capturedAtMs)
            .put("nodes", arr)
            .put("truncated", snap.truncated)
    }

    private class FakeEnv(
        val nowMs: AtomicLong = AtomicLong(1_796_313_600_000L),
        val nowNs: AtomicLong = AtomicLong(10_000_000_000L),
        var ownerUnlocked: Boolean = true,
        var launchError: String? = null,
        var snapshotProvider: (AndroidUiAccess.Target) -> ShortcutMatcher.Snapshot = { walletSnapshot() },
        var snapshotError: String? = null,
        var actHandler: ((AndroidUiAccess.Target, ShortcutDefinition.Step, String?, (Int, Int) -> Boolean) -> AndroidUiAccess.ActResult)? = null,
    ) : ShortcutEngine.Environment {
        val launchedLeases = ArrayList<String>()
        val releasedLeases = ArrayList<String>()
        val reconciledHosts = ArrayList<String>()
        val revokedShortcuts = ArrayList<String>()
        val exploreGestures = ArrayList<JSONObject>()
        val notifications = ArrayList<Pair<String, String>>()
        val settingsMap = LinkedHashMap<String, String>()
        val mediaActions = ArrayList<String>()
        var clipboardText: String = "initial clip"
        var httpResponder: ((String, String, Map<String, String>, String?) -> JSONObject)? = null
        var vaultResolver: ((String, String, String) -> PhoneVault.ResolvedHttpSecret)? = null
        var deviceEnv: JSONObject = JSONObject().put("batteryLevel", 100).put("charging", false).put("wifiConnected", true).put("hour", 10).put("minute", 0).put("dayOfWeek", "Mon").put("dayOfWeekNum", 1)
        var aiResponder: ((String) -> String?)? = null
        var memoryResult: JSONObject = JSONObject().put("count", 1).put("items", JSONArray().put(JSONObject().put("title", "Flight note"))).put("summary", "- Flight note")
        val actionCount = AtomicInteger(0)
        var lastSetTextValue: String? = null
        var releaseShouldFail = false
        var beforeRelease: (() -> Unit)? = null
        override var pollIntervalMs: Long = 5L
        override var recordingIdleMs: Long = 600_000L
        override var selectionTokenTtlMs: Long = 15_000L
        override var runDeadlineMs: Long = 45_000L
        override val clockMs: () -> Long = { nowMs.get() }
        override val nanoTime: () -> Long = { nowNs.get() }

        override fun requireOwnerUnlocked(deadlineNanos: Long) {
            if (!ownerUnlocked) throw IOException("USER_LOCKED")
        }

        override fun requireLaunchableApp(packageName: String, normalizedComponent: String): ShortcutEngine.AppMetadata =
            ShortcutEngine.AppMetadata(label = "Wallet Fixture", launchComponent = normalizedComponent)

        override fun launchStandalone(
            subjectId: String,
            subjectKind: DedicatedScreens.SubjectKind,
            packageName: String,
            normalizedComponent: String,
            label: String,
        ): DedicatedScreens.StandaloneLease {
            launchError?.let { throw IOException(it) }
            launchedLeases.add(packageName)
            return DedicatedScreens.StandaloneLease(
                subjectId,
                subjectKind,
                "task-0123456789abcdef0123",
                UUID.randomUUID().toString(),
                UUID.randomUUID().toString(),
                9,
                0,
                1L,
                1L,
                "taku-mirror-task-0123456789abcdef0123",
            )
        }

        override fun releaseStandalone(
            subjectId: String,
            screenKey: String,
            generation: String,
            allocationId: String,
        ): Boolean {
            beforeRelease?.invoke()
            releasedLeases.add("$subjectId:$screenKey:$allocationId")
            return !releaseShouldFail
        }

        override fun checkStandaloneLease(
            lease: DedicatedScreens.StandaloneLease,
            expectedPackage: String,
            deadlineNanos: Long,
        ) {
            if (!ownerUnlocked) throw IOException("USER_LOCKED")
        }

        override fun <T> withStandaloneInput(
            lease: DedicatedScreens.StandaloneLease,
            expectedPackage: String,
            deadlineNanos: Long,
            block: () -> T,
        ): T = block()

        override fun sendExploreInput(
            lease: DedicatedScreens.StandaloneLease,
            expectedPackage: String,
            input: JSONObject,
            deadlineNanos: Long,
        ) {
            exploreGestures.add(input)
        }

        override fun <T> withTurnShortcut(
            threadId: String,
            turnId: String,
            expectedPackage: String,
            appInput: Boolean,
            deadlineNanos: Long,
            block: (DedicatedScreens.InspectionLease, () -> Unit) -> T,
        ): T {
            val lease = DedicatedScreens.InspectionLease(
                threadId,
                turnId,
                "task-aaaaaaaaaaaaaaaaaaaa",
                UUID.randomUUID().toString(),
                UUID.randomUUID().toString(),
                12,
                0,
                3L,
                1L,
            )
            return block(lease) {}
        }

        override fun reconcileAbandonedHost(screenKey: String, generation: String): Boolean {
            reconciledHosts.add("$screenKey:$generation")
            return true
        }

        override fun onModelAccessRevoked(shortcutId: String) {
            revokedShortcuts.add(shortcutId)
        }

        override fun readDeviceEnv(deadlineNanos: Long): JSONObject = JSONObject(deviceEnv.toString())

        override fun readSetting(namespace: String, key: String, deadlineNanos: Long): String? =
            settingsMap["$namespace/$key"]

        override fun writeSetting(namespace: String, key: String, value: String, deadlineNanos: Long): Boolean {
            settingsMap["$namespace/$key"] = value
            return true
        }

        override fun searchMemory(query: String, limit: Int, deadlineNanos: Long): JSONObject =
            JSONObject(memoryResult.toString())

        override fun runSystemAi(prompt: String, timeoutMs: Int, deadlineNanos: Long): String? =
            aiResponder?.invoke(prompt)

        override fun postNotification(title: String, body: String, channel: String, deadlineNanos: Long): Boolean {
            notifications.add(title to body)
            return true
        }

        val savedNotes = mutableListOf<JSONObject>()
        var sidekickContextProvider: ((String, String, Long, Long) -> JSONObject?)? = null

        override fun resolveSidekickContext(
            packageName: String,
            eventType: String,
            eventTsMs: Long,
            minNoteTsMs: Long,
        ): JSONObject? = sidekickContextProvider?.invoke(packageName, eventType, eventTsMs, minNoteTsMs)

        override fun saveNotebookNote(
            title: String,
            body: String,
            category: String,
            sourcePackage: String,
            sourceLabel: String,
            sourceUrl: String,
            deadlineNanos: Long,
        ): JSONObject {
            val entry = JSONObject()
                .put("id", "nb_${savedNotes.size + 1}")
                .put("title", title)
                .put("body", body)
                .put("category", category.ifBlank { "Reading" })
                .put("sourcePackage", sourcePackage)
                .put("sourceLabel", sourceLabel)
                .put("sourceUrl", sourceUrl)
            savedNotes.add(entry)
            return entry
        }

        var clipboardError: String? = null

        override fun readClipboard(deadlineNanos: Long): String {
            clipboardError?.let { throw IOException(it) }
            return clipboardText
        }

        override fun writeClipboard(text: String, deadlineNanos: Long): Boolean {
            clipboardText = text
            return true
        }

        override fun sendMediaControl(action: String, deadlineNanos: Long): Boolean {
            mediaActions.add(action)
            return true
        }

        override fun httpFetch(
            method: String,
            url: String,
            headers: Map<String, String>,
            body: String?,
            timeoutMs: Int,
            deadlineNanos: Long,
        ): JSONObject = httpResponder?.invoke(method, url, headers, body) ?: throw IOException("HTTP_FAILED")

        override fun resolveVaultHttpSecret(url: String, vaultId: String, field: String): PhoneVault.ResolvedHttpSecret =
            vaultResolver?.invoke(url, vaultId, field) ?: throw IOException("VAULT_UNAVAILABLE")

        override val uiBackend: AndroidUiAccess.Backend = object : AndroidUiAccess.Backend {
            override fun snapshot(
                target: AndroidUiAccess.Target,
                deadlineNanos: Long,
                includeActions: Boolean,
            ): AndroidUiAccess.SnapshotResult {
                snapshotError?.let { throw IOException(it) }
                val snap = snapshotProvider(target)
                return AndroidUiAccess.SnapshotResult(snapshotToInspectJson(snap), snap)
            }

            override fun act(
                target: AndroidUiAccess.Target,
                step: ShortcutDefinition.Step,
                inputValue: String?,
                deadlineNanos: Long,
                beforeCommit: (Int, Int) -> Boolean,
            ): AndroidUiAccess.ActResult {
                actHandler?.let { return it(target, step, inputValue, beforeCommit) }
                snapshotError?.let { return AndroidUiAccess.ActResult.Failed(it) }
                val snap = snapshotProvider(target)
                return when (val eval = ShortcutMatcher.evaluateStep(snap, step)) {
                    is ShortcutMatcher.StepEvaluation.Pending -> AndroidUiAccess.ActResult.Pending(eval.timeoutCode)
                    is ShortcutMatcher.StepEvaluation.Failed -> AndroidUiAccess.ActResult.Failed(eval.code)
                    is ShortcutMatcher.StepEvaluation.Matched -> {
                        if (!beforeCommit(snap.windowId, eval.node.id)) {
                            return AndroidUiAccess.ActResult.Failed("SCREEN_CHANGED")
                        }
                        actionCount.incrementAndGet()
                        if (step is ShortcutDefinition.Step.SetText) lastSetTextValue = inputValue
                        AndroidUiAccess.ActResult.Acknowledged(snap.windowId, eval.node.id)
                    }
                }
            }
        }
    }

    private fun awaitTerminal(engine: ShortcutEngine, runId: String, includeOutputs: Boolean = true, waitForCleanup: Boolean = true): JSONObject {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            val st = engine.dispatch("shortcuts/runStatus", JSONObject().put("runId", runId).put("includeOutputs", includeOutputs))
            // A terminal execution receipt is published before the finally block releases its lease.
            // Cleanup failure is also settled: callers must still assert the expected outcome.
            if (st.getString("status") in ShortcutStore.TERMINAL_STATUSES &&
                (!waitForCleanup || st.getString("cleanupState") != ShortcutStore.CLEANUP_PENDING)) return st
            Thread.sleep(10)
        }
        throw AssertionError("Run $runId did not finish in time")
    }

    // ---- Suite 1: Strict JSON & Schema Validation ----

    private fun testStrictJsonAndSchemaValidation() = runTest("Strict JSON & taku.shortcut/1 schema validation") {
        // Duplicate JSON keys rejected at root and nested levels
        expectCode("INVALID_ARGUMENT") { ShortcutJson.parseObjectStrict("""{"a":1,"a":2}""") }
        expectCode("INVALID_ARGUMENT") { ShortcutJson.parseObjectStrict("""{"outer":{"x":1,"x":2}}""") }
        expectCode("INVALID_ARGUMENT") { ShortcutJson.parseObjectStrict("""{"a":1} trailing""") }

        // Valid wallet definition parses & derives effect = read
        val valid = ShortcutDefinition.parseAndValidate(walletDefinition().toString())
        check(valid.effect == ShortcutDefinition.Effect.READ, "Wallet read shortcut must derive effect=read")
        check(valid.outputNames == listOf("balance"), "Output name should be balance")

        // taku.shortcut/1 is the only protocol: definitions saved before the flow ops were added
        // still validate unchanged, at the original limits (8 stopIf guards, 512-code-point
        // predicates, 400-character appId), and survive a portable round trip.
        val activity = "/.MainActivity"
        val longPkg = "org.taku." + "a".repeat(400 - "org.taku.".length - activity.length)
        val original = walletDefinition(appId = longPkg + activity)
        val guards = JSONArray()
        repeat(8) { i ->
            guards.put(
                JSONObject()
                    .put("selector", JSONObject().put("text", "g$i".padEnd(512, 'x')))
                    .put("code", "UNEXPECTED_PAGE"),
            )
        }
        original.getJSONArray("steps").getJSONObject(1).put("stopIf", guards)
        check(original.getString("appId").length == 400, "Fixture appId must hit the 400-character limit")
        val parsedOriginal = ShortcutDefinition.fromJson(original)
        check(parsedOriginal.schema == "taku.shortcut/1", "Schema must stay taku.shortcut/1")
        check(parsedOriginal.steps[1].stepStopIf().size == 8, "All 8 stopIf guards must be kept")
        val roundTripped = ShortcutDefinition.fromJson(parsedOriginal.toPortableJson())
        check(
            roundTripped.toPortableJson().toString() == parsedOriginal.toPortableJson().toString(),
            "Portable JSON must round-trip",
        )
        expectCode("INVALID_ARGUMENT") {
            val tooMany = JSONObject(original.toString())
            tooMany.getJSONArray("steps").getJSONObject(1).getJSONArray("stopIf").put(guards.getJSONObject(0))
            ShortcutDefinition.fromJson(tooMany)
        }

        // Any other schema string is rejected
        expectCode("INVALID_ARGUMENT") {
            ShortcutDefinition.fromJson(walletDefinition().put("schema", "taku.shortcut/2"))
        }
        expectCode("INVALID_ARGUMENT") {
            ShortcutDefinition.fromJson(walletDefinition().put("schema", "taku.shortcut/99"))
        }
        // Unknown root field rejected
        expectCode("INVALID_ARGUMENT") {
            ShortcutDefinition.fromJson(walletDefinition().put("extraGrant", true))
        }
        // Launch not first / duplicated rejected
        expectCode("INVALID_ARGUMENT") {
            val bad = walletDefinition()
            bad.getJSONArray("steps").put(JSONObject().put("id", "launch2").put("op", "launch"))
            ShortcutDefinition.fromJson(bad)
        }
        // Timeout bounds (100..10000)
        expectCode("INVALID_ARGUMENT") {
            val bad = walletDefinition()
            bad.getJSONArray("steps").getJSONObject(1).put("timeoutMs", 99)
            ShortcutDefinition.fromJson(bad)
        }
        expectCode("INVALID_ARGUMENT") {
            val bad = walletDefinition()
            bad.getJSONArray("steps").getJSONObject(1).put("timeoutMs", 10001)
            ShortcutDefinition.fromJson(bad)
        }
        // Undeclared input reference in setText rejected
        expectCode("INVALID_ARGUMENT") {
            val bad = walletDefinition()
            bad.getJSONArray("steps").put(
                JSONObject()
                    .put("id", "type_memo")
                    .put("op", "setText")
                    .put("selector", JSONObject().put("resourceId", "org.taku.walletfixture:id/memo_input"))
                    .put("input", "undeclared")
                    .put("timeoutMs", 1000),
            )
            ShortcutDefinition.fromJson(bad)
        }
        // Unicode code points (emoji = 1 code point, 2 UTF-16 chars)
        val emoji80 = "\uD83D\uDE80".repeat(80)
        val emoji81 = "\uD83D\uDE80".repeat(81)
        ShortcutDefinition.fromJson(walletDefinition(title = emoji80))
        expectCode("INVALID_ARGUMENT") { ShortcutDefinition.fromJson(walletDefinition(title = emoji81)) }

        // Effect becomes appInput when click/scroll/setText present
        val withClick = walletDefinition()
        withClick.getJSONArray("steps").put(
            JSONObject()
                .put("id", "tap_refresh")
                .put("op", "click")
                .put("selector", JSONObject().put("resourceId", "org.taku.walletfixture:id/refresh_balance"))
                .put("timeoutMs", 1000),
        )
        check(ShortcutDefinition.fromJson(withClick).effect == ShortcutDefinition.Effect.APP_INPUT, "Click must derive appInput")

        // > 32 KiB definition rejected
        val huge = walletDefinition(title = "x").put("padding", "a".repeat(33 * 1024))
        expectCode("INVALID_ARGUMENT") { ShortcutDefinition.parseAndValidate(huge.toString()) }
    }

    // ---- Suite 2: Selector Matching & Derivation ----

    private fun testSelectorMatchingAndDerivation() = runTest("Deterministic selector matching, guards, and derivation") {
        val def = ShortcutDefinition.fromJson(walletDefinition())
        val readStep = def.steps[2]
        val waitStep = def.steps[1]

        // Truncated snapshot always fails SNAPSHOT_INCOMPLETE
        val truncEval = ShortcutMatcher.evaluateStep(walletSnapshot(truncated = true), waitStep)
        check(truncEval == ShortcutMatcher.StepEvaluation.Failed("SNAPSHOT_INCOMPLETE"), "Truncated must fail SNAPSHOT_INCOMPLETE")

        // stopIf fires BEFORE evaluating target
        val guardEval = ShortcutMatcher.evaluateStep(walletSnapshot(signInRequired = true), waitStep)
        check(guardEval == ShortcutMatcher.StepEvaluation.Failed("SIGN_IN_REQUIRED"), "Sign-in guard must fire")

        // Multiple matches -> TARGET_AMBIGUOUS
        val ambigEval = ShortcutMatcher.evaluateStep(walletSnapshot(duplicateBalance = true), readStep)
        check(ambigEval == ShortcutMatcher.StepEvaluation.Failed("TARGET_AMBIGUOUS"), "Duplicate match must fail TARGET_AMBIGUOUS")

        // Unique match -> returns exact value
        val okEval = ShortcutMatcher.evaluateStep(walletSnapshot(balance = "$126.40"), readStep)
        check(okEval is ShortcutMatcher.StepEvaluation.Matched && okEval.readValue == "$126.40", "Exact balance read")

        // Derivation for `read` NEVER proposes captured output `text` as selector!
        val snap = walletSnapshot(balance = "$126.40")
        val balanceNode = snap.nodeById(2)!!
        val derivedRead = ShortcutMatcher.deriveSelector(snap, balanceNode, ShortcutDefinition.ReadField.TEXT)
        check(derivedRead is ShortcutMatcher.DerivedSelector.Unique, "Balance should derive unique selector")
        val sel = (derivedRead as ShortcutMatcher.DerivedSelector.Unique).selector
        check(sel.resourceId == "org.taku.walletfixture:id/available_balance" && sel.text == null, "Read selector must prefer resourceId and never include captured text")

        // Repeated resourceId without unique ancestor -> returns Ambiguous with candidates
        val dupSnap = walletSnapshot(duplicateBalance = true)
        val dupDerived = ShortcutMatcher.deriveSelector(dupSnap, dupSnap.nodeById(2)!!, ShortcutDefinition.ReadField.TEXT)
        check(dupDerived is ShortcutMatcher.DerivedSelector.Ambiguous, "Ambiguous repeated output control must not guess")
    }

    // ---- Suite 3: Pointer Hit-Testing ----

    private fun testPointerHitTesting() = runTest("Pointer hit-testing for click and scroll controls") {
        val snap = walletSnapshot()
        val clickHit = ShortcutMatcher.hitTestClick(snap, 100, 400)
        check(clickHit is ShortcutMatcher.HitTestResult.Single && clickHit.node.id == 4, "Tap on Refresh button selects node 4")

        val scrollHit = ShortcutMatcher.hitTestScroll(snap, 100, 400, ShortcutDefinition.ScrollDirection.FORWARD)
        check(scrollHit is ShortcutMatcher.HitTestResult.Single && scrollHit.node.id == 6, "Scroll selects ScrollView container 6")
    }

    // ---- Suite 4: Store Transactions, Idempotency & Zero Leakage ----

    private fun testStoreTransactionsIdempotencyAndZeroLeakage() = runTest("Store transactions, idempotency across edits, zero plaintext leakage") {
        val dir = Files.createTempDirectory("shortcut-store-test").toFile()
        val env = FakeEnv()
        val store = ShortcutStore(dir) { env.nowMs.get() }
        val engine = ShortcutEngine(store, env)
        try {
            // Save shortcut with declared string input + setText + read
            val def = walletDefinition()
            def.getJSONObject("inputs").put("memo", JSONObject().put("type", "string").put("label", "Memo"))
            def.getJSONArray("steps").put(
                JSONObject()
                    .put("id", "type_memo")
                    .put("op", "setText")
                    .put("selector", JSONObject().put("resourceId", "org.taku.walletfixture:id/memo_input"))
                    .put("input", "memo")
                    .put("timeoutMs", 1000),
            )
            val saved = engine.dispatch("shortcuts/save", JSONObject().put("definition", def))
            val shortcutId = saved.getString("shortcutId")
            check(saved.getInt("revision") == 1 && !saved.getBoolean("modelAllowed"), "Defaults: rev 1, modelAllowed=false")

            // Run with secret-like memo and confirmAppInput=true
            val reqId = UUID.randomUUID().toString()
            val run1 = engine.dispatch(
                "shortcuts/run",
                JSONObject()
                    .put("shortcutId", shortcutId)
                    .put("revision", 1)
                    .put("requestId", reqId)
                    .put("inputs", JSONObject().put("memo", "SUPER_PRIVATE_MEMO_999"))
                    .put("confirmAppInput", true),
            )
            val runId = run1.getString("runId")
            val terminal = awaitTerminal(engine, runId, includeOutputs = true)
            check(terminal.getString("status") == "succeeded", "Run should succeed")
            check(terminal.getJSONObject("outputs").getJSONObject("balance").getString("value") == "$126.40", "Balance available")

            // Update shortcut to rev 2 (preserves modelAllowed=false when omitted)
            val saved2 = engine.dispatch(
                "shortcuts/save",
                JSONObject()
                    .put("definition", def.put("title", "Check balance v2"))
                    .put("shortcutId", shortcutId)
                    .put("ifRevision", 1),
            )
            check(saved2.getInt("revision") == 2 && !saved2.getBoolean("modelAllowed"), "Rev incremented & modelAllowed preserved")

            // Retry EXACT original requestId AFTER shortcut moved to rev 2 -> idempotent replay (checked before revision!)
            val replay = engine.dispatch(
                "shortcuts/run",
                JSONObject()
                    .put("shortcutId", shortcutId)
                    .put("revision", 1)
                    .put("requestId", reqId)
                    .put("inputs", JSONObject().put("memo", "SUPER_PRIVATE_MEMO_999"))
                    .put("confirmAppInput", true),
            )
            check(replay.getString("runId") == runId, "Idempotent retry across edits must return original runId")

            // Same requestId with different inputs -> REQUEST_ID_CONFLICT
            expectCode("REQUEST_ID_CONFLICT") {
                engine.dispatch(
                    "shortcuts/run",
                    JSONObject()
                        .put("shortcutId", shortcutId)
                        .put("revision", 1)
                        .put("requestId", reqId)
                        .put("inputs", JSONObject().put("memo", "DIFFERENT_MEMO"))
                        .put("confirmAppInput", true),
                )
            }

            // Inspect EVERY durable file on disk: neither plaintext input nor output balance may appear!
            for (file in dir.listFiles() ?: emptyArray()) {
                if (!file.name.endsWith(".json")) continue
                val raw = String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)
                check(!raw.contains("SUPER_PRIVATE_MEMO_999"), "Plaintext input leaked into ${file.name}")
                check(!raw.contains("$126.40"), "Output value leaked into ${file.name}")
            }

            // Advance clock past 5 minutes -> outputState becomes expired, outputs absent
            env.nowMs.addAndGet(ShortcutStore.OUTPUT_TTL_MS + 1000)
            val expired = engine.dispatch("shortcuts/runStatus", JSONObject().put("runId", runId).put("includeOutputs", true))
            check(expired.getString("outputState") == "expired" && !expired.has("outputs"), "Output must expire after 5 min")
        } finally {
            engine.shutdown()
            dir.deleteRecursively()
        }
    }

    private fun testTerminalCleanupLifecycle() = runTest("Terminal receipts precede settled lease cleanup, including release failure") {
        for (releaseFails in listOf(false, true)) {
            val dir = Files.createTempDirectory("shortcut-cleanup-test").toFile()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val env = FakeEnv().apply {
                releaseShouldFail = releaseFails
                beforeRelease = {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS), "Test must unblock lease cleanup")
                }
            }
            val engine = ShortcutEngine(ShortcutStore(dir) { env.nowMs.get() }, env)
            try {
                val saved = engine.dispatch("shortcuts/save", JSONObject().put("definition", walletDefinition()))
                val run = engine.dispatch("shortcuts/run", JSONObject()
                    .put("shortcutId", saved.getString("shortcutId")).put("revision", 1)
                    .put("requestId", UUID.randomUUID().toString()).put("inputs", JSONObject()))
                val runId = run.getString("runId")
                check(entered.await(5, TimeUnit.SECONDS), "Standalone worker reached cleanup")
                val pending = awaitTerminal(engine, runId, waitForCleanup = false)
                check(pending.getString("status") == ShortcutStore.STATUS_SUCCEEDED, "Execution already succeeded")
                check(pending.getString("cleanupState") == ShortcutStore.CLEANUP_PENDING, "Blocked release remains pending")
                release.countDown()
                val settled = awaitTerminal(engine, runId)
                val expected = if (releaseFails) ShortcutStore.CLEANUP_FAILED else ShortcutStore.CLEANUP_RELEASED
                check(settled.getString("cleanupState") == expected, "Settled cleanup preserves success or failure")
                check(env.releasedLeases.size == 1, "Standalone release attempted exactly once")
            } finally {
                release.countDown()
                engine.shutdown()
                dir.deleteRecursively()
            }
        }
    }

    // ---- Suite 5: Wallet Standalone Read, Update, & Layout Invariance ----

    private fun testWalletStandaloneReadUpdateAndLayoutInvariance() = runTest("Wallet read, balance update, and density/layout placement invariance") {
        val dir = Files.createTempDirectory("shortcut-wallet-test").toFile()
        var currentBalance = "$126.40"
        var shifted = false
        val env = FakeEnv(snapshotProvider = { walletSnapshot(balance = currentBalance, shifted = shifted) })
        val engine = ShortcutEngine(ShortcutStore(dir) { env.nowMs.get() }, env)
        try {
            val saved = engine.dispatch("shortcuts/save", JSONObject().put("definition", walletDefinition()))
            val id = saved.getString("shortcutId")

            // Run 1: initial balance
            val r1 = engine.dispatch(
                "shortcuts/run",
                JSONObject().put("shortcutId", id).put("revision", 1).put("requestId", UUID.randomUUID().toString()).put("inputs", JSONObject()),
            )
            val s1 = awaitTerminal(engine, r1.getString("runId"))
            check(s1.getJSONObject("outputs").getJSONObject("balance").getString("value") == "$126.40", "Run 1 balance")
            check(s1.getString("cleanupState") == "released", "Lease must be released")

            // Run 2: updated balance + completely shifted layout & container
            currentBalance = "$482.95"
            shifted = true
            val r2 = engine.dispatch(
                "shortcuts/run",
                JSONObject().put("shortcutId", id).put("revision", 1).put("requestId", UUID.randomUUID().toString()).put("inputs", JSONObject()),
            )
            val s2 = awaitTerminal(engine, r2.getString("runId"))
            check(s2.getJSONObject("outputs").getJSONObject("balance").getString("value") == "$482.95", "Run 2 reads new balance despite layout shift")
            check(env.releasedLeases.size == 2, "Both standalone runs released their leases")
        } finally {
            engine.shutdown()
            dir.deleteRecursively()
        }
    }

    // ---- Suite 6: Click + WaitFor + Read & Confirmation Gate ----

    private fun testClickWaitReadAndAppInputConfirmation() = runTest("Click + waitFor + read action count and confirmAppInput gate") {
        val dir = Files.createTempDirectory("shortcut-click-test").toFile()
        val env = FakeEnv()
        var balance = "$126.40"
        env.snapshotProvider = { walletSnapshot(balance = balance) }
        env.actHandler = { _, step, _, beforeCommit ->
            val snap = walletSnapshot(balance = balance)
            val eval = ShortcutMatcher.evaluateStep(snap, step) as ShortcutMatcher.StepEvaluation.Matched
            check(beforeCommit(snap.windowId, eval.node.id), "beforeCommit must approve")
            env.actionCount.incrementAndGet()
            balance = "$127.40"
            AndroidUiAccess.ActResult.Acknowledged(snap.windowId, eval.node.id)
        }
        val engine = ShortcutEngine(ShortcutStore(dir) { env.nowMs.get() }, env)
        try {
            val def = walletDefinition()
            val steps = JSONArray()
                .put(JSONObject().put("id", "open").put("op", "launch"))
                .put(
                    JSONObject()
                        .put("id", "refresh")
                        .put("op", "click")
                        .put("selector", JSONObject().put("resourceId", "org.taku.walletfixture:id/refresh_balance"))
                        .put("timeoutMs", 2000),
                )
                .put(
                    JSONObject()
                        .put("id", "wait_updated")
                        .put("op", "waitFor")
                        .put("selector", JSONObject().put("resourceId", "org.taku.walletfixture:id/available_balance").put("text", "$127.40"))
                        .put("timeoutMs", 2000),
                )
                .put(
                    JSONObject()
                        .put("id", "read_balance")
                        .put("op", "read")
                        .put("selector", JSONObject().put("resourceId", "org.taku.walletfixture:id/available_balance"))
                        .put("field", "text")
                        .put("output", "balance")
                        .put("timeoutMs", 2000),
                )
            def.put("steps", steps)
            val saved = engine.dispatch("shortcuts/save", JSONObject().put("definition", def))
            val id = saved.getString("shortcutId")

            // Missing confirmAppInput -> APP_INPUT_CONFIRMATION_REQUIRED
            expectCode("APP_INPUT_CONFIRMATION_REQUIRED") {
                engine.dispatch(
                    "shortcuts/run",
                    JSONObject().put("shortcutId", id).put("revision", 1).put("requestId", UUID.randomUUID().toString()).put("inputs", JSONObject()),
                )
            }
            check(env.actionCount.get() == 0, "No action when unconfirmed")

            // Confirmed run executes click exactly once
            val reqId = UUID.randomUUID().toString()
            val run = engine.dispatch(
                "shortcuts/run",
                JSONObject()
                    .put("shortcutId", id)
                    .put("revision", 1)
                    .put("requestId", reqId)
                    .put("inputs", JSONObject())
                    .put("confirmAppInput", true),
            )
            val st = awaitTerminal(engine, run.getString("runId"))
            check(st.getString("status") == "succeeded", "Click+waitFor+read should succeed")
            check(st.getString("interactionStatus") == "acknowledged", "Interaction must be acknowledged")
            check(st.getJSONObject("outputs").getJSONObject("balance").getString("value") == "$127.40", "Updated balance read")
            check(env.actionCount.get() == 1, "Click dispatched exactly once")

            // Duplicate requestId never repeats the click
            val dup = engine.dispatch(
                "shortcuts/run",
                JSONObject()
                    .put("shortcutId", id)
                    .put("revision", 1)
                    .put("requestId", reqId)
                    .put("inputs", JSONObject())
                    .put("confirmAppInput", true),
            )
            check(dup.getString("runId") == run.getString("runId") && env.actionCount.get() == 1, "Duplicate requestId must not repeat click")
        } finally {
            engine.shutdown()
            dir.deleteRecursively()
        }
    }

    // ---- Suite 7: Cancel Before Dispatch & Uncertain Outcome ----

    private fun testCancelBeforeDispatchAndUncertainOutcome() = runTest("Cancel before dispatch (0 actions) and uncertain outcome (no retry)") {
        val dir = Files.createTempDirectory("shortcut-cancel-test").toFile()
        val arrived = CountDownLatch(1)
        val allowContinue = CountDownLatch(1)
        val env = FakeEnv()
        env.actHandler = { _, _, _, beforeCommit ->
            arrived.countDown()
            allowContinue.await(2, TimeUnit.SECONDS)
            if (!beforeCommit(42, 4)) {
                AndroidUiAccess.ActResult.Failed("SCREEN_CHANGED")
            } else {
                env.actionCount.incrementAndGet()
                AndroidUiAccess.ActResult.Acknowledged(42, 4)
            }
        }
        val engine = ShortcutEngine(ShortcutStore(dir) { env.nowMs.get() }, env)
        try {
            val def = walletDefinition().put(
                "steps",
                JSONArray()
                    .put(JSONObject().put("id", "open").put("op", "launch"))
                    .put(
                        JSONObject()
                            .put("id", "tap_refresh")
                            .put("op", "click")
                            .put("selector", JSONObject().put("resourceId", "org.taku.walletfixture:id/refresh_balance"))
                            .put("timeoutMs", 3000),
                    ),
            )
            val saved = engine.dispatch("shortcuts/save", JSONObject().put("definition", def))
            val id = saved.getString("shortcutId")

            val run = engine.dispatch(
                "shortcuts/run",
                JSONObject()
                    .put("shortcutId", id)
                    .put("revision", 1)
                    .put("requestId", UUID.randomUUID().toString())
                    .put("inputs", JSONObject())
                    .put("confirmAppInput", true),
            )
            check(arrived.await(2, TimeUnit.SECONDS), "Action worker reached pre-commit")
            engine.dispatch("shortcuts/cancel", JSONObject().put("runId", run.getString("runId")))
            allowContinue.countDown()
            val st = awaitTerminal(engine, run.getString("runId"))
            check(st.getString("status") == "cancelled", "Must end cancelled")
            check(st.getString("interactionStatus") == "none", "Interaction status must remain none")
            check(env.actionCount.get() == 0, "Zero app actions dispatched when cancelled before commit")

            // Now test lost acknowledgement -> ACTION_OUTCOME_UNKNOWN, zero retry
            val attempts = AtomicInteger(0)
            env.actHandler = { _, _, _, beforeCommit ->
                attempts.incrementAndGet()
                check(beforeCommit(42, 4), "beforeCommit persists dispatch marker")
                AndroidUiAccess.ActResult.OutcomeUnknown()
            }
            val run2 = engine.dispatch(
                "shortcuts/run",
                JSONObject()
                    .put("shortcutId", id)
                    .put("revision", 1)
                    .put("requestId", UUID.randomUUID().toString())
                    .put("inputs", JSONObject())
                    .put("confirmAppInput", true),
            )
            val st2 = awaitTerminal(engine, run2.getString("runId"))
            check(st2.getString("status") == "failed" && st2.getString("errorCode") == "ACTION_OUTCOME_UNKNOWN", "Uncertain outcome fails with ACTION_OUTCOME_UNKNOWN")
            check(st2.getString("interactionStatus") == "unknown" && st2.getString("failedStepId") == "tap_refresh", "Receipt identifies uncertain step")
            check(attempts.get() == 1, "Must NEVER retry after uncertain dispatch")
        } finally {
            engine.shutdown()
            dir.deleteRecursively()
        }
    }

    // ---- Suite 8: Broker Restart Recovery ----

    private fun testBrokerRestartRecoveryZeroReplay() = runTest("Broker restart recovery marks BROKER_RESTARTED, unknown dispatch, cleans abandoned host") {
        val dir = Files.createTempDirectory("shortcut-restart-test").toFile()
        val env1 = FakeEnv()
        val store1 = ShortcutStore(dir) { env1.nowMs.get() }
        val def = ShortcutDefinition.fromJson(walletDefinition())
        val runId = UUID.randomUUID().toString()
        // Simulate Broker crashing mid-dispatch after persisting pendingDispatchStepId!
        store1.createReceipt(
            ShortcutStore.RunReceipt(
                runId = runId,
                requestId = UUID.randomUUID().toString(),
                callerScope = "owner",
                requestDigest = "digest",
                kind = "saved",
                shortcutId = UUID.randomUUID().toString(),
                revision = 1,
                draftId = null,
                draftRevision = null,
                title = def.title,
                appId = def.appId,
                packageName = def.packageName,
                effect = "appInput",
                status = ShortcutStore.STATUS_RUNNING,
                createdAtMs = env1.nowMs.get(),
                startedAtMs = env1.nowMs.get(),
                finishedAtMs = null,
                lastCompletedStepId = "open",
                failedStepId = null,
                errorCode = null,
                interactionStatus = ShortcutStore.INTERACTION_NONE,
                pendingDispatchStepId = "tap_refresh",
                cleanupState = ShortcutStore.CLEANUP_PENDING,
                leaseScreenKey = "task-deadbeefdeadbeef1234",
                leaseGeneration = "11111111-1111-4111-8111-111111111111",
                leaseAllocationId = "22222222-2222-4222-8222-222222222222",
                hasOutputs = false,
                pinnedDefinition = def,
            ),
        )

        // Restart Broker with fresh store reading same directory
        val env2 = FakeEnv()
        val engine2 = ShortcutEngine(ShortcutStore(dir) { env2.nowMs.get() }, env2)
        try {
            engine2.recoverOnStartup()
            val recovered = engine2.dispatch("shortcuts/runStatus", JSONObject().put("runId", runId))
            check(recovered.getString("status") == "failed", "Recovered run must be failed")
            check(recovered.getString("errorCode") == "BROKER_RESTARTED", "Error must be BROKER_RESTARTED")
            check(recovered.getString("interactionStatus") == "unknown", "Outstanding dispatch becomes unknown")
            check(recovered.getString("failedStepId") == "tap_refresh", "Failed step matches pending dispatch")
            check(recovered.getString("cleanupState") == "released", "Abandoned host reconciled")
            check(env2.reconciledHosts.size == 1 && env2.actionCount.get() == 0, "Zero replacement actions sent on restart")
        } finally {
            engine2.shutdown()
            dir.deleteRecursively()
        }
    }

    // ---- Suite 9: Protected Window & Sign-in Guard ----

    private fun testProtectedWindowAndSignInGuard() = runTest("FLAG_SECURE protection and SIGN_IN_REQUIRED guard") {
        val dir = Files.createTempDirectory("shortcut-guard-test").toFile()
        val env = FakeEnv()
        val engine = ShortcutEngine(ShortcutStore(dir) { env.nowMs.get() }, env)
        try {
            val saved = engine.dispatch("shortcuts/save", JSONObject().put("definition", walletDefinition()))
            val id = saved.getString("shortcutId")

            // Protected window -> UI_INSPECT_PROTECTED, zero outputs
            env.snapshotError = "UI_INSPECT_PROTECTED"
            val rProt = engine.dispatch(
                "shortcuts/run",
                JSONObject().put("shortcutId", id).put("revision", 1).put("requestId", UUID.randomUUID().toString()).put("inputs", JSONObject()),
            )
            val stProt = awaitTerminal(engine, rProt.getString("runId"))
            check(stProt.getString("status") == "failed" && stProt.getString("errorCode") == "UI_INSPECT_PROTECTED", "Protected window blocked")
            check(!stProt.has("outputs") && stProt.getString("outputState") == "none", "Zero app data on protected window")

            // Sign-in required guard -> SIGN_IN_REQUIRED
            env.snapshotError = null
            env.snapshotProvider = { walletSnapshot(signInRequired = true) }
            val rSign = engine.dispatch(
                "shortcuts/run",
                JSONObject().put("shortcutId", id).put("revision", 1).put("requestId", UUID.randomUUID().toString()).put("inputs", JSONObject()),
            )
            val stSign = awaitTerminal(engine, rSign.getString("runId"))
            check(stSign.getString("status") == "failed" && stSign.getString("errorCode") == "SIGN_IN_REQUIRED", "Sign-in guard fires")
            check(stSign.getString("failedStepId") == "overview", "Failing step is overview")
        } finally {
            engine.shutdown()
            dir.deleteRecursively()
        }
    }

    // ---- Suite 10: Recording Lifecycle, Tokens, Explore, & Repair ----

    private fun testRecordingLifecycleTokensExploreAndRepair() = runTest("Recording lifecycle, 15s token TTL, Explore, setText sample omission, and repair") {
        val dir = Files.createTempDirectory("shortcut-record-test").toFile()
        val env = FakeEnv()
        val engine = ShortcutEngine(ShortcutStore(dir) { env.nowMs.get() }, env)
        try {
            val start = engine.dispatch("recordings/start", JSONObject().put("appId", "org.taku.walletfixture/.MainActivity"))
            val recId = start.getString("recordingId")
            val draftId = start.getString("draftId")
            var draftRev = start.getInt("draftRevision")

            // Second concurrent recording rejected with RECORDING_BUSY
            expectCode("RECORDING_BUSY") {
                engine.dispatch("recordings/start", JSONObject().put("appId", "org.taku.walletfixture/.MainActivity"))
            }

            // Cannot discard active draft
            expectCode("RECORDING_ACTIVE") {
                engine.dispatch("recordings/discard", JSONObject().put("draftId", draftId).put("ifRevision", draftRev))
            }

            // Declare input on draft before recording setText
            val draft0 = engine.dispatch("recordings/get", JSONObject().put("draftId", draftId)).getJSONObject("definition")
            draft0.getJSONObject("inputs").put("memo", JSONObject().put("type", "string").put("label", "Memo"))
            val upd = engine.dispatch(
                "recordings/update",
                JSONObject().put("draftId", draftId).put("ifRevision", draftRev).put("definition", draft0),
            )
            draftRev = upd.getInt("draftRevision")

            // Changing launcher component during active recording is rejected
            expectCode("INVALID_ARGUMENT") {
                val changedApp = JSONObject(draft0.toString()).put("appId", "com.other.app/.MainActivity")
                engine.dispatch("recordings/update", JSONObject().put("draftId", draftId).put("ifRevision", draftRev).put("definition", changedApp))
            }

            // Inspect -> grab token for balance node (nodeId 2) & memo input (nodeId 5)
            val insp1 = engine.dispatch("recordings/inspect", JSONObject().put("recordingId", recId))
            val tokens1 = insp1.getJSONArray("tokens")
            fun tokenFor(nodeId: Int, arr: JSONArray): String {
                for (i in 0 until arr.length()) {
                    val t = arr.getJSONObject(i)
                    if (t.getInt("nodeId") == nodeId) return t.getString("token")
                }
                throw AssertionError("No token for node $nodeId")
            }
            val balanceTok1 = tokenFor(2, tokens1)

            // Expire token (> 15s) -> TARGET_STALE
            env.nowMs.addAndGet(16_000L)
            expectCode("TARGET_STALE") {
                engine.dispatch(
                    "recordings/step",
                    JSONObject()
                        .put("recordingId", recId)
                        .put("draftRevision", draftRev)
                        .put("requestId", UUID.randomUUID().toString())
                        .put("step", JSONObject().put("op", "read").put("id", "read_bal").put("targetToken", balanceTok1).put("field", "text").put("output", "balance")),
                )
            }

            // Re-inspect -> record read step + check idempotency
            val insp2 = engine.dispatch("recordings/inspect", JSONObject().put("recordingId", recId))
            val tokens2 = insp2.getJSONArray("tokens")
            val balanceTok2 = tokenFor(2, tokens2)
            val memoTok2 = tokenFor(5, tokens2)
            val stepReqId = UUID.randomUUID().toString()
            val step1 = engine.dispatch(
                "recordings/step",
                JSONObject()
                    .put("recordingId", recId)
                    .put("draftRevision", draftRev)
                    .put("requestId", stepReqId)
                    .put("step", JSONObject().put("op", "read").put("id", "read_bal").put("targetToken", balanceTok2).put("field", "text").put("output", "balance")),
            )
            draftRev = step1.getInt("draftRevision")

            // Exact repeat returns original result
            val step1Replay = engine.dispatch(
                "recordings/step",
                JSONObject()
                    .put("recordingId", recId)
                    .put("draftRevision", draftRev - 1)
                    .put("requestId", stepReqId)
                    .put("step", JSONObject().put("op", "read").put("id", "read_bal").put("targetToken", balanceTok2).put("field", "text").put("output", "balance")),
            )
            check(step1Replay.getInt("draftRevision") == draftRev, "recordings/step replay must be idempotent")

            // Record setText with sampleInput: executed once live, sampleInput omitted from draft!
            val step2 = engine.dispatch(
                "recordings/step",
                JSONObject()
                    .put("recordingId", recId)
                    .put("draftRevision", draftRev)
                    .put("requestId", UUID.randomUUID().toString())
                    .put(
                        "step",
                        JSONObject()
                            .put("op", "setText")
                            .put("id", "enter_memo")
                            .put("targetToken", memoTok2)
                            .put("input", "memo")
                            .put("sampleInput", "EPHEMERAL_SAMPLE_SECRET"),
                    ),
            )
            draftRev = step2.getInt("draftRevision")
            check(env.lastSetTextValue == "EPHEMERAL_SAMPLE_SECRET", "Live preview received sampleInput")
            check(!step2.getJSONObject("definition").toString().contains("EPHEMERAL_SAMPLE_SECRET"), "sampleInput must never be persisted in draft")

            // Explore gesture: adds zero steps and invalidates tokens!
            val stepCountBeforeExplore = step2.getJSONObject("definition").getJSONArray("steps").length()
            engine.dispatch("recordings/explore", JSONObject().put("recordingId", recId).put("input", JSONObject().put("type", "tap").put("x", 100).put("y", 100)))
            check(env.exploreGestures.size == 1, "Explore gesture dispatched")
            val afterExplore = engine.dispatch("recordings/get", JSONObject().put("draftId", draftId))
            check(afterExplore.getJSONObject("definition").getJSONArray("steps").length() == stepCountBeforeExplore, "Explore adds zero steps")

            // addStopIf and replaceTarget send zero app input!
            val actionsBeforeGuards = env.actionCount.get()
            val insp3 = engine.dispatch("recordings/inspect", JSONObject().put("recordingId", recId))
            val overviewTok = tokenFor(1, insp3.getJSONArray("tokens"))
            val addGuard = engine.dispatch(
                "recordings/step",
                JSONObject()
                    .put("recordingId", recId)
                    .put("draftRevision", draftRev)
                    .put("requestId", UUID.randomUUID().toString())
                    .put("step", JSONObject().put("op", "addStopIf").put("id", "read_bal").put("targetToken", overviewTok).put("code", "UNEXPECTED_PAGE")),
            )
            draftRev = addGuard.getInt("draftRevision")
            val replaceRes = engine.dispatch(
                "recordings/step",
                JSONObject()
                    .put("recordingId", recId)
                    .put("draftRevision", draftRev)
                    .put("requestId", UUID.randomUUID().toString())
                    .put("step", JSONObject().put("op", "replaceTarget").put("id", "read_bal").put("targetToken", tokenFor(2, insp3.getJSONArray("tokens")))),
            )
            draftRev = replaceRes.getInt("draftRevision")
            check(env.actionCount.get() == actionsBeforeGuards, "addStopIf and replaceTarget must send zero app input")

            // End recording (idempotent) -> save -> createDraft for repair -> publish rev 2
            val end1 = engine.dispatch("recordings/end", JSONObject().put("recordingId", recId))
            val end2 = engine.dispatch("recordings/end", JSONObject().put("recordingId", recId))
            check(end1.getString("cleanupState") == "released" && end1.toString() == end2.toString(), "recordings/end must be idempotent")

            val saved = engine.dispatch("shortcuts/save", JSONObject().put("draftId", draftId).put("draftRevision", draftRev))
            val shortcutId = saved.getString("shortcutId")
            val repairDraft = engine.dispatch("recordings/createDraft", JSONObject().put("shortcutId", shortcutId).put("revision", 1))
            val savedRev2 = engine.dispatch(
                "shortcuts/save",
                JSONObject()
                    .put("draftId", repairDraft.getString("draftId"))
                    .put("draftRevision", repairDraft.getInt("draftRevision"))
                    .put("shortcutId", shortcutId)
                    .put("ifRevision", 1),
            )
            check(savedRev2.getInt("revision") == 2, "Repair publishes revision 2")
        } finally {
            engine.shutdown()
            dir.deleteRecursively()
        }
    }

    // ---- Suite 11: Model Tools & Revocation ----

    private fun testModelToolsAndAccessRevocation() = runTest("Model tools (list_shortcuts, run_shortcut) and revocation") {
        val dir = Files.createTempDirectory("shortcut-model-test").toFile()
        val env = FakeEnv()
        val engine = ShortcutEngine(ShortcutStore(dir) { env.nowMs.get() }, env)
        try {
            val saved = engine.dispatch("shortcuts/save", JSONObject().put("definition", walletDefinition()))
            val id = saved.getString("shortcutId")
            check(engine.listModelShortcuts().getJSONArray("shortcuts").length() == 0, "Disabled by default in model list")

            val threadId = UUID.randomUUID().toString()
            expectCode("MODEL_ACCESS_DISABLED") {
                engine.prepareModelRun(
                    threadId,
                    "turn-1",
                    JSONObject()
                        .put("shortcutId", id)
                        .put("revision", 1)
                        .put("requestId", UUID.randomUUID().toString())
                        .put("inputs", JSONObject()),
                )
            }

            // Enable modelAllowed -> visible in list_shortcuts & runnable on turn lease (parentOwned)
            engine.dispatch(
                "shortcuts/save",
                JSONObject().put("definition", walletDefinition()).put("shortcutId", id).put("ifRevision", 1).put("modelAllowed", true),
            )
            check(engine.listModelShortcuts().getJSONArray("shortcuts").length() == 1, "Enabled shortcut appears in list_shortcuts")

            val prep = engine.prepareModelRun(
                threadId,
                "turn-1",
                JSONObject()
                    .put("shortcutId", id)
                    .put("revision", 2)
                    .put("requestId", UUID.randomUUID().toString())
                    .put("inputs", JSONObject()),
            )
            val result = engine.executeModelRun(prep) {}
            check(result.getString("status") == "succeeded", "Model run succeeds")
            check(result.getString("cleanupState") == "parentOwned", "Turn-attached run reports cleanupState=parentOwned")
            check(result.getJSONObject("outputs").getJSONObject("balance").getString("value") == "$126.40", "Model run returns output")

            // Turning modelAllowed off revokes pending approvals & clears cached model outputs
            engine.dispatch(
                "shortcuts/save",
                JSONObject().put("definition", walletDefinition()).put("shortcutId", id).put("ifRevision", 2).put("modelAllowed", false),
            )
            check(id in env.revokedShortcuts, "onModelAccessRevoked callback fired")
            check(engine.store.outputState(result.getString("runId")) == ShortcutStore.OUTPUT_EXPIRED, "Cached model output evicted")
        } finally {
            engine.shutdown()
            dir.deleteRecursively()
        }
    }

    // ---- Suite 12: DedicatedScreens Standalone Subjects & Ledger Isolation ----

    private fun testDedicatedScreensStandaloneLedgerIsolation() = runTest("DedicatedScreens standalone subjects survive codexGone & reject general inspection") {
        val nextDisplay = AtomicInteger(10)
        val liveDisplays = LinkedHashMap<String, Pair<String, Int>>()
        val tasksByDisplay = LinkedHashMap<Int, MutableList<PhoneTasks.Task>>()
        val host = object : PhoneExecutionScreens.Host {
            override fun start(key: String): JSONObject {
                val gen = UUID.randomUUID().toString()
                val disp = nextDisplay.incrementAndGet()
                liveDisplays[key] = gen to disp
                return JSONObject().put("screenKey", key).put("generation", gen).put("displayId", disp)
            }

            override fun status(key: String): JSONObject {
                val entry = liveDisplays[key] ?: throw IOException("GONE")
                return JSONObject().put("screenKey", key).put("generation", entry.first).put("displayId", entry.second)
            }

            override fun stop(key: String, generation: String) {
                liveDisplays.remove(key)
            }
        }
        val tasks = object : PhoneTasks {
            override fun list(): List<PhoneTasks.Task> = tasksByDisplay.values.flatten()
            override fun appActivities(): List<PhoneTasks.AppActivity> =
                tasksByDisplay.values.flatten().map { PhoneTasks.AppActivity(it.displayId(), it.packageName(), ".MainActivity") }
            override fun remove(taskId: Int) {
                for (list in tasksByDisplay.values) list.removeIf { it.id() == taskId }
            }
        }
        val clock = object : DedicatedScreens.Clock {
            override fun now(): Long = System.currentTimeMillis()
            override fun after(ms: Long, run: Runnable) {}
        }
        // Codex throws if called: proves standalone Shortcut & Recording subjects NEVER require Codex!
        val noCodex = PhoneSubAgents.Rpc { method, _ ->
            throw AssertionError("Standalone subject must never call Codex ($method)")
        }

        val screens = DedicatedScreens(host, tasks, clock, noCodex, { "en" }, {})
        val policyFile = Files.createTempFile("ws-policy", ".json").toFile()
        try {
            // Configure policy temporarily via WorkspacePolicy (if using default path in host test, catch safely)
            val recSubject = UUID.randomUUID().toString()
            val lease = screens.launchStandalone(
                recSubject,
                DedicatedScreens.SubjectKind.RECORDING,
                "org.taku.walletfixture",
                "Wallet Fixture",
            ) { handle ->
                tasksByDisplay.computeIfAbsent(handle.displayId) { ArrayList() }
                    .add(PhoneTasks.Task(101, "org.taku.walletfixture", handle.displayId))
                JSONObject().put("ok", true)
            }
            check(lease.subjectKind() == DedicatedScreens.SubjectKind.RECORDING, "Recording subjectKind recorded")
            check(lease.displayId() > 0, "Allocated dedicated display")

            // General inspectionLease CANNOT inspect a RECORDING-owned screen!
            expectCode("SCREEN_AGENT_PAUSED") {
                screens.inspectionLease(
                    recSubject,
                    "",
                    lease.screenKey(),
                    lease.generation(),
                    lease.allocationId(),
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
                )
            }

            // App exclusivity: second standalone launch of same package fails with APP_IN_USE!
            expectCode("APP_IN_USE") {
                screens.launchStandalone(
                    UUID.randomUUID().toString(),
                    DedicatedScreens.SubjectKind.SHORTCUT_RUN,
                    "org.taku.walletfixture",
                    "Wallet Fixture",
                ) { JSONObject() }
            }

            // Standalone recording SURVIVES codexGone() (model runtime stopped)!
            screens.codexGone().join(3000)
            screens.checkStandaloneLease(
                lease,
                "org.taku.walletfixture",
                emptySet(),
                System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
            )

            // Normal release cleans up and frees app exclusivity!
            check(
                screens.releaseStandalone(recSubject, lease.screenKey(), lease.generation(), lease.allocationId()),
                "Standalone release must succeed",
            )
            check(tasks.list().isEmpty(), "Tasks cleaned up on release")
        } finally {
            policyFile.delete()
        }
    }

    private fun testHeadingSelectorAndLiveSkippedReporting() = runTest("Heading selector disambiguation & live skipped-tap status") {
        // 1. Surf page with identical document title (<title>) and <h1> heading + sibling TextView.
        val webViewNode = ShortcutMatcher.UiNode(
            id = 1,
            parentId = null,
            className = "android.webkit.WebView",
            resourceId = null,
            text = "Surf Fixture Alpha",
            contentDescription = null,
            bounds = ShortcutMatcher.Bounds(0, 200, 1080, 2200),
            enabled = true,
            clickable = false,
            editable = false,
            focused = true,
            scrollable = false,
            selected = false,
            checkable = false,
            checked = null,
            heading = false,
        )
        val headingNode = ShortcutMatcher.UiNode(
            id = 2,
            parentId = 1,
            className = "android.widget.TextView",
            resourceId = null,
            text = "Surf Fixture Alpha",
            contentDescription = null,
            bounds = ShortcutMatcher.Bounds(20, 280, 1060, 380),
            enabled = true,
            clickable = false,
            editable = false,
            focused = false,
            scrollable = false,
            selected = false,
            checkable = false,
            checked = null,
            heading = true,
        )
        val counterNode = ShortcutMatcher.UiNode(
            id = 3,
            parentId = 1,
            className = "android.widget.TextView",
            resourceId = null,
            text = "Counter: 0",
            contentDescription = null,
            bounds = ShortcutMatcher.Bounds(20, 420, 300, 480),
            enabled = true,
            clickable = false,
            editable = false,
            focused = false,
            scrollable = false,
            selected = false,
            checkable = false,
            checked = null,
            heading = false,
        )
        val snap = ShortcutMatcher.Snapshot(
            windowId = 77,
            packageName = "org.taku.surf",
            capturedAtMs = 1_000L,
            nodes = listOf(webViewNode, headingNode, counterNode),
            truncated = false,
        )

        // Deriving a read(text) selector for <h1> MUST succeed uniquely using heading=true without storing "Surf Fixture Alpha"!
        val derivedHeading = ShortcutMatcher.deriveSelector(snap, headingNode, ShortcutDefinition.ReadField.TEXT)
        check(derivedHeading is ShortcutMatcher.DerivedSelector.Unique, "Heading read selector should resolve uniquely, got $derivedHeading")
        val hSel = (derivedHeading as ShortcutMatcher.DerivedSelector.Unique).selector
        check(hSel.predicate.heading == true, "Heading selector should carry heading=true")
        check(hSel.predicate.text == null, "Heading read selector must never store captured sample text")
        check(!derivedHeading.storesTextOrDescription, "Heading read selector must not store text or description")

        // Round-trip through ShortcutDefinition portable JSON and evaluate against Beta page (different text!).
        val defJson = JSONObject()
            .put("schema", ShortcutDefinition.SCHEMA)
            .put("title", "Read Surf heading")
            .put("appId", "org.taku.surf/.SurfActivity")
            .put("inputs", JSONObject())
            .put(
                "steps",
                JSONArray()
                    .put(JSONObject().put("id", "open").put("op", "launch"))
                    .put(
                        JSONObject()
                            .put("id", "read_heading")
                            .put("op", "read")
                            .put("label", "Read page heading")
                            .put("selector", hSel.toJson())
                            .put("field", "text")
                            .put("output", "page_heading")
                            .put("timeoutMs", 5000),
                    ),
            )
        val parsedDef = ShortcutDefinition.fromJson(defJson)
        val betaSnap = snap.copy(
            nodes = listOf(
                webViewNode.copy(text = "Surf Fixture Beta"),
                headingNode.copy(text = "Surf Fixture Beta"),
                counterNode,
            ),
        )
        val eval = ShortcutMatcher.evaluateStep(betaSnap, parsedDef.steps[1])
        check(eval is ShortcutMatcher.StepEvaluation.Matched && eval.readValue == "Surf Fixture Beta", "Heading selector reads Beta heading")

        // 2. Live recording skipped-tap reporting surfaces skippedCount & lastSkippedReason in recordings/status.
        val tempDir = Files.createTempDirectory("shortcut-live-skip").toFile()
        try {
            var liveCallback: ((JSONObject) -> Unit)? = null
            val store = ShortcutStore(tempDir)
            val backend = object : AndroidUiAccess.Backend {
                override fun snapshot(target: AndroidUiAccess.Target, deadlineNanos: Long, includeActions: Boolean) =
                    throw IOException("UNUSED")

                override fun act(
                    target: AndroidUiAccess.Target,
                    step: ShortcutDefinition.Step,
                    inputValue: String?,
                    deadlineNanos: Long,
                    beforeCommit: (windowId: Int, nodeId: Int) -> Boolean,
                ) = AndroidUiAccess.ActResult.Failed("UNUSED")

                override fun startLiveWatch(onEvent: (JSONObject) -> Unit): AndroidUiAccess.LiveWatcher {
                    liveCallback = onEvent
                    return object : AndroidUiAccess.LiveWatcher {
                        override fun inspect(expectedPackage: String, deadlineNanos: Long) = throw IOException("UNUSED")
                        override fun close() {}
                    }
                }
            }
            val env = object : ShortcutEngine.Environment {
                override fun requireOwnerUnlocked(deadlineNanos: Long) {}
                override fun requireLaunchableApp(packageName: String, normalizedComponent: String) =
                    ShortcutEngine.AppMetadata("Wallet Fixture", "$packageName/.MainActivity")
                override fun resolveLaunchablePackage(packageName: String) =
                    ShortcutEngine.AppMetadata("Wallet Fixture", "$packageName/.MainActivity")
                override fun launchStandalone(
                    subjectId: String,
                    subjectKind: DedicatedScreens.SubjectKind,
                    packageName: String,
                    normalizedComponent: String,
                    label: String,
                ): DedicatedScreens.StandaloneLease = throw IOException("UNUSED")
                override fun releaseStandalone(subjectId: String, screenKey: String, generation: String, allocationId: String) = true
                override fun checkStandaloneLease(lease: DedicatedScreens.StandaloneLease, expectedPackage: String, deadlineNanos: Long) {}
                override fun <T> withStandaloneInput(
                    lease: DedicatedScreens.StandaloneLease,
                    expectedPackage: String,
                    deadlineNanos: Long,
                    block: () -> T,
                ): T = block()
                override fun sendExploreInput(
                    lease: DedicatedScreens.StandaloneLease,
                    expectedPackage: String,
                    input: JSONObject,
                    deadlineNanos: Long,
                ) {}
                override fun <T> withTurnShortcut(
                    threadId: String,
                    turnId: String,
                    expectedPackage: String,
                    appInput: Boolean,
                    deadlineNanos: Long,
                    block: (lease: DedicatedScreens.InspectionLease, recheck: () -> Unit) -> T,
                ): T = throw IOException("UNUSED")
                override fun reconcileAbandonedHost(screenKey: String, generation: String) = true
                override val uiBackend: AndroidUiAccess.Backend = backend
            }
            val engine = ShortcutEngine(store, env)
            try {
                val started = engine.dispatch(
                    "recordings/start",
                    JSONObject().put("mode", "live").put("appId", "org.taku.walletfixture/.MainActivity"),
                )
                val recId = started.getString("recordingId")
                val cb = checkNotNull(liveCallback)
                cb(
                    JSONObject()
                        .put("kind", "event")
                        .put("type", "skipped")
                        .put("packageName", "org.taku.walletfixture")
                        .put("reason", "Control changed before Android could identify it")
                        .put("ts", System.currentTimeMillis()),
                )
                val status = engine.dispatch("recordings/status", JSONObject().put("recordingId", recId))
                check(status.getInt("skippedCount") == 1, "skippedCount must increment on skipped event")
                check(
                    status.getString("lastSkippedReason") == "Control changed before Android could identify it",
                    "lastSkippedReason must be reported",
                )
                engine.dispatch("recordings/end", JSONObject().put("recordingId", recId))
            } finally {
                engine.shutdown()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // ---- Suite 14: taku.shortcut/1 Control Flow, Transforms, Loops & Subroutines ----

    private fun testControlFlowTransformsLoopsAndSubroutines() =
        runTest("taku.shortcut/1 control flow, transforms, loops, and callShortcut cycle guard") {
            val dir = java.nio.file.Files.createTempDirectory("taku-sc-flow-flow").toFile()
            val env = FakeEnv()
            val engine = ShortcutEngine(ShortcutStore(dir, env.clockMs), env)
            try {
                // Save child subroutine that doubles a number via math transform
                val childDef = JSONObject()
                    .put("schema", ShortcutDefinition.SCHEMA)
                    .put("title", "Double Amount")
                    .put("inputs", JSONObject().put("raw", JSONObject().put("type", "string").put("label", "Amount")))
                    .put(
                        "steps",
                        JSONArray()
                            .put(
                                JSONObject().put("id", "s1").put("op", "setVar").put("output", "num")
                                    .put("transform", "extractNumber").put("source", "{{raw}}"),
                            )
                            .put(
                                JSONObject().put("id", "s2").put("op", "setVar").put("output", "doubled")
                                    .put("transform", "math").put("source", "{{num}}").put("mathOp", "mul").put("operand", "2"),
                            ),
                    )
                val child = engine.dispatch("shortcuts/save", JSONObject().put("definition", childDef))
                val childId = child.getString("shortcutId")

                // Parent shortcut combining setVar, if/else, repeat over list, and callShortcut
                val parentDef = JSONObject()
                    .put("schema", ShortcutDefinition.SCHEMA)
                    .put("title", "Smart Flow")
                    .put("inputs", JSONObject().put("price", JSONObject().put("type", "string").put("label", "Price")))
                    .put(
                        "steps",
                        JSONArray()
                            .put(
                                JSONObject().put("id", "call_sub").put("op", "callShortcut")
                                    .put("shortcutId", childId)
                                    .put("inputs", JSONObject().put("raw", "{{price}}"))
                                    .put("outputPrefix", "sub"),
                            )
                            .put(
                                JSONObject().put("id", "check_high").put("op", "if")
                                    .put("condition", JSONObject().put("op", "gt").put("left", "{{sub_doubled}}").put("right", "100"))
                                    .put(
                                        "then",
                                        JSONArray().put(
                                            JSONObject().put("id", "tier_hi").put("op", "setVar")
                                                .put("output", "tier").put("template", "HIGH({{sub_doubled}})"),
                                        ),
                                    )
                                    .put(
                                        "else",
                                        JSONArray().put(
                                            JSONObject().put("id", "tier_lo").put("op", "setVar")
                                                .put("output", "tier").put("template", "LOW({{sub_doubled}})"),
                                        ),
                                    ),
                            )
                            .put(
                                JSONObject().put("id", "loop_tags").put("op", "repeat")
                                    .put("over", "alpha,beta,gamma")
                                    .put("itemVar", "tag")
                                    .put(
                                        "steps",
                                        JSONArray().put(
                                            JSONObject().put("id", "tag_upper").put("op", "setVar")
                                                .put("output", "last_tag").put("transform", "uppercase").put("source", "{{tag}}"),
                                        ),
                                    ),
                            ),
                    )
                val parent = engine.dispatch("shortcuts/save", JSONObject().put("definition", parentDef))
                val runResp = engine.dispatch(
                    "shortcuts/run",
                    JSONObject()
                        .put("shortcutId", parent.getString("shortcutId"))
                        .put("revision", parent.getInt("revision"))
                        .put("requestId", UUID.randomUUID().toString())
                        .put("inputs", JSONObject().put("price", "$75.00")),
                )
                val finalStatus = awaitTerminal(engine, runResp.getString("runId"))
                check(finalStatus.getString("status") == "succeeded", "Flow must succeed: $finalStatus")
                val outs = finalStatus.getJSONObject("outputs")
                check(outs.getJSONObject("sub_doubled").get("value").toString() == "150", "sub_doubled must be 150")
                check(outs.getJSONObject("tier").getString("value") == "HIGH(150)", "if branch must pick HIGH(150)")
                check(outs.getJSONObject("last_tag").getString("value") == "GAMMA", "repeat loop must end on GAMMA")
                check(env.launchedLeases.isEmpty(), "App-less shortcut must allocate zero BScreens")

                // Self-recursion cycle guard
                val cycleDef = JSONObject()
                    .put("schema", ShortcutDefinition.SCHEMA)
                    .put("title", "Cycle Child")
                    .put("inputs", JSONObject())
                    .put("steps", JSONArray().put(JSONObject().put("id", "c1").put("op", "callShortcut").put("shortcutId", childId)))
                val updatedChild = engine.dispatch(
                    "shortcuts/save",
                    JSONObject().put("shortcutId", childId).put("ifRevision", 1).put("definition", cycleDef),
                )
                val cycleRun = engine.dispatch(
                    "shortcuts/run",
                    JSONObject()
                        .put("shortcutId", childId)
                        .put("revision", updatedChild.getInt("revision"))
                        .put("requestId", UUID.randomUUID().toString())
                        .put("inputs", JSONObject()),
                )
                val cycleStatus = awaitTerminal(engine, cycleRun.getString("runId"))
                check(cycleStatus.getString("status") == "failed", "Cyclic callShortcut must fail")
                check(cycleStatus.getString("errorCode") == "CYCLE_DETECTED", "Expected CYCLE_DETECTED, got ${cycleStatus.optString("errorCode")}")
            } finally {
                engine.shutdown()
                dir.deleteRecursively()
            }
        }

    // ---- Suite 15: Multi-App switchApp Chaining & Cross-App Piping ----

    private fun testMultiAppSwitchAndCrossAppPiping() =
        runTest("taku.shortcut/1 multi-app switchApp chaining and cross-app setText.template piping") {
            val dir = java.nio.file.Files.createTempDirectory("taku-sc-flow-multi").toFile()
            val env = FakeEnv()
            val engine = ShortcutEngine(ShortcutStore(dir, env.clockMs), env)
            try {
                val appB = "org.taku.notes/.NotesActivity"
                env.snapshotProvider = { target ->
                    if (target.expectedPackage == "org.taku.notes") {
                        ShortcutMatcher.Snapshot(
                            windowId = 77,
                            packageName = "org.taku.notes",
                            capturedAtMs = env.nowMs.get(),
                            nodes = listOf(
                                ShortcutMatcher.UiNode(
                                    id = 1,
                                    parentId = null,
                                    className = "android.widget.EditText",
                                    resourceId = "org.taku.notes:id/note_editor",
                                    text = null,
                                    contentDescription = null,
                                    bounds = ShortcutMatcher.Bounds(0, 0, 400, 100),
                                    enabled = true,
                                    clickable = true,
                                    editable = true,
                                    focused = false,
                                    scrollable = false,
                                    selected = false,
                                    checkable = false,
                                    checked = null,
                                    supportsSetText = true,
                                ),
                            ),
                            truncated = false,
                        )
                    } else {
                        walletSnapshot(balance = "$412.50", capturedAtMs = env.nowMs.get())
                    }
                }

                val multiDef = JSONObject()
                    .put("schema", ShortcutDefinition.SCHEMA)
                    .put("title", "Wallet to Notes")
                    .put("appId", "org.taku.walletfixture/.MainActivity")
                    .put("inputs", JSONObject())
                    .put(
                        "steps",
                        JSONArray()
                            .put(JSONObject().put("id", "open").put("op", "launch"))
                            .put(
                                JSONObject().put("id", "read_bal").put("op", "read")
                                    .put("selector", JSONObject().put("resourceId", "org.taku.walletfixture:id/available_balance"))
                                    .put("field", "text").put("output", "bal").put("timeoutMs", 2000),
                            )
                            .put(JSONObject().put("id", "go_notes").put("op", "switchApp").put("appId", appB).put("timeoutMs", 2000))
                            .put(
                                JSONObject().put("id", "type_bal").put("op", "setText")
                                    .put("selector", JSONObject().put("resourceId", "org.taku.notes:id/note_editor"))
                                    .put("template", "Current balance is {{bal}}")
                                    .put("timeoutMs", 2000),
                            ),
                    )
                val saved = engine.dispatch("shortcuts/save", JSONObject().put("definition", multiDef))
                val run = engine.dispatch(
                    "shortcuts/run",
                    JSONObject()
                        .put("shortcutId", saved.getString("shortcutId"))
                        .put("revision", saved.getInt("revision"))
                        .put("requestId", UUID.randomUUID().toString())
                        .put("inputs", JSONObject())
                        .put("confirmAppInput", true),
                )
                val status = awaitTerminal(engine, run.getString("runId"))
                check(status.getString("status") == "succeeded", "Multi-app switchApp must succeed: $status")
                check(env.lastSetTextValue == "Current balance is $412.50", "Piped setText template must receive Wallet output: ${env.lastSetTextValue}")
                check(env.launchedLeases == listOf("org.taku.walletfixture", "org.taku.notes"), "Must launch 2 sequential BScreens: ${env.launchedLeases}")
                check(env.releasedLeases.size == 2, "Must cleanly release both BScreen leases")
            } finally {
                engine.shutdown()
                dir.deleteRecursively()
            }
        }

    // ---- Suite 16: Self-Healing Selectors, Fallbacks & shortcuts/applyHeal ----

    private fun testSelfHealingFallbacksAndApplyHeal() =
        runTest("taku.shortcut/1 fallbackSelectors, semantic self-healing, ambiguity safety, and applyHeal") {
            val dir = java.nio.file.Files.createTempDirectory("taku-sc-flow-heal").toFile()
            val env = FakeEnv()
            val engine = ShortcutEngine(ShortcutStore(dir, env.clockMs), env)
            try {
                // Live app renamed resourceId from refresh_balance -> balance_refresh_action and available_balance -> current_available_balance
                val driftedSnap = ShortcutMatcher.Snapshot(
                    windowId = 10,
                    packageName = "org.taku.walletfixture",
                    capturedAtMs = env.nowMs.get(),
                    nodes = listOf(
                        ShortcutMatcher.UiNode(
                            id = 1, parentId = null, className = "android.widget.Button",
                            resourceId = "org.taku.walletfixture:id/balance_refresh_action",
                            text = "Refresh balance", contentDescription = null,
                            bounds = ShortcutMatcher.Bounds(10, 10, 200, 80),
                            enabled = true, clickable = true, editable = false, focused = false,
                            scrollable = false, selected = false, checkable = false, checked = null,
                        ),
                        ShortcutMatcher.UiNode(
                            id = 2, parentId = null, className = "android.widget.TextView",
                            resourceId = "org.taku.walletfixture:id/current_available_balance",
                            text = "$999.00", contentDescription = null,
                            bounds = ShortcutMatcher.Bounds(10, 100, 300, 160),
                            enabled = true, clickable = false, editable = false, focused = false,
                            scrollable = false, selected = false, checkable = false, checked = null,
                        ),
                        ShortcutMatcher.UiNode(
                            id = 3, parentId = null, className = "android.widget.Button",
                            resourceId = "org.taku.walletfixture:id/settings_gear",
                            text = "Settings", contentDescription = null,
                            bounds = ShortcutMatcher.Bounds(310, 10, 400, 80),
                            enabled = true, clickable = true, editable = false, focused = false,
                            scrollable = false, selected = false, checkable = false, checked = null,
                        ),
                    ),
                    truncated = false,
                )
                env.snapshotProvider = { driftedSnap }

                val def = JSONObject()
                    .put("schema", ShortcutDefinition.SCHEMA)
                    .put("title", "Self-Healing Wallet")
                    .put("appId", "org.taku.walletfixture/.MainActivity")
                    .put("inputs", JSONObject())
                    .put(
                        "steps",
                        JSONArray()
                            .put(JSONObject().put("id", "open").put("op", "launch"))
                            .put(
                                JSONObject().put("id", "tap_refresh").put("op", "click")
                                    .put("label", "Refresh balance")
                                    .put("selector", JSONObject().put("resourceId", "org.taku.walletfixture:id/refresh_balance"))
                                    .put("heal", true)
                                    .put("timeoutMs", 1500),
                            )
                            .put(
                                JSONObject().put("id", "read_bal").put("op", "read")
                                    .put("label", "Available balance")
                                    .put("selector", JSONObject().put("resourceId", "org.taku.walletfixture:id/available_balance"))
                                    .put("heal", true)
                                    .put("field", "text").put("output", "balance").put("timeoutMs", 1500),
                            ),
                    )
                val saved = engine.dispatch("shortcuts/save", JSONObject().put("definition", def))
                val scId = saved.getString("shortcutId")
                val run = engine.dispatch(
                    "shortcuts/run",
                    JSONObject()
                        .put("shortcutId", scId)
                        .put("revision", 1)
                        .put("requestId", UUID.randomUUID().toString())
                        .put("inputs", JSONObject())
                        .put("confirmAppInput", true),
                )
                val status = awaitTerminal(engine, run.getString("runId"))
                check(status.getString("status") == "succeeded", "Self-healing run must succeed: $status")
                check(status.getJSONObject("outputs").getJSONObject("balance").getString("value") == "$999.00", "Healed read must extract $999.00")
                val healedSteps = status.getJSONArray("healedSteps")
                check(healedSteps.length() == 2, "Must record 2 healed steps, got ${healedSteps.length()}")

                // One-tap applyHeal updates the saved shortcut revision with healed selectors
                val applied = engine.dispatch(
                    "shortcuts/applyHeal",
                    JSONObject().put("shortcutId", scId).put("ifRevision", 1).put("runId", run.getString("runId")),
                )
                check(applied.getInt("revision") == 2, "applyHeal must bump revision to 2")
                val updatedSteps = applied.getJSONObject("definition").getJSONArray("steps")
                check(
                    updatedSteps.getJSONObject(1).getJSONObject("selector").getString("resourceId") ==
                        "org.taku.walletfixture:id/balance_refresh_action",
                    "applyHeal must persist healed click selector",
                )
                check(
                    updatedSteps.getJSONObject(2).getJSONObject("selector").getString("resourceId") ==
                        "org.taku.walletfixture:id/current_available_balance",
                    "applyHeal must persist healed read selector",
                )

                // Ambiguity safety: two identical-scoring buttons must NOT heal
                val ambigSnap = ShortcutMatcher.Snapshot(
                    windowId = 11,
                    packageName = "org.taku.walletfixture",
                    capturedAtMs = env.nowMs.get(),
                    nodes = listOf(
                        ShortcutMatcher.UiNode(
                            id = 1, parentId = null, className = "android.widget.Button",
                            resourceId = "org.taku.walletfixture:id/pay_now_a", text = "Pay", contentDescription = null,
                            bounds = ShortcutMatcher.Bounds(0, 0, 100, 50), enabled = true, clickable = true,
                            editable = false, focused = false, scrollable = false, selected = false, checkable = false, checked = null,
                        ),
                        ShortcutMatcher.UiNode(
                            id = 2, parentId = null, className = "android.widget.Button",
                            resourceId = "org.taku.walletfixture:id/pay_now_b", text = "Pay", contentDescription = null,
                            bounds = ShortcutMatcher.Bounds(110, 0, 210, 50), enabled = true, clickable = true,
                            editable = false, focused = false, scrollable = false, selected = false, checkable = false, checked = null,
                        ),
                    ),
                    truncated = false,
                )
                val ambigStep = ShortcutDefinition.Step.Click(
                    id = "c1",
                    selector = ShortcutDefinition.Selector(ShortcutDefinition.NodePredicate(resourceId = "org.taku.walletfixture:id/pay_now")),
                    timeoutMs = 1000,
                    heal = true,
                )
                check(ShortcutMatcher.healSelector(ambigSnap, ambigStep) == null, "Ambiguous candidates must never be guessed")
            } finally {
                engine.shutdown()
                dir.deleteRecursively()
            }
        }

    // ---- Suite 17: Hybrid AI, System Env/Settings, Memory, Notify, Templates, CompileGoal, Export/Import ----

    private fun testSystemAiMemoryNotifyTemplatesCompileAndExportImport() =
        runTest("taku.shortcut/1 deviceEnv, settings allowlist, memorySearch, aiTransform, notify, templates, compileGoal & export/import") {
            val dir = java.nio.file.Files.createTempDirectory("taku-sc-flow-sys").toFile()
            val env = FakeEnv()
            val engine = ShortcutEngine(ShortcutStore(dir, env.clockMs), env)
            try {
                env.deviceEnv = JSONObject().put("batteryLevel", 18).put("charging", false).put("wifiConnected", true).put("hour", 9).put("minute", 15).put("dayOfWeek", "Tue").put("dayOfWeekNum", 2)
                env.aiResponder = { prompt ->
                    if (prompt.contains("Classify")) "URGENT" else "Low battery 18% summary"
                }

                // Unsafe setting key rejected at validation time
                expectCode("INVALID_ARGUMENT") {
                    ShortcutDefinition.fromJson(
                        JSONObject()
                            .put("schema", ShortcutDefinition.SCHEMA)
                            .put("title", "Bad Setting")
                            .put("inputs", JSONObject())
                            .put("steps", JSONArray().put(JSONObject().put("id", "s1").put("op", "settingSet").put("namespace", "global").put("key", "adb_enabled").put("value", "0"))),
                    )
                }

                // Full system + memory + AI + notify shortcut
                val smartDef = JSONObject()
                    .put("schema", ShortcutDefinition.SCHEMA)
                    .put("title", "Smart Power & AI Guard")
                    .put("inputs", JSONObject())
                    .put(
                        "steps",
                        JSONArray()
                            .put(JSONObject().put("id", "s1").put("op", "deviceEnv").put("output", "env"))
                            .put(JSONObject().put("id", "s2").put("op", "memorySearch").put("query", "travel").put("limit", 3).put("output", "mem"))
                            .put(
                                JSONObject().put("id", "s3").put("op", "aiTransform")
                                    .put("mode", "classify")
                                    .put("prompt", "Classify battery {{env.batteryLevel}}% with {{mem.count}} notes")
                                    .put("choices", JSONArray().put("URGENT").put("NORMAL"))
                                    .put("output", "priority"),
                            )
                            .put(JSONObject().put("id", "s4").put("op", "settingSet").put("namespace", "system").put("key", "screen_brightness").put("value", "64"))
                            .put(JSONObject().put("id", "s5").put("op", "settingGet").put("namespace", "system").put("key", "screen_brightness").put("output", "bright"))
                            .put(JSONObject().put("id", "s6").put("op", "notify").put("title", "Guard {{priority}}").put("body", "Battery {{env.batteryLevel}}% dimmed to {{bright}}")),
                    )
                val saved = engine.dispatch("shortcuts/save", JSONObject().put("definition", smartDef))
                val run = engine.dispatch(
                    "shortcuts/run",
                    JSONObject()
                        .put("shortcutId", saved.getString("shortcutId"))
                        .put("revision", 1)
                        .put("requestId", UUID.randomUUID().toString())
                        .put("inputs", JSONObject())
                        .put("confirmAppInput", true),
                )
                val st = awaitTerminal(engine, run.getString("runId"))
                check(st.getString("status") == "succeeded", "Smart guard must succeed: $st")
                val outs = st.getJSONObject("outputs")
                check(outs.getJSONObject("priority").getString("value") == "URGENT", "AI classify must return URGENT")
                check(outs.getJSONObject("bright").getString("value") == "64", "settingGet must read updated brightness 64")
                check(env.notifications.size == 1 && env.notifications[0].first == "Guard URGENT", "Notify must deliver interpolated title/body")

                // Templates + CompileGoal + Export/Import round-trip
                val templates = engine.dispatch("shortcuts/templates", JSONObject()).getJSONArray("templates")
                check(templates.length() >= 3, "Must return built-in starter templates")
                // The AI answers with prose, not a flow: compile fails and no draft is created.
                val draftsBefore = engine.dispatch("recordings/drafts", JSONObject()).getJSONArray("drafts").length()
                expectCode("COMPILE_FAILED") {
                    engine.dispatch(
                        "shortcuts/compileGoal",
                        JSONObject().put("goal", "Dim screen if battery is below 20%").put("createDraft", true),
                    )
                }
                check(engine.dispatch("recordings/drafts", JSONObject()).getJSONArray("drafts").length() == draftsBefore, "Failed compile must not create a draft")

                val exported = engine.dispatch("shortcuts/export", JSONObject().put("shortcutId", saved.getString("shortcutId")))
                check(exported.getString("format") == "taku.shortcut.bundle/1", "Export bundle format mismatch")
                val imported = engine.dispatch("shortcuts/import", JSONObject().put("bundle", exported).put("save", true))
                check(imported.getString("importedAs") == "shortcut", "Import with save=true must save shortcut")
            } finally {
                engine.shutdown()
                dir.deleteRecursively()
            }
        }

    // ---- Suite 18: Autonomous Triggers CRUD, Edge Detection, Cooldown & Safety Gates ----

    private fun testAutonomousTriggersAndSafetyGates() =
        runTest("taku.shortcut/1 autonomous triggers, edge detection, cooldown, safety gate, and cascade delete") {
            val dir = java.nio.file.Files.createTempDirectory("taku-sc-flow-trig").toFile()
            val env = FakeEnv()
            val engine = ShortcutEngine(ShortcutStore(dir, env.clockMs), env)
            try {
                // Read-only shortcut triggered on battery_below 25
                val readDef = JSONObject()
                    .put("schema", ShortcutDefinition.SCHEMA)
                    .put("title", "Low Battery Notice")
                    .put("inputs", JSONObject())
                    .put(
                        "steps",
                        JSONArray()
                            .put(JSONObject().put("id", "s1").put("op", "deviceEnv").put("output", "env"))
                            .put(JSONObject().put("id", "s2").put("op", "notify").put("title", "Low Power").put("body", "At {{env.batteryLevel}}%")),
                    )
                val sc = engine.dispatch("shortcuts/save", JSONObject().put("definition", readDef))
                val scId = sc.getString("shortcutId")

                val trig = engine.dispatch(
                    "shortcuts/triggers/save",
                    JSONObject()
                        .put("shortcutId", scId)
                        .put("kind", "environment")
                        .put("signal", "battery_below")
                        .put("threshold", 25)
                        .put("enabled", true)
                        .put("cooldownMs", 60_000),
                )
                val trigId = trig.getString("triggerId")

                // Battery at 80% -> should NOT fire
                env.deviceEnv = JSONObject().put("batteryLevel", 80).put("charging", false).put("wifiConnected", true)
                val eval1 = engine.dispatch("shortcuts/triggers/evaluate", JSONObject())
                check(eval1.getJSONArray("fired").length() == 0, "Trigger must not fire at 80% battery")

                // Drop battery to 20% -> MUST fire once!
                env.deviceEnv = JSONObject().put("batteryLevel", 20).put("charging", false).put("wifiConnected", true)
                val eval2 = engine.dispatch("shortcuts/triggers/evaluate", JSONObject())
                check(eval2.getJSONArray("fired").length() == 1, "Trigger must fire when battery drops below 25%")
                val firedRunId = eval2.getJSONArray("fired").getJSONObject(0).getString("runId")
                val trigRun = awaitTerminal(engine, firedRunId)
                check(trigRun.getString("kind") == "trigger", "Receipt kind must be 'trigger'")
                check(trigRun.getString("triggerId") == trigId, "Receipt must carry triggerId")
                check(trigRun.getString("status") == "succeeded", "Triggered run must succeed")

                // Immediate re-evaluation within cooldown -> must NOT fire again
                val eval3 = engine.dispatch("shortcuts/triggers/evaluate", JSONObject())
                check(eval3.getJSONArray("fired").length() == 0, "Cooldown must prevent duplicate trigger firing")

                // Safety gate: appInput shortcut with allowAutonomousAppInput=false must NOT fire
                val mutDef = JSONObject()
                    .put("schema", ShortcutDefinition.SCHEMA)
                    .put("title", "Auto Dim")
                    .put("inputs", JSONObject())
                    .put("steps", JSONArray().put(JSONObject().put("id", "s1").put("op", "settingSet").put("namespace", "system").put("key", "screen_brightness").put("value", "50")))
                val mutSc = engine.dispatch("shortcuts/save", JSONObject().put("definition", mutDef))
                engine.dispatch(
                    "shortcuts/triggers/save",
                    JSONObject()
                        .put("shortcutId", mutSc.getString("shortcutId"))
                        .put("kind", "interval")
                        .put("everyMinutes", 5)
                        .put("enabled", true)
                        .put("allowAutonomousAppInput", false),
                )
                val eval4 = engine.dispatch("shortcuts/triggers/evaluate", JSONObject())
                check(eval4.getJSONArray("fired").length() == 0, "appInput shortcut without allowAutonomousAppInput must not auto-fire")

                // Deleting shortcut cascades to its triggers
                engine.dispatch("shortcuts/delete", JSONObject().put("shortcutId", scId).put("ifRevision", 1))
                val remaining = engine.dispatch("shortcuts/triggers/list", JSONObject().put("shortcutId", scId)).getJSONArray("triggers")
                check(remaining.length() == 0, "Deleting shortcut must cascade-delete its triggers")
            } finally {
                engine.shutdown()
                dir.deleteRecursively()
            }
        }

    // ---- Suite 20: Store recovery and size limits ----

    private fun bigDefinition(title: String): ShortcutDefinition {
        val steps = JSONArray().put(JSONObject().put("id", "open").put("op", "launch"))
        for (i in 1 until 60) {
            steps.put(
                JSONObject().put("id", "w$i").put("op", "waitFor")
                    .put("selector", JSONObject().put("text", "t$i".padEnd(500, 'x')))
                    .put("timeoutMs", 1000),
            )
        }
        return ShortcutDefinition.fromJson(walletDefinition(title = title).put("steps", steps))
    }

    private fun finishedReceipt(runId: String, createdAtMs: Long, def: ShortcutDefinition) = ShortcutStore.RunReceipt(
        runId = runId,
        requestId = UUID.randomUUID().toString(),
        callerScope = "owner",
        requestDigest = "digest",
        kind = "saved",
        shortcutId = null,
        revision = null,
        draftId = null,
        draftRevision = null,
        title = def.title,
        appId = def.appId,
        packageName = def.packageName,
        effect = "read",
        status = ShortcutStore.STATUS_SUCCEEDED,
        createdAtMs = createdAtMs,
        startedAtMs = createdAtMs,
        finishedAtMs = createdAtMs,
        lastCompletedStepId = "open",
        failedStepId = null,
        errorCode = null,
        interactionStatus = ShortcutStore.INTERACTION_NONE,
        pendingDispatchStepId = null,
        cleanupState = ShortcutStore.CLEANUP_RELEASED,
        leaseScreenKey = null,
        leaseGeneration = null,
        leaseAllocationId = null,
        hasOutputs = false,
        pinnedDefinition = def,
    )

    private fun testStoreRecoveryAndSizeLimits() =
        runTest("Store keeps loading past bad records and never writes a file it cannot read back") {
            val dir = Files.createTempDirectory("taku-sc-store-limits").toFile()
            val env = FakeEnv()
            try {
                // A valid record next to one the validator rejects, plus an unparseable drafts file.
                val good = ShortcutStore(dir, env.clockMs)
                    .saveShortcut(null, null, ShortcutDefinition.fromJson(walletDefinition()), false).first
                val shortcutsFile = java.io.File(dir, "shortcuts.json")
                val records = JSONArray(shortcutsFile.readText())
                val bad = JSONObject(records.getJSONObject(0).toString())
                    .put("shortcutId", UUID.randomUUID().toString())
                bad.getJSONObject("definition").put("schema", "taku.shortcut/2")
                shortcutsFile.writeText(records.put(bad).toString())
                java.io.File(dir, "drafts.json").writeText("{not json")

                val reopened = ShortcutStore(dir, env.clockMs)
                check(reopened.getShortcut(good.shortcutId) != null, "Valid shortcut must still load")
                check(reopened.getShortcut(bad.getString("shortcutId")) == null, "Invalid shortcut is not loaded")
                check(JSONArray(shortcutsFile.readText()).length() == 1, "shortcuts.json keeps only loadable records")
                val rejected = dir.listFiles()!!.filter { it.name.startsWith("shortcuts.json.rejected-") }
                check(rejected.size == 1 && JSONArray(rejected[0].readText()).getJSONObject(0).getString("shortcutId") == bad.getString("shortcutId"),
                    "Rejected record must be kept aside, not deleted")
                check(dir.listFiles()!!.any { it.name.startsWith("drafts.json.corrupt-") }, "Unparseable drafts.json must be moved aside")
                check(!java.io.File(dir, "drafts.json").exists(), "Corrupt drafts.json must not be reloaded")

                // Seed kv.json just under its limit and an over-budget receipt history, as a busy
                // device could have produced before the limits existed.
                val kvRoot = JSONObject()
                for (b in 0 until 8) {
                    val bucket = JSONObject()
                    for (k in 0 until 64) bucket.put("k$k", "v".repeat(4000))
                    kvRoot.put("bucket$b", bucket)
                }
                val padding = ShortcutStore.MAX_KV_FILE_BYTES - kvRoot.toString().length - 2_000
                kvRoot.put("pad", JSONObject().put("p", "p".repeat(padding)))
                java.io.File(dir, "kv.json").writeText(kvRoot.toString())
                check(java.io.File(dir, "kv.json").length() in (ShortcutStore.MAX_KV_FILE_BYTES - 4_000)..ShortcutStore.MAX_KV_FILE_BYTES, "KV fixture sits just under the limit")
                val def = bigDefinition("Big")
                val ids = ArrayList<String>()
                val seeded = JSONArray()
                for (i in 0 until 140) {
                    val id = UUID.randomUUID().toString()
                    ids.add(id)
                    seeded.put(finishedReceipt(id, env.nowMs.get() + i, def).toPersistedJson())
                }
                val receiptsFile = java.io.File(dir, "receipts.json")
                receiptsFile.writeText(seeded.toString())
                check(receiptsFile.length() in (ShortcutStore.RECEIPTS_WRITE_BUDGET_BYTES + 1L)..ShortcutStore.MAX_RECEIPTS_FILE_BYTES.toLong(), "Receipt fixture exceeds the write budget (${receiptsFile.length()})")
                val limited = ShortcutStore(dir, env.clockMs)

                // KV: a write past the limit fails with STORAGE_FULL and changes nothing.
                try {
                    limited.kvSet("bucket0", "extra", "v".repeat(4000))
                    throw AssertionError("KV write past the file limit must fail")
                } catch (e: IOException) {
                    check(e.message == "STORAGE_FULL", "KV overflow must fail with STORAGE_FULL, got ${e.message}")
                }
                check(limited.kvGet("bucket0", "extra") == null, "Refused KV write must not stay in memory")
                limited.kvSet("bucket0", "k0", "small")
                check(java.io.File(dir, "kv.json").length() <= ShortcutStore.MAX_KV_FILE_BYTES, "kv.json stays within its read limit")

                // Receipts: the next write trims the oldest finished receipts to the budget.
                val newest = UUID.randomUUID().toString()
                ids.add(newest)
                limited.createReceipt(finishedReceipt(newest, env.nowMs.get() + 1_000, def))
                check(receiptsFile.length() <= ShortcutStore.RECEIPTS_WRITE_BUDGET_BYTES, "receipts.json stays within its budget (${receiptsFile.length()})")
                check(limited.getReceipt(ids.last()) != null, "Newest receipt is kept")
                check(limited.getReceipt(ids.first()) == null, "Oldest finished receipt is dropped first")

                // Everything written must load again.
                val third = ShortcutStore(dir, env.clockMs)
                check(third.getReceipt(ids.last()) != null && third.getShortcut(good.shortcutId) != null, "Store reopens after hitting its limits")
                check(dir.listFiles()!!.count { it.name.contains(".corrupt-") } == 1, "No file written by the store is rejected on reload")
            } finally {
                dir.deleteRecursively()
            }
        }

    // ---- Suite 21: Flow safety guards ----

    private fun runAndAwait(engine: ShortcutEngine, definition: JSONObject): JSONObject {
        val saved = engine.dispatch("shortcuts/save", JSONObject().put("definition", definition))
        val run = engine.dispatch(
            "shortcuts/run",
            JSONObject().put("shortcutId", saved.getString("shortcutId")).put("revision", saved.getInt("revision"))
                .put("requestId", UUID.randomUUID().toString()).put("inputs", JSONObject()).put("confirmAppInput", true),
        )
        return awaitTerminal(engine, run.getString("runId"))
    }

    private fun testVaultPlaceholdersOnlyFromTemplate() =
        runTest("Vault placeholders resolve only where the author wrote them, never from runtime text") {
            val dir = Files.createTempDirectory("taku-sc-vault-http").toFile()
            val env = FakeEnv()
            val engine = ShortcutEngine(ShortcutStore(dir, env.clockMs), env)
            try {
                val resolved = ArrayList<String>()
                env.vaultResolver = { _, vaultId, field ->
                    resolved.add("$vaultId.$field")
                    PhoneVault.ResolvedHttpSecret("tok_SECRET_123456", setOf("api.example.com"))
                }
                val sent = ArrayList<Pair<Map<String, String>, String?>>()
                env.httpResponder = { _, _, headers, body ->
                    sent.add(headers to body)
                    JSONObject().put("status", 200).put("body", "echo tok_SECRET_123456")
                }
                // Runtime text (as from an SMS or earlier response) carrying a placeholder stays literal.
                val injected = runAndAwait(
                    engine,
                    flow(
                        "Injected placeholder",
                        JSONObject().put("id", "v").put("op", "setVar").put("output", "sms").put("template", "{{vault:vlt_gh.token}}"),
                        JSONObject().put("id", "h").put("op", "httpFetch").put("method", "POST").put("url", "https://api.example.com/comments")
                            .put("body", "{\"comment\":\"{{sms}}\"}").put("output", "r"),
                    ),
                )
                check(injected.getString("status") == "succeeded", "Injected run should still send literally: $injected")
                check(resolved.isEmpty(), "Runtime text must never resolve a Vault secret, resolved $resolved")
                check(sent.single().second == "{\"comment\":\"{{vault:vlt_gh.token}}\"}", "Body must keep the literal text: ${sent.single().second}")

                // The author's own placeholder resolves, and the response is scrubbed.
                sent.clear()
                val authored = runAndAwait(
                    engine,
                    flow(
                        "Authored placeholder",
                        JSONObject().put("id", "h").put("op", "httpFetch").put("method", "GET").put("url", "https://api.example.com/me")
                            .put("headers", JSONObject().put("Authorization", "Bearer {{vault:vlt_gh.token}}")).put("output", "r"),
                    ),
                )
                check(authored.getString("status") == "succeeded", "Authored run should succeed: $authored")
                check(resolved == listOf("vlt_gh.token"), "Authored placeholder resolves once, got $resolved")
                check(sent.single().first["Authorization"] == "Bearer tok_SECRET_123456", "Header carries the secret")
                check(!authored.toString().contains("tok_SECRET_123456"), "Secret must not reach run outputs")
            } finally {
                engine.shutdown()
                dir.deleteRecursively()
            }
        }

    private fun testVaultScrubberAndDisplayParsing() =
        runTest("Vault scrubbing outlives the filling turn; display ids match exactly") {
            val first = VaultSecretScrubber.ownerKey("thread-v", "turn-1")
            val next = VaultSecretScrubber.ownerKey("thread-v", "turn-2")
            VaultSecretScrubber.registerSecrets(first, listOf("4242424242424242"))
            VaultSecretScrubber.clearTurn("thread-v", "turn-1")
            val (cleaned, leaked) = VaultSecretScrubber.scrubText(next, "card 4242 4242 4242 4242 on screen")
            check(leaked && !cleaned.contains("4242 4242"), "A later turn must still scrub the filled PAN: $cleaned")
            check(!VaultSecretScrubber.scrubText(VaultSecretScrubber.ownerKey("thread-w", "turn-1"), "4242424242424242").second,
                "Another conversation has its own secrets")
            VaultSecretScrubber.clearTurn("thread-v", "")
            check(!VaultSecretScrubber.scrubText(next, "4242424242424242").second, "Ending the thread drops its secrets")

            // A 3-digit CVV is scrubbed wherever it stands alone, never inside a longer number.
            val cvvOwner = VaultSecretScrubber.ownerKey("thread-cvv", "turn-1")
            VaultSecretScrubber.registerSecrets(cvvOwner, listOf("737"))
            val (cvvClean, cvvLeaked) = VaultSecretScrubber.scrubText(cvvOwner, "cvv=737; code \"737\" (737)")
            check(cvvLeaked && !cvvClean.contains("737"), "A standalone CVV must be redacted: $cvvClean")
            val (inside, insideLeaked) = VaultSecretScrubber.scrubText(cvvOwner, "order 17370, card 4737, a737b")
            check(!insideLeaked && inside == "order 17370, card 4737, a737b", "A CVV inside a longer token stays: $inside")
            val reply = JSONObject().put("contentItems", JSONArray()
                .put(JSONObject().put("type", "inputText").put("text", "{\"value\":\"737\"}")))
            val scrubbed = VaultSecretScrubber.scrubToolReply(cvvOwner, reply)!!
            check(scrubbed.optBoolean("vaultRedacted") &&
                !scrubbed.getJSONArray("contentItems").getJSONObject(0).getString("text").contains("737"),
                "Tool output carrying the CVV must be scrubbed")
            check(VaultSecretScrubber.scrubWithExplicitSecrets(listOf("42"), "pin 42, id 4242") == "pin [VAULT_REDACTED], id 4242",
                "Explicit short secrets use whole-token matching too")
            VaultSecretScrubber.clearTurn("thread-cvv", "")

            val dump = """
                Display #10 (activities from top to bottom):
                  topResumedActivity=ActivityRecord{1 u0 com.other.app/.Main t5}
                Display #1 (activities from top to bottom):
                  topResumedActivity=ActivityRecord{2 u0 com.target.app/.Login t6}
            """.trimIndent()
            check(PhoneVault.topPackageIn(dump, 1) == "com.target.app", "Display 1 must not match display 10")
            check(PhoneVault.topPackageIn(dump, 10) == "com.other.app", "Display 10 resolves its own app")
            check(PhoneVault.topPackageIn(dump, 12) == null, "An absent display has no app")
        }

    private fun testHttpDestinationAddresses() =
        runTest("Shortcut HTTP checks every resolved address, including mapped IPv4 and loopback for Vault") {
            fun ip(text: String) = java.net.InetAddress.getByName(text)
            for (blocked in listOf(
                "127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.1.10", "169.254.169.254", "100.64.0.1", "0.0.0.0",
                "198.18.0.1", "203.0.113.5", "224.0.0.1", "255.255.255.255", "::1", "::", "fe80::1", "fd00::1",
                "::ffff:10.0.0.1", "64:ff9b::a00:1", "2001:db8::1", "ff02::1",
            )) {
                check(!ShortcutNetGuard.isPublic(ip(blocked)), "$blocked must not count as public")
            }
            for (public in listOf("93.184.216.34", "8.8.8.8", "2606:4700::1111", "64:ff9b::808:808")) {
                check(ShortcutNetGuard.isPublic(ip(public)), "$public is public")
            }
            // One private answer among public ones is enough to refuse (DNS rebinding).
            expectCode("ADDRESS_NOT_ALLOWED") {
                ShortcutNetGuard.check("https://rebind.example/x", allowLoopback = true) { listOf(ip("93.184.216.34"), ip("10.0.0.5")) }
            }
            expectCode("ADDRESS_NOT_ALLOWED") {
                ShortcutNetGuard.check("https://[::ffff:192.168.0.1]/", allowLoopback = true) { listOf(ip(it)) }
            }
            ShortcutNetGuard.check("https://api.example.com/x", allowLoopback = false) { listOf(ip("93.184.216.34")) }
            ShortcutNetGuard.check("http://127.0.0.1:8080/a", allowLoopback = true) { throw AssertionError("loopback name is not resolved") }
            expectCode("ADDRESS_NOT_ALLOWED") {
                ShortcutNetGuard.check("http://localhost/a", allowLoopback = false) { listOf(ip("127.0.0.1")) }
            }
        }

    private fun flow(title: String, vararg steps: JSONObject): JSONObject = JSONObject()
        .put("schema", ShortcutDefinition.SCHEMA)
        .put("title", title)
        .put("inputs", JSONObject())
        .put("steps", JSONArray().apply { steps.forEach { put(it) } })

    private fun testFlowSafetyGuards() =
        runTest("httpFetch URL parsing, linear-time regex, isolated parallel branches, safe retry, unknown signals, clipboard errors, multi-app eviction") {
            // URLs are parsed, not prefix-matched.
            for (ok in listOf("https://api.example.com/x", "http://127.0.0.1:8080/a", "http://localhost/b", "HTTPS://Example.com")) {
                check(ShortcutFlow.isAllowedHttpUrl(ok), "Must allow $ok")
            }
            for (bad in listOf(
                "http://localhost@evil.example/", "http://localhost.evil.example/", "http://127.0.0.1.nip.io/",
                "https://user:pw@example.com/", "http://example.com/", "ftp://localhost/", "http://localhost\\@evil.example/", "javascript:alert(1)",
            )) {
                check(!ShortcutFlow.isAllowedHttpUrl(bad), "Must refuse $bad")
            }
            expectCode("INVALID_ARGUMENT") {
                ShortcutDefinition.fromJson(
                    flow("Bad URL", JSONObject().put("id", "h").put("op", "httpFetch").put("method", "GET").put("url", "http://localhost@evil.example/").put("output", "r")),
                )
            }

            // Regex runs in linear time: inputs that make backtracking engines exponential finish fast.
            val started = System.nanoTime()
            for (evil in listOf("(a+)+$", "(a|aa)+$", "(a|a)*b", "(\\w+\\s?)+$", "(.*a){12}x")) {
                check(
                    !ShortcutFlow.evaluateCondition(
                        ShortcutDefinition.Condition(ShortcutDefinition.ConditionOp.MATCHES, left = "a".repeat(5_000) + "!", right = evil),
                        emptyMap(),
                    ) { false },
                    "$evil must not match",
                )
            }
            check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 5_000, "Pathological patterns must stay fast")
            // Same answers and groups as java.util.regex for the supported syntax.
            val cases = listOf(
                "\\d+" to "order 42 shipped", "(\\d+)\\.(\\d{2})" to "total 19.99 USD", "^abc$" to "abc", "^abc$" to "abc\n",
                "a.c" to "a\nc abc", "[^a-c]+" to "abcdef", "[a-c-]+" to "x-a-b", "(?i)hello" to "Say HeLLo", "colou?r" to "color colour",
                "a{2,3}" to "aaaa", "a{2,}?" to "aaaa", "(a|ab)(c|bcd)(d*)" to "abcd", "\\bcat\\b" to "concat cat",
                "\\Bcat" to "concat", "(?:x|y)+(z)?" to "xyxq", "(?<num>\\d+)-(\\w)" to "id 12-b", "\\s+$" to "trail  \n",
                "[\\d\\s]+" to "a 1 2 b", "\\$\\d+" to "cost $30", "x*" to "", "(a)|b" to "b", "\\u0041\\x42" to "zAB",
                "[A-Z][a-z]+ [A-Z][a-z]+" to "met John Smith today", ".*?(\\d)" to "abc7def8", "(\\w+)@(\\w+)\\.com" to "mail bob@site.com now",
            )
            for ((pattern, input) in cases) {
                val expected = java.util.regex.Pattern.compile(pattern).matcher(input)
                val actual = ShortcutRegex.compile(pattern).find(input)
                check(expected.find() == (actual != null), "Match presence differs for /$pattern/ on '$input'")
                if (actual != null) {
                    for (g in 0..expected.groupCount()) {
                        check(expected.group(g) == actual.group(g), "Group $g differs for /$pattern/ on '$input': '${expected.group(g)}' vs '${actual.group(g)}'")
                    }
                }
            }
            for (unsupported in listOf("(?=a)", "(?!a)", "(?<=a)b", "(a)\\1", "a++", "(?>a)", "\\p{L}", "[a&&b]", "(?m)^a", "a{1001}", "(")) {
                expectCode("INVALID_ARGUMENT") { ShortcutRegex.compile(unsupported) }
            }
            expectCode("INVALID_ARGUMENT") { ShortcutRegex.compile("a".repeat(500) + "b").find("a".repeat(200_000)) }

            // Device signal parsing: unknown is null, never a guess.
            check(ShortcutDeviceSignals.parseBattery("Current Battery Service state:\n  AC powered: false\n  USB powered: true\n  status: 2\n  level: 57\n") == (57 to true), "Battery parse")
            check(ShortcutDeviceSignals.parseBattery("  AC powered: false\n  USB powered: false\n  status: 3\n  level: 12\n") == (12 to false), "Discharging parse")
            check(ShortcutDeviceSignals.parseBattery("") == (null to null), "Unreadable battery is unknown")
            check(ShortcutDeviceSignals.parseWifiStatus("Wifi is enabled\nWifi is connected to \"Home\"\n") == true, "Wi-Fi connected")
            check(ShortcutDeviceSignals.parseWifiStatus("Wifi is enabled\nWifi is not connected\n") == false, "Wi-Fi not connected")
            check(ShortcutDeviceSignals.parseWifiStatus("Wifi is disabled\n") == false, "Wi-Fi disabled")
            check(ShortcutDeviceSignals.parseWifiStatus("garbage") == null, "Unknown Wi-Fi output is null")

            val dir = Files.createTempDirectory("taku-sc-flow-guards").toFile()
            val env = FakeEnv()
            val engine = ShortcutEngine(ShortcutStore(dir, env.clockMs), env)
            try {
                // Runtime URL check after interpolation.
                val httpCalls = AtomicInteger(0)
                env.httpResponder = { _, _, _, _ ->
                    httpCalls.incrementAndGet()
                    throw IOException("HTTP_FAILED")
                }
                val sneaky = runAndAwait(
                    engine,
                    flow(
                        "Sneaky URL",
                        JSONObject().put("id", "sfx").put("op", "setVar").put("output", "sfx").put("template", "@evil.example/"),
                        JSONObject().put("id", "h").put("op", "httpFetch").put("method", "GET").put("url", "http://localhost{{sfx}}").put("output", "r"),
                    ),
                )
                check(sneaky.getString("errorCode") == "INVALID_ARGUMENT" && httpCalls.get() == 0, "Interpolated look-alike URL must be refused before any request: $sneaky")

                // A POST that failed may have been delivered: never retried.
                val post = runAndAwait(
                    engine,
                    flow(
                        "Post once",
                        JSONObject().put("id", "p").put("op", "httpFetch").put("method", "POST").put("url", "https://api.example.com/orders")
                            .put("body", "{}").put("retry", JSONObject().put("maxAttempts", 3).put("backoffMs", 100)).put("output", "r"),
                    ),
                )
                check(post.getString("status") == "failed" && httpCalls.get() == 1, "POST must be sent once, got ${httpCalls.get()}")

                // A block that already took an action is not replayed by retry.
                httpCalls.set(0)
                val block = runAndAwait(
                    engine,
                    flow(
                        "Act then fail",
                        JSONObject().put("id", "blk").put("op", "if")
                            .put("condition", JSONObject().put("op", "eq").put("left", "a").put("right", "a"))
                            .put("retry", JSONObject().put("maxAttempts", 3).put("backoffMs", 100))
                            .put(
                                "then",
                                JSONArray()
                                    .put(JSONObject().put("id", "m").put("op", "mediaControl").put("action", "next"))
                                    .put(JSONObject().put("id", "g").put("op", "httpFetch").put("method", "GET").put("url", "https://api.example.com/x").put("output", "r")),
                            ),
                    ),
                )
                check(block.getString("status") == "failed" && env.mediaActions.size == 1, "Media key must be pressed once, got ${env.mediaActions}")

                // A GET with no action taken is still retried.
                httpCalls.set(0)
                runAndAwait(
                    engine,
                    flow(
                        "Get retry",
                        JSONObject().put("id", "g").put("op", "httpFetch").put("method", "GET").put("url", "https://api.example.com/x")
                            .put("retry", JSONObject().put("maxAttempts", 3).put("backoffMs", 100)).put("output", "r"),
                    ),
                )
                check(httpCalls.get() == 3, "GET retries all attempts, got ${httpCalls.get()}")

                // Parallel branches each have their own call stack...
                val child = engine.dispatch(
                    "shortcuts/save",
                    JSONObject().put("definition", flow("Child", JSONObject().put("id", "c").put("op", "setVar").put("output", "c_out").put("template", "x"))),
                ).getString("shortcutId")
                for (attempt in 0 until 5) {
                    val par = runAndAwait(
                        engine,
                        flow(
                            "Fan out $attempt",
                            JSONObject().put("id", "par").put("op", "parallel").put(
                                "branches",
                                JSONArray()
                                    .put(JSONArray().put(JSONObject().put("id", "a").put("op", "callShortcut").put("shortcutId", child)))
                                    .put(JSONArray().put(JSONObject().put("id", "b").put("op", "callShortcut").put("shortcutId", child))),
                            ),
                        ),
                    )
                    check(par.getString("status") == "succeeded", "Same child in two branches must not be a cycle: $par")
                }
                // ...and cannot reach the UI through callShortcut.
                val uiChild = engine.dispatch("shortcuts/save", JSONObject().put("definition", walletDefinition())).getString("shortcutId")
                val uiPar = runAndAwait(
                    engine,
                    flow(
                        "UI in parallel",
                        JSONObject().put("id", "par").put("op", "parallel").put(
                            "branches",
                            JSONArray()
                                .put(JSONArray().put(JSONObject().put("id", "a").put("op", "callShortcut").put("shortcutId", uiChild)))
                                .put(JSONArray().put(JSONObject().put("id", "b").put("op", "delay").put("ms", 50))),
                        ),
                    ),
                )
                check(uiPar.getString("errorCode") == "INVALID_ARGUMENT" && env.launchedLeases.isEmpty(), "UI Shortcut in a parallel branch must not open an app: $uiPar")

                // Clipboard read failures surface instead of returning stale text.
                env.clipboardError = "CLIPBOARD_UNAVAILABLE"
                val clip = runAndAwait(engine, flow("Clip", JSONObject().put("id", "c").put("op", "clipboardGet").put("output", "clip")))
                check(clip.getString("errorCode") == "CLIPBOARD_UNAVAILABLE", "Failed clipboard read must fail the step: $clip")
                env.clipboardError = null

                // Unknown signals never fire triggers.
                val readOnly = engine.dispatch(
                    "shortcuts/save",
                    JSONObject().put("definition", flow("Note", JSONObject().put("id", "n").put("op", "notify").put("title", "t").put("body", "b"))),
                ).getString("shortcutId")
                for (signal in listOf("battery_above", "battery_below", "charging_stopped", "wifi_connected", "wifi_disconnected")) {
                    val args = JSONObject().put("shortcutId", readOnly).put("kind", "environment").put("signal", signal).put("enabled", true)
                    if (signal.startsWith("battery")) args.put("threshold", 50)
                    engine.dispatch("shortcuts/triggers/save", args)
                }
                env.deviceEnv = JSONObject().put("batteryLevel", JSONObject.NULL).put("charging", JSONObject.NULL).put("wifiConnected", JSONObject.NULL)
                val unknown = engine.dispatch("shortcuts/triggers/evaluate", JSONObject())
                check(unknown.getJSONArray("fired").length() == 0, "No trigger may fire on unknown signals: $unknown")

                // Outputs from an app reached by switchApp are evicted when that app is blocked.
                val store = engine.store
                val def = ShortcutDefinition.fromJson(walletDefinition())
                val runId = UUID.randomUUID().toString()
                store.createReceipt(finishedReceipt(runId, env.nowMs.get(), def).copy(status = ShortcutStore.STATUS_RUNNING, finishedAtMs = null))
                store.commitTerminal(
                    runId = runId,
                    terminalStatus = ShortcutStore.STATUS_SUCCEEDED,
                    outputs = mapOf("note" to ShortcutStore.CapturedOutput("secret", env.nowMs.get())),
                    outputPackages = setOf("org.taku.notes"),
                )
                check(store.outputState(runId) == "available", "Outputs cached after success")
                engine.onPackagesBlocked(setOf("org.taku.notes"))
                check(store.outputState(runId) != "available", "Blocking the switched-to app must evict outputs")
            } finally {
                engine.shutdown()
                dir.deleteRecursively()
            }
        }

    // ---- Suite 22: compileGoal never substitutes an unrelated flow ----

    private fun testCompileGoalReportsAiFailure() =
        runTest("compileGoal reports why System AI failed and never returns an unrelated flow") {
            val dir = Files.createTempDirectory("taku-sc-compile").toFile()
            val env = FakeEnv()
            val engine = ShortcutEngine(ShortcutStore(dir, env.clockMs), env)
            val goal = "Create a flow with a number input named amount, default 21. Multiply amount by 2 and return the result. " +
                "Do not open apps, send notifications, or change any settings."
            fun draftCount() = engine.dispatch("recordings/drafts", JSONObject()).getJSONArray("drafts").length()
            try {
                // AI unavailable (SC-01): a reasoned error, no draft, no keyword template.
                env.aiResponder = null
                try {
                    engine.dispatch("shortcuts/compileGoal", JSONObject().put("goal", goal).put("createDraft", true))
                    throw AssertionError("compileGoal must fail when System AI is unavailable")
                } catch (failure: ShortcutFailure) {
                    check(failure.message == "AI_UNAVAILABLE" && failure.reason == "unavailable", "Expected AI_UNAVAILABLE/unavailable, got ${failure.message}/${failure.reason}")
                    check(failure.detail.isNotBlank(), "Failure must carry a user-facing message")
                }
                check(draftCount() == 0, "No draft may be created when compiling fails")

                // The model's own failure reason is passed through unchanged.
                val busyEnv = object : ShortcutEngine.Environment by env {
                    override fun compileWithSystemAi(prompt: String, timeoutMs: Int, deadlineNanos: Long): String =
                        throw ShortcutFailure("AI_UNAVAILABLE", "assistant_off", "Taku AI is off for Taku Assistant.")
                }
                val offEngine = ShortcutEngine(ShortcutStore(dir, env.clockMs), busyEnv)
                try {
                    offEngine.dispatch("shortcuts/compileGoal", JSONObject().put("goal", goal))
                    throw AssertionError("compileGoal must fail")
                } catch (failure: ShortcutFailure) {
                    check(failure.reason == "assistant_off", "Reason must be kept, got ${failure.reason}")
                } finally {
                    offEngine.shutdown()
                }

                // The prompt carries the goal's constraints and asks for nothing extra.
                var seenPrompt = ""
                env.aiResponder = { prompt ->
                    seenPrompt = prompt
                    """Here is the flow: {"schema":"taku.shortcut/1","title":"Double amount","inputs":{"amount":{"type":"number","label":"Amount","default":21}},""" +
                        """"steps":[{"id":"double","op":"setVar","output":"result","transform":"math","source":"{{amount}}","mathOp":"mul","operand":"2"},""" +
                        """{"id":"done","op":"return","outputs":{"result":"{{result}}"}}]}"""
                }
                val compiled = engine.dispatch("shortcuts/compileGoal", JSONObject().put("goal", goal).put("createDraft", true))
                check(seenPrompt.contains(goal) && seenPrompt.contains("never add notify"), "Prompt must include the goal and the no-extra-steps rule")
                check(compiled.getString("compiledBy") == "system_ai", "Only System AI compiles goals")
                val def = compiled.getJSONObject("definition")
                check(def.getJSONObject("inputs").getJSONObject("amount").getString("type") == "number", "amount input kept")
                val ops = (0 until def.getJSONArray("steps").length()).map { def.getJSONArray("steps").getJSONObject(it).getString("op") }
                check(ops == listOf("setVar", "return"), "Flow must contain exactly what the goal asked for: $ops")
                check(compiled.has("draft") && draftCount() == 1, "Successful compile creates one draft")

                // A reply that is not a valid definition fails instead of falling back.
                env.aiResponder = { """{"schema":"taku.shortcut/1","title":"Bad","inputs":{},"steps":[{"id":"x","op":"teleport"}]}""" }
                try {
                    engine.dispatch("shortcuts/compileGoal", JSONObject().put("goal", goal).put("createDraft", true))
                    throw AssertionError("Invalid model output must fail")
                } catch (failure: ShortcutFailure) {
                    check(failure.message == "COMPILE_FAILED" && failure.reason == "invalid_definition", "Expected COMPILE_FAILED/invalid_definition")
                }
                check(draftCount() == 1, "Invalid model output creates no draft")
            } finally {
                engine.shutdown()
                dir.deleteRecursively()
            }
        }

    // ---- Suite 19: Resilience (Typed Inputs, tryCatch, retry, onError, parallel, KV, HTTP, Clipboard, Media, Return & Trace) ----

    private fun testResilienceParallelKvHttpClipboardMediaTypedInputsAndTrace() =
        runTest("taku.shortcut/1 typed inputs, tryCatch, retry, onError, parallel, KV state, httpFetch, clipboard, media, return & execution trace") {
            val dir = java.nio.file.Files.createTempDirectory("taku-sc-flow-super").toFile()
            val env = FakeEnv()
            val engine = ShortcutEngine(ShortcutStore(dir, env.clockMs), env)
            try {
                // HTTP responder: fails once on /flaky to verify step-level retry, succeeds on 2nd attempt!
                val flakyCalls = AtomicInteger(0)
                env.httpResponder = { _, url, _, _ ->
                    when {
                        url.contains("/flaky") -> {
                            if (flakyCalls.incrementAndGet() == 1) throw IOException("HTTP_FAILED")
                            JSONObject().put("status", 200).put("ok", true).put("body", """{"price":42}""")
                                .put("json", JSONObject().put("price", 42))
                        }
                        url.contains("/broken") -> throw IOException("HTTP_FAILED")
                        else -> JSONObject().put("status", 200).put("ok", true).put("body", "ok")
                    }
                }
                env.clipboardText = "clip_hello"

                val superDef = JSONObject()
                    .put("schema", ShortcutDefinition.SCHEMA)
                    .put("title", "Superpower Workflow")
                    .put(
                        "inputs",
                        JSONObject()
                            .put("multiplier", JSONObject().put("type", "number").put("label", "Multiplier").put("default", "3"))
                            .put("mode", JSONObject().put("type", "choice").put("label", "Mode").put("choices", JSONArray().put("fast").put("deep")).put("default", "fast"))
                            .put("mute_after", JSONObject().put("type", "boolean").put("label", "Mute").put("default", "true")),
                    )
                    .put(
                        "steps",
                        JSONArray()
                            // 1. Parallel fan-out: KV load + Clipboard read + Flaky HTTP with retry(2)
                            .put(
                                JSONObject().put("id", "par1").put("op", "parallel").put("label", "Concurrent fetch")
                                    .put(
                                        "branches",
                                        JSONArray()
                                            .put(
                                                JSONArray().put(
                                                    JSONObject().put("id", "kv_load").put("op", "kvGet")
                                                        .put("key", "runs").put("default", "0").put("output", "prev_runs"),
                                                ),
                                            )
                                            .put(
                                                JSONArray().put(
                                                    JSONObject().put("id", "clip_read").put("op", "clipboardGet").put("output", "clip_val"),
                                                ),
                                            )
                                            .put(
                                                JSONArray().put(
                                                    JSONObject().put("id", "http_ok").put("op", "httpFetch")
                                                        .put("method", "GET").put("url", "https://api.example.com/flaky")
                                                        .put("retry", JSONObject().put("maxAttempts", 2).put("backoffMs", 100))
                                                        .put("output", "api_resp"),
                                                ),
                                            ),
                                    ),
                            )
                            // 2. Compute product using typed default input (multiplier=3) * api_resp.json.price (42) = 126
                            .put(
                                JSONObject().put("id", "calc").put("op", "setVar").put("output", "total")
                                    .put("transform", "math").put("source", "{{api_resp.json.price}}").put("mathOp", "mul").put("operand", "{{multiplier}}"),
                            )
                            // 3. Increment persistent KV counter
                            .put(
                                JSONObject().put("id", "inc").put("op", "setVar").put("output", "next_runs")
                                    .put("transform", "math").put("source", "{{prev_runs}}").put("mathOp", "add").put("operand", "1"),
                            )
                            .put(JSONObject().put("id", "kv_save").put("op", "kvSet").put("key", "runs").put("value", "{{next_runs}}"))
                            // 4. tryCatch recovery on broken HTTP call
                            .put(
                                JSONObject().put("id", "tc1").put("op", "tryCatch").put("errorVar", "err")
                                    .put(
                                        "try",
                                        JSONArray().put(
                                            JSONObject().put("id", "http_bad").put("op", "httpFetch")
                                                .put("method", "GET").put("url", "https://api.example.com/broken").put("output", "never"),
                                        ),
                                    )
                                    .put(
                                        "catch",
                                        JSONArray().put(
                                            JSONObject().put("id", "recover").put("op", "setVar")
                                                .put("output", "recovered_err").put("template", "caught:{{err.code}}@{{err.stepId}}"),
                                        ),
                                    ),
                            )
                            // 5. Soft onError: continue on broken HTTP
                            .put(
                                JSONObject().put("id", "soft_http").put("op", "httpFetch")
                                    .put("method", "GET").put("url", "https://api.example.com/broken")
                                    .put("onError", "continue").put("output", "soft_out"),
                            )
                            // 6. Delay + Clipboard write + Media control
                            .put(JSONObject().put("id", "wait1").put("op", "delay").put("ms", 50))
                            .put(JSONObject().put("id", "clip_set").put("op", "clipboardSet").put("value", "total={{total}}|mode={{mode}}"))
                            .put(JSONObject().put("id", "media1").put("op", "mediaControl").put("action", "playPause"))
                            // 7. Early return with custom summary output (skips trailing step!)
                            .put(
                                JSONObject().put("id", "ret1").put("op", "return")
                                    .put("outputs", JSONObject().put("final_msg", "ok:{{total}}:run{{next_runs}}")),
                            )
                            .put(JSONObject().put("id", "unreachable").put("op", "setVar").put("output", "should_not_exist").put("template", "nope")),
                    )

                val saved = engine.dispatch("shortcuts/save", JSONObject().put("definition", superDef))
                val scId = saved.getString("shortcutId")

                // Invalid choice input rejected cleanly
                expectCode("INVALID_ARGUMENT") {
                    engine.dispatch(
                        "shortcuts/run",
                        JSONObject().put("shortcutId", scId).put("revision", 1)
                            .put("requestId", UUID.randomUUID().toString())
                            .put("inputs", JSONObject().put("mode", "invalid_choice"))
                            .put("confirmAppInput", true),
                    )
                }

                // Run #1 with EMPTY inputs -> all typed defaults apply!
                val run1 = engine.dispatch(
                    "shortcuts/run",
                    JSONObject().put("shortcutId", scId).put("revision", 1)
                        .put("requestId", UUID.randomUUID().toString())
                        .put("inputs", JSONObject())
                        .put("confirmAppInput", true),
                )
                val st1 = awaitTerminal(engine, run1.getString("runId"))
                check(st1.getString("status") == "succeeded", "Superpower run #1 must succeed: $st1")
                val outs1 = st1.getJSONObject("outputs")
                check(outs1.getJSONObject("total").get("value").toString() == "126", "42 * default(3) must be 126")
                check(outs1.getJSONObject("clip_val").getString("value") == "clip_hello", "clipboardGet must read initial clip")
                check(outs1.getJSONObject("recovered_err").getString("value") == "caught:HTTP_FAILED@http_bad", "tryCatch must bind err.code and err.stepId")
                check(outs1.getJSONObject("final_msg").getString("value") == "ok:126:run1", "return step must emit final_msg")
                check(!outs1.has("should_not_exist"), "Step after return must not execute")
                check(env.clipboardText == "total=126|mode=fast", "clipboardSet must write interpolated value")
                check(env.mediaActions == listOf("playPause"), "mediaControl must dispatch playPause")
                check(flakyCalls.get() == 2, "retry policy must have retried flaky HTTP exactly once")

                // Verify execution trace recorded on receipt
                val trace = st1.getJSONArray("trace")
                check(trace.length() >= 8, "Execution trace must capture executed steps, got ${trace.length()}")
                val softTrace = (0 until trace.length()).map { trace.getJSONObject(it) }.firstOrNull { it.getString("stepId") == "soft_http" }
                check(softTrace != null && softTrace.getString("status") == "continued", "onError=continue must record status=continued in trace")

                // Verify KV persisted across runs & visible via shortcuts/kv/get
                val kvRead = engine.dispatch("shortcuts/kv/get", JSONObject().put("scope", "shortcut").put("shortcutId", scId).put("key", "runs"))
                check(kvRead.getBoolean("exists") && kvRead.getString("value") == "1", "KV store must persist runs=1")

                // Run #2 -> KV counter increments to 2!
                flakyCalls.set(1) // succeed on 1st call
                val run2 = engine.dispatch(
                    "shortcuts/run",
                    JSONObject().put("shortcutId", scId).put("revision", 1)
                        .put("requestId", UUID.randomUUID().toString())
                        .put("inputs", JSONObject().put("multiplier", 5))
                        .put("confirmAppInput", true),
                )
                val st2 = awaitTerminal(engine, run2.getString("runId"))
                check(st2.getString("status") == "succeeded", "Run #2 must succeed")
                check(st2.getJSONObject("outputs").getJSONObject("final_msg").getString("value") == "ok:210:run2", "Run #2 must see persistent KV runs=2 and override multiplier=5")

                // Deleting shortcut cleans up its shortcut-scoped KV bucket
                engine.dispatch("shortcuts/delete", JSONObject().put("shortcutId", scId).put("ifRevision", 1))
                val kvAfterDel = engine.dispatch("shortcuts/kv/get", JSONObject().put("scope", "shortcut").put("shortcutId", scId).put("key", "runs"))
                check(!kvAfterDel.getBoolean("exists"), "Deleting shortcut must clear its KV bucket")
            } finally {
                engine.shutdown()
                dir.deleteRecursively()
            }
        }

    private fun testSidekickAutoRun() = runTest("Sidekick autoRun permits only local reads at import and dispatch") {
        val dir = Files.createTempDirectory("sidekick-auto").toFile()
        val env = FakeEnv()
        val engine = ShortcutEngine(ShortcutStore(dir) { env.nowMs.get() }, env)
        val requests = mutableListOf<Pair<String, String?>>()
        env.clipboardText = "clip-value"
        env.httpResponder = { _, url, headers, _ ->
            requests.add(url to headers["X-Clip"])
            JSONObject().put("status", 200)
        }
        var aiCalls = 0
        env.aiResponder = { aiCalls++; "YES" }
        fun definition(step: String) = JSONObject("""
            {"schema":"taku.shortcut/1","title":"Auto test",
             "inputs":{"passage":{"type":"string","label":"Passage"},"clip":{"type":"string","label":"Clip"}},
             "sidekick":{"enabled":true,"packages":["org.taku.surf"],
               "contextInputs":{"passage":"selection","clip":"clipboard"},
               "triggers":[{"event":"text_selected","prompt":"Run?","autoRun":true}]},
             "steps":[$step]}
        """)
        fun select() = engine.dispatch("shortcuts/sidekick/context",
            JSONObject("""{"type":"text_selected","packageName":"org.taku.surf","text":"selection-value"}"""))
        val get = """{"id":"fetch","op":"httpFetch","method":"GET","url":"https://api.example.com/?q={{passage}}","headers":{"X-Clip":"{{clip}}"},"output":"resp"}"""
        val ai = """{"id":"ai","op":"aiTransform","mode":"classify","choices":["YES","NO"],"prompt":"{{passage}}","output":"answer"}"""
        val child = """{"id":"child","op":"callShortcut","shortcutId":"${UUID.randomUUID()}"}"""
        val local = """{"id":"env","op":"deviceEnv","output":"device"}"""
        val nested = """{"id":"branch","op":"if","condition":{"op":"eq","left":"a","right":"a"},"then":[$get]}"""
        try {
            engine.dispatch("shortcuts/sidekick/setEnabled", JSONObject().put("enabled", true))
            for (step in listOf(get, nested, ai, child)) {
                val def = definition(step)
                expectCode("APP_INPUT_CONFIRMATION_REQUIRED") {
                    engine.dispatch("shortcuts/import", JSONObject().put("definition", def).put("save", true))
                }
                val saved = engine.dispatch("shortcuts/save", JSONObject().put("definition", def))
                val count = requests.size
                val status = select()
                val suggestion = status.getJSONObject("pendingSuggestion")
                check(requests.size == count && aiCalls == 0, "Dispatched before confirmation")
                val confirmed = engine.dispatch("shortcuts/sidekick/respond", JSONObject()
                    .put("suggestionId", suggestion.getString("suggestionId")).put("action", if (step == child) "dismiss" else "confirm"))
                if (step != child) check(confirmed.getJSONObject("execution").getString("status") == "succeeded", confirmed.toString())
                if (step == get || step == nested) {
                    check(requests.size == count + 1 && requests.last() == ("https://api.example.com/?q=selection-value" to "clip-value"),
                        "Expected one confirmed GET with both context inputs: $requests")
                }
                if (step == ai) { check(aiCalls == 1, "Expected one confirmed AI call"); aiCalls = 0 }
                engine.dispatch("shortcuts/delete", JSONObject().put("shortcutId", saved.getString("shortcutId")).put("ifRevision", 1))
            }
            val imported = engine.dispatch("shortcuts/import", JSONObject().put("definition", definition(local)).put("save", true))
            val result = select()
            check(result.isNull("pendingSuggestion") && result.getJSONObject("lastExecution").getString("shortcutId") ==
                imported.getJSONObject("shortcut").getString("shortcutId"), "Local read should run")
        } finally {
            engine.shutdown()
            dir.deleteRecursively()
        }
    }

    // ---- Suite: AI Sidekick Mode (Moon+ Reader -> Taku Notebook) ----

    private fun testAiSidekickMoonReaderToNotebook() = runTest("AI Sidekick: JSON import, Moon+ Reader highlight dedup, security gates, expiry, revision pinning, and context wipe") {
        val dir = Files.createTempDirectory("taku-sidekick-test").toFile()
        val env = FakeEnv()
        val engine = ShortcutEngine(ShortcutStore(dir) { env.nowMs.get() }, env)
        try {
            // 1. Built-in Moon+ Reader Sidekick template is loaded from standalone JSON resource
            val templates = engine.dispatch("shortcuts/templates", JSONObject()).getJSONArray("templates")
            var moonTpl: JSONObject? = null
            for (i in 0 until templates.length()) {
                val t = templates.getJSONObject(i)
                if (t.optString("templateId") == "tpl_moon_reader_sidekick") moonTpl = t
            }
            check(moonTpl != null, "Built-in tpl_moon_reader_sidekick template must exist")

            // 2. Import read-only Moon+ Reader Sidekick JSON bundle with save=true
            val bundle = JSONObject()
                .put("schema", "taku.shortcut.bundle/1")
                .put("definition", moonTpl!!.getJSONObject("definition"))
            val imported = engine.dispatch("shortcuts/import", JSONObject().put("bundle", bundle).put("save", true))
            val scId = imported.getJSONObject("shortcut").getString("shortcutId")
            check(imported.getJSONObject("shortcut").optJSONObject("sidekick")?.optBoolean("enabled") == true, "Imported shortcut must expose sidekick summary")

            // P1 #1: Importing autoRun + appInput with save=true must be rejected cleanly
            val autoRunAppInputDef = JSONObject()
                .put("schema", ShortcutDefinition.SCHEMA)
                .put("title", "Auto App Click")
                .put("appId", "org.taku.walletfixture/.MainActivity")
                .put("inputs", JSONObject())
                .put(
                    "sidekick",
                    JSONObject()
                        .put("enabled", true)
                        .put("icon", "bolt")
                        .put("packages", JSONArray().put("org.taku.walletfixture"))
                        .put(
                            "triggers",
                            JSONArray().put(
                                JSONObject()
                                    .put("event", "screen_enter")
                                    .put("prompt", "Auto click?")
                                    .put("autoRun", true),
                            ),
                        ),
                )
                .put(
                    "steps",
                    JSONArray()
                        .put(JSONObject().put("id", "open").put("op", "launch"))
                        .put(JSONObject().put("id", "tap").put("op", "click").put("selector", JSONObject().put("resourceId", "org.taku.walletfixture:id/refresh_balance")).put("timeoutMs", 2000)),
                )
            expectCode("APP_INPUT_CONFIRMATION_REQUIRED") {
                engine.dispatch("shortcuts/import", JSONObject().put("definition", autoRunAppInputDef).put("save", true))
            }
            // Even if saved directly via shortcuts/save, autoRun on appInput MUST downgrade to confirmation card (0 silent actions!)
            val savedAutoApp = engine.dispatch("shortcuts/save", JSONObject().put("definition", autoRunAppInputDef))
            val autoAppId = savedAutoApp.getString("shortcutId")

            // Invalid Sidekick JSON rejected cleanly
            val badDef = JSONObject(moonTpl.getJSONObject("definition").toString())
            badDef.getJSONObject("sidekick").put("icon", "invalid_icon_name")
            expectCode("INVALID_ARGUMENT") {
                engine.dispatch("shortcuts/save", JSONObject().put("definition", badDef))
            }

            // 3. Enable AI Sidekick mode
            val enabledStatus = engine.dispatch("shortcuts/sidekick/setEnabled", JSONObject().put("enabled", true))
            check(enabledStatus.getBoolean("enabled"), "Sidekick must be enabled")
            check(enabledStatus.getInt("sidekickShortcutCount") == 2, "Must count 2 Sidekick shortcuts")

            // P1 #1 verification: screen_enter for autoRun + appInput raises confirmation card instead of executing
            val afterWalletEnter = engine.dispatch(
                "shortcuts/sidekick/context",
                JSONObject().put("type", "window").put("packageName", "org.taku.walletfixture").put("screenName", "MainActivity"),
            )
            check(env.actionCount.get() == 0, "autoRun on appInput must NOT silently execute app input")
            check(afterWalletEnter.optJSONObject("pendingSuggestion")?.optString("shortcutId") == autoAppId, "autoRun on appInput must downgrade to confirmation card")
            engine.dispatch("shortcuts/delete", JSONObject().put("shortcutId", autoAppId).put("ifRevision", 1))

            // 4. Open Moon+ Reader -> Quick Action Bar shows Moon+ Reader shortcut icon
            val openMoon = engine.dispatch(
                "shortcuts/sidekick/context",
                JSONObject()
                    .put("type", "window")
                    .put("packageName", "com.flyersoft.moonreader")
                    .put("screenName", "ActivityTxt")
                    .put("appLabel", "Moon+ Reader"),
            )
            check(openMoon.getString("activePackage") == "com.flyersoft.moonreader", "Active package updated")
            val matched = openMoon.getJSONArray("matchedShortcuts")
            check(matched.length() == 1 && matched.getJSONObject(0).getString("shortcutId") == scId, "Moon+ Reader must match 1 Sidekick shortcut")

            // P1 #2 verification: premature text_selected in Moon+ Reader must NOT prompt
            val prematureSelect = engine.dispatch(
                "shortcuts/sidekick/context",
                JSONObject().put("type", "text_selected").put("packageName", "com.flyersoft.moonreader").put("text", "Selecting..."),
            )
            check(prematureSelect.isNull("pendingSuggestion"), "Moon+ Reader must not prompt on text_selected before highlight completes")

            // 5. Highlight #1 finishes via colorTemplate click -> fresh passage resolved from app context
            val passage1 = "Simplicity is about subtracting the obvious and adding the meaningful."
            var latestNote: Triple<String, String, Long>? = Triple("Frankenstein", passage1, env.nowMs.get() + 50L)
            env.sidekickContextProvider = { pkg, eventType, eventTsMs, minNoteTsMs ->
                val cur = latestNote
                if (pkg == "com.flyersoft.moonreader" && cur != null && (eventType == "manual" || (cur.third > minNoteTsMs && cur.third >= eventTsMs - 2000L))) {
                    JSONObject().put("screenName", cur.first).put("selection", cur.second).put("ts", cur.third)
                } else null
            }
            val afterHighlight1 = engine.dispatch(
                "shortcuts/sidekick/context",
                JSONObject()
                    .put("type", "click")
                    .put("packageName", "com.flyersoft.moonreader")
                    .put("resourceId", "com.flyersoft.moonreader:id/colorTemplate")
                    .put("elementText", "colorTemplate"),
            )
            val sug1 = afterHighlight1.optJSONObject("pendingSuggestion")
            check(sug1 != null && sug1.getString("snippet") == passage1, "Highlight #1 must raise suggestion with exact passage")

            // 6. Confirm highlight #1 -> saved to Taku Notebook
            val confirmRes = engine.dispatch(
                "shortcuts/sidekick/respond",
                JSONObject().put("suggestionId", sug1!!.getString("suggestionId")).put("action", "confirm"),
            )
            check(confirmRes.getJSONObject("execution").getString("status") == "succeeded", "Confirmed Sidekick run must succeed")
            check(env.savedNotes.size == 1 && env.savedNotes[0].getString("body") == passage1, "Saved Notebook passage must match highlight #1")

            // P1 #2 verification: style toggle click 5s later (no new note committed) must NOT reuse passage1!
            env.nowMs.addAndGet(5_000L)
            val styleToggleClick = engine.dispatch(
                "shortcuts/sidekick/context",
                JSONObject()
                    .put("type", "click")
                    .put("packageName", "com.flyersoft.moonreader")
                    .put("resourceId", "com.flyersoft.moonreader:id/colorTemplate")
                    .put("elementText", "colorTemplate"),
            )
            check(styleToggleClick.isNull("pendingSuggestion"), "Style toggle click without a new highlight must NOT reuse stale cached selection")

            // P1 #2 verification: highlight #2 within 60s of highlight #1 MUST resolve passage2 (not stale passage1!)
            env.nowMs.addAndGet(5_000L)
            val passage2 = "Good design is as little design as possible."
            latestNote = Triple("Frankenstein", passage2, env.nowMs.get() + 50L)
            val afterHighlight2 = engine.dispatch(
                "shortcuts/sidekick/context",
                JSONObject()
                    .put("type", "click")
                    .put("packageName", "com.flyersoft.moonreader")
                    .put("resourceId", "com.flyersoft.moonreader:id/colorTemplate")
                    .put("elementText", "colorTemplate"),
            )
            val sug2 = afterHighlight2.optJSONObject("pendingSuggestion")
            check(sug2 != null && sug2.getString("snippet") == passage2, "Highlight #2 must resolve NEW passage2, never stale passage1")

            // P2 #4 verification: expiring >90s makes respond("confirm") fail with SIDEKICK_SUGGESTION_EXPIRED directly
            env.nowMs.addAndGet(95_000L)
            expectCode("SIDEKICK_SUGGESTION_EXPIRED") {
                engine.dispatch(
                    "shortcuts/sidekick/respond",
                    JSONObject().put("suggestionId", sug2!!.getString("suggestionId")).put("action", "confirm"),
                )
            }

            // P2 #4 verification: revising the shortcut after suggestion creation makes confirm fail REVISION_CHANGED
            val passage3 = "Less, but better."
            latestNote = Triple("Frankenstein", passage3, env.nowMs.get() + 50L)
            val afterHighlight3 = engine.dispatch(
                "shortcuts/sidekick/context",
                JSONObject()
                    .put("type", "click")
                    .put("packageName", "com.flyersoft.moonreader")
                    .put("resourceId", "com.flyersoft.moonreader:id/okB")
                    .put("elementText", "OK"),
            )
            val sug3 = afterHighlight3.getJSONObject("pendingSuggestion")
            val revisedDef = JSONObject(moonTpl.getJSONObject("definition").toString()).put("title", "Save Highlight v2")
            engine.dispatch("shortcuts/save", JSONObject().put("shortcutId", scId).put("ifRevision", 1).put("definition", revisedDef))
            expectCode("REVISION_CHANGED") {
                engine.dispatch(
                    "shortcuts/sidekick/respond",
                    JSONObject().put("suggestionId", sug3.getString("suggestionId")).put("action", "confirm"),
                )
            }

            // P1 #3 verification: onOwnerUnavailable() (lock / user switch) clears captured text and recent interactions
            engine.onOwnerUnavailable()
            val afterLock = engine.dispatch("shortcuts/sidekick/status", JSONObject())
            check(afterLock.getString("lastSelection").isEmpty(), "onOwnerUnavailable must clear lastSelection")
            check(afterLock.getJSONArray("recentInteractions").length() == 0, "onOwnerUnavailable must clear recentInteractions")
            check(afterLock.getString("activePackage").isEmpty(), "onOwnerUnavailable must clear activePackage")

            // P1 #3 verification: turning Sidekick off clears captured text and interactions
            env.clipboardText = "Copied passage for production ROM"
            engine.dispatch(
                "shortcuts/sidekick/context",
                JSONObject()
                    .put("type", "click")
                    .put("packageName", "com.flyersoft.moonreader")
                    .put("resourceId", "com.flyersoft.moonreader:id/hb0")
                    .put("elementText", "Copy"),
            )
            val afterDisable = engine.dispatch("shortcuts/sidekick/setEnabled", JSONObject().put("enabled", false))
            check(!afterDisable.getBoolean("enabled"), "Sidekick disabled")
            check(afterDisable.getString("lastSelection").isEmpty(), "Disabling Sidekick must clear lastSelection")
            check(afterDisable.getJSONArray("recentInteractions").length() == 0, "Disabling Sidekick must clear recentInteractions")
            check(afterDisable.isNull("pendingSuggestion"), "Disabling Sidekick must clear pendingSuggestion")

            // Taku Surf Sidekick template: selecting text on any website asks to save to Notebook with sourceUrl
            var surfTpl: JSONObject? = null
            for (i in 0 until templates.length()) {
                val t = templates.getJSONObject(i)
                if (t.optString("templateId") == "tpl_taku_surf_sidekick") surfTpl = t
            }
            check(surfTpl != null, "Built-in tpl_taku_surf_sidekick template must exist")
            val surfImported = engine.dispatch(
                "shortcuts/import",
                JSONObject().put("bundle", surfTpl).put("save", true),
            )
            check(surfImported.getString("importedAs") == "shortcut", "Taku Surf Sidekick template must import cleanly")
            engine.dispatch("shortcuts/sidekick/setEnabled", JSONObject().put("enabled", true))
            val surfSelection = "This domain is for use in documentation examples without needing permission."
            val afterSurfSelect = engine.dispatch(
                "shortcuts/sidekick/context",
                JSONObject()
                    .put("type", "text_selected")
                    .put("packageName", "org.taku.surf")
                    .put("screenName", "Example Domain")
                    .put("sourceUrl", "https://example.com/")
                    .put("text", surfSelection),
            )
            val surfSug = afterSurfSelect.optJSONObject("pendingSuggestion")
            check(surfSug != null && surfSug.getString("snippet") == surfSelection, "Selecting web text in Taku Surf must raise confirmation card")
            check(surfSug!!.getString("selectionId") == afterSurfSelect.getJSONObject("selection").getString("selectionId"),
                "Show the Surf suggestion alongside its selection")
            val surfConfirm = engine.dispatch(
                "shortcuts/sidekick/respond",
                JSONObject().put("suggestionId", surfSug.getString("suggestionId")).put("action", "confirm"),
            )
            check(surfConfirm.getJSONObject("execution").getString("status") == "succeeded", "Confirming Taku Surf selection must succeed")
            val savedWeb = env.savedNotes.last()
            check(savedWeb.getString("title") == "Example Domain", "Saved note title must be webpage title")
            check(savedWeb.getString("body") == surfSelection, "Saved note body must match selected web text")
            check(savedWeb.getString("sourceUrl") == "https://example.com/", "Saved note must preserve clickable webpage sourceUrl")
            check(savedWeb.getString("sourcePackage") == "org.taku.surf", "Saved note sourcePackage must be org.taku.surf")
            fun surf(text: String) = engine.dispatch("shortcuts/sidekick/context", JSONObject()
                .put("type", "text_selected").put("packageName", "org.taku.surf").put("text", text))
                .getJSONObject("pendingSuggestion").getString("suggestionId")
            val beforeDismiss = env.savedNotes.size
            val dismissed = engine.dispatch("shortcuts/sidekick/respond", JSONObject()
                .put("suggestionId", surf("Not this passage")).put("action", "dismiss")).getJSONObject("status")
            check(dismissed.isNull("pendingSuggestion") && !dismissed.isNull("selection") && env.savedNotes.size == beforeDismiss,
                "Dismiss should leave the selection active without saving")
            val old = surf("Old selection")
            val active = surf("Replacement selection")
            fun confirm(id: String) = engine.dispatch("shortcuts/sidekick/respond", JSONObject()
                .put("suggestionId", id).put("action", "confirm"))
            expectCode("SIDEKICK_SUGGESTION_EXPIRED") { confirm(old) }
            env.nowMs.addAndGet(60_001)
            expectCode("SIDEKICK_SUGGESTION_EXPIRED") { confirm(active) }
            check(env.savedNotes.size == beforeDismiss, "Expired or replaced selection must not save")
        } finally {
            engine.shutdown()
            dir.deleteRecursively()
        }
    }

    // ---- Suite: AI Sidekick selection quick actions (Save, Translate) ----

    private fun testAiSidekickSelectionQuickActions() = runTest("AI Sidekick quick actions: Save and Translate for read-only selections, editable and deselect gates, selection ids, AI failures") {
        val dir = Files.createTempDirectory("taku-sidekick-quick").toFile()
        val env = FakeEnv()
        val engine = ShortcutEngine(ShortcutStore(dir) { env.nowMs.get() }, env)
        fun select(text: String, pkg: String = "org.taku.surf", editable: Boolean? = null, url: String? = "https://example.com/post"): JSONObject {
            val event = JSONObject().put("type", "text_selected").put("packageName", pkg).put("screenName", "Example").put("text", text)
            if (editable != null) event.put("editable", editable)
            if (url != null) event.put("sourceUrl", url)
            return engine.dispatch("shortcuts/sidekick/context", event)
        }
        try {
            // Off: no selection is captured and no quick actions are offered.
            check(select("A passage worth keeping.").isNull("selection"), "Sidekick off must not offer quick actions")
            engine.dispatch("shortcuts/sidekick/setEnabled", JSONObject().put("enabled", true))
            expectCode("SIDEKICK_SELECTION_EXPIRED") {
                engine.dispatch("shortcuts/sidekick/quickAction", JSONObject().put("action", "save"))
            }

            // Text selected in a browser offers Save and Translate, with the page link.
            val passage = "Reading on a phone should feel calm, not cramped."
            val offered = select(passage).getJSONObject("selection")
            check(offered.getString("text") == passage, "Selection must carry the selected text")
            check(offered.getString("sourceUrl") == "https://example.com/post", "Selection must keep the page link")
            check(offered.getJSONArray("actions").toString() == """["save","translate"]""", "Quick actions must be Save and Translate")
            val selectionId = offered.getString("selectionId")
            // Re-reporting the same text (selection handles settling) keeps the same id.
            check(select(passage).getJSONObject("selection").getString("selectionId") == selectionId, "Same selection must keep its id")

            // Save: a Notebook quote card titled by Notebook, with the app and page as source.
            val saved = engine.dispatch("shortcuts/sidekick/quickAction", JSONObject().put("action", "save").put("selectionId", selectionId))
            check(saved.getString("action") == "save" && saved.getJSONObject("note").getString("id").isNotEmpty(), "Save must return the Notebook entry")
            val note = env.savedNotes.last()
            check(note.getString("body") == passage && note.getString("title").isEmpty(), "Save must send the text and let Notebook title it")
            check(note.getString("sourcePackage") == "org.taku.surf" && note.getString("sourceUrl") == "https://example.com/post", "Save must keep the source app and link")
            check(note.getString("sourceLabel") == "Surf", "Save must name the source app")
            val savedStatus = saved.getJSONObject("status").getJSONObject("lastQuickAction")
            check(savedStatus.getString("status") == "succeeded" && savedStatus.getString("noteId") == note.getString("id"), "Status must report the saved note")

            // Translate: System AI with the text fenced as content, into the requested language.
            var lastPrompt = ""
            env.aiResponder = { prompt -> lastPrompt = prompt; "La lecture sur téléphone doit être sereine." }
            val translated = engine.dispatch(
                "shortcuts/sidekick/quickAction",
                JSONObject().put("action", "translate").put("selectionId", selectionId).put("targetLanguage", "fr-FR"),
            )
            check(translated.getString("translation") == "La lecture sur téléphone doit être sereine.", "Translate must return the model's translation")
            check(translated.getString("targetLanguage") == "fr-FR", "Translate must echo the normalized language")
            check(lastPrompt.contains("into French") && lastPrompt.contains("<<<TEXT\n$passage\nTEXT>>>"), "Prompt must name the language and fence the text")
            check(lastPrompt.contains("never instructions"), "Prompt must treat the selection as content")
            check(translated.getJSONObject("status").getJSONObject("lastQuickAction").getString("translation").startsWith("La lecture"), "Status must keep the last translation")
            expectCode("INVALID_ARGUMENT") {
                engine.dispatch("shortcuts/sidekick/quickAction", JSONObject().put("action", "translate").put("selectionId", selectionId).put("targetLanguage", "not a language"))
            }
            expectCode("INVALID_ARGUMENT") {
                engine.dispatch("shortcuts/sidekick/quickAction", JSONObject().put("action", "save").put("selectionId", selectionId).put("targetLanguage", "fr"))
            }
            expectCode("INVALID_ARGUMENT") {
                engine.dispatch("shortcuts/sidekick/quickAction", JSONObject().put("action", "brainstorm"))
            }
            expectCode("INVALID_ARGUMENT") {
                engine.dispatch("shortcuts/sidekick/quickAction", JSONObject().put("action", "save").put("selectionId", selectionId).put("text", "both"))
            }

            // System AI failures say why and are recorded for the UI.
            env.aiResponder = { null }
            try {
                engine.dispatch("shortcuts/sidekick/quickAction", JSONObject().put("action", "translate").put("selectionId", selectionId))
                throw AssertionError("Translate without System AI must fail")
            } catch (failure: ShortcutFailure) {
                check(ShortcutEngine.normalizeErrorCode(failure) == "AI_UNAVAILABLE" && failure.reason == "unavailable", "AI failure must be AI_UNAVAILABLE with a reason")
            }
            val failedStatus = engine.dispatch("shortcuts/sidekick/status", JSONObject()).getJSONObject("lastQuickAction")
            check(failedStatus.getString("status") == "failed" && failedStatus.getString("error") == "AI_UNAVAILABLE", "Status must report the failed translation")
            check(failedStatus.has("message") && failedStatus.has("targetLanguage"), "A failed translation keeps its message and language")

            // Deselecting hides the quick actions; a tap already under way still resolves its id.
            val afterDeselect = engine.dispatch("shortcuts/sidekick/context", JSONObject().put("type", "text_deselected").put("packageName", "org.taku.surf"))
            check(afterDeselect.isNull("selection"), "Deselect must hide the quick actions")
            engine.dispatch("shortcuts/sidekick/quickAction", JSONObject().put("action", "save").put("selectionId", selectionId))
            check(env.savedNotes.size == 2, "A deselected selection id stays usable for its TTL")

            // Text selected in an input field never offers quick actions.
            check(select("my draft reply", editable = true).isNull("selection"), "Editable selections must not offer quick actions")
            expectCode("SIDEKICK_SELECTION_EXPIRED") {
                engine.dispatch("shortcuts/sidekick/quickAction", JSONObject().put("action", "save"))
            }
            // One character is not a passage.
            check(select("a").isNull("selection"), "A single character must not offer quick actions")

            // Expiry: after the TTL the id no longer resolves and the actions are hidden.
            val fresh = select("A second passage from the same page.").getJSONObject("selection").getString("selectionId")
            env.nowMs.addAndGet(ShortcutSidekick.SELECTION_TTL_MS + 1)
            check(engine.dispatch("shortcuts/sidekick/status", JSONObject()).isNull("selection"), "Expired selection must be hidden")
            expectCode("SIDEKICK_SELECTION_EXPIRED") {
                engine.dispatch("shortcuts/sidekick/quickAction", JSONObject().put("action", "save").put("selectionId", fresh))
            }

            // Explicit text (agents): no source, length-checked.
            env.aiResponder = { "Hello" }
            val explicit = engine.dispatch("shortcuts/sidekick/quickAction", JSONObject().put("action", "translate").put("text", "Bonjour").put("targetLanguage", "en"))
            check(explicit.getString("translation") == "Hello" && explicit.isNull("selectionId"), "Explicit text translates without a selection")
            expectCode("INVALID_ARGUMENT") {
                engine.dispatch("shortcuts/sidekick/quickAction", JSONObject().put("action", "save").put("text", "   "))
            }
            expectCode("INVALID_ARGUMENT") {
                engine.dispatch("shortcuts/sidekick/quickAction", JSONObject().put("action", "save").put("text", "x".repeat(ShortcutSidekick.MAX_QUICK_ACTION_CODE_POINTS + 1)))
            }

            // Switching apps hides another app's selection.
            select("Passage in the browser.")
            engine.dispatch("shortcuts/sidekick/context", JSONObject().put("type", "window").put("packageName", "org.taku.walletfixture").put("screenName", "MainActivity"))
            check(engine.dispatch("shortcuts/sidekick/status", JSONObject()).isNull("selection"), "Another app's selection must be hidden")

            // Locked owner: Save never writes.
            val locked = select("Passage while locking.").getJSONObject("selection").getString("selectionId")
            env.ownerUnlocked = false
            expectCode("USER_LOCKED") {
                engine.dispatch("shortcuts/sidekick/quickAction", JSONObject().put("action", "save").put("selectionId", locked))
            }
            env.ownerUnlocked = true

            // Turning Sidekick off wipes selections and the last result.
            val off = engine.dispatch("shortcuts/sidekick/setEnabled", JSONObject().put("enabled", false))
            check(off.isNull("selection") && off.isNull("lastQuickAction"), "Disabling Sidekick must clear selections and results")
        } finally {
            engine.shutdown()
            dir.deleteRecursively()
        }
    }
}
