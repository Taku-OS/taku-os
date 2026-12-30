package org.agentos.nshgenui

/**
 * Writes React's `className` attribute as the `class` NSH reads. Models write `className` out of habit,
 * and NSH drops an attribute it does not know without failing the build, so the card compiles and loses
 * every style it has.
 *
 * Only an attribute of a JSX opening tag is renamed. The source is scanned by token, so strings,
 * templates, comments, regular expressions, `node.className` and `{ className: "x" }` stay as they are,
 * and a tag that already has a `class` keeps both.
 */
internal object JsxSourceNormalizer {
    private val JSX_FILE = Regex(""".*\.[jt]sx$""", RegexOption.IGNORE_CASE)

    fun normalize(path: String, source: String): String {
        if (!JSX_FILE.matches(path) || REACT_NAME !in source) return source
        val renamed = JsxScanner(source).tags().filter { tag -> tag.attributes.none { it.name == NSH_NAME } }
            .flatMap { tag -> tag.attributes.filter { it.name == REACT_NAME && it.hasValue }.map(JsxAttribute::start) }
        if (renamed.isEmpty()) return source
        val out = StringBuilder(source.length)
        var copied = 0
        for (start in renamed.sorted()) {
            out.append(source, copied, start).append(NSH_NAME)
            copied = start + REACT_NAME.length
        }
        return out.append(source, copied, source.length).toString()
    }

    const val REACT_NAME = "className"
    const val NSH_NAME = "class"
}
