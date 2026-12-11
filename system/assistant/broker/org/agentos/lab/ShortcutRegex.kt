package org.agentos.lab

import java.io.IOException

/**
 * Linear-time regular expressions for Shortcut flows (`setVar` `regex` and `if` `matches`).
 *
 * Patterns and inputs can come from app text or HTTP responses, and Android's `java.util.regex`
 * (native ICU) backtracks without a time limit and cannot be interrupted. This matcher compiles
 * to a Pike VM, so a match costs at most `input length × program size` steps, and it checks for
 * cancellation while it runs.
 *
 * Supported (Java syntax): literals and escapes (`\t \n \r \f \e \xhh \uhhhh`, escaped
 * metacharacters), `.`, classes `[...]` / `[^...]` with ranges, `\d \D \w \W \s \S`, anchors
 * `^ $ \A \z \b \B`, groups `( )`, `(?: )`, `(?<name> )`, alternation `|`, greedy and lazy
 * quantifiers `* + ? {n} {n,} {n,m}`, and a leading `(?i)` for ASCII case-insensitivity.
 * Backreferences, lookaround, atomic groups, possessive quantifiers, Unicode properties and
 * other flags are refused with INVALID_ARGUMENT.
 */
internal class ShortcutRegex private constructor(
    private val program: Array<Inst>,
    /** Number of capturing groups, as `Matcher.groupCount()`. */
    val groupCount: Int,
    private val ignoreCase: Boolean,
) {
    class Match internal constructor(private val text: String, private val slots: IntArray) {
        /** Group 0 is the whole match; null for a group that did not participate. */
        fun group(index: Int): String? {
            val start = slots.getOrNull(index * 2) ?: return null
            val end = slots[index * 2 + 1]
            return if (start < 0 || end < 0) null else text.substring(start, end)
        }
    }

    /** Leftmost match with Perl/Java priority (greedy/lazy, first alternative first), or null. */
    @Throws(IOException::class, InterruptedException::class)
    fun find(text: String): Match? {
        if (text.length.toLong() * program.size > MAX_WORK) throw IOException("INVALID_ARGUMENT")
        val slotCount = (groupCount + 1) * 2
        var current = ThreadList(program.size)
        var next = ThreadList(program.size)
        var matched: IntArray? = null
        var pos = 0
        while (true) {
            if (matched == null) {
                addThread(current, 0, pos, text, IntArray(slotCount) { -1 })
            }
            if (current.size == 0 && matched != null) break
            if ((pos and 0xFFF) == 0 && Thread.currentThread().isInterrupted) throw InterruptedException()
            val ch = if (pos < text.length) text[pos] else null
            for (t in 0 until current.size) {
                val pc = current.pcs[t]
                val caps = current.caps[t]!!
                when (val inst = program[pc]) {
                    is Inst.Match -> {
                        matched = caps.copyOf().also { it[1] = pos }
                        break // lower-priority threads lose to this match
                    }
                    is Inst.Char -> if (ch != null && sameChar(inst.c, ch)) addThread(next, pc + 1, pos + 1, text, caps)
                    is Inst.Any -> if (ch != null && ch != '\n') addThread(next, pc + 1, pos + 1, text, caps)
                    is Inst.Set -> if (ch != null && inSet(inst, ch)) addThread(next, pc + 1, pos + 1, text, caps)
                    else -> Unit // control instructions are resolved in addThread
                }
            }
            if (pos >= text.length) break
            val swap = current
            current = next
            next = swap
            next.clear()
            pos++
        }
        return matched?.let { Match(text, it) }
    }

    private fun sameChar(expected: Char, actual: Char): Boolean =
        expected == actual || (ignoreCase && fold(expected) == fold(actual))

    private fun inSet(set: Inst.Set, c: Char): Boolean {
        var hit = set.contains(c)
        if (!hit && ignoreCase) {
            val other = if (c in 'a'..'z') c - 32 else if (c in 'A'..'Z') c + 32 else c
            if (other != c) hit = set.contains(other)
        }
        return hit != set.negated
    }

    /** Follows control instructions depth-first in priority order (iterative, no deep recursion). */
    private fun addThread(list: ThreadList, startPc: Int, pos: Int, text: String, startCaps: IntArray) {
        val pcStack = IntArray(program.size * 2 + 2)
        val capStack = arrayOfNulls<IntArray>(program.size * 2 + 2)
        var top = 0
        pcStack[top] = startPc
        capStack[top] = startCaps
        top++
        while (top > 0) {
            top--
            var pc = pcStack[top]
            var caps = capStack[top]!!
            capStack[top] = null
            while (true) {
                if (!list.mark(pc)) break
                when (val inst = program[pc]) {
                    is Inst.Jump -> pc = inst.to
                    is Inst.Split -> {
                        pcStack[top] = inst.second
                        capStack[top] = caps
                        top++
                        pc = inst.first
                    }
                    is Inst.Save -> {
                        caps = caps.copyOf().also { it[inst.slot] = pos }
                        pc++
                    }
                    is Inst.Assert -> if (holds(inst.kind, pos, text)) pc++ else break
                    else -> {
                        list.add(pc, caps)
                        break
                    }
                }
            }
        }
    }

    private fun holds(kind: Int, pos: Int, text: String): Boolean = when (kind) {
        ASSERT_BEGIN -> pos == 0
        ASSERT_END_OF_INPUT -> pos == text.length
        ASSERT_END -> pos == text.length || (pos == text.length - 1 && text[pos] == '\n')
        ASSERT_WORD_BOUNDARY, ASSERT_NOT_WORD_BOUNDARY -> {
            val before = pos > 0 && isWord(text[pos - 1])
            val after = pos < text.length && isWord(text[pos])
            (before != after) == (kind == ASSERT_WORD_BOUNDARY)
        }
        else -> false
    }

    private class ThreadList(size: Int) {
        val pcs = IntArray(size)
        val caps = arrayOfNulls<IntArray>(size)
        private val seen = IntArray(size)
        private var generation = 1
        var size = 0

        /** Returns false if [pc] was already reached in this step (first, higher-priority visit wins). */
        fun mark(pc: Int): Boolean {
            if (seen[pc] == generation) return false
            seen[pc] = generation
            return true
        }

        fun add(pc: Int, threadCaps: IntArray) {
            pcs[size] = pc
            caps[size] = threadCaps
            size++
        }

        fun clear() {
            java.util.Arrays.fill(caps, 0, size, null)
            size = 0
            generation++
        }
    }

    internal sealed class Inst {
        object Match : Inst()
        object Any : Inst()
        class Char(val c: kotlin.Char) : Inst()
        class Set(private val ranges: CharArray, val negated: Boolean) : Inst() {
            fun contains(c: kotlin.Char): Boolean {
                var i = 0
                while (i < ranges.size) {
                    if (c >= ranges[i] && c <= ranges[i + 1]) return true
                    i += 2
                }
                return false
            }
        }
        class Jump(var to: Int) : Inst()
        class Split(var first: Int, var second: Int) : Inst()
        class Save(val slot: Int) : Inst()
        class Assert(val kind: Int) : Inst()
    }

    // ---- Parsing ----

    private sealed class Node {
        class Literal(val c: Char) : Node()
        object AnyChar : Node()
        class CharSet(val ranges: CharArray, val negated: Boolean) : Node()
        class Anchor(val kind: Int) : Node()
        class Group(val body: Node, val index: Int?) : Node()
        class Concat(val parts: List<Node>) : Node()
        class Alternate(val options: List<Node>) : Node()
        class Repeat(val body: Node, val min: Int, val max: Int?, val greedy: Boolean) : Node()
    }

    private class Parser(private val src: String) {
        var pos = 0
        var groups = 0

        fun fail(): Nothing = throw IOException("INVALID_ARGUMENT")

        fun parse(): Node {
            val node = parseAlternation()
            if (pos != src.length) fail()
            return node
        }

        private fun parseAlternation(): Node {
            val options = arrayListOf(parseConcat())
            while (pos < src.length && src[pos] == '|') {
                pos++
                options.add(parseConcat())
            }
            return if (options.size == 1) options[0] else Node.Alternate(options)
        }

        private fun parseConcat(): Node {
            val parts = ArrayList<Node>()
            while (pos < src.length && src[pos] != '|' && src[pos] != ')') {
                parts.add(parseRepeat(parseAtom()))
            }
            return if (parts.size == 1) parts[0] else Node.Concat(parts)
        }

        private fun parseRepeat(atom: Node): Node {
            if (pos >= src.length) return atom
            var min: Int
            var max: Int?
            when (src[pos]) {
                '*' -> { min = 0; max = null; pos++ }
                '+' -> { min = 1; max = null; pos++ }
                '?' -> { min = 0; max = 1; pos++ }
                '{' -> {
                    val close = src.indexOf('}', pos)
                    if (close < 0) fail()
                    val spec = src.substring(pos + 1, close)
                    val m = Regex("^(\\d{1,4})(,(\\d{0,4}))?$").find(spec) ?: fail()
                    min = m.groupValues[1].toInt()
                    max = when {
                        m.groupValues[2].isEmpty() -> min
                        m.groupValues[3].isEmpty() -> null
                        else -> m.groupValues[3].toInt()
                    }
                    if (max != null && max < min) fail()
                    if (min > MAX_COUNTED_REPEAT || (max ?: 0) > MAX_COUNTED_REPEAT) fail()
                    pos = close + 1
                }
                else -> return atom
            }
            if (atom is Node.Anchor) fail()
            var greedy = true
            if (pos < src.length && src[pos] == '?') {
                greedy = false
                pos++
            } else if (pos < src.length && src[pos] == '+') {
                fail() // possessive
            }
            if (pos < src.length && src[pos] in "*+?{") fail() // stacked quantifiers
            return Node.Repeat(atom, min, max, greedy)
        }

        private fun parseAtom(): Node {
            val c = src[pos++]
            return when (c) {
                '.' -> Node.AnyChar
                '^' -> Node.Anchor(ASSERT_BEGIN)
                '$' -> Node.Anchor(ASSERT_END)
                '[' -> parseClass()
                '(' -> parseGroup()
                '*', '+', '?', '{', ')' -> fail()
                '\\' -> parseEscape(inClass = false)
                else -> Node.Literal(c)
            }
        }

        private fun parseGroup(): Node {
            var index: Int? = null
            if (src.startsWith("?:", pos)) {
                pos += 2
            } else if (src.startsWith("?<", pos) && pos + 2 < src.length && src[pos + 2].isLetter()) {
                val close = src.indexOf('>', pos)
                if (close < 0 || !Regex("^[a-zA-Z][a-zA-Z0-9]*$").matches(src.substring(pos + 2, close))) fail()
                pos = close + 1
                index = ++groups
            } else if (pos < src.length && src[pos] == '?') {
                fail() // lookaround, atomic groups, inline flags
            } else {
                index = ++groups
            }
            val body = parseAlternation()
            if (pos >= src.length || src[pos] != ')') fail()
            pos++
            return Node.Group(body, index)
        }

        private fun parseEscape(inClass: Boolean): Node {
            if (pos >= src.length) fail()
            val c = src[pos++]
            return when (c) {
                'd' -> Node.CharSet(DIGIT, false)
                'D' -> Node.CharSet(DIGIT, true)
                'w' -> Node.CharSet(WORD, false)
                'W' -> Node.CharSet(WORD, true)
                's' -> Node.CharSet(SPACE, false)
                'S' -> Node.CharSet(SPACE, true)
                'b' -> if (inClass) fail() else Node.Anchor(ASSERT_WORD_BOUNDARY)
                'B' -> if (inClass) fail() else Node.Anchor(ASSERT_NOT_WORD_BOUNDARY)
                'A' -> if (inClass) fail() else Node.Anchor(ASSERT_BEGIN)
                'z' -> if (inClass) fail() else Node.Anchor(ASSERT_END_OF_INPUT)
                't' -> Node.Literal('\t')
                'n' -> Node.Literal('\n')
                'r' -> Node.Literal('\r')
                'f' -> Node.Literal('\u000C')
                'e' -> Node.Literal('\u001B')
                'x' -> Node.Literal(hex(2))
                'u' -> Node.Literal(hex(4))
                else -> if (c.isLetterOrDigit()) fail() else Node.Literal(c)
            }
        }

        private fun hex(digits: Int): Char {
            if (pos + digits > src.length) fail()
            val value = src.substring(pos, pos + digits).toIntOrNull(16) ?: fail()
            pos += digits
            return value.toChar()
        }

        private fun parseClass(): Node {
            var negated = false
            if (pos < src.length && src[pos] == '^') {
                negated = true
                pos++
            }
            val ranges = ArrayList<Char>()
            var first = true
            while (true) {
                if (pos >= src.length) fail()
                val c = src[pos]
                if (c == ']' && !first) {
                    pos++
                    break
                }
                first = false
                if (c == '[' || src.startsWith("&&", pos)) fail() // nested classes and intersections
                val low: Char
                if (c == '\\') {
                    pos++
                    when (val escaped = parseEscape(inClass = true)) {
                        is Node.Literal -> low = escaped.c
                        is Node.CharSet -> {
                            ranges.addAll(if (escaped.negated) complement(escaped.ranges) else escaped.ranges.toList())
                            continue
                        }
                        else -> fail()
                    }
                } else {
                    low = c
                    pos++
                }
                if (pos + 1 < src.length && src[pos] == '-' && src[pos + 1] != ']') {
                    pos++
                    val hiChar = src[pos]
                    val high = if (hiChar == '\\') {
                        pos++
                        (parseEscape(inClass = true) as? Node.Literal)?.c ?: fail()
                    } else {
                        pos++
                        hiChar
                    }
                    if (high < low) fail()
                    ranges.add(low)
                    ranges.add(high)
                } else {
                    ranges.add(low)
                    ranges.add(low)
                }
            }
            return Node.CharSet(ranges.toCharArray(), negated)
        }
    }

    // ---- Compilation ----

    private class Compiler {
        val insts = ArrayList<Inst>()

        fun emit(inst: Inst): Int {
            if (insts.size >= MAX_PROGRAM) throw IOException("INVALID_ARGUMENT")
            insts.add(inst)
            return insts.size - 1
        }

        fun compile(node: Node) {
            when (node) {
                is Node.Literal -> emit(Inst.Char(node.c))
                is Node.AnyChar -> emit(Inst.Any)
                is Node.CharSet -> emit(Inst.Set(node.ranges, node.negated))
                is Node.Anchor -> emit(Inst.Assert(node.kind))
                is Node.Group -> {
                    if (node.index != null) emit(Inst.Save(node.index * 2))
                    compile(node.body)
                    if (node.index != null) emit(Inst.Save(node.index * 2 + 1))
                }
                is Node.Concat -> node.parts.forEach { compile(it) }
                is Node.Alternate -> {
                    val jumps = ArrayList<Inst.Jump>()
                    for ((i, option) in node.options.withIndex()) {
                        if (i < node.options.size - 1) {
                            val split = Inst.Split(0, 0)
                            emit(split)
                            split.first = insts.size
                            compile(option)
                            val jump = Inst.Jump(0)
                            emit(jump)
                            jumps.add(jump)
                            split.second = insts.size
                        } else {
                            compile(option)
                        }
                    }
                    for (jump in jumps) jump.to = insts.size
                }
                is Node.Repeat -> {
                    repeat(node.min) { compile(node.body) }
                    if (node.max == null) {
                        // L: split body, out; body; jump L
                        val split = Inst.Split(0, 0)
                        val loop = emit(split)
                        val bodyStart = insts.size
                        compile(node.body)
                        emit(Inst.Jump(loop))
                        setPriority(split, bodyStart, insts.size, node.greedy)
                    } else {
                        val splits = ArrayList<Pair<Inst.Split, Int>>()
                        repeat(node.max - node.min) {
                            val split = Inst.Split(0, 0)
                            emit(split)
                            splits.add(split to insts.size)
                            compile(node.body)
                        }
                        for ((split, bodyStart) in splits) setPriority(split, bodyStart, insts.size, node.greedy)
                    }
                }
            }
        }

        private fun setPriority(split: Inst.Split, body: Int, exit: Int, greedy: Boolean) {
            split.first = if (greedy) body else exit
            split.second = if (greedy) exit else body
        }
    }

    companion object {
        const val MAX_PATTERN_CHARS = 1_024
        const val MAX_PROGRAM = 4_096
        const val MAX_COUNTED_REPEAT = 1_000
        /** Upper bound on `input length × program size` for one search. */
        const val MAX_WORK = 64L * 1024L * 1024L

        private const val ASSERT_BEGIN = 1
        private const val ASSERT_END = 2
        private const val ASSERT_END_OF_INPUT = 3
        private const val ASSERT_WORD_BOUNDARY = 4
        private const val ASSERT_NOT_WORD_BOUNDARY = 5

        private val DIGIT = charArrayOf('0', '9')
        private val WORD = charArrayOf('a', 'z', 'A', 'Z', '0', '9', '_', '_')
        private val SPACE = charArrayOf(' ', ' ', '\t', '\r') // [ \t\n\x0B\f\r]

        private fun isWord(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_'

        private fun fold(c: Char): Char = if (c in 'A'..'Z') c + 32 else c

        private fun complement(ranges: CharArray): List<Char> {
            val sorted = ranges.toList().chunked(2).sortedBy { it[0] }
            val out = ArrayList<Char>()
            var next = 0
            for ((low, high) in sorted) {
                if (low.code > next) {
                    out.add(next.toChar())
                    out.add((low.code - 1).toChar())
                }
                next = maxOf(next, high.code + 1)
            }
            if (next <= Char.MAX_VALUE.code) {
                out.add(next.toChar())
                out.add(Char.MAX_VALUE)
            }
            return out
        }

        @JvmStatic
        @Throws(IOException::class)
        fun compile(pattern: String): ShortcutRegex {
            if (pattern.length > MAX_PATTERN_CHARS) throw IOException("INVALID_ARGUMENT")
            var source = pattern
            var ignoreCase = false
            if (source.startsWith("(?i)")) {
                ignoreCase = true
                source = source.substring(4)
            }
            val parser = Parser(source)
            val tree = parser.parse()
            val compiler = Compiler()
            compiler.emit(Inst.Save(0))
            compiler.compile(tree)
            compiler.emit(Inst.Save(1))
            compiler.emit(Inst.Match)
            return ShortcutRegex(compiler.insts.toTypedArray(), parser.groups, ignoreCase)
        }
    }
}
