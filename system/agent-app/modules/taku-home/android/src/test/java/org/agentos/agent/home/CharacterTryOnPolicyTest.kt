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

  @Test fun samePolicyForAllReferenceModes() {
    for (pkg in listOf("com.android.gallery3d", "com.amazon.mShop.android.shopping", "com.google.android.youtube")) {
      assertEquals(pkg, CharacterTryOnPolicy.source("$pkg/.Activity"))
    }
    for (pkg in listOf("com.example.payment", "com.google.android.apps.walletnfcrel", "com.google.android.apps.authenticator2")) {
      assertNull(CharacterTryOnPolicy.source(pkg))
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
