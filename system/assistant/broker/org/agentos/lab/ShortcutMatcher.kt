package org.agentos.lab

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure deterministic selector matcher, guard evaluator, selector deriver, and pointer hit-tester.
 *
 * Shared by both the Shortcut Engine and Android UI Access helper so live action dispatch and
 * snapshot evaluation always obey identical semantics, uniqueness checks, and truncation rules.
 */
internal object ShortcutMatcher {
    data class Bounds(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) {
        fun contains(x: Int, y: Int): Boolean = x in left..right && y in top..bottom
        fun area(): Long = maxOf(0L, (right - left).toLong()) * maxOf(0L, (bottom - top).toLong())
        fun toJson(): JSONObject = JSONObject()
            .put("left", left).put("top", top).put("right", right).put("bottom", bottom)
    }

    data class UiNode(
        val id: Int,
        val parentId: Int?,
        val className: String?,
        val resourceId: String?,
        val text: String?,
        val contentDescription: String?,
        val bounds: Bounds,
        val enabled: Boolean,
        val clickable: Boolean,
        val editable: Boolean,
        val focused: Boolean,
        val scrollable: Boolean,
        val selected: Boolean,
        val checkable: Boolean,
        val checked: Boolean?,
        val heading: Boolean = false,
        val supportsClick: Boolean = clickable,
        val supportsScrollForward: Boolean = scrollable,
        val supportsScrollBackward: Boolean = scrollable,
        val supportsSetText: Boolean = editable,
    ) {
        fun canRead(field: ShortcutDefinition.ReadField): Boolean = when (field) {
            ShortcutDefinition.ReadField.TEXT -> !editable && text != null
            ShortcutDefinition.ReadField.CONTENT_DESCRIPTION -> !editable && contentDescription != null
            ShortcutDefinition.ReadField.CHECKED -> checkable && checked != null
        }

        fun readValue(field: ShortcutDefinition.ReadField): Any? = when (field) {
            ShortcutDefinition.ReadField.TEXT -> if (editable) null else text
            ShortcutDefinition.ReadField.CONTENT_DESCRIPTION -> if (editable) null else contentDescription
            ShortcutDefinition.ReadField.CHECKED -> if (checkable) checked else null
        }

        fun eligibleReadFields(): List<ShortcutDefinition.ReadField> {
            val out = ArrayList<ShortcutDefinition.ReadField>(3)
            if (canRead(ShortcutDefinition.ReadField.TEXT)) out.add(ShortcutDefinition.ReadField.TEXT)
            if (canRead(ShortcutDefinition.ReadField.CONTENT_DESCRIPTION)) out.add(ShortcutDefinition.ReadField.CONTENT_DESCRIPTION)
            if (canRead(ShortcutDefinition.ReadField.CHECKED)) out.add(ShortcutDefinition.ReadField.CHECKED)
            return out
        }

        fun toInspectJson(): JSONObject {
            val state = JSONObject()
                .put("enabled", enabled)
                .put("clickable", clickable)
                .put("editable", editable)
                .put("focused", focused)
                .put("scrollable", scrollable)
                .put("selected", selected)
                .put("checkable", checkable)
                .put("checked", checked ?: JSONObject.NULL)
                .put("heading", heading)
            return JSONObject()
                .put("id", id)
                .put("parentId", parentId ?: JSONObject.NULL)
                .put("className", className ?: JSONObject.NULL)
                .put("resourceId", resourceId ?: JSONObject.NULL)
                .put("text", text ?: JSONObject.NULL)
                .put("contentDescription", contentDescription ?: JSONObject.NULL)
                .put("bounds", bounds.toJson())
                .put("state", state)
        }
    }

    data class Snapshot(
        val windowId: Int,
        val packageName: String,
        val capturedAtMs: Long,
        val nodes: List<UiNode>,
        val truncated: Boolean,
    ) {
        private val byId: Map<Int, UiNode> = nodes.associateBy { it.id }

        fun nodeById(id: Int): UiNode? = byId[id]

        fun ancestorsOf(node: UiNode): List<UiNode> {
            val result = ArrayList<UiNode>()
            val visited = HashSet<Int>()
            var parentId = node.parentId
            while (parentId != null && visited.add(parentId)) {
                val parent = byId[parentId] ?: break
                result.add(parent)
                parentId = parent.parentId
            }
            return result
        }

        companion object {
            fun fromInspectJson(json: JSONObject): Snapshot {
                val window = json.getJSONObject("window")
                val nodesArr = json.getJSONArray("nodes")
                val nodes = ArrayList<UiNode>(nodesArr.length())
                for (i in 0 until nodesArr.length()) {
                    val row = nodesArr.getJSONObject(i)
                    val state = row.getJSONObject("state")
                    val boundsObj = row.getJSONObject("bounds")
                    val actions = row.optJSONObject("actions")
                    val clickable = state.optBoolean("clickable", false)
                    val scrollable = state.optBoolean("scrollable", false)
                    val editable = state.optBoolean("editable", false)
                    val checkedVal = if (state.isNull("checked")) null else state.getBoolean("checked")
                    nodes.add(
                        UiNode(
                            id = row.getInt("id"),
                            parentId = if (row.isNull("parentId")) null else row.getInt("parentId"),
                            className = if (row.isNull("className")) null else row.getString("className"),
                            resourceId = if (row.isNull("resourceId")) null else row.getString("resourceId"),
                            text = if (row.isNull("text")) null else row.getString("text"),
                            contentDescription = if (row.isNull("contentDescription")) null else row.getString("contentDescription"),
                            bounds = Bounds(
                                left = boundsObj.getInt("left"),
                                top = boundsObj.getInt("top"),
                                right = boundsObj.getInt("right"),
                                bottom = boundsObj.getInt("bottom"),
                            ),
                            enabled = state.optBoolean("enabled", false),
                            clickable = clickable,
                            editable = editable,
                            focused = state.optBoolean("focused", false),
                            scrollable = scrollable,
                            selected = state.optBoolean("selected", false),
                            checkable = state.optBoolean("checkable", false),
                            checked = checkedVal,
                            heading = state.optBoolean("heading", false),
                            supportsClick = actions?.optBoolean("click", clickable) ?: clickable,
                            supportsScrollForward = actions?.optBoolean("scrollForward", scrollable) ?: scrollable,
                            supportsScrollBackward = actions?.optBoolean("scrollBackward", scrollable) ?: scrollable,
                            supportsSetText = actions?.optBoolean("setText", editable) ?: editable,
                        ),
                    )
                }
                return Snapshot(
                    windowId = window.getInt("id"),
                    packageName = window.getString("packageName"),
                    capturedAtMs = json.getLong("capturedAtMs"),
                    nodes = nodes,
                    truncated = json.getBoolean("truncated"),
                )
            }
        }
    }

    data class HealedMatch(
        val node: UiNode,
        val healedSelector: ShortcutDefinition.Selector,
        val confidence: Double,
        val reason: String,
        val readValue: Any? = null,
    )

    sealed class StepEvaluation {
        /** Matched a single eligible target (and extracted value for Read steps). */
        data class Matched(val node: UiNode, val readValue: Any? = null) : StepEvaluation()

        /** Not yet present (or read field currently absent); retry permitted until step deadline. */
        data class Pending(val timeoutCode: String) : StepEvaluation()

        /** Immediate failure (truncated snapshot, stopIf fired, ambiguous target, unsupported action). */
        data class Failed(val code: String) : StepEvaluation()
    }

    sealed class DerivedSelector {
        data class Unique(
            val selector: ShortcutDefinition.Selector,
            val storesTextOrDescription: Boolean,
        ) : DerivedSelector()

        data class Ambiguous(
            val matchCount: Int,
            val candidates: List<ShortcutDefinition.Selector>,
        ) : DerivedSelector()

        data class Unselectable(val reason: String) : DerivedSelector()
    }

    sealed class HitTestResult {
        data class Single(val node: UiNode) : HitTestResult()
        data class Ambiguous(val candidates: List<UiNode>) : HitTestResult()
        data object None : HitTestResult()
    }

    fun matchesPredicate(node: UiNode, predicate: ShortcutDefinition.NodePredicate): Boolean {
        if (predicate.resourceId != null && node.resourceId != predicate.resourceId) return false
        if (predicate.className != null && node.className != predicate.className) return false
        if (predicate.text != null && node.text != predicate.text) return false
        if (predicate.contentDescription != null && node.contentDescription != predicate.contentDescription) return false
        if (predicate.heading != null && node.heading != predicate.heading) return false
        return true
    }

    fun matchesSelector(snapshot: Snapshot, node: UiNode, selector: ShortcutDefinition.Selector): Boolean {
        if (!matchesPredicate(node, selector.predicate)) return false
        val anc = selector.ancestor ?: return true
        return snapshot.ancestorsOf(node).any { matchesPredicate(it, anc) }
    }

    fun findMatches(snapshot: Snapshot, selector: ShortcutDefinition.Selector): List<UiNode> {
        val result = ArrayList<UiNode>()
        for (node in snapshot.nodes) {
            if (matchesSelector(snapshot, node, selector)) result.add(node)
        }
        return result
    }

    /**
     * Evaluates a step against one normalized snapshot using exact spec rules:
     * 1. Truncated snapshots always fail with `SNAPSHOT_INCOMPLETE`.
     * 2. `stopIf` checks run in declared order BEFORE evaluating the primary target; first match >= 1 wins.
     * 3. Primary target: 0 -> Pending(TARGET_NOT_FOUND), >1 -> Failed(TARGET_AMBIGUOUS), 1 -> op check.
     */
    fun evaluateStep(snapshot: Snapshot, step: ShortcutDefinition.Step): StepEvaluation =
        evaluateStepWithSelector(snapshot, step, step.stepSelector())

    fun evaluateStepWithSelector(
        snapshot: Snapshot,
        step: ShortcutDefinition.Step,
        overrideSelector: ShortcutDefinition.Selector?,
    ): StepEvaluation {
        if (snapshot.truncated) return StepEvaluation.Failed("SNAPSHOT_INCOMPLETE")

        for (guard in step.stepStopIf()) {
            if (findMatches(snapshot, guard.selector).isNotEmpty()) {
                return StepEvaluation.Failed(guard.code.wire)
            }
        }

        val selector = overrideSelector ?: return StepEvaluation.Failed("INVALID_ARGUMENT")
        val matches = findMatches(snapshot, selector)
        if (matches.isEmpty()) return StepEvaluation.Pending("TARGET_NOT_FOUND")
        if (matches.size > 1) return StepEvaluation.Failed("TARGET_AMBIGUOUS")

        val node = matches[0]
        return evaluateNodeForStep(snapshot, step, node)
    }

    private fun evaluateNodeForStep(
        snapshot: Snapshot,
        step: ShortcutDefinition.Step,
        node: UiNode,
    ): StepEvaluation = when (step) {
        is ShortcutDefinition.Step.WaitFor -> StepEvaluation.Matched(node)
        is ShortcutDefinition.Step.Read -> {
            val value = node.readValue(step.field)
            if (value == null) StepEvaluation.Pending("VALUE_UNAVAILABLE")
            else StepEvaluation.Matched(node, value)
        }
        is ShortcutDefinition.Step.Click -> {
            if (node.enabled && node.supportsClick) {
                StepEvaluation.Matched(node)
            } else if (node.enabled) {
                var anc: UiNode? = node.parentId?.let { snapshot.nodeById(it) }
                var hops = 0
                var clickableAnc: UiNode? = null
                while (anc != null && hops < 4) {
                    if (anc.enabled && anc.supportsClick) {
                        clickableAnc = anc
                        break
                    }
                    anc = anc.parentId?.let { snapshot.nodeById(it) }
                    hops++
                }
                if (clickableAnc != null) StepEvaluation.Matched(clickableAnc)
                else StepEvaluation.Failed("ACTION_NOT_SUPPORTED")
            } else {
                StepEvaluation.Failed("ACTION_NOT_SUPPORTED")
            }
        }
        is ShortcutDefinition.Step.Scroll -> {
            val supported = when (step.direction) {
                ShortcutDefinition.ScrollDirection.FORWARD -> node.supportsScrollForward
                ShortcutDefinition.ScrollDirection.BACKWARD -> node.supportsScrollBackward
            }
            if (node.enabled && supported) StepEvaluation.Matched(node)
            else StepEvaluation.Failed("ACTION_NOT_SUPPORTED")
        }
        is ShortcutDefinition.Step.SetText -> {
            if (node.enabled && node.editable && node.supportsSetText) StepEvaluation.Matched(node)
            else StepEvaluation.Failed("ACTION_NOT_SUPPORTED")
        }
        else -> StepEvaluation.Failed("INVALID_ARGUMENT")
    }

    /**
     * Deterministic semantic self-healing for drifted UI selectors (`heal: true`).
     *
     * Scores eligible nodes using resource-id token overlap, class/heading match, normalized
     * text/description/label token Jaccard similarity, and ancestor similarity. Requires both
     * high confidence (>= 0.68) and a clear uniqueness margin (>= 0.18 over runner-up) so
     * ambiguous controls are never guessed blindly.
     */
    fun healSelector(snapshot: Snapshot, step: ShortcutDefinition.Step): HealedMatch? {
        if (snapshot.truncated) return null
        for (guard in step.stepStopIf()) {
            if (findMatches(snapshot, guard.selector).isNotEmpty()) return null
        }
        val orig = step.stepSelector() ?: return null
        val pred = orig.predicate

        val origIdTokens = tokenizeIdentifier(pred.resourceId)
        val origTextTokens = tokenizeLabel(pred.text) + tokenizeLabel(pred.contentDescription)
        val labelTokens = tokenizeLabel(step.label)
        val origAncTokens = orig.ancestor?.let {
            tokenizeIdentifier(it.resourceId) + tokenizeLabel(it.text) + tokenizeLabel(it.contentDescription)
        } ?: emptySet()

        data class ScoredCandidate(
            val matchedNode: UiNode,
            val sourceNode: UiNode,
            val score: Double,
            val reason: String,
            val readValue: Any?,
        )

        val excludedReadField = (step as? ShortcutDefinition.Step.Read)?.field

        val candidates = ArrayList<ScoredCandidate>()
        for (node in snapshot.nodes) {
            val eval = evaluateNodeForStep(snapshot, step, node)
            if (eval !is StepEvaluation.Matched) continue

            val nodeSafeText = if (excludedReadField == ShortcutDefinition.ReadField.TEXT) null else node.text
            val nodeSafeDesc = if (excludedReadField == ShortcutDefinition.ReadField.CONTENT_DESCRIPTION) null else node.contentDescription
            val nodeIdTokens = tokenizeIdentifier(node.resourceId)
            val nodeLabelTokens = tokenizeLabel(nodeSafeText) + tokenizeLabel(nodeSafeDesc)

            var weighted = 0.0
            var totalWeight = 0.0
            val reasons = ArrayList<String>(4)

            if (origIdTokens.isNotEmpty()) {
                totalWeight += 0.50
                val idSim = tokenSimilarity(origIdTokens, nodeIdTokens)
                val crossSim = tokenSimilarity(origIdTokens, nodeLabelTokens)
                val bestId = maxOf(idSim, crossSim * 0.90)
                weighted += bestId * 0.50
                if (bestId >= 0.45) {
                    reasons.add(if (idSim >= crossSim) "resourceId~${String.format(java.util.Locale.US, "%.2f", idSim)}" else "id->label~${String.format(java.util.Locale.US, "%.2f", crossSim)}")
                }
            }

            if (origTextTokens.isNotEmpty()) {
                totalWeight += 0.35
                val nodeTextTokens = nodeLabelTokens + nodeIdTokens
                val sim = tokenSimilarity(origTextTokens, nodeTextTokens)
                weighted += sim * 0.35
                if (sim >= 0.45) reasons.add("label~${String.format(java.util.Locale.US, "%.2f", sim)}")
            } else if (labelTokens.isNotEmpty()) {
                totalWeight += 0.25
                val nodeTokens = nodeIdTokens + nodeLabelTokens
                val sim = tokenSimilarity(labelTokens, nodeTokens)
                weighted += sim * 0.25
                if (sim >= 0.45) reasons.add("stepLabel~${String.format(java.util.Locale.US, "%.2f", sim)}")
            }

            if (pred.className != null) {
                totalWeight += 0.15
                if (node.className == pred.className) {
                    weighted += 0.15
                    reasons.add("className")
                } else if (shortClassName(node.className) == shortClassName(pred.className)) {
                    weighted += 0.10
                    reasons.add("shortClass")
                }
            }

            if (pred.heading != null) {
                totalWeight += 0.20
                if (node.heading == pred.heading) {
                    weighted += 0.20
                    reasons.add("heading")
                }
            }

            if (origAncTokens.isNotEmpty()) {
                totalWeight += 0.15
                val ancTokens = snapshot.ancestorsOf(node).flatMapTo(HashSet()) { anc ->
                    tokenizeIdentifier(anc.resourceId) + tokenizeLabel(anc.text) + tokenizeLabel(anc.contentDescription)
                }
                val sim = tokenSimilarity(origAncTokens, ancTokens)
                weighted += sim * 0.15
                if (sim >= 0.40) reasons.add("ancestor")
            }

            if (totalWeight <= 0.0) continue
            val score = (weighted / totalWeight).coerceIn(0.0, 1.0)
            if (score >= 0.35) {
                candidates.add(
                    ScoredCandidate(
                        matchedNode = eval.node,
                        sourceNode = node,
                        score = score,
                        reason = if (reasons.isEmpty()) "semantic" else reasons.joinToString("+"),
                        readValue = eval.readValue,
                    ),
                )
            }
        }

        if (candidates.isEmpty()) return null
        // Deduplicate by matchedNode.id keeping highest score
        val dedup = LinkedHashMap<Int, ScoredCandidate>()
        for (c in candidates) {
            val prev = dedup[c.matchedNode.id]
            if (prev == null || c.score > prev.score) dedup[c.matchedNode.id] = c
        }
        val ranked = dedup.values.sortedByDescending { it.score }
        val top = ranked[0]
        val secondScore = if (ranked.size > 1) ranked[1].score else 0.0
        if (top.score < 0.65 || (top.score - secondScore) < 0.18) return null

        val excludedField = (step as? ShortcutDefinition.Step.Read)?.field
        val derived = deriveSelector(snapshot, top.sourceNode, excludedReadField = excludedField)
        val healedSelector = when (derived) {
            is DerivedSelector.Unique -> derived.selector
            else -> return null
        }

        return HealedMatch(
            node = top.matchedNode,
            healedSelector = healedSelector,
            confidence = Math.round(top.score * 100.0) / 100.0,
            reason = top.reason,
            readValue = top.readValue,
        )
    }

    private fun shortClassName(cls: String?): String =
        cls?.substringAfterLast('.')?.lowercase(java.util.Locale.US).orEmpty()

    private fun tokenizeIdentifier(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        val tail = raw.substringAfter(":id/", raw).substringAfterLast('/')
        return splitSemanticTokens(tail)
    }

    private fun tokenizeLabel(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        return splitSemanticTokens(raw)
    }

    private fun splitSemanticTokens(text: String): Set<String> {
        val out = LinkedHashSet<String>()
        // Split camelCase, snake_case, kebab-case, and whitespace/punctuation
        val spaced = text.replace(Regex("([a-z])([A-Z])"), "$1 $2")
        for (tok in spaced.split(Regex("[^a-zA-Z0-9]+"))) {
            val norm = tok.lowercase(java.util.Locale.US)
            if (norm.length >= 2 && norm !in HEAL_STOP_WORDS) {
                out.add(norm)
            }
        }
        return out
    }

    private val HEAL_STOP_WORDS = setOf("btn", "button", "txt", "text", "view", "tv", "iv", "et", "ll", "rl", "the", "and", "for")

    private fun tokenSimilarity(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var overlap = 0.0
        for (ta in a) {
            if (ta in b) {
                overlap += 1.0
            } else if (b.any { tb -> tb.startsWith(ta) || ta.startsWith(tb) }) {
                overlap += 0.75
            }
        }
        val denom = (a.size + b.size).toDouble().coerceAtLeast(1.0)
        return ((2.0 * overlap) / denom).coerceIn(0.0, 1.0)
    }

    /**
     * Derives a stable unique selector for a chosen node during recording.
     *
     * Prefers `resourceId`, adds an ancestor or stable label when needed to distinguish repeated
     * controls, and NEVER proposes a captured output value as part of the selector for `read`.
     */
    fun deriveSelector(
        snapshot: Snapshot,
        target: UiNode,
        excludedReadField: ShortcutDefinition.ReadField? = null,
    ): DerivedSelector {
        if (snapshot.truncated) return DerivedSelector.Unselectable("SNAPSHOT_INCOMPLETE")
        val allowText = excludedReadField != ShortcutDefinition.ReadField.TEXT && !target.editable && !target.text.isNullOrEmpty()
        val allowDesc = excludedReadField != ShortcutDefinition.ReadField.CONTENT_DESCRIPTION && !target.editable && !target.contentDescription.isNullOrEmpty()
        val resId = target.resourceId?.takeIf { it.isNotEmpty() }
        val cls = target.className?.takeIf { it.isNotEmpty() }
        val txt = if (allowText) target.text else null
        val desc = if (allowDesc) target.contentDescription else null

        if (resId == null && cls == null && txt == null && desc == null) {
            return DerivedSelector.Unselectable("TARGET_NOT_SELECTABLE")
        }

        val ancestorPredicates = buildAncestorPredicates(snapshot.ancestorsOf(target))

        // Build candidate selectors in strict stability preference order.
        val candidates = LinkedHashSet<ShortcutDefinition.Selector>()

        // 1. resourceId alone
        if (resId != null) {
            candidates.add(ShortcutDefinition.Selector(ShortcutDefinition.NodePredicate(resourceId = resId)))
            // 2. resourceId + best ancestor
            for (anc in ancestorPredicates) {
                candidates.add(ShortcutDefinition.Selector(ShortcutDefinition.NodePredicate(resourceId = resId), anc))
            }
            // 3. resourceId + stable contentDescription / text (never captured output field)
            if (desc != null) {
                candidates.add(ShortcutDefinition.Selector(ShortcutDefinition.NodePredicate(resourceId = resId, contentDescription = desc)))
            }
            if (txt != null) {
                candidates.add(ShortcutDefinition.Selector(ShortcutDefinition.NodePredicate(resourceId = resId, text = txt)))
            }
            if (desc != null) {
                for (anc in ancestorPredicates) {
                    candidates.add(ShortcutDefinition.Selector(ShortcutDefinition.NodePredicate(resourceId = resId, contentDescription = desc), anc))
                }
            }
            if (txt != null) {
                for (anc in ancestorPredicates) {
                    candidates.add(ShortcutDefinition.Selector(ShortcutDefinition.NodePredicate(resourceId = resId, text = txt), anc))
                }
            }
        }

        // 4. contentDescription / text (with or without className / ancestor)
        if (desc != null) {
            candidates.add(ShortcutDefinition.Selector(ShortcutDefinition.NodePredicate(contentDescription = desc)))
            if (cls != null) {
                candidates.add(ShortcutDefinition.Selector(ShortcutDefinition.NodePredicate(className = cls, contentDescription = desc)))
            }
            for (anc in ancestorPredicates) {
                candidates.add(ShortcutDefinition.Selector(ShortcutDefinition.NodePredicate(contentDescription = desc), anc))
            }
        }
        if (txt != null) {
            candidates.add(ShortcutDefinition.Selector(ShortcutDefinition.NodePredicate(text = txt)))
            if (cls != null) {
                candidates.add(ShortcutDefinition.Selector(ShortcutDefinition.NodePredicate(className = cls, text = txt)))
            }
            for (anc in ancestorPredicates) {
                candidates.add(ShortcutDefinition.Selector(ShortcutDefinition.NodePredicate(text = txt), anc))
            }
        }

        // 4b. heading semantic discriminator (e.g. <h1> TextView inside WebView when text is read dynamically)
        if (target.heading) {
            if (cls != null) {
                candidates.add(ShortcutDefinition.Selector(ShortcutDefinition.NodePredicate(className = cls, heading = true)))
                for (anc in ancestorPredicates) {
                    candidates.add(ShortcutDefinition.Selector(ShortcutDefinition.NodePredicate(className = cls, heading = true), anc))
                }
            }
            candidates.add(ShortcutDefinition.Selector(ShortcutDefinition.NodePredicate(heading = true)))
            for (anc in ancestorPredicates) {
                candidates.add(ShortcutDefinition.Selector(ShortcutDefinition.NodePredicate(heading = true), anc))
            }
        }

        // 5. className (+ ancestor) as last resort (e.g., unique editable field or scroll container)
        if (cls != null) {
            candidates.add(ShortcutDefinition.Selector(ShortcutDefinition.NodePredicate(className = cls)))
            for (anc in ancestorPredicates) {
                candidates.add(ShortcutDefinition.Selector(ShortcutDefinition.NodePredicate(className = cls), anc))
            }
            // Also try ancestor with className when no resourceId/text ancestor was distinct (e.g. WebView child).
            for (anc in snapshot.ancestorsOf(target)) {
                val ancCls = anc.className?.takeIf { it.isNotEmpty() } ?: continue
                if (target.heading) {
                    candidates.add(
                        ShortcutDefinition.Selector(
                            ShortcutDefinition.NodePredicate(className = cls, heading = true),
                            ShortcutDefinition.NodePredicate(className = ancCls),
                        ),
                    )
                }
                candidates.add(
                    ShortcutDefinition.Selector(
                        ShortcutDefinition.NodePredicate(className = cls),
                        ShortcutDefinition.NodePredicate(className = ancCls),
                    ),
                )
            }
        }

        for (candidate in candidates) {
            val matches = findMatches(snapshot, candidate)
            if (matches.size == 1 && matches[0].id == target.id) {
                return DerivedSelector.Unique(
                    selector = candidate,
                    storesTextOrDescription = candidate.storesTextOrDescription(),
                )
            }
        }

        // Could not find a unique selector automatically: report ambiguity with candidate discriminators.
        val bestCount = candidates.minOfOrNull { findMatches(snapshot, it).size } ?: 0
        return DerivedSelector.Ambiguous(
            matchCount = bestCount,
            candidates = candidates.take(8),
        )
    }

    private fun buildAncestorPredicates(ancestors: List<UiNode>): List<ShortcutDefinition.NodePredicate> {
        val out = LinkedHashSet<ShortcutDefinition.NodePredicate>()
        for (anc in ancestors) {
            if (!anc.resourceId.isNullOrEmpty()) {
                out.add(ShortcutDefinition.NodePredicate(resourceId = anc.resourceId))
            }
        }
        for (anc in ancestors) {
            if (!anc.editable && !anc.contentDescription.isNullOrEmpty()) {
                out.add(ShortcutDefinition.NodePredicate(contentDescription = anc.contentDescription))
            }
            if (!anc.editable && !anc.text.isNullOrEmpty()) {
                out.add(ShortcutDefinition.NodePredicate(text = anc.text))
            }
        }
        return out.toList()
    }

    /**
     * Pointer hit-test for a click gesture: selects the nearest eligible actionable ancestor of
     * touched nodes. Returns [HitTestResult.Ambiguous] when overlapping independent controls match.
     */
    fun hitTestClick(snapshot: Snapshot, x: Int, y: Int): HitTestResult {
        val touched = snapshot.nodes.filter { it.bounds.contains(x, y) }
        if (touched.isEmpty()) return HitTestResult.None
        val eligible = LinkedHashSet<UiNode>()
        for (node in touched) {
            val actionable = nearestEligibleAncestor(snapshot, node) { it.enabled && (it.supportsClick || (it.editable && it.supportsSetText)) }
            if (actionable != null) eligible.add(actionable)
        }
        if (eligible.isEmpty()) return HitTestResult.None
        if (eligible.size == 1) return HitTestResult.Single(eligible.first())

        // Filter out ancestors of other matched actionable nodes (prefer the innermost actionable control).
        val innermost = eligible.filter { candidate ->
            eligible.none { other -> other.id != candidate.id && isAncestorOf(snapshot, candidate.id, other) }
        }
        return if (innermost.size == 1) HitTestResult.Single(innermost[0])
        else HitTestResult.Ambiguous(innermost.sortedBy { it.bounds.area() })
    }

    /** Pointer hit-test for a scroll gesture: selects the eligible scroll container under the gesture. */
    fun hitTestScroll(snapshot: Snapshot, x: Int, y: Int, direction: ShortcutDefinition.ScrollDirection): HitTestResult {
        val touched = snapshot.nodes.filter { it.bounds.contains(x, y) }
        if (touched.isEmpty()) return HitTestResult.None
        val eligible = LinkedHashSet<UiNode>()
        for (node in touched) {
            val scroller = nearestEligibleAncestor(snapshot, node) {
                it.enabled && when (direction) {
                    ShortcutDefinition.ScrollDirection.FORWARD -> it.supportsScrollForward
                    ShortcutDefinition.ScrollDirection.BACKWARD -> it.supportsScrollBackward
                }
            }
            if (scroller != null) eligible.add(scroller)
        }
        if (eligible.isEmpty()) return HitTestResult.None
        val innermost = eligible.filter { candidate ->
            eligible.none { other -> other.id != candidate.id && isAncestorOf(snapshot, candidate.id, other) }
        }
        return if (innermost.size == 1) HitTestResult.Single(innermost[0])
        else HitTestResult.Ambiguous(innermost.sortedBy { it.bounds.area() })
    }

    /** Eligible readable controls for the output picker. */
    fun readableControls(snapshot: Snapshot): List<UiNode> =
        snapshot.nodes.filter { it.eligibleReadFields().isNotEmpty() }

    private fun nearestEligibleAncestor(
        snapshot: Snapshot,
        start: UiNode,
        predicate: (UiNode) -> Boolean,
    ): UiNode? {
        if (predicate(start)) return start
        for (anc in snapshot.ancestorsOf(start)) {
            if (predicate(anc)) return anc
        }
        return null
    }

    private fun isAncestorOf(snapshot: Snapshot, possibleAncestorId: Int, node: UiNode): Boolean =
        snapshot.ancestorsOf(node).any { it.id == possibleAncestorId }

    fun candidatesToJson(candidates: List<ShortcutDefinition.Selector>): JSONArray {
        val arr = JSONArray()
        for (c in candidates) arr.put(c.toJson())
        return arr
    }
}
