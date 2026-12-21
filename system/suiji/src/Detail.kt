package org.agentos.suiji

import android.content.Context
import android.media.*
import android.net.Uri
import android.text.*
import android.view.*
import android.view.inputmethod.*
import android.widget.*
import org.agentos.design.*

fun MainActivity.detail(script: Boolean, showOriginal: Boolean=false) {
    val talk = selected ?: return
    lineViews.clear()
    val body = col().apply {
        pad(16,8)
        put(bar())
        put(label("${date.short()} 週${date.week()}　${talk.start.hm()}–${talk.end.hm()}　${if (talk.call) "通話" else "環境音"}",TakuText.BODY_14,sub),top=6)
        put(label(talk.note.title,TakuText.TITLE_24),top=6)
        put(row().apply {
            round(fill,12)
            pad(2)
            for (tab in listOf(false,true)) put(label(if (tab) "逐字稿" else "筆記",TakuText.LABEL_14).apply {
                gravity=Gravity.CENTER
                if (tab==script) round(paper,10)
                tap { cited=emptyList(); detail(tab) }
            },0,38,1f)
        },top=18)
    }
    if (script && !Demo.enabled) body.put(label(
        if (voiceEnabled) "重新辨識本段 · 點時間標記或改名" else "辨識我的聲音 · 未啟用",
        TakuText.LABEL_14,sub).apply {
        pad(4,12)
        tap { voiceOptions(talk) }
    })
    val card = col().apply { round(paper); pad(0,6) }
    body.put(card,top=12)
    var target: View? = null
    if (!script) {
        for (refs in talk.note.citations) {
            val words = talk.note.gist.ifBlank { refs.joinToString(" ") { talk.lines[it].text } }
            card.put(col().apply {
                pad(18,8)
                put(label(words,TakuText.BODY_16_24,sub))
                put(label(refs.joinToString(" ") { talk.lines[it].start.hm() },TakuText.EMPHASIS_12,colors.labelsQuaternary),top=3)
                tap { cited=refs; detail(true,true) }
            })
        }
        card.put(TakuDivider(this),top=8)
        card.put(label(if (talk.note.gist.isEmpty()) "手機上整理的原文摘錄" else "雲端模型整理的摘要，請核對原文",TakuText.BODY_14,sub).apply { pad(18,14) })
        body.put(hint("點一句要點，看它出自哪幾句話。"))
    } else {
        for ((i,l) in talk.lines.withIndex()) {
            val turn=if (voiceEnabled) voiceBook.label(talk,l) else null
            if (turn!=null) {
                val origin=when(turn.optString("model")) {
                    "manual/1" -> "手動"
                    "route/1" -> "通話方向"
                    else -> "推測 · 請核對"
                }
                card.put(label(turn.getString("display")+"　"+origin,TakuText.EMPHASIS_14,sub).apply {
                    pad(16,6)
                    tap { turnOptions(talk,i,turn) }
                })
            }
            val copies=listOfNotNull(l.corrected,l.cleaned)
            var layer=when {
                copies.isEmpty() || showOriginal && i in cited -> -1
                requestedLayer=="cleaned" && i in cited && l.cleaned!=null -> copies.lastIndex
                else -> 0
            }
            var folded=l.background && i !in cited
            val words=label(copies.getOrNull(layer)?.text ?: l.text,TakuText.BODY_16_24)
            card.put(row().apply {
                pad(16,10)
                gravity=Gravity.TOP
                minimumHeight=dp(48)
                if (i in cited) {
                    round(colors.fillsInsetContentBackground,16)
                    if (target==null) target=this
                }
                put(label(l.start.hm(),TakuText.EMPHASIS_14,colors.labelsQuaternary).apply {
                    if (voiceEnabled) tap { turnOptions(talk,i,turn) }
                },52,if (voiceEnabled) 40 else 24)
                put(words,0,WRAP,1f)
                lineViews.add(this)
                tap { player.play(l,this,i in cited) }
            })
            val audio=when (l.audioState) {
                "deleted" -> "原音已删除，无法核对"
                "available" -> "點文字播放原音"
                "pending" -> "原音儲存中"
                else -> "舊紀錄，無法確認原音"
            }
            val meta=label("",TakuText.BODY_12,sub).apply { pad(16,6) }
            fun render() {
                val value=copies.getOrNull(layer)
                val name=when {
                    value==null -> "原文"
                    value.audioHash!=null -> "已校正"
                    else -> "已清理"
                }
                val toggle=if (copies.isEmpty()) "" else if (value==null) " · 看處理結果" else " · 看原文"
                val tag=when { l.media -> " · 手機播放中"; l.modelMedia -> " · 疑似背景媒體"; else -> "" }
                lineViews[i].visibility=if (folded) View.GONE else View.VISIBLE
                words.text=value?.text ?: l.text
                meta.text=if (folded) "${l.start.hm()}$tag · 展開 · $audio" else "$name$toggle$tag · $audio"
            }
            render()
            if (copies.isNotEmpty() || l.background) meta.tap {
                if (folded) folded=false
                else if (copies.isEmpty()) folded=true
                else layer=if (layer<0) 0 else -1
                render()
            }
            card.put(meta)
            if (copies.size==2) card.put(label("查看文字清理版",TakuText.BODY_12,sub).apply {
                pad(16,6)
                tap { layer=1; render() }
            })
        }
        body.put(hint("逐字稿和雲端校正可能有錯，也分不出是誰說的。請以原音為準。"))
        body.put(View(this),h=76)
    }
    page(if (script) "script" else "note",body)
    target?.let { v -> scroll?.apply { post {
        if (v.top+card.top+v.height > height) smoothScrollTo(0,v.top+card.top-height/3)
    } } }
}

fun MainActivity.search() {
    val body = col().apply { pad(16,8) }
    val input = EditText(this).apply {
        hint="找一句話，例如：甘特圖"
        isSingleLine=true
        imeOptions=EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_SEARCH
        inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO
        isSaveEnabled=false
        round(paper,24)
        pad(16,0)
        setCompoundDrawablesRelative(TakuIcons.drawable(context,TakuIcon.SEARCH,sub,20f),null,null,null)
        compoundDrawablePadding=dp(8)
        TakuTheme.text(this,TakuText.BODY_16_24,ink)
        setHintTextColor(sub)
    }
    body.put(row().apply {
        put(icon(TakuIcon.CHEVRON_LEFT,"返回") { back() },48,48)
        put(input,0,48,1f)
    })
    val hits = col()
    body.put(ScrollView(this).apply { addView(hits) })
    page("search",body,false)
    var version = 0
    input.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
            query=s.toString()
            val q = query
            val id = ++version
            hits.removeAllViews()
            if (q.isBlank()) {
                hits.put(hint("比對所有日子逐字稿裡的字，多打空格或差一個字也找得到。想用問的，請開 Taku Live。"))
                return
            }
            main.postDelayed({
                if (id!=version || screen!="search") return@postDelayed
                worker.execute {
                    val results = db.search(q)
                    main.post {
                        if (id!=version || !active || screen!="search" || !unlocked()) return@post
                        if (results.isEmpty()) hits.put(hint("所有紀錄裡都沒有「$q」。換個說法，或開 Taku Live 用問的。"))
                        else {
                            hits.put(hint("${results.size} 句，新的在前"))
                            hits.put(col().apply {
                                round(paper)
                                for (hit in results) put(col().apply {
                                    pad(16,14)
                                    val line = hit.talk.lines[hit.index]
                                    val match=listOfNotNull(line.corrected,line.cleaned).firstOrNull { Keyword(q).matches(it.text) }
                                    val display=when {
                                        match==null -> line.text
                                        match.audioHash!=null -> "已校正 · "+match.text
                                        else -> "已清理 · "+match.text
                                    }
                                    put(label(display,TakuText.BODY_16_24))
                                    put(label("${hit.date.short()} ${line.start.hm()}　${hit.talk.note.title}",TakuText.BODY_12,sub),top=4)
                                    tap {
                                        requestedLayer=when {
                                            match==null -> "raw"
                                            match.audioHash!=null -> "default"
                                            else -> "cleaned"
                                        }
                                        selected=hit.talk
                                        cited=listOf(hit.index)
                                        loadDay(hit.date,"script")
                                    }
                                })
                            })
                        }
                    }
                }
            },150)
        }
    })
    input.setText(query)
    input.setSelection(query.length)
    if (!Demo.enabled) input.post { input.requestFocus(); window.insetsController?.show(WindowInsets.Type.ime()) }
}

class Playback(private val host: MainActivity) {
    var silentOnce = false
    fun pause() { current?.let { if (it.isPlaying) it.pause() } }
    private var current: MediaPlayer? = null
    private var bar: View? = null
    private var restore: (() -> Unit)? = null
    private var generation = 0

    fun stop() {
        generation++
        current?.release()
        current=null
        bar?.let { host.root.removeView(it) }
        bar=null
        restore?.invoke()
        restore=null
        JournalProvider.playing=false
    }

    fun play(line: Line, view: LinearLayout, cited: Boolean) = with(host) {
        stop()
        val silent = silentOnce
        silentOnce=false
        val segment = journal.segment(line)
        if (segment==null || Demo.enabled) {
            message(if (line.audioState=="deleted") "原音已删除，无法核对" else "原音尚未儲存或已移除。")
            return@with
        }
        val token = generation
        worker.execute {
            val fd = runCatching { contentResolver.openFileDescriptor(Uri.parse("$AUDIO/recording/audio/${segment.id}"),"r") }.getOrNull()
            runOnUiThread {
                fd.use {
                    if (!active || !unlocked() || token!=generation) return@runOnUiThread
                    if (it==null) { message("原音尚未儲存或已移除。"); return@runOnUiThread }
                    val p = MediaPlayer()
                    current=p
                    val offset = line.start-segment.start
                    val limit = line.end-segment.start
                    try {
                        if (silent) p.setVolume(0f,0f)
                        p.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                        p.setDataSource(it.fileDescriptor)
                        p.setOnErrorListener { _,_,_ -> if (current===p) { stop(); message("無法播放原音") }; true }
                        p.setOnCompletionListener { if (current===p) stop() }
                        p.setOnPreparedListener { if (current===p) p.seekTo(offset,MediaPlayer.SEEK_CLOSEST) }
                        p.setOnSeekCompleteListener {
                            if (current!==p || !active || !unlocked()) return@setOnSeekCompleteListener
                            val elapsed = label("",TakuText.EMPHASIS_16)
                            val toggle = label("暫停",TakuText.LABEL_14).apply {
                                gravity=Gravity.CENTER
                                tap {
                                    if (p.isPlaying) p.pause() else p.start()
                                    text=if (p.isPlaying) "暫停" else "繼續"
                                }
                            }
                            bar=TakuGlassView(host).apply {
                                radiusDp=28f
                                addView(row().apply {
                                    pad(18,0)
                                    put(elapsed,0,56,1f)
                                    put(toggle,64,48)
                                    put(label("關閉",TakuText.LABEL_14).apply { gravity=Gravity.CENTER; tap { stop() } },60,48)
                                })
                                translationY=dp(90).toFloat()
                                animate().translationY(0f).setDuration(340).start()
                            }
                            root.addView(bar,FrameLayout.LayoutParams(MATCH,dp(56),Gravity.BOTTOM).apply {
                                setMargins(dp(12),0,dp(12),dp(14))
                            })
                            view.round(ink,16)
                            val labels = (0..1).map { i -> view.getChildAt(i) as TextView }
                            val old = labels.map { v -> v.currentTextColor }
                            labels.forEach { v -> v.setTextColor(colors.labelsOnPrimary) }
                            restore = {
                                view.round(if (cited) colors.fillsInsetContentBackground else 0,16)
                                labels.forEachIndexed { i,v -> v.setTextColor(old[i]) }
                            }
                            p.start()
                            fun tick() {
                                if (current!==p) return
                                if (!unlocked() || p.currentPosition>=limit) { stop(); return }
                                JournalProvider.position=p.currentPosition
                                JournalProvider.playing=p.isPlaying
                                toggle.text=if (p.isPlaying) "暫停" else "繼續"
                                elapsed.text="${line.start.hm()}　${(p.currentPosition-offset).coerceAtLeast(0)/1000} / ${(limit-offset)/1000} s"
                                main.postDelayed({ tick() },50)
                            }
                            tick()
                        }
                        p.prepareAsync()
                    } catch (_: Exception) { stop(); message("無法播放原音") }
                }
            }
        }
    }
}
