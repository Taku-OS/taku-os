package org.agentos.lab

import java.io.IOException
import java.util.Locale
import java.util.regex.Pattern
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure deterministic expression, transform, condition, template gallery, and natural-language
 * goal compiler for `taku.shortcut/1` workflows.
 */
internal object ShortcutFlow {
    private val PLACEHOLDER_PATTERN = Pattern.compile("\\{\\{\\s*([a-zA-Z0-9_.-]+)\\s*\\}\\}")
    private val SINGLE_PLACEHOLDER_PATTERN = Pattern.compile("^\\{\\{\\s*([a-zA-Z0-9_.-]+)\\s*\\}\\}$")
    private val NUMBER_PATTERN = Pattern.compile("-?\\d+(?:,\\d{3})*(?:\\.\\d+)?")

    /**
     * Returns true for the URLs `httpFetch` may reach: any `https://` host, or plain `http://` to
     * exactly `127.0.0.1` or `localhost`. The URL is parsed, not prefix-matched, so user info
     * (`http://localhost@host`), look-alike hosts (`http://localhost.example`) and malformed
     * authorities are refused.
     */
    fun isAllowedHttpUrl(url: String): Boolean {
        val uri = try {
            java.net.URI(url.trim())
        } catch (_: Exception) {
            return false
        }
        if (uri.isOpaque || uri.rawUserInfo != null) return false
        val host = uri.host?.lowercase(Locale.US) ?: return false
        return when (uri.scheme?.lowercase(Locale.US)) {
            "https" -> true
            "http" -> host == "127.0.0.1" || host == "localhost"
            else -> false
        }
    }

    /** Resolves a dotted path like `env.batteryLevel` or `mem.0.title` against runtime variables. */
    fun resolvePath(path: String, variables: Map<String, Any>): Any? {
        if (variables.containsKey(path)) return variables[path]
        val parts = path.split('.')
        if (parts.isEmpty()) return null
        var current: Any? = variables[parts[0]] ?: return null
        for (i in 1 until parts.size) {
            val seg = parts[i]
            current = when (current) {
                is JSONObject -> {
                    if (!current.has(seg) || current.isNull(seg)) null else current.get(seg)
                }
                is JSONArray -> {
                    val idx = seg.toIntOrNull() ?: return null
                    if (idx < 0 || idx >= current.length() || current.isNull(idx)) null else current.get(idx)
                }
                is Map<*, *> -> current[seg]
                else -> return null
            } ?: return null
        }
        return current
    }

    /** Evaluates either a direct `{{var.path}}` reference (preserving type) or an interpolated string. */
    fun resolveExpression(expr: String, variables: Map<String, Any>): Any? {
        val m = SINGLE_PLACEHOLDER_PATTERN.matcher(expr.trim())
        if (m.matches()) {
            val group = m.group(1) ?: return null
            return resolvePath(group, variables)
        }
        return interpolate(expr, variables)
    }

    /** Replaces all `{{var}}` / `{{obj.field}}` placeholders in [template] with stringified values. */
    fun interpolate(template: String, variables: Map<String, Any>): String {
        if (!template.contains("{{")) return template
        val matcher = PLACEHOLDER_PATTERN.matcher(template)
        val out = StringBuffer()
        while (matcher.find()) {
            val key = matcher.group(1) ?: continue
            val value = resolvePath(key, variables)
            val replacement = stringifyValue(value)
            matcher.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(replacement))
        }
        matcher.appendTail(out)
        return out.toString()
    }

    fun stringifyValue(value: Any?): String = when (value) {
        null, JSONObject.NULL -> ""
        is Double -> formatNumber(value)
        is Float -> formatNumber(value.toDouble())
        is JSONObject -> value.toString()
        is JSONArray -> value.toString()
        else -> value.toString()
    }

    private fun formatNumber(d: Double): String {
        if (d.isNaN() || d.isInfinite()) return "0"
        val asLong = d.toLong()
        return if (d == asLong.toDouble()) asLong.toString() else String.format(Locale.US, "%.4f", d).trimEnd('0').trimEnd('.')
    }

    fun extractNumberOrNull(value: Any?): Double? = when (value) {
        null, JSONObject.NULL -> null
        is Number -> value.toDouble()
        is Boolean -> if (value) 1.0 else 0.0
        else -> {
            val text = value.toString().trim()
            val direct = text.replace(",", "").toDoubleOrNull()
            if (direct != null) direct
            else {
                val m = NUMBER_PATTERN.matcher(text)
                if (m.find()) m.group(0)?.replace(",", "")?.toDoubleOrNull() else null
            }
        }
    }

    @Throws(IOException::class)
    fun evaluateTransform(step: ShortcutDefinition.Step.SetVar, variables: Map<String, Any>): Any {
        val rawSource: Any? = when {
            step.source != null -> resolveExpression(step.source, variables)
            step.template != null -> interpolate(step.template, variables)
            else -> ""
        }
        val sourceStr = stringifyValue(rawSource)

        return when (step.transform) {
            ShortcutDefinition.TransformOp.TEMPLATE -> {
                interpolate(step.template ?: step.source.orEmpty(), variables)
            }
            ShortcutDefinition.TransformOp.EXTRACT_NUMBER -> {
                val num = extractNumberOrNull(rawSource) ?: 0.0
                if (num == num.toLong().toDouble()) num.toLong() else num
            }
            ShortcutDefinition.TransformOp.TRIM -> sourceStr.trim()
            ShortcutDefinition.TransformOp.LOWERCASE -> sourceStr.lowercase(Locale.US)
            ShortcutDefinition.TransformOp.UPPERCASE -> sourceStr.uppercase(Locale.US)
            ShortcutDefinition.TransformOp.LENGTH -> {
                when (rawSource) {
                    is JSONArray -> rawSource.length()
                    is JSONObject -> rawSource.length()
                    else -> sourceStr.length
                }
            }
            ShortcutDefinition.TransformOp.REGEX -> {
                val pattern = ShortcutRegex.compile(step.pattern ?: throw IOException("INVALID_ARGUMENT"))
                val match = pattern.find(sourceStr)
                if (match == null) ""
                else if (pattern.groupCount >= 1) match.group(1) ?: ""
                else match.group(0) ?: ""
            }
            ShortcutDefinition.TransformOp.REPLACE -> {
                val patternStr = step.pattern ?: throw IOException("INVALID_ARGUMENT")
                val replacement = interpolate(step.replacement ?: "", variables)
                sourceStr.replace(patternStr, replacement)
            }
            ShortcutDefinition.TransformOp.MATH -> {
                val a = extractNumberOrNull(rawSource) ?: 0.0
                val b = extractNumberOrNull(step.operand?.let { resolveExpression(it, variables) }) ?: 0.0
                val result = when (step.mathOp) {
                    "add" -> a + b
                    "sub" -> a - b
                    "mul" -> a * b
                    "div" -> if (b == 0.0) 0.0 else a / b
                    else -> throw IOException("INVALID_ARGUMENT")
                }
                if (result == result.toLong().toDouble()) result.toLong() else result
            }
            ShortcutDefinition.TransformOp.JSON_PATH -> {
                val path = step.pattern ?: throw IOException("INVALID_ARGUMENT")
                val rootObj: Any? = when (rawSource) {
                    is JSONObject, is JSONArray -> rawSource
                    is String -> {
                        val trimmed = rawSource.trim()
                        try {
                            when {
                                trimmed.startsWith("{") -> JSONObject(trimmed)
                                trimmed.startsWith("[") -> JSONArray(trimmed)
                                else -> null
                            }
                        } catch (_: Exception) {
                            null
                        }
                    }
                    else -> null
                }
                if (rootObj == null) ""
                else {
                    val tempMap = mapOf("__root" to rootObj)
                    resolvePath("__root.$path", tempMap) ?: ""
                }
            }
        }
    }

    fun evaluateCondition(
        condition: ShortcutDefinition.Condition,
        variables: Map<String, Any>,
        uiExistsChecker: (ShortcutDefinition.Selector) -> Boolean,
    ): Boolean {
        if (condition.op == ShortcutDefinition.ConditionOp.UI_EXISTS) {
            val sel = condition.selector ?: return false
            return uiExistsChecker(sel)
        }
        val leftRaw = condition.left?.let { resolveExpression(it, variables) }
        val rightRaw = condition.right?.let { resolveExpression(it, variables) }
        val leftStr = stringifyValue(leftRaw)
        val rightStr = stringifyValue(rightRaw)

        return when (condition.op) {
            ShortcutDefinition.ConditionOp.EQ -> leftStr == rightStr
            ShortcutDefinition.ConditionOp.NEQ -> leftStr != rightStr
            ShortcutDefinition.ConditionOp.CONTAINS -> leftStr.contains(rightStr, ignoreCase = true)
            ShortcutDefinition.ConditionOp.NOT_CONTAINS -> !leftStr.contains(rightStr, ignoreCase = true)
            ShortcutDefinition.ConditionOp.MATCHES -> {
                // An invalid or unsupported pattern is false, as before; matching is linear-time.
                val pattern = try {
                    ShortcutRegex.compile(rightStr)
                } catch (_: IOException) {
                    null
                }
                pattern != null && pattern.find(leftStr) != null
            }
            ShortcutDefinition.ConditionOp.GT -> compareNumbers(leftRaw, rightRaw) { a, b -> a > b }
            ShortcutDefinition.ConditionOp.GTE -> compareNumbers(leftRaw, rightRaw) { a, b -> a >= b }
            ShortcutDefinition.ConditionOp.LT -> compareNumbers(leftRaw, rightRaw) { a, b -> a < b }
            ShortcutDefinition.ConditionOp.LTE -> compareNumbers(leftRaw, rightRaw) { a, b -> a <= b }
            ShortcutDefinition.ConditionOp.EXISTS -> leftRaw != null && leftRaw != JSONObject.NULL && leftStr.isNotEmpty()
            ShortcutDefinition.ConditionOp.EMPTY -> leftRaw == null || leftRaw == JSONObject.NULL || leftStr.isEmpty() ||
                (leftRaw is JSONArray && leftRaw.length() == 0)
            ShortcutDefinition.ConditionOp.UI_EXISTS -> false
        }
    }

    private fun compareNumbers(left: Any?, right: Any?, cmp: (Double, Double) -> Boolean): Boolean {
        val a = extractNumberOrNull(left) ?: return false
        val b = extractNumberOrNull(right) ?: return false
        return cmp(a, b)
    }

    /** Returns curated ready-to-import `taku.shortcut/1` starter templates tailored to installed apps. */
    fun builtInTemplates(availableApps: List<JSONObject>): JSONArray {
        val result = JSONArray()

        // 1. Smart Battery Guard (typed number input with default=25 — instant 1-tap run!)
        result.put(
            JSONObject()
                .put("templateId", "tpl_smart_battery_guard")
                .put("category", "System & Power")
                .put("title", "Smart Battery Guard")
                .put("description", "Checks battery level & charging state; dims screen and alerts you when low.")
                .put("recommendedTrigger", JSONObject().put("kind", "environment").put("signal", "battery_below").put("threshold", 25))
                .put(
                    "definition",
                    JSONObject()
                        .put("schema", ShortcutDefinition.SCHEMA)
                        .put("title", "Smart Battery Guard")
                        .put("inputs", JSONObject().put("threshold", JSONObject().put("type", "number").put("label", "Low battery % threshold").put("default", "25")))
                        .put(
                            "steps",
                            JSONArray()
                                .put(JSONObject().put("id", "s1").put("op", "deviceEnv").put("label", "Read device signals").put("output", "env"))
                                .put(
                                    JSONObject()
                                        .put("id", "s2")
                                        .put("op", "if")
                                        .put("label", "Battery below threshold?")
                                        .put(
                                            "condition",
                                            JSONObject()
                                                .put("op", "lt")
                                                .put("left", "{{env.batteryLevel}}")
                                                .put("right", "{{threshold}}"),
                                        )
                                        .put(
                                            "then",
                                            JSONArray()
                                                .put(
                                                    JSONObject()
                                                        .put("id", "s3")
                                                        .put("op", "settingSet")
                                                        .put("label", "Dim display brightness")
                                                        .put("namespace", "system")
                                                        .put("key", "screen_brightness")
                                                        .put("value", "64"),
                                                )
                                                .put(
                                                    JSONObject()
                                                        .put("id", "s4")
                                                        .put("op", "setVar")
                                                        .put("label", "Record guard action")
                                                        .put("output", "status")
                                                        .put("template", "Power saver applied at {{env.batteryLevel}}% battery"),
                                                )
                                                .put(
                                                    JSONObject()
                                                        .put("id", "s5")
                                                        .put("op", "notify")
                                                        .put("label", "Notify battery guard")
                                                        .put("title", "Battery Guard Active")
                                                        .put("body", "Battery at {{env.batteryLevel}}% — dimmed brightness to conserve power.")
                                                        .put("channel", "island"),
                                                ),
                                        )
                                        .put(
                                            "else",
                                            JSONArray().put(
                                                JSONObject()
                                                    .put("id", "s6")
                                                    .put("op", "setVar")
                                                    .put("label", "Record healthy status")
                                                    .put("output", "status")
                                                    .put("template", "Battery healthy at {{env.batteryLevel}}%"),
                                            ),
                                        ),
                                ),
                        ),
                ),
        )

        // 2. Parallel Morning Briefing (concurrent fan-out: deviceEnv + memorySearch + clipboardGet -> AI -> Notify)
        result.put(
            JSONObject()
                .put("templateId", "tpl_parallel_morning_brief")
                .put("category", "Parallel AI & Memory")
                .put("title", "Parallel Morning Briefing")
                .put("description", "Fetches device signals, Taku Memory, and clipboard in parallel, summarizes with on-device AI, and posts a briefing.")
                .put("recommendedTrigger", JSONObject().put("kind", "daily").put("hour", 8).put("minute", 30))
                .put(
                    "definition",
                    JSONObject()
                        .put("schema", ShortcutDefinition.SCHEMA)
                        .put("title", "Parallel Morning Briefing")
                        .put("inputs", JSONObject().put("topic", JSONObject().put("type", "string").put("label", "Briefing topic").put("default", "today")))
                        .put(
                            "steps",
                            JSONArray()
                                .put(
                                    JSONObject()
                                        .put("id", "p1")
                                        .put("op", "parallel")
                                        .put("label", "Gather context in parallel")
                                        .put(
                                            "branches",
                                            JSONArray()
                                                .put(JSONArray().put(JSONObject().put("id", "s1").put("op", "deviceEnv").put("label", "Device signals").put("output", "env")))
                                                .put(JSONArray().put(JSONObject().put("id", "s2").put("op", "memorySearch").put("label", "Search Memory").put("query", "{{topic}}").put("limit", 5).put("output", "memories")))
                                                .put(JSONArray().put(JSONObject().put("id", "s3").put("op", "clipboardGet").put("label", "Read clipboard").put("output", "clip").put("onError", "continue"))),
                                        ),
                                )
                                .put(
                                    JSONObject()
                                        .put("id", "s4")
                                        .put("op", "aiTransform")
                                        .put("label", "Summarize briefing")
                                        .put("mode", "summarize")
                                        .put("prompt", "Write a crisp 2-bullet briefing for {{env.dayOfWeek}} about '{{topic}}' using battery={{env.batteryLevel}}%, memories={{memories}}, clipboard={{clip}}")
                                        .put("fallbackTemplate", "{{env.dayOfWeek}} Brief: battery {{env.batteryLevel}}%, {{memories.count}} memory item(s) for '{{topic}}'.")
                                        .put("output", "briefing")
                                        .put("timeoutMs", 15000),
                                )
                                .put(
                                    JSONObject()
                                        .put("id", "s5")
                                        .put("op", "notify")
                                        .put("label", "Post briefing card")
                                        .put("title", "Morning Briefing: {{topic}}")
                                        .put("body", "{{briefing}}")
                                        .put("channel", "island"),
                                ),
                        ),
                ),
        )

        // 3. Focus Mode Toggle
        result.put(
            JSONObject()
                .put("templateId", "tpl_focus_mode_toggle")
                .put("category", "System & Power")
                .put("title", "Focus Mode Toggle")
                .put("description", "Reads current Zen/Do Not Disturb setting, toggles it cleanly, and notifies you.")
                .put(
                    "definition",
                    JSONObject()
                        .put("schema", ShortcutDefinition.SCHEMA)
                        .put("title", "Focus Mode Toggle")
                        .put("inputs", JSONObject())
                        .put(
                            "steps",
                            JSONArray()
                                .put(
                                    JSONObject()
                                        .put("id", "s1")
                                        .put("op", "settingGet")
                                        .put("label", "Check Do Not Disturb")
                                        .put("namespace", "global")
                                        .put("key", "zen_mode")
                                        .put("output", "zen_before"),
                                )
                                .put(
                                    JSONObject()
                                        .put("id", "s2")
                                        .put("op", "if")
                                        .put("label", "Is Focus off?")
                                        .put("condition", JSONObject().put("op", "eq").put("left", "{{zen_before}}").put("right", "0"))
                                        .put(
                                            "then",
                                            JSONArray()
                                                .put(
                                                    JSONObject()
                                                        .put("id", "s3")
                                                        .put("op", "settingSet")
                                                        .put("label", "Enable Focus Mode")
                                                        .put("namespace", "global")
                                                        .put("key", "zen_mode")
                                                        .put("value", "1"),
                                                )
                                                .put(
                                                    JSONObject()
                                                        .put("id", "s4")
                                                        .put("op", "setVar")
                                                        .put("output", "focus_state")
                                                        .put("template", "enabled"),
                                                ),
                                        )
                                        .put(
                                            "else",
                                            JSONArray()
                                                .put(
                                                    JSONObject()
                                                        .put("id", "s5")
                                                        .put("op", "settingSet")
                                                        .put("label", "Disable Focus Mode")
                                                        .put("namespace", "global")
                                                        .put("key", "zen_mode")
                                                        .put("value", "0"),
                                                )
                                                .put(
                                                    JSONObject()
                                                        .put("id", "s6")
                                                        .put("op", "setVar")
                                                        .put("output", "focus_state")
                                                        .put("template", "disabled"),
                                                ),
                                        ),
                                )
                                .put(
                                    JSONObject()
                                        .put("id", "s7")
                                        .put("op", "notify")
                                        .put("label", "Confirm Focus state")
                                        .put("title", "Focus Mode")
                                        .put("body", "Focus mode is now {{focus_state}}.")
                                        .put("channel", "island"),
                                ),
                        ),
                ),
        )

        // 4. Wallet Stateful Delta Tracker (self-healing + persistent KV memory across runs!)
        val walletApp = availableApps.firstOrNull { it.optString("packageName") == "org.taku.walletfixture" }
        if (walletApp != null) {
            val walletAppId = walletApp.optString("appId")
            result.put(
                JSONObject()
                    .put("templateId", "tpl_wallet_balance_delta")
                    .put("category", "Stateful Self-Healing Flow")
                    .put("title", "Wallet Balance Delta Tracker")
                    .put("description", "Self-heals Wallet selectors, remembers your previous balance across runs via KV state, computes the exact delta, and alerts on change.")
                    .put("recommendedTrigger", JSONObject().put("kind", "interval").put("everyMinutes", 60))
                    .put(
                        "definition",
                        JSONObject()
                            .put("schema", ShortcutDefinition.SCHEMA)
                            .put("title", "Wallet Balance Delta Tracker")
                            .put("appId", walletAppId)
                            .put("inputs", JSONObject())
                            .put(
                                "steps",
                                JSONArray()
                                    .put(JSONObject().put("id", "s1").put("op", "launch").put("label", "Open Wallet"))
                                    .put(
                                        JSONObject()
                                            .put("id", "s2")
                                            .put("op", "kvGet")
                                            .put("label", "Load previous balance")
                                            .put("key", "last_balance")
                                            .put("default", "0")
                                            .put("output", "prev_balance"),
                                    )
                                    .put(
                                        JSONObject()
                                            .put("id", "s3")
                                            .put("op", "click")
                                            .put("label", "Refresh balance")
                                            .put("selector", JSONObject().put("resourceId", "org.taku.walletfixture:id/refresh_balance"))
                                            .put("heal", true)
                                            .put("timeoutMs", 5000),
                                    )
                                    .put(
                                        JSONObject()
                                            .put("id", "s4")
                                            .put("op", "read")
                                            .put("label", "Read balance")
                                            .put("selector", JSONObject().put("resourceId", "org.taku.walletfixture:id/available_balance"))
                                            .put("heal", true)
                                            .put("field", "text")
                                            .put("output", "balance_text")
                                            .put("timeoutMs", 5000),
                                    )
                                    .put(
                                        JSONObject()
                                            .put("id", "s5")
                                            .put("op", "setVar")
                                            .put("label", "Parse numeric balance")
                                            .put("output", "balance_num")
                                            .put("transform", "extractNumber")
                                            .put("source", "{{balance_text}}"),
                                    )
                                    .put(
                                        JSONObject()
                                            .put("id", "s6")
                                            .put("op", "setVar")
                                            .put("label", "Compute delta")
                                            .put("output", "delta")
                                            .put("transform", "math")
                                            .put("source", "{{balance_num}}")
                                            .put("mathOp", "sub")
                                            .put("operand", "{{prev_balance}}"),
                                    )
                                    .put(
                                        JSONObject()
                                            .put("id", "s7")
                                            .put("op", "kvSet")
                                            .put("label", "Save latest balance")
                                            .put("key", "last_balance")
                                            .put("value", "{{balance_num}}"),
                                    )
                                    .put(
                                        JSONObject()
                                            .put("id", "s8")
                                            .put("op", "notify")
                                            .put("label", "Notify balance delta")
                                            .put("title", "Wallet: {{balance_text}}")
                                            .put("body", "Previous: {{prev_balance}} · Change: {{delta}}")
                                            .put("channel", "island"),
                                    ),
                            ),
                    ),
            )
        }

        // 5. Surf Page AI Digest (if Taku Surf is installed)
        val surfApp = availableApps.firstOrNull { it.optString("packageName") == "org.taku.surf" }
        if (surfApp != null) {
            val surfAppId = surfApp.optString("appId")
            result.put(
                JSONObject()
                    .put("templateId", "tpl_surf_ai_digest")
                    .put("category", "AI & Web")
                    .put("title", "Surf Page AI Digest")
                    .put("description", "Opens a URL in Taku Surf on a BScreen, reads the heading, summarizes with AI, copies to clipboard, and notifies you.")
                    .put(
                        "definition",
                        JSONObject()
                            .put("schema", ShortcutDefinition.SCHEMA)
                            .put("title", "Surf Page AI Digest")
                            .put("appId", surfAppId)
                            .put("inputs", JSONObject().put("url", JSONObject().put("type", "string").put("label", "Web URL").put("default", "https://example.com")))
                            .put(
                                "steps",
                                JSONArray()
                                    .put(JSONObject().put("id", "s1").put("op", "launch").put("label", "Open Taku Surf"))
                                    .put(
                                        JSONObject()
                                            .put("id", "s2")
                                            .put("op", "setText")
                                            .put("label", "Navigate to URL")
                                            .put("selector", JSONObject().put("resourceId", "org.taku.surf:id/surf_address_bar"))
                                            .put("input", "url")
                                            .put("submit", true)
                                            .put("heal", true)
                                            .put("timeoutMs", 8000),
                                    )
                                    .put(
                                        JSONObject()
                                            .put("id", "s3")
                                            .put("op", "read")
                                            .put("label", "Read page heading")
                                            .put("selector", JSONObject().put("heading", true))
                                            .put("heal", true)
                                            .put("field", "text")
                                            .put("output", "page_heading")
                                            .put("timeoutMs", 10000),
                                    )
                                    .put(
                                        JSONObject()
                                            .put("id", "s4")
                                            .put("op", "aiTransform")
                                            .put("label", "Summarize heading")
                                            .put("mode", "summarize")
                                            .put("prompt", "Provide a concise 1-sentence digest for the page '{{page_heading}}' at {{url}}.")
                                            .put("fallbackTemplate", "Visited {{url}} — heading: {{page_heading}}")
                                            .put("output", "digest")
                                            .put("timeoutMs", 15000),
                                    )
                                    .put(
                                        JSONObject()
                                            .put("id", "s5")
                                            .put("op", "clipboardSet")
                                            .put("label", "Copy digest")
                                            .put("value", "{{digest}}"),
                                    )
                                    .put(
                                        JSONObject()
                                            .put("id", "s6")
                                            .put("op", "notify")
                                            .put("label", "Post digest")
                                            .put("title", "Surf Digest (Copied)")
                                            .put("body", "{{digest}}")
                                            .put("channel", "island"),
                                    ),
                            ),
                    ),
            )
        }

        return result
    }

    /**
     * Compiles a natural-language goal into a validated `taku.shortcut/1` portable definition.
     * Uses on-device System AI when available and falls back to deterministic template synthesis so
     * compilation always returns a valid runnable shortcut.
     */
    @Throws(IOException::class)
    fun compileGoal(
        goal: String,
        availableApps: List<JSONObject>,
        aiRunner: ((String) -> String?)?,
    ): JSONObject {
        val trimmedGoal = goal.trim()
        if (trimmedGoal.isEmpty() || trimmedGoal.length > 500) {
            throw IOException("INVALID_ARGUMENT")
        }

        val appsSummary = availableApps.take(20).joinToString("\n") { app ->
            "- ${app.optString("label")} -> appId=${app.optString("appId")}"
        }

        if (aiRunner != null) {
            val prompt = buildString {
                append("You are the Taku OS Shortcut Compiler. Output ONLY a single valid JSON object conforming to schema \"taku.shortcut/1\" with NO markdown fences.\n")
                append("Allowed ops: launch, waitFor, read, click, scroll, setText, switchApp, setVar, if, repeat, tryCatch, parallel, delay, return, callShortcut, kvGet, kvSet, deviceEnv, settingGet, settingSet, clipboardGet, clipboardSet, mediaControl, httpFetch, memorySearch, aiTransform, notify.\n")
                append("Inputs support types string, number, boolean, choice (with optional default and choices).\n")
                append("Writable settings allowlist: system/screen_brightness, system/screen_off_timeout, system/accelerometer_rotation, global/zen_mode, global/low_power, global/stay_on_while_plugged_in.\n")
                append("If no app UI is needed, omit appId and launch.\n")
                if (appsSummary.isNotEmpty()) {
                    append("Installed apps:\n").append(appsSummary).append("\n")
                }
                append("User goal: ").append(trimmedGoal).append("\n")
                append("Return valid JSON with keys: schema, title, inputs, steps (and optional appId).")
            }
            val raw = try {
                aiRunner(prompt)
            } catch (_: Exception) {
                null
            }
            if (!raw.isNullOrBlank()) {
                val candidate = extractJsonObject(raw)
                if (candidate != null) {
                    try {
                        val parsed = ShortcutDefinition.fromJson(candidate)
                        return JSONObject()
                            .put("compiledBy", "system_ai")
                            .put("definition", parsed.toPortableJson())
                    } catch (_: Exception) {
                        // Fall through to deterministic compiler
                    }
                }
            }
        }

        val deterministic = synthesizeDeterministicGoal(trimmedGoal, availableApps)
        val parsed = ShortcutDefinition.fromJson(deterministic)
        return JSONObject()
            .put("compiledBy", "deterministic")
            .put("definition", parsed.toPortableJson())
    }

    private fun extractJsonObject(raw: String): JSONObject? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            JSONObject(raw.substring(start, end + 1))
        } catch (_: Exception) {
            null
        }
    }

    private fun synthesizeDeterministicGoal(goal: String, availableApps: List<JSONObject>): JSONObject {
        val lower = goal.lowercase(Locale.US)
        val title = goal.trim().replaceFirstChar { it.uppercaseChar() }.take(64)

        // Battery / brightness / power guard
        if (lower.contains("battery") || lower.contains("power") || lower.contains("brightness") || lower.contains("dim")) {
            val pct = extractNumberOrNull(goal)?.toInt()?.coerceIn(5, 95) ?: 25
            return JSONObject()
                .put("schema", ShortcutDefinition.SCHEMA)
                .put("title", title)
                .put("inputs", JSONObject())
                .put(
                    "steps",
                    JSONArray()
                        .put(JSONObject().put("id", "s1").put("op", "deviceEnv").put("label", "Read battery state").put("output", "env"))
                        .put(
                            JSONObject()
                                .put("id", "s2")
                                .put("op", "if")
                                .put("label", "Battery below $pct%?")
                                .put("condition", JSONObject().put("op", "lt").put("left", "{{env.batteryLevel}}").put("right", pct.toString()))
                                .put(
                                    "then",
                                    JSONArray()
                                        .put(
                                            JSONObject()
                                                .put("id", "s3")
                                                .put("op", "settingSet")
                                                .put("label", "Dim brightness")
                                                .put("namespace", "system")
                                                .put("key", "screen_brightness")
                                                .put("value", "64"),
                                        )
                                        .put(
                                            JSONObject()
                                                .put("id", "s4")
                                                .put("op", "notify")
                                                .put("label", "Alert low battery")
                                                .put("title", title)
                                                .put("body", "Battery is {{env.batteryLevel}}% (below $pct%). Dimmed screen.")
                                                .put("channel", "island"),
                                        ),
                                )
                                .put(
                                    "else",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("id", "s5")
                                            .put("op", "setVar")
                                            .put("output", "summary")
                                            .put("template", "Battery is {{env.batteryLevel}}% (at or above $pct%)."),
                                    ),
                                ),
                        ),
                )
        }

        // Focus / DND / silent
        if (lower.contains("focus") || lower.contains("dnd") || lower.contains("do not disturb") || lower.contains("zen")) {
            val enable = !lower.contains("off") && !lower.contains("disable")
            val targetVal = if (enable) "1" else "0"
            return JSONObject()
                .put("schema", ShortcutDefinition.SCHEMA)
                .put("title", title)
                .put("inputs", JSONObject())
                .put(
                    "steps",
                    JSONArray()
                        .put(
                            JSONObject()
                                .put("id", "s1")
                                .put("op", "settingSet")
                                .put("label", if (enable) "Enable Focus Mode" else "Disable Focus Mode")
                                .put("namespace", "global")
                                .put("key", "zen_mode")
                                .put("value", targetVal),
                        )
                        .put(
                            JSONObject()
                                .put("id", "s2")
                                .put("op", "notify")
                                .put("label", "Post Focus update")
                                .put("title", title)
                                .put("body", if (enable) "Do Not Disturb enabled." else "Do Not Disturb disabled.")
                                .put("channel", "island"),
                        ),
                )
        }

        // Wallet balance check
        val walletApp = availableApps.firstOrNull { it.optString("packageName") == "org.taku.walletfixture" }
        if (walletApp != null && (lower.contains("wallet") || lower.contains("balance"))) {
            val threshold = extractNumberOrNull(goal)?.toInt() ?: 100
            return JSONObject()
                .put("schema", ShortcutDefinition.SCHEMA)
                .put("title", title)
                .put("appId", walletApp.optString("appId"))
                .put("inputs", JSONObject())
                .put(
                    "steps",
                    JSONArray()
                        .put(JSONObject().put("id", "s1").put("op", "launch").put("label", "Open Wallet"))
                        .put(
                            JSONObject()
                                .put("id", "s2")
                                .put("op", "click")
                                .put("label", "Refresh balance")
                                .put("selector", JSONObject().put("resourceId", "org.taku.walletfixture:id/refresh_balance"))
                                .put("heal", true)
                                .put("timeoutMs", 5000),
                        )
                        .put(
                            JSONObject()
                                .put("id", "s3")
                                .put("op", "read")
                                .put("label", "Read balance")
                                .put("selector", JSONObject().put("resourceId", "org.taku.walletfixture:id/available_balance"))
                                .put("heal", true)
                                .put("field", "text")
                                .put("output", "balance_text")
                                .put("timeoutMs", 5000),
                        )
                        .put(
                            JSONObject()
                                .put("id", "s4")
                                .put("op", "setVar")
                                .put("output", "balance_num")
                                .put("transform", "extractNumber")
                                .put("source", "{{balance_text}}"),
                        )
                        .put(
                            JSONObject()
                                .put("id", "s5")
                                .put("op", "notify")
                                .put("label", "Report balance")
                                .put("title", title)
                                .put("body", "Wallet balance: {{balance_text}} (threshold $threshold)")
                                .put("channel", "island"),
                        ),
                )
        }

        // Memory / notes / briefing / summary
        return JSONObject()
            .put("schema", ShortcutDefinition.SCHEMA)
            .put("title", title)
            .put("inputs", JSONObject())
            .put(
                "steps",
                JSONArray()
                    .put(JSONObject().put("id", "s1").put("op", "deviceEnv").put("label", "Read device context").put("output", "env"))
                    .put(
                        JSONObject()
                            .put("id", "s2")
                            .put("op", "memorySearch")
                            .put("label", "Search Taku Memory")
                            .put("query", goal.take(80))
                            .put("limit", 5)
                            .put("output", "memories"),
                    )
                    .put(
                        JSONObject()
                            .put("id", "s3")
                            .put("op", "aiTransform")
                            .put("label", "Generate AI result")
                            .put("mode", "summarize")
                            .put("prompt", "Fulfill this user request concisely using device state ({{env}}) and memory ({{memories}}): $goal")
                            .put("fallbackTemplate", "$title — battery {{env.batteryLevel}}%, {{memories.count}} memory match(es).")
                            .put("output", "result")
                            .put("timeoutMs", 15000),
                    )
                    .put(
                        JSONObject()
                            .put("id", "s4")
                            .put("op", "notify")
                            .put("label", "Notify user")
                            .put("title", title)
                            .put("body", "{{result}}")
                            .put("channel", "island"),
                    ),
            )
    }
}
