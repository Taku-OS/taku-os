package org.agentos.agent.home

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.agentos.agent.home.cards.AuthorRoute
import org.agentos.agent.home.cards.CardModel
import org.agentos.agent.home.cards.PageAuthor
import org.agentos.agent.home.cards.PartsAuthor
import org.agentos.agent.home.cards.WebAuthor
import org.agentos.agent.home.feed.*
import org.agentos.agent.home.ui.cards.*
import org.agentos.agent.home.ui.cards.CardAction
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
  private lateinit var repo: FeedRepository
  private lateinit var web: WebCards
  private var sources = JSONArray()
  private val doc = """{"format":"taku-web-1","title":"Count","initial":{"n":0},
    "actions":{"add":{"label":"Add","capability":"script"}},"needs":{},"unmet":[],
    "html":"<button name=add>Add</button>","css":"button{height:50px}"}"""
  private val logic = """{"script":"export default function attach(taku){taku.actions.on('add',()=>{})}","unmet":[]}"""

  @Before fun start() {
    val context = RuntimeEnvironment.getApplication()
    store = FeedStore(context)
    repo = FeedRepository(context,emptyList(),reviewDocument = {
      if (it.has("read")) return@FeedRepository page(it.getString("read"))
      if (it.has("page")) return@FeedRepository plain(it.getString("page"))
      if (it.optString("script") == "broken") throw FeedException("INVALID_CARD","操作没有连接")
      if (it.optString("html").startsWith("part ")) throw FeedException("INVALID_CARD","组件 a/b："+it.getString("html").split(" ")[1],fault="component")
      if (it.optString("html").startsWith("bad")) throw FeedException("INVALID_CARD","内容超出卡片宽度",fault="width")
      if (it.optString("html") == "tall" && it.optString("size") == "medium") throw FeedException("CARD_OVERFLOW","内容超出 medium 卡片高度")
      if (it.optBoolean("look")) return@FeedRepository JSONObject().put("picture",it.optString("css")+it.getString("html").replace(Regex("<img[^>]*>"),"")+it.optString("script").contains("draws"))
      JSONObject().put("text",it.getString("html")).put("targets",JSONArray()).put("reused",it.has("reuseTargets"))
    },loadSources = { sources })
    web = repo.web
    mode(true)
  }

  /** What the renderer answers for the plain files of this test. Its own reading is tested in WebAdmissionTest. */
  private fun page(reply: String): JSONObject {
    fun part(open: String, close: String) = reply.substringAfter(open,"").substringBefore(close,"")
    val main = "<main"+part("<main","</main>")
    fun all(what: String) = JSONArray(Regex(what).findAll(main).map { it.groupValues[1] }.toList())
    return JSONObject().put("ok",true).put("whole","</main>" in reply && "json\">" in reply).put("html",main.substringAfter('>')).put("css",part("<style>","</style>"))
      .put("size",part("data-size=\"","\"")).put("rest",part("json\">","</script>")).put("controls",all("<(button|input)")).put("names",all("name=\"?(\\w+)"))
  }

  /** The same of a plain page. */
  private fun plain(reply: String): JSONObject {
    fun part(open: String, close: String) = reply.substringAfter(open,"").substringBefore(close,"")
    return JSONObject().put("title",part("<title>","</title>")).put("size",part("data-size=\"","\"")).put("html","<main"+part("<main","</main>")+"</main>")
      .put("css",part("<style>","</style>")).put("script",part("<script>","</script>")).put("module",false)
      .put("unmet",JSONArray(listOfNotNull(part("data-unmet>","<").ifEmpty { null }))).put("empty",part("<main","</main>").substringAfter('>').isBlank())
  }

  private fun mode(enabled: Boolean) = web.call("feed/webMode",JSONObject().put("enabled",enabled))
  @After fun end() { store.close() }

  /** Sample data answers any argument. The source on the phone does not, so its schema decides here, for every kind of field it can publish. */
  @Test fun argumentsTheSourceWouldRefuseAreRefusedWithWhatItAccepts() {
    fun source(id: String, fields: String, vararg required: String) = JSONObject().put("id",id).put("modes",JSONArray(listOf("snapshot","live")))
      .put("examples",JSONArray("[1]")).put("argsSchema",JSONObject().put("type","object").put("properties",JSONObject(fields)).put("required",JSONArray(required.toList())).put("additionalProperties",false))
    sources = JSONArray().put(source("none","{}"))
      .put(source("place","""{"at":{"type":"string","minLength":1,"maxLength":9,"pattern":"^[0-9]+,[0-9]+$","description":"latitude,longitude"},"window":{"const":"today"},"n":{"type":"integer","minimum":1,"description":"N"}}""","at"))
    fun refusal(id: String, args: Any?): FeedException? = runCatching<Unit> {
      web.call("feed/review",JSONObject().put("card",JSONObject(doc).put("needs",JSONObject().put("x",JSONObject().put("source",id).put("args",args)))))
    }.exceptionOrNull()?.let { it as? FeedException ?: throw it }
    for (args in listOf("""{"at":"25,121"}""","""{"at":"25,121","window":"today","n":1}""")) assertNull(args,refusal("place",JSONObject(args)))
    assertNull(refusal("none",null))
    for ((args,field) in listOf("{}" to "at","""{"at":"current"}""" to "at","""{"at":25}""" to "at","""{"at":"12345,67890"}""" to "at",
      """{"at":"25,121","window":"week"}""" to "window","""{"at":"25,121","n":0}""" to "n","""{"at":"25,121","city":"Paris"}""" to "city")) {
      val error = refusal("place",JSONObject(args))
      assertEquals(args,"INVALID_CARD",error?.code)
      assertEquals("数据源 place 的参数不对：$field",error?.message)
      assertTrue(error!!.expected!!.contains("latitude,longitude"))
    }
    assertEquals("数据源 place 的参数不对：args",refusal("place","25,121")?.message)
    assertTrue(refusal("none",JSONObject().put("at","x"))!!.expected!!.contains("no arguments"))
  }

  /** Names for display are Home's to use. They would only make every prompt longer. */
  @Test fun anAuthorIsNotSentWhatIsOnlyForDisplay() {
    sources = JSONArray().put(JSONObject("""{"id":"music","title":"Music","label":"Shown","provider":"P","examples":[1,2],
      "argsSchema":{"type":"object","properties":{},"required":[],"additionalProperties":false},
      "valueSchema":{"type":"object","title":"正在播放","properties":{"title":{"type":"string","description":"As found"},"name":{"type":"string","title":"歌名","description":"for parts"},
        "list":{"type":"array","items":{"type":"object","properties":{"state":{"type":"number","title":"状态","oneOf":[{"const":3,"title":"播放中"}]}}},"prefixItems":[{"title":"第一"}]}},"required":["title"]}}"""))
    val said = JSONObject(web.sources().lines().last())
    assertEquals(setOf("id","title","argsSchema","valueSchema","examples"),said.keys().asSequence().toSet())
    assertEquals("""{"type":"object","properties":{"title":{"type":"string","description":"As found"},"name":{"type":"string"},"list":{"type":"array","items":{"type":"object","properties":{"state":{"type":"number"}}}}},"required":["title"]}""".let { JSONObject(it).toString() },said.getJSONObject("valueSchema").toString())
    for (word in listOf("歌名","for parts","播放中","第一","正在播放","Shown","additionalProperties")) assertFalse(word,web.sources().contains(word))
  }

  /** The two roles have the same last resort. */
  @Test fun anotherLayoutAuthorIsAskedOnceAfterTheFirstRanOutOfRounds() = runTest {
    for ((spent,expected) in listOf(0L to 1,WebAuthor.JOB_MS-WebAuthor.RESORT_MS+1 to 0)) {
      val inputs = mutableListOf<String>()
      val resort = mutableListOf<String>()
      val first = CardModel { _,input -> inputs += input
        if (inputs.size == 4) org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(spent))
        JSONObject(doc).put("html","bad").put("title","FROM-A").toString() }
      val second = CardModel { _,input -> resort += input; doc }
      val id = WebAuthor(web,{ first },{ listOf(CardModel { _,_ -> logic }) },backgroundScope,{ listOf("a" to first,"b" to second) }) { _,_ -> }
        .request("counter",null,CardPlacement.PAGE).getString("id")
      testScheduler.runCurrent()
      assertEquals(1+WebAuthor.REPAIRS,inputs.size)
      assertEquals(expected,resort.size)
      val request = feed(id).let { it.optJSONObject("request") ?: it }
      assertEquals("内容超出卡片宽度",request.getJSONArray("modelCalls").getJSONObject(0).getString("rejectionReason"))
      if (expected == 0) { assertNull(web.get(id)); continue }
      // It starts from the request: what the other one wrote is not its own to repair.
      assertEquals("counter",resort.single())
      assertEquals("b",request.getString("winner"))
      assertTrue(request.getBoolean("layoutResort"))
      assertFalse(web.unattached(web.get(id)!!))
    }
  }

  @Test fun aCorrectionRefusedForTheSamePartFreesTheNextOneFromIt() = runTest {
    fun run(replies: List<JSONObject>): List<String> {
      val inputs = mutableListOf<String>()
      WebAuthor(web,{ CardModel { _,input -> inputs += input; replies[minOf(inputs.size,replies.size)-1].toString() } },
        { listOf(CardModel { _,_ -> logic }) },backgroundScope) { _,_ -> }.request("counter",null,CardPlacement.PAGE)
      testScheduler.runCurrent()
      return inputs
    }
    fun part(fault: String) = JSONObject(doc).put("html","part $fault <button type=\"button\" name=\"add\">x</button>")
    // Another fault each time, always in the same part. What it had is no longer asked for, nor what replaces it refused.
    val other = JSONObject(doc).put("html","<p>plain</p>").put("actions",JSONObject())
    val inputs = run(listOf(part("one"),part("two"),other))
    assertEquals(3,inputs.size)
    assertTrue(inputs[1].contains("keep every control") && inputs[1].contains("Latest rejected file: "))
    assertTrue(inputs[2],inputs[2].contains("Leave the approach") && inputs[2].contains("Rejection 2: 组件 a/b：two"))
    assertFalse(inputs[2].contains("Latest rejected file: ") || inputs[2].contains("keep every control"))
    // Faults in different parts are progress, and are corrected as before.
    val moving = run(listOf(part("one"),JSONObject(doc).put("html","bad"),part("two"),part("three")))
    assertTrue(moving.none { it.contains("Leave the approach") })
    assertEquals(1+WebAuthor.REPAIRS,moving.size)
  }

  /** The words of a request in the place of a card pass for a card. */
  @Test fun theRequestIsNeverShownAsACard() = runTest {
    val asked = "做一个加一计数器"
    val gate = CompletableDeferred<Unit>()
    val bad = Streaming(listOf(streamed.replace("<button name=add>","bad <button name=add>")),gate)
    val id = WebAuthor(web,{ bad },{ emptyList() },backgroundScope) { _,_ -> }.request(asked,null,CardPlacement.FEED).getString("id")
    testScheduler.runCurrent()
    val words = CardWords.zh
    assertEquals(CardAbsence(words.writing,null,emptyList()),CardStatus.absence(shown(id),words))
    web.sized(id,"small")
    assertEquals(CardSpan.THIRD,repo.live(id)!!.shown.span)
    gate.complete(Unit)
    testScheduler.runCurrent()
    val absence = CardStatus.absence(shown(id),words)
    assertEquals(words.notWritten,absence.title)
    assertEquals("试了几次，写出的内容都没有通过检查",absence.reason)
    assertEquals(listOf(CardAction.Remove,CardAction.Retry),absence.actions)
    assertEquals("a refusal has room for its words and buttons",CardSpan.FULL,repo.live(id)!!.shown.span)
    // Not after half a minute either: it stands until somebody retries or removes it.
    assertEquals(absence,CardStatus.absence(repo.state.value.live[id],words))
    repo.remove(id,FeedOrigin.AGENT)
    assertNull(shown(id))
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
    assertEquals(CardSize.LARGE,CardSize.of(JSONObject()))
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
    assertFalse(WebCards.ownsPadding(JSONObject(doc).put("size","large")))
  }

  /** The library's own case for its rule (mobileRows.test.ts): every combination of tiles, each of them first, across a full card. */
  @Test fun everyCombinationOfTilesFillsItsRows() {
    fun card(name: String, size: String) = LiveCard.web(web.get(web.call("feed/write",
      JSONObject().put("card",JSONObject(doc).put("title",name).put("size",size)),create=true).getString("id"))!!).ready!!.card
    val full = card("full","large")
    val tiles = List(5) { card("s$it","small") }.zip(List(5) { card("m$it","medium") }).flatMap { it.toList() }
    for (mask in 1 until (1 shl tiles.size)) {
      val visible = tiles.filterIndexed { i,_ -> mask and (1 shl i) != 0 }
      for (first in visible) {
        val input = listOf(first,full)+visible.filter { it !== first }
        val rows = org.agentos.agent.home.ui.rows(input)
        assertEquals(first.id,rows[0].cards[0].id)
        assertEquals(input.map { it.id }.sorted(),rows.flatMap { it.cards }.map { it.id }.sorted())
        for (row in rows) {
          assertEquals(row.places,row.cards.size)
          assertEquals(1,row.cards.map { it.span }.distinct().size)
        }
        for (shown in rows.flatMap { it.cards }) {
          val own = input.single { it.id == shown.id }.json.getJSONObject("document")
          val drawn = shown.json.getJSONObject("document")
          for (key in own.keys()) if (key != "size") assertEquals(own.get(key).toString(),drawn.get(key).toString())
        }
      }
    }
  }

  @Test fun aCardWithOneFixedDesignIsNeverStretchedToFillARow() {
    val tile = JSONObject(doc).put("size","medium").put("actions",JSONObject()).put("html","<taku-component type='a/b'></taku-component>")
    val card = LiveCard.web(JSONObject().put("id","live.x").put("revision","r").put("placement","feed").put("created",1).put("card",tile)).ready!!.card
    val row = org.agentos.agent.home.ui.rows(listOf(card)).single()
    assertEquals(2 to 1,row.places to row.cards.size)
    assertSame(card,row.cards[0])
  }

  @Test fun behaviorIsRepairedByItsAuthorWithEveryRefusalSoFar() = runTest {
    val inputs = mutableListOf<String>()
    val replies = listOf("""{"script":"broken"}""","not json",logic)
    val author = WebAuthor(web,{ CardModel { _,_ -> doc } },{ listOf(CardModel { _,input -> inputs += input; replies[inputs.size-1] },
      CardModel { _,_ -> error("the last resort is not needed") }) },backgroundScope) { _,_ -> }
    val id = author.request("counter",null,CardPlacement.PAGE).getString("id")
    testScheduler.runCurrent()
    assertEquals(3,inputs.size)
    assertFalse(inputs[0].contains("Rejection"))
    assertTrue(inputs[1].contains("Rejection 1: 操作没有连接") && inputs[1].contains("\"script\":\"broken\""))
    assertTrue(inputs[2].contains("Rejection 1: 操作没有连接") && inputs[2].contains("Rejection 2: 回复不是有效的操作模块") && inputs[2].contains("not json"))
    assertEquals(JSONObject(logic).getString("script"),web.get(id)!!.getJSONObject("card").getString("script"))
  }

  @Test fun unmetCannotBecomeReadyOnMount() {
    val file = JSONObject(doc).put("unmet",JSONArray().put(JSONObject().put("reason","缺少来源")))
    val card = web.call("feed/write",JSONObject().put("card",file))
    val id = card.getString("id")
    web.record(id,card.getString("revision"),"status",JSONObject().put("phase","ready"))
    assertEquals("blocked",web.get(id)!!.getJSONObject("status").getString("phase"))
  }

  @Test fun repairReadsEveryRejectionThenStopsWithoutPublishing() = runTest {
    val inputs = mutableListOf<String>()
    val replies = listOf(JSONObject(doc).put("html","bad").toString(),"{",JSONObject(doc).put("format","x").toString(),JSONObject(doc).put("html","bad").toString())
    val author = WebAuthor(web,{ CardModel { _,input -> inputs.add(input); replies[inputs.size-1] } },{emptyList()},backgroundScope) { _,_ -> }
    val id = author.request("counter",null,CardPlacement.PAGE).getString("id")
    testScheduler.runCurrent()
    assertEquals(1+WebAuthor.REPAIRS,inputs.size)
    assertEquals("counter",inputs[0])
    val last = inputs.last()
    assertTrue(last,last.startsWith("counter\n"))
    for (part in listOf("Rejection 1: 内容超出卡片宽度","Rejection 2: 回复不是有效的 JSON 对象","Rejection 3: format 不正确","Expected: format is"))
      assertTrue(part,last.contains(part))
    assertFalse(last.contains("Rejection 4"))
    assertTrue(last.contains("Latest rejected file: ") && last.contains("\"format\":\"x\""))
    assertNull(web.get(id))
    assertEquals("failed",web.call("feed/get",JSONObject().put("id",id)).getString("status"))
  }

  @Test fun aRepairThatDropsAControlIsSentBackAndIfItPersistsTheCardSaysSo() = runTest {
    val whole = JSONObject(doc).put("html","bad <button type=\"button\" name=\"add\">x</button>")
    val bare = JSONObject(doc).put("html","<p>plain</p>").put("actions",JSONObject())
    fun run(replies: List<JSONObject>): Pair<List<String>,JSONObject> {
      val inputs = mutableListOf<String>()
      val author = WebAuthor(web,{ CardModel { _,input -> inputs += input; replies[minOf(inputs.size,replies.size)-1].toString() } },
        { listOf(CardModel { _,_ -> logic }) },backgroundScope) { _,_ -> }
      val id = author.request("counter",null,CardPlacement.PAGE).getString("id")
      testScheduler.runCurrent()
      return inputs to web.get(id)!!.getJSONObject("card")
    }
    val (inputs,kept) = run(listOf(whole,bare,JSONObject(doc)))
    assertEquals(3,inputs.size)
    assertTrue(inputs.last(),inputs.last().contains("修正时去掉了：button、action script"))
    assertEquals(0,kept.getJSONArray("unmet").length())
    val (all,said) = run(listOf(whole,bare))
    assertEquals(1+WebAuthor.REPAIRS,all.size)
    assertTrue(said.getJSONArray("unmet").getJSONObject(0).getString("reason").contains("button"))
    val honest = JSONObject(bare.toString()).put("unmet",JSONArray().put(JSONObject().put("request","x").put("reason","y")))
    assertEquals(2,run(listOf(whole,honest)).first.size)
  }

  @Test fun aNewCardIsShownBeingWrittenUntilItIsThereOrSaysWhyNot() = runTest {
    for (html in listOf("<p>ok</p>","bad")) {
      val model = CardModel { _,_ -> kotlinx.coroutines.delay(10); JSONObject(doc).put("html",html).put("actions",JSONObject()).toString() }
      val id = WebAuthor(web,{model},{emptyList()},backgroundScope) { _,_ -> }.request("list",null,CardPlacement.FEED).getString("id")
      testScheduler.runCurrent()
      assertEquals(true,repo.live(id)?.writing)
      assertNull(web.get(id))
      testScheduler.advanceTimeBy(100)
      testScheduler.runCurrent()
      assertEquals(false,repo.live(id)?.writing)
      if (html == "bad") assertEquals("试了几次，写出的内容都没有通过检查",repo.live(id)?.failure) else assertNotNull(web.get(id))
    }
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

  /** Applied is said only of a change that can be seen. What a card does may change without one. */
  @Test fun aReceiptSaysAppliedOnlyWhenTheCardLooksDifferent() = runTest {
    val first = web.call("feed/write",JSONObject().put("card",JSONObject(doc).put("script",JSONObject(logic).getString("script"))))
    val id = first.getString("id")
    fun now() = web.get(id)!!.getString("revision")
    suspend fun edit(file: JSONObject, behavior: String = logic): Pair<JSONObject,Int> {
      var calls = 0
      WebAuthor(web,{ CardModel { _,_ -> calls++; file.toString() } },{ listOf(CardModel { _,_ -> behavior }) },backgroundScope) { _,_ -> }.request("edit",id,null)
      testScheduler.runCurrent()
      web.record(id,now(),"status",JSONObject().put("phase","ready").put("message","可用"))
      return web.call("feed/get",JSONObject().put("id",id)).getJSONObject("request") to calls
    }
    val gradient = JSONObject(doc).put("css","main{background:linear-gradient(red,blue)}")
    assertEquals("applied",edit(gradient).first.getString("status"))
    // A photo from the network is never loaded. Saying so ends the job, and the card stays as it is.
    val before = now()
    val photo = JSONObject(gradient.toString()).put("html","<img src=x><button name=add>Add</button>").put("unmet",JSONArray("""[{"request":"星空照片","reason":"没有图片"}]"""))
    val (receipt,calls) = edit(photo)
    assertEquals("unchanged",receipt.getString("status"))
    assertTrue(receipt.getString("reason").contains("星空照片"))
    assertEquals(1,calls)
    assertEquals(before,now())
    // Another action behind the same picture.
    val action = JSONObject(gradient.toString()).put("actions",JSONObject("""{"add":{"label":"Add","capability":"script","args":{"by":2}}}"""))
    val other = edit(action).first
    assertEquals("unchanged",other.getString("status"))
    assertTrue(other.getString("reason"),other.getString("reason").startsWith("卡片的功能已更改，外观没有变化"))
    assertNotEquals(before,now())
    // What the new behavior draws counts too, though the layout alone looked the same.
    val drawn = edit(JSONObject(action.toString()).put("actions",JSONObject(doc).getJSONObject("actions")),"""{"script":"export default function attach(taku){taku.actions.on('add',()=>{}) /* draws */}","unmet":[]}""").first
    assertEquals("applied",drawn.getString("status"))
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
    assertThrows(FeedException::class.java) {
      web.call("feed/write",JSONObject().put("card",JSONObject(doc).apply { getJSONObject("actions").getJSONObject("add").put("capability","pay") }))
    }
    denied.getJSONObject("actions").getJSONObject("add").put("capability","open-url").put("args",JSONObject().put("url","http://example.org"))
    val id = web.call("feed/write",JSONObject().put("card",denied)).getString("id")
    repeat(2) {
      val request = JSONObject().put("actionId","add").put("requestId","same")
      assertEquals("UNAVAILABLE",assertThrows(FeedException::class.java) { web.action(id,request) }.code)
    }
  }

  private fun shown(id: String) = repo.state.value.live[id]
  private fun feed(id: String) = web.call("feed/get",JSONObject().put("id",id))
  private fun republish() { org.robolectric.shadows.ShadowLooper.idleMainLooper() }

  @Test fun aJobKilledWhileAttachingLeavesACardThatSaysSoAndCanBeRetried() = runTest {
    val job = kotlinx.coroutines.Job()
    val scope = kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + job)
    val prompts = mutableListOf<String>()
    var answer = CompletableDeferred<String>()
    fun author(scope: kotlinx.coroutines.CoroutineScope) = WebAuthor(web,{ CardModel { _,_ -> doc } },
      { listOf(CardModel { _,input -> prompts += input; answer.await() }) },scope) { _,_ -> }
    val id = author(scope).request("counter",null,CardPlacement.FEED).getString("id")
    testScheduler.runCurrent()
    assertEquals(true,shown(id)?.finalizing)
    assertEquals("attaching",feed(id).getJSONObject("run").getString("step"))
    job.cancel()
    testScheduler.runCurrent()
    fun abandoned() {
      val status = shown(id)!!
      assertFalse(status.finalizing || status.writing)
      assertTrue(status.unattached && status.retry)
      assertEquals(WebCards.UNATTACHED,status.failure)
      assertTrue(feed(id).isNull("run") && feed(id).getBoolean("canRetry"))
    }
    abandoned()
    // The view may still report what it last knew. That is not a job.
    web.record(id,web.get(id)!!.getString("revision"),"status",JSONObject().put("phase",WebCards.WAITING))
    republish()
    abandoned()
    answer = CompletableDeferred(logic)
    author(backgroundScope).retry(id,FeedOrigin.AGENT)
    testScheduler.runCurrent()
    assertTrue(prompts.last().startsWith("counter\n"))
    assertFalse(web.get(id)!!.getJSONObject("card").isNull("script"))
    assertFalse(feed(id).getBoolean("canRetry"))
  }

  @Test fun homeRestartedWhileAttachingDoesNotClaimToAttach() = runTest {
    val author = WebAuthor(web,{ CardModel { _,_ -> doc } },{ listOf(CardModel { _,_ -> kotlinx.coroutines.awaitCancellation() }) },backgroundScope) { _,_ -> }
    val id = author.request("counter",null,CardPlacement.FEED).getString("id")
    testScheduler.runCurrent()
    val revision = web.get(id)!!.getString("revision")
    // A new process has the store and nothing else.
    val again = FeedRepository(RuntimeEnvironment.getApplication(),emptyList(),reviewDocument = { JSONObject().put("targets",JSONArray()) },loadSources = { sources })
    val status = again.web.status(again.web.get(id)!!)!!
    assertFalse(status.finalizing || status.writing)
    assertTrue(status.unattached && status.retry)
    val prompts = mutableListOf<String>()
    WebAuthor(again.web,{ CardModel { _,_ -> error("layout is there") } },{ listOf(CardModel { _,input -> prompts += input; logic }) },backgroundScope) { _,_ -> }
      .retry(id,FeedOrigin.GUI)
    testScheduler.runCurrent()
    assertTrue(prompts.single().startsWith("counter\n"))
    assertEquals(revision,again.web.get(id)!!.getString("revision"))
    assertFalse(again.web.unattached(again.web.get(id)!!))
  }

  @Test fun theLastResortIsAskedOnceAndOnlyWhenThereIsTimeForIt() = runTest {
    for ((spent,expected) in listOf(0L to 1,WebAuthor.JOB_MS-WebAuthor.RESORT_MS+1 to 0)) {
      var rounds = 0
      var resort = 0
      val author = WebAuthor(web,{ CardModel { _,_ -> doc } },{ listOf(
        CardModel { _,_ -> if (++rounds == 4) org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(spent)); """{"script":"broken"}""" },
        CardModel { _,input -> resort++; assertTrue(input.contains("Rejection 4")); """{"script":"broken"}""" }) },backgroundScope) { _,_ -> }
      val id = author.request("counter",null,CardPlacement.FEED).getString("id")
      testScheduler.runCurrent()
      assertEquals(1+WebAuthor.REPAIRS,rounds)
      assertEquals(expected,resort)
      assertTrue(shown(id)!!.let { it.unattached && it.retry && !it.finalizing })
      assertEquals("试了几次，写出的操作都没有通过检查",shown(id)!!.failure)
    }
  }

  @Test fun aStalledAnswerIsAskedForAgain() = runTest {
    var calls = 0
    val stalls = object : CardModel {
      override val patienceMs = 6_000L
      override suspend fun write(instructions: String, prompt: String) = if (++calls == 1) kotlinx.coroutines.awaitCancellation() else logic
    }
    val id = WebAuthor(web,{ CardModel { _,_ -> doc } },{ listOf(stalls) },backgroundScope) { _,_ -> }
      .request("counter",null,CardPlacement.FEED).getString("id")
    testScheduler.advanceTimeBy(6_001)
    testScheduler.runCurrent()
    assertEquals(2,calls)
    assertFalse(web.unattached(web.get(id)!!))
  }

  @Test fun aJobHasOneDeadlineForLayoutAndBehavior() = runTest {
    val slow = CardModel { _,_ -> kotlinx.coroutines.delay(15_000); doc }
    val author = WebAuthor(web,{ slow },{ listOf(CardModel { _,_ -> kotlinx.coroutines.awaitCancellation() }) },backgroundScope) { _,_ -> }
    val never = WebAuthor(web,{ CardModel { _,_ -> kotlinx.coroutines.awaitCancellation() } },{ emptyList() },backgroundScope) { _,_ -> }
    val id = author.request("counter",null,CardPlacement.FEED).getString("id")
    val unwritten = never.request("counter",null,CardPlacement.FEED).getString("id")
    testScheduler.advanceTimeBy(WebAuthor.JOB_MS-1)
    assertEquals(true,shown(id)?.finalizing)
    testScheduler.advanceTimeBy(2)
    testScheduler.runCurrent()
    assertTrue(shown(id)!!.failure!!.startsWith("20 秒"))
    assertTrue(shown(id)!!.unattached)
    assertEquals("failed",feed(id).getJSONObject("request").getString("status"))
    assertEquals("20 秒内没有写好，请重试",shown(unwritten)!!.failure)
    assertTrue(shown(unwritten)!!.let { it.retry && !it.writing })
  }

  private val streamed = "<style>button{height:50px}</style>\n<main data-size=\"medium\"><button name=add>Add</button></main>\n<script type=\"application/json\">"+
    """{"format":"taku-web-1","title":"Count","initial":{"n":0},"actions":{"add":{"label":"Add","capability":"script"}},"needs":{},"unmet":[]}</script>"""

  private class Streaming(var pieces: List<String>, val gate: CompletableDeferred<Unit> = CompletableDeferred(Unit), val inputs: MutableList<String> = mutableListOf()) : CardModel {
    override val streams = true
    override suspend fun write(instructions: String, prompt: String) = error("streams")
    override suspend fun stream(instructions: String, prompt: String, stats: JSONObject, piece: (String) -> Unit): String {
      inputs += prompt
      piece(pieces[0]); gate.await(); pieces.drop(1).forEach(piece)
      return pieces.joinToString("")
    }
  }

  @Test fun aDraftIsShownWhileWrittenAndIsNeverTheCard() = runTest {
    val gate = CompletableDeferred<Unit>()
    val author = WebAuthor(web,{ Streaming(listOf(streamed.take(70),streamed.drop(70)),gate) },{ listOf(CardModel { _,_ -> kotlinx.coroutines.awaitCancellation() }) },backgroundScope) { _,_ -> }
    val id = author.request("counter",null,CardPlacement.FEED).getString("id")
    testScheduler.runCurrent()
    assertTrue(shown(id)!!.let { it.preview && it.writing && !it.hasFormal })
    val row = feed(id)
    assertFalse(row.has("card"))
    assertFalse(row.getJSONObject("preview").getBoolean("committed"))
    assertEquals(streamed.take(70),row.getJSONObject("preview").getString("text"))
    assertThrows(FeedException::class.java) { web.action(id,JSONObject().put("actionId","add")) }
    assertTrue(store.liveCards().none { it.first == id })
    val draft = web.draft(id)!!
    val seen = draft.text.value
    assertEquals(streamed.take(70),seen.after(null)!!.getString("text"))
    assertNull(seen.after(seen))
    draft.append("x")
    assertEquals("x",draft.text.value.after(seen)!!.getString("text"))
    draft.restart()
    assertNull(draft.text.value.after(seen))
    draft.append(streamed.take(70))
    assertEquals(streamed.take(70),draft.text.value.after(seen)!!.getString("text"))
    gate.complete(Unit)
    testScheduler.runCurrent()
    // Admitted: the draft stays in front until the card's own page is there.
    val card = web.get(id)!!
    assertEquals("medium",card.getJSONObject("card").getString("size"))
    assertEquals("button{height:50px}",card.getJSONObject("card").getString("css"))
    assertTrue(shown(id)!!.let { it.preview && it.finalizing })
    web.record(id,card.getString("revision"),"status",JSONObject().put("phase",WebCards.WAITING))
    republish()
    assertTrue(shown(id)!!.let { !it.preview && it.finalizing })
  }

  @Test fun aFailedEditLeavesTheCardAndOffersTheSameRequestAgain() = runTest {
    val old = web.call("feed/write",JSONObject().put("card",JSONObject(doc).put("script","x")).put("placement","feed"))
    val id = old.getString("id")
    val gate = CompletableDeferred<Unit>()
    val bad = Streaming(listOf(streamed.replace("<button name=add>","bad <button name=add>")),gate)
    val author = WebAuthor(web,{ bad },{ emptyList() },backgroundScope) { _,_ -> }
    author.request("bigger",id,null)
    testScheduler.runCurrent()
    // Presses go to the committed card, whatever is in front of it.
    assertEquals("queued",web.action(id,JSONObject().put("actionId","add")).getString("status"))
    gate.complete(Unit)
    testScheduler.runCurrent()
    assertEquals(1+WebAuthor.REPAIRS,bad.inputs.size)
    assertTrue(bad.inputs[1].contains("Latest rejected file: <style>"))
    val status = shown(id)!!
    assertTrue(status.retry && !status.preview && !status.unattached && !status.writing)
    assertEquals("试了几次，写出的内容都没有通过检查",status.failure)
    assertEquals(old.getString("revision"),web.get(id)!!.getString("revision"))
    author.retry(id,FeedOrigin.GUI)
    testScheduler.runCurrent()
    assertEquals(2*(1+WebAuthor.REPAIRS),bad.inputs.size)
    assertTrue(bad.inputs.last().startsWith("bigger\n"))
  }

  @Test fun aRepairSaysWhichRoundItIsAndWhatWasWrong() = runTest {
    val gate = CompletableDeferred<Unit>()
    var round = 0
    val author = WebAuthor(web,{ CardModel { _,_ -> if (round++ == 0) JSONObject(doc).put("html","bad").toString() else { gate.await(); doc } } },
      { listOf(CardModel { _,_ -> logic }) },backgroundScope) { _,_ -> }
    val id = author.request("counter",null,CardPlacement.FEED).getString("id")
    testScheduler.runCurrent()
    assertEquals("第 1 轮修正：内容超出卡片宽度",shown(id)?.note)
    repo.remove(id,FeedOrigin.GUI)
    testScheduler.runCurrent()
    assertNull(shown(id))
    gate.complete(Unit)
    testScheduler.runCurrent()
    assertNull("a removed card does not come back",web.get(id))
  }

  @Test fun aStreamedReplyWithoutItsEndIsSentBackInItsOwnForm() = runTest {
    for (broken in listOf(streamed.substringBefore("<script"),streamed.replace("</main>",""),streamed.replace("\"unmet\":[]}","\"unmet\":["))) {
      val model = Streaming(listOf(broken),CompletableDeferred(Unit))
      WebAuthor(web,{ model },{ emptyList() },backgroundScope) { _,_ -> }.request("counter",null,CardPlacement.PAGE)
      testScheduler.runCurrent()
      assertEquals(1+WebAuthor.REPAIRS,model.inputs.size)
      assertTrue(model.inputs[1].contains("Expected: Return the HTML in <main"))
    }
  }

  /** The parts author with recorded answers: a counter whenever [fits], and [words] for its text. */
  private fun counters(fits: () -> String, stall: Int = 0, words: () -> String): PartsAuthor {
    var asked = 0
    return PartsAuthor({ _,_,_ ->
      if (asked++ < stall) kotlinx.coroutines.awaitCancellation()
      JSONObject("""{"part_tally":{"noul":0.95},"tally_many":{"choice":"one"},"tally_reset":{"noul":0.9},"fits":{"choice":"${fits()}"}}""")
    },{ CardModel { _,_ -> words() } },emptyList()) { "" }
  }

  @Test fun aCardOfPartsIsChangedOfPartsAndOtherwiseByTheAuthorOfHtml() = runTest {
    var fits = "all"
    var step = 1
    val html = mutableListOf<String>()
    val parts = counters({ fits },stall=1) { """{"title":"水","tally":{"names":["水"],"steps":[{"label":"加","amount":$step}]}}""" }
    val author = WebAuthor(web,{ CardModel { _,input -> html += input; doc } },{ listOf(CardModel { _,_ -> logic }) },backgroundScope,parts={ parts }) { _,_ -> }
    val id = author.request("数喝水",null,CardPlacement.FEED).getString("id")
    testScheduler.advanceTimeBy(AuthorRoute.PARTS_MS+1)
    testScheduler.runCurrent()
    fun card() = feed(id).getJSONObject("card")
    assertEquals("a stalled choice is asked for again","parts",feed(id).getJSONObject("request").getString("winner"))
    assertTrue(html.isEmpty())
    web.call("feed/input",JSONObject().put("id",id).put("values",JSONObject().put("tally0",7)))
    step = 250
    author.request("每次加 250",id,null)
    testScheduler.runCurrent()
    assertEquals(listOf("数喝水","每次加 250"),card().getJSONObject("parts").getJSONArray("asked").let { all -> List(all.length()) { all.getString(it) } })
    assertEquals("what was counted stays",7,feed(id).getJSONObject("state").getInt("tally0"))
    assertTrue("no author of HTML was needed",html.isEmpty())
    fits = "other"
    author.request("背景画一只猫",id,null)
    testScheduler.runCurrent()
    assertTrue(html.single().contains("背景画一只猫") && !html.single().contains("\"asked\""))
    assertFalse("it is not made of parts any more",card().has("parts"))
    fits = "all"
    author.request("每次加 250",id,null)
    testScheduler.runCurrent()
    assertTrue("and is changed as HTML from then on",html.size > 1 && !card().has("parts"))
  }

  @Test fun onlyThePartsAuthorSaysWhatACardWasMadeFrom() = runTest {
    val html = mutableListOf<String>()
    val parts = counters({ "all" }) { """{"title":"水","tally":{"names":["水"],"steps":[{"label":"加","amount":1}]}}""" }
    val author = WebAuthor(web,{ CardModel { _,input -> html += input; JSONObject(doc).put("parts",JSONObject().put("asked",JSONArray(listOf("冒充")))).toString() } },
      { listOf(CardModel { _,_ -> logic }) },backgroundScope,parts={ parts }) { _,_ -> }
    fun made() = author.request("数喝水",null,CardPlacement.FEED).getString("id").also { testScheduler.runCurrent() }
    fun edit(id: String, change: JSONObject.() -> Unit) = web.call("feed/write",JSONObject().put("id",id).put("base",feed(id).getString("revision"))
      .put("card",feed(id).getJSONObject("card").apply(change)))
    val id = made()
    assertTrue(feed(id).getJSONObject("card").has("parts"))
    edit(id) { put("html",getString("html")+"<p>自己写的一行</p>").put("css","p{}") }
    assertFalse("an Agent's file is its own",feed(id).getJSONObject("card").has("parts"))
    author.request("每次加 1",id,null)
    testScheduler.runCurrent()
    assertTrue("the next edit starts from it","自己写的一行" in html.first())
    assertFalse("nor can an author of HTML claim it",feed(id).getJSONObject("card").has("parts"))
  }

  /** fafab1a2 and 04d1bc89 store the record they do not know with the file they changed. */
  @Test fun aRecordOfPartsThatAnOlderBuildCarriedAlongSaysNothing() = runTest {
    val made = JSONObject("""{"asked":["数喝水"],"words":{"title":"水"}}""")
    val card = JSONObject(doc).also { it.put("parts",org.agentos.agent.home.cards.PartsAuthor.sealed(made,it)) }
    fun record(change: JSONObject.() -> Unit) = org.agentos.agent.home.cards.PartsAuthor.record(JSONObject(card.toString()).apply(change))
    assertEquals("数喝水",record { put("size","large").put("unmet",JSONArray().put("x")) }!!.getJSONArray("asked").getString(0))
    assertNotNull("the order of keys says nothing",record { val html = remove("html"); put("html",html) })
    for (key in listOf("html","css","title")) assertNull(key,record { put(key,getString(key)+" ") })
    assertNull(record { put("needs",JSONObject().put("w",JSONObject())) })
    assertNull(record { getJSONObject("parts").remove("of") })
  }

  @Test fun aBrokenRecordOfPartsLeavesTheEditToTheAuthorOfHtml() = runTest {
    for (broken in listOf("""{}""","""{"asked":"x"}""","""{"asked":[{"a":1}],"words":7}""","""{"asked":["数喝水"],"words":{"numbers":7}}""")) {
      val html = mutableListOf<String>()
      val parts = counters({ "all" }) { """{"title":"水","tally":{"names":["水"],"steps":[{"label":"加","amount":1}]}}""" }
      val author = WebAuthor(web,{ CardModel { _,input -> html += input; doc } },{ listOf(CardModel { _,_ -> logic }) },backgroundScope,parts={ parts }) { _,_ -> }
      val id = web.call("feed/write",JSONObject().put("card",JSONObject(doc).put("title","旧").put("html","<p>旧</p>").put("actions",JSONObject())),create=true,made=JSONObject(broken)).getString("id")
      author.request("换个样子",id,null)
      testScheduler.runCurrent()
      if (broken != """{"asked":[{"a":1}],"words":7}""") assertTrue(broken,html.isNotEmpty())
      assertTrue(broken,feed(id).getJSONObject("request").getString("status") in setOf("submitted","applied"))
    }
  }

  @Test fun aStartValueThatAnEditChangesIsNotUndoneByTheSavedOne() {
    fun start(price: Int, count: Int) = JSONObject(doc).put("title","t$price").put("html","<p>price</p>").put("actions",JSONObject()).put("initial",JSONObject().put("price",price).put("n",count))
    val id = web.call("feed/write",JSONObject().put("card",start(8,0)),create=true).getString("id")
    web.call("feed/input",JSONObject().put("id",id).put("values",JSONObject().put("n",3).put("price",9)))
    web.call("feed/write",JSONObject().put("id",id).put("base",web.get(id)!!.getString("revision")).put("card",start(12,0).put("css","b{}")))
    val state = web.call("feed/state",JSONObject().put("id",id)).getJSONObject("state")
    assertEquals(listOf(12,3),listOf(state.getInt("price"),state.getInt("n")))
  }

  private val counter = "<title>计数</title>\n<main data-size=\"medium\"><b>0</b><button>+</button></main>\n<script>n()</script>"
  private var pages = true
  private fun pageAuthor(model: CardModel, scope: kotlinx.coroutines.CoroutineScope, told: MutableList<String> = mutableListOf()) =
    WebAuthor(web,{ CardModel { _,_ -> doc } },{ listOf(CardModel { _,_ -> logic }) },scope,page = { PageAuthor(model,emptyList()) { "[$it]" } },pages = { pages }) { _,said -> told += said }

  @Test fun aPageIsOneAnswerAndAnEditKeepsWhatWasEntered() = runTest {
    val model = Streaming(listOf(counter))
    val author = pageAuthor(model,backgroundScope)
    val id = author.request("计数器",null,CardPlacement.FEED).getString("id")
    testScheduler.runCurrent()
    val row = web.get(id)!!
    val first = row.getString("revision")
    assertEquals(listOf("计数器"),model.inputs)
    assertEquals(listOf(WebCards.PAGE,"计数","medium","n()"),listOf("format","title","size","script").map { row.getJSONObject("card").getString(it) })
    assertFalse("nothing waits for behavior",web.unattached(row))
    web.state(id,first,JSONObject().put("n","3").put("old","x"))
    web.state(id,first,JSONObject().put("old",JSONObject.NULL))
    // A source it asked for is known while it is closed, and that is no new version of the card.
    web.amend(id,first,"needs",JSONObject("{\"device.battery\":{\"source\":\"device.battery\",\"args\":{}}}"))
    assertEquals(first,web.get(id)!!.getString("revision"))
    model.pieces = listOf(counter.replace("<b>","<p data-unmet>不能响铃</p><b>"))
    author.request("加上响铃",id,null)
    testScheduler.runCurrent()
    assertEquals("[edit.txt]\nThe page:\n"+counter+"\n\nThe request: 加上响铃",model.inputs[1])
    val card = web.get(id)!!
    assertNotEquals(first,card.getString("revision"))
    assertEquals("""{"n":"3"}""",card.getJSONObject("state").toString())
    web.record(id,card.getString("revision"),"status",JSONObject().put("phase","ready").put("message","已显示"))
    val receipt = feed(id).getJSONObject("request")
    assertEquals("applied",receipt.getString("status"))
    assertTrue(receipt.getString("reason").endsWith("未能满足：[\"不能响铃\"]"))
    // Home comes back with it, and with what was entered.
    val again = FeedRepository(RuntimeEnvironment.getApplication(),emptyList()).web.get(id)!!
    assertEquals(card.getJSONObject("card").toString(),again.getJSONObject("card").toString())
    assertEquals("3",again.getJSONObject("state").getString("n"))
    // The same page again is no change.
    author.request("再来",id,null)
    testScheduler.runCurrent()
    assertEquals("unchanged",feed(id).getJSONObject("request").getString("status"))
    // An empty page is no card. The one before stays.
    model.pieces = listOf("<main></main>")
    author.request("删光",id,null)
    testScheduler.runCurrent()
    assertEquals(card.getString("revision"),web.get(id)!!.getString("revision"))
    assertEquals("模型没有写出卡片，请重试",shown(id)!!.failure)
  }

  /** 23 December, 12:14: "make X", and at once "change it". The change went to the older card, the only one in view. */
  @Test fun whatIsSaidRightAfterANewCardIsAboutThatCard() = runTest {
    val model = Streaming(listOf(counter))
    val cards = org.agentos.agent.home.cards.LiveCards(repo,{ CardModel { _,_ -> doc } },{ listOf(CardModel { _,_ -> logic }) },{ it },{},backgroundScope,
      kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),webPage = { PageAuthor(model,emptyList()) { "[$it]" } },webPages = { true },replay = { _,_,_,_ -> })
    val panels = org.agentos.agent.home.assistant.TakuLivePanels(cards,repo,{},{},{ null })
    fun id(answer: String) = JSONObject(answer).getString("id")
    val old = id(panels.operation("create","旧的","feed"))
    testScheduler.runCurrent()
    val before = web.get(old)!!.getString("revision")
    val view = web.mount(old,before) {}
    assertEquals(setOf(old),web.visibleFeed())
    val made = id(panels.operation("create","新的","feed"))
    testScheduler.runCurrent()
    assertNotNull(web.get(made))
    // Still on its way: one card, from all that was said, and the older one is not touched.
    val gate = CompletableDeferred<Unit>()
    val slow = Streaming(listOf(counter),gate,model.inputs)
    val late = org.agentos.agent.home.cards.LiveCards(repo,{ CardModel { _,_ -> doc } },{ listOf(CardModel { _,_ -> logic }) },{ it },{},backgroundScope,
      kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),webPage = { PageAuthor(slow,emptyList()) { "[$it]" } },webPages = { true },replay = { _,_,_,_ -> })
    val live = org.agentos.agent.home.assistant.TakuLivePanels(late,repo,{},{},{ null })
    val next = id(live.operation("create","番茄钟","feed"))
    testScheduler.runCurrent()
    assertTrue(web.arriving(next))
    assertEquals(next,id(live.operation("edit","改成蓝色")))
    testScheduler.runCurrent()
    assertEquals("番茄钟\n改成蓝色",model.inputs.last())
    assertTrue(live.done().contains("still being written"))
    assertThrows(org.agentos.live.skydive.SkydiveRejected::class.java) { live.operation("place","page") }
    gate.complete(Unit)
    testScheduler.runCurrent()
    assertEquals("accepted once and written once",1,store.liveCards().count { it.first == next })
    assertEquals("submitted",feed(next).getJSONObject("request").getString("status"))
    assertEquals(before,web.get(old)!!.getString("revision"))
    // It is there: the order is the one there was, the card in view.
    assertEquals(old,id(live.operation("edit","放大")))
    testScheduler.runCurrent()
    view.close()
  }

  @Test fun aNamedCardIsMeantEvenWhileANewOneIsBeingWritten() = runTest {
    val gate = CompletableDeferred<Unit>()
    var model = Streaming(listOf(counter))
    val cards = org.agentos.agent.home.cards.LiveCards(repo,{ CardModel { _,_ -> doc } },{ listOf(CardModel { _,_ -> logic }) },{ it },{},backgroundScope,
      kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),webPage = { PageAuthor(model,emptyList()) { "[$it]" } },webPages = { true },replay = { _,_,_,_ -> })
    val shaping = CardShaping(RuntimeEnvironment.getApplication(),repo,backgroundScope)
    val panels = org.agentos.agent.home.assistant.TakuLivePanels(cards,repo,{},{},{ null })
    val old = JSONObject(panels.operation("create","旧的","feed")).getString("id")
    testScheduler.runCurrent()
    model = Streaming(listOf(counter),gate)
    val next = JSONObject(panels.operation("create","番茄钟","feed")).getString("id")
    testScheduler.runCurrent()
    assertEquals(old,JSONObject(panels.operation("edit","放大",named="计数")).getString("id"))
    testScheduler.runCurrent()
    assertTrue(web.arriving(next))
    assertNull(shaping.notice)
    // Undo right after "make X" stops X, and the screen says so.
    panels.undo()
    testScheduler.runCurrent()
    assertNull(repo.card(next))
    assertEquals(CardWords.of(RuntimeEnvironment.getApplication()).stopped,shaping.notice)
    assertNotNull(web.run(old))
  }

  /** What happened on the phone on 23 December at 12:14: "undo" while an edit was still being written. */
  @Test fun aRequestThatIsStoppedSaysSoInItsReceipt() = runTest {
    fun receipt(id: String) = feed(id).let { it.optJSONObject("request") ?: it }.getString("status")
    val model = Streaming(listOf(counter))
    val id = pageAuthor(model,backgroundScope).request("计数器",null,CardPlacement.FEED).getString("id")
    testScheduler.runCurrent()
    val before = web.get(id)!!.getString("revision")
    val never = CardModel { _,_ -> kotlinx.coroutines.awaitCancellation() }
    val author = pageAuthor(never,backgroundScope)
    author.request("改标题",id,null)
    testScheduler.runCurrent()
    assertEquals("accepted",receipt(id))
    repo.webOperation("feed/undo",JSONObject().put("id",id),FeedOrigin.GUI)
    testScheduler.runCurrent()
    assertEquals("cancelled",receipt(id))
    assertNull(web.run(id))
    assertEquals(before,web.get(id)!!.getString("revision"))
    // Another request in its place is what the receipt is about.
    author.request("改标题",id,null)
    testScheduler.runCurrent()
    author.request("再改",id,null)
    testScheduler.runCurrent()
    assertEquals("accepted",receipt(id))
    // A new card that is taken away before there is one.
    val fresh = author.request("新的",null,CardPlacement.FEED).getString("id")
    testScheduler.runCurrent()
    repo.remove(fresh,FeedOrigin.GUI)
    testScheduler.runCurrent()
    assertEquals("cancelled",receipt(fresh))
    // Something that gives up by itself was not stopped by anybody.
    val gone = pageAuthor(CardModel { _,_ -> throw java.util.concurrent.CancellationException("gone") },backgroundScope).request("新的",null,CardPlacement.FEED).getString("id")
    testScheduler.runCurrent()
    assertEquals("failed",receipt(gone))
  }

  @Test fun aReceiptOfAChangedPageDoesNotSpeakOfItsLooks() = runTest {
    val model = Streaming(listOf(counter))
    val author = pageAuthor(model,backgroundScope)
    val id = author.request("计数器",null,CardPlacement.FEED).getString("id")
    testScheduler.runCurrent()
    model.pieces = listOf(counter.replace("+","加一"))
    author.request("按钮写加一",id,null)
    testScheduler.runCurrent()
    web.record(id,web.get(id)!!.getString("revision"),"status",JSONObject().put("phase","ready").put("message","已显示"))
    val receipt = feed(id).getJSONObject("request")
    assertEquals("applied",receipt.getString("status"))
    assertEquals("卡片已改写，外观未比对 · 已显示",receipt.getString("reason"))
  }

  @Test fun theSwitchIsForNewCardsAndEveryCardStaysWhatItIs() = runTest {
    val model = Streaming(listOf(counter))
    val author = pageAuthor(model,backgroundScope)
    suspend fun make(prompt: String, id: String? = null) = author.request(prompt,id,CardPlacement.FEED).getString("id").also { testScheduler.runCurrent() }
    fun format(id: String) = web.get(id)!!.getJSONObject("card").getString("format")
    val page = make("a")
    pages = false
    val old = make("b")
    assertEquals(listOf(WebCards.PAGE,"taku-web-1"),listOf(format(page),format(old)))
    model.pieces = listOf(counter.replace("0","1"))
    make("c",page)
    pages = true
    make("d",old)
    assertEquals(listOf(WebCards.PAGE,"taku-web-1"),listOf(format(page),format(old)))
    assertEquals(2,model.inputs.size)
  }

  @Test fun aLostAnswerIsAskedForAgainAndThreeAreEnough() = runTest {
    var asked = 0
    val author = pageAuthor(CardModel { _,_ -> if (asked++ == 0) throw java.io.IOException("lost") else counter },backgroundScope)
    val id = author.request("a",null,CardPlacement.FEED).getString("id")
    testScheduler.advanceTimeBy(1_000)
    assertNotNull(web.get(id))
    asked = 0
    val never = pageAuthor(CardModel { _,_ -> asked++; throw java.io.IOException("lost") },backgroundScope).request("a",null,CardPlacement.FEED).getString("id")
    testScheduler.advanceTimeBy(5_000)
    assertEquals(3,asked)
    assertNull(web.get(never))
    assertEquals("连不上模型，请检查网络或模型设置",feed(never).getString("failure"))
  }

  @Test fun anAgentIsToldWhatAPageCannotDoYetAndCannotWriteOne() = runTest {
    val id = pageAuthor(Streaming(listOf(counter)),backgroundScope).request("a",null,CardPlacement.FEED).getString("id")
    testScheduler.runCurrent()
    val card = web.get(id)!!.getJSONObject("card")
    assertEquals("<main data-size=\"medium\"><b>0</b><button>+</button></main>",feed(id).getJSONObject("card").getString("html"))
    for ((method,with) in mapOf("feed/action" to "actionId","feed/input" to "values","feed/timer" to "key")) {
      val refused = assertThrows(FeedException::class.java) { web.call(method,JSONObject().put("id",id).put(with,JSONObject())) }
      assertEquals("NOT_AVAILABLE",refused.code)
    }
    assertEquals("INVALID_CARD",assertThrows(FeedException::class.java) { web.call("feed/write",JSONObject().put("card",card)) }.code)
  }

  @Test fun aPageOpensOnlyWhatHomeCanCheck() = runTest {
    val id = pageAuthor(Streaming(listOf(counter)),backgroundScope).request("a",null,CardPlacement.FEED).getString("id")
    testScheduler.runCurrent()
    val now = web.get(id)!!.getString("revision")
    for (what in listOf("http://example.com","javascript://x","https://me:pw@example.com"))
      assertEquals(what,"UNAVAILABLE",assertThrows(FeedException::class.java) { web.effect(id,now,"open",what) }.code)
    assertEquals("CONFLICT",assertThrows(FeedException::class.java) { web.effect(id,"another","share","x") }.code)
    web.effect(id,now,"share","你好")
    val sheet = org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
    assertEquals(android.content.Intent.ACTION_CHOOSER,sheet.action)
    assertEquals(1,web.get(id)!!.getJSONArray("completed").length())
  }

  /** host.js does not ask for one, but a page can change what host.js runs on. */
  @Test fun aPageThatAsksForAnUnknownSourceIsRefusedAndHomeStaysUp() = runTest {
    val activity = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).get()
    val controller = org.agentos.agent.home.ui.HomeController(activity,repo,org.agentos.agent.home.ui.ReactCardPool(activity),backgroundScope)
    val id = pageAuthor(Streaming(listOf(counter)),backgroundScope).request("a",null,CardPlacement.FEED).getString("id")
    testScheduler.runCurrent()
    val view = org.agentos.agent.home.ui.WebCardView(activity,repo.card(id)!!,controller,0,0) {}
    var uncaught: Throwable? = null
    val before = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { _,error -> uncaught = error }
    try {
      assertTrue(view.page(JSONObject().put("event","watch").put("name","x").put("source","no.such").put("args",JSONObject())))
      kotlinx.coroutines.runBlocking { view.following.values.toList().forEach { it.join() } }
    } finally { Thread.setDefaultUncaughtExceptionHandler(before) }
    uncaught?.let { throw AssertionError("Home would have gone down",it) }
    assertTrue(view.following.isEmpty())
  }

  private fun mounted(scope: kotlinx.coroutines.CoroutineScope, run: () -> Unit): Pair<String,org.agentos.agent.home.ui.WebCardView> {
    val activity = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).get()
    val controller = org.agentos.agent.home.ui.HomeController(activity,repo,org.agentos.agent.home.ui.ReactCardPool(activity),scope)
    val id = pageAuthor(Streaming(listOf(counter)),scope).request("a",null,CardPlacement.FEED).getString("id")
    run()
    return id to org.agentos.agent.home.ui.WebCardView(activity,repo.card(id)!!,controller,0,0) {}
  }

  /** The list of sources comes from the assistant. When that is not there, the card says so and Home goes on. */
  @Test fun aPageMountedWithoutTheAssistantFailsAloneAndMayTryAgain() = runTest {
    val asked = java.util.Collections.synchronizedList(mutableListOf<Thread>())
    store.close()
    store = FeedStore(RuntimeEnvironment.getApplication())
    repo = FeedRepository(RuntimeEnvironment.getApplication(),emptyList(),reviewDocument = { if (it.has("page")) plain(it.getString("page")) else JSONObject().put("text","").put("targets",JSONArray()) },
      loadSources = { asked += Thread.currentThread(); throw org.agentos.agent.home.assistant.GatewayException("GATEWAY_UNAVAILABLE","gone") })
    web = repo.web
    mode(true)
    val packages = org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication().packageManager)
    packages.installPackage(android.content.pm.PackageInfo().apply {
      packageName = WebPreview.PACKAGE
      applicationInfo = android.content.pm.ApplicationInfo().apply { packageName = WebPreview.PACKAGE; uid = 12345 }
    })
    val (id,view) = mounted(backgroundScope) { testScheduler.runCurrent() }
    fun set(name: String, value: Any) = view.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(view,value)
    val parent = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
    parent.setContentView(view)
    asked.clear()
    set("made",true)
    val name = android.content.ComponentName(WebPreview.PACKAGE,"${WebPreview.PACKAGE}.CardService")
    org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(name,android.os.Binder())
    repeat(2) { round ->
      set("bound",true)
      view.onServiceConnected(name,android.os.Binder())
      val until = System.currentTimeMillis()+5000
      while (System.currentTimeMillis() < until && web.get(id)!!.optJSONObject("status")?.optString("phase") != listOf("reconnecting","failed")[round]) {
        Thread.sleep(20)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
      }
      assertEquals(listOf("reconnecting","failed")[round],web.get(id)!!.getJSONObject("status").getString("phase"))
    }
    assertEquals("未连接：暂时连不上助理，请重新打开卡片",web.get(id)!!.getJSONObject("status").getString("message"))
    assertEquals(2,asked.size)
    assertTrue("never on the main thread",asked.none { it === android.os.Looper.getMainLooper().thread })
  }

  /** The assistant's sources: any number of streams, and three single readings at once, as in GatewayAdmission. */
  private class Sources : android.content.ContentProvider() {
    val room = java.util.concurrent.Semaphore(3)
    /** Readings of the source "slow" end when this opens. */
    val slow = java.util.concurrent.CountDownLatch(1)
    val reads: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
    var status = "ok"
    val open: MutableMap<String,java.io.PipedOutputStream> = java.util.concurrent.ConcurrentHashMap()
    override fun call(method: String, arg: String?, extras: android.os.Bundle?): android.os.Bundle {
      val p = JSONObject(arg!!)
      val reading = JSONObject().put("status",status).put("value",JSONObject().put("n",1)).put("observedAt",System.currentTimeMillis())
        .put("source",JSONObject().put("id",p.optString("source")).put("provider","Android"))
      val result = when (method) {
        "sources/close" -> JSONObject().also { open.remove(p.getString("lease"))?.close() }
        "sources/read" -> if (!room.tryAcquire()) null else try { reads += p.getString("source"); if (p.getString("source") == "slow") slow.await() else Thread.sleep(20); reading } finally { room.release() }
        "sources/watch" -> {
          val lease = java.util.UUID.randomUUID().toString()
          val out = java.io.PipedOutputStream()
          val uri = android.net.Uri.parse("content://org.agentos.assistant.agent-gateway/source-events/$lease")
          org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication().contentResolver).registerInputStream(uri,java.io.PipedInputStream(out,8192))
          out.write((JSONObject().put("observation",reading).toString()+"\n").toByteArray())
          out.flush()
          open[lease] = out
          JSONObject().put("lease",lease).put("streamUri",uri.toString())
        }
        // Home also asks for its conversations here.
        else -> null
      }
      return android.os.Bundle().apply {
        putString("result",(if (result == null) JSONObject().put("ok",false).put("code","BUSY") else JSONObject().put("ok",true).put("result",result)).toString())
      }
    }
    override fun onCreate() = true
    override fun query(a: android.net.Uri,b: Array<String>?,c: String?,d: Array<String>?,e: String?) = null
    override fun getType(uri: android.net.Uri) = null
    override fun insert(uri: android.net.Uri, values: android.content.ContentValues?) = null
    override fun delete(uri: android.net.Uri, a: String?, b: Array<String>?) = 0
    override fun update(uri: android.net.Uri, v: android.content.ContentValues?, a: String?, b: Array<String>?) = 0
  }
  private fun soon(what: String, now: () -> Any? = { "" }, until: () -> Boolean) {
    val end = System.currentTimeMillis()+5000
    while (!until()) {
      if (System.currentTimeMillis() > end) throw AssertionError("$what ${now()}")
      Thread.sleep(10)
      org.robolectric.shadows.ShadowLooper.idleMainLooper()
    }
  }
  /** A page on screen, on a phone whose directory holds this many sources. */
  private fun watching(count: Int, scope: kotlinx.coroutines.CoroutineScope, run: () -> Unit): Pair<Sources,org.agentos.agent.home.ui.WebCardView> {
    sources = JSONArray((1..count).map { JSONObject().put("id","s$it").put("provider","Android").put("label","S$it").put("modes",JSONArray(listOf("watch","read"))) })
    val phone = Sources().also { org.robolectric.shadows.ShadowContentResolver.registerProviderInternal("org.agentos.assistant.agent-gateway",it) }
    val view = mounted(scope,run).second
    org.robolectric.Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup().get().setContentView(view)
    return phone to view
  }
  private fun org.agentos.agent.home.ui.WebCardView.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }
  /** Lets a card start: Robolectric hides the window, and without the renderer only a card without a page starts. */
  private fun org.agentos.agent.home.ui.WebCardView.show() {
    rootView.parent.let { it.javaClass.getMethod("dispatchAppVisibility",Boolean::class.java).invoke(it,true) }
    field("nativeOnly").set(this,true)
  }
  private fun org.agentos.agent.home.ui.WebCardView.watch(n: Int, once: Boolean = false) =
    page(JSONObject().put("event","watch").put("name","s$n").put("source","s$n").put("args",JSONObject()).put("once",once))
  private fun org.agentos.agent.home.ui.WebCardView.heard(): Map<String,String> =
    (field("ledger").get(this) as JSONObject).let { all -> all.keys().asSequence().associateWith { all.getJSONObject(it).getString("status") } }

  @Test fun aPageMayWatchEverySourceThereIs() = runTest {
    val (phone,view) = watching(27,backgroundScope) { testScheduler.runCurrent() }
    (1..27).forEach { view.watch(it) }
    soon("a reading of each",{ view.heard() }) { view.heard().size == 27 && view.heard().values.all { it == "ok" } }
    assertEquals(27,phone.open.size)
    view.stop()
    soon("every stream is closed") { phone.open.isEmpty() }
  }

  @Test fun singleReadingsAskedForTogetherTakeTurns() = runTest {
    val (_,view) = watching(12,backgroundScope) { testScheduler.runCurrent() }
    (1..12).forEach { view.watch(it,true) }
    soon("a reading of each") { view.heard().size == 12 }
    assertEquals(setOf("ok"),view.heard().values.toSet())
  }

  @Test fun whatIsDroppedOrReplacedIsClosedWithoutWaitingForItsNextReading() = runTest {
    val (phone,view) = watching(2,backgroundScope) { testScheduler.runCurrent() }
    view.watch(1)
    soon("open",{ "${phone.open.size} ${view.heard()} ${view.following}" }) { phone.open.size == 1 && view.heard()["s1"] == "ok" }
    val first = phone.open.keys.single()
    view.watch(1)
    soon("replaced") { phone.open.size == 1 && first !in phone.open }
    view.page(JSONObject().put("event","unwatch").put("name","s1"))
    soon("dropped") { phone.open.isEmpty() }
    assertTrue(view.following.isEmpty())
  }

  @Test fun aReadingThatIsDoneGivesWayBeforeAWatch() = runTest {
    val (_,view) = watching(65,backgroundScope) { testScheduler.runCurrent() }
    (1..64).forEach { view.watch(it,once = it == 5) }
    soon("all read") { view.heard().size == 64 && view.following["s5"]?.isActive != true }
    view.watch(65)
    assertFalse("s5" in view.following)
    assertEquals(64,view.following.size)
    view.stop()
  }

  /** The sheet and an agent both allow sources one after another, and every card on screen hears of each. */
  @Test fun grantsInARowRestartACardOnceAfterTheLast() = runTest {
    val (_,view) = watching(3,backgroundScope) { testScheduler.runCurrent() }
    fun wait(ms: Long) = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ms))
    (1..3).forEach { view.watch(it) }
    soon("open") { view.heard().size == 3 }
    for (n in 1..3) {
      RuntimeEnvironment.getApplication().contentResolver.notifyChange(android.net.Uri.parse("content://org.agentos.assistant.agent-gateway/sources/grants/s$n"),null)
      wait(200)
      assertEquals("still running after grant $n",3,view.following.size)
    }
    wait(150)
    assertTrue(view.following.isEmpty())
  }

  @Test fun aCardStartsOnlyUnlockedAndAgainAfterAGrantWithItsRefusals() = runTest {
    val keyguard = org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication().getSystemService(android.app.KeyguardManager::class.java))
    keyguard.setIsDeviceLocked(true)
    val (_,view) = watching(1,backgroundScope) { testScheduler.runCurrent() }
    fun wait(ms: Long) = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ms))
    fun started() = view.field("started").getLong(view)
    view.show()
    wait(1000)
    assertEquals("locked",0L,started())
    keyguard.setIsDeviceLocked(false)
    wait(300)
    val first = started()
    assertTrue("unlocked",first > 0)

    view.watch(1)
    soon("open") { view.heard().size == 1 }
    val left = mapOf("s2" to JSONObject().put("source","s2").put("reason","no"))
    @Suppress("UNCHECKED_CAST") val refused = view.field("refused\$delegate").get(view) as androidx.compose.runtime.MutableState<Map<String,JSONObject>>
    refused.value = left
    RuntimeEnvironment.getApplication().contentResolver.notifyChange(android.net.Uri.parse("content://org.agentos.assistant.agent-gateway/sources/grants/s1"),null)
    wait(700)
    assertTrue("runs again",started() > first)
    assertEquals(left,refused.value)
  }

  @Test fun aGrantPutsOffTheSheetUntilTheCardHasAskedAgain() = runTest {
    val (phone,view) = watching(1,backgroundScope) { testScheduler.runCurrent() }
    phone.status = "needsConsent"
    fun wait(ms: Long) = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ms))
    fun sheet() = (view.field("sheet\$delegate").get(view) as androidx.compose.runtime.State<*>).value
    fun ask() { view.watch(1); soon("refused") { view.heard().size == 1 } }
    view.show()
    wait(300)
    ask()
    repeat(3) {
      RuntimeEnvironment.getApplication().contentResolver.notifyChange(android.net.Uri.parse("content://org.agentos.assistant.agent-gateway/sources/grants/s1"),null)
      wait(200)
      assertNull(sheet())
    }
    wait(300)
    ask()
    wait(450)
    assertEquals("*",sheet())
  }

  @Test fun everyoneWhoReadsASourceOnceTakesTurns() {
    Sources().also { org.robolectric.shadows.ShadowContentResolver.registerProviderInternal("org.agentos.assistant.agent-gateway",it) }
    val gateway = org.agentos.agent.home.assistant.AgentGateway(RuntimeEnvironment.getApplication().contentResolver)
    val all = (1..12).map { n -> java.util.concurrent.CompletableFuture.supplyAsync { kotlinx.coroutines.runBlocking { gateway.read(JSONObject().put("source","s$n")) } } }
    assertEquals(setOf("ok"),all.map { it.get().getString("status") }.toSet())
  }

  @Test fun aPressIsAnsweredWhileReadingsHangAndOpensNothingLater() = runTest {
    val phone = Sources().also { org.robolectric.shadows.ShadowContentResolver.registerProviderInternal("org.agentos.assistant.agent-gateway",it) }
    val id = pageAuthor(Streaming(listOf(counter)),backgroundScope).request("a",null,CardPlacement.FEED).getString("id")
    testScheduler.runCurrent()
    val now = web.get(id)!!.getString("revision")
    val shadow = org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication())
    while (shadow.nextStartedActivity != null) { }
    val gateway = org.agentos.agent.home.assistant.AgentGateway(RuntimeEnvironment.getApplication().contentResolver)
    val hanging = (1..3).map { java.util.concurrent.CompletableFuture.supplyAsync({ kotlinx.coroutines.runBlocking { gateway.read(JSONObject().put("source","slow")) } },{ Thread(it).start() }) }
    soon("three hang") { phone.reads.size == 3 }
    val began = System.nanoTime()
    val refused = assertThrows(FeedException::class.java) { web.effect(id,now,"open","设置") }
    val took = (System.nanoTime()-began)/1_000_000
    assertEquals("busy is not a missing consent","UNAVAILABLE",refused.code)
    assertTrue("$took ms",took in 1900..3000)
    phone.slow.countDown()
    hanging.forEach { it.get() }
    Thread.sleep(200)
    assertEquals("what was given up is not asked later",listOf("slow","slow","slow"),phone.reads.toList())
    assertNull(shadow.nextStartedActivity)
    phone.status = "needsConsent"
    assertEquals("NEEDS_CONSENT",assertThrows(FeedException::class.java) { web.effect(id,now,"open","设置") }.code)
  }

  @Test fun aCardMayNeedAnyNumberOfSources() {
    sources = JSONArray((1..9).map { JSONObject().put("id","s$it").put("provider","Android").put("modes",JSONArray(listOf("watch","read"))).put("examples",JSONArray("[{},{}]"))
      .put("argsSchema",JSONObject().put("type","object").put("properties",JSONObject()).put("required",JSONArray()).put("additionalProperties",false)) })
    val needs = JSONObject().also { all -> (1..9).forEach { all.put("n$it",JSONObject().put("source","s$it").put("args",JSONObject())) } }
    web.call("feed/review",JSONObject().put("card",JSONObject(doc).put("needs",needs)))
  }

  @Test fun aPageThatIsReplacedHandsOverWhatItStoredLast() = runTest {
    val model = Streaming(listOf(counter))
    val author = pageAuthor(model,backgroundScope)
    val id = author.request("计数器",null,CardPlacement.FEED).getString("id")
    testScheduler.runCurrent()
    fun revision() = web.get(id)!!.getString("revision")
    val first = revision()
    model.pieces = listOf(counter.replace("<b>","<b title=\"2\">"))
    author.request("大一点",id,null)
    testScheduler.runCurrent()
    val second = revision()
    assertNotEquals(first,second)
    web.state(id,first,JSONObject().put("n","7"))
    assertEquals("7",web.state(id,second).getJSONObject("values").getString("n"))
    assertThrows("it reads nothing any more",FeedException::class.java) { web.state(id,first) }
    model.pieces = listOf(counter.replace("<b>","<b title=\"3\">"))
    author.request("再大一点",id,null)
    testScheduler.runCurrent()
    assertThrows("only the one just replaced",FeedException::class.java) { web.state(id,first,JSONObject().put("n","8")) }
  }

  @Test fun aPageThatAsksWithoutEndIsToldWhatItLost() = runTest {
    val (_,view) = watching(65,backgroundScope) { testScheduler.runCurrent() }
    val told = mutableListOf<JSONObject>()
    view.field("endpoint").set(view,android.os.Messenger(android.os.Handler(android.os.Looper.getMainLooper()) { m -> m.data.getString("json")?.let { told += JSONObject(it) }; true }))
    (1..65).forEach { view.watch(it) }
    assertEquals(64,view.following.size)
    soon("it is told") { told.any { it.optString("name") == "s1" && it.getJSONObject("value").getString("status") == "unavailable" } }
    view.stop()
  }

  /** The assistant's gateway, as far as opening a conversation needs it. */
  private class Assistant : android.content.ContentProvider() {
    var main: String? = "main"
    var draft = ""
    var failure: String? = null
    var gate: java.util.concurrent.CountDownLatch? = null
    val calls: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
    private var revision = 1
    /** Draft writes that find another revision than the one they read. */
    var conflicts = 0
    override fun call(method: String, arg: String?, extras: android.os.Bundle?): android.os.Bundle {
      calls += method
      gate?.await()
      val p = JSONObject(arg ?: "{}")
      val code = failure ?: if (method == "composer/write" && conflicts-- > 0) "DRAFT_REVISION_CONFLICT" else null
      if (code != null) return android.os.Bundle().apply { putString("result",JSONObject().put("ok",false).put("code",code).put("message","no").toString()) }
      val result = when (method) {
        "readMainThread" -> JSONObject().put("threadId",main ?: JSONObject.NULL)
        "createThread" -> JSONObject().put("thread",JSONObject().put("id","made"))
        "setMainThread" -> JSONObject().also { main = p.getString("threadId") }
        else -> {
          if (method != "composer/read") { draft = p.getString("text"); revision++ }
          JSONObject().put("threadId",p.getString("threadId")).put("revision","$revision").put("text",draft).put("attachments",JSONArray()).put("pendingReceipts",JSONArray())
        }
      }
      return android.os.Bundle().apply { putString("result",JSONObject().put("ok",true).put("result",result).toString()) }
    }
    override fun onCreate() = true
    override fun query(a: android.net.Uri,b: Array<String>?,c: String?,d: Array<String>?,e: String?) = null
    override fun getType(uri: android.net.Uri) = null
    override fun insert(uri: android.net.Uri, values: android.content.ContentValues?) = null
    override fun delete(uri: android.net.Uri, a: String?, b: Array<String>?) = 0
    override fun update(uri: android.net.Uri, v: android.content.ContentValues?, a: String?, b: Array<String>?) = 0
  }
  private fun assistant() = Assistant().also { org.robolectric.shadows.ShadowContentResolver.registerProviderInternal("org.agentos.assistant.agent-gateway",it) }
  /** The next conversation that was opened. Making a card opens its place in Home, which is not one. */
  private fun opened(): android.content.Intent? {
    while (true) {
      val next = org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity ?: return null
      if (next.hasExtra("threadId")) return next
    }
  }

  @Test fun aQuestionGoesIntoTheMainConversationBelowWhatIsAlreadyThere() = runTest {
    val assistant = assistant()
    val id = pageAuthor(Streaming(listOf(counter)),backgroundScope).request("a",null,CardPlacement.FEED).getString("id")
    testScheduler.runCurrent()
    val now = web.get(id)!!.getString("revision")
    web.effect(id,now,"ask","明天穿什么")
    assertEquals("main",opened()!!.getStringExtra("threadId"))
    assertEquals("明天穿什么",assistant.draft)
    assertFalse("createThread" in assistant.calls)
    web.effect(id,now,"ask","明天穿什么")
    assertEquals("the same question is there once","明天穿什么",assistant.draft)
    assistant.draft = "没写完的话"
    assistant.conflicts = 1
    web.effect(id,now,"ask","明天穿什么")
    assertEquals("没写完的话\n\n明天穿什么",assistant.draft)
    assistant.draft = "长".repeat(16_000)
    assistant.calls.clear()
    web.effect(id,now,"ask","明天穿什么")
    assertEquals("the long one is set aside, not cut",listOf("readMainThread","composer/read","composer/handoff"),assistant.calls.toList())
    // None yet, and one that is gone.
    for (none in listOf("",null)) {
      assistant.main = none
      assistant.draft = ""
      web.effect(id,now,"ask","明天穿什么")
      assertEquals("made",assistant.main)
    }
  }

  @Test fun aSecondPressOpensNothingMoreAndAFailureSaysWhy() = runTest {
    val assistant = assistant()
    val gate = java.util.concurrent.CountDownLatch(1)
    assistant.gate = gate
    val id = pageAuthor(Streaming(listOf(counter)),backgroundScope).request("a",null,CardPlacement.FEED).getString("id")
    testScheduler.runCurrent()
    val now = web.get(id)!!.getString("revision")
    fun shown() = web.status(web.get(id)!!)
    val first = kotlin.concurrent.thread { runCatching { web.effect(id,now,"ask","问") } }
    while (assistant.calls.isEmpty()) Thread.sleep(5)
    assertEquals(true,shown()?.opening)
    assertEquals("opening",feed(id).getJSONObject("ask").getString("status"))
    assertEquals("BUSY",assertThrows(FeedException::class.java) { web.effect(id,now,"ask","问") }.code)
    gate.countDown()
    // The conversation is started on the main thread, which is this one.
    while (first.isAlive) { org.robolectric.shadows.ShadowLooper.idleMainLooper(); Thread.sleep(5) }
    assertNotNull(opened())
    assertNull("one conversation",opened())
    assertNotEquals(true,shown()?.opening)
    assistant.failure = "RUNTIME_UNAVAILABLE"
    assertThrows(FeedException::class.java) { web.effect(id,now,"ask","问") }
    assertEquals("助理暂时不可用（RUNTIME_UNAVAILABLE）",shown()?.notOpened)
    assertEquals("failed",feed(id).getJSONObject("ask").getString("status"))
    assertNull(opened())
    assistant.failure = null
    web.effect(id,now,"ask","问")
    assertNull(shown()?.notOpened)
  }

  @Test fun allowingEverythingSaysWhatWasNotAllowed() {
    sources = JSONArray("""[{"id":"a"},{"id":"b"},{"id":"s","scoped":true}]""")
    fun need(source: String, args: String = "{}") = JSONObject().put("source",source).put("args",JSONObject(args))
    val asked = linkedMapOf("a1" to need("a"),"a2" to need("a","{\"x\":1}"),"b" to need("b"),"s1" to need("s","{\"n\":1}"),"s2" to need("s","{\"n\":2}"))
    val granted = mutableListOf<String>()
    val failed = web.allow(asked) {
      assertEquals("grant",it.getString("operation"))
      if (it.getString("source") == "b") throw java.io.IOException("offline")
      granted += it.getString("source")+it.getJSONObject("args")
    }
    assertEquals(listOf("a{\"x\":1}","s{\"n\":2}"),granted)
    assertEquals(listOf("b","s1"),failed.keys.toList())
    assertTrue(failed.getValue("b").getString("reason").contains("offline"))
    assertTrue(web.allow(asked - "b" - "s1") {}.isEmpty())
    // A scope that is missing and a source that is not there are reasons too, never an exception.
    val odd = web.allow(linkedMapOf("s1" to JSONObject().put("source","s"),"s2" to need("s","{\"n\":2}"),"x" to need("gone"))) {}
    assertEquals(listOf("s1","x"),odd.keys.toList())
    assertTrue(odd.values.all { it.getString("reason").isNotEmpty() })
  }

  @Test fun theConsentSheetOpensByItselfOnceForEachVersionThatWasAskedFor() = runTest {
    val model = Streaming(listOf(counter))
    val author = pageAuthor(model,backgroundScope)
    val id = author.request("a",null,CardPlacement.FEED).getString("id")
    testScheduler.runCurrent()
    val first = web.get(id)!!.getString("revision")
    assertTrue(web.offersConsent(id,first))
    assertFalse(web.offersConsent(id,first))
    model.pieces = listOf(counter.replace("计数","次数"))
    author.request("改标题",id,null)
    testScheduler.runCurrent()
    val second = web.get(id)!!.getString("revision")
    assertFalse("a version that is gone",web.offersConsent(id,first))
    assertTrue(web.offersConsent(id,second))
    // After a restart of Home nothing was just asked for.
    mode(false); mode(true)
    assertFalse(web.offersConsent(id,second))
  }

  /** The lines are the ones the prompt was measured with, by rig/directory.py. */
  @Test fun aSourceIsOneLine() {
    val battery = JSONObject("{\"id\":\"device.battery\",\"title\":\"电池\",\"examples\":[{\"percent\":72}],\"argsSchema\":{\"properties\":{\"day\":{\"description\":\"which day.\"}},\"required\":[\"day\"]},"+
      "\"valueSchema\":{\"description\":\"the battery\",\"properties\":{\"percent\":{\"type\":\"number\",\"title\":\"电量\"}}},\"display\":{\"fields\":[{\"path\":\"/percent\",\"unit\":\"%\"}]}}")
    val query = JSONObject("{\"id\":\"memory.query\",\"title\":\"记忆\",\"examples\":[[]],\"argsSchema\":{\"properties\":{\"kind\":{\"const\":\"day\"}}},"+
      "\"valueSchema\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"properties\":{\"state\":{\"type\":\"integer\",\"oneOf\":[{\"const\":3,\"title\":\"播放中\"}]}}}}}")
    assertEquals("device.battery (电池: the battery) {\"percent\":72} percent 电量 %. Args day (required): which day.\nmemory.query (记忆) [] Args kind (optional) = \"day\".",
      PageAuthor.sources(listOf(query,battery)))
  }

  @Test fun aSavedListWithoutTheAuthorOfPagesHasTheDefaultOne() {
    val saved = JSONArray(AuthorRoute.defaults.filter { it.role != AuthorRoute.PAGE }.map { it.json() })
    assertEquals(AuthorRoute.defaults,AuthorRoute.parse(AuthorRoute.withPage(JSONArray(saved.toString()))))
    val own = AuthorRoute.page.copy(model="a/b")
    assertEquals(own,AuthorRoute.parse(AuthorRoute.withPage(saved.put(own.json()))).last())
  }

  @Test fun oneSettingNamesTheAuthorsOfBothRoles() {
    val defaults = JSONArray(AuthorRoute.defaults.map { it.json() })
    assertEquals(AuthorRoute.defaults,AuthorRoute.parse(JSONArray(defaults.toString())))
    fun with(at: Int, key: String, value: Any?) = JSONArray(defaults.toString()).apply { getJSONObject(at).put(key,value ?: JSONObject.NULL) }
    assertEquals("a/b",AuthorRoute.parse(with(3,"model","a/b"))[3].model)
    assertTrue("withdrawn, and one word away",AuthorRoute.defaults.none { it.components } && AuthorRoute.parse(with(2,"components",true))[2].components)
    assertNull(AuthorRoute.parse(with(2,"patienceMs",null))[2].patienceMs)
    for (bad in listOf(with(4,"reply","html"),with(4,"components",true),with(2,"reply","text"),with(2,"role","behavior"),with(2,"patienceMs",60_000),with(2,"structured",true),
      with(0,"reply","json"),JSONArray(defaults.toString()).apply { remove(0) },JSONArray()))
      assertThrows(Exception::class.java) { AuthorRoute.parse(bad) }
  }
}
