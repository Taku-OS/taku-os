package org.agentos.suiji

import java.time.LocalDate

object Demo {
    const val enabled = true
    fun seed(store: Store) {
        val today = LocalDate.now()
        for (i in 0..50) {
            val date = today.minusDays(i.toLong())
            val base = date.start()
            val lines = mutableListOf<Line>()
            fun talk(min: Int, duration: Int, title: String, call: Boolean = false) {
                val sample = listOf(title,"我們先把週三的順序對一下。","我覺得開場不要講投影片，直接演剛才的對話。",
                    "對，演完再講接下來的想法，這樣大家才有感覺。","中間要不要放通話那段？",
                    "手機週二晚上前要刷好，不要當天才動。","現場收音如果不穩，就改用打字，兩個都要準備。",
                    "會場 Wi-Fi 不知道能不能走代理，週二下午先去試。")
                repeat(duration) { j ->
                    val t = base+(min+j)*MIN
                    val tx = when {
                        j == 0 -> title
                        j == 9 && i==0 && min==602 -> "甘特圖明天中午前更新一下。"
                        j < sample.size -> sample[j]
                        else -> listOf("我先記下來。","好，那就這樣。","等一下再過一遍。","週二下午兩點。")[j%4]
                    }
                    lines += Line(t,t+55000,tx,call)
                }
            }
            if (i%8 !in 2..3) {
                talk(602,18,if (i==0) "站會，先對本週的進度" else "面板互動過一遍")
                talk(688,12,"給合作方的 build 時程",i%3==0)
                talk(820,25,if (i==0) "週三投資人 demo 流程" else "和設計對規範")
            }
            val events = if (i==0) listOf(Event(base+760*MIN,"gap"),Event(base+780*MIN,"recovered")) else emptyList()
            store.save(Journal(date,lines,listOf(Segment("demo",base+492*MIN,base+866*MIN)),events))
        }
    }
}
