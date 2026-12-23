package org.agentos.agent.home

import androidx.compose.ui.unit.dp
import java.io.File
import org.agentos.agent.home.feed.FeedState
import org.agentos.agent.home.onboarding.GooglePhase
import org.agentos.agent.home.onboarding.GoogleSignIn
import org.agentos.agent.home.ui.FeedEntrances
import org.agentos.agent.home.ui.feedHeaderTop
import org.agentos.agent.home.ui.onboarding.StarGrid
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class FirstRunMotionTest {
  @Test fun measuredPanelBottomSetsFeedClearanceAtAnyFontSize() {
    assertEquals(64.dp, feedHeaderTop(24.dp))
    assertEquals(64.dp, feedHeaderTop(52.dp))
    assertEquals(92.dp, feedHeaderTop(80.dp))
    assertEquals(152.dp, feedHeaderTop(140.dp, panelBottom = 128.dp))
    // The panel height can grow with text scaling, and shrinks/grows as Next and Back replace it.
    for (panelBottom in listOf(184.dp, 140.dp, 184.dp, 352.dp, 264.dp, 352.dp)) {
      assertEquals(panelBottom, feedHeaderTop(52.dp, panelBottom))
    }
  }

  @Test fun feedSnapshotOnlyInvitesOnSuccessfulEmptyResult() {
    val empty = FeedState(endReached = true)
    val welcome = requireNotNull(empty.emptyState).toJson()
    assertEquals("Your day, in one place", welcome.getString("title"))
    assertEquals("Ask Taku", welcome.getJSONObject("action").getString("label"))
    assertNull(empty.copy(loading = true).emptyState)
    assertNull(empty.copy(error = "offline").emptyState)
    assertNull(empty.copy(endReached = false).emptyState)
  }

  @Test fun everyStarPointMatchesTheWizardAsset() {
    val glyphs = JSONArray(File("../../../../setup-wizard/res/raw/setup_dots.json").readText())
    val star = (0 until glyphs.length()).map(glyphs::getJSONObject).single { it.getString("id") == "star" }
    val points = star.getJSONArray("points")
    val delays = star.getJSONArray("delay")
    val scale = 64.0 / star.getInt("size")
    assertEquals(2.0, scale * star.getDouble("radius"), 1e-6)
    assertEquals(57, StarGrid.points.size)
    assertEquals(points.length(), StarGrid.points.size)
    for ((i, point) in StarGrid.points.withIndex()) {
      assertEquals(points.getJSONArray(i).getDouble(0) * scale, point.x.toDouble(), 1e-6)
      assertEquals(points.getJSONArray(i).getDouble(1) * scale, point.y.toDouble(), 1e-6)
      assertEquals(delays.getInt(i), point.delay)
      assertEquals(0f, point.fraction(point.delay.toFloat()), 0f)
      assertEquals(.5f, point.fraction(point.delay + 425f), 0f)
      assertEquals(1f, point.fraction(point.delay + 850f), 0f)
    }
    assertEquals(1102, StarGrid.duration)
    assertTrue(StarGrid.points.all { it.fraction(1102f) == 1f })
    assertTrue(StarGrid.points.any { it.fraction(1101f) < 1f })
  }

  @Test fun prefetchAndCardChangesNeverReplayAnEntrance() {
    val run = FeedEntrances()
    assertFalse(run.shouldPlay(true, 0))
    assertFalse(run.shouldPlay(false, FeedEntrances.CONTENT))
    for (kind in listOf(FeedEntrances.EMPTY, FeedEntrances.CONTENT)) {
      assertTrue(run.shouldPlay(true, kind))
      run.shown(kind)
      assertFalse(run.shouldPlay(true, kind))
      assertFalse(FeedEntrances(run.seen).shouldPlay(true, kind))
    }
  }

  @Test fun staleGoogleReplyCannotCompleteAnotherPage() {
    val old = { Unit }
    val current = { Unit }
    GoogleSignIn.attach(old)
    GoogleSignIn.detach(old)
    GoogleSignIn.attach(current, pending = true)
    try {
      GoogleSignIn.result(old, GooglePhase.CONNECTED)
      GoogleSignIn.detach(old)
      assertEquals(GooglePhase.CONNECTING, GoogleSignIn.status.value)
      GoogleSignIn.result(current, GooglePhase.CONNECTED)
      GoogleSignIn.result(current, GooglePhase.FAILED)
      assertEquals(GooglePhase.CONNECTED, GoogleSignIn.status.value)
    } finally {
      GoogleSignIn.detach(current)
    }
  }
}
