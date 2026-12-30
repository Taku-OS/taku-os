package org.agentos.lab

import java.io.IOException
import java.nio.charset.StandardCharsets
import org.json.JSONArray
import org.json.JSONObject

/**
 * `taku.shortcut/1` portable definition model, strict validator, and effect derivation.
 *
 * Supports typed inputs with defaults/choices, multi-app chaining (`switchApp`), structured
 * control flow (`if`, `repeat`, `tryCatch`, `parallel`, `delay`, `return`, `callShortcut`),
 * step-level resilience (`retry`, `onError`, `fallbackSelectors`, `heal`), persistent state
 * (`kvGet`/`kvSet`), device/OS actions (`deviceEnv`, `settingGet`/`settingSet`,
 * `clipboardGet`/`clipboardSet`, `mediaControl`), network JSON (`httpFetch`), Taku Memory
 * (`memorySearch`), on-device System AI (`aiTransform`), and ambient notifications (`notify`).
 *
 * Portable documents carry zero grants, run results, or sample inputs.
 */
internal data class ShortcutDefinition(
    val schema: String = SCHEMA,
    val title: String,
    val appId: String = "",
    val packageName: String = "",
    val normalizedComponent: String = "",
    val inputs: Map<String, InputSpec> = emptyMap(),
    val steps: List<Step>,
    val sidekick: SidekickConfig? = null,
) {
    data class SidekickTrigger(
        val event: String, // "text_selected" | "click" | "text_changed" | "screen_enter" | "content_match"
        val selector: Selector? = null,
        val textContains: String? = null,
        val minLength: Int = 1,
        val prompt: String,
        val confirmLabel: String = "Run",
        val autoRun: Boolean = false,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("event", event)
            if (selector != null) put("selector", selector.toJson())
            if (textContains != null) put("textContains", textContains)
            if (minLength != 1) put("minLength", minLength)
            put("prompt", prompt)
            if (confirmLabel != "Run") put("confirmLabel", confirmLabel)
            if (autoRun) put("autoRun", true)
        }
    }

    data class SidekickConfig(
        val enabled: Boolean = true,
        val icon: String = "sparkles",
        val shortLabel: String = "",
        val packages: List<String> = emptyList(),
        val screens: List<String> = emptyList(),
        val triggers: List<SidekickTrigger> = emptyList(),
        val contextInputs: Map<String, String> = emptyMap(),
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("enabled", enabled)
            put("icon", icon)
            if (shortLabel.isNotEmpty()) put("shortLabel", shortLabel)
            if (packages.isNotEmpty()) put("packages", JSONArray(packages))
            if (screens.isNotEmpty()) put("screens", JSONArray(screens))
            if (triggers.isNotEmpty()) {
                put("triggers", JSONArray().apply { triggers.forEach { put(it.toJson()) } })
            }
            if (contextInputs.isNotEmpty()) {
                val mapObj = JSONObject()
                for ((k, v) in contextInputs) mapObj.put(k, v)
                put("contextInputs", mapObj)
            }
        }
    }
    enum class Effect(val wire: String) {
        READ("read"),
        APP_INPUT("appInput"),
    }

    enum class ErrorPolicy(val wire: String) {
        FAIL("fail"),
        CONTINUE("continue");

        companion object {
            fun fromWire(value: String): ErrorPolicy =
                values().firstOrNull { it.wire == value } ?: throw IOException("INVALID_ARGUMENT")
        }
    }

    data class RetryPolicy(
        val maxAttempts: Int = 2,
        val backoffMs: Int = 300,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("maxAttempts", maxAttempts)
            .put("backoffMs", backoffMs)
    }

    enum class ReadField(val wire: String) {
        TEXT("text"),
        CONTENT_DESCRIPTION("contentDescription"),
        CHECKED("checked");

        companion object {
            fun fromWire(value: String): ReadField =
                values().firstOrNull { it.wire == value } ?: throw IOException("INVALID_ARGUMENT")
        }
    }

    enum class ScrollDirection(val wire: String) {
        FORWARD("forward"),
        BACKWARD("backward");

        companion object {
            fun fromWire(value: String): ScrollDirection =
                values().firstOrNull { it.wire == value } ?: throw IOException("INVALID_ARGUMENT")
        }
    }

    enum class StopCode(val wire: String) {
        SIGN_IN_REQUIRED("SIGN_IN_REQUIRED"),
        UNEXPECTED_PAGE("UNEXPECTED_PAGE");

        companion object {
            fun fromWire(value: String): StopCode =
                values().firstOrNull { it.wire == value } ?: throw IOException("INVALID_ARGUMENT")
        }
    }

    data class InputSpec(
        val type: String, // "string" | "number" | "boolean" | "choice"
        val label: String,
        val defaultValue: String? = null,
        val choices: List<String> = emptyList(),
        val required: Boolean = defaultValue == null,
    ) {
        fun toJson(): JSONObject {
            val obj = JSONObject()
                .put("type", type)
                .put("label", label)
            if (defaultValue != null) obj.put("default", defaultValue)
            if (choices.isNotEmpty()) obj.put("choices", JSONArray(choices))
            if (!required && defaultValue == null) obj.put("required", false)
            return obj
        }
    }

    data class NodePredicate(
        val resourceId: String? = null,
        val className: String? = null,
        val text: String? = null,
        val contentDescription: String? = null,
        val heading: Boolean? = null,
    ) {
        fun hasAnyField(): Boolean =
            resourceId != null || className != null || text != null || contentDescription != null || heading != null

        fun storesTextOrDescription(): Boolean = text != null || contentDescription != null

        fun toJson(): JSONObject {
            val obj = JSONObject()
            if (resourceId != null) obj.put("resourceId", resourceId)
            if (className != null) obj.put("className", className)
            if (text != null) obj.put("text", text)
            if (contentDescription != null) obj.put("contentDescription", contentDescription)
            if (heading != null) obj.put("heading", heading)
            return obj
        }
    }

    data class Selector(
        val predicate: NodePredicate,
        val ancestor: NodePredicate? = null,
    ) {
        val resourceId: String? get() = predicate.resourceId
        val className: String? get() = predicate.className
        val text: String? get() = predicate.text
        val contentDescription: String? get() = predicate.contentDescription

        fun storesTextOrDescription(): Boolean =
            predicate.storesTextOrDescription() || (ancestor?.storesTextOrDescription() == true)

        fun toJson(): JSONObject {
            val obj = predicate.toJson()
            if (ancestor != null) obj.put("ancestor", ancestor.toJson())
            return obj
        }
    }

    data class StopIf(
        val selector: Selector,
        val code: StopCode,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("selector", selector.toJson())
            .put("code", code.wire)
    }

    enum class ConditionOp(val wire: String) {
        EQ("eq"),
        NEQ("neq"),
        CONTAINS("contains"),
        NOT_CONTAINS("notContains"),
        MATCHES("matches"),
        GT("gt"),
        GTE("gte"),
        LT("lt"),
        LTE("lte"),
        EXISTS("exists"),
        EMPTY("empty"),
        UI_EXISTS("uiExists");

        companion object {
            fun fromWire(value: String): ConditionOp =
                values().firstOrNull { it.wire == value } ?: throw IOException("INVALID_ARGUMENT")
        }
    }

    data class Condition(
        val op: ConditionOp,
        val left: String? = null,
        val right: String? = null,
        val selector: Selector? = null,
    ) {
        fun toJson(): JSONObject {
            val obj = JSONObject().put("op", op.wire)
            if (left != null) obj.put("left", left)
            if (right != null) obj.put("right", right)
            if (selector != null) obj.put("selector", selector.toJson())
            return obj
        }
    }

    enum class TransformOp(val wire: String) {
        TEMPLATE("template"),
        EXTRACT_NUMBER("extractNumber"),
        TRIM("trim"),
        LOWERCASE("lowercase"),
        UPPERCASE("uppercase"),
        LENGTH("length"),
        REGEX("regex"),
        REPLACE("replace"),
        MATH("math"),
        JSON_PATH("jsonPath");

        companion object {
            fun fromWire(value: String): TransformOp =
                values().firstOrNull { it.wire == value } ?: throw IOException("INVALID_ARGUMENT")
        }
    }

    enum class AiMode(val wire: String) {
        EXTRACT("extract"),
        SUMMARIZE("summarize"),
        CLASSIFY("classify"),
        DECIDE("decide"),
        GENERATE("generate");

        companion object {
            fun fromWire(value: String): AiMode =
                values().firstOrNull { it.wire == value } ?: throw IOException("INVALID_ARGUMENT")
        }
    }

    sealed class Step {
        abstract val id: String
        abstract val label: String?
        abstract val op: String
        abstract val retry: RetryPolicy?
        abstract val onError: ErrorPolicy

        data class Launch(
            override val id: String,
            override val label: String? = null,
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_LAUNCH
        }

        data class WaitFor(
            override val id: String,
            override val label: String? = null,
            val selector: Selector,
            val timeoutMs: Int,
            val stopIf: List<StopIf> = emptyList(),
            val fallbackSelectors: List<Selector> = emptyList(),
            val heal: Boolean = false,
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_WAIT_FOR
        }

        data class Read(
            override val id: String,
            override val label: String? = null,
            val selector: Selector,
            val field: ReadField,
            val output: String,
            val timeoutMs: Int,
            val stopIf: List<StopIf> = emptyList(),
            val fallbackSelectors: List<Selector> = emptyList(),
            val heal: Boolean = false,
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_READ
        }

        data class Click(
            override val id: String,
            override val label: String? = null,
            val selector: Selector,
            val timeoutMs: Int,
            val stopIf: List<StopIf> = emptyList(),
            val fallbackSelectors: List<Selector> = emptyList(),
            val heal: Boolean = false,
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_CLICK
        }

        data class Scroll(
            override val id: String,
            override val label: String? = null,
            val selector: Selector,
            val direction: ScrollDirection,
            val timeoutMs: Int,
            val stopIf: List<StopIf> = emptyList(),
            val fallbackSelectors: List<Selector> = emptyList(),
            val heal: Boolean = false,
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_SCROLL
        }

        data class SetText(
            override val id: String,
            override val label: String? = null,
            val selector: Selector,
            val input: String = "",
            val timeoutMs: Int,
            val stopIf: List<StopIf> = emptyList(),
            val submit: Boolean = false,
            val template: String? = null,
            val fallbackSelectors: List<Selector> = emptyList(),
            val heal: Boolean = false,
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_SET_TEXT
        }

        data class SwitchApp(
            override val id: String,
            override val label: String? = null,
            val appId: String,
            val packageName: String,
            val normalizedComponent: String,
            val timeoutMs: Int = 5_000,
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_SWITCH_APP
        }

        data class SetVar(
            override val id: String,
            override val label: String? = null,
            val output: String,
            val transform: TransformOp = TransformOp.TEMPLATE,
            val template: String? = null,
            val source: String? = null,
            val pattern: String? = null,
            val replacement: String? = null,
            val mathOp: String? = null,
            val operand: String? = null,
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_SET_VAR
        }

        data class IfBranch(
            override val id: String,
            override val label: String? = null,
            val condition: Condition,
            val thenSteps: List<Step>,
            val elseSteps: List<Step> = emptyList(),
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_IF
        }

        data class RepeatLoop(
            override val id: String,
            override val label: String? = null,
            val count: Int? = null,
            val over: String? = null,
            val delimiter: String = ",",
            val itemVar: String = "item",
            val maxIterations: Int = MAX_LOOP_ITERATIONS,
            val steps: List<Step>,
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_REPEAT
        }

        data class TryCatch(
            override val id: String,
            override val label: String? = null,
            val trySteps: List<Step>,
            val catchSteps: List<Step>,
            val errorVar: String = "error",
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_TRY_CATCH
        }

        data class Parallel(
            override val id: String,
            override val label: String? = null,
            val branches: List<List<Step>>,
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_PARALLEL
        }

        data class Delay(
            override val id: String,
            override val label: String? = null,
            val ms: Int,
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_DELAY
        }

        data class Return(
            override val id: String,
            override val label: String? = null,
            val outputs: Map<String, String> = emptyMap(),
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_RETURN
        }

        data class CallShortcut(
            override val id: String,
            override val label: String? = null,
            val shortcutId: String,
            val inputs: Map<String, String> = emptyMap(),
            val outputPrefix: String? = null,
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_CALL_SHORTCUT
        }

        data class KvGet(
            override val id: String,
            override val label: String? = null,
            val key: String,
            val scope: String = "shortcut", // "shortcut" | "global"
            val defaultValue: String? = null,
            val output: String,
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_KV_GET
        }

        data class KvSet(
            override val id: String,
            override val label: String? = null,
            val key: String,
            val scope: String = "shortcut", // "shortcut" | "global"
            val value: String,
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_KV_SET
        }

        data class DeviceEnv(
            override val id: String,
            override val label: String? = null,
            val output: String = "env",
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_DEVICE_ENV
        }

        data class SettingGet(
            override val id: String,
            override val label: String? = null,
            val namespace: String,
            val key: String,
            val output: String,
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_SETTING_GET
        }

        data class SettingSet(
            override val id: String,
            override val label: String? = null,
            val namespace: String,
            val key: String,
            val value: String,
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_SETTING_SET
        }

        data class ClipboardGet(
            override val id: String,
            override val label: String? = null,
            val output: String = "clipboard",
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_CLIPBOARD_GET
        }

        data class ClipboardSet(
            override val id: String,
            override val label: String? = null,
            val value: String,
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_CLIPBOARD_SET
        }

        data class MediaControl(
            override val id: String,
            override val label: String? = null,
            val action: String, // playPause | next | previous | volumeUp | volumeDown | mute
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_MEDIA_CONTROL
        }

        data class HttpFetch(
            override val id: String,
            override val label: String? = null,
            val method: String = "GET", // GET | POST | PUT
            val url: String,
            val headers: Map<String, String> = emptyMap(),
            val body: String? = null,
            val timeoutMs: Int = 8_000,
            val output: String,
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_HTTP_FETCH
        }

        data class MemorySearch(
            override val id: String,
            override val label: String? = null,
            val query: String,
            val limit: Int = 5,
            val output: String,
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_MEMORY_SEARCH
        }

        data class AiTransform(
            override val id: String,
            override val label: String? = null,
            val mode: AiMode,
            val prompt: String,
            val choices: List<String> = emptyList(),
            val fallbackTemplate: String? = null,
            val output: String,
            val timeoutMs: Int = 15_000,
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_AI_TRANSFORM
        }

        data class Notify(
            override val id: String,
            override val label: String? = null,
            val title: String,
            val body: String,
            val channel: String = "island",
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_NOTIFY
        }

        data class NotebookSave(
            override val id: String,
            override val label: String? = null,
            val title: String,
            val body: String,
            val category: String = "",
            val sourcePackage: String = "",
            val sourceLabel: String = "",
            val sourceUrl: String = "",
            val output: String? = null,
            override val retry: RetryPolicy? = null,
            override val onError: ErrorPolicy = ErrorPolicy.FAIL,
        ) : Step() {
            override val op: String = OP_NOTEBOOK_SAVE
        }

        fun isAppInput(): Boolean = when (this) {
            is Click, is Scroll, is SetText, is SettingSet, is ClipboardSet, is MediaControl -> true
            is HttpFetch -> method != "GET"
            is IfBranch -> thenSteps.any { it.isAppInput() } || elseSteps.any { it.isAppInput() }
            is RepeatLoop -> steps.any { it.isAppInput() }
            is TryCatch -> trySteps.any { it.isAppInput() } || catchSteps.any { it.isAppInput() }
            is Parallel -> branches.any { br -> br.any { it.isAppInput() } }
            else -> false
        }

        /**
         * Steps a conversation may not run unconfirmed: app input, anything that reaches outside the
         * device or leaves a trace (fetch, notification, stored value), clipboard reads, and child
         * Shortcuts, whose steps are only known at run time.
         */
        fun needsConversationConfirmation(): Boolean = when (this) {
            is HttpFetch, is Notify, is NotebookSave, is KvSet, is ClipboardGet, is CallShortcut -> true
            is IfBranch -> thenSteps.any { it.needsConversationConfirmation() } || elseSteps.any { it.needsConversationConfirmation() }
            is RepeatLoop -> steps.any { it.needsConversationConfirmation() }
            is TryCatch -> trySteps.any { it.needsConversationConfirmation() } || catchSteps.any { it.needsConversationConfirmation() }
            is Parallel -> branches.any { br -> br.any { it.needsConversationConfirmation() } }
            else -> isAppInput()
        }

        // CallShortcut resolves a mutable child at run time. Its revision is never pinned by the parent.
        fun localSidekickRead(): Boolean = when (this) {
            is IfBranch -> thenSteps.all { it.localSidekickRead() } && elseSteps.all { it.localSidekickRead() }
            is RepeatLoop -> steps.all { it.localSidekickRead() }
            is TryCatch -> trySteps.all { it.localSidekickRead() } && catchSteps.all { it.localSidekickRead() }
            is Parallel -> branches.all { branch -> branch.all { it.localSidekickRead() } }
            is Launch, is SwitchApp, is WaitFor, is Read, is SetVar, is Delay, is Return,
            is KvGet, is DeviceEnv, is SettingGet, is ClipboardGet, is MemorySearch -> true
            is Click, is Scroll, is SetText, is KvSet, is SettingSet, is ClipboardSet, is MediaControl,
            is HttpFetch, is AiTransform, is CallShortcut, is Notify, is NotebookSave -> false
        }

        fun usesUi(): Boolean = when (this) {
            is Launch, is SwitchApp, is WaitFor, is Read, is Click, is Scroll, is SetText -> true
            is IfBranch -> condition.op == ConditionOp.UI_EXISTS || thenSteps.any { it.usesUi() } || elseSteps.any { it.usesUi() }
            is RepeatLoop -> steps.any { it.usesUi() }
            is TryCatch -> trySteps.any { it.usesUi() } || catchSteps.any { it.usesUi() }
            is Parallel -> branches.any { br -> br.any { it.usesUi() } }
            else -> false
        }

        fun stepSelector(): Selector? = when (this) {
            is WaitFor -> selector
            is Read -> selector
            is Click -> selector
            is Scroll -> selector
            is SetText -> selector
            else -> null
        }

        fun stepFallbackSelectors(): List<Selector> = when (this) {
            is WaitFor -> fallbackSelectors
            is Read -> fallbackSelectors
            is Click -> fallbackSelectors
            is Scroll -> fallbackSelectors
            is SetText -> fallbackSelectors
            else -> emptyList()
        }

        fun stepHealEnabled(): Boolean = when (this) {
            is WaitFor -> heal
            is Read -> heal
            is Click -> heal
            is Scroll -> heal
            is SetText -> heal
            else -> false
        }

        fun stepTimeoutMs(): Int? = when (this) {
            is WaitFor -> timeoutMs
            is Read -> timeoutMs
            is Click -> timeoutMs
            is Scroll -> timeoutMs
            is SetText -> timeoutMs
            is SwitchApp -> timeoutMs
            is HttpFetch -> timeoutMs
            is AiTransform -> timeoutMs
            else -> null
        }

        fun stepStopIf(): List<StopIf> = when (this) {
            is WaitFor -> stopIf
            is Read -> stopIf
            is Click -> stopIf
            is Scroll -> stopIf
            is SetText -> stopIf
            else -> emptyList()
        }

        fun withStopIfAppended(guard: StopIf): Step = when (this) {
            is WaitFor -> copy(stopIf = stopIf + guard)
            is Read -> copy(stopIf = stopIf + guard)
            is Click -> copy(stopIf = stopIf + guard)
            is Scroll -> copy(stopIf = stopIf + guard)
            is SetText -> copy(stopIf = stopIf + guard)
            else -> throw IOException("INVALID_ARGUMENT")
        }

        fun withReplacedSelector(newSelector: Selector): Step = when (this) {
            is WaitFor -> copy(selector = newSelector)
            is Read -> copy(selector = newSelector)
            is Click -> copy(selector = newSelector)
            is Scroll -> copy(selector = newSelector)
            is SetText -> copy(selector = newSelector)
            else -> throw IOException("INVALID_ARGUMENT")
        }

        fun toJson(): JSONObject {
            val obj = JSONObject().put("id", id).put("op", op)
            if (label != null) obj.put("label", label)
            if (retry != null) obj.put("retry", retry!!.toJson())
            if (onError != ErrorPolicy.FAIL) obj.put("onError", onError.wire)
            when (this) {
                is Launch -> Unit
                is WaitFor -> {
                    obj.put("selector", selector.toJson())
                    putFallbackAndHeal(obj, fallbackSelectors, heal)
                    if (stopIf.isNotEmpty()) obj.put("stopIf", stopIfJson(stopIf))
                    obj.put("timeoutMs", timeoutMs)
                }
                is Read -> {
                    obj.put("selector", selector.toJson())
                    putFallbackAndHeal(obj, fallbackSelectors, heal)
                    obj.put("field", field.wire)
                    obj.put("output", output)
                    if (stopIf.isNotEmpty()) obj.put("stopIf", stopIfJson(stopIf))
                    obj.put("timeoutMs", timeoutMs)
                }
                is Click -> {
                    obj.put("selector", selector.toJson())
                    putFallbackAndHeal(obj, fallbackSelectors, heal)
                    if (stopIf.isNotEmpty()) obj.put("stopIf", stopIfJson(stopIf))
                    obj.put("timeoutMs", timeoutMs)
                }
                is Scroll -> {
                    obj.put("selector", selector.toJson())
                    putFallbackAndHeal(obj, fallbackSelectors, heal)
                    obj.put("direction", direction.wire)
                    if (stopIf.isNotEmpty()) obj.put("stopIf", stopIfJson(stopIf))
                    obj.put("timeoutMs", timeoutMs)
                }
                is SetText -> {
                    obj.put("selector", selector.toJson())
                    putFallbackAndHeal(obj, fallbackSelectors, heal)
                    if (input.isNotEmpty()) obj.put("input", input)
                    if (template != null) obj.put("template", template)
                    if (submit) obj.put("submit", true)
                    if (stopIf.isNotEmpty()) obj.put("stopIf", stopIfJson(stopIf))
                    obj.put("timeoutMs", timeoutMs)
                }
                is SwitchApp -> {
                    obj.put("appId", appId)
                    obj.put("timeoutMs", timeoutMs)
                }
                is SetVar -> {
                    obj.put("output", output)
                    if (transform != TransformOp.TEMPLATE) obj.put("transform", transform.wire)
                    if (template != null) obj.put("template", template)
                    if (source != null) obj.put("source", source)
                    if (pattern != null) obj.put("pattern", pattern)
                    if (replacement != null) obj.put("replacement", replacement)
                    if (mathOp != null) obj.put("mathOp", mathOp)
                    if (operand != null) obj.put("operand", operand)
                }
                is IfBranch -> {
                    obj.put("condition", condition.toJson())
                    obj.put("then", JSONArray().apply { thenSteps.forEach { put(it.toJson()) } })
                    if (elseSteps.isNotEmpty()) {
                        obj.put("else", JSONArray().apply { elseSteps.forEach { put(it.toJson()) } })
                    }
                }
                is RepeatLoop -> {
                    if (count != null) obj.put("count", count)
                    if (over != null) obj.put("over", over)
                    if (over != null && delimiter != ",") obj.put("delimiter", delimiter)
                    if (over != null && itemVar != "item") obj.put("itemVar", itemVar)
                    if (maxIterations != MAX_LOOP_ITERATIONS) obj.put("maxIterations", maxIterations)
                    obj.put("steps", JSONArray().apply { steps.forEach { put(it.toJson()) } })
                }
                is TryCatch -> {
                    obj.put("try", JSONArray().apply { trySteps.forEach { put(it.toJson()) } })
                    obj.put("catch", JSONArray().apply { catchSteps.forEach { put(it.toJson()) } })
                    if (errorVar != "error") obj.put("errorVar", errorVar)
                }
                is Parallel -> {
                    obj.put(
                        "branches",
                        JSONArray().apply {
                            for (branch in branches) {
                                put(JSONArray().apply { branch.forEach { put(it.toJson()) } })
                            }
                        },
                    )
                }
                is Delay -> {
                    obj.put("ms", ms)
                }
                is Return -> {
                    if (outputs.isNotEmpty()) {
                        val outObj = JSONObject()
                        for ((k, v) in outputs) outObj.put(k, v)
                        obj.put("outputs", outObj)
                    }
                }
                is CallShortcut -> {
                    obj.put("shortcutId", shortcutId)
                    if (inputs.isNotEmpty()) {
                        val inp = JSONObject()
                        for ((k, v) in inputs) inp.put(k, v)
                        obj.put("inputs", inp)
                    }
                    if (outputPrefix != null) obj.put("outputPrefix", outputPrefix)
                }
                is KvGet -> {
                    obj.put("key", key)
                    if (scope != "shortcut") obj.put("scope", scope)
                    if (defaultValue != null) obj.put("default", defaultValue)
                    obj.put("output", output)
                }
                is KvSet -> {
                    obj.put("key", key)
                    if (scope != "shortcut") obj.put("scope", scope)
                    obj.put("value", value)
                }
                is DeviceEnv -> {
                    obj.put("output", output)
                }
                is SettingGet -> {
                    obj.put("namespace", namespace)
                    obj.put("key", key)
                    obj.put("output", output)
                }
                is SettingSet -> {
                    obj.put("namespace", namespace)
                    obj.put("key", key)
                    obj.put("value", value)
                }
                is ClipboardGet -> {
                    obj.put("output", output)
                }
                is ClipboardSet -> {
                    obj.put("value", value)
                }
                is MediaControl -> {
                    obj.put("action", action)
                }
                is HttpFetch -> {
                    obj.put("method", method)
                    obj.put("url", url)
                    if (headers.isNotEmpty()) {
                        val hObj = JSONObject()
                        for ((k, v) in headers) hObj.put(k, v)
                        obj.put("headers", hObj)
                    }
                    if (body != null) obj.put("body", body)
                    obj.put("timeoutMs", timeoutMs)
                    obj.put("output", output)
                }
                is MemorySearch -> {
                    obj.put("query", query)
                    obj.put("limit", limit)
                    obj.put("output", output)
                }
                is AiTransform -> {
                    obj.put("mode", mode.wire)
                    obj.put("prompt", prompt)
                    if (choices.isNotEmpty()) obj.put("choices", JSONArray(choices))
                    if (fallbackTemplate != null) obj.put("fallbackTemplate", fallbackTemplate)
                    obj.put("output", output)
                    obj.put("timeoutMs", timeoutMs)
                }
                is Notify -> {
                    obj.put("title", title)
                    obj.put("body", body)
                    obj.put("channel", channel)
                }
                is NotebookSave -> {
                    obj.put("title", title)
                    obj.put("body", body)
                    if (category.isNotEmpty()) obj.put("category", category)
                    if (sourcePackage.isNotEmpty()) obj.put("sourcePackage", sourcePackage)
                    if (sourceLabel.isNotEmpty()) obj.put("sourceLabel", sourceLabel)
                    if (sourceUrl.isNotEmpty()) obj.put("sourceUrl", sourceUrl)
                    if (output != null) obj.put("output", output)
                }
            }
            return obj
        }

        private fun putFallbackAndHeal(obj: JSONObject, fallbacks: List<Selector>, heal: Boolean) {
            if (fallbacks.isNotEmpty()) {
                obj.put("fallbackSelectors", JSONArray().apply { fallbacks.forEach { put(it.toJson()) } })
            }
            if (heal) obj.put("heal", true)
        }

        private fun stopIfJson(list: List<StopIf>): JSONArray {
            val arr = JSONArray()
            for (item in list) arr.put(item.toJson())
            return arr
        }
    }

    val canAutoRunInSidekick: Boolean
        get() = steps.all { it.localSidekickRead() }

    val effect: Effect
        get() = if (steps.any { it.isAppInput() }) Effect.APP_INPUT else Effect.READ

    /** A conversation (model) run needs the user's confirmation, and is refused in read-only threads. */
    val needsConversationConfirmation: Boolean
        get() = steps.any { it.needsConversationConfirmation() }

    val outputNames: List<String>
        get() {
            val out = LinkedHashSet<String>()
            fun collect(list: List<Step>) {
                for (step in list) {
                    when (step) {
                        is Step.Read -> out.add(step.output)
                        is Step.SetVar -> out.add(step.output)
                        is Step.KvGet -> out.add(step.output)
                        is Step.DeviceEnv -> out.add(step.output)
                        is Step.SettingGet -> out.add(step.output)
                        is Step.ClipboardGet -> out.add(step.output)
                        is Step.HttpFetch -> out.add(step.output)
                        is Step.MemorySearch -> out.add(step.output)
                        is Step.AiTransform -> out.add(step.output)
                        is Step.NotebookSave -> if (step.output != null) out.add(step.output)
                        is Step.Return -> out.addAll(step.outputs.keys)
                        is Step.IfBranch -> {
                            collect(step.thenSteps)
                            collect(step.elseSteps)
                        }
                        is Step.RepeatLoop -> collect(step.steps)
                        is Step.TryCatch -> {
                            collect(step.trySteps)
                            collect(step.catchSteps)
                        }
                        is Step.Parallel -> step.branches.forEach { collect(it) }
                        else -> Unit
                    }
                }
            }
            collect(steps)
            return out.toList()
        }

    fun referencedAppIds(): List<Pair<String, String>> {
        val apps = LinkedHashSet<Pair<String, String>>()
        if (packageName.isNotEmpty() && normalizedComponent.isNotEmpty()) {
            apps.add(packageName to normalizedComponent)
        }
        fun collect(list: List<Step>) {
            for (step in list) {
                when (step) {
                    is Step.SwitchApp -> apps.add(step.packageName to step.normalizedComponent)
                    is Step.IfBranch -> {
                        collect(step.thenSteps)
                        collect(step.elseSteps)
                    }
                    is Step.RepeatLoop -> collect(step.steps)
                    is Step.TryCatch -> {
                        collect(step.trySteps)
                        collect(step.catchSteps)
                    }
                    is Step.Parallel -> step.branches.forEach { collect(it) }
                    else -> Unit
                }
            }
        }
        collect(steps)
        return apps.toList()
    }

    fun withReplacedStepSelector(stepId: String, newSelector: Selector): ShortcutDefinition {
        fun replaceIn(list: List<Step>): Pair<List<Step>, Boolean> {
            var changed = false
            val out = list.map { step ->
                when {
                    step.id == stepId && step.stepSelector() != null -> {
                        changed = true
                        step.withReplacedSelector(newSelector)
                    }
                    step is Step.IfBranch -> {
                        val (t, tc) = replaceIn(step.thenSteps)
                        val (e, ec) = replaceIn(step.elseSteps)
                        if (tc || ec) {
                            changed = true
                            step.copy(thenSteps = t, elseSteps = e)
                        } else step
                    }
                    step is Step.RepeatLoop -> {
                        val (inner, ic) = replaceIn(step.steps)
                        if (ic) {
                            changed = true
                            step.copy(steps = inner)
                        } else step
                    }
                    step is Step.TryCatch -> {
                        val (t, tc) = replaceIn(step.trySteps)
                        val (c, cc) = replaceIn(step.catchSteps)
                        if (tc || cc) {
                            changed = true
                            step.copy(trySteps = t, catchSteps = c)
                        } else step
                    }
                    else -> step
                }
            }
            return out to changed
        }
        val (updated, changed) = replaceIn(steps)
        if (!changed) throw IOException("INVALID_ARGUMENT")
        return copy(steps = updated)
    }

    val inputNames: List<String> get() = inputs.keys.toList()

    fun toPortableJson(): JSONObject {
        val inputsJson = JSONObject()
        for ((name, spec) in inputs) inputsJson.put(name, spec.toJson())
        val stepsJson = JSONArray()
        for (step in steps) stepsJson.put(step.toJson())
        val obj = JSONObject()
            .put("schema", SCHEMA)
            .put("title", title)
        if (appId.isNotEmpty()) obj.put("appId", appId)
        obj.put("inputs", inputsJson)
        if (sidekick != null) obj.put("sidekick", sidekick.toJson())
        obj.put("steps", stepsJson)
        return obj
    }

    /**
     * Validates run-time inputs against declared typed `InputSpec`s:
     * - Rejects unknown keys
     * - Applies `defaultValue` when an input is omitted
     * - Validates `number` (finite numeric), `boolean` (`true`/`false`), `choice` (in `choices`), and `string` length
     */
    @Throws(IOException::class)
    fun validateRunInputs(rawInputs: JSONObject): Map<String, String> {
        val keys = rawInputs.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (!inputs.containsKey(k)) throw IOException("INVALID_ARGUMENT")
        }
        val validated = LinkedHashMap<String, String>(inputs.size)
        for ((name, spec) in inputs) {
            val rawPresent = rawInputs.has(name) && !rawInputs.isNull(name)
            val strValue: String = if (!rawPresent) {
                when {
                    spec.defaultValue != null -> spec.defaultValue
                    !spec.required -> ""
                    else -> throw IOException("INVALID_ARGUMENT")
                }
            } else {
                val raw = rawInputs.get(name)
                when (spec.type) {
                    "string", "choice" -> raw as? String ?: throw IOException("INVALID_ARGUMENT")
                    "number" -> when (raw) {
                        is Number -> {
                            val d = raw.toDouble()
                            if (d.isNaN() || d.isInfinite()) throw IOException("INVALID_ARGUMENT")
                            if (d == d.toLong().toDouble()) d.toLong().toString() else d.toString()
                        }
                        is String -> {
                            val d = raw.trim().toDoubleOrNull() ?: throw IOException("INVALID_ARGUMENT")
                            if (d.isNaN() || d.isInfinite()) throw IOException("INVALID_ARGUMENT")
                            raw.trim()
                        }
                        else -> throw IOException("INVALID_ARGUMENT")
                    }
                    "boolean" -> when (raw) {
                        is Boolean -> raw.toString()
                        is String -> when (raw.trim().lowercase()) {
                            "true" -> "true"
                            "false" -> "false"
                            else -> throw IOException("INVALID_ARGUMENT")
                        }
                        else -> throw IOException("INVALID_ARGUMENT")
                    }
                    else -> throw IOException("INVALID_ARGUMENT")
                }
            }
            if (ShortcutJson.codePointCount(strValue) > MAX_INPUT_VALUE_CODE_POINTS) {
                throw IOException("INVALID_ARGUMENT")
            }
            if (spec.type == "choice" && strValue.isNotEmpty() && strValue !in spec.choices) {
                throw IOException("INVALID_ARGUMENT")
            }
            validated[name] = strValue
        }
        return validated
    }

    companion object {
        const val SCHEMA = "taku.shortcut/1"

        const val OP_LAUNCH = "launch"
        const val OP_WAIT_FOR = "waitFor"
        const val OP_READ = "read"
        const val OP_CLICK = "click"
        const val OP_SCROLL = "scroll"
        const val OP_SET_TEXT = "setText"
        const val OP_SWITCH_APP = "switchApp"
        const val OP_SET_VAR = "setVar"
        const val OP_IF = "if"
        const val OP_REPEAT = "repeat"
        const val OP_TRY_CATCH = "tryCatch"
        const val OP_PARALLEL = "parallel"
        const val OP_DELAY = "delay"
        const val OP_RETURN = "return"
        const val OP_CALL_SHORTCUT = "callShortcut"
        const val OP_KV_GET = "kvGet"
        const val OP_KV_SET = "kvSet"
        const val OP_DEVICE_ENV = "deviceEnv"
        const val OP_SETTING_GET = "settingGet"
        const val OP_SETTING_SET = "settingSet"
        const val OP_CLIPBOARD_GET = "clipboardGet"
        const val OP_CLIPBOARD_SET = "clipboardSet"
        const val OP_MEDIA_CONTROL = "mediaControl"
        const val OP_HTTP_FETCH = "httpFetch"
        const val OP_MEMORY_SEARCH = "memorySearch"
        const val OP_AI_TRANSFORM = "aiTransform"
        const val OP_NOTIFY = "notify"
        const val OP_NOTEBOOK_SAVE = "notebookSave"

        const val MAX_STEPS = 64
        const val MAX_NESTING_DEPTH = 4
        const val MAX_LOOP_ITERATIONS = 20
        const val MAX_PARALLEL_BRANCHES = 4
        const val MAX_FALLBACK_SELECTORS = 4
        const val MAX_INPUTS = 16
        const val MAX_OUTPUTS = 32
        const val MAX_BYTES = 64 * 1024
        const val MAX_TITLE_CODE_POINTS = 80
        const val MAX_LABEL_CODE_POINTS = 80
        const val MAX_APP_ID_LENGTH = 400
        const val MAX_PREDICATE_STRING_CODE_POINTS = 512
        const val MAX_INPUT_VALUE_CODE_POINTS = 2_048
        const val MAX_TEMPLATE_CODE_POINTS = 2_048
        const val MAX_STOP_IF_PER_STEP = 8
        const val MIN_TIMEOUT_MS = 100
        const val MAX_TIMEOUT_MS = 10_000
        const val MAX_AI_TIMEOUT_MS = 30_000
        const val MAX_HTTP_TIMEOUT_MS = 15_000
        const val MIN_DELAY_MS = 50
        const val MAX_DELAY_MS = 10_000

        val SAFE_WRITABLE_SETTINGS = setOf(
            "screen_brightness",
            "screen_off_timeout",
            "accelerometer_rotation",
            "zen_mode",
            "low_power",
            "stay_on_while_plugged_in",
        )

        val MEDIA_ACTIONS = setOf("playPause", "next", "previous", "volumeUp", "volumeDown", "mute")

        val SIDEKICK_ICONS = setOf(
            "sparkles", "bookmark", "note", "translate", "search",
            "share", "copy", "play", "bolt", "chat",
        )
        val SIDEKICK_EVENTS = setOf(
            "text_selected", "click", "text_changed", "screen_enter", "content_match",
        )
        val SIDEKICK_CONTEXT_SOURCES = setOf(
            "selection", "elementText", "screenName", "packageName", "sourceUrl", "clipboard", "treeSummary",
        )

        private val ROOT_KEYS = setOf("schema", "title", "appId", "inputs", "steps", "sidekick")
        private val SIDEKICK_KEYS = setOf("enabled", "icon", "shortLabel", "packages", "screens", "triggers", "contextInputs")
        private val SIDEKICK_TRIGGER_KEYS = setOf("event", "selector", "textContains", "minLength", "prompt", "confirmLabel", "autoRun")
        private val INPUT_SPEC_KEYS = setOf("type", "label", "default", "choices", "required")
        private val RETRY_KEYS = setOf("maxAttempts", "backoffMs")
        private val BASE_STEP_KEYS = setOf("id", "op", "label", "retry", "onError")
        private val PREDICATE_KEYS = setOf("resourceId", "className", "text", "contentDescription", "heading")
        private val SELECTOR_KEYS = PREDICATE_KEYS + "ancestor"
        private val STOP_IF_KEYS = setOf("selector", "code")
        private val CONDITION_KEYS = setOf("op", "left", "right", "selector")

        private val LAUNCH_KEYS = BASE_STEP_KEYS
        private val WAIT_FOR_KEYS = BASE_STEP_KEYS + setOf("selector", "timeoutMs", "stopIf", "fallbackSelectors", "heal")
        private val READ_KEYS = BASE_STEP_KEYS + setOf("selector", "field", "output", "timeoutMs", "stopIf", "fallbackSelectors", "heal")
        private val CLICK_KEYS = BASE_STEP_KEYS + setOf("selector", "timeoutMs", "stopIf", "fallbackSelectors", "heal")
        private val SCROLL_KEYS = BASE_STEP_KEYS + setOf("selector", "direction", "timeoutMs", "stopIf", "fallbackSelectors", "heal")
        private val SET_TEXT_KEYS = BASE_STEP_KEYS + setOf("selector", "input", "template", "timeoutMs", "stopIf", "submit", "fallbackSelectors", "heal")
        private val SWITCH_APP_KEYS = BASE_STEP_KEYS + setOf("appId", "timeoutMs")
        private val SET_VAR_KEYS = BASE_STEP_KEYS + setOf("output", "transform", "template", "source", "pattern", "replacement", "mathOp", "operand")
        private val IF_KEYS = BASE_STEP_KEYS + setOf("condition", "then", "else")
        private val REPEAT_KEYS = BASE_STEP_KEYS + setOf("count", "over", "delimiter", "itemVar", "maxIterations", "steps")
        private val TRY_CATCH_KEYS = BASE_STEP_KEYS + setOf("try", "catch", "errorVar")
        private val PARALLEL_KEYS = BASE_STEP_KEYS + setOf("branches")
        private val DELAY_KEYS = BASE_STEP_KEYS + setOf("ms")
        private val RETURN_KEYS = BASE_STEP_KEYS + setOf("outputs")
        private val CALL_SHORTCUT_KEYS = BASE_STEP_KEYS + setOf("shortcutId", "inputs", "outputPrefix")
        private val KV_GET_KEYS = BASE_STEP_KEYS + setOf("key", "scope", "default", "output")
        private val KV_SET_KEYS = BASE_STEP_KEYS + setOf("key", "scope", "value")
        private val DEVICE_ENV_KEYS = BASE_STEP_KEYS + setOf("output")
        private val SETTING_GET_KEYS = BASE_STEP_KEYS + setOf("namespace", "key", "output")
        private val SETTING_SET_KEYS = BASE_STEP_KEYS + setOf("namespace", "key", "value")
        private val CLIPBOARD_GET_KEYS = BASE_STEP_KEYS + setOf("output")
        private val CLIPBOARD_SET_KEYS = BASE_STEP_KEYS + setOf("value")
        private val MEDIA_CONTROL_KEYS = BASE_STEP_KEYS + setOf("action")
        private val HTTP_FETCH_KEYS = BASE_STEP_KEYS + setOf("method", "url", "headers", "body", "timeoutMs", "output")
        private val MEMORY_SEARCH_KEYS = BASE_STEP_KEYS + setOf("query", "limit", "output")
        private val AI_TRANSFORM_KEYS = BASE_STEP_KEYS + setOf("mode", "prompt", "choices", "fallbackTemplate", "output", "timeoutMs")
        private val NOTIFY_KEYS = BASE_STEP_KEYS + setOf("title", "body", "channel")
        private val NOTEBOOK_SAVE_KEYS = BASE_STEP_KEYS + setOf("title", "body", "category", "sourcePackage", "sourceLabel", "sourceUrl", "output")

        @JvmStatic
        @Throws(IOException::class)
        fun parseAndValidate(rawJson: String): ShortcutDefinition {
            if (rawJson.toByteArray(StandardCharsets.UTF_8).size > MAX_BYTES) {
                throw IOException("INVALID_ARGUMENT")
            }
            val obj = ShortcutJson.parseObjectStrict(rawJson)
            return fromJson(obj)
        }

        @JvmStatic
        @Throws(IOException::class)
        fun fromJson(obj: JSONObject): ShortcutDefinition {
            if (obj.toString().toByteArray(StandardCharsets.UTF_8).size > MAX_BYTES) {
                throw IOException("INVALID_ARGUMENT")
            }
            val schema = ShortcutJson.requireString(obj, "schema")
            if (schema != SCHEMA) throw IOException("INVALID_ARGUMENT")
            ShortcutJson.requireOnlyKeys(obj, ROOT_KEYS)

            val title = validateDisplayString(ShortcutJson.requireString(obj, "title"), MAX_TITLE_CODE_POINTS)

            val appId: String
            val pkg: String
            val normalizedComp: String
            if (obj.has("appId") && !obj.isNull("appId") && obj.optString("appId").isNotEmpty()) {
                appId = ShortcutJson.requireString(obj, "appId")
                val parsed = parseAppId(appId)
                pkg = parsed.first
                normalizedComp = parsed.second
            } else {
                appId = ""
                pkg = ""
                normalizedComp = ""
            }

            val inputsObj = if (obj.has("inputs")) ShortcutJson.requireObject(obj, "inputs") else JSONObject()
            if (inputsObj.length() > MAX_INPUTS) throw IOException("INVALID_ARGUMENT")
            val inputs = LinkedHashMap<String, InputSpec>(inputsObj.length())
            val inputKeys = inputsObj.keys()
            while (inputKeys.hasNext()) {
                val key = inputKeys.next()
                if (!ShortcutJson.isIdentifier(key)) throw IOException("INVALID_ARGUMENT")
                val specObj = ShortcutJson.requireObject(inputsObj, key)
                ShortcutJson.requireOnlyKeys(specObj, INPUT_SPEC_KEYS)
                val type = ShortcutJson.requireString(specObj, "type")
                if (type !in setOf("string", "number", "boolean", "choice")) throw IOException("INVALID_ARGUMENT")
                val label = validateDisplayString(ShortcutJson.requireString(specObj, "label"), MAX_LABEL_CODE_POINTS)
                val choices = if (specObj.has("choices")) {
                    val arr = ShortcutJson.requireArray(specObj, "choices")
                    if (arr.length() < 2 || arr.length() > 16) throw IOException("INVALID_ARGUMENT")
                    (0 until arr.length()).map { idx ->
                        val c = arr.get(idx) as? String ?: throw IOException("INVALID_ARGUMENT")
                        validateDisplayString(c, 48)
                    }
                } else emptyList()
                if (type == "choice" && choices.isEmpty()) throw IOException("INVALID_ARGUMENT")
                if (type != "choice" && choices.isNotEmpty()) throw IOException("INVALID_ARGUMENT")

                val defaultVal: String? = if (specObj.has("default") && !specObj.isNull("default")) {
                    val rawDef = specObj.get("default")
                    val strDef = when (type) {
                        "string", "choice" -> rawDef as? String ?: throw IOException("INVALID_ARGUMENT")
                        "number" -> when (rawDef) {
                            is Number -> rawDef.toString()
                            is String -> {
                                rawDef.trim().toDoubleOrNull() ?: throw IOException("INVALID_ARGUMENT")
                                rawDef.trim()
                            }
                            else -> throw IOException("INVALID_ARGUMENT")
                        }
                        "boolean" -> when (rawDef) {
                            is Boolean -> rawDef.toString()
                            is String -> if (rawDef.trim().lowercase() in setOf("true", "false")) rawDef.trim().lowercase() else throw IOException("INVALID_ARGUMENT")
                            else -> throw IOException("INVALID_ARGUMENT")
                        }
                        else -> throw IOException("INVALID_ARGUMENT")
                    }
                    if (type == "choice" && strDef !in choices) throw IOException("INVALID_ARGUMENT")
                    strDef
                } else null
                val required = if (specObj.has("required")) ShortcutJson.requireBoolean(specObj, "required") else (defaultVal == null)
                inputs[key] = InputSpec(type, label, defaultVal, choices, required)
            }

            val stepsArr = ShortcutJson.requireArray(obj, "steps")
            if (stepsArr.length() < 1) throw IOException("INVALID_ARGUMENT")

            val seenStepIds = HashSet<String>()
            val seenOutputNames = HashSet<String>()
            val totalSteps = intArrayOf(0)
            val steps = parseStepList(
                stepsArr = stepsArr,
                depth = 0,
                declaredInputs = inputs.keys,
                seenStepIds = seenStepIds,
                seenOutputNames = seenOutputNames,
                totalStepCounter = totalSteps,
                hasRootApp = appId.isNotEmpty(),
                insideParallel = false,
            )

            val sidekick = if (obj.has("sidekick") && !obj.isNull("sidekick")) {
                parseSidekickConfig(ShortcutJson.requireObject(obj, "sidekick"), inputs.keys)
            } else null

            return ShortcutDefinition(
                schema = SCHEMA,
                title = title,
                appId = appId,
                packageName = pkg,
                normalizedComponent = normalizedComp,
                inputs = inputs,
                steps = steps,
                sidekick = sidekick,
            )
        }

        private fun parseSidekickConfig(obj: JSONObject, declaredInputs: Set<String>): SidekickConfig {
            ShortcutJson.requireOnlyKeys(obj, SIDEKICK_KEYS)
            val enabled = if (obj.has("enabled")) ShortcutJson.requireBoolean(obj, "enabled") else true
            val icon = ShortcutJson.optionalString(obj, "icon") ?: "sparkles"
            if (icon !in SIDEKICK_ICONS) throw IOException("INVALID_ARGUMENT")
            val shortLabel = ShortcutJson.optionalString(obj, "shortLabel")?.let {
                validateDisplayString(it, 24)
            } ?: ""
            val packages = if (obj.has("packages")) {
                val arr = ShortcutJson.requireArray(obj, "packages")
                if (arr.length() > 16) throw IOException("INVALID_ARGUMENT")
                (0 until arr.length()).map { idx ->
                    val p = (arr.get(idx) as? String)?.trim() ?: throw IOException("INVALID_ARGUMENT")
                    if (!Regex("^[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+$").matches(p) || p.length > 128) {
                        throw IOException("INVALID_ARGUMENT")
                    }
                    p
                }
            } else emptyList()
            val screens = if (obj.has("screens")) {
                val arr = ShortcutJson.requireArray(obj, "screens")
                if (arr.length() > 16) throw IOException("INVALID_ARGUMENT")
                (0 until arr.length()).map { idx ->
                    val s = arr.get(idx) as? String ?: throw IOException("INVALID_ARGUMENT")
                    validateDisplayString(s, 128)
                }
            } else emptyList()
            val triggers = if (obj.has("triggers")) {
                val arr = ShortcutJson.requireArray(obj, "triggers")
                if (arr.length() > 8) throw IOException("INVALID_ARGUMENT")
                (0 until arr.length()).map { idx ->
                    val tObj = arr.get(idx) as? JSONObject ?: throw IOException("INVALID_ARGUMENT")
                    ShortcutJson.requireOnlyKeys(tObj, SIDEKICK_TRIGGER_KEYS)
                    val ev = ShortcutJson.requireString(tObj, "event")
                    if (ev !in SIDEKICK_EVENTS) throw IOException("INVALID_ARGUMENT")
                    val sel = if (tObj.has("selector") && !tObj.isNull("selector")) {
                        parseSelector(ShortcutJson.requireObject(tObj, "selector"))
                    } else null
                    val textContains = ShortcutJson.optionalString(tObj, "textContains")?.let {
                        validateDisplayString(it, 128)
                    }
                    val minLen = if (tObj.has("minLength")) {
                        ShortcutJson.requireInt(tObj, "minLength").also {
                            if (it < 1 || it > 500) throw IOException("INVALID_ARGUMENT")
                        }
                    } else 1
                    val prompt = validateDisplayString(ShortcutJson.requireString(tObj, "prompt"), 160)
                    val confirmLabel = ShortcutJson.optionalString(tObj, "confirmLabel")?.let {
                        validateDisplayString(it, 32)
                    } ?: "Run"
                    val autoRun = if (tObj.has("autoRun")) ShortcutJson.requireBoolean(tObj, "autoRun") else false
                    SidekickTrigger(
                        event = ev,
                        selector = sel,
                        textContains = textContains,
                        minLength = minLen,
                        prompt = prompt,
                        confirmLabel = confirmLabel,
                        autoRun = autoRun,
                    )
                }
            } else emptyList()
            val contextInputs = LinkedHashMap<String, String>()
            if (obj.has("contextInputs")) {
                val mapObj = ShortcutJson.requireObject(obj, "contextInputs")
                if (mapObj.length() > MAX_INPUTS) throw IOException("INVALID_ARGUMENT")
                val ks = mapObj.keys()
                while (ks.hasNext()) {
                    val k = ks.next()
                    if (k !in declaredInputs) throw IOException("INVALID_ARGUMENT")
                    val v = ShortcutJson.requireString(mapObj, k)
                    if (v !in SIDEKICK_CONTEXT_SOURCES) throw IOException("INVALID_ARGUMENT")
                    contextInputs[k] = v
                }
            }
            return SidekickConfig(
                enabled = enabled,
                icon = icon,
                shortLabel = shortLabel,
                packages = packages,
                screens = screens,
                triggers = triggers,
                contextInputs = contextInputs,
            )
        }

        @JvmStatic
        @Throws(IOException::class)
        fun parseAppId(appId: String): Pair<String, String> {
            if (appId.length > MAX_APP_ID_LENGTH || !ShortcutJson.COMPONENT_PATTERN.matches(appId)) {
                throw IOException("INVALID_ARGUMENT")
            }
            val parts = appId.split('/', limit = 2)
            val pkg = parts[0]
            val activity = parts[1]
            if (!Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$").matches(pkg)) {
                throw IOException("INVALID_ARGUMENT")
            }
            val normalized = pkg + "/" + if (activity.startsWith('.')) pkg + activity else activity
            return pkg to normalized
        }

        @JvmStatic
        @Throws(IOException::class)
        fun parseSelector(obj: JSONObject): Selector {
            ShortcutJson.requireOnlyKeys(obj, SELECTOR_KEYS)
            val predicate = parsePredicateFields(obj)
            if (!predicate.hasAnyField()) throw IOException("INVALID_ARGUMENT")
            val ancestor = if (obj.has("ancestor")) {
                val ancObj = ShortcutJson.requireObject(obj, "ancestor")
                ShortcutJson.requireOnlyKeys(ancObj, PREDICATE_KEYS)
                val ancPred = parsePredicateFields(ancObj)
                if (!ancPred.hasAnyField()) throw IOException("INVALID_ARGUMENT")
                ancPred
            } else null
            return Selector(predicate = predicate, ancestor = ancestor)
        }

        private fun parsePredicateFields(obj: JSONObject): NodePredicate {
            val resourceId = parseOptionalPredicateString(obj, "resourceId")
            val className = parseOptionalPredicateString(obj, "className")
            val text = parseOptionalPredicateString(obj, "text")
            val contentDescription = parseOptionalPredicateString(obj, "contentDescription")
            val heading = if (obj.has("heading")) ShortcutJson.requireBoolean(obj, "heading") else null
            return NodePredicate(resourceId, className, text, contentDescription, heading)
        }

        private fun parseOptionalPredicateString(obj: JSONObject, key: String): String? {
            if (!obj.has(key)) return null
            val value = obj.get(key)
            if (value !is String || value.isEmpty() ||
                ShortcutJson.codePointCount(value) > MAX_PREDICATE_STRING_CODE_POINTS
            ) {
                throw IOException("INVALID_ARGUMENT")
            }
            return value
        }

        private fun parseRetryPolicy(obj: JSONObject): RetryPolicy? {
            if (!obj.has("retry")) return null
            val rObj = ShortcutJson.requireObject(obj, "retry")
            ShortcutJson.requireOnlyKeys(rObj, RETRY_KEYS)
            val maxAttempts = ShortcutJson.requireInt(rObj, "maxAttempts").also {
                if (it < 1 || it > 5) throw IOException("INVALID_ARGUMENT")
            }
            val backoffMs = if (rObj.has("backoffMs")) {
                ShortcutJson.requireInt(rObj, "backoffMs").also {
                    if (it < 100 || it > 5_000) throw IOException("INVALID_ARGUMENT")
                }
            } else 300
            return RetryPolicy(maxAttempts, backoffMs)
        }

        private fun parseStepList(
            stepsArr: JSONArray,
            depth: Int,
            declaredInputs: Set<String>,
            seenStepIds: MutableSet<String>,
            seenOutputNames: MutableSet<String>,
            totalStepCounter: IntArray,
            hasRootApp: Boolean,
            insideParallel: Boolean,
        ): List<Step> {
            if (depth > MAX_NESTING_DEPTH) throw IOException("INVALID_ARGUMENT")
            val out = ArrayList<Step>(stepsArr.length())
            for (index in 0 until stepsArr.length()) {
                totalStepCounter[0]++
                if (totalStepCounter[0] > MAX_STEPS) throw IOException("INVALID_ARGUMENT")
                val rawStep = stepsArr.get(index) as? JSONObject ?: throw IOException("INVALID_ARGUMENT")
                out.add(
                    parseStep(
                        obj = rawStep,
                        index = index,
                        depth = depth,
                        declaredInputs = declaredInputs,
                        seenStepIds = seenStepIds,
                        seenOutputNames = seenOutputNames,
                        totalStepCounter = totalStepCounter,
                        hasRootApp = hasRootApp,
                        insideParallel = insideParallel,
                    ),
                )
            }
            return out
        }

        private fun parseStep(
            obj: JSONObject,
            index: Int,
            depth: Int,
            declaredInputs: Set<String>,
            seenStepIds: MutableSet<String>,
            seenOutputNames: MutableSet<String>,
            totalStepCounter: IntArray,
            hasRootApp: Boolean,
            insideParallel: Boolean,
        ): Step {
            val id = ShortcutJson.requireString(obj, "id")
            if (!ShortcutJson.isIdentifier(id) || !seenStepIds.add(id)) {
                throw IOException("INVALID_ARGUMENT")
            }
            val label = if (obj.has("label")) {
                validateDisplayString(ShortcutJson.requireString(obj, "label"), MAX_LABEL_CODE_POINTS)
            } else null
            val retry = parseRetryPolicy(obj)
            val onError = if (obj.has("onError")) {
                ErrorPolicy.fromWire(ShortcutJson.requireString(obj, "onError"))
            } else ErrorPolicy.FAIL

            val op = ShortcutJson.requireString(obj, "op")
            if (insideParallel && op in setOf(OP_LAUNCH, OP_SWITCH_APP, OP_WAIT_FOR, OP_READ, OP_CLICK, OP_SCROLL, OP_SET_TEXT)) {
                throw IOException("INVALID_ARGUMENT")
            }

            fun registerOutput(name: String): String {
                if (!ShortcutJson.isIdentifier(name)) throw IOException("INVALID_ARGUMENT")
                seenOutputNames.add(name)
                if (seenOutputNames.size > MAX_OUTPUTS) throw IOException("INVALID_ARGUMENT")
                return name
            }

            return when (op) {
                OP_LAUNCH -> {
                    if (depth != 0 || index != 0 || !hasRootApp) throw IOException("INVALID_ARGUMENT")
                    ShortcutJson.requireOnlyKeys(obj, LAUNCH_KEYS)
                    Step.Launch(id = id, label = label, retry = retry, onError = onError)
                }
                OP_WAIT_FOR -> {
                    ShortcutJson.requireOnlyKeys(obj, WAIT_FOR_KEYS)
                    Step.WaitFor(
                        id = id, label = label,
                        selector = parseSelector(ShortcutJson.requireObject(obj, "selector")),
                        timeoutMs = parseTimeout(obj),
                        stopIf = parseStopIf(obj),
                        fallbackSelectors = parseFallbackSelectors(obj),
                        heal = ShortcutJson.optionalBoolean(obj, "heal", false),
                        retry = retry, onError = onError,
                    )
                }
                OP_READ -> {
                    ShortcutJson.requireOnlyKeys(obj, READ_KEYS)
                    Step.Read(
                        id = id, label = label,
                        selector = parseSelector(ShortcutJson.requireObject(obj, "selector")),
                        field = ReadField.fromWire(ShortcutJson.requireString(obj, "field")),
                        output = registerOutput(ShortcutJson.requireString(obj, "output")),
                        timeoutMs = parseTimeout(obj),
                        stopIf = parseStopIf(obj),
                        fallbackSelectors = parseFallbackSelectors(obj),
                        heal = ShortcutJson.optionalBoolean(obj, "heal", false),
                        retry = retry, onError = onError,
                    )
                }
                OP_CLICK -> {
                    ShortcutJson.requireOnlyKeys(obj, CLICK_KEYS)
                    Step.Click(
                        id = id, label = label,
                        selector = parseSelector(ShortcutJson.requireObject(obj, "selector")),
                        timeoutMs = parseTimeout(obj),
                        stopIf = parseStopIf(obj),
                        fallbackSelectors = parseFallbackSelectors(obj),
                        heal = ShortcutJson.optionalBoolean(obj, "heal", false),
                        retry = retry, onError = onError,
                    )
                }
                OP_SCROLL -> {
                    ShortcutJson.requireOnlyKeys(obj, SCROLL_KEYS)
                    Step.Scroll(
                        id = id, label = label,
                        selector = parseSelector(ShortcutJson.requireObject(obj, "selector")),
                        direction = ScrollDirection.fromWire(ShortcutJson.requireString(obj, "direction")),
                        timeoutMs = parseTimeout(obj),
                        stopIf = parseStopIf(obj),
                        fallbackSelectors = parseFallbackSelectors(obj),
                        heal = ShortcutJson.optionalBoolean(obj, "heal", false),
                        retry = retry, onError = onError,
                    )
                }
                OP_SET_TEXT -> {
                    ShortcutJson.requireOnlyKeys(obj, SET_TEXT_KEYS)
                    val hasInput = obj.has("input")
                    val hasTemplate = obj.has("template")
                    if (hasInput == hasTemplate) throw IOException("INVALID_ARGUMENT")
                    val inputRef = if (hasInput) {
                        ShortcutJson.requireString(obj, "input").also {
                            if (it !in declaredInputs) throw IOException("INVALID_ARGUMENT")
                        }
                    } else ""
                    val templateStr = if (hasTemplate) validateTemplateString(ShortcutJson.requireString(obj, "template")) else null
                    Step.SetText(
                        id = id, label = label,
                        selector = parseSelector(ShortcutJson.requireObject(obj, "selector")),
                        input = inputRef,
                        timeoutMs = parseTimeout(obj),
                        stopIf = parseStopIf(obj),
                        submit = ShortcutJson.optionalBoolean(obj, "submit", false),
                        template = templateStr,
                        fallbackSelectors = parseFallbackSelectors(obj),
                        heal = ShortcutJson.optionalBoolean(obj, "heal", false),
                        retry = retry, onError = onError,
                    )
                }
                OP_SWITCH_APP -> {
                    ShortcutJson.requireOnlyKeys(obj, SWITCH_APP_KEYS)
                    val targetAppId = ShortcutJson.requireString(obj, "appId")
                    val (pkg, normComp) = parseAppId(targetAppId)
                    val timeout = if (obj.has("timeoutMs")) parseTimeout(obj) else 5_000
                    Step.SwitchApp(
                        id = id, label = label,
                        appId = targetAppId, packageName = pkg, normalizedComponent = normComp,
                        timeoutMs = timeout, retry = retry, onError = onError,
                    )
                }
                OP_SET_VAR -> {
                    ShortcutJson.requireOnlyKeys(obj, SET_VAR_KEYS)
                    val output = registerOutput(ShortcutJson.requireString(obj, "output"))
                    val transform = if (obj.has("transform")) {
                        TransformOp.fromWire(ShortcutJson.requireString(obj, "transform"))
                    } else TransformOp.TEMPLATE
                    val template = if (obj.has("template")) validateTemplateString(ShortcutJson.requireString(obj, "template")) else null
                    val source = if (obj.has("source")) validateTemplateString(ShortcutJson.requireString(obj, "source")) else null
                    val pattern = if (obj.has("pattern")) validateTemplateString(ShortcutJson.requireString(obj, "pattern")) else null
                    val replacement = if (obj.has("replacement")) validateTemplateString(ShortcutJson.requireString(obj, "replacement")) else null
                    val mathOp = ShortcutJson.optionalString(obj, "mathOp")
                    val operand = if (obj.has("operand")) validateTemplateString(ShortcutJson.requireString(obj, "operand")) else null
                    when (transform) {
                        TransformOp.TEMPLATE -> if (template == null) throw IOException("INVALID_ARGUMENT")
                        TransformOp.REGEX, TransformOp.JSON_PATH -> if (source == null || pattern == null) throw IOException("INVALID_ARGUMENT")
                        TransformOp.REPLACE -> if (source == null || pattern == null || replacement == null) throw IOException("INVALID_ARGUMENT")
                        TransformOp.MATH -> {
                            if (source == null || operand == null || mathOp !in setOf("add", "sub", "mul", "div")) {
                                throw IOException("INVALID_ARGUMENT")
                            }
                        }
                        else -> if (source == null && template == null) throw IOException("INVALID_ARGUMENT")
                    }
                    Step.SetVar(
                        id = id, label = label, output = output, transform = transform,
                        template = template, source = source, pattern = pattern,
                        replacement = replacement, mathOp = mathOp, operand = operand,
                        retry = retry, onError = onError,
                    )
                }
                OP_IF -> {
                    ShortcutJson.requireOnlyKeys(obj, IF_KEYS)
                    val condObj = ShortcutJson.requireObject(obj, "condition")
                    ShortcutJson.requireOnlyKeys(condObj, CONDITION_KEYS)
                    val condOp = ConditionOp.fromWire(ShortcutJson.requireString(condObj, "op"))
                    if (insideParallel && condOp == ConditionOp.UI_EXISTS) throw IOException("INVALID_ARGUMENT")
                    val left = if (condObj.has("left")) validateTemplateString(ShortcutJson.requireString(condObj, "left")) else null
                    val right = if (condObj.has("right")) validateTemplateString(ShortcutJson.requireString(condObj, "right")) else null
                    val condSelector = if (condObj.has("selector")) parseSelector(ShortcutJson.requireObject(condObj, "selector")) else null
                    when (condOp) {
                        ConditionOp.UI_EXISTS -> if (condSelector == null) throw IOException("INVALID_ARGUMENT")
                        ConditionOp.EXISTS, ConditionOp.EMPTY -> if (left == null) throw IOException("INVALID_ARGUMENT")
                        else -> if (left == null || right == null) throw IOException("INVALID_ARGUMENT")
                    }
                    val thenArr = ShortcutJson.requireArray(obj, "then")
                    if (thenArr.length() < 1) throw IOException("INVALID_ARGUMENT")
                    val thenSteps = parseStepList(thenArr, depth + 1, declaredInputs, seenStepIds, seenOutputNames, totalStepCounter, hasRootApp, insideParallel)
                    val elseSteps = if (obj.has("else")) {
                        parseStepList(ShortcutJson.requireArray(obj, "else"), depth + 1, declaredInputs, seenStepIds, seenOutputNames, totalStepCounter, hasRootApp, insideParallel)
                    } else emptyList()
                    Step.IfBranch(
                        id = id, label = label,
                        condition = Condition(condOp, left, right, condSelector),
                        thenSteps = thenSteps, elseSteps = elseSteps,
                        retry = retry, onError = onError,
                    )
                }
                OP_REPEAT -> {
                    ShortcutJson.requireOnlyKeys(obj, REPEAT_KEYS)
                    val hasCount = obj.has("count")
                    val hasOver = obj.has("over")
                    if (hasCount == hasOver) throw IOException("INVALID_ARGUMENT")
                    val count = if (hasCount) {
                        ShortcutJson.requireInt(obj, "count").also {
                            if (it < 1 || it > MAX_LOOP_ITERATIONS) throw IOException("INVALID_ARGUMENT")
                        }
                    } else null
                    val over = if (hasOver) validateTemplateString(ShortcutJson.requireString(obj, "over")) else null
                    val delimiter = if (obj.has("delimiter")) ShortcutJson.requireString(obj, "delimiter").take(8) else ","
                    val itemVar = if (obj.has("itemVar")) {
                        ShortcutJson.requireString(obj, "itemVar").also {
                            if (!ShortcutJson.isIdentifier(it)) throw IOException("INVALID_ARGUMENT")
                        }
                    } else "item"
                    val maxIter = if (obj.has("maxIterations")) {
                        ShortcutJson.requireInt(obj, "maxIterations").also {
                            if (it < 1 || it > MAX_LOOP_ITERATIONS) throw IOException("INVALID_ARGUMENT")
                        }
                    } else MAX_LOOP_ITERATIONS
                    val innerArr = ShortcutJson.requireArray(obj, "steps")
                    if (innerArr.length() < 1) throw IOException("INVALID_ARGUMENT")
                    val innerSteps = parseStepList(innerArr, depth + 1, declaredInputs, seenStepIds, seenOutputNames, totalStepCounter, hasRootApp, insideParallel)
                    Step.RepeatLoop(
                        id = id, label = label, count = count, over = over,
                        delimiter = delimiter, itemVar = itemVar, maxIterations = maxIter,
                        steps = innerSteps, retry = retry, onError = onError,
                    )
                }
                OP_TRY_CATCH -> {
                    ShortcutJson.requireOnlyKeys(obj, TRY_CATCH_KEYS)
                    val tryArr = ShortcutJson.requireArray(obj, "try")
                    val catchArr = ShortcutJson.requireArray(obj, "catch")
                    if (tryArr.length() < 1 || catchArr.length() < 1) throw IOException("INVALID_ARGUMENT")
                    val errVar = if (obj.has("errorVar")) {
                        ShortcutJson.requireString(obj, "errorVar").also {
                            if (!ShortcutJson.isIdentifier(it)) throw IOException("INVALID_ARGUMENT")
                        }
                    } else "error"
                    val trySteps = parseStepList(tryArr, depth + 1, declaredInputs, seenStepIds, seenOutputNames, totalStepCounter, hasRootApp, insideParallel)
                    val catchSteps = parseStepList(catchArr, depth + 1, declaredInputs, seenStepIds, seenOutputNames, totalStepCounter, hasRootApp, insideParallel)
                    Step.TryCatch(
                        id = id, label = label, trySteps = trySteps, catchSteps = catchSteps,
                        errorVar = errVar, retry = retry, onError = onError,
                    )
                }
                OP_PARALLEL -> {
                    if (insideParallel) throw IOException("INVALID_ARGUMENT")
                    ShortcutJson.requireOnlyKeys(obj, PARALLEL_KEYS)
                    val branchesArr = ShortcutJson.requireArray(obj, "branches")
                    if (branchesArr.length() < 2 || branchesArr.length() > MAX_PARALLEL_BRANCHES) {
                        throw IOException("INVALID_ARGUMENT")
                    }
                    val branches = ArrayList<List<Step>>(branchesArr.length())
                    for (bIdx in 0 until branchesArr.length()) {
                        val bArr = branchesArr.get(bIdx) as? JSONArray ?: throw IOException("INVALID_ARGUMENT")
                        if (bArr.length() < 1) throw IOException("INVALID_ARGUMENT")
                        branches.add(
                            parseStepList(bArr, depth + 1, declaredInputs, seenStepIds, seenOutputNames, totalStepCounter, hasRootApp, insideParallel = true),
                        )
                    }
                    Step.Parallel(id = id, label = label, branches = branches, retry = retry, onError = onError)
                }
                OP_DELAY -> {
                    ShortcutJson.requireOnlyKeys(obj, DELAY_KEYS)
                    val ms = ShortcutJson.requireInt(obj, "ms").also {
                        if (it < MIN_DELAY_MS || it > MAX_DELAY_MS) throw IOException("INVALID_ARGUMENT")
                    }
                    Step.Delay(id = id, label = label, ms = ms, retry = retry, onError = onError)
                }
                OP_RETURN -> {
                    ShortcutJson.requireOnlyKeys(obj, RETURN_KEYS)
                    val outs = LinkedHashMap<String, String>()
                    if (obj.has("outputs")) {
                        val outObj = ShortcutJson.requireObject(obj, "outputs")
                        val ks = outObj.keys()
                        while (ks.hasNext()) {
                            val k = registerOutput(ks.next())
                            outs[k] = validateTemplateString(ShortcutJson.requireString(outObj, k))
                        }
                    }
                    Step.Return(id = id, label = label, outputs = outs, retry = retry, onError = onError)
                }
                OP_CALL_SHORTCUT -> {
                    ShortcutJson.requireOnlyKeys(obj, CALL_SHORTCUT_KEYS)
                    val targetId = ShortcutJson.requireString(obj, "shortcutId")
                    if (!ShortcutJson.isLowercaseUuid(targetId)) throw IOException("INVALID_ARGUMENT")
                    val mapped = LinkedHashMap<String, String>()
                    if (obj.has("inputs")) {
                        val inpObj = ShortcutJson.requireObject(obj, "inputs")
                        val keys = inpObj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            if (!ShortcutJson.isIdentifier(k)) throw IOException("INVALID_ARGUMENT")
                            mapped[k] = validateTemplateString(ShortcutJson.requireString(inpObj, k))
                        }
                    }
                    val prefix = if (obj.has("outputPrefix")) {
                        ShortcutJson.requireString(obj, "outputPrefix").also {
                            if (!ShortcutJson.isIdentifier(it)) throw IOException("INVALID_ARGUMENT")
                        }
                    } else null
                    Step.CallShortcut(
                        id = id, label = label, shortcutId = targetId,
                        inputs = mapped, outputPrefix = prefix, retry = retry, onError = onError,
                    )
                }
                OP_KV_GET -> {
                    ShortcutJson.requireOnlyKeys(obj, KV_GET_KEYS)
                    val key = validateKvKey(ShortcutJson.requireString(obj, "key"))
                    val scope = ShortcutJson.optionalString(obj, "scope") ?: "shortcut"
                    if (scope !in setOf("shortcut", "global")) throw IOException("INVALID_ARGUMENT")
                    val defVal = if (obj.has("default")) validateTemplateString(ShortcutJson.requireString(obj, "default")) else null
                    val output = registerOutput(ShortcutJson.requireString(obj, "output"))
                    Step.KvGet(id = id, label = label, key = key, scope = scope, defaultValue = defVal, output = output, retry = retry, onError = onError)
                }
                OP_KV_SET -> {
                    ShortcutJson.requireOnlyKeys(obj, KV_SET_KEYS)
                    val key = validateKvKey(ShortcutJson.requireString(obj, "key"))
                    val scope = ShortcutJson.optionalString(obj, "scope") ?: "shortcut"
                    if (scope !in setOf("shortcut", "global")) throw IOException("INVALID_ARGUMENT")
                    val value = validateTemplateString(ShortcutJson.requireString(obj, "value"))
                    Step.KvSet(id = id, label = label, key = key, scope = scope, value = value, retry = retry, onError = onError)
                }
                OP_DEVICE_ENV -> {
                    ShortcutJson.requireOnlyKeys(obj, DEVICE_ENV_KEYS)
                    val output = registerOutput(ShortcutJson.optionalString(obj, "output") ?: "env")
                    Step.DeviceEnv(id = id, label = label, output = output, retry = retry, onError = onError)
                }
                OP_SETTING_GET -> {
                    ShortcutJson.requireOnlyKeys(obj, SETTING_GET_KEYS)
                    val ns = ShortcutJson.requireString(obj, "namespace")
                    if (ns !in setOf("system", "global", "secure")) throw IOException("INVALID_ARGUMENT")
                    val key = ShortcutJson.requireString(obj, "key")
                    if (!Regex("^[a-zA-Z0-9_.-]{1,80}$").matches(key)) throw IOException("INVALID_ARGUMENT")
                    val output = registerOutput(ShortcutJson.requireString(obj, "output"))
                    Step.SettingGet(id = id, label = label, namespace = ns, key = key, output = output, retry = retry, onError = onError)
                }
                OP_SETTING_SET -> {
                    ShortcutJson.requireOnlyKeys(obj, SETTING_SET_KEYS)
                    val ns = ShortcutJson.requireString(obj, "namespace")
                    if (ns !in setOf("system", "global")) throw IOException("INVALID_ARGUMENT")
                    val key = ShortcutJson.requireString(obj, "key")
                    if (key !in SAFE_WRITABLE_SETTINGS) throw IOException("INVALID_ARGUMENT")
                    val value = validateTemplateString(ShortcutJson.requireString(obj, "value"))
                    Step.SettingSet(id = id, label = label, namespace = ns, key = key, value = value, retry = retry, onError = onError)
                }
                OP_CLIPBOARD_GET -> {
                    ShortcutJson.requireOnlyKeys(obj, CLIPBOARD_GET_KEYS)
                    val output = registerOutput(ShortcutJson.optionalString(obj, "output") ?: "clipboard")
                    Step.ClipboardGet(id = id, label = label, output = output, retry = retry, onError = onError)
                }
                OP_CLIPBOARD_SET -> {
                    ShortcutJson.requireOnlyKeys(obj, CLIPBOARD_SET_KEYS)
                    val value = validateTemplateString(ShortcutJson.requireString(obj, "value"))
                    Step.ClipboardSet(id = id, label = label, value = value, retry = retry, onError = onError)
                }
                OP_MEDIA_CONTROL -> {
                    ShortcutJson.requireOnlyKeys(obj, MEDIA_CONTROL_KEYS)
                    val action = ShortcutJson.requireString(obj, "action")
                    if (action !in MEDIA_ACTIONS) throw IOException("INVALID_ARGUMENT")
                    Step.MediaControl(id = id, label = label, action = action, retry = retry, onError = onError)
                }
                OP_HTTP_FETCH -> {
                    ShortcutJson.requireOnlyKeys(obj, HTTP_FETCH_KEYS)
                    val method = (ShortcutJson.optionalString(obj, "method") ?: "GET").uppercase()
                    if (method !in setOf("GET", "POST", "PUT")) throw IOException("INVALID_ARGUMENT")
                    val url = validateTemplateString(ShortcutJson.requireString(obj, "url"))
                    if (!isSafeHttpUrlTemplate(url)) throw IOException("INVALID_ARGUMENT")
                    val headers = LinkedHashMap<String, String>()
                    if (obj.has("headers")) {
                        val hObj = ShortcutJson.requireObject(obj, "headers")
                        if (hObj.length() > 8) throw IOException("INVALID_ARGUMENT")
                        val ks = hObj.keys()
                        while (ks.hasNext()) {
                            val k = ks.next()
                            if (k.isBlank() || k.length > 64) throw IOException("INVALID_ARGUMENT")
                            headers[k] = validateTemplateString(ShortcutJson.requireString(hObj, k))
                        }
                    }
                    val body = if (obj.has("body")) validateTemplateString(ShortcutJson.requireString(obj, "body")) else null
                    val timeout = if (obj.has("timeoutMs")) {
                        ShortcutJson.requireInt(obj, "timeoutMs").also {
                            if (it < 500 || it > MAX_HTTP_TIMEOUT_MS) throw IOException("INVALID_ARGUMENT")
                        }
                    } else 8_000
                    val output = registerOutput(ShortcutJson.requireString(obj, "output"))
                    Step.HttpFetch(
                        id = id, label = label, method = method, url = url, headers = headers,
                        body = body, timeoutMs = timeout, output = output, retry = retry, onError = onError,
                    )
                }
                OP_MEMORY_SEARCH -> {
                    ShortcutJson.requireOnlyKeys(obj, MEMORY_SEARCH_KEYS)
                    val query = validateTemplateString(ShortcutJson.requireString(obj, "query"))
                    val limit = if (obj.has("limit")) {
                        ShortcutJson.requireInt(obj, "limit").also {
                            if (it < 1 || it > 10) throw IOException("INVALID_ARGUMENT")
                        }
                    } else 5
                    val output = registerOutput(ShortcutJson.requireString(obj, "output"))
                    Step.MemorySearch(id = id, label = label, query = query, limit = limit, output = output, retry = retry, onError = onError)
                }
                OP_AI_TRANSFORM -> {
                    ShortcutJson.requireOnlyKeys(obj, AI_TRANSFORM_KEYS)
                    val mode = AiMode.fromWire(ShortcutJson.requireString(obj, "mode"))
                    val prompt = validateTemplateString(ShortcutJson.requireString(obj, "prompt"))
                    val choices = if (obj.has("choices")) {
                        val arr = ShortcutJson.requireArray(obj, "choices")
                        if (arr.length() < 2 || arr.length() > 8) throw IOException("INVALID_ARGUMENT")
                        (0 until arr.length()).map { idx ->
                            val v = arr.get(idx) as? String ?: throw IOException("INVALID_ARGUMENT")
                            validateDisplayString(v, 48)
                        }
                    } else emptyList()
                    val fallback = if (obj.has("fallbackTemplate")) {
                        validateTemplateString(ShortcutJson.requireString(obj, "fallbackTemplate"))
                    } else null
                    val output = registerOutput(ShortcutJson.requireString(obj, "output"))
                    val timeout = if (obj.has("timeoutMs")) {
                        ShortcutJson.requireInt(obj, "timeoutMs").also {
                            if (it < MIN_TIMEOUT_MS || it > MAX_AI_TIMEOUT_MS) throw IOException("INVALID_ARGUMENT")
                        }
                    } else 15_000
                    Step.AiTransform(
                        id = id, label = label, mode = mode, prompt = prompt,
                        choices = choices, fallbackTemplate = fallback, output = output,
                        timeoutMs = timeout, retry = retry, onError = onError,
                    )
                }
                OP_NOTIFY -> {
                    ShortcutJson.requireOnlyKeys(obj, NOTIFY_KEYS)
                    val nTitle = validateTemplateString(ShortcutJson.requireString(obj, "title"))
                    val nBody = validateTemplateString(ShortcutJson.requireString(obj, "body"))
                    val channel = ShortcutJson.optionalString(obj, "channel") ?: "island"
                    if (channel !in setOf("island", "notification")) throw IOException("INVALID_ARGUMENT")
                    Step.Notify(id = id, label = label, title = nTitle, body = nBody, channel = channel, retry = retry, onError = onError)
                }
                OP_NOTEBOOK_SAVE -> {
                    ShortcutJson.requireOnlyKeys(obj, NOTEBOOK_SAVE_KEYS)
                    val nTitle = validateTemplateString(ShortcutJson.requireString(obj, "title"))
                    val nBody = validateTemplateString(ShortcutJson.requireString(obj, "body"))
                    val category = ShortcutJson.optionalString(obj, "category")?.let { validateTemplateString(it) } ?: ""
                    val srcPkg = ShortcutJson.optionalString(obj, "sourcePackage")?.let { validateTemplateString(it) } ?: ""
                    val srcLabel = ShortcutJson.optionalString(obj, "sourceLabel")?.let { validateTemplateString(it) } ?: ""
                    val srcUrl = ShortcutJson.optionalString(obj, "sourceUrl")?.let { validateTemplateString(it) } ?: ""
                    val output = ShortcutJson.optionalString(obj, "output")?.let { registerOutput(it) }
                    Step.NotebookSave(
                        id = id, label = label, title = nTitle, body = nBody,
                        category = category, sourcePackage = srcPkg, sourceLabel = srcLabel,
                        sourceUrl = srcUrl, output = output, retry = retry, onError = onError,
                    )
                }
                else -> throw IOException("INVALID_ARGUMENT")
            }
        }

        private fun isSafeHttpUrlTemplate(url: String): Boolean {
            // A template without placeholders is checked exactly; one with placeholders must at
            // least fix the scheme here, and the resolved URL is checked again before every fetch.
            if (!url.contains("{{")) return ShortcutFlow.isAllowedHttpUrl(url)
            val trimmed = url.trim().lowercase()
            return trimmed.startsWith("https://") ||
                trimmed.startsWith("http://127.0.0.1") ||
                trimmed.startsWith("http://localhost")
        }

        private fun validateKvKey(key: String): String {
            if (!Regex("^[a-zA-Z0-9_.:-]{1,64}$").matches(key)) throw IOException("INVALID_ARGUMENT")
            return key
        }

        private fun parseFallbackSelectors(obj: JSONObject): List<Selector> {
            if (!obj.has("fallbackSelectors")) return emptyList()
            val arr = ShortcutJson.requireArray(obj, "fallbackSelectors")
            if (arr.length() > MAX_FALLBACK_SELECTORS) throw IOException("INVALID_ARGUMENT")
            return (0 until arr.length()).map { idx ->
                val item = arr.get(idx) as? JSONObject ?: throw IOException("INVALID_ARGUMENT")
                parseSelector(item)
            }
        }

        private fun validateTemplateString(value: String): String {
            if (ShortcutJson.codePointCount(value) > MAX_TEMPLATE_CODE_POINTS) {
                throw IOException("INVALID_ARGUMENT")
            }
            return value
        }

        private fun parseTimeout(obj: JSONObject): Int {
            val timeout = ShortcutJson.requireInt(obj, "timeoutMs")
            if (timeout < MIN_TIMEOUT_MS || timeout > MAX_TIMEOUT_MS) throw IOException("INVALID_ARGUMENT")
            return timeout
        }

        private fun parseStopIf(obj: JSONObject): List<StopIf> {
            if (!obj.has("stopIf")) return emptyList()
            val arr = ShortcutJson.requireArray(obj, "stopIf")
            if (arr.length() > MAX_STOP_IF_PER_STEP) throw IOException("INVALID_ARGUMENT")
            val result = ArrayList<StopIf>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.get(i) as? JSONObject ?: throw IOException("INVALID_ARGUMENT")
                ShortcutJson.requireOnlyKeys(item, STOP_IF_KEYS)
                val selector = parseSelector(ShortcutJson.requireObject(item, "selector"))
                val code = StopCode.fromWire(ShortcutJson.requireString(item, "code"))
                result.add(StopIf(selector = selector, code = code))
            }
            return result
        }

        @JvmStatic
        @Throws(IOException::class)
        fun validateDisplayString(value: String, maxCodePoints: Int): String {
            if (value.isBlank()) throw IOException("INVALID_ARGUMENT")
            val count = ShortcutJson.codePointCount(value)
            if (count < 1 || count > maxCodePoints) throw IOException("INVALID_ARGUMENT")
            return value
        }

        @JvmStatic
        fun initialDraft(appId: String, title: String? = null): ShortcutDefinition {
            val (pkg, normalized) = parseAppId(appId)
            val resolvedTitle = title?.takeIf { it.isNotBlank() && ShortcutJson.codePointCount(it) <= MAX_TITLE_CODE_POINTS }
                ?: pkg.substringAfterLast('.').replaceFirstChar { it.uppercaseChar() }.take(MAX_TITLE_CODE_POINTS)
            return ShortcutDefinition(
                schema = SCHEMA,
                title = resolvedTitle,
                appId = appId,
                packageName = pkg,
                normalizedComponent = normalized,
                inputs = emptyMap(),
                steps = listOf(Step.Launch(id = "open")),
            )
        }
    }
}
