// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.Dialog
import android.app.Activity
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal fun Activity.showRobotTrace() {
    val dialog = Dialog(this, android.R.style.Theme_Material_NoActionBar)
    dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    root.setOnApplyWindowInsetsListener { view, insets ->
        val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
        view.setPadding(bars.left,bars.top,bars.right,bars.bottom)
        insets
    }
    val status = TextView(this).apply { setPadding(24,24,24,12) }
    root.addView(status)
    val list = ListView(this)
    val time = SimpleDateFormat("HH:mm:ss.SSS",Locale.ROOT)
    val rows = ArrayList<RobotTrace.Row>()
    val adapter = object: BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = rows[position].id
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = rows[position]
            return (convertView as? TextView ?: TextView(this@showRobotTrace).apply {
                typeface = Typeface.MONOSPACE
                textSize = 13f
                setPadding(22,14,22,14)
            }).apply {
                text = "#${row.id} ${time.format(Date(row.time))}  ${row.text}"
                setTextColor(when(row.text.substringBefore(' ')) {
                    "user" -> 0xff80deea.toInt()
                    "Astra" -> 0xffffd180.toInt()
                    "MCU","result" -> 0xffa5d6a7.toInt()
                    "ERROR" -> 0xffff8a80.toInt()
                    else -> 0xffeeeeee.toInt()
                })
            }
        }
    }
    list.adapter = adapter
    list.transcriptMode = AbsListView.TRANSCRIPT_MODE_NORMAL
    root.addView(list, LinearLayout.LayoutParams(-1,0,1f))
    val bar = LinearLayout(this)
    root.addView(bar)
    fun button(label: String, click: () -> Unit) {
        bar.addView(Button(this).apply { text = label; setOnClickListener { click() } }, LinearLayout.LayoutParams(0,-2,1f))
    }
    val zh = resources.configuration.locales[0].language == "zh"
    val refresh = object: Runnable {
        override fun run() {
            val page = RobotTrace.read(rows.lastOrNull()?.id ?: 0L,8192)
            val first = RobotTrace.read(0,1).items.firstOrNull()?.id ?: Long.MAX_VALUE
            if(page.items.isNotEmpty() || (rows.firstOrNull()?.id ?: Long.MAX_VALUE) < first) {
                val expired = rows.indexOfFirst { it.id >= first }
                if(expired < 0) rows.clear() else if(expired > 0) rows.subList(0, expired).clear()
                rows.addAll(page.items.filter { it.id >= first })
                adapter.notifyDataSetChanged()
            }
            status.text = if(zh) "Live 日誌  ${rows.size} 條 · 已淘汰 ${page.dropped} 條" else "Live trace  ${rows.size} rows · ${page.dropped} evicted"
            root.postDelayed(this,350)
        }
    }
    button(if(zh) "最新" else "Latest") { if(rows.isNotEmpty()) list.setSelection(rows.lastIndex) }
    button(if(zh) "清空" else "Clear") { RobotTrace.clear() }
    button(if(zh) "返回" else "Back") { dialog.dismiss() }
    dialog.setContentView(root)
    dialog.setOnDismissListener { root.removeCallbacks(refresh) }
    dialog.show()
    refresh.run()
    if(rows.isNotEmpty()) list.setSelection(rows.lastIndex)
}
