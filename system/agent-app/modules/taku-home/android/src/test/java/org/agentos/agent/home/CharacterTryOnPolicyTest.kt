package org.agentos.agent.home

import org.agentos.agent.home.assistant.CharacterTryOnPhase
import org.agentos.agent.home.assistant.CharacterTryOnPolicy
import org.agentos.agent.home.assistant.CharacterTryOnState
import org.agentos.agent.home.assistant.OutfitSelection
import org.junit.Assert.*
import org.junit.Test
import org.taku.cosplay.api.CosplayContract

class CharacterTryOnPolicyTest {
  @Test fun onlyPendingScreenOutfitsUseTheCompactIsland() {
    val checking = CharacterTryOnState("screen", CharacterTryOnPhase.Checking, outfit = true)
    val loading = checking.copy(phase = CharacterTryOnPhase.Confirming)
    val review = loading.copy(selection = OutfitSelection(300, 400, 0, 0, 300, 400))
    assertTrue(checking.outfitPending)
    assertTrue(loading.outfitPending)
    assertFalse(review.outfitPending)
    assertEquals("Try this on?", review.title)
    assertTrue(review.copy(phase = CharacterTryOnPhase.Starting).outfitPending)
    assertFalse(loading.copy(phase = CharacterTryOnPhase.Failed).outfitPending)
    assertFalse(checking.copy(outfit = false).outfitPending)
  }

  @Test fun realSystemInvocationsCanOfferAReference() {
    assertTrue(CharacterTryOnPolicy.acceptsEntry("nav_handle_long_press", "gesture_123", emptySet(), true))
    assertTrue(CharacterTryOnPolicy.acceptsEntry("nav_handle_double_tap", "", emptySet(), true))
    assertTrue(CharacterTryOnPolicy.acceptsEntry(null, "", emptySet(), true))
    assertFalse(CharacterTryOnPolicy.acceptsEntry("nav_handle_long_press", "gesture_123", emptySet(), false))
    for (key in listOf("page", "conversationId", "jevTestToken", "manualScreen", "nativeControlsOnly")) {
      assertFalse(key, CharacterTryOnPolicy.acceptsEntry("nav_handle_long_press", "gesture_123", setOf(key), true))
    }
  }

  @Test fun packageAdmissionAcceptsNonSensitiveAppsAndBlocksSensitiveOnes() {
    assertEquals("com.zhiliaoapp.musically", CharacterTryOnPolicy.source("com.zhiliaoapp.musically/.MainActivity"))
    assertEquals("com.ss.android.ugc.trill", CharacterTryOnPolicy.source("com.ss.android.ugc.trill"))
    assertEquals("com.google.android.youtube", CharacterTryOnPolicy.source("com.google.android.youtube/.HomeActivity"))
    assertEquals("tv.danmaku.bili", CharacterTryOnPolicy.source("tv.danmaku.bili/.MainActivityV2"))
    assertEquals("com.android.chrome", CharacterTryOnPolicy.source("com.android.chrome/.Main"))
    assertEquals("com.instagram.android", CharacterTryOnPolicy.source("com.instagram.android/.activity.MainTabActivity"))
    assertNull(CharacterTryOnPolicy.source("org.agentos.agent/.home.HomeActivity"))
    assertNull(CharacterTryOnPolicy.source("org.agentos.assistant/.MainActivity"))
    assertNull(CharacterTryOnPolicy.source("org.taku.tryon/.realtime.TryOnActivity"))
    assertNull(CharacterTryOnPolicy.source("com.android.systemui/.Keyguard"))
    assertNull(CharacterTryOnPolicy.source("com.android.settings/.Settings"))
    assertNull(CharacterTryOnPolicy.source("com.example.wallet/.PayActivity"))
    assertNull(CharacterTryOnPolicy.source("com.bitwarden.android/.MainActivity"))
    assertNull(CharacterTryOnPolicy.source("com.my.bank/.TransferActivity"))
    assertNull(CharacterTryOnPolicy.source("not-a-package"))
    assertNull(CharacterTryOnPolicy.source(null))
  }

  @Test fun labelSanitizationBoundsAndCleansText() {
    assertEquals("Doctor Strange", CharacterTryOnPolicy.sanitizeLabel("  Doctor\nStrange\t "))
    assertEquals("奇异博士", CharacterTryOnPolicy.sanitizeLabel("奇异博士"))
    assertEquals(48, CharacterTryOnPolicy.sanitizeLabel("a".repeat(80))?.length)
    assertNull(CharacterTryOnPolicy.sanitizeLabel("   \n\t "))
    assertNull(CharacterTryOnPolicy.sanitizeLabel(null))
  }

  @Test fun pointingCommandsAcceptEnglishAndChineseAliases() {
    for (text in listOf("Turn me into this character.", "Change me to this character.",
      "CHARACTER CHANGE ME TO THIS CHARACTER", "Change me to this character character.",
      "帮我换成这个角色。", "  帮我变成屏幕里的角色！ ")) {
      assertTrue(text, CharacterTryOnPolicy.matchesCommand(text, "com.zhiliaoapp.musically", "gesture_123", "gesture_123"))
    }
    assertTrue(CharacterTryOnPolicy.matchesCommand(
      "Make me this character", "com.ss.android.ugc.trill", "gesture_123", "gesture_123"))
  }

  @Test fun clothingRequestsAlwaysPassThroughToTheAgentEvenOnTikTok() {
    for (text in listOf(
      "我想要换成这个衣服", "试试这件外套", "帮我看看这件穿我身上怎么样", "帮我试穿这件西装",
      "帮我试穿这件", "请帮我换上这件", "我想试试她的外套", "帮我是穿着件", "别帮我试穿这件",
      "Try on this outfit", "HELP ME PUT ON THIS OUTFIT OF HIS!", "Put on her outfit", "try on this one",
    )) {
      assertFalse(text, CharacterTryOnPolicy.isPointingCommand(text))
      for (source in listOf("com.android.gallery3d", "com.instagram.android", "com.zhiliaoapp.musically")) {
        assertFalse(text, CharacterTryOnPolicy.matchesCommand(text, source, "current", "current"))
      }
    }
  }

  @Test fun pointingCommandsRequireTheMatchingTikTokSystemInput() {
    val command = "Turn me into this character"
    assertFalse(CharacterTryOnPolicy.matchesCommand(command, "com.google.android.youtube", "gesture_123", "gesture_123"))
    assertFalse(CharacterTryOnPolicy.matchesCommand(command, "com.zhiliaoapp.musically", "gesture_123", null))
    assertFalse(CharacterTryOnPolicy.matchesCommand(command, "com.zhiliaoapp.musically", "gesture_123", "new_gesture"))
    assertFalse(CharacterTryOnPolicy.matchesCommand(command, "com.zhiliaoapp.musically", "", ""))
    for (text in listOf("Describe this character", "Tell me how to make this outfit", "Turn me into this character later",
      "Character change me to this character character", "Don't change me to this character")) {
      assertFalse(text, CharacterTryOnPolicy.matchesCommand(text, "com.zhiliaoapp.musically", "gesture_123", "gesture_123"))
    }
  }

  @Test fun selectionIsInsideTheDisplayedImageAndLargeEnough() {
    val frame = OutfitSelection(864, 1920, 0, 524, 864, 1396)
    assertTrue(frame.valid())
    assertTrue(frame.copy(right = 128, bottom = 652).valid())
    assertFalse(frame.copy(right = 127).valid())
    assertFalse(frame.copy(left = -1).valid())
    assertFalse(frame.copy(top = Int.MAX_VALUE).valid())
    assertFalse(frame.copy(bottom = 1921).valid())
    assertFalse(frame.copy(width = 1921).valid())
  }

  @Test fun referencesCannotPrecedeInvocationOrOutliveEitherDeadline() {
    assertTrue(CharacterTryOnPolicy.fresh(1_000, 1_100, 1_200))
    assertTrue(CharacterTryOnPolicy.fresh(1_000, 1_100, 999 + CosplayContract.MAX_INVOCATION_AGE_MS))
    assertFalse(CharacterTryOnPolicy.fresh(1_000, 1_100, 1_000 + CosplayContract.MAX_INVOCATION_AGE_MS))
    assertFalse(CharacterTryOnPolicy.fresh(1_000, 1_000, 1_000 + CosplayContract.MAX_CAPTURE_AGE_MS))
    assertFalse(CharacterTryOnPolicy.fresh(1_000, 999, 1_200))
    assertFalse(CharacterTryOnPolicy.fresh(1_000, 1_100, 1_099))
    assertFalse(CharacterTryOnPolicy.fresh(-1, 1_100, 1_200))
    assertFalse(CharacterTryOnPolicy.fresh(1_000, 1_100, 1_001 + CosplayContract.MAX_INVOCATION_AGE_MS))
  }

  @Test fun ticketsAreOpaqueAndBoundedByTheirSharedLease() {
    val ticket = "a".repeat(32)
    assertTrue(CharacterTryOnPolicy.ticketValid(ticket, 2_000, 1_000))
    assertTrue(CharacterTryOnPolicy.ticketValid(ticket, 1_000 + CosplayContract.TICKET_TTL_MS, 1_000))
    assertFalse(CharacterTryOnPolicy.ticketValid(ticket, 1_000, 1_000))
    assertFalse(CharacterTryOnPolicy.ticketValid(ticket, 1_001 + CosplayContract.TICKET_TTL_MS, 1_000))
    assertFalse(CharacterTryOnPolicy.ticketValid("../$ticket", 2_000, 1_000))
  }

  @Test fun binaryPayloadCannotExceedTheSharedBinderBudget() {
    fun jpeg(size: Int) = ByteArray(size).apply { this[0] = 0xff.toByte(); this[1] = 0xd8.toByte(); this[size - 2] = 0xff.toByte(); this[size - 1] = 0xd9.toByte() }
    assertTrue(CharacterTryOnPolicy.boundedJpeg(jpeg(CosplayContract.MAX_JPEG_BYTES)))
    assertFalse(CharacterTryOnPolicy.boundedJpeg(jpeg(CosplayContract.MAX_JPEG_BYTES + 1)))
    assertFalse(CharacterTryOnPolicy.boundedJpeg(byteArrayOf()))
    assertFalse(CharacterTryOnPolicy.boundedJpeg(byteArrayOf(0, 0, 0, 0)))
  }
}
