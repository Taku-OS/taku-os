// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.Activity
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.log10

/** Screenshot-safe summary. Never render peers, app identifiers, segment IDs or archive contents here. */
class RecordingVisualiserActivity : Activity() {
    private val ui by lazy { AudioUi(this) }
    private val main = Handler(Looper.getMainLooper())
    private val time = SimpleDateFormat("HH:mm:ss",Locale.CHINA)
    private lateinit var title: TextView
    private lateinit var detail: TextView
    private lateinit var warning: TextView
    private lateinit var loudness: TextView
    private lateinit var meter: Meter
    private lateinit var strip: Strip
    private lateinit var list: LinearLayout
    private lateinit var more: TextView
    private var limit = 30
    private var last = -1L
    private var history: RecordingEvents? = null
    private val blue = 0xff4568ba.toInt()
    private val red = 0xffbf422d.toInt()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setRecentsScreenshotEnabled(false)
        val page = ui.page("录音时间线","","audio_recording_timeline",true)
        val live = ui.card(page)
        title = ui.text("正在读取",23,AudioUi.INK,true)
        detail = ui.text("",13)
        meter = Meter()
        loudness = ui.text("",12)
        ui.add(live,title)
        ui.add(live,detail,6)
        warning = ui.text("",13,red)
        ui.add(live,warning,6)
        live.addView(meter,-1,ui.dp(54))
        ui.add(live,loudness)
        val scale = ui.text("最近 3 小时   ·   点按放大到 6 分钟",13,AudioUi.MUTED,true)
        ui.add(page,scale,14,12)
        val chart = ui.card(page)
        val scroll = HorizontalScrollView(this)
        strip = Strip()
        scroll.addView(strip,ui.dp(2160),ui.dp(74))
        scale.setOnClickListener {
            strip.zoom = !strip.zoom
            scale.text = if (strip.zoom) "最近 6 分钟   ·   点按返回 3 小时" else "最近 3 小时   ·   点按放大到 6 分钟"
            strip.invalidate()
            scroll.fullScroll(View.FOCUS_RIGHT)
        }
        ui.add(chart,scroll)
        scroll.post { scroll.fullScroll(View.FOCUS_RIGHT) }
        val legend = ui.row()
        for ((label,color) in listOf("环境" to AudioUi.GREEN,"通话" to blue,"中断" to red,"暂停" to AudioUi.MUTED)) {
            legend.addView(ui.text("● $label",12,color,true), LinearLayout.LayoutParams(0,-2,1f))
        }
        ui.add(chart,legend,10)
        ui.section(page,"录音事件")
        list = ui.card(page)
        more = ui.action(page,"显示更多") { limit+=30; last = -1 }
    }

    override fun onResume() {
        super.onResume()
        if (!RecordingArchive.unlocked(this)) { finish(); return }
        Thread({
            val log=runCatching { RecordingAccess.events(applicationContext) }.getOrNull()
            main.post { history=log }
        },"recording-history").start()
        main.post(refresh)
    }
    override fun onPause() {
        main.removeCallbacks(refresh)
        super.onPause()
    }

    private val refresh = object : Runnable {
        override fun run() {
            if (!RecordingArchive.unlocked(this@RecordingVisualiserActivity)) { finish(); return }
            val s=RecordingCapture.status()
            val source=s.getString("source")
            title.text="●  "+sourceName(source)
            title.setTextColor(color(source))
            detail.text=route(s.optString("route")) + when {
                source=="call" && s.optString("route")=="mic" -> "  ·  仅本机声音"
                s.optBoolean("silenced") -> "  ·  系统已静音部分输入"
                !s.isNull("reason") -> why(s.optString("reason"))
                source=="off" -> "从录音页面开始"
                else -> "  ·  "+ (s.optJSONArray("clients")?.length() ?: 0)+" 个其他录音客户端"
            }
            warning.text=when(s.optString("configState")) {
                "unavailable" -> configIssue(s.optString("configError"),s.optLong("configFailures")) +
                    if (s.optBoolean("configBlocked")) " · 保留关闭状态" else " · 正在重试"
                "disabled" -> "系统语音已关闭，开启后可继续录音"
                else -> ""
            }
            warning.visibility=if (warning.text.isEmpty()) View.GONE else View.VISIBLE
            meter.rms=db(s.optInt("rms"))
            meter.high=db(s.optInt("peak"))
            meter.tint=color(source)
            meter.invalidate()
            loudness.text="平均 ${meter.rms} dBFS      峰值 ${meter.high} dBFS"
            history?.let { log ->
                val latest=log.latest()
                if (latest!=last) {
                    last=latest
                    val rows=log.snapshot()
                    strip.rows=rows.filter { it.optString("type") in chartEvents }
                    strip.invalidate()
                    render(rows)
                }
            }
            main.postDelayed(this,250)
        }
    }

    private fun render(rows: List<JSONObject>) {
        list.removeAllViews()
        val items=rows.asReversed().filter { it.optString("type")!="level" }
        if (items.isEmpty()) ui.add(list,ui.text("还没有录音事件"))
        for ((i,e) in items.take(limit).withIndex()) {
            if (i>0) ui.rule(list)
            val row=ui.row()
            val (icon,label)=describe(e)
            val tint=color(e.optString("to",e.optString("source")))
            row.addView(ui.text(icon,16,tint,true),ui.dp(28),-2)
            row.addView(ui.text(label,14,AudioUi.INK),LinearLayout.LayoutParams(0,-2,1f))
            row.addView(ui.text(time.format(Date(e.getLong("at"))),12))
            ui.add(list,row,12,12)
        }
        more.visibility=if (items.size>limit) View.VISIBLE else View.GONE
    }

    private fun describe(e: JSONObject): Pair<String,String> = when(e.optString("type")) {
        "asrCost" -> {
            val stats=e.getJSONObject("asr")
            "≈" to if (stats.optBoolean("thermalDeferred")) "设备较热，转写稍后继续"
                else "本机转写 · 已处理 ${stats.optLong("audioMs")/1000} 秒 · 排队 ${stats.optInt("queue")} 条"
        }
        "started" -> "●" to "开始录音"
        "stopped" -> "■" to ("录音结束 · "+why(e.optString("reason")))
        "configUnavailable" -> "!" to configIssue(e.optString("reason"),e.optLong("count"))
        "configRecovered" -> "✓" to "已重新连接系统配置"
        "configDisabled" -> "Ⅱ" to "系统语音已关闭"
        "configEnabled" -> "▶" to "系统语音已开启"
        "paused" -> "Ⅱ" to "已手动暂停"
        "resumed" -> "▶" to "已手动继续"
        "sourceChanged" -> "↔" to (sourceName(e.getString("to"))+" · "+why(e.optString("reason")))
        "gap" -> "!" to ("中断 · "+why(e.optString("reason")))
        "signalRestored" -> "✓" to "重新检测到声音"
        "recovered" -> "✓" to "音频已自动恢复"
        "silenced" -> "×" to (route(e.optString("route"))+"被系统静音")
        "unsilenced" -> "✓" to (route(e.optString("route"))+"恢复输入")
        "clientJoined" -> "+" to "其他应用开始录音"
        "clientLeft" -> "−" to "其他应用结束录音"
        "mode" -> "◉" to ("音频模式 · "+when(e.optInt("mode")) {
            0 -> "正常"; 1 -> "响铃"; 2,5 -> "电话"; 3,6 -> "语音通信"; else -> "其他"
        })
        "segmentOpened" -> "●" to (route(e.optString("route"))+" · 新片段")
        "segmentClosed" -> "✓" to "已保存 ${e.optLong("durationMs")/1000} 秒 · ${e.optLong("sizeBytes")/1024} KB"
        "battery" -> "ϟ" to ("电量 ${e.optInt("percent")}%" + if(e.optBoolean("charging")) " · 充电中" else "")
        "thermal" -> "◒" to "设备温度等级 ${e.optInt("status")}"
        "doze" -> "◐" to if(e.optBoolean("enabled")) "进入深度休眠" else "未处于深度休眠"
        "powerSave" -> "ϟ" to if(e.optBoolean("enabled")) "省电模式已开启" else "省电模式已关闭"
        "speech" -> "≈" to if(e.optBoolean("enabled")) "检测到人声" else "未检测到人声"
        else -> "!" to why(e.optString("reason"))
    }
    private fun configIssue(code: String, count: Long): String {
        val label = when {
            code.startsWith("CONNECT") -> "无法连接系统配置"
            code.startsWith("PEER") -> "系统配置服务验证失败"
            code.startsWith("WRITE") -> "配置请求发送失败"
            code.endsWith("TIMEOUT") -> "等待系统配置超时"
            code.startsWith("FIRST_FRAME") -> "收到配置前连接中断"
            code.startsWith("STREAM") -> "系统配置连接中断"
            else -> "系统配置读取失败"
        }
        return "$label · 累计 ${count} 次"
    }
    private fun why(code: String) = when(code) {
        "USER" -> "手动停止"; "USER_PAUSED" -> "已手动暂停"; "USER_RESUMED" -> "继续录音"
        "LIVE_STARTED" -> "Taku Live 开始"; "LIVE_ENDED" -> "Taku Live 结束"
        "CALL_STARTED" -> "电话接通"; "CALL_ENDED" -> "通话结束"; "COMMUNICATION" -> "语音通信"
        "RECOVERED" -> "已恢复"; "STARTED" -> "开始录音"; "ROUTE_CHANGED" -> "输入路径改变"
        "ANDROID_SILENCED" -> "系统静音"; "NO_INPUT" -> "等待音频输入"
        "COPY_PERMISSION" -> "没有通话播放复制权限"; "NO_UNIQUE_PLAYBACK" -> "无法确定通话播放来源"
        "POLICY_UNAVAILABLE" -> "等待系统配置"; "POLICY_DISABLED" -> "系统语音已关闭"
        "PROCESS_LOST" -> "上次录音异常结束"; "NOTIFICATION_REQUIRED" -> "通知已关闭"
        "ZERO_INPUT" -> "持续数字静音，请检查音源"
        "VAD_UNAVAILABLE" -> "语音检测不可用"; "SEGMENT_FAILED" -> "片段保存失败"
        "STARTING" -> "正在启动"; "CAPTURE_OR_STORAGE" -> "录音或存储异常"
        else -> "音频输入不可用"
    }
    private fun route(key: String) = when(key) {
        "mic" -> "本机麦克风"; "mic+playback" -> "麦克风 + 通信播放"
        "playback" -> "仅通信播放"; "mic+voiceCall" -> "电话音轨 · 麦克风备用"; "voiceCall" -> "电话音轨 · 方向待验证"
        "uplink" -> "仅电话上行"; "downlink" -> "仅电话下行"; "mic+downlink" -> "麦克风 + 电话下行"
        else -> ""
    }
    private fun sourceName(key: String) = when(key) {
        "ambient" -> "环境录音"; "call" -> "通话录音"; "gap" -> "录音中断"
        "paused" -> "录音暂停"; "starting" -> "正在启动"; else -> "未录音"
    }
    private fun color(key: String) = when(key) {
        "ambient" -> AudioUi.GREEN; "call" -> blue; "gap" -> red; else -> AudioUi.MUTED
    }
    private fun db(raw: Int) = if (raw==0) -96 else (20*log10(raw/32768.0)).toInt()
    private inner class Meter : View(this@RecordingVisualiserActivity) {
        var rms = -96
        var high = -96
        var tint = AudioUi.GREEN
        private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: Canvas) {
            val step=width/36f
            for (i in 0 until 36) {
                paint.color=when {
                    i*2-72<=rms -> tint
                    i==(high+72)/2 && high>=-72 -> AudioUi.ORANGE
                    else -> AudioUi.LINE
                }
                canvas.drawRoundRect(i*step,height*.24f,(i+.72f)*step,height*.76f,3f,3f,paint)
            }
        }
    }

    private val chartEvents=setOf("segmentOpened","segmentClosed","gap","paused","resumed","sourceChanged","stopped","error")
    private inner class Strip : View(this@RecordingVisualiserActivity) {
        var rows=listOf<JSONObject>()
        var zoom=false
        private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
        private val clock=SimpleDateFormat("HH:mm",Locale.CHINA)
        override fun onDraw(canvas: Canvas) {
            val end=System.currentTimeMillis()
            val range=if (zoom) 360000L else 10800000L
            val start=end-range
            fun pos(t: Long)=width*((t-start)/range.toFloat())
            fun block(a: Long,b: Long,kind: String) {
                if (b<start) return
                paint.color=color(kind)
                val x=minOf(pos(a),width-ui.dp(2).toFloat())
                canvas.drawRect(x,height*.12f,maxOf(x+ui.dp(2),pos(b)-1),height*.57f,paint)
            }
            paint.color=AudioUi.LINE
            canvas.drawRect(0f,height*.12f,width.toFloat(),height*.57f,paint)
            var since=0L
            var kind=""
            val gaps=mutableListOf<Pair<Long,Long>>()
            for (e in rows) {
                val t=e.getLong("at")
                val type=e.getString("type")
                if (type=="error") {
                    if (e.has("startedAt")) gaps.add(e.getLong("startedAt") to t)
                    continue
                }
                if (kind=="gap") gaps.add(since to t)
                else if (kind.isNotEmpty() && type!="segmentClosed") block(since,e.optLong("lastObservedAt",t),kind)
                kind=""
                when(type) {
                    "segmentOpened" -> { since=e.getLong("startedAt"); kind=e.getString("source") }
                    "segmentClosed" -> block(e.getLong("startedAt"),e.getLong("startedAt")+e.getLong("durationMs"),e.getString("source"))
                    "gap" -> { since=e.optLong("lastFrameAt").takeIf { it>0 && t-it in 0..5000 } ?: t; kind=type }
                    "paused" -> { since=t; kind=type }
                    "sourceChanged" -> if (e.optString("to")=="paused") { since=t; kind="paused" }
                }
            }
            if (kind.isNotEmpty()) block(since,end,kind)
            for ((a,b) in gaps) block(a,b,"gap")
            paint.color=AudioUi.MUTED
            paint.textSize=ui.dp(11).toFloat()
            for (i in 0..18) {
                paint.textAlign=if (i==18) Paint.Align.RIGHT else Paint.Align.LEFT
                canvas.drawText((if (zoom) time else clock).format(Date(start+i*range/18)),i*width/18f,height*.9f,paint)
            }
        }
    }
}
