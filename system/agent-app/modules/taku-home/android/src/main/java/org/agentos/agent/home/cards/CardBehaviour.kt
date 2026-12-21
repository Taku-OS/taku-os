package org.agentos.agent.home.cards

import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

private val BINARY = setOf("\$add", "\$sub", "\$mul", "\$div", "\$mod", "\$min", "\$max", "\$random", "\$at", "\$eq", "\$lt", "\$gt")
private val OPS = BINARY + setOf("\$state", "\$round", "\$pick", "\$length", "\$if")
/** Operators whose value is a number, so a string prop reading their target needs a template. */
private val NUMERIC = setOf("\$add", "\$sub", "\$mul", "\$div", "\$mod", "\$min", "\$max", "\$round", "\$random", "\$length")
/** What a prop may use to read state; everything else belongs in state or an action. */
private val PROP_OPS = setOf("\$state", "\$bindState", "\$template", "\$cond", "\$item", "\$bindItem", "\$index")
private val STRING_PROPS = listOf("text", "label", "title", "trailing")
private val TEMPLATE_REF = Regex("\\$\\{([^}]*)\\}")
private val UNTIL = Regex("^\\s*(\\d{1,2}):(\\d{2})")
/** Derived values settle in as many passes as the longest chain; JSON objects do not keep their order. */
private const val MAX_PASSES = 16
private val MISSING = Any()

/** A countdown. While running only [endsAt] is kept, so it is right after a restart. [target] is set for `until`. */
private class Timer(var total: Double, var left: Double, val target: Long?) {
  var running = false
  var endsAt = 0L
  fun left(now: Long) = if (running) max(0.0, ceil((endsAt - now) / 1000.0)) else left
}

private class Derived(val expr: Any?, var value: Any? = null)

/** JSON as plain Kotlin values: maps, lists, doubles, strings, booleans and null. */
private fun plain(v: Any?): Any? = when (v) {
  null, JSONObject.NULL -> null
  is JSONObject -> LinkedHashMap<String, Any?>().also { m -> for (k in v.keys()) m[k] = plain(v.opt(k)) }
  is JSONArray -> ArrayList<Any?>().also { l -> for (i in 0 until v.length()) l += plain(v.opt(i)) }
  is Map<*, *> -> LinkedHashMap<String, Any?>().also { m -> for ((k, x) in v) m[k.toString()] = plain(x) }
  is Iterable<*> -> v.mapTo(ArrayList()) { plain(it) }
  is Number -> v.toDouble()
  is Boolean, is String -> v
  else -> v.toString()
}

/** Whole numbers leave as integers so a count reads `2`, not `2.0`. */
private fun json(v: Any?): Any = when (v) {
  null -> JSONObject.NULL
  is Map<*, *> -> JSONObject().also { o -> for ((k, x) in v) o.put(k as String, json(x)) }
  is List<*> -> JSONArray().also { a -> for (x in v) a.put(json(x)) }
  is Double -> when {
    v.isNaN() || v.isInfinite() -> JSONObject.NULL
    v == floor(v) && abs(v) <= Int.MAX_VALUE -> v.toInt()
    v == floor(v) && abs(v) < 9.0e15 -> v.toLong()
    else -> v
  }
  else -> v
}

/** A private copy fit to store: no NaN or infinity, no shared lists. */
private fun clean(v: Any?): Any? = when (v) {
  is Double -> if (v.isNaN() || v.isInfinite()) null else v
  is Map<*, *> -> LinkedHashMap<String, Any?>().also { m -> for ((k, x) in v) m[k as String] = clean(x) }
  is List<*> -> v.mapTo(ArrayList()) { clean(it) }
  else -> v
}

private fun isExprMap(v: Any?) = v is Map<*, *> && v.size == 1 && v.keys.first() in OPS
private fun isTimerMap(v: Any?) = v is Map<*, *> && (v["seconds"] is Double || v["until"] is String)
private fun keys(path: String) = path.split('/').filter { it.isNotEmpty() }

private fun num(v: Any?): Double = when (v) {
  null -> 0.0
  is Double -> v
  is Boolean -> if (v) 1.0 else 0.0
  is String -> v.trim().let { if (it.isEmpty()) 0.0 else it.toDoubleOrNull() ?: Double.NaN }
  else -> Double.NaN
}

private fun truthy(v: Any?) = when (v) {
  null -> false
  is Boolean -> v
  is Double -> v != 0.0 && !v.isNaN()
  is String -> v.isNotEmpty()
  else -> true
}

/** Loose equality, as the models expect it: `"3"` equals `3`, only null equals null. */
private fun same(a: Any?, b: Any?): Boolean = when {
  a == null || b == null -> a == null && b == null
  a is String && b is String -> a == b
  a is List<*> || a is Map<*, *> || b is List<*> || b is Map<*, *> -> a == b
  else -> num(a) == num(b)
}

/** Models sometimes wrap the list in a second array. */
private fun unwrap(v: Any?): Any? = if (v is List<*> && v.size == 1 && v[0] is List<*>) v[0] else v

private fun clock(left: Double, long: Boolean): String {
  val t = max(0L, Math.round(left))
  val h = t / 3600
  val two = { x: Long -> x.toString().padStart(2, '0') }
  return if (long || h > 0) "$h:${two(t % 3600 / 60)}:${two(t % 60)}" else "${two(t / 60)}:${two(t % 60)}"
}

/** The state of one card. Not thread safe; the caller serialises access. */
class CardState(authored: JSONObject, saved: JSONObject? = null, now: Long, private val zone: TimeZone = TimeZone.getDefault()) {
  private val derived = ArrayList<Derived>()
  private val timers = ArrayList<Timer>()
  private var random: Random = Random.Default
  private var at = now
  private val root: MutableMap<String, Any?> = grow(plain(authored) as Map<*, *>, plain(saved), now)

  init { sync(now) }

  /** Realised state: derived values computed; timers as {"total","left","running","clock"}. A fresh JSONObject. */
  fun snapshot(now: Long): JSONObject {
    sync(now)
    return json(realise(root)) as JSONObject
  }

  /** Runs the steps of a local action in order. True when the realised state changed. Unknown steps are skipped. */
  fun act(steps: JSONArray, now: Long, random: Random = Random.Default): Boolean {
    sync(now)
    val before = realise(root)
    this.random = random
    try {
      for (i in 0 until steps.length()) {
        val step = plain(steps.opt(i)) as? Map<*, *> ?: continue
        val set = step["set"]
        val timer = step["timer"]
        if (set is String) write(set, clean(eval(step["to"])))
        else if (timer is String) trail(timer).firstOrNull { it is Timer }?.let {
          when (step["run"]) { "start" -> start(it as Timer); "pause" -> pause(it as Timer); "reset" -> reset(it as Timer) }
        }
        sync(now)
      }
    } finally {
      this.random = Random.Default
    }
    return realise(root) != before
  }

  /** A bound control wrote [path]. False (and no change) for a derived value, a path outside /ui, or a timer's computed fields. */
  fun input(path: String, value: Any?, now: Long): Boolean {
    sync(now)
    val written = write(path, clean(plain(value)))
    sync(now)
    return written
  }

  /** What to keep so the card resumes: authored values as they are now; a timer as {"total","left","running","endsAt"}. */
  fun saved(now: Long): JSONObject {
    sync(now)
    return json(keep(root)) as JSONObject
  }

  /** Milliseconds until the snapshot next changes by itself (a running timer's next second), or null when nothing runs. */
  fun nextTick(now: Long): Long? {
    sync(now)
    return timers.filter { it.running }.minOfOrNull { ((it.endsAt - now) % 1000).let { ms -> if (ms == 0L) 1000L else ms } }
  }

  internal val hasTimers get() = timers.isNotEmpty()
  internal fun has(path: String, now: Long): Boolean { sync(now); return lookup(path) !== MISSING }
  internal fun read(path: String, now: Long): Any? { sync(now); return lookup(path).takeUnless { it === MISSING } }
  /** True when [path] is a derived value or lies inside one. */
  internal fun derives(path: String) = trail(path).any { it is Derived }
  /** The path of the timer at or above [path]. */
  internal fun timerPath(path: String): String? {
    val i = trail(path).indexOfFirst { it is Timer }
    return if (i < 0) null else "/" + keys(path).take(i + 1).joinToString("/")
  }

  /** Builds the tree from the authored state, taking a saved value where the same path still holds the same type. */
  private fun grow(authored: Map<*, *>, saved: Any?, now: Long): MutableMap<String, Any?> {
    val kept = saved as? Map<*, *>
    val out = LinkedHashMap<String, Any?>()
    for ((k, v) in authored) {
      val old = if (kept != null && kept.containsKey(k)) kept[k] else MISSING
      out[k as String] = when {
        isExprMap(v) -> Derived(v).also { derived += it }
        isTimerMap(v) -> timer(v as Map<*, *>, old as? Map<*, *>, now).also { timers += it }
        v is Map<*, *> -> grow(v, old, now)
        old === MISSING -> v
        v == null -> if (old is Map<*, *> || old is List<*>) v else old
        v is Double && old is Double || v is String && old is String || v is Boolean && old is Boolean || v is List<*> && old is List<*> -> old
        else -> v
      }
    }
    return out
  }

  private fun timer(spec: Map<*, *>, saved: Map<*, *>?, now: Long): Timer {
    val seconds = spec["seconds"] as? Double
    if (seconds != null) {
      val t = Timer(max(0.0, seconds), max(0.0, seconds), null)
      if (saved != null && saved["total"] == t.total) {
        val ends = saved["endsAt"] as? Double
        if (saved["running"] == true && ends != null) { t.running = true; t.endsAt = ends.toLong() }
        else (saved["left"] as? Double)?.let { t.left = max(0.0, it) }
      }
      return t
    }
    val target = untilToday(spec["until"] as String, now)
    val fresh = if (target == null) 0.0 else max(0.0, ceil((target - now) / 1000.0))
    val t = Timer(fresh, fresh, target ?: now)
    if (fresh > 0) { t.running = true; t.endsAt = target!! }
    // The same countdown seen again keeps the length it started with, so a share of it stays right.
    val total = saved?.get("total") as? Double
    if (total != null && saved["running"] == true && saved["endsAt"] == target?.toDouble() && fresh > 0) t.total = max(total, fresh)
    if (total != null && saved["running"] != true && saved["left"] == 0.0 && fresh == 0.0) t.total = total
    return t
  }

  private fun untilToday(text: String, now: Long): Long? {
    val m = UNTIL.find(text) ?: return null
    return Calendar.getInstance(zone).apply {
      timeInMillis = now
      set(Calendar.HOUR_OF_DAY, m.groupValues[1].toInt())
      set(Calendar.MINUTE, m.groupValues[2].toInt())
      set(Calendar.SECOND, 0)
      set(Calendar.MILLISECOND, 0)
    }.timeInMillis
  }

  /** Stops timers that reached zero and recomputes derived values until they settle. */
  private fun sync(now: Long) {
    at = now
    for (t in timers) if (t.running && t.endsAt <= now) { t.running = false; t.left = 0.0 }
    for (pass in 0 until max(3, min(derived.size, MAX_PASSES))) {
      var moved = false
      for (d in derived) { val v = clean(eval(d.expr)); if (v != d.value) { d.value = v; moved = true } }
      if (!moved) break
    }
  }

  private fun start(t: Timer) {
    if (t.running) return
    if (t.target != null) { if (t.target > at) { t.running = true; t.endsAt = t.target } }
    else if (t.left > 0) { t.running = true; t.endsAt = at + (t.left * 1000).toLong() }
  }

  private fun pause(t: Timer) { if (t.running) { t.left = t.left(at); t.running = false } }

  /** A countdown of seconds goes back to its full length, stopped; one to a clock time goes back to counting to it. */
  private fun reset(t: Timer) {
    t.running = false
    t.left = if (t.target == null) t.total else max(0.0, ceil((t.target - at) / 1000.0))
    if (t.target != null) start(t)
  }

  /** The raw nodes along [path], ending at the first that is not a plain object. */
  private fun trail(path: String): List<Any?> {
    val out = ArrayList<Any?>()
    var node: Any? = root
    for (key in keys(path)) { node = (node as? Map<*, *>)?.get(key) ?: break; out += node }
    return out
  }

  /** The realised value at [path], or [MISSING]. */
  private fun lookup(path: String): Any? {
    var node: Any? = root
    for (key in keys(path)) {
      val n = if (node is Derived) node.value else node
      node = when (n) {
        is Timer -> realise(n).let { it as Map<*, *> }.let { if (it.containsKey(key)) it[key] else return MISSING }
        is Map<*, *> -> if (n.containsKey(key)) n[key] else return MISSING
        is List<*> -> key.toIntOrNull()?.takeIf { it in n.indices }.let { if (it == null) return MISSING else n[it] }
        else -> return MISSING
      }
    }
    return realise(node)
  }

  private fun realise(v: Any?): Any? = when (v) {
    is Derived -> realise(v.value)
    is Timer -> linkedMapOf<String, Any?>("total" to v.total, "left" to v.left(at), "running" to v.running, "clock" to clock(v.left(at), v.target != null))
    is Map<*, *> -> LinkedHashMap<String, Any?>().also { m -> for ((k, x) in v) m[k as String] = realise(x) }
    is List<*> -> v.mapTo(ArrayList()) { realise(it) }
    else -> v
  }

  private fun keep(v: Any?): Any? = when (v) {
    is Timer -> linkedMapOf<String, Any?>("total" to v.total, "left" to v.left(at), "running" to v.running).also { if (v.running) it["endsAt"] = v.endsAt.toDouble() }
    is Map<*, *> -> LinkedHashMap<String, Any?>().also { m -> for ((k, x) in v) if (x !is Derived) m[k as String] = keep(x) }
    else -> v
  }

  private fun owns(v: Any?): Boolean = v is Derived || v is Timer || v is Map<*, *> && v.values.any { owns(it) }

  /** Writes one value under /ui. Refused for derived values, a timer's computed fields and objects that hold either. */
  @Suppress("UNCHECKED_CAST")
  private fun write(path: String, value: Any?): Boolean {
    val keys = keys(path)
    if (!path.startsWith("/ui/") || keys.size < 2) return false
    var node: Any? = root
    for ((i, key) in keys.withIndex()) {
      val last = i == keys.lastIndex
      when (node) {
        is Timer -> return last && writeTimer(node, key, value)
        is MutableMap<*, *> -> {
          val m = node as MutableMap<String, Any?>
          if (last) { if (owns(m[key])) return false; m[key] = value; return true }
          node = m[key] ?: LinkedHashMap<String, Any?>().also { m[key] = it }
        }
        is MutableList<*> -> {
          val l = node as MutableList<Any?>
          val index = key.toIntOrNull()?.takeIf { it in l.indices } ?: return false
          if (last) { l[index] = value; return true }
          node = l[index]
        }
        else -> return false
      }
    }
    return false
  }

  /** `running`, `left` and `seconds` written directly do what the timer steps do. */
  private fun writeTimer(t: Timer, field: String, value: Any?): Boolean {
    when (field) {
      "running" -> if (truthy(value)) start(t) else pause(t)
      "left" -> { t.left = max(0.0, value as? Double ?: return false); if (t.running) t.endsAt = at + (t.left * 1000).toLong() }
      "seconds" -> { if (t.target != null) return false; t.total = max(0.0, value as? Double ?: return false); t.left = t.total; t.running = false }
      else -> return false
    }
    return true
  }

  private fun eval(e: Any?): Any? {
    if (e is List<*>) return e.map { eval(it) }
    if (e !is Map<*, *>) return e
    if (!isExprMap(e)) return LinkedHashMap<String, Any?>().also { m -> for ((k, v) in e) m[k as String] = eval(v) }
    val op = e.keys.first() as String
    val a = e[op]
    val args = a as? List<*> ?: listOf(a)
    fun arg(i: Int) = eval(args.getOrNull(i))
    fun n(i: Int) = num(arg(i))
    return when (op) {
      "\$state" -> (a as? String)?.let { lookup(it) }.takeUnless { it === MISSING }
      "\$add" -> n(0) + n(1)
      "\$sub" -> n(0) - n(1)
      "\$mul" -> n(0) * n(1)
      "\$div" -> n(1).let { if (it == 0.0 || it.isNaN()) 0.0 else n(0) / it }
      "\$mod" -> n(1).let { if (it == 0.0 || it.isNaN()) 0.0 else n(0) % it }
      "\$min" -> min(n(0), n(1))
      "\$max" -> max(n(0), n(1))
      "\$round" -> 10.0.pow(n(1).takeUnless { it.isNaN() } ?: 0.0).let { f -> floor(n(0) * f + 0.5) / f }
      "\$random" -> n(0).let { low -> floor(low + random.nextDouble() * (n(1) - low + 1)) }
      "\$pick" -> (unwrap(eval(a)) as? List<*>)?.takeIf { it.isNotEmpty() }?.let { it[(random.nextDouble() * it.size).toInt()] }
      "\$at" -> (unwrap(arg(0)) as? List<*>)?.let { l -> n(1).let { i -> if (i == floor(i) && i >= 0 && i < l.size) l[i.toInt()] else null } }
      "\$length" -> when (val l = unwrap(eval(a))) { is List<*> -> l.size.toDouble(); is String -> l.length.toDouble(); else -> 0.0 }
      "\$if" -> if (truthy(arg(0))) arg(1) else arg(2)
      "\$eq" -> same(arg(0), arg(1))
      "\$lt" -> n(0) < n(1)
      else -> n(0) > n(1)
    }
  }
}

object CardBehaviour {
  /** True when [value] is an expr object (exactly one key, a known `$` operator). */
  fun isExpr(value: Any?): Boolean = when (value) {
    is JSONObject -> value.length() == 1 && value.keys().next() in OPS
    else -> isExprMap(value)
  }

  /** Keep a fast draft usable when the writer puts derived display values directly in props.
   * Only lift known expressions and a single path choosing two literal labels. Never evaluate template code. */
  fun repairDraft(card: JSONObject) {
    val ui = card.optJSONObject("ui") ?: return
    val data = ui.optJSONObject("state")?.optJSONObject("ui") ?: return
    val elements = ui.optJSONObject("spec")?.optJSONObject("elements") ?: return
    var next = 0
    fun lift(props: JSONObject, key: String, expr: JSONObject) {
      while (data.has("display$next")) next++
      val name = "display${next++}"
      data.put(name, expr)
      props.put(key, JSONObject().put("\$state", "/ui/$name"))
    }
    for (id in names(elements)) {
      val e = elements.optJSONObject(id) ?: continue
      val props = e.optJSONObject("props") ?: continue
      when (e.optString("type")) {
        "ProgressBar", "ArcGauge" -> {
          val value = props.optJSONObject("value") ?: continue
          if (isExpr(value) && value.keys().next() in NUMERIC) lift(props, "value", value)
        }
        "Button" -> {
          val template = props.optJSONObject("label")?.optString("\$template") ?: continue
          val match = LABEL_CHOICE.matchEntire(template) ?: continue
          val (path, yes, no) = match.destructured
          val args = JSONArray().put(JSONObject().put("\$state", path)).put(yes).put(no)
          lift(props, "label", JSONObject().put("\$if", args))
        }
      }
    }
  }

  private val LABEL_CHOICE = Regex("""[$]\{\s*(/ui/[\w/-]+)\s*\?\s*'([^']+)'\s*:\s*'([^']+)'\s*\}""")

  /** Tolerant fixes in place on a card or card content ({ui:{state},actions}); returns one note per fix. */
  fun repair(card: JSONObject): List<String> {
    val notes = ArrayList<String>()
    val ui = card.optJSONObject("ui")
    if (ui != null) {
      ui.optJSONObject("actions")?.let { inner ->
        val actions = card.optJSONObject("actions") ?: JSONObject().also { card.put("actions", it) }
        for (id in names(inner)) if (!actions.has(id)) actions.put(id, inner.get(id))
        ui.remove("actions")
        notes += "Moved the actions written inside ui to the card's actions."
      }
      val folded = ui.optJSONObject("derived")
      val state = ui.optJSONObject("state") ?: folded?.let { JSONObject().also { s -> ui.put("state", s) } }
      if (state != null) {
        val inner = state.optJSONObject("ui")?.optJSONObject("derived")
        if (inner != null && inner.length() > 0 && names(inner).all { it.startsWith("/") }) {
          state.getJSONObject("ui").remove("derived")
          fold(inner, state, notes)
        }
        nest(state, state, notes)
        if (folded != null) { ui.remove("derived"); fold(folded, state, notes) }
        if (unwrapPicks(state)) notes += "Unwrapped a doubled array under \$pick in state."
      }
    }
    val state = CardState(stateOf(card), null, 0L)
    val numeric = HashSet<String>()
    for ((id, steps) in localSteps(card)) {
      if (unwrapPicks(steps)) notes += "Action $id: unwrapped a doubled array under \$pick."
      for (i in 0 until steps.length()) {
        val step = steps.optJSONObject(i) ?: continue
        val named = step.opt("timer") as? String
        val timer = named?.let { state.timerPath(it) }
        if (timer != null && timer != named) { step.put("timer", timer); notes += "Action $id: the timer step named $named; it now names $timer." }
        val to = step.opt("to")
        if (step.opt("set") is String && (to is Number || to is JSONObject && to.length() == 1 && to.keys().next() in NUMERIC)) numeric += step.getString("set")
      }
    }
    if (readLeft(ui?.opt("state"), state) or readLeft(card.opt("actions"), state) or readLeft(ui?.optJSONObject("spec")?.opt("elements"), state))
      notes += "A timer's seconds were read where its time left was meant; it now reads left."
    val elements = ui?.optJSONObject("spec")?.optJSONObject("elements") ?: return notes
    for (id in names(elements)) {
      val props = elements.optJSONObject(id)?.optJSONObject("props") ?: continue
      for (k in STRING_PROPS) {
        val v = props.optJSONObject(k) ?: continue
        val path = v.opt("\$state") as? String ?: continue
        if (v.length() != 1 || !state.has(path, 0L)) continue
        val now = state.read(path, 0L)
        if (now is String && path !in numeric || now is Map<*, *> || now is List<*>) continue
        props.put(k, JSONObject().put("\$template", "\${$path}"))
        notes += "Element $id: $k now reads $path through a template because it is not always a string."
      }
    }
    return notes
  }

  /** Problems that would stop the behaviour from working; empty when sound. Call after [repair]. */
  fun check(card: JSONObject): List<String> {
    val out = LinkedHashSet<String>()
    val authored = stateOf(card)
    val state = CardState(authored, null, 0L)
    checkState(authored, "", out)
    val actions = card.optJSONObject("actions") ?: JSONObject()
    for (id in names(actions)) {
      val intent = actions.optJSONObject(id)?.optJSONObject("intent") ?: continue
      if (intent.optString("type") != "local") continue
      val steps = intent.optJSONArray("do")
      if (steps == null || steps.length() == 0) { out += "Action $id: the local intent has no steps."; continue }
      for (i in 0 until steps.length()) {
        val step = steps.optJSONObject(i) ?: JSONObject()
        val set = step.opt("set")
        val timer = step.opt("timer")
        if (set is String) {
          if (!set.startsWith("/ui/")) out += "Action $id: set path $set must start with /ui/."
          else if (state.derives(set)) out += "Action $id: sets $set, which is a derived value."
          else if (state.timerPath(set)?.let { set.removePrefix(it) !in setOf("/running", "/left", "/seconds") } == true) out += "Action $id: sets $set, which the timer computes."
          if (!step.has("to")) out += "Action $id: step ${i + 1} sets $set to nothing."
          checkExpr(step.opt("to"), "Action $id", out)
        } else if (timer is String) {
          if (!timer.startsWith("/ui/")) out += "Action $id: timer path $timer must start with /ui/."
          else if (state.timerPath(timer) != timer) out += "Action $id: $timer is not a timer."
          if (step.opt("run") !in setOf("start", "pause", "reset")) out += "Action $id: timer run ${step.opt("run")} is not start, pause or reset."
        } else out += "Action $id: step ${i + 1} is not a set or timer step."
      }
    }
    val elements = card.optJSONObject("ui")?.optJSONObject("spec")?.optJSONObject("elements") ?: return out.toList()
    for (id in names(elements)) {
      val element = elements.optJSONObject(id) ?: continue
      if (element.optString("type") == "Button") {
        val action = element.optJSONObject("on")?.optJSONObject("press")?.optJSONObject("params")?.opt("actionId") as? String
        if (action == null) out += "Element $id: the Button has no action."
        else if (!actions.has(action)) out += "Element $id: action $action is not in actions."
      }
      checkProps(element.opt("props"), id, state, out)
    }
    return out.toList()
  }

  private fun names(o: JSONObject): List<String> = o.keys().asSequence().toList()
  private fun stateOf(card: JSONObject) = card.optJSONObject("ui")?.optJSONObject("state") ?: JSONObject()
  private fun isTimer(o: JSONObject) = o.opt("seconds") is Number || o.opt("until") is String

  private fun localSteps(card: JSONObject): List<Pair<String, JSONArray>> {
    val actions = card.optJSONObject("actions") ?: return emptyList()
    return names(actions).mapNotNull { id ->
      val intent = actions.optJSONObject(id)?.optJSONObject("intent")
      intent?.takeIf { it.optString("type") == "local" }?.optJSONArray("do")?.let { id to it }
    }
  }

  private fun put(base: JSONObject, keys: List<String>, value: Any) {
    var o = base
    for (k in keys.dropLast(1)) o = o.optJSONObject(k)?.takeUnless { isExpr(it) } ?: JSONObject().also { o.put(k, it) }
    o.put(keys.last(), value)
  }

  /** `{"/ui/count":0}` becomes `{"ui":{"count":0}}`. A key that starts with `/` is a whole path. */
  private fun nest(o: JSONObject, root: JSONObject, notes: MutableList<String>) {
    for (k in names(o)) {
      if (!k.contains('/') || keys(k).isEmpty()) continue
      val v = o.get(k)
      o.remove(k)
      put(if (k.startsWith("/")) root else o, keys(k), v)
      notes += "State key \"$k\" became nested objects."
    }
    for (k in names(o)) o.optJSONObject(k)?.takeUnless { isExpr(it) || isTimer(it) }?.let { nest(it, root, notes) }
  }

  private fun fold(derived: JSONObject, state: JSONObject, notes: MutableList<String>) {
    for (p in names(derived)) {
      val path = if (p.startsWith("/")) keys(p) else listOf("ui") + keys(p)
      if (path.isEmpty()) continue
      put(state, path, derived.get(p))
      notes += "Moved the derived value /${path.joinToString("/")} into state."
    }
  }

  private fun unwrapPicks(v: Any?): Boolean {
    var changed = false
    when (v) {
      is JSONArray -> for (i in 0 until v.length()) changed = unwrapPicks(v.opt(i)) || changed
      is JSONObject -> for (k in names(v)) {
        val x = v.opt(k)
        if (k == "\$pick" && x is JSONArray && x.length() == 1 && x.opt(0) is JSONArray) { v.put(k, x.get(0)); changed = true }
        changed = unwrapPicks(v.opt(k)) || changed
      }
    }
    return changed
  }

  /** The realised timer has no `seconds`; what a card means by reading it is the time left. */
  private fun readLeft(v: Any?, state: CardState): Boolean {
    fun left(path: String) = path.takeIf { it.endsWith("/seconds") }?.removeSuffix("/seconds")?.takeIf { state.timerPath(it) == it }?.let { "$it/left" }
    var changed = false
    when (v) {
      is JSONArray -> for (i in 0 until v.length()) changed = readLeft(v.opt(i), state) || changed
      is JSONObject -> for (k in names(v)) {
        val x = v.opt(k)
        val fixed = when {
          x !is String -> null
          k == "\$state" -> left(x)
          k == "\$template" -> TEMPLATE_REF.replace(x) { m -> left(m.groupValues[1])?.let { "\${$it}" } ?: m.value }.takeIf { it != x }
          else -> null
        }
        if (fixed != null) { v.put(k, fixed); changed = true } else changed = readLeft(x, state) || changed
      }
    }
    return changed
  }

  private fun checkState(o: JSONObject, path: String, out: MutableSet<String>) {
    for (k in names(o)) {
      val v = o.optJSONObject(k) ?: continue
      val p = "$path/$k"
      if (isExpr(v)) {
        checkExpr(v, "State value $p", out)
        if (uses(v, setOf("\$random", "\$pick"))) out += "State value $p: a derived value must not use \$random or \$pick; set it from an action."
      } else if (names(v).any { it.startsWith("$") }) checkExpr(v, "State value $p", out)
      else if (!isTimer(v)) checkState(v, p, out)
    }
  }

  private fun uses(v: Any?, ops: Set<String>): Boolean = when (v) {
    is JSONArray -> (0 until v.length()).any { uses(v.opt(it), ops) }
    is JSONObject -> names(v).any { it in ops || uses(v.opt(it), ops) }
    else -> false
  }

  private fun checkExpr(e: Any?, where: String, out: MutableSet<String>) {
    if (e is JSONArray) { for (i in 0 until e.length()) checkExpr(e.opt(i), where, out); return }
    if (e !is JSONObject) return
    for (k in names(e)) if (k.startsWith("$") && k !in OPS) out += "$where: unknown operator $k."
    if (!isExpr(e)) { for (k in names(e)) checkExpr(e.opt(k), where, out); return }
    val op = e.keys().next()
    val a = e.opt(op)
    val size = (a as? JSONArray)?.length()
    when (op) {
      "\$state" -> {
        if (a !is String) out += "$where: \$state takes a path."
        else if (!a.startsWith("/ui/")) out += "$where: \$state path $a must start with /ui/."
        return
      }
      in BINARY -> if (size != 2) out += "$where: $op takes two values."
      "\$round" -> if (size != 1 && size != 2) out += "$where: \$round takes a value and a number of decimals."
      "\$if" -> if (size != 3) out += "$where: \$if takes a condition, a value and another value."
      else -> if (a == null || a == JSONObject.NULL || a is Number || a is Boolean) out += "$where: $op takes an array."
    }
    checkExpr(a, where, out)
  }

  private fun checkProps(v: Any?, id: String, state: CardState, out: MutableSet<String>) {
    if (v is JSONArray) { for (i in 0 until v.length()) checkProps(v.opt(i), id, state, out); return }
    if (v !is JSONObject) return
    for (k in names(v)) {
      val x = v.opt(k)
      if (k in OPS && k !in PROP_OPS) out += "Element $id: a prop uses $k; props only read state, so put the expression in state."
      if ((k == "\$state" || k == "\$bindState") && x is String && !x.startsWith("/ui/")) out += "Element $id: $k path $x must start with /ui/."
      if (k == "\$bindState" && x is String && state.derives(x)) out += "Element $id: bound to $x, which is a derived value and cannot be written."
      if (k == "\$template" && x is String) for (m in TEMPLATE_REF.findAll(x)) {
        val ref = m.groupValues[1].trim()
        if (state.has(ref, 0L) && ref.startsWith("/ui/")) continue
        out += if (ref.startsWith("/") && ref.none { it.isWhitespace() || it in "|?+*%()'\"" }) "Element $id: the template reads $ref, which is not in state."
        else "Element $id: the template holds an expression \${$ref}; only \${/ui/path} works, so compute it in state."
      }
      checkProps(x, id, state, out)
    }
  }
}

object CardCheck {
  /** What the card shows at first, after ticking two checklist rows / typing 99 into each NumberInput, and after each button is pressed twice and three seconds pass. */
  fun trace(card: JSONObject, now: Long, zone: TimeZone = TimeZone.getDefault(), design: MutableSet<String>? = null): String {
    val ui = card.optJSONObject("ui")
    val spec = plain(ui?.optJSONObject("spec")) as? Map<*, *>
    val elements = spec?.get("elements") as? Map<*, *> ?: return "no spec"
    val actions = card.optJSONObject("actions") ?: JSONObject()
    val state = CardState(ui?.optJSONObject("state") ?: JSONObject(), null, now, zone)
    val random = Random(1)
    var t = now

    // In the order they are shown: a JSON object's own order is not kept everywhere.
    val order = ArrayList<Map<*, *>>()
    val seen = HashSet<Any?>()
    fun visit(id: Any?) {
      val e = elements[id] as? Map<*, *> ?: return
      if (!seen.add(id)) return
      order += e
      (e["children"] as? List<*>)?.forEach { visit(it) }
    }
    visit(spec["root"])

    fun visible(condition: Any?): Boolean {
      if (condition is List<*>) return condition.all(::visible)
      if (condition !is Map<*, *>) return condition != false
      (condition["\$and"] as? List<*>)?.let { return it.all(::visible) }
      (condition["\$or"] as? List<*>)?.let { return it.any(::visible) }
      val value = state.read(condition["\$state"] as? String ?: return true, t)
      val match = when {
        "eq" in condition -> value == condition["eq"]
        "neq" in condition -> value != condition["neq"]
        "gt" in condition -> num(value) > num(condition["gt"])
        "lt" in condition -> num(value) < num(condition["lt"])
        "gte" in condition -> num(value) >= num(condition["gte"])
        "lte" in condition -> num(value) <= num(condition["lte"])
        else -> truthy(value)
      }
      return match != (condition["not"] == true)
    }
    fun res(v: Any?): Any? = when {
      v is List<*> -> v.map { res(it) }
      v !is Map<*, *> -> v
      "\$cond" in v -> res(v[if (visible(v["\$cond"])) "\$then" else "\$else"])
      v["\$state"] is String -> state.read(v["\$state"] as String, t)
      v["\$bindState"] is String -> state.read(v["\$bindState"] as String, t)
      v.containsKey("\$template") -> TEMPLATE_REF.replace(text(v["\$template"])) { m ->
        when (val x = state.read(m.groupValues[1], t)) { null -> "∅"; is Double -> text(Math.round(x * 100) / 100.0); else -> text(x) }
      }
      else -> v.mapValues { res(it.value) }
    }
    fun props(e: Map<*, *>) = (e["props"] as? Map<*, *>)?.mapValues { res(it.value) }.orEmpty()
    fun bound(e: Map<*, *>, prop: String) = ((e["props"] as? Map<*, *>)?.get(prop) as? Map<*, *>)?.get("\$bindState") as? String
    fun rows(e: Map<*, *>, p: Map<*, *>) = (if (e["type"] == "Checklist") p["items"] else (p["data"] as? Map<*, *>)?.get("items")) as? List<*> ?: emptyList<Any?>()
    /** The state path a checklist's ticks are bound to. */
    fun ticks(e: Map<*, *>) = when {
      e["type"] == "Checklist" -> bound(e, "checked")
      text(e["type"]).endsWith("Preset") -> bound(e, "selection")
      else -> null
    }
    // Design is feedback for the writer. Never block a hand-authored card on typography.
    val labels = mutableMapOf<Any?, MutableSet<Any?>>()
    var colour = false
    val data = ui?.optJSONObject("state")?.optJSONObject("ui")
    var interactive = state.hasTimers || data?.has("count") == true || data?.has("selection") == true
    val progress = data?.keys()?.asSequence()?.any {
      it.lowercase() in setOf("progress", "fraction", "percent", "percentage", "ratio")
    } == true
    fun inspect() {
      if (design == null) return
      val seenNow = mutableSetOf<Any?>()
      val titles = mutableSetOf<String>()
      val texts = mutableSetOf<String>()
      var leads = 0
      var brands = 0
      var primary = 0
      var shape = false
      fun walk(id: Any?) {
        val e = elements[id] as? Map<*, *> ?: return
        if (!seenNow.add(id) || !visible(e["visible"])) return
        val p = props(e)
        val type = e["type"]
        when (type) {
          "Text" -> {
            if (p["variant"] in listOf("heading-xl", "heading-2xl")) leads++
            texts += text(p["text"]).trim()
          }
          "Value" -> if (p["size"] != "lg") leads++
          "AppHeader" -> p["title"]?.let { titles += text(it).trim() }
          "Button" -> if (p["variant"] == "primary") {
            primary++
            labels.getOrPut(id) { mutableSetOf() }.add(p["label"])
          }
          "ProgressBar", "ArcGauge", "LevelTrack", "Dots" -> shape = true
        }
        if (type in listOf("Checklist", "Segmented", "Switch", "NumberInput", "LevelTrack") || ticks(e) != null) interactive = true
        val tone = p["tone"] ?: p["dot"] ?: when (type) {
          "ArcGauge" -> "brand"
          "ProgressBar" -> "green"
          else -> null
        }
        if (tone == "brand") brands++
        if (tone == "brand" || tone == "green") colour = true
        val children = e["children"] as? List<*> ?: return
        if (type == "Pager") walk(children.getOrNull((p["index"] as? Number)?.toInt() ?: 0))
        else children.forEach(::walk)
      }
      walk(spec["root"])
      if (leads != 1) design += "Lead: show exactly one heading-xl/2xl Text or xl/2xl Value."
      if (brands > 1) design += "Brand: use orange on only one visible element."
      if (titles.any { it.isNotEmpty() && it in texts }) design += "Title: remove the Text repeating AppHeader."
      if ((state.hasTimers || progress) && !shape) design += "Shape: give time or progress a track, gauge or dots."
      if (primary > 1) design += "Primary: keep at most one primary Button."
    }
    fun shown(): String {
      inspect()
      val out = ArrayList<String>()
      for (e in order) {
        val p = props(e)
        val type = text(e["type"])
        when {
          type == "ProgressBar" -> out += "▮" + (p["value"] as? Double)?.let { "${Math.round(it * 100)}%" }.let { it ?: "?${json(p["value"])}" }
          type == "Button" -> out += "[${text(p["label"])}]"
          type == "Checklist" -> out += "☑${json(p["checked"] ?: emptyList<Any?>())}/${rows(e, p).size}"
          type == "NumberInput" -> out += "⌨${text(p["label"])}=${text(p["value"])}"
          else -> for (k in listOf("title", "text", "label")) p[k]?.takeIf { it != "" }?.let { out += if (it is Map<*, *> || it is List<*>) "?" + json(it).toString().take(40) else text(it) }
        }
        if (type.endsWith("Preset")) out += (if (ticks(e) != null) "☑${json(p["selection"] ?: emptyList<Any?>())}/${rows(e, p).size} " else "") + "<$type>"
      }
      return out.joinToString(" · ")
    }

    val lines = arrayListOf("0: " + shown())
    for (e in order) {
      ticks(e)?.let { path ->
        state.input(path, rows(e, props(e)).take(2).map { (it as? Map<*, *>)?.get("id") }, t)
        lines += "tick 2 rows: " + shown()
      }
      val value = bound(e, "value")
      if (e["type"] == "NumberInput" && value != null) {
        state.input(value, 99, t)
        lines += "type 99 in ${text(props(e)["label"])}: " + shown()
      }
    }
    var local = false
    for (e in order) {
      if (e["type"] != "Button" && (design == null || e["type"] != "IconButton")) continue
      val id = (((e["on"] as? Map<*, *>)?.get("press") as? Map<*, *>)?.get("params") as? Map<*, *>)?.get("actionId") as? String
      val intent = id?.let { actions.optJSONObject(it) }?.optJSONObject("intent")
      if (intent == null || intent.optString("type") != "local") { lines += "press [${text(props(e)["label"])}] → ${intent?.optString("type") ?: "no action"}"; continue }
      local = true
      val steps = intent.optJSONArray("do") ?: JSONArray()
      state.act(steps, t, random)
      inspect()
      state.act(steps, t, random)
      t += 3000
      lines += "press [${text(props(e)["label"])}] ×2, 3s: " + shown()
    }
    if (state.hasTimers && !local) { t += 3000; lines += "3s: " + shown() }
    if ((interactive || local || progress) && !colour) design?.add("Colour: show state with brand or green.")
    if ((state.hasTimers || state.has("/ui/running", t)) && labels.values.any { it.size == 1 }) {
      design?.add("Label: the primary action stays the same. Change its label and action while running.")
    }
    // A stopped timer at zero cannot be resumed. Probe this separately after the normal button trace.
    if (design != null && state.hasTimers) {
      fun finish(o: JSONObject, path: String): Boolean {
        if (o.opt("seconds") is Number && state.timerPath(path) == path) {
          state.input("$path/running", false, t)
          return state.input("$path/left", 0, t)
        }
        return o.keys().asSequence().any { key -> o.optJSONObject(key)?.let { finish(it, "$path/$key") } == true }
      }
      if (data != null && finish(data, "/ui")) {
        lines += "At zero: " + shown()
        lines += "At zero, show green and label the next action Restart, never Resume. Starting at zero does nothing. " +
          "Before toggling running, set the timer left to total if left equals zero, otherwise keep left. " +
          "Use derived labels and preserve the user's requested controls."
      }
    }
    return lines.joinToString("\n")
  }

  private fun text(v: Any?): String = when (v) {
    null -> "null"
    is Double -> json(v).toString()
    is List<*> -> v.joinToString(",") { if (it == null) "" else text(it) }
    is Map<*, *> -> json(v).toString()
    else -> v.toString()
  }
}
