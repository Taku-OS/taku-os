@file:JvmName("LocalAppReplies")

package org.agentos.localapp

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
 * Kotlin port of the Agent UI's receipt rule (`src/model/localAppReply.ts`), the one copy the Home
 * island (taku-home) and the task broker's conversation list (`ThreadActivity`) compile. All three
 * run the shared cases in `src/model/localAppReply.cases.json`.
 */
enum class LocalAppKind(val tag: String, val prefix: String, val remindsOnIsland: Boolean) {
  Menu("taku-menu-app:", "taku-menu-app:org.agentos.localapp.menu.m", remindsOnIsland = false),
  // The figurine app kit asks the Assistant to remind the user on the island once the app is
  // packaged (tooling/app-kit/figurine-app/README.md); Home asks the Assistant about that reminder
  // (`figurine/island`) before it opens a card of its own for the reply.
  Figurine("taku-figurine-app:", "taku-figurine-app:org.agentos.localapp.figurine.f", remindsOnIsland = true),
}

data class LocalAppReceipt(val kind: LocalAppKind, val packageName: String)

/** A reply without its trailing receipt, and the app the receipt names once the reply is complete. */
data class LocalAppReply(val text: String, val localApp: LocalAppReceipt? = null)

private val hexId = Regex("[a-f0-9]{32}")
private val hexIdInProgress = Regex("[a-f0-9]{0,32}")

private fun receiptOf(line: String): LocalAppReceipt? = LocalAppKind.entries.firstNotNullOfOrNull { kind ->
  if (line.startsWith(kind.prefix) && hexId.matches(line.substring(kind.prefix.length)))
    LocalAppReceipt(kind, line.substring(kind.tag.length)) else null
}

/** A receipt, or the start of one, on a line nothing has followed yet: no newline, no space. */
private fun isReceiptInProgress(line: String) = line.isNotEmpty() && LocalAppKind.entries.any { kind ->
  kind.prefix.startsWith(line) || (line.startsWith(kind.prefix) && hexIdInProgress.matches(line.substring(kind.prefix.length)))
}

// JavaScript's String.prototype.trimEnd, which the Agent UI applies: unlike Kotlin's trimEnd it
// also removes U+FEFF and keeps the information separators U+001C to U+001F.
private fun Char.isJsWhitespace() = this in "\t\n\u000B\u000C\r  ﻿" ||
  Character.getType(this) == Character.SPACE_SEPARATOR.toInt()

private fun String.jsTrimEnd() = trimEnd { it.isJsWhitespace() }

private fun lastLineIsVerbatim(text: String) = verbatimAt(text, text.count { it == '\n' })

private class TrailingReceipt(val start: Int, val localApp: LocalAppReceipt)

/** A reply's complete trailing receipt and where it starts, unless its last line is not one. */
private fun trailingReceipt(text: String): TrailingReceipt? {
  val trimmed = text.jsTrimEnd()
  val start = trimmed.lastIndexOf('\n') + 1
  val localApp = receiptOf(trimmed.substring(start)) ?: return null
  return if (lastLineIsVerbatim(trimmed)) null else TrailingReceipt(start, localApp)
}

/**
 * [text] without its trailing app receipt. The receipt is the reply's last line on its own; one the
 * Agent quotes in a code or HTML block is shown as written. While the reply streams ([active]), a
 * complete receipt stays hidden until other text follows it, and an incomplete line stays hidden
 * only while it could still become one: a newline or space after it shows it as written. A reply
 * that ended hides only a complete receipt, and only a completed one ([interrupted] false) names
 * its app.
 */
fun localAppReply(text: String, active: Boolean, interrupted: Boolean): LocalAppReply {
  val receipt = trailingReceipt(text)
  if (active) {
    if (receipt != null) return LocalAppReply(text.substring(0, receipt.start))
    val lineStart = text.lastIndexOf('\n') + 1
    if (!isReceiptInProgress(text.substring(lineStart)) || lastLineIsVerbatim(text)) return LocalAppReply(text)
    return LocalAppReply(text.substring(0, lineStart))
  }
  if (receipt == null) return LocalAppReply(text)
  return LocalAppReply(text.substring(0, receipt.start).jsTrimEnd(), receipt.localApp.takeIf { !interrupted })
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
