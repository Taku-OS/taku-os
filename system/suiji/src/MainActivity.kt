package org.agentos.suiji

import android.app.Dialog
import android.os.*
import android.view.*
import android.widget.*
import org.agentos.design.*
import java.time.LocalDate

class MainActivity : Views() {
    val engine by lazy { Engine(applicationContext) }
    val voiceBook by lazy { VoiceBook(applicationContext) }
    var voiceEnabled=false
    var speakerDialog:Dialog?=null
    val db by lazy { store() }
    val root by lazy { FrameLayout(this) }
    val main = Handler(Looper.getMainLooper())
    val player by lazy { Playback(this) }
    var sheet: Dialog? = null
    var date = LocalDate.now()
    var journal = Journal(date)
    var state = State(false,false,false,false,0)
    var now = System.currentTimeMillis()
    var screen = "loading"
    var request = 0
    var active = false
    var unavailable = false
    val lineViews = mutableListOf<View>()
    var selected: Talk? = null
    var requestedLayer="default"
    var cited = emptyList<Int>()
    var query = ""
    var scroll: ScrollView? = null
    var months = 2
    val today get() = date == LocalDate.now()
    val gaps get() = journal.gaps(now)
    val dark get() = TakuTheme.isDark(this)

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        if (!Demo.enabled) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(root)
        window.insetsController?.setSystemBarsAppearance(if (dark) 0 else WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS)
        root.setBackgroundColor(canvas)
        root.addView(label("隨記", TakuText.TITLE_24,sub).apply { gravity=Gravity.CENTER })
        root.setOnApplyWindowInsetsListener { v,i ->
            val bars = i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            v.setPadding(bars.left,bars.top,bars.right,bars.bottom)
            i
        }
        onBackInvokedDispatcher.registerOnBackInvokedCallback(0) { back() }
        saved?.let {
            date = LocalDate.parse(it.getString("day"))
            screen = it.getString("screen") ?: "loading"
            restoreStart = it.getLong("start",-1)
        }
    }
    private var restoreStart = -1L
    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("day",date.toString())
        out.putString("screen",screen)
        out.putLong("start",selected?.start ?: -1)
        // Never place transcript or search text in framework saved state.
    }

    override fun onResume() {
        super.onResume()
        active = true
        JournalProvider.host = java.lang.ref.WeakReference(this)
        if (!unlocked()) { finish(); return }
        refresh(true)
    }
    override fun onPause() {
        active = false
        JournalProvider.host.clear()
        request++
        main.removeCallbacksAndMessages(null)
        speakerDialog?.dismiss()
        speakerDialog=null
        player.stop()
        sheet?.dismiss()
        root.removeAllViews()
        JournalProvider.screen = "closed"
        super.onPause()
    }

    fun refresh(initial: Boolean = false) {
        val token = request
        worker.execute {
            val result = runCatching {
                engine.schedule()
                val s = engine.status()
                engine.sync(initial)
                s
            }
            val saved = runCatching { db.days().isNotEmpty() }.getOrDefault(false)
            main.post {
                if (!active || !unlocked()) return@post
                unavailable = result.isFailure
                state = result.getOrDefault(state)
                now = if (Demo.enabled) LocalDate.now().start()+866*MIN else System.currentTimeMillis()
                if (request == token && (initial || screen == "day" && sheet == null)) {
                    if (initial && Demo.enabled && intent.hasExtra("screen")) {
                        screen = intent.getStringExtra("screen") ?: "day"
                        intent.removeExtra("screen")
                        if (screen == "past") date = date.minusDays(5)
                        if (screen == "search") query = "甘特 圖"
                        if (screen == "script") cited=listOf(2,3)
                    }
                    when {
                        screen == "first" && (!state.enabled || Demo.enabled) -> first()
                        screen == "loading" && !saved && !state.enabled && !unavailable -> first()
                        screen == "month" -> month()
                        screen == "search" -> search()
                        else -> loadDay(date,screen)
                    }
                }
                main.postDelayed({ refresh() },15000)
            }
        }
    }

    fun loadDay(target: LocalDate, next: String = "day") {
        val token = ++request
        val y = if (screen=="day" && date==target) scroll?.scrollY ?: 0 else 0
        worker.execute {
            val enrolled=runCatching { voiceBook.status().optBoolean("enabled") }.getOrDefault(false)
            val read = runCatching {
                if (!Demo.enabled) runCatching { engine.refreshAudio(db,target) }
                val monday = target.minusDays(target.dayOfWeek.value-1L)
                val week = (0..6).map { db.read(monday.plusDays(it.toLong())) }
                week.forEach { it.cards }
                week
            }
            main.post {
                if (!active || request!=token || !unlocked()) return@post
                val week = read.getOrElse { message("無法讀取紀錄"); return@post }
                voiceEnabled=enrolled
                date = target
                journal = week.first { it.date == date }
                if (next in listOf("note","script")) {
                    val talk = journal.talks.find { it.start == (selected?.start ?: restoreStart) }
                        ?: if (Demo.enabled) journal.cards.lastOrNull() else null
                    if (talk != null) {
                        selected = talk
                        detail(next=="script",requestedLayer=="raw")
                        requestedLayer="default"
                        return@post
                    }
                }
                day(week)
                scroll?.post { scroll?.scrollTo(0,y) }
                if (next=="sheet") listening()
            }
        }
    }

    fun page(name: String, content: View, scrolling: Boolean = true) {
        request++
        window.insetsController?.hide(WindowInsets.Type.ime())
        player.stop()
        root.removeAllViews()
        JournalProvider.screen = name
        JournalProvider.dark = dark
        JournalProvider.count = journal.cards.size
        JournalProvider.lines = selected?.lines?.size ?: 0
        val transition = name != screen
        screen = name
        scroll = if (scrolling) ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(content)
        } else null
        val v = scroll ?: content
        root.addView(v)
        if (transition) { v.alpha = 0f; v.animate().alpha(1f).setDuration(180).start() }
    }
    fun bar(home: Boolean = false) = row().apply {
        if (home) {
            val pill = TakuGlassView(context).apply {
                radiusDp = 18f
                addView(row().apply {
                    pad(10,0)
                    put(dot(state.recording,state.call),20,20)
                    put(label(if (unavailable) "無法連線" else state.label,TakuText.LABEL_14),WRAP,36,left=4)
                })
                tap { listening() }
            }
            put(pill,WRAP,36)
        } else put(icon(TakuIcon.CHEVRON_LEFT,"返回") { back() },48,48)
        space()
        put(icon(TakuIcon.SEARCH,"搜尋") { query=""; search() },48,48)
    }
    fun back() {
        if (screen == "day" && today || screen=="first" || screen=="loading") finish()
        else loadDay(if (screen=="day") LocalDate.now() else date)
    }
    fun message(text: String) = Toast.makeText(this,text,Toast.LENGTH_SHORT).show()
    fun command(op: String) {
        worker.execute {
            val result = runCatching { engine.status(op) }
            main.post {
                if (!active) return@post
                if (result.isFailure) { message("無法變更收音狀態"); return@post }
                state = result.getOrThrow()
                val reopen = sheet != null
                sheet?.dismiss()
                if (op=="stop") finish()
                else if (op!="start") loadDay(date,if (reopen) "sheet" else "day")
                else if (Demo.enabled) loadDay(date)
            }
        }
    }
    fun first() {
        page("first",col().apply {
            gravity = Gravity.BOTTOM
            setPadding(dp(24),0,dp(24),dp(110))
            put(label("讓手機幫你記住每天說過的話",TakuText.TITLE_28))
            put(label("開始後，手機會一直聽周圍的聲音，通話時改收通話。每段對話結束，時間線上就多一段。",TakuText.BODY_16_24,sub),top=16)
            put(label("錄音只存在這支手機，只要原音仍保留，就能從逐字稿核對。通知列隨時可以暫停。請先確認身邊的人都同意。",TakuText.BODY_16_24,sub),top=12)
            put(action("開始聽") { command("start") },h=52,top=24)
        },false)
    }
}
