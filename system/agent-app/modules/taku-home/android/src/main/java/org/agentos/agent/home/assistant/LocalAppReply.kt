package org.agentos.agent.home.assistant

/**
 * An app kit build prints `<tag><package>`, the package in the local app installer's reserved
 * namespace with a 32-digit hexadecimal ID, and the Agent ends its reply with that line. The chat
 * turns it into the app's card; no other surface shows it as text.
 *
 * Kotlin port of the Agent UI's receipt rule (`src/model/localAppReply.ts`): keep the two in step.
 */
enum class LocalAppKind(val tag: String, val prefix: String, val remindsOnIsland: Boolean) {
  Menu("taku-menu-app:", "taku-menu-app:org.agentos.localapp.menu.m", remindsOnIsland = false),
  // The figurine app kit asks the Assistant to remind the user on the island once the app is
  // packaged (tooling/app-kit/figurine-app/README.md): that reminder is the island's message.
  Figurine("taku-figurine-app:", "taku-figurine-app:org.agentos.localapp.figurine.f", remindsOnIsland = true),
}

data class LocalAppReceipt(val kind: LocalAppKind, val packageName: String)

/** A reply without its trailing receipt, and the app the receipt names once the reply is complete. */
data class LocalAppReply(val text: String, val localApp: LocalAppReceipt? = null)

private val hexId = Regex("[a-f0-9]{32}")
private val partialHexId = Regex("[a-f0-9]{0,31}")

private fun receiptOf(line: String): LocalAppReceipt? = LocalAppKind.entries.firstNotNullOfOrNull { kind ->
  if (line.startsWith(kind.prefix) && hexId.matches(line.substring(kind.prefix.length)))
    LocalAppReceipt(kind, line.substring(kind.tag.length)) else null
}

/** The start of a receipt that is still being written. */
private fun isPartialReceipt(line: String) = line.isNotEmpty() && LocalAppKind.entries.any { kind ->
  kind.prefix.startsWith(line) || (line.startsWith(kind.prefix) && partialHexId.matches(line.substring(kind.prefix.length)))
}

/**
 * [text] without its trailing app receipt. The receipt is the reply's last line on its own; one the
 * Agent quotes in a code or HTML block is shown as written. While the reply streams ([active]), and
 * after it ended other than completed ([interrupted]), a partial receipt line is hidden too, so what
 * was hidden while streaming never reappears as text; only a completed reply names its app.
 */
fun localAppReply(text: String, active: Boolean, interrupted: Boolean): LocalAppReply {
  val trimmed = text.trimEnd()
  val lastLineStart = trimmed.lastIndexOf('\n') + 1
  val lastLine = trimmed.substring(lastLineStart)
  val localApp = receiptOf(lastLine)
  val partial = (active || interrupted) && isPartialReceipt(lastLine)
  if (localApp == null && !partial) return LocalAppReply(text)
  if (verbatimAt(trimmed.lines(), trimmed.lines().lastIndex)) return LocalAppReply(text)
  val body = text.substring(0, lastLineStart).trimEnd()
  return LocalAppReply(body, localApp.takeIf { !active && !interrupted })
}

private val fenceOpen = Regex("^ {0,3}(`{3,}|~{3,})")
private val rawHtmlOpen = Regex("^ {0,3}<(pre|script|style|textarea)(?=[\\s>]|$)", RegexOption.IGNORE_CASE)
private val htmlOpen = Regex("^ {0,3}</?[A-Za-z!?]")

/**
 * Whether [lines]`[index]` lies in a fenced code block or an HTML block (CommonMark's block rules,
 * as far as a receipt line can be affected: it never starts a block of its own).
 */
private fun verbatimAt(lines: List<String>, index: Int): Boolean {
  var fence: String? = null
  var rawTag: String? = null
  var html = false
  var afterBlank = true
  for (line in lines.subList(0, index)) {
    when {
      fence != null -> {
        val marker: String = fence
        val close = line.trimStart(' ')
        if (line.length - close.length <= 3 && close.startsWith(marker) && close.trimEnd().all { it == marker[0] }) fence = null
      }
      rawTag != null -> if (line.contains("</$rawTag", ignoreCase = true)) rawTag = null
      html -> if (line.isBlank()) html = false
      else -> {
        val opened = fenceOpen.find(line)
        val raw = rawHtmlOpen.find(line)
        when {
          opened != null -> fence = opened.groupValues[1]
          raw != null -> rawTag = raw.groupValues[1].takeUnless { line.contains("</${raw.groupValues[1]}", ignoreCase = true) }
          afterBlank && htmlOpen.containsMatchIn(line) -> html = true
        }
      }
    }
    afterBlank = line.isBlank()
  }
  return fence != null || rawTag != null || html
}
