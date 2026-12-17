package org.agentos.agent.home.assistant

import org.commonmark.node.AbstractVisitor
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Node
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser

/**
 * An app kit build prints `<tag><package>`, the package in the local app installer's reserved
 * namespace with a 32-digit hexadecimal ID, and the Agent ends its reply with that line. The chat
 * turns it into the app's card; no other surface shows it as text.
 *
 * Kotlin port of the Agent UI's receipt rule (`src/model/localAppReply.ts`). Both run the shared
 * cases in `src/model/localAppReply.cases.json`.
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

// JavaScript's String.prototype.trimEnd, which the Agent UI applies: unlike Kotlin's trimEnd it
// also removes U+FEFF and keeps the information separators U+001C to U+001F.
private fun Char.isJsWhitespace() = this in "\t\n\u000B\u000C\r  ﻿" ||
  Character.getType(this) == Character.SPACE_SEPARATOR.toInt()

private fun String.jsTrimEnd() = trimEnd { it.isJsWhitespace() }

/**
 * [text] without its trailing app receipt. The receipt is the reply's last line on its own; one the
 * Agent quotes in a code or HTML block is shown as written. While the reply streams ([active]), and
 * after it ended other than completed ([interrupted]), a partial receipt line is hidden too, so what
 * was hidden while streaming never reappears as text; only a completed reply names its app.
 */
fun localAppReply(text: String, active: Boolean, interrupted: Boolean): LocalAppReply {
  val trimmed = text.jsTrimEnd()
  val lastLineStart = trimmed.lastIndexOf('\n') + 1
  val lastLine = trimmed.substring(lastLineStart)
  val localApp = receiptOf(lastLine)
  val partial = (active || interrupted) && isPartialReceipt(lastLine)
  if (localApp == null && !partial) return LocalAppReply(text)
  if (verbatimAt(trimmed, trimmed.count { it == '\n' })) return LocalAppReply(text)
  val body = text.substring(0, lastLineStart)
  if (active) return LocalAppReply(body)
  return LocalAppReply(body.jsTrimEnd(), localApp.takeIf { !interrupted })
}

private val markdown = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES).build()

/** Whether the 0-based [line] of [text] lies in a code block or HTML, as CommonMark parses it. */
private fun verbatimAt(text: String, line: Int): Boolean {
  var verbatim = false
  markdown.parse(text).accept(object : AbstractVisitor() {
    private fun check(node: Node) {
      if (node.sourceSpans.any { it.lineIndex == line }) verbatim = true
    }
    override fun visit(node: FencedCodeBlock) = check(node)
    override fun visit(node: IndentedCodeBlock) = check(node)
    override fun visit(node: HtmlBlock) = check(node)
    override fun visit(node: HtmlInline) = check(node)
  })
  return verbatim
}
