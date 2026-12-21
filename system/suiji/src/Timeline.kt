package org.agentos.suiji

import android.graphics.*
import android.text.TextUtils
import android.view.*
import android.widget.*
import org.agentos.design.*
import java.time.LocalDate
import java.time.YearMonth

fun MainActivity.day(week: List<Journal>) {
    val d = journal
    val cards = d.cards
    val gaps = gaps
    val body = col().apply {
        pad(16,8)
        put(bar(true))
        put(row().apply {
            gravity = Gravity.BOTTOM
            put(label(date.short(),TakuText.EMPHASIS_48),WRAP)
            put(label(if (today) "今天" else "週${date.week()}",TakuText.LABEL_16,sub).apply { pad(8,7) },WRAP)
            put(ImageView(context).apply { TakuIcons.apply(this,TakuIcon.CHEVRON_DOWN,sub,16f) },20,48)
            contentDescription = "看整個月"
            tap { months=2; month() }
        },top=4)
        val summary = when {
            unavailable -> "無法更新收音紀錄。"
            d.first==null -> "這一天沒有紀錄。"
            cards.isEmpty() -> "沒有對話。"
            else -> "${cards.size} 段對話，說了 ${duration(d.spoken)}。"
        }
        put(label(summary + when {
            !today && d.first!=null -> "原音已過保留期，只剩文字。"
            gaps.size==1 -> "中間斷過一次。"
            gaps.isNotEmpty() -> "中間斷過 ${gaps.size} 次。"
            else -> ""
        },TakuText.BODY_14,sub),top=4)
        put(row().apply {
            for (item in week) {
                val current = item.date==date
                val color = if (current) colors.labelsOnPrimary else ink
                put(col().apply {
                    gravity=Gravity.CENTER
                    if (current) round(ink,16)
                    put(label(item.date.week().toString(),TakuText.BODY_12,color),WRAP)
                    put(label(item.date.dayOfMonth.toString(),TakuText.EMPHASIS_20,color),WRAP,26)
                    put(View(context).apply { if (item.cards.isNotEmpty()) round(color) },16,4,top=3)
                    if (item.date>LocalDate.now()) alpha=.28f else tap { loadDay(item.date) }
                },0,68,1f)
            }
        },top=14)
        put(matrix(d,now),top=14)
        put(axis(),top=4)
    }
    val spine = col()
    body.put(spine,top=20)
    fun line(content: View, time: String = "", type: String = "", call: Boolean = false) {
        val item = object : LinearLayout(this) {
            private val brush = Paint(Paint.ANTI_ALIAS_FLAG)
            init { setWillNotDraw(false); orientation=HORIZONTAL }
            override fun onDraw(c: Canvas) {
                val x = dp(58).toFloat()
                val y = dp(if (type=="card") 23 else 12).toFloat()
                brush.color = if (type=="gap") colors.accentsRed else ink
                brush.strokeWidth = dp(2).toFloat()
                if (type=="gap") brush.pathEffect=DashPathEffect(floatArrayOf(dp(3).toFloat(),dp(4).toFloat()),0f)
                c.drawLine(x,if (spine.indexOfChild(this)==0) y else 0f,x,
                    if (spine.indexOfChild(this)==spine.childCount-1) y else height.toFloat(),brush)
                if (type=="card" || type=="now") {
                    brush.color = if (call) colors.accentsBrand else ink
                    c.drawCircle(x,y,dp(6).toFloat(),brush)
                    if (type=="card") {
                        brush.color = this@day.canvas
                        c.drawCircle(x,y,dp(4).toFloat(),brush)
                    }
                }
            }
        }
        item.put(label(time,TakuText.EMPHASIS_14,sub).apply { gravity=Gravity.END },46,26,top=15)
        item.put(content,0,WRAP,1f,left=24)
        spine.put(item)
    }
    if (today) line(label(when {
        unavailable -> "無法連線，顯示上次的紀錄"
        state.paused -> "已暫停，這段時間不會有紀錄"
        !state.recording -> state.label
        state.call -> "正在聽通話"
        d.lines.isNotEmpty() && now-d.lines.last().end >= MIN ->
            "正在聽，最近 ${(now-d.lines.last().end)/MIN} 分鐘沒有新逐字稿"
        else -> "正在聽環境音"
    },TakuText.BODY_14,sub).apply { pad(0,3) },type="now",call=state.call)
    var previous = Long.MAX_VALUE
    val items = cards.map { it.start to it } + gaps.map { it.start to it }
    for ((_,entry) in items.sortedByDescending { it.first }) {
        if (entry is Gap) {
            line(hint("${entry.start.hm()}–${entry.end.hm()} 沒收到：${entry.reason}"),type="gap")
            previous = Long.MAX_VALUE
        } else if (entry is Talk) {
            val t = entry
            if (previous!=Long.MAX_VALUE && previous-t.end>=20*MIN)
                line(label("安靜 ${duration(previous-t.end)}",TakuText.BODY_12,sub).apply { pad(0,9) })
            val card = col().apply {
                round(paper)
                pad(16,14)
                minimumHeight = dp(70+((t.end-t.start)*1.6/MIN).toInt())
                put(row().apply {
                    put(label(duration(t.end-t.start),TakuText.BODY_14,sub),WRAP)
                    if (t.call) put(label("通話",TakuText.LABEL_12,colors.accentsBrand),WRAP,left=12)
                    space()
                    put(label("到 ${t.end.hm()}",TakuText.BODY_14,sub),WRAP)
                })
                put(label(t.note.title,TakuText.TITLE_18),top=6)
                if (t.note.gist.isNotEmpty()) put(label(t.note.gist,TakuText.BODY_14,colors.labelsSecondary),top=5)
                tap { selected=t; cited=emptyList(); detail(false) }
            }
            line(col().apply { put(card); put(View(context),h=10) },t.start.hm(),"card",t.call)
            previous = t.start
        }
    }
    val fragments = d.talks.filter { it.fragment }
    if (fragments.isNotEmpty()) line(hint("零散片段 ${fragments.size} 段").apply {
        tap {
            val menu = col().apply { pad(16,8); put(bar()) }
            for (fragment in fragments.asReversed()) menu.put(label(fragment.note.title,TakuText.BODY_16).apply {
                round(paper,16)
                pad(16)
                tap { selected=fragment; cited=emptyList(); detail(true) }
            },top=8)
            page("fragments",menu)
        }
    })
    d.first?.let { line(label("${it.hm()} 開始聽",TakuText.BODY_12,sub).apply { pad(0,5) }) }
    page("day",body)
}

fun MainActivity.month() {
    val token = ++request
    worker.execute {
        val dates = db.days()
        val oldest = dates.lastOrNull() ?: LocalDate.now()
        val end = YearMonth.now().minusMonths(months-1L).atDay(1).coerceAtLeast(oldest)
        val days = generateSequence(LocalDate.now()) { it.minusDays(1) }.takeWhile { it>=end }.map { db.read(it) }.toList()
        days.forEach { it.cards }
        main.post {
            if (!active || token!=request || !unlocked()) return@post
            val y = if (screen=="month") scroll?.scrollY ?: 0 else 0
            val body = col().apply { pad(16,8); put(bar()) }
            for ((month,entries) in days.groupBy { YearMonth.from(it.date) }) {
                body.put(row().apply {
                    put(label(month.monthValue.toString(),TakuText.EMPHASIS_32),WRAP)
                    put(label(" 月　${month.year}",TakuText.LABEL_16,sub),WRAP)
                    space()
                    put(label("${entries.sumOf { it.cards.size }} 段對話，${duration(entries.sumOf { it.spoken })}",TakuText.BODY_12,sub),WRAP)
                },top=20)
                body.put(axis().apply { setPadding(dp(56),0,dp(40),0) },top=6)
                for (d in entries) body.put(row().apply {
                    pad(12,10)
                    if (d.date==LocalDate.now()) round(paper,16)
                    put(col().apply {
                        put(label(d.date.dayOfMonth.toString(),TakuText.EMPHASIS_20))
                        put(label("週${d.date.week()}",TakuText.BODY_12,sub))
                    },44)
                    put(col().apply {
                        put(matrix(d,now,true))
                        val recap = if (d.first==null) "沒有紀錄" else if (d.cards.isEmpty()) "整天沒有對話"
                            else d.cards.joinToString("、") { it.note.title.substringAfter("　") }
                        put(label(recap,TakuText.BODY_12,sub).apply { maxLines=1; ellipsize=TextUtils.TruncateAt.END },top=8)
                    },0,WRAP,1f)
                    put(label(if (d.cards.isEmpty()) "" else d.cards.size.toString(),TakuText.EMPHASIS_14,sub).apply {
                        gravity=Gravity.END
                    },28,36)
                    tap { loadDay(d.date) }
                },top=4)
            }
            body.put(hint("每顆點是一小時，越黑說得越久，橘色是通話。"))
            page("month",body)
            scroll?.apply {
                post { scrollTo(0,y) }
                if (end>oldest) setOnScrollChangeListener { _,_,pos,_,_ ->
                    if (pos+height>=body.height-dp(80)) {
                        setOnScrollChangeListener(null)
                        months++
                        month()
                    }
                }
            }
        }
    }
}
