package org.agentos.nshgenui

/**
 * Holds the attributes a project gives `taku-ui` components against [declarations], the library's
 * `index.d.ts`. NSH strips types without checking them and drops an attribute it does not know, so a card
 * with a wrong one compiles and is shown without what was meant.
 *
 * Only elements imported from `taku-ui` are read, so a project's own components stay its own matter. Values
 * are not checked.
 */
internal class TakuUiPropValidator(declarations: String) {
    private class Props(val names: Set<String>, val required: Set<String>)

    private val components: Map<String, Props> = read(declarations)

    /** What is wrong in [source], a line for each element, in words its author can act on. Null when nothing is. */
    fun problems(path: String, source: String): String? {
        if (!JSX_FILE.matches(path)) return null
        val scanner = JsxScanner(source)
        val tags = scanner.tags()
        val imported = imports(source, scanner.imports)
        val problems = tags.mapNotNull { tag ->
            val component = imported[tag.name] ?: imported[tag.name.substringBefore('.')]?.takeIf { it == EVERYTHING }?.let { tag.name.substringAfter('.') }
            val props = components[component] ?: return@mapNotNull null
            problem(tag, props)?.let { "$path:${source.lineOf(tag.start)}: <${tag.name}> $it" }
        }
        if (problems.isEmpty()) return null
        return problems.take(MOST_PROBLEMS).joinToString("\n") + if (problems.size > MOST_PROBLEMS) "\nand ${problems.size - MOST_PROBLEMS} more" else ""
    }

    private fun problem(tag: JsxTag, props: Props): String? {
        val given = tag.attributes.map(JsxAttribute::name)
        // TypeScript lets any hyphenated attribute through as well.
        val unknown = given.filter { it !in props.names && it !in OF_EVERY_ELEMENT && '-' !in it }.distinct()
        val missing = if (tag.spreads) emptyList() else props.required.filter { it !in given && it != CHILDREN }
        if (unknown.isEmpty() && missing.isEmpty()) return null
        return listOfNotNull(
            unknown.takeIf { it.isNotEmpty() }?.joinToString(prefix = "has no ") { name -> "\"$name\"" + nearest(name, props.names)?.let { " (did you mean \"$it\"?)" }.orEmpty() },
            missing.takeIf { it.isNotEmpty() }?.joinToString(prefix = "needs ") { "\"$it\"" },
        ).joinToString(" and ") + ". " + if (props.names.isEmpty()) "It takes no props." else "Its props: ${props.names.joinToString()}."
    }

    private fun nearest(name: String, names: Set<String>): String? =
        names.firstOrNull { it.equals(name, ignoreCase = true) }
            ?: names.map { it to distance(name.lowercase(), it.lowercase()) }.filter { (_, distance) -> distance <= maxOf(1, (name.length + 1) / 3) }.minByOrNull { it.second }?.first

    private fun distance(one: String, other: String): Int {
        var row = IntArray(other.length + 1) { it }
        for (i in one.indices) {
            val next = IntArray(other.length + 1)
            next[0] = i + 1
            for (j in other.indices) next[j + 1] = minOf(next[j] + 1, row[j + 1] + 1, row[j] + if (one[i] == other[j]) 0 else 1)
            row = next
        }
        return row.last()
    }

    /** The names a source calls the library's exports by, each with the export's own; [EVERYTHING] for a namespace. */
    private fun imports(source: String, starts: List<Int>): Map<String, String> = buildMap {
        for (start in starts) {
            val (namespace, names) = IMPORT.matchAt(source, start)?.destructured ?: continue
            if (namespace.isNotEmpty()) put(namespace, EVERYTHING)
            for (name in names.replace(COMMENT, " ").split(',')) {
                val words = name.trim().removePrefix("type ").trim().split(WHITESPACE)
                if (words[0].isNotEmpty()) put(words.last(), words[0])
            }
        }
    }

    private fun String.lineOf(at: Int) = (0 until at).count { this[it] == '\n' } + 1

    private companion object {
        const val CHILDREN = "children"
        const val EVERYTHING = "*"
        const val MOST_PROBLEMS = 8
        val OF_EVERY_ELEMENT = setOf("key", "ref")
        val JSX_FILE = Regex(""".*\.[jt]sx$""", RegexOption.IGNORE_CASE)
        val WHITESPACE = Regex("""\s+""")
        val COMMENT = Regex("""//.*|/\*[\s\S]*?\*/""")
        val IMPORT = Regex("""import\s*(?:\*\s*as\s+([\w$]+)|\{([^}]*)\})\s*from\s*["']taku-ui["']""")
        val COMPONENT = Regex("""export declare function (\w+)\((?:props: (\w+))?\): JSX\.Element;""")
        val INTERFACE = Regex("""export interface (\w+)(?: extends ([^{]+))? \{\n(.*?)^\}""", setOf(RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL))
        /** At one indent, so that the members of a member's own type are left out. */
        val MEMBER = Regex("""^ {4}(\w+)(\?)?:""", RegexOption.MULTILINE)
        val PICKED = Regex("""Pick<\w+, ([^>]+)>""")
        val QUOTED = Regex(""""(\w+)"""")

        fun read(declarations: String): Map<String, Props> {
            val props = INTERFACE.findAll(declarations).associate { declared ->
                val (name, extended, body) = declared.destructured
                // What the library picks from another interface is optional there.
                val picked = PICKED.findAll(extended).flatMap { QUOTED.findAll(it.groupValues[1]) }.map { it.groupValues[1] }
                val members = MEMBER.findAll(body).map { it.groupValues[1] to it.groupValues[2].isEmpty() }.toList()
                name to Props((members.map { it.first } + picked).toCollection(LinkedHashSet()), members.filter { it.second }.map { it.first }.toCollection(LinkedHashSet()))
            }
            return COMPONENT.findAll(declarations).associate { declared ->
                val (component, of) = declared.destructured
                component to if (of.isEmpty()) Props(emptySet(), emptySet()) else props.getValue(of)
            }
        }
    }
}
