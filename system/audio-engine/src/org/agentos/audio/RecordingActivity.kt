// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject

/** Visible local consent and history screen. Never displays archive content on keyguard. */
class RecordingActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var list: LinearLayout
    private var dialog: AlertDialog? = null
    private var player: android.media.MediaPlayer? = null
    private val tick = object : Runnable {
        override fun run() {
            if (!RecordingArchive.unlocked(this@RecordingActivity)) { finish(); return }
            status.text = RecordingCapture.status().let {
                when {
                    !it.optBoolean("enabled") -> if (it.isNull("lastStopReason")) "未录音" else "录音已停止：" + it.getString("lastStopReason")
                    it.optBoolean("recording") -> "录音中"
                    else -> "当前状态：" + (if (it.isNull("reason")) "pending" else it.getString("reason"))
                }
            }
            main.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24) }
        setContentView(ScrollView(this).apply { addView(root) })
        status = TextView(this).also(root::addView)
        root.addView(TextView(this).apply { text = "获得所有参与者同意后再录音。设备锁定时也会录制环境声音与可用的通话双方音频，录音默认只保存在本机。隨記可另行开启云端语音校正和通话上传。可从常驻通知随时停止。" })
        button(root, "查看录音时间线") { startActivity(android.content.Intent(this, RecordingVisualiserActivity::class.java)) }
        button(root, "开始录音", silent = true) {
            dialog = AlertDialog.Builder(this).setTitle("开始录音？")
                .setMessage("将在后台和锁屏时持续录制环境声音和可用的通话音频。" +
                    (if (RecordingCapture.settings().speechOnly) "只保存检测到的语音片段。" else "") +
                    (if (RecordingCapture.settings().autoTranscribe) "将自动在本机转写语音，隨記可在原音删除后继续保留文字。" else "") +
                    (if (RecordingCapture.settings().diagnostics) "测试期间将提供每秒音量统计。" else "") +
                    (if (RecordingCapture.settings().discardOnStop) "停止后自动删除本次录音和转写。" else "") +
                    "请确认所有参与者均已同意。")
                .setNegativeButton("取消", null).setPositiveButton("开始") { _, _ ->
                    perform { RecordingCapture.start(this); JSONObject() }
                }.show().also {
                    it.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    it.getButton(AlertDialog.BUTTON_POSITIVE).isSoundEffectsEnabled = false
                }
        }
        for ((label, action) in listOf("暂停" to "pause", "继续" to "resume", "停止" to "stop")) {
            button(root, label) { perform { call("recording/$action") } }
        }
        button(root, "录音设置") {
            val fields = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val settings = RecordingCapture.status()
            val seconds = android.widget.EditText(this).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER; hint = "片段秒数（60–900）"; setText(settings.getInt("segmentSeconds").toString()) }
            val mb = android.widget.EditText(this).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER; hint = "空间上限 MiB（10–2048）"; setText((settings.getLong("maxBytes") / 1048576).toString()) }
            val vad = android.widget.CheckBox(this).apply { text = "在时间线上标记语音活动"; isChecked = settings.optBoolean("vad") }
            val recall = android.widget.CheckBox(this).apply { text = "自动在本机转写语音"; isChecked = settings.optBoolean("autoTranscribe") }
            val speechOnly = android.widget.CheckBox(this).apply {
                text = "只保存检测到的语音（可能漏掉远处或轻声说话）"
                isChecked = settings.getBoolean("speechOnly")
            }
            val legacy = android.widget.CheckBox(this).apply {
                text = "改用旧版中文转写（默认使用中英双语 X-ASR）"
                isChecked = settings.getString("asrModel") == RecordingConfig.LEGACY_ASR
            }
            val levels = android.widget.CheckBox(this).apply { text="测试模式 · 每秒音量统计"; isChecked=settings.optBoolean("diagnostics") }
            val discard = android.widget.CheckBox(this).apply { text="停止后删除本次录音和转写"; isChecked=settings.optBoolean("discardOnStop") }
            fields.addView(levels); fields.addView(discard)
            fields.addView(seconds); fields.addView(mb); fields.addView(vad); fields.addView(recall); fields.addView(legacy); fields.addView(speechOnly)
            dialog = AlertDialog.Builder(this).setTitle("录音设置").setView(ScrollView(this).apply { addView(fields) })
                .setNegativeButton("取消", null).setPositiveButton("保存") { _, _ ->
                    perform { call("recording/configure", JSONObject().put("segmentSeconds", seconds.text.toString().toInt()).put("maxBytes", mb.text.toString().toInt().toLong() * 1048576).put("vad", vad.isChecked).put("autoTranscribe",recall.isChecked)
                        .put("speechOnly",speechOnly.isChecked).put("asrModel",if (legacy.isChecked) RecordingConfig.LEGACY_ASR else RecordingConfig.DEFAULT_ASR)
                        .put("diagnostics",levels.isChecked).put("discardOnStop",discard.isChecked)) }
                }.show().also { it.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE) }
        }
        button(root, "查看最近五分钟的语音") {
            perform {
                val result=call("recording/transcript",JSONObject().put("sinceMinutes",5))
                val rows=result.getJSONArray("utterances")
                val coverage=result.getJSONObject("coverage")
                val content=buildString {
                    for (i in 0 until rows.length()) {
                        val row=rows.getJSONObject(i)
                        append(java.text.DateFormat.getTimeInstance().format(java.util.Date(row.getLong("start"))))
                        append(if (row.getString("source")=="call") " 通话  " else " 环境  ")
                        appendLine(row.getString("text"))
                    }
                    if (rows.length()==0) appendLine("暂无转写结果")
                    append("待处理 ${coverage.getLong("pendingMs")/1000} 秒 · 未录制 ${coverage.getLong("missingMs")/1000} 秒")
                }
                if (RecordingArchive.unlocked(this)) dialog=AlertDialog.Builder(this).setTitle("最近五分钟")
                    .setMessage(content).setPositiveButton("关闭",null).create().also {
                        it.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                        it.show()
                    }
                result
            }
        }
        button(root, "停止播放") { stopPlayback() }
        button(root, "刷新录音") { reload() }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also(root::addView)
    }
    override fun onResume() {
        super.onResume()
        if (!RecordingArchive.unlocked(this)) { finish(); return }
        main.post(tick)
        reload()
    }
    override fun onPause() {
        main.removeCallbacks(tick)
        dialog?.dismiss()
        stopPlayback()
        list.removeAllViews()
        super.onPause()
    }
    private fun call(method: String, args: JSONObject = JSONObject()) =
        RecordingAccess.execute(this, method, args, true)
    private fun perform(action: () -> JSONObject) {
        try { action() } catch (e: AudioFailure) {
            android.widget.Toast.makeText(this, e.message, android.widget.Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            android.widget.Toast.makeText(this, "Recording operation unavailable", android.widget.Toast.LENGTH_LONG).show()
        }
    }
    private fun reload() {
        list.removeAllViews()
        perform {
            val entries = call("recording/list").getJSONArray("segments")
            for (i in 0 until entries.length()) {
                val entry = entries.getJSONObject(i)
                val id = entry.getString("segmentId")
                val args = JSONObject().put("segmentId", id)
                button(list,  "播放 " + java.text.DateFormat.getDateTimeInstance().format(java.util.Date(entry.getLong("startedAt")))) {
                    perform { play(id); JSONObject() }
                }
                button(list, java.text.DateFormat.getDateTimeInstance().format(java.util.Date(entry.getLong("startedAt")))) {
                    perform {
                        val detail = call("recording/read", args)
                        if (!RecordingArchive.unlocked(this)) return@perform JSONObject()
                        dialog = AlertDialog.Builder(this).setTitle("Recording")
                            .setMessage(detail.optString("transcript", "Not transcribed"))
                            .setPositiveButton("Close", null)
                            .setNeutralButton("Transcribe") { _, _ -> perform { call("recording/transcribe", args) } }
                            .setNegativeButton("Delete") { _, _ ->
                                dialog = AlertDialog.Builder(this).setTitle("Delete this recording?")
                                    .setNegativeButton("取消", null).setPositiveButton("Delete") { _, _ ->
                                        perform { call("recording/delete", args) }; reload()
                                    }.show().also { it.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE) }
                            }.show().also { it.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE) }
                        JSONObject()
                    }
                }
            }
            JSONObject()
        }
    }
    private fun stopPlayback() {
        player?.release()
        player = null
    }
    private fun play(id: String) {
        if (!RecordingArchive.unlocked(this)) throw AudioFailure("UNLOCK_REQUIRED", "Unlock the device first")
        stopPlayback()
        val file = RecordingAccess.index(this).sealedAudio(id) ?: throw AudioFailure("NOT_FOUND", "Recording not found")
        try {
            val next = android.media.MediaPlayer()
            player = next
            next.setDataSource(file.path)
            next.setOnPreparedListener {
                if (RecordingArchive.unlocked(this) && player === it) it.start() else stopPlayback()
            }
            next.setOnCompletionListener { stopPlayback() }
            next.setOnErrorListener { _, _, _ -> stopPlayback(); true }
            next.prepareAsync()
        } catch (error: Exception) { stopPlayback(); throw error }
    }
    private fun button(parent: LinearLayout, label: String, silent: Boolean = false, click: () -> Unit) {
        parent.addView(Button(this).apply { text = label; isSoundEffectsEnabled = !silent; setOnClickListener { click() } })
    }
}
