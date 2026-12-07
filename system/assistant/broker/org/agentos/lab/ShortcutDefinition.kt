package org.agentos.lab

import java.io.IOException
import java.nio.charset.StandardCharsets
import org.json.JSONArray
import org.json.JSONObject

/**
 * Portable `taku.shortcut/1` definition model, strict validator, and effect derivation.
 *
 * Portable documents bind one launcher component from `workspaces/apps` to an ordered list of
 * typed steps and carry zero grants, run results, or sample inputs.
 */
internal data class ShortcutDefinition(
    val schema: String,
    val title: String,
    val appId: String,
    val packageName: String,
    val normalizedComponent: String,
    val inputs: Map<String, InputSpec>,
    val steps: List<Step>,
) {
    enum class Effect(val wire: String) {
        READ("read"),
        APP_INPUT("appInput"),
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
        val type: String,
        val label: String,
    ) {
        fun toJson(): JSONObject = JSONObject().put("type", type).put("label", label)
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

    sealed class Step {
        abstract val id: String
        abstract val label: String?
        abstract val op: String

        data class Launch(
            override val id: String,
            override val label: String? = null,
        ) : Step() {
            override val op: String = OP_LAUNCH
        }

        data class WaitFor(
            override val id: String,
            override val label: String? = null,
            val selector: Selector,
            val timeoutMs: Int,
            val stopIf: List<StopIf> = emptyList(),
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
        ) : Step() {
            override val op: String = OP_READ
        }

        data class Click(
            override val id: String,
            override val label: String? = null,
            val selector: Selector,
            val timeoutMs: Int,
            val stopIf: List<StopIf> = emptyList(),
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
        ) : Step() {
            override val op: String = OP_SCROLL
        }

        data class SetText(
            override val id: String,
            override val label: String? = null,
            val selector: Selector,
            val input: String,
            val timeoutMs: Int,
            val stopIf: List<StopIf> = emptyList(),
            val submit: Boolean = false,
        ) : Step() {
            override val op: String = OP_SET_TEXT
        }

        fun isAppInput(): Boolean = this is Click || this is Scroll || this is SetText

        fun stepSelector(): Selector? = when (this) {
            is Launch -> null
            is WaitFor -> selector
            is Read -> selector
            is Click -> selector
            is Scroll -> selector
            is SetText -> selector
        }

        fun stepTimeoutMs(): Int? = when (this) {
            is Launch -> null
            is WaitFor -> timeoutMs
            is Read -> timeoutMs
            is Click -> timeoutMs
            is Scroll -> timeoutMs
            is SetText -> timeoutMs
        }

        fun stepStopIf(): List<StopIf> = when (this) {
            is Launch -> emptyList()
            is WaitFor -> stopIf
            is Read -> stopIf
            is Click -> stopIf
            is Scroll -> stopIf
            is SetText -> stopIf
        }

        fun withStopIfAppended(guard: StopIf): Step = when (this) {
            is Launch -> throw IOException("INVALID_ARGUMENT")
            is WaitFor -> copy(stopIf = stopIf + guard)
            is Read -> copy(stopIf = stopIf + guard)
            is Click -> copy(stopIf = stopIf + guard)
            is Scroll -> copy(stopIf = stopIf + guard)
            is SetText -> copy(stopIf = stopIf + guard)
        }

        fun withReplacedSelector(newSelector: Selector): Step = when (this) {
            is Launch -> throw IOException("INVALID_ARGUMENT")
            is WaitFor -> copy(selector = newSelector)
            is Read -> copy(selector = newSelector)
            is Click -> copy(selector = newSelector)
            is Scroll -> copy(selector = newSelector)
            is SetText -> copy(selector = newSelector)
        }

        fun toJson(): JSONObject {
            val obj = JSONObject().put("id", id).put("op", op)
            if (label != null) obj.put("label", label)
            when (this) {
                is Launch -> Unit
                is WaitFor -> {
                    obj.put("selector", selector.toJson())
                    if (stopIf.isNotEmpty()) obj.put("stopIf", stopIfJson(stopIf))
                    obj.put("timeoutMs", timeoutMs)
                }
                is Read -> {
                    obj.put("selector", selector.toJson())
                    obj.put("field", field.wire)
                    obj.put("output", output)
                    if (stopIf.isNotEmpty()) obj.put("stopIf", stopIfJson(stopIf))
                    obj.put("timeoutMs", timeoutMs)
                }
                is Click -> {
                    obj.put("selector", selector.toJson())
                    if (stopIf.isNotEmpty()) obj.put("stopIf", stopIfJson(stopIf))
                    obj.put("timeoutMs", timeoutMs)
                }
                is Scroll -> {
                    obj.put("selector", selector.toJson())
                    obj.put("direction", direction.wire)
                    if (stopIf.isNotEmpty()) obj.put("stopIf", stopIfJson(stopIf))
                    obj.put("timeoutMs", timeoutMs)
                }
                is SetText -> {
                    obj.put("selector", selector.toJson())
                    obj.put("input", input)
                    if (submit) obj.put("submit", true)
                    if (stopIf.isNotEmpty()) obj.put("stopIf", stopIfJson(stopIf))
                    obj.put("timeoutMs", timeoutMs)
                }
            }
            return obj
        }

        private fun stopIfJson(list: List<StopIf>): JSONArray {
            val arr = JSONArray()
            for (item in list) arr.put(item.toJson())
            return arr
        }
    }

    val effect: Effect
        get() = if (steps.any { it.isAppInput() }) Effect.APP_INPUT else Effect.READ

    val outputNames: List<String>
        get() = steps.mapNotNull { (it as? Step.Read)?.output }

    val inputNames: List<String>
        get() = inputs.keys.toList()

    /** Emits strictly the portable `taku.shortcut/1` JSON (zero grants, results, or sample inputs). */
    fun toPortableJson(): JSONObject {
        val inputsObj = JSONObject()
        for ((name, spec) in inputs) inputsObj.put(name, spec.toJson())
        val stepsArr = JSONArray()
        for (step in steps) stepsArr.put(step.toJson())
        return JSONObject()
            .put("schema", SCHEMA)
            .put("title", title)
            .put("appId", appId)
            .put("inputs", inputsObj)
            .put("steps", stepsArr)
    }

    /** Validates supplied runtime inputs against declared schema BEFORE allocating a screen. */
    @Throws(IOException::class)
    fun validateRunInputs(supplied: JSONObject): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        val keys = supplied.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key !in inputs) throw IOException("INVALID_ARGUMENT")
            val raw = supplied.get(key)
            if (raw !is String) throw IOException("INVALID_ARGUMENT")
            if (ShortcutJson.codePointCount(raw) > MAX_INPUT_VALUE_CODE_POINTS) {
                throw IOException("INVALID_ARGUMENT")
            }
            result[key] = raw
        }
        for (required in inputs.keys) {
            if (required !in result) throw IOException("INVALID_ARGUMENT")
        }
        return result
    }

    companion object {
        const val SCHEMA = "taku.shortcut/1"
        const val OP_LAUNCH = "launch"
        const val OP_WAIT_FOR = "waitFor"
        const val OP_READ = "read"
        const val OP_CLICK = "click"
        const val OP_SCROLL = "scroll"
        const val OP_SET_TEXT = "setText"

        const val MAX_STEPS = 32
        const val MAX_INPUTS = 16
        const val MAX_OUTPUTS = 16
        const val MAX_STOP_IF_PER_STEP = 8
        const val MAX_TITLE_CODE_POINTS = 80
        const val MAX_LABEL_CODE_POINTS = 80
        const val MAX_INPUT_VALUE_CODE_POINTS = 1024
        const val MIN_TIMEOUT_MS = 100
        const val MAX_TIMEOUT_MS = 10_000
        const val MAX_APP_ID_LENGTH = 400
        const val MAX_PREDICATE_STRING_CODE_POINTS = 512

        private val ROOT_KEYS = setOf("schema", "title", "appId", "inputs", "steps")
        private val INPUT_SPEC_KEYS = setOf("type", "label")
        private val PREDICATE_KEYS = setOf("resourceId", "className", "text", "contentDescription", "heading")
        private val SELECTOR_KEYS = PREDICATE_KEYS + "ancestor"
        private val STOP_IF_KEYS = setOf("selector", "code")
        private val LAUNCH_KEYS = setOf("id", "label", "op")
        private val WAIT_OR_CLICK_KEYS = setOf("id", "label", "op", "selector", "stopIf", "timeoutMs")
        private val READ_KEYS = setOf("id", "label", "op", "selector", "field", "output", "stopIf", "timeoutMs")
        private val SCROLL_KEYS = setOf("id", "label", "op", "selector", "direction", "stopIf", "timeoutMs")
        private val SET_TEXT_KEYS = setOf("id", "label", "op", "selector", "input", "submit", "stopIf", "timeoutMs")

        @JvmStatic
        @Throws(IOException::class)
        fun parseAndValidate(rawJson: String): ShortcutDefinition {
            val obj = ShortcutJson.parseObjectStrict(rawJson, ShortcutJson.MAX_DEFINITION_BYTES)
            return fromJson(obj)
        }

        @JvmStatic
        @Throws(IOException::class)
        fun fromJson(obj: JSONObject): ShortcutDefinition {
            val serializedBytes = obj.toString().toByteArray(StandardCharsets.UTF_8).size
            if (serializedBytes > ShortcutJson.MAX_DEFINITION_BYTES) {
                throw IOException("INVALID_ARGUMENT")
            }
            ShortcutJson.requireOnlyKeys(obj, ROOT_KEYS)
            val schema = ShortcutJson.requireString(obj, "schema")
            if (schema != SCHEMA) throw IOException("INVALID_ARGUMENT")

            val title = validateDisplayString(ShortcutJson.requireString(obj, "title"), MAX_TITLE_CODE_POINTS)
            val appId = ShortcutJson.requireString(obj, "appId")
            val (pkg, normalizedComponent) = parseAppId(appId)

            val inputsObj = ShortcutJson.requireObject(obj, "inputs")
            if (inputsObj.length() > MAX_INPUTS) throw IOException("INVALID_ARGUMENT")
            val inputs = LinkedHashMap<String, InputSpec>()
            val inputKeys = inputsObj.keys()
            while (inputKeys.hasNext()) {
                val name = inputKeys.next()
                if (!ShortcutJson.isIdentifier(name)) throw IOException("INVALID_ARGUMENT")
                val specObj = ShortcutJson.requireObject(inputsObj, name)
                ShortcutJson.requireOnlyKeys(specObj, INPUT_SPEC_KEYS)
                val type = ShortcutJson.requireString(specObj, "type")
                if (type != "string") throw IOException("INVALID_ARGUMENT")
                val label = validateDisplayString(ShortcutJson.requireString(specObj, "label"), MAX_LABEL_CODE_POINTS)
                inputs[name] = InputSpec(type = type, label = label)
            }

            val stepsArr = ShortcutJson.requireArray(obj, "steps")
            if (stepsArr.length() < 1 || stepsArr.length() > MAX_STEPS) throw IOException("INVALID_ARGUMENT")
            val steps = ArrayList<Step>(stepsArr.length())
            val seenStepIds = HashSet<String>()
            val seenOutputNames = HashSet<String>()

            for (index in 0 until stepsArr.length()) {
                val rawStep = stepsArr.get(index) as? JSONObject ?: throw IOException("INVALID_ARGUMENT")
                val step = parseStep(rawStep, index, inputs.keys, seenStepIds, seenOutputNames)
                steps.add(step)
            }
            if (steps.firstOrNull() !is Step.Launch) throw IOException("INVALID_ARGUMENT")

            return ShortcutDefinition(
                schema = schema,
                title = title,
                appId = appId,
                packageName = pkg,
                normalizedComponent = normalizedComponent,
                inputs = inputs,
                steps = steps,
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
            } else {
                null
            }
            return Selector(predicate = predicate, ancestor = ancestor)
        }

        private fun parsePredicateFields(obj: JSONObject): NodePredicate {
            val resourceId = parseOptionalPredicateString(obj, "resourceId")
            val className = parseOptionalPredicateString(obj, "className")
            val text = parseOptionalPredicateString(obj, "text")
            val contentDescription = parseOptionalPredicateString(obj, "contentDescription")
            val heading = if (obj.has("heading")) ShortcutJson.requireBoolean(obj, "heading") else null
            return NodePredicate(
                resourceId = resourceId,
                className = className,
                text = text,
                contentDescription = contentDescription,
                heading = heading,
            )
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

        private fun parseStep(
            obj: JSONObject,
            index: Int,
            declaredInputs: Set<String>,
            seenStepIds: MutableSet<String>,
            seenOutputNames: MutableSet<String>,
        ): Step {
            val id = ShortcutJson.requireString(obj, "id")
            if (!ShortcutJson.isIdentifier(id) || !seenStepIds.add(id)) {
                throw IOException("INVALID_ARGUMENT")
            }
            val label = if (obj.has("label")) {
                validateDisplayString(ShortcutJson.requireString(obj, "label"), MAX_LABEL_CODE_POINTS)
            } else {
                null
            }
            val op = ShortcutJson.requireString(obj, "op")
            if (op == OP_LAUNCH) {
                if (index != 0) throw IOException("INVALID_ARGUMENT")
                ShortcutJson.requireOnlyKeys(obj, LAUNCH_KEYS)
                return Step.Launch(id = id, label = label)
            }
            if (index == 0) throw IOException("INVALID_ARGUMENT")

            return when (op) {
                OP_WAIT_FOR -> {
                    ShortcutJson.requireOnlyKeys(obj, WAIT_OR_CLICK_KEYS)
                    Step.WaitFor(
                        id = id,
                        label = label,
                        selector = parseSelector(ShortcutJson.requireObject(obj, "selector")),
                        timeoutMs = parseTimeout(obj),
                        stopIf = parseStopIf(obj),
                    )
                }
                OP_READ -> {
                    ShortcutJson.requireOnlyKeys(obj, READ_KEYS)
                    val field = ReadField.fromWire(ShortcutJson.requireString(obj, "field"))
                    val output = ShortcutJson.requireString(obj, "output")
                    if (!ShortcutJson.isIdentifier(output) || !seenOutputNames.add(output) ||
                        seenOutputNames.size > MAX_OUTPUTS
                    ) {
                        throw IOException("INVALID_ARGUMENT")
                    }
                    Step.Read(
                        id = id,
                        label = label,
                        selector = parseSelector(ShortcutJson.requireObject(obj, "selector")),
                        field = field,
                        output = output,
                        timeoutMs = parseTimeout(obj),
                        stopIf = parseStopIf(obj),
                    )
                }
                OP_CLICK -> {
                    ShortcutJson.requireOnlyKeys(obj, WAIT_OR_CLICK_KEYS)
                    Step.Click(
                        id = id,
                        label = label,
                        selector = parseSelector(ShortcutJson.requireObject(obj, "selector")),
                        timeoutMs = parseTimeout(obj),
                        stopIf = parseStopIf(obj),
                    )
                }
                OP_SCROLL -> {
                    ShortcutJson.requireOnlyKeys(obj, SCROLL_KEYS)
                    Step.Scroll(
                        id = id,
                        label = label,
                        selector = parseSelector(ShortcutJson.requireObject(obj, "selector")),
                        direction = ScrollDirection.fromWire(ShortcutJson.requireString(obj, "direction")),
                        timeoutMs = parseTimeout(obj),
                        stopIf = parseStopIf(obj),
                    )
                }
                OP_SET_TEXT -> {
                    ShortcutJson.requireOnlyKeys(obj, SET_TEXT_KEYS)
                    val input = ShortcutJson.requireString(obj, "input")
                    if (!ShortcutJson.isIdentifier(input) || input !in declaredInputs) {
                        throw IOException("INVALID_ARGUMENT")
                    }
                    val submit = if (obj.has("submit")) ShortcutJson.requireBoolean(obj, "submit") else false
                    Step.SetText(
                        id = id,
                        label = label,
                        selector = parseSelector(ShortcutJson.requireObject(obj, "selector")),
                        input = input,
                        timeoutMs = parseTimeout(obj),
                        stopIf = parseStopIf(obj),
                        submit = submit,
                    )
                }
                else -> throw IOException("INVALID_ARGUMENT")
            }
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
