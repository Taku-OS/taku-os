package org.agentos.agent.shared.nsh

import android.content.Context
import org.agentos.agent.shared.nsh.NshReceipts.Event
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Bundle

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class NshReceiptsTest {
  class Gateway : ContentProvider() {
    val taken = mutableListOf<String>()
    var answer: (JSONObject) -> String? = { "applied" }
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
      val receipt = JSONObject(arg!!)
      val state = answer(receipt)
      if (state != null) taken += "${receipt.getString("outcome")} ${receipt.getString("buildId")} ${receipt.getString("publication")} $state"
      return Bundle().apply { if (state != null) putString("result", """{"ok":true,"result":{"state":"$state","project":null}}""") }
    }
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?) = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
  }

  private val gateway = Robolectric.setupContentProvider(Gateway::class.java, "org.agentos.assistant.agent-gateway")
  private val app = RuntimeEnvironment.getApplication()
  private val store = app.getSharedPreferences("receipts", Context.MODE_PRIVATE)
  private val due = ArrayDeque<Pair<Long, Runnable>>()
  private fun start() = NshReceipts(store, NshProjectReports(app.contentResolver), { delay, work -> due += delay to work })
  private fun run() { while (true) due.remove(due.firstOrNull { it.first == 0L }?.also { it.second.run() } ?: return) }
  private val card = NshProject("feed:a", "key", "p", 1L, buildId = "bld-1", publication = "e:1")

  @Test fun eachEventArrivesOnItsOwnAndInOrderAfterAnOutage() {
    gateway.answer = { null }
    var receipts = start()
    receipts.send(Event.ADOPTED, card)
    receipts.send(Event.DRAWN, card)
    receipts.send(Event.DRAWN, card)
    receipts.send(Event.ADOPTED, card.copy(publication = "e:2"))
    run()
    assertTrue(gateway.taken.isEmpty())
    assertEquals("tried again later", 2_000L, due.last().first)
    gateway.answer = { "applied" }
    due.clear()
    receipts = start()
    receipts.flush()
    run()
    assertEquals(listOf("adopted bld-1 e:1 applied", "drawn bld-1 e:1 applied", "adopted bld-1 e:2 applied"), gateway.taken)
    assertTrue(due.isEmpty())
    receipts.send(Event.DRAWN, card)
    run()
    assertEquals("known already", 3, gateway.taken.size)
  }

  @Test fun aReceiptThatCameTooSoonHoldsBackOnlyItsOwnCard() {
    gateway.answer = { if (it.getString("presentationRef") == "feed:a") "retry" else "applied" }
    val receipts = start()
    receipts.send(Event.DRAWN, card)
    receipts.send(Event.REFUSED, card)
    receipts.send(Event.DRAWN, card.copy(presentationRef = "feed:b", buildId = "bld-2"))
    due.last().second.run()
    assertEquals(listOf("drawn bld-1 e:1 retry", "drawn bld-2 e:1 applied"), gateway.taken)
    gateway.taken.clear()
    gateway.answer = { "applied" }
    due.last().second.run()
    assertEquals(listOf("drawn bld-1 e:1 applied", "refused bld-1 e:1 applied"), gateway.taken)
  }

  @Test fun silenceIsNotTheSameAsHavingNoEarlierVersion() {
    val answers = mutableListOf<String>()
    gateway.answer = { null }
    val receipts = start()
    receipts.observe { event, _, answer -> answers += "$event stable=${answer.stable}" }
    receipts.send(Event.REFUSED, card, "RUNTIME_ERROR") { answers += "view $it" }
    run()
    assertEquals(listOf("view null"), answers)
    gateway.answer = { "applied" }
    receipts.flush()
    run()
    assertEquals(listOf("view null", "REFUSED stable=null"), answers)
  }
}
