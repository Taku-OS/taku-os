package org.agentos.agent.home.assistant

import java.text.Normalizer
import java.util.Locale

/** An installed app as a Live model may call it: by its label, or by its package when several share one. */
internal class LiveAppName(val key: String, val pkg: String, val label: String) {
  companion object {
    private const val LISTED = 5
    private val MARKS = Regex("\\p{M}+")
    private val SEPARATORS = Regex("[^\\p{L}\\p{N}]+")

    /** Width, case, accents and punctuation vary between how a name is said and written. */
    private fun plain(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKD).replace(MARKS, "").lowercase(Locale.ROOT).replace(SEPARATORS, "")

    /** The apps that fit [name] best: one is an answer, several are a question. A whole name beats its beginning, which beats any other part. */
    fun find(name: String, apps: List<LiveAppName>): List<LiveAppName> {
      apps.filter { it.pkg == name.trim() }.takeIf { it.isNotEmpty() }?.let { return it.take(1) }
      val wanted = plain(name).ifEmpty { return emptyList() }
      fun rank(app: LiveAppName) = plain(app.label).let { if (it == wanted) 0 else if (it.startsWith(wanted)) 1 else if (wanted in it) 2 else null }
      val best = apps.mapNotNull(::rank).minOrNull() ?: return emptyList()
      return apps.filter { rank(it) == best }.distinctBy { it.pkg to it.label }
    }

    fun unclear(name: String, found: List<LiveAppName>): String {
      val asked = name.trim().take(40)
      if (found.isEmpty()) return "no installed app is called \"$asked\""
      return "several apps fit \"$asked\": ${found.take(LISTED).joinToString { "${it.label} (${it.pkg})" }}. Ask which one, or use the name in brackets"
    }
  }
}
