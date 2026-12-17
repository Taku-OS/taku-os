package org.agentos.agent.home

import org.agentos.agent.home.assistant.LocalAppKind
import org.agentos.agent.home.assistant.LocalAppReceipt
import org.agentos.agent.home.assistant.LocalAppReply
import org.agentos.agent.home.assistant.localAppReply
import org.junit.Assert.assertEquals
import org.junit.Test

/** The same cases as the Agent UI's `src/model/localAppReply.test.mjs`. */
class LocalAppReplyTest {
  private val id = "0123456789abcdef".repeat(2)
  private val menu = "org.agentos.localapp.menu.m$id"
  private val figurine = "org.agentos.localapp.figurine.f$id"

  @Test fun eachAppKitReceiptNamesItsOwnKindOfApp() {
    assertEquals(LocalAppReply("Your menu is ready.", LocalAppReceipt(LocalAppKind.Menu, menu)),
      localAppReply("Your menu is ready.\n\ntaku-menu-app:$menu", false, false))
    assertEquals(LocalAppReply("Your figurine is ready.", LocalAppReceipt(LocalAppKind.Figurine, figurine)),
      localAppReply("Your figurine is ready.\ntaku-figurine-app:$figurine\n", false, false))
    assertEquals(LocalAppReply("", LocalAppReceipt(LocalAppKind.Figurine, figurine)),
      localAppReply("taku-figurine-app:$figurine", false, false))
  }

  @Test fun aReceiptOnTheLastLineFollowsAListQuoteOrHeadingWithoutJoiningIt() {
    for ((kind, packageName) in listOf(LocalAppKind.Menu to menu, LocalAppKind.Figurine to figurine)) {
      for (body in listOf("- Built.\n- Ready.", "1. Ready.", "> Ready.", "## Ready", "Done.\n\n```sh\nbuild\n```")) {
        assertEquals(body, LocalAppReply(body, LocalAppReceipt(kind, packageName)),
          localAppReply("$body\n${kind.tag}$packageName", false, false))
      }
    }
  }

  @Test fun aReceiptInsideACodeOrHtmlBlockIsShownAsWrittenEvenWhileStreaming() {
    val receipt = "taku-figurine-app:$figurine"
    for (text in listOf("```\n$receipt", "Built:\n\n~~~text\n$receipt\n", "<pre>\n$receipt")) {
      assertEquals(text, LocalAppReply(text), localAppReply(text, false, false))
      assertEquals(text, LocalAppReply(text), localAppReply(text, true, false))
    }
  }

  @Test fun aReceiptWhoseTagAndPackageDisagreeOrThatIsNotTheLastLineIsPlainText() {
    for (text in listOf("taku-menu-app:$figurine", "taku-figurine-app:$menu", "taku-figurine-app:${figurine}0",
      "taku-figurine-app:${figurine.uppercase()}", "taku-figurine-app:$figurine\nMore text", "See taku-figurine-app:$figurine",
      "```text\ntaku-figurine-app:$figurine\n```", "taku-figurine-app:org.agentos.localapp.figurine.fxyz")) {
      assertEquals(text, LocalAppReply(text), localAppReply(text, false, false))
    }
  }

  @Test fun aPartialReceiptIsHiddenWhileStreamingAndAfterAnInterruptionAndNeverNamesAnApp() {
    for (receipt in listOf("taku-menu-app:$menu", "taku-figurine-app:$figurine")) {
      for (length in 1..receipt.length) {
        assertEquals(LocalAppReply("Ready."), localAppReply("Ready.\n${receipt.take(length)}", true, false))
        assertEquals("interrupted at $length", LocalAppReply("Ready."), localAppReply("Ready.\n${receipt.take(length)}", false, true))
      }
    }
    assertEquals(LocalAppReply("Ready.\ntaku-"), localAppReply("Ready.\ntaku-", false, false))
  }
}
