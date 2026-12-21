package org.agentos.suiji

import android.app.Dialog
import android.graphics.*
import android.graphics.drawable.ColorDrawable
import android.view.*
import android.widget.*
import org.agentos.design.*
import java.time.LocalDate
import kotlin.math.sqrt

fun MainActivity.listening() {
    val dialog = Dialog(this,android.R.style.Theme_Material_Light_Dialog_NoActionBar)
    sheet = dialog
    val body = col().apply {
        pad(16,10)
        round(canvas,40)
        put(row().apply {
            space()
            put(View(context).apply { round(colors.labelsQuaternary) },36,5)
            space()
        })
        put(row().apply {
            put(dot(state.recording,state.call),20,24)
            val title = when {
                unavailable -> "無法連線"
                state.recording -> if (state.call) "正在聽通話" else "正在聽環境音"
                else -> state.label
            }
            put(label(title,TakuText.TITLE_20),WRAP,left=6)
        },top=14)
    }
    val subline = label("",TakuText.BODY_14,sub)
    body.put(subline,left=24,top=6)
    val level = object : View(this) {
        val samples = FloatArray(34)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color=sub; strokeCap=Paint.Cap.ROUND; strokeWidth=dp(4).toFloat()
        }
        override fun onDraw(c: Canvas) {
            samples.forEachIndexed { i,value ->
                val x = dp(3)+i*dp(7).toFloat()
                val y = height/2f
                c.drawLine(x,y-value,x,y+value,paint)
            }
        }
        fun sample() {
            if (sheet!==dialog || !active || !unlocked()) return
            worker.execute {
                val current = runCatching { engine.status() }.getOrNull()
                main.post {
                    if (sheet!==dialog) return@post
                    samples.copyInto(samples,0,1)
                    samples[33]=dp(15)*sqrt((current?.rms ?: 0)/4000f).coerceAtMost(1f)
                    invalidate()
                    main.postDelayed({ sample() },160)
                }
            }
        }
    }
    if (state.recording) body.put(level,h=44,left=24)
    val op = when { !state.enabled -> "start"; state.paused -> "resume"; else -> "pause" }
    body.put(action(when (op) { "start" -> "開始聽"; "resume" -> "繼續聽"; else -> "暫停" }) {
        command(op)
    }.apply { isEnabled=!unavailable },h=48,top=6)
    fun group(title: String) = TakuListGroup(this).apply {
        setTitle(title)
        body.put(this,top=16)
    }
    fun TakuListGroup.info(title: String, note: String? = null, value: String? = null) {
        addRow(TakuListRow(this@listening).apply {
            type=TakuListRowType.INFO
            setLabel(nums(title)); setNote(note?.let { nums(it) }); setValue(value?.let { nums(it) })
        })
    }
    val breaks = group("今天斷過的地方")
    val retention = group("保留")
    retention.info("錄音","只播放今天的原音，由系統管理儲存","1 天")
    worker.execute {
        val d = db.read(LocalDate.now())
        val size = db.bytes()
        val count = db.days().size
        main.post {
            if (sheet!==dialog) return@post
            val start = d.events.lastOrNull { it.type=="started" }?.at ?: d.first
            subline.text=nums(when {
                state.paused -> (d.events.lastOrNull { it.type=="paused" }?.at?.hm() ?: "")+" 暫停。不會自己恢復。"
                !state.enabled -> "開始後，手機會一直聽周圍的聲音。"
                else -> (start?.let { "從 ${it.hm()} 開始，已 ${duration(now-it)}。" } ?: "")+"通話時會自動改收通話。"
            })
            val gaps = d.gaps(now)
            if (gaps.isEmpty()) breaks.info("沒有中斷紀錄")
            for (g in gaps.asReversed()) breaks.info("${g.start.hm()}–${g.end.hm()}",g.reason)
            retention.info("筆記和逐字稿","目前 $count 天，共 ${size/1024} KB","一直保留")
        }
    }
    group("設定").apply {
        val cloud = Cloud(applicationContext)
        addRow(TakuListRow(this@listening).apply {
            type=TakuListRowType.TOGGLE
            checked=cloud.enabled
            setLabel("雲端標題與摘要")
            setNote("新對話結束後，透過 OpenRouter 將逐字稿文字送至 Google 雲端模型撰寫標題與摘要，不傳錄音。關閉後只用手機上的原文摘錄。")
            tap {
                val desired = checked
                isEnabled=false
                worker.execute {
                    val result = runCatching { cloud.setEnabled(desired) }
                    main.post {
                        if (!active) return@post
                        checked=cloud.enabled
                        isEnabled=true
                        if (result.isFailure) message("請先設定 OpenRouter 金鑰")
                        else if (sheet===dialog) {
                            dialog.dismiss()
                            loadDay(date,"sheet")
                        }
                    }
                }
            }
        })
        info("鎖屏時繼續聽",value="系統自動")
        info("通話時改收通話",value="系統自動")
        if (state.enabled) addRow(TakuListRow(this@listening).apply {
            type=TakuListRowType.ACTION
            setLabel("停止並關閉隨記")
            tap {
                TakuDialog(this@listening).apply {
                    setContent("停止並關閉隨記？","停止後不會自己恢復。","取消","停止",{ command("stop") })
                    show()
                }
            }
        })
    }
    dialog.setContentView(ScrollView(this).apply {
        isVerticalScrollBarEnabled=false
        addView(body)
    })
    dialog.setOnDismissListener { sheet=null; JournalProvider.screen=screen }
    dialog.window?.apply {
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        setGravity(Gravity.BOTTOM)
        setDimAmount(.26f)
        if (!Demo.enabled) addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
    dialog.show()
    dialog.window?.setLayout(MATCH,WRAP)
    body.translationY=dp(120).toFloat()
    body.animate().translationY(0f).setDuration(320).start()
    JournalProvider.screen="sheet"
    if (state.recording) level.sample()
}
