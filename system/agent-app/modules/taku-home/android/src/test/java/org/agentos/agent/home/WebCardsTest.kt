package org.agentos.agent.home

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.agentos.agent.home.cards.CardModel
import org.agentos.agent.home.cards.WebAuthor
import org.agentos.agent.home.feed.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Real FeedStore. Substitute only the gateway, preview and network calls. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class WebCardsTest {
  private lateinit var store: FeedStore
  private lateinit var web: WebCards
  private val doc = """{"format":"taku-web-1","title":"Count","initial":{"n":0},
    "actions":{"add":{"label":"Add","capability":"script"}},"needs":{},"unmet":[],
    "html":"<button name=add>Add</button>","css":"button{height:50px}"}"""
  private val logic = """{"script":"export default function attach(taku){taku.actions.on('add',()=>{})}","unmet":[]}"""

  @Before fun start() {
    val context = RuntimeEnvironment.getApplication()
    store = FeedStore(context)
    web = FeedRepository(context,emptyList(),reviewDocument = {
      if (it.optString("script") == "broken") throw FeedException("INVALID_CARD","操作没有连接")
      if (it.optString("html") == "bad") throw FeedException("INVALID_CARD","内容超出卡片宽度")
      if (it.optString("html") == "tall" && it.optString("size") == "medium") throw FeedException("CARD_OVERFLOW","内容超出 medium 卡片高度")
      JSONObject().put("layout",it.getString("css")).put("targets",JSONArray()).put("reused",it.has("reuseTargets"))
    },loadSources = { JSONArray() }).web
    mode(true)
  }

  private fun mode(enabled: Boolean) = web.call("feed/webMode",JSONObject().put("enabled",enabled))
  @After fun end() { store.close() }

  @Test fun firstAdmittedLayoutCancelsTheOtherAndPublishesOnce() = runTest {
    val started = CompletableDeferred<Unit>()
    val cancelled = CompletableDeferred<Unit>()
    val slow = CardModel { _,_ ->
      started.complete(Unit)
      try { kotlinx.coroutines.awaitCancellation() } finally { cancelled.complete(Unit) }
    }
    val fast = CardModel { _,_ -> started.await(); doc }
    val author = WebAuthor(web,{slow},{listOf(CardModel { _,_ -> logic })},backgroundScope,
      { listOf("slow" to slow,"fast" to fast) }) { _,_ -> }
    val id = author.request("counter",null,CardPlacement.PAGE).getString("id")
    testScheduler.runCurrent()
    assertTrue(cancelled.isCompleted)
    val row = web.call("feed/get",JSONObject().put("id",id))
    assertEquals("fast",row.getJSONObject("request").getString("winner"))
    assertFalse(row.getBoolean("canUndo"))
  }

  @Test fun aPartialLayoutWaitsForACompleteOneAndStandsWhenThereIsNone() = runTest {
    val partial = JSONObject(doc).put("actions",JSONObject()).put("title","Partial")
      .put("unmet",JSONArray().put(JSONObject().put("request","x").put("reason","y"))).toString()
    val whole = JSONObject(doc).put("actions",JSONObject()).put("title","Whole").toString()
    for ((second,expected) in listOf(whole to "Whole","{" to "Partial")) {
      val author = WebAuthor(web,{ CardModel { _,_ -> partial } },{ emptyList() },backgroundScope,
        { listOf("a" to CardModel { _,_ -> partial },"b" to CardModel { _,_ -> kotlinx.coroutines.delay(500); second }) }) { _,_ -> }
      val id = author.request("list",null,CardPlacement.FEED).getString("id")
      testScheduler.advanceTimeBy(1000)
      testScheduler.runCurrent()
      assertEquals(expected,web.get(id)!!.getJSONObject("card").getString("title"))
    }
  }

  @Test fun aTileTooSmallForItsContentIsPublishedLargeWithoutAnotherModelCall() = runTest {
    var calls = 0
    val layout = JSONObject(doc).put("html","tall").put("size","medium").put("actions",JSONObject()).apply { remove("unmet") }
    val reply = JSONObject().put("type","json_object").put("value",layout).toString()
    val author = WebAuthor(web,{ CardModel { _,_ -> calls++; reply } },{ emptyList() },backgroundScope) { _,_ -> }
    val id = author.request("list",null,CardPlacement.FEED).getString("id")
    testScheduler.runCurrent()
    assertEquals("large",web.get(id)!!.getJSONObject("card").getString("size"))
    assertEquals(1,calls)
  }

  @Test fun sizeDecidesTheRowTheRoomAndWhatHomeMayAdd() {
    fun sized(size: String) = JSONObject(doc).put("size",size)
    fun write(size: String) = web.call("feed/write",JSONObject().put("card",sized(size)),create=true).getString("id")
    val spans = listOf("large","medium","small").map { size ->
      LiveCard.web(web.get(write(size))!!).ready!!.card.span
    }
    assertEquals(listOf(CardSpan.FULL,CardSpan.HALF,CardSpan.THIRD),spans)
    assertEquals("large",CardSize.of("large")?.wire)
    assertNull(CardSize.of(""))
    assertThrows(FeedException::class.java) { WebCards.validate(sized("full")) }
    val open = JSONObject().put("capability","open-url").put("label","Open").put("args",JSONObject().put("url","https://example.com"))
    WebCards.validate(sized("medium").put("actions",JSONObject().put("a",open)))
    assertThrows(FeedException::class.java) { WebCards.validate(sized("small").put("actions",JSONObject().put("a",open))) }
    assertThrows(FeedException::class.java) { WebCards.validate(sized("medium").put("actions",JSONObject().put("a",open).put("b",open))) }
  }

  @Test fun theAuthorHearsOfComponentsOnlyWhenTheRendererShipsThem() {
    assertEquals("",WebAuthor.components(JSONArray()))
    val entry = JSONObject("""{"id":"a/b","name":"A: B","size":"large","width":380,"height":219,"fields":{"used":{"type":"string","form":"99"}}}""")
    val text = WebAuthor.components(JSONArray().put(entry))
    assertTrue(text,text.lines().last().let { JSONObject(it) }.let { it.getString("type") == "a/b" && it.getJSONObject("fields").has("used") })
    val html = "<taku-component type='a/b'></taku-component>"
    assertTrue(WebCards.ownsPadding(JSONObject(doc).put("size","large").put("html",html)))
    assertFalse(WebCards.ownsPadding(JSONObject(doc).put("html",html)))
    assertFalse(WebCards.ownsPadding(JSONObject(doc).put("size","large")))
  }

  @Test fun rowsHoldNeighboursOfOneSizeInOrder() {
    fun cards(vararg sizes: String) = sizes.mapIndexed { i,size ->
      val row = web.call("feed/write",JSONObject().put("card",JSONObject(doc).put("title","$i").put("size",size)),create=true)
      LiveCard.web(web.get(row.getString("id"))!!).ready!!.card
    }
    val sizes = org.agentos.agent.home.ui.rows(cards("small","small","small","small","medium","medium","medium","large")).map { it.cards.size to it.places }
    assertEquals(listOf(3 to 3,1 to 3,2 to 2,1 to 2,1 to 1),sizes)
  }

  @Test fun rejectedCandidateKeepsDiagnosticWhenAnotherWins() = runTest {
    val rejected = CardModel { _,_ -> JSONObject(doc).put("html","bad").toString() }
    val valid = CardModel { _,_ -> kotlinx.coroutines.delay(1); doc }
    val author = WebAuthor(web,{rejected},{listOf(CardModel { _,_ -> logic })},backgroundScope,
      { listOf("a" to rejected,"b" to valid) }) { _,_ -> }
    val id = author.request("counter",null,CardPlacement.PAGE).getString("id")
    testScheduler.runCurrent()
    testScheduler.advanceTimeBy(2)
    val request = web.call("feed/get",JSONObject().put("id",id)).getJSONObject("request")
    assertEquals("b",request.getString("winner"))
    val miss = request.getJSONArray("modelCalls").getJSONObject(0)
    assertEquals("INVALID_CARD",miss.getString("rejectionCode"))
    assertEquals("内容超出卡片宽度",miss.getString("rejectionReason"))
  }

  @Test fun invalidBehaviorGetsOneCorrectionBeforeDelivery() = runTest {
    var attempts = 0
    val author = WebAuthor(web,{ CardModel { _,_ -> doc } },{ listOf(CardModel { _,input ->
      if (++attempts == 1) """{"script":"broken"}""" else {
        assertTrue(input.contains("操作没有连接"))
        logic
      }
    }) },backgroundScope) { _,_ -> }
    val id = author.request("counter",null,CardPlacement.PAGE).getString("id")
    testScheduler.runCurrent()
    assertEquals(2,attempts)
    assertEquals(JSONObject(logic).getString("script"),web.get(id)!!.getJSONObject("card").getString("script"))
  }

  @Test fun unmetCannotBecomeReadyOnMount() {
    val file = JSONObject(doc).put("unmet",JSONArray().put(JSONObject().put("reason","缺少来源")))
    val card = web.call("feed/write",JSONObject().put("card",file))
    val id = card.getString("id")
    web.record(id,card.getString("revision"),"status",JSONObject().put("phase","ready"))
    assertEquals("blocked",web.get(id)!!.getJSONObject("status").getString("phase"))
  }

  @Test fun bothInvalidGetOneRetryAndNoPublication() = runTest {
    val inputs = mutableListOf<String>()
    val bad = CardModel { _,input -> inputs.add(input); JSONObject(doc).put("html","bad").toString() }
    val author = WebAuthor(web,{bad},{emptyList()},backgroundScope,
      { listOf("a" to bad,"b" to bad) }) { _,_ -> }
    val id = author.request("counter",null,CardPlacement.PAGE).getString("id")
    testScheduler.runCurrent()
    assertEquals(3,inputs.size)
    assertTrue(inputs.last().contains("内容超出卡片宽度"))
    assertNull(web.get(id))
    assertEquals("failed",web.call("feed/get",JSONObject().put("id",id)).getString("status"))
  }

  @Test fun correctionAndAttachmentKeepPrivateStateOutOfThePrompt() = runTest {
    val gate = CompletableDeferred<Unit>()
    val prompts = mutableListOf<String>()
    val author = WebAuthor(web,{
      CardModel { _,input ->
        prompts += input
        if (prompts.size == 1) JSONObject(doc).put("html","bad").toString() else doc
      }
    },{ listOf(CardModel { _,input -> gate.await(); prompts += input; logic }) },backgroundScope) { _,_ -> }
    val request = author.request("counter",null,CardPlacement.FEED)
    val id = request.getString("id")
    testScheduler.runCurrent()
    val rev = web.get(id)!!.getString("revision")
    assertTrue(prompts.last().contains("内容超出卡片宽度"))
    web.state(id,rev,JSONObject().put("note","private text"))
    gate.complete(Unit)
    testScheduler.runCurrent()
    assertTrue(prompts.none { it.contains("private text") })
    assertEquals("private text",web.get(id)!!.getJSONObject("state").getString("note"))
    assertTrue(web.get(id)!!.getJSONObject("card").has("script"))
    fun status() = web.call("feed/get",JSONObject().put("id",id)).getJSONObject("request").getString("status")
    assertEquals("submitted",status())
    web.record(id,rev,"status",JSONObject().put("phase","ready").put("message","可用"))
    assertEquals("applied",status())
    val timing = web.call("feed/get",JSONObject().put("id",id)).getJSONObject("request")
    assertTrue(timing.getLong("firstContentMs") <= timing.getLong("readyMs"))
    assertTrue(timing.has("mountedMs"))
  }

  @Test fun appearanceEditKeepsAttachedCodeStateAndDeadline() = runTest {
    val attached = JSONObject(doc).put("script",JSONObject(logic).getString("script"))
    val first = web.call("feed/write",JSONObject().put("card",attached))
    val id = first.getString("id")
    val rev = first.getString("revision")
    web.timer(id,rev,"finish",12345)
    web.state(id,rev,JSONObject().put("n",7))
    val update = JSONObject(doc).put("css","button{height:80px}")
    var heavyCalls = 0
    val author = WebAuthor(web,{ CardModel { _,input -> assertFalse(input.contains("export default")); update.toString() } },{ heavyCalls++; emptyList() },backgroundScope) { _,_ -> }
    author.request("larger",id,null)
    testScheduler.runCurrent()
    val row = web.get(id)!!
    assertNotEquals(rev,row.getString("revision"))
    assertEquals(0,heavyCalls)
    assertEquals(7,row.getJSONObject("state").getInt("n"))
    assertEquals(12345,row.getJSONObject("deadlines").getInt("finish"))
    assertEquals(attached.getString("script"),row.getJSONObject("card").getString("script"))
    assertFalse(web.canReuseBehavior(row,update.put("needs",JSONObject().put("n",true))))
  }

  @Test fun fallbackInvalidatesInFlightWorkEvenAfterReenable() = runTest {
    val gate = CompletableDeferred<Unit>()
    val author = WebAuthor(web,{ CardModel { _,_ -> gate.await(); doc } },{ emptyList() },backgroundScope) { _,_ -> }
    val id = author.request("counter",null,CardPlacement.FEED).getString("id")
    testScheduler.runCurrent()
    mode(false)
    mode(true)
    gate.complete(Unit)
    testScheduler.runCurrent()
    assertNull(web.get(id))
  }

  @Test fun stateRevisionAndDuplicateReplaySurviveMovement() {
    val created = web.call("feed/write",JSONObject().put("card",JSONObject(doc)))
    val id = created.getString("id")
    val rev = created.getString("revision")
    val action = JSONObject().put("id",id).put("requestId","v1").put("actionId","add")
    web.action(id,action,rev)
    val repo = FeedRepository(RuntimeEnvironment.getApplication(),emptyList())
    web = repo.web
    val placed = repo.livePlace(id,CardPlacement.FEED,FeedOrigin.AGENT)
    val next = placed.getString("revision")
    assertEquals("v1",web.next(id,next)!!.getString("eventId"))
    assertNull(web.next(id,next,"v1"))
    assertEquals("completed",web.action(id,action,next).getString("status"))
    web.state(id,next,JSONObject().put("n",1),0)
    assertEquals("CONFLICT",assertThrows(FeedException::class.java) {
      web.state(id,next,JSONObject().put("n",2),0)
    }.code)
    assertEquals("CONFLICT",assertThrows(FeedException::class.java) { web.action(id,action,rev) }.code)
    assertEquals(1,web.state(id,next).getJSONObject("values").getInt("n"))
    val restored = repo.liveUndo(id,FeedOrigin.AGENT).getString("revision")
    assertNull(web.next(id,restored))
    assertEquals(1,web.state(id,restored).getJSONObject("values").getInt("n"))
    assertEquals("completed",web.action(id,action,restored).getString("status"))
    repo.remove(id,FeedOrigin.GUI)
    assertTrue(repo.isRemoved(id))
    repo.liveUndo(id,FeedOrigin.AGENT)
    assertFalse(repo.isRemoved(id))
  }

  @Test fun feedSelectionExpiresWhenSurfaceLeavesAndIsScopedToVisibleRevision() {
    fun make() = web.call("feed/write",JSONObject().put("card",JSONObject(doc)).put("placement","feed"))
    val first = make()
    val other = make()
    val id = first.getString("id")
    val p = JSONObject().put("id",id)
    assertTrue(web.visibleFeed().isEmpty())
    assertEquals("NOT_VISIBLE",assertThrows(FeedException::class.java) { web.call("feed/select",p) }.code)
    web.mount(id,first.getString("revision")) {}.use {
      assertEquals(id,web.visibleFeed().single())
      web.mount(other.getString("id"),other.getString("revision")) {}.use {
        assertNull(web.visibleFeed().singleOrNull())
        web.call("feed/select",p)
        assertEquals(id,web.selectedFeed())
        assertTrue(web.call("feed/get",p).getBoolean("selected"))
      }
    }
    assertNull(web.selectedFeed())
    assertFalse(web.call("feed/get",p).getBoolean("visibleFeed"))
  }

  @Test fun supersededDeadlinesDoNotFireOrConsumeOtherKeys() {
    val card = web.call("feed/write",JSONObject().put("card",JSONObject(doc)))
    val id = card.getString("id")
    val revision = card.getString("revision")
    web.timer(id,revision,"one",1L)
    web.call("feed/timer",JSONObject().put("id",id).put("key","two").put("operation","schedule").put("at",2))
    web.timer(id,revision,"one",3L)
    assertFalse(web.takeDue(id,revision,"one",1L))
    assertTrue(web.takeDue(id,revision,"two",2L))
    assertFalse(web.takeDue(id,revision,"two",2L))
    web.timer(id,revision,"one",null)
    assertFalse(web.takeDue(id,revision,"one",3L))
  }

  @Test fun stateWritesLeaveLiveDocumentAloneAndUnmountEndsReady() {
    val created = web.call("feed/write",JSONObject().put("card",JSONObject(doc)))
    assertEquals("submitted",created.getString("status"))
    val id = created.getString("id")
    val rev = created.getString("revision")
    val raw = store.liveCards().single { it.first == id }.second
    assertFalse(JSONObject(raw).has("state"))
    val head = store.head()
    web.record(id,rev,"ledger",JSONObject().put("alias","read"))
    assertEquals(head,store.head())
    web.timer(id,rev,"test",500)
    web.action(id,JSONObject().put("actionId","add").put("requestId","queued"))
    web.state(id,rev,JSONObject().put("input","text"),0)
    assertEquals(head+3,store.head())
    assertEquals(raw,store.liveCards().single { it.first == id }.second)
    assertEquals(1L,store.state(id)!!.second)
    val mount = web.mount(id,rev) {}
    web.record(id,rev,"status",JSONObject().put("phase","ready"))
    mount.close()
    assertEquals("unmounted",web.get(id)!!.getJSONObject("status").getString("phase"))
    val restored = FeedRepository(RuntimeEnvironment.getApplication(),emptyList()).web
    assertFalse(restored.get(id)!!.has("ledger"))
    assertEquals(500,restored.get(id)!!.getJSONObject("deadlines").getInt("test"))
    assertEquals("queued",restored.next(id,rev)!!.getString("eventId"))
    assertEquals("text",restored.state(id,rev).getJSONObject("values").getString("input"))
  }

  @Test fun oldCombinedRowMigratesOnFirstRuntimeWrite() {
    val card = web.call("feed/write",JSONObject().put("card",JSONObject(doc)))
    val id = card.getString("id")
    val rev = card.getString("revision")
    val legacy = web.get(id)!!.put("deadlines",JSONObject().put("wake",99)).put("ledger",JSONObject())
    store.writableDatabase.execSQL("UPDATE live_cards SET json=? WHERE id=?",arrayOf(legacy.toString(),id))
    store.writableDatabase.execSQL("UPDATE card_states SET runtime=NULL WHERE id=?",arrayOf(id))
    val reopened = FeedRepository(RuntimeEnvironment.getApplication(),emptyList()).web
    assertFalse(reopened.get(id)!!.has("ledger"))
    reopened.state(id,rev,JSONObject().put("n",8))
    val written = JSONObject(store.liveCards().single { it.first == id }.second)
    assertFalse(written.has("ledger") || written.has("deadlines"))
    assertEquals(99,store.runtime(id)!!.getJSONObject("deadlines").getInt("wake"))
    assertEquals(8,JSONObject(store.state(id)!!.first).getInt("n"))
  }

  @Test fun webRemovalUsesFeedLeaveAndUndo() {
    val result = web.call("feed/write",JSONObject().put("card",JSONObject(doc)).put("placement","feed"))
    val id = result.getString("id")
    val repo = FeedRepository(RuntimeEnvironment.getApplication(),emptyList())
    assertEquals("taku-web-1",repo.live(id)?.format)
    repo.animator = { it == id }
    assertTrue(repo.remove(id,FeedOrigin.GUI).getBoolean("animated"))
    assertTrue(id in repo.state.value.leaving)
    repo.liveUndo(id,FeedOrigin.AGENT)
    assertFalse(id in repo.state.value.leaving)
    assertTrue(repo.state.value.cards.any { it.id == id })
  }

  @Test fun meituanInstalledAndAbsentAndInvalidUrl() {
    val context = RuntimeEnvironment.getApplication()
    val pm = org.robolectric.Shadows.shadowOf(context.packageManager)
    val pkg = "com.sankuai.meituan"
    val document = JSONObject(doc)
    val action = document.getJSONObject("actions").getJSONObject("add").put("label","打开美团")
      .put("capability","open-app").put("args",JSONObject().put("package",pkg))
    fun checkTarget() = web.call("feed/review",JSONObject().put("card",document)).getJSONArray("unmet")
    assertEquals(1,checkTarget().length())
    val intent = android.content.Intent(android.content.Intent.ACTION_MAIN)
      .addCategory(android.content.Intent.CATEGORY_LAUNCHER).setPackage(pkg)
    pm.addResolveInfoForIntent(intent,android.content.pm.ResolveInfo().apply {
      activityInfo = android.content.pm.ActivityInfo().apply {
        name = "MainActivity"; packageName = pkg; exported = true
        applicationInfo = android.content.pm.ApplicationInfo().apply { packageName = pkg }
      }
    })
    assertEquals(0,checkTarget().length())
    action.put("capability","open-url")
    for (url in listOf("http://example.org","https:///x","https://a@b.example","https://example.org/#x")) {
      action.put("args",JSONObject().put("url",url))
      assertEquals(1,checkTarget().length())
    }
  }

  @Test fun rejectedEffectsCanRetryTheSameRequest() {
    val denied = JSONObject(doc)
    assertThrows(IllegalArgumentException::class.java) {
      web.call("feed/write",JSONObject().put("card",JSONObject(doc).apply { getJSONObject("actions").getJSONObject("add").put("capability","pay") }))
    }
    denied.getJSONObject("actions").getJSONObject("add").put("capability","open-url").put("args",JSONObject().put("url","http://example.org"))
    val id = web.call("feed/write",JSONObject().put("card",denied)).getString("id")
    repeat(2) {
      val request = JSONObject().put("actionId","add").put("requestId","same")
      assertEquals("UNAVAILABLE",assertThrows(FeedException::class.java) { web.action(id,request) }.code)
    }
  }
}
