package org.agentos.live.panel

/**
 * What a draft model writes is text from outside. Here it is only cut to the fragment; [DraftShell] decides which
 * elements and attributes of it are ever drawn.
 */
internal object DraftHtml {
    /** A draft of the kind asked for takes a fifth of this. With the requests it has to fit one task for the builder. */
    const val MAX = 5_000
    const val MAX_SELECTED = 400

    /** Without the code fence or the words some models put around it. May be half written. */
    fun fragment(text: String): String {
        val start = text.indexOf('<')
        if (start < 0) return ""
        var body = text.substring(start)
        val fence = body.lastIndexOf("```")
        if (fence >= 0 && body.indexOf('<', fence) < 0) body = body.substring(0, fence)
        return body.trim().take(MAX)
    }

    const val MAX_BUILT = 24_000

    /** The fragment with its script, or null when [text] is not a panel that could run. */
    fun built(text: String): String? {
        val start = text.indexOf('<')
        if (start < 0) return null
        var body = text.substring(start).trim()
        val fence = body.lastIndexOf("```")
        if (fence >= 0 && body.indexOf('<', fence) < 0) body = body.substring(0, fence).trim()
        val low = body.lowercase()
        val script = low.indexOf("<script")
        // One script, and it is the end.
        return body.takeIf { it.length <= MAX_BUILT && script > 20 && script == low.lastIndexOf("<script") && low.endsWith("</script>") && low.indexOf("</script>") == low.length - 9 }
    }

    /** Where the script of a panel that works begins, or its length when it has none. */
    private fun scriptAt(built: String): Int = built.lowercase().lastIndexOf("<script").let { if (it < 0) built.length else it }

    /** The fragment of a panel that works, without the script that runs it. */
    fun markup(built: String): String = built.substring(0, scriptAt(built)).trim()

    /** The script that runs a panel, tags included, or empty. */
    fun script(built: String): String = built.substring(scriptAt(built))

    private class Element(val open: String, val tag: String, val id: String?, val text: String)

    private val OPEN = Regex("""<([a-zA-Z][a-zA-Z0-9]*)\b[^>]*>""")
    private val ID = Regex("""\sid="([^"]*)"""")

    private fun elements(fragment: String): List<Element> {
        val found = OPEN.findAll(fragment).toList()
        return found.mapIndexed { i, tag ->
            val until = found.getOrNull(i + 1)?.range?.first ?: fragment.length
            Element(tag.value, tag.groupValues[1].lowercase(), ID.find(tag.value)?.groupValues?.get(1), fragment.substring(tag.range.last + 1, until))
        }
    }

    /**
     * [next] is [before] with only looks and words changed: the same elements in the same order, and whatever has no
     * id untouched. Then the script that ran [before] runs [next] just as well, and a page that is showing it can take
     * the change in place.
     */
    fun sameShape(before: String, next: String): Boolean {
        val old = elements(before)
        val new = elements(next)
        return old.isNotEmpty() && old.size == new.size && old.indices.all { i ->
            old[i].tag == new[i].tag && old[i].id == new[i].id && (old[i].id != null || old[i].open == new[i].open && old[i].text == new[i].text)
        } && new.mapNotNull { it.id }.let { ids -> ids.size == ids.toSet().size }
    }

    /** What the panel is called, as the draft says on its first element. */
    fun title(fragment: String): String? =
        TITLE.find(fragment.substringBefore('>'))?.groupValues?.get(1)?.trim()?.take(40)?.takeIf(String::isNotEmpty)

    private val TITLE = Regex("""\sdata-title="([^"]*)"""")

    /** A whole element with something in it. */
    fun usable(fragment: String): Boolean = fragment.length > 20 && fragment.startsWith("<") && fragment.endsWith(">")
}
