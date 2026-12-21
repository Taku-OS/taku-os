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
    if (!Demo.enabled) group("說話人 · 本機試用").addRow(TakuListRow(this).apply {
        type=TakuListRowType.ACTION
        setLabel(if (voiceEnabled) "移除我的聲紋" else "建立我的聲紋")
        setNote(if (voiceEnabled) "新對話結束後辨識。多人同時說話可能認錯，不會跨對話認出他人。"
            else "選擇 30 秒自己單獨說話的原音。聲紋只留在本機。")
        tap {
            if (voiceEnabled) removeVoice() else {
                val talk=journal.talks.lastOrNull { t ->
                    t.lines.filter(VoiceBook::eligible).sumOf { it.end-it.start }>=30000L
                }
                if (talk==null) message("這天沒有足夠的原音。請在同一段對話中分句說話，每句 4 至 6 秒，句間稍停，合計至少 30 秒。")
                else {
                    dialog.dismiss()
                    selected=talk
                    cited=emptyList()
                    detail(true)
                    voiceOptions(talk)
                }
            }
        }
    })
    val breaks = group("今天斷過的地方")
    val retention = group("保留")
    retention.info("錄音","空間不足時系統先刪最早的原音，逐句顯示可否播放。")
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
            setLabel("雲端標題、摘要與逐字稿清理")
            setNote("新對話結束後，透過 OpenRouter 將逐字稿文字送至 Google 雲端模型撰寫標題、摘要並清理逐字稿。這個開關只傳文字，不傳錄音。")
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
        val corrections=Corrections(applicationContext)
        val options=corrections.settings()
        fun toggle(key: String, title: String, note: String) {
            addRow(TakuListRow(this@listening).apply {
                type=TakuListRowType.TOGGLE
                checked=options.getBoolean(key)
                isEnabled=key!="calls" || options.getBoolean("enabled")
                setLabel(title)
                setNote(note)
                tap {
                    val value=checked
                    isEnabled=false
                    worker.execute {
                        val result=runCatching { corrections.settings(org.json.JSONObject().put(key,value)) }
                        main.post {
                            if (sheet===dialog && active) {
                                if (result.isFailure) message("請先設定 OpenRouter 金鑰並確認設定")
                                dialog.dismiss()
                                loadDay(date,"sheet")
                            }
                        }
                    }
                }
            })
        }
        toggle("enabled","雲端聽錄音校正（另計費）","將新對話的語音錄音（包括他人的聲音）透過 OpenRouter 傳給 Google。充電、熄屏、低溫及不限流量時使用金鑰。可能聽錯。預設原音保留至空間上限，空間不足時先刪最早的原音。")
        toggle("calls","也上傳通話錄音","包括通話對方的聲音，同樣傳給 OpenRouter 與 Google。請先取得同意。")
        addRow(TakuListRow(this@listening).apply {
            type=TakuListRowType.ACTION
            setLabel("校正費用與原音保留")
            val retention=when (options.getString("retention")) {
                "immediate" -> "通過後立即刪除"
                "days" -> "通過後保留 ${options.getInt("days")} 天"
                else -> "保留至空間上限"
            }
            setNote("每天上限 ${options.getInt("dailyCapCents")} 美分 · $retention")
            tap { correctionDialog(options) }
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

private fun MainActivity.correctionDialog(state: org.json.JSONObject) {
    fun number(key: String)=EditText(this).apply {
        inputType=android.text.InputType.TYPE_CLASS_NUMBER
        setText(state.getInt(key).toString())
    }
    val cap=number("dailyCapCents")
    val days=number("days")
    val keys=listOf("immediate","days","cap")
    val rules=RadioGroup(this)
    listOf("通過校正後立即刪除原音","通過校正後保留指定天數","保留至空間上限").forEachIndexed { i,name ->
        rules.addView(RadioButton(this).apply { id=i+1; text=name })
    }
    rules.check(keys.indexOf(state.getString("retention"))+1)
    val body=col().apply {
        pad(20,10)
        put(label("每天上限（1–10000 美分）",TakuText.BODY_14))
        put(cap)
        put(rules)
        put(label("指定天數（1–3650）",TakuText.BODY_14))
        put(days)
        put(label("適用於所有已校正錄音。刪除後無法核對或重新轉寫。未校正或未通過的錄音只受系統空間上限限制。",TakuText.BODY_14))
    }
    android.app.AlertDialog.Builder(this).setTitle("校正費用與原音保留")
        .setView(ScrollView(this).apply { addView(body) }).setNegativeButton("取消",null)
        .setPositiveButton("儲存") { _,_ ->
            val args=org.json.JSONObject().put("retention",keys[rules.checkedRadioButtonId-1])
                .put("dailyCapCents",cap.text.toString().toIntOrNull() ?: 0).put("days",days.text.toString().toIntOrNull() ?: 0)
            worker.execute {
                val result=runCatching { Corrections(applicationContext).settings(args) }
                main.post {
                    if (active && unlocked()) {
                        if (result.isFailure) message("無法儲存，請檢查金額和天數")
                        sheet?.dismiss()
                        loadDay(date,"sheet")
                    }
                }
            }
        }.show().window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
}
