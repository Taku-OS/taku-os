package org.agentos.agent.home.panels

import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.agentos.agent.home.R
import org.agentos.agent.home.assistant.GatewayException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

private const val VIEW = """{"presentationRef":"%s","projectId":"taku.test","projectRevision":3,"artifactKey":"key","fallbackText":"Words."}"""

internal fun matterSnapshot(
  revision: Long = 1, presentation: String = """{"kind":"card","request":{"key":"card-1","title":"Rain","summary":"Rain today."}}""", meta: String = "{}",
) = JSONObject("""{"schema":"taku.matter/1","matterId":"m1","revision":$revision,"presentation":$presentation,"meta":$meta}""")

class PanelReaderTest {
  private val calls = mutableListOf<String>()
  private val pauses = mutableListOf<Long>()
  private var version = PanelDirectoryPages.CONTRACT
  private var panel: () -> JSONObject = { record() }
  private var views = mapOf<String, String>()
  private var snapshot: () -> JSONObject = { matterSnapshot() }

  private val reader = PanelReader(
    directory = { method, _ ->
      calls += method
      if (method == "panels/describe") JSONObject().put("version", version) else panel()
    },
    gateway = { action, params ->
      calls += action
      if (action == "readMatter") JSONObject().put("snapshot", snapshot())
      else views[params.getString("presentationRef")]?.let(::JSONObject) ?: throw PanelReadException("VIEW_NOT_FOUND", null)
    },
    pause = { pauses += it },
  )

  private fun record(matterId: String = "m1") = JSONObject("""{
    "panel":{"panelId":"p1","matterId":"$matterId","title":"Weather"},"sourceState":{"state":"current"},"capabilities":{"canContinue":true}}""")
  private fun view(ref: String) = ref to VIEW.format(ref)
  private fun update(revision: Long, text: String) = PanelMatter.parse(
    matterSnapshot(revision, """{"kind":"card","request":{"key":"card-1","title":"Rain","summary":"$text"}}"""), "m1")!!
  private fun ready() = reader.read("p1") as PanelContent.Ready
  private fun matter() = (ready().body as PanelBody.Matter).matter

  @Test fun anotherPanelContractFailsBeforeThePanelIsRead() {
    version = "taku.panel/0"
    assertEquals(PanelContent.Failed(PanelDirectoryPages.UPDATE_REQUIRED), reader.read("p1"))
    assertEquals(listOf("panels/describe"), calls)
  }

  @Test fun theContractIsCheckedOnceForAPage() {
    reader.read("p1")
    reader.read("p1")
    assertEquals(1, calls.count { it == "panels/describe" })
  }

  @Test fun aRemovedPanelIsMissingAndAnyOtherErrorIsAFailure() {
    panel = { throw PanelReadException("PANEL_NOT_FOUND", null) }
    assertSame(PanelContent.Missing, reader.read("p1"))
    panel = { throw PanelReadException("INTERNAL", null) }
    assertEquals(PanelContent.Failed("INTERNAL"), reader.read("p1"))
    panel = { JSONObject("{}") }
    assertEquals(PanelContent.Failed("INVALID_PANEL"), reader.read("p1"))
  }

  @Test fun aPanelWithItsOwnProjectNeedsNoMatter() {
    views = mapOf(view("panel:p1"))
    val body = ready().body as PanelBody.Project
    assertEquals("panel:p1", body.project.presentationRef)
    assertEquals(3, body.project.projectRevision)
    assertEquals("Words.", body.fallbackText)
    assertTrue("readMatter" !in calls)
  }

  @Test fun anNshPanelWhoseProjectCannotBeReadIsUnavailableButKeepsItsRecord() {
    panel = { record("nsh:taku.test") }
    val content = ready()
    assertSame(PanelBody.Unavailable, content.body)
    assertEquals("Weather", content.detail.title)
    assertTrue("readMatter" !in calls)
  }

  @Test fun aPinnedChatCardShowsItsMatterAndTheProjectCompiledForItsCard() {
    assertEquals("Rain today.", matter().text)
    assertNull(matter().project)
    views = mapOf(view("panel:card-1"))
    assertEquals("panel:card-1", matter().project?.presentationRef)
  }

  @Test fun aSnapshotOfAnotherMatterIsNotShown() {
    snapshot = { matterSnapshot().put("matterId", "m2") }
    assertSame(PanelBody.Unavailable, ready().body)
  }

  @Test fun aBusyGatewayIsAskedAgainAndThenReported() {
    var refusals = 2
    snapshot = { if (refusals-- > 0) throw PanelReadException("BUSY", null) else matterSnapshot() }
    assertEquals("Rain today.", matter().text)
    assertEquals(listOf(150L, 300L), pauses)
    snapshot = { throw PanelReadException("BUSY", null) }
    assertEquals(PanelContent.Failed("BUSY"), reader.read("p1"))
  }

  @Test fun aReplyReportsHowFarItGot() {
    fun phase(name: String) = PanelMatter.parse(matterSnapshot(presentation =
      """{"kind":"primary","reply":{"readableText":"So far.","lifecycle":{"phase":"$name"},"card":{"request":{"key":"k","title":"T"}}}}"""), "m1")!!
    assertEquals(PanelMatter.Phase.UPDATING, phase("streaming").phase)
    assertEquals(PanelMatter.Phase.INTERRUPTED, phase("interrupted").phase)
    assertEquals(PanelMatter.Phase.FAILED, phase("failed").phase)
    assertEquals(PanelMatter.Phase.SETTLED, phase("final").phase)
    assertEquals("So far.", phase("final").text)
  }

  @Test fun anOlderSnapshotNeverReplacesANewerOneAndTheCompiledProjectStays() {
    views = mapOf(view("panel:card-1"))
    snapshot = { matterSnapshot(revision = 5) }
    val shown = matter()
    assertEquals(shown, shown.merged(update(4, "Dry now.")))
    val next = shown.merged(update(6, "Dry now."))!!
    assertEquals("Dry now.", next.text)
    assertEquals(shown.project, next.project)
  }

  @Test fun aSlowReadOfThePanelDoesNotPutAnOlderSnapshotBack() = runBlocking {
    val page = PanelPageState()
    snapshot = { matterSnapshot(revision = 5) }
    page.reread { reader.read("p1") }
    page.reread {
      val slow = reader.read("p1") as PanelContent.Ready
      page.update(update(6, "Dry now."))
      slow.copy(detail = slow.detail.copy(title = "Renamed", canContinue = false))
    }
    val shown = page.content as PanelContent.Ready
    assertEquals(6, shown.matter!!.revision)
    assertEquals("Dry now.", shown.matter!!.text)
    assertEquals("the directory's record is still the new one", "Renamed", shown.detail.title)
    assertTrue(!shown.detail.canContinue)
  }

  @Test fun aReadBringsTheProjectCompiledSinceEvenWithAnOlderSnapshot() = runBlocking {
    val page = PanelPageState()
    page.reread { reader.read("p1") }
    page.update(update(6, "Dry now."))
    assertNull(page.content.matter!!.project)
    views = mapOf(view("panel:card-1"))
    page.reread { reader.read("p1") }
    assertEquals(6, page.content.matter!!.revision)
    assertEquals("panel:card-1", page.content.matter!!.project?.presentationRef)
  }

  @Test fun anotherMatterStartsAgainFromItsOwnRevision() = runBlocking {
    val page = PanelPageState()
    snapshot = { matterSnapshot(revision = 9) }
    page.reread { reader.read("p1") }
    panel = { record("m2") }
    snapshot = { matterSnapshot(revision = 1).put("matterId", "m2") }
    page.reread { reader.read("p1") }
    assertEquals("m2" to 1L, page.content.matter!!.let { it.matterId to it.revision })
    page.update(update(10, "Of the matter before."))
    assertEquals(1, page.content.matter!!.revision)
  }

  @Test fun aBrokenResultStreamIsAFailureAndNotACrash() {
    snapshot = { throw IOException("EPIPE") }
    assertEquals(PanelContent.Failed("GATEWAY_UNAVAILABLE"), reader.read("p1"))
    snapshot = { JSONObject("{\"cut") }
    assertEquals(PanelContent.Failed("INVALID_RESPONSE"), reader.read("p1"))
    snapshot = { throw GatewayException("RESULT_EXPIRED", "gone") }
    assertEquals(PanelContent.Failed("RESULT_EXPIRED"), reader.read("p1"))
  }

  @Test fun updatesAreParsedOffTheThreadThatShowsThemAndHeartbeatsHideNone() = runBlocking {
    val collector = Thread.currentThread()
    var parsedOn: Thread? = null
    fun line(revision: Long) = JSONObject().put("snapshot", matterSnapshot(revision)).toString()
    val batches = flow {
      parsedOn = Thread.currentThread()
      emit(line(1) + "\n" + line(2))
      emit("""{"method":"matter/heartbeat"}""")
      emit("")
    }
    val shown = matterUpdates(batches, "m1").onEach { assertSame(collector, Thread.currentThread()) }.toList()
    assertEquals(2, shown.last().revision)
    assertNotSame(collector, parsedOn)
  }

  @Test fun aSourceIsOnlyMentionedWhenItIsNotCurrent() {
    fun notice(source: String) = PanelMatter.parse(matterSnapshot(meta = """{"sources":{"s":$source}}"""), "m1")!!.sources.single().notice(now = 1_000)
    assertNull(notice("""{"state":"available","validUntil":2000}"""))
    assertEquals(R.string.panel_source_stale, notice("""{"state":"available","validUntil":999}"""))
    assertEquals(R.string.panel_source_limited, notice("""{"state":"available","coverageComplete":false}"""))
    assertEquals(R.string.panel_source_no_network, notice("""{"state":"error","code":"NETWORK_UNAVAILABLE"}"""))
    assertEquals(R.string.panel_source_denied, notice("""{"state":"denied"}"""))
    assertNull(notice("""{"state":"error","provenance":{"kind":"audio-session"}}"""))
  }

  @Test fun onlyARefusedEditCountsAsRejected() {
    fun rejected(outcome: String) = PanelDetail.parse(record().put("updateReceipt", JSONObject().put("outcome", outcome))).updateRejected
    assertTrue(rejected("rejected"))
    assertTrue(!rejected("pending") && !rejected("published") && !PanelDetail.parse(record()).updateRejected)
  }
}
