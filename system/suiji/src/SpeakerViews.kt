package org.agentos.suiji

import android.app.AlertDialog
import android.view.WindowManager
import android.widget.EditText
import org.json.JSONArray
import org.json.JSONObject

private fun MainActivity.showVoice(builder:AlertDialog.Builder) {
    speakerDialog?.dismiss()
    speakerDialog=builder.create().apply {
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        show()
    }
}

private fun MainActivity.changeVoice(talk:Talk?,action:String,values:JSONObject=JSONObject()) {
    values.put("action",action).put("date",date.toString()).put("start",talk?.start)
    worker.execute {
        val ok=runCatching { voiceBook.execute(values) }.isSuccess
        main.post {
            if (!active || !unlocked()) return@post
            if (!ok) message("無法完成。請確認原音仍在、聲音一致、對話已結束且手機未過熱。")
            else {
                sheet?.dismiss()
                loadDay(date,if (talk==null) "sheet" else "script")
            }
        }
    }
}

fun MainActivity.removeVoice() {
    showVoice(AlertDialog.Builder(this).setTitle("移除我的聲紋？")
        .setMessage("停止辨識，清除聲紋和所有說話人標籤。原音和逐字稿維持原樣。")
        .setNegativeButton("取消",null).setPositiveButton("移除") { _,_->changeVoice(null,"remove") })
}

fun MainActivity.voiceOptions(talk:Talk) {
    if (voiceEnabled) {
        val dialog=AlertDialog.Builder(this).setTitle("重新辨識這段對話？")
            .setMessage("只在本機分析尚未刪除的原音，保留手動標記。可選擇同時分辨本段匿名說話人（限五分鐘內環境音，可能需等候一分鐘）。沒把握時不標記，請核對原音。")
            .setNegativeButton("取消",null).setPositiveButton("辨識") { _,_->
                changeVoice(talk,"analyse",JSONObject().put("confirm",true))
            }
        if (!talk.call && talk.end-talk.start<=5*MIN) {
            dialog.setNeutralButton("含匿名分組") { _,_->
                message("正在本機分組，請保持解鎖。")
                changeVoice(talk,"cluster",JSONObject().put("confirm",true))
            }
        }
        showVoice(dialog)
        return
    }
    val choices=talk.lines.indices.filter { VoiceBook.eligible(talk.lines[it]) }
    if (choices.isEmpty()) {
        message("請從有原音、每句 3 至 8 秒（不含 8 秒）的環境音逐字稿選擇。")
        return
    }
    val selected=BooleanArray(choices.size)
    val items=choices.map { i ->
        val l=talk.lines[i]
        "${l.start.hm()} · ${(l.end-l.start)/100/10.0} 秒　${l.text.take(45)}"
    }.toTypedArray()
    showVoice(AlertDialog.Builder(this).setTitle("只勾選自己單獨說話的原音，合計至少 30 秒")
        .setMultiChoiceItems(items,selected) { _,i,v->selected[i]=v }
        .setNegativeButton("取消",null).setPositiveButton("下一步") { _,_->
            val indices=choices.filterIndexed { i,_-> selected[i] }
            if (indices.isEmpty() || indices.size>16 || indices.sumOf { talk.lines[it].end-talk.lines[it].start }<30000 ||
                indices.dropLast(1).sumOf { talk.lines[it].end-talk.lines[it].start }>=30000) {
                message("請選到滿 30 秒即止。")
            } else showVoice(AlertDialog.Builder(this).setTitle("確認這些原音只有我說話")
                .setMessage("用前 30 秒建立加密聲紋，僅保留在本機，直到你移除。對新對話嘗試標記「我」，可能認錯；不確定時不標。可在收音設定移除。")
                .setNegativeButton("取消",null).setPositiveButton("建立並啟用") { _,_->
                    changeVoice(talk,"enrol",JSONObject().put("confirmSoloOwner",true).put("rawIds",JSONArray(indices.map { talk.lines[it].id })))
                })
        })
}

fun MainActivity.turnOptions(talk:Talk,index:Int,row:JSONObject?) {
    val items=mutableListOf("不標記","我") + VoiceBook.manual.drop(2).map { "手動 $it" } +
        if (row==null) emptyList() else listOf("為此人改名（只限本段）")
    showVoice(AlertDialog.Builder(this).setTitle("這句是誰說的？").setItems(items.toTypedArray()) { _,i->
        if (i<VoiceBook.manual.size) {
            changeVoice(talk,"assign",JSONObject().put("rawId",talk.lines[index].id).put("label",VoiceBook.manual[i]))
        } else {
            val input=EditText(this).apply { hint="留白還原標籤"; isSingleLine=true; isSaveEnabled=false }
            showVoice(AlertDialog.Builder(this).setTitle("只修改本段對話中同一標籤的名稱").setView(input)
                .setNegativeButton("取消",null).setPositiveButton("儲存") { _,_->
                    changeVoice(talk,"rename",JSONObject().put("label",row!!.getString("label")).put("name",input.text.toString()))
                })
        }
    })
}
